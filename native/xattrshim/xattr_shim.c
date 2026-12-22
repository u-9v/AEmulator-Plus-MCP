/*
 * libaemuxattr.so - LD_PRELOAD shim for 32-bit bionic guests run through qemu-arm on the phone's kernel.
 *
 * The phone refuses the extended-attribute system calls (ENOSYS). The firmware's installd needs them for every app:
 * lgetxattr("security.selinux") before/after restorecon, and getxattr/setxattr("user.default") to mark the default
 * storage. Any failure there aborts createAppData(), the app's data directory is never made and system_server dies in
 * SettingsProvider. There is no SELinux in the guest, so:
 *   - get*xattr("security.selinux") answers a fixed label (the same one before and after, so nothing gets relabelled),
 *   - get*xattr of any other name answers ENODATA ("no such attribute", what a filesystem without it says),
 *   - set*xattr succeeds and stores nothing.
 * The real system call is always tried first; the emulation only runs when the kernel answers ENOSYS.
 * No dependencies except bionic's __errno (see the DT_NEEDED libc.so).
 *
 * Third job (Added for AEmulator Plus, 2026-12-14): tgkill(33) fails at once, see the end of this file.
 *
 * Second job, same library (the native arm64 engine preloads only this one into a 32-bit-only firmware): socket() for
 * netlink families that qemu-arm refuses. qemu-user lets a guest open only NETLINK_ROUTE, _KOBJECT_UEVENT and _AUDIT
 * and answers every other protocol with EPROTONOSUPPORT *before* any host system call is made, so the engine's runner
 * (which already answers such sockets itself) never sees the call. netd (9.0) exits for it: "Unable to create
 * NFLogListener ... Protocol not supported" (NETLINK_NETFILTER), after XFRM and NFLOG failed the same way. Here the
 * refused open is retried as NETLINK_KOBJECT_UEVENT, which qemu passes on and the runner turns into a socket that
 * answers by itself (bind/setsockopt succeed, requests are acknowledged). Only a refused open is retried.
 */
#define EXPORT __attribute__((visibility("default")))
extern int *__errno(void);

#define EPERM   1
#define EACCES  13
#define EPROTONOSUPPORT 93
#define EAFNOSUPPORT    97
#define ENODATA 61
#define ERANGE  34
#define ENOSYS  38

static long sys6(long nr, long a, long b, long c, long d, long e, long f)
{
    register long r7 __asm__("r7") = nr;
    register long r0 __asm__("r0") = a;
    register long r1 __asm__("r1") = b;
    register long r2 __asm__("r2") = c;
    register long r3 __asm__("r3") = d;
    register long r4 __asm__("r4") = e;
    register long r5 __asm__("r5") = f;
    __asm__ volatile("svc 0" : "+r"(r0) : "r"(r7), "r"(r1), "r"(r2), "r"(r3), "r"(r4), "r"(r5) : "memory");
    return r0;
}

static const char LABEL[] = "u:object_r:app_data_file:s0";   /* 27 characters + NUL */

/* Paths whose label something verifies against sepolicy's file_contexts. system_server's ClatCoordinator JNI
 * (libservice-connectivity.so, JNI_OnLoad) compares the label of the clatd binary, its directory and the pinned eBPF
 * objects with the expected ones and abort()s the whole of system_server on any mismatch, which is the zygote
 * "crash". With one fixed label for every path that check can never pass, so these paths answer what file_contexts
 * says. Everything else keeps LABEL (installd reads and writes back the same one, nothing is relabelled). */
static int starts(const char *p, const char *pre)
{
    for (; *pre; p++, pre++) if (*p != *pre) return 0;
    return 1;
}

static int same(const char *p, const char *q)
{
    for (; *p && *q; p++, q++) if (*p != *q) return 0;
    return *p == *q;
}

static const char *label_for(const char *path)
{
    if (!path) return LABEL;
    if (same(path, "/apex/com.android.tethering/bin/for-system")) return "u:object_r:system_file:s0";
    if (same(path, "/apex/com.android.tethering/bin/for-system/clatd"))
        return "u:object_r:clatd_exec:s0";
    if (same(path, "/sys/fs/bpf")) return "u:object_r:fs_bpf:s0";
    if (same(path, "/sys/fs/bpf/net_shared") || starts(path, "/sys/fs/bpf/net_shared/")) return "u:object_r:fs_bpf_net_shared:s0";
    if (starts(path, "/sys/fs/bpf/net_private")) return "u:object_r:fs_bpf_net_private:s0";
    if (starts(path, "/sys/fs/bpf/netd_shared")) return "u:object_r:fs_bpf_netd_shared:s0";
    if (starts(path, "/sys/fs/bpf/netd_readonly")) return "u:object_r:fs_bpf_netd_readonly:s0";
    if (starts(path, "/sys/fs/bpf/tethering")) return "u:object_r:fs_bpf_tethering:s0";
    if (starts(path, "/sys/fs/bpf/loader")) return "u:object_r:fs_bpf_loader:s0";
    if (starts(path, "/sys/fs/bpf/")) return "u:object_r:fs_bpf:s0";
    return LABEL;
}

static unsigned slen(const char *s) { unsigned n = 0; while (s[n]) n++; return n; }

static int is_selinux(const char *name)
{
    static const char want[] = "security.selinux";
    if (!name) return 0;
    for (unsigned i = 0; i < sizeof want; i++) if (name[i] != want[i]) return 0;
    return 1;
}

static long fail(int e) { *__errno() = e; return -1; }

static long emu_get(const char *path, const char *name, void *value, unsigned long size)
{
    if (!is_selinux(name)) return fail(ENODATA);
    const char *lab = label_for(path);
    unsigned n = slen(lab) + 1;                          /* the value includes its NUL, as the kernel's does */
    if (size == 0) return (long)n;
    if (size < n) return fail(ERANGE);
    char *o = (char *)value;
    for (unsigned i = 0; i < n; i++) o[i] = lab[i];
    return (long)n;
}

/* ARM EABI numbers */
#define NR_SETXATTR  226
#define NR_LSETXATTR 227
#define NR_FSETXATTR 228
#define NR_GETXATTR  229
#define NR_LGETXATTR 230
#define NR_FGETXATTR 231

/* path is the file's path for the path-based calls and NULL for fgetxattr (a descriptor has none here) */
static long do_get(long nr, long target, const char *path, const char *name, void *value, unsigned long size)
{
    long r = sys6(nr, target, (long)name, (long)value, (long)size, 0, 0);
    if (r >= 0) return r;
    if (r == -ENOSYS) return emu_get(path, name, value, size);
    return fail((int)-r);
}

static long do_set(long nr, long target, const char *name, const void *value, unsigned long size, int flags)
{
    long r = sys6(nr, target, (long)name, (long)value, (long)size, flags, 0);
    if (r >= 0) return 0;
    if (r == -ENOSYS) return 0;
    return fail((int)-r);
}

EXPORT long getxattr(const char *path, const char *name, void *value, unsigned long size)  { return do_get(NR_GETXATTR,  (long)path, path, name, value, size); }
EXPORT long lgetxattr(const char *path, const char *name, void *value, unsigned long size) { return do_get(NR_LGETXATTR, (long)path, path, name, value, size); }
EXPORT long fgetxattr(int fd, const char *name, void *value, unsigned long size)           { return do_get(NR_FGETXATTR, fd, (const char *)0, name, value, size); }
EXPORT int setxattr(const char *path, const char *name, const void *value, unsigned long size, int flags)  { return (int)do_set(NR_SETXATTR,  (long)path, name, value, size, flags); }
EXPORT int lsetxattr(const char *path, const char *name, const void *value, unsigned long size, int flags) { return (int)do_set(NR_LSETXATTR, (long)path, name, value, size, flags); }
EXPORT int fsetxattr(int fd, const char *name, const void *value, unsigned long size, int flags)           { return (int)do_set(NR_FSETXATTR, fd, name, value, size, flags); }

/* ---- netlink families the translator refuses ---- */
#define NR_SOCKET 281
#define AF_NETLINK_ 16
#define NETLINK_ROUTE_ 0
#define NETLINK_UEVENT_ 15

EXPORT int socket(int domain, int type, int protocol)
{
    long r = sys6(NR_SOCKET, domain, type, protocol, 0, 0, 0);
    if (r >= 0) return (int)r;
    if (domain != AF_NETLINK_ || protocol == NETLINK_ROUTE_ || protocol == NETLINK_UEVENT_) return (int)fail((int)-r);
    int t = type & 15;                                   /* SOCK_DGRAM or SOCK_RAW, as netlink users open them */
    if (t != 2 && t != 3) return (int)fail((int)-r);
    if (r != -EPROTONOSUPPORT && r != -EAFNOSUPPORT && r != -EPERM && r != -EACCES) return (int)fail((int)-r);
    long f = sys6(NR_SOCKET, AF_NETLINK_, type, NETLINK_UEVENT_, 0, 0, 0);
    if (f >= 0) return (int)f;
    return (int)fail((int)-r);                           /* the caller sees the original refusal */
}

/* ---- eBPF: qemu-arm answers ENOSYS to every bpf command it does not translate, before any host call ---- */
/* (the 64-bit side stands the maps in for - run64.c, case 280 - but only sees what qemu passes on: OBJ_GET never
 * gets there. netd of the 2025 networking module opens a pinned program first and aborts on the refusal.)
 * The real call is tried first; on ENOSYS the same stand-ins as run64.c answer here. bionic's syscall() is
 * interposed, which is what bpf::bpf() in libbpf_android and the module calls. */
typedef unsigned int u32;
typedef unsigned char u8;
#define NR_BPF     386
#define NR_OPENAT  322
#define NR_PREAD64 180
#define AT_FDCWD_  (-100L)
#define O_RDONLY_CLOEXEC 02000000L
#define O_RDWR_CLOEXEC   02000002L
#define ENOENT_ 2

static long open_null(void) { return sys6(NR_OPENAT, AT_FDCWD_, (long)"/dev/null", O_RDWR_CLOEXEC, 0, 0, 0); }

static long read_note(long fd, u32 *note) { return sys6(NR_PREAD64, fd, (long)note, 12, 0, 0, 0); }

__attribute__((noinline)) static long bpf_emu(long cmd, u32 *at, long size)
{
    switch (cmd) {
    case 7: {                                   /* OBJ_GET: the note of the pinned map stands for it, else /dev/null */
        static const char dir[] = "/dev/.aemu-bpf/";
        const char *path = at ? (const char *)(unsigned long)at[0] : 0, *base = path;
        char hp[256];
        for (const char *c = path; c && *c; c++) if (*c == '/') base = c + 1;
        if (base) {
            unsigned n = 0, d = sizeof dir - 1;
            while (base[n]) n++;
            if (d + n + 1 <= sizeof hp) {
                for (unsigned i = 0; i < d; i++) hp[i] = dir[i];
                for (unsigned i = 0; i <= n; i++) hp[d + i] = base[i];
                /* read-write: netd of the 2025 networking module takes the exclusive lock of a map on the descriptor
                 * (F_OFD_SETLK, F_WRLCK) and aborts on the EBADF a read-only one gives; each OBJ_GET is its own open
                 * file, so the locks conflict as they do on real maps */
                long fd = sys6(NR_OPENAT, AT_FDCWD_, (long)hp, O_RDWR_CLOEXEC, 0, 0, 0);
                if (fd < 0) fd = sys6(NR_OPENAT, AT_FDCWD_, (long)hp, O_RDONLY_CLOEXEC, 0, 0, 0);
                if (fd >= 0) return fd;
            }
        }
        return open_null();
    }
    case 15: {                                  /* OBJ_GET_INFO_BY_FD: { fd, info_len, info } */
        if (!at || size < 16) return 0;
        u32 note[3], len = at[1];
        u8 *info = (u8 *)(unsigned long)at[2];
        if (!info) return 0;
        for (u32 i = 0; i < len; i++) info[i] = 0;
        if (read_note((long)at[0], note) == 12 && len >= 20) {
            u32 *w = (u32 *)info;
            w[0] = note[0]; w[1] = 1; w[2] = note[1]; w[3] = note[2]; w[4] = 1;   /* type, id, key, value, max */
        }
        return 0;
    }
    case 0: case 5: case 14: case 17:           /* MAP_CREATE, PROG_LOAD, MAP_GET_FD_BY_ID, RAW_TRACEPOINT_OPEN */
        return open_null();
    case 1: {                                   /* MAP_LOOKUP_ELEM: an array map has every key, zeros */
        u32 note[3];
        if (at && size >= 24 && read_note((long)at[0], note) == 12 && (note[0] == 2 || note[0] == 6) && note[2] && note[2] <= 4096) {
            u8 *v = (u8 *)(unsigned long)at[4];
            if (v) { for (u32 i = 0; i < note[2]; i++) v[i] = 0; return 0; }
        }
        return -ENOENT_;
    }
    case 3: case 4: return -ENOENT_;            /* MAP_DELETE_ELEM, MAP_GET_NEXT_KEY */
    case 16:                                    /* PROG_QUERY: one program attached */
        if (at && size >= 28) {
            u32 *ids = (u32 *)(unsigned long)at[4];
            if (ids && at[6]) ids[0] = 1;
            at[6] = 1;
        }
        return 0;
    default: return 0;                          /* MAP_UPDATE_ELEM, OBJ_PIN, PROG_ATTACH/DETACH... */
    }
}

EXPORT long syscall(long nr, ...)
{
    __builtin_va_list ap;
    __builtin_va_start(ap, nr);
    long a = __builtin_va_arg(ap, long), b = __builtin_va_arg(ap, long), c = __builtin_va_arg(ap, long);
    long d = __builtin_va_arg(ap, long), e = __builtin_va_arg(ap, long), f = __builtin_va_arg(ap, long);
    __builtin_va_end(ap);
    long r = sys6(nr, a, b, c, d, e, f);
    if (nr == NR_BPF && r == -ENOSYS) r = bpf_emu(a, (u32 *)(unsigned long)b, c);
    if ((unsigned long)r > (unsigned long)-4096L) { *__errno() = (int)-r; return -1; }
    return r;
}

/* ---- i2c-dev: the board's buses (Android Things' peripheralman opens /dev/i2c-N) ---- */
/* The phone has no I2C controllers: TreeFixer makes /dev/i2c-N a link to the host's /dev/zero (reads give zeros,
 * writes are accepted). The ioctls of the i2c-dev interface are refused - by qemu-arm itself (ENOSYS, before any host
 * call) or by /dev/zero (ENOTTY) - so the real call is tried first and the same answers a bus that acknowledges every
 * transfer would give come from here: a slave address is accepted, every SMBus / combined read returns zeros. */
#define NR_IOCTL 54
#define ENOTTY_ 25
#define EINVAL_ 22
#define EACCES_ 13
#define EPERM_  1

static void zero(void *p, unsigned n) { u8 *b = (u8 *)p; for (unsigned i = 0; i < n; i++) b[i] = 0; }

static long i2c_emu(unsigned req, void *arg)
{
    switch (req) {
    case 0x0701: case 0x0702: case 0x0703: case 0x0704: case 0x0706:   /* RETRIES, TIMEOUT, SLAVE, TENBIT, SLAVE_FORCE */
    case 0x0708:                                                       /* PEC */
        return 0;
    case 0x0705:                                                       /* FUNCS: every function the adapter could have */
        if (arg) *(unsigned long *)arg = 0xffffffffUL;
        return 0;
    case 0x0707: {                                                     /* RDWR: { msgs, nmsgs }, msg { addr, flags, len, buf } */
        u32 *d = (u32 *)arg;
        if (!d) return -EINVAL_;
        u8 *m = (u8 *)(unsigned long)d[0];
        for (u32 i = 0; m && i < d[1]; i++, m += 12) {
            unsigned short flags = *(unsigned short *)(m + 2), len = *(unsigned short *)(m + 4);
            u8 *buf = (u8 *)(unsigned long)*(u32 *)(m + 8);
            if ((flags & 1) && buf) zero(buf, len);                    /* I2C_M_RD */
        }
        return (long)d[1];
    }
    case 0x0720: {                                                     /* SMBUS: { read_write, command, size, data } */
        u8 *d = (u8 *)arg;
        if (!d) return -EINVAL_;
        u32 size = *(u32 *)(d + 4);
        u8 *data = (u8 *)(unsigned long)*(u32 *)(d + 8);
        if (d[0] == 1 && size != 0 && data) zero(data, 34);            /* a read: the union is 34 bytes (block + length) */
        return 0;
    }
    default: return -ENOTTY_;
    }
}

EXPORT int ioctl(int fd, int req, ...)
{
    __builtin_va_list ap;
    __builtin_va_start(ap, req);
    void *arg = __builtin_va_arg(ap, void *);
    __builtin_va_end(ap);
    long r = sys6(NR_IOCTL, fd, req, (long)arg, 0, 0, 0);
    if (r >= 0) return (int)r;
    unsigned u = (unsigned)req;
    /* EACCES / EPERM: the phone's SELinux policy allows ioctls on a file of the image (the stand-in for /dev/i2c-N)
     * only for a short list of commands and answers every other one with EACCES */
    if ((r == -ENOSYS || r == -ENOTTY_ || r == -EINVAL_ || r == -EACCES_ || r == -EPERM_) && ((u >= 0x0701 && u <= 0x0708) || u == 0x0720)) {
        long e = i2c_emu(u, arg);
        if (e >= 0) return (int)e;
        return (int)fail((int)-e);
    }
    return (int)fail((int)-r);
}

/* ---- libbacktrace's thread signal ----
 * An ANR (or SIGQUIT) dump of a process makes libbacktrace unwind every thread by sending it signal 33 (THREAD_SIGNAL,
 * __SIGRTMIN+1) and waiting on a futex for the thread's handler to hand over its ucontext. Under qemu-arm the handler
 * never answers in time, so every thread costs a full timeout ("Timed out waiting for signal handler to get ucontext
 * data"), a dump of system_server takes minutes and the dumps of the ANR handler and the watchdog overlap. The second
 * request then appears to re-enter bionic's debuggerd signal handler in system_server ("attempted to use currently-in-use
 * fallback allocator", "recursed signal handler call, exiting" in the guest log): system_server ends with exit code 1 and
 * zygote follows with SIGKILL, the zygote "137" seen on an Android 8.1 Samsung firmware on this engine (the mechanism is
 * read from the log, not proven). libaemushim.so has the same guard, but the native arm64 engine does not preload it into a 32-bit-only firmware (only this library), so the
 * request fails here at once instead: the dump keeps the Java stacks and the call returns EINVAL like a thread that is gone. */
#define NR_TGKILL 268
#define THREAD_SIGNAL_ 33

EXPORT int tgkill(int tgid, int tid, int sig)
{
    if (sig == THREAD_SIGNAL_) return (int)fail(EINVAL_);
    long r = sys6(NR_TGKILL, tgid, tid, sig, 0, 0, 0);
    return r < 0 ? (int)fail((int)-r) : 0;
}

/* ---- LD_PRELOAD is not visible to the guest (Added for AEmulator Plus, 2026-12-20) ----
 * Huawei's TEE client libraries (libteec.so, libteec_vendor.so) look at LD_PRELOAD in their constructors and, when it is
 * set, log "alert: so library override operation detected, this process will be terminated" and call exit(). In
 * system_server (Android 10, Huawei k62v1_64_mex_a32) that exit() ran from libteec_huawei_init() while a std::thread
 * was still joinable: ~thread() called std::terminate(), the process aborted (SIGABRT, Abort message "terminating") and
 * zygote followed with SIGKILL (exit code 137). tee_auth_daemon and teecd died on the same check.
 * The linker hands (argc, argv, envp) to every DT_INIT_ARRAY function, and a preloaded library is initialised before
 * any library the program loads later, so the entry is taken out of the environment here, before libteec can look.
 * Programs the guest starts afterwards get the preload from the engine as before (QEMU_SET_ENV / the runner's own
 * environment), not from the environment of their parent. */
extern char **environ;

/* The arguments are NOT used. Only linkers of Android 8+ pass (argc, argv, envp) to DT_INIT_ARRAY functions; the Android 7 linker
 * (and older) calls them with no arguments, so the third parameter is whatever register r2 held, which is the address of the
 * constructor itself. Reading it as envp made every process of such a guest that had this library preloaded die at start-up
 * with SIGSEGV, the fault address being the first four bytes of this function's own code. libc's environ is set before any
 * library constructor runs (libc is initialised first), on every Android version. */
__attribute__((constructor, used)) static void aemu_hide_preload(void)
{
    char **envp = environ;
    if (!envp) return;
    /* The entry is renamed IN PLACE, the array is never shifted or shortened: bionic finds the aux vector by scanning envp for
     * its NULL terminator, so moving the terminator would hide AT_RANDOM, AT_PAGESZ ... from the program. Same length. */
    for (char **r = envp; *r; r++) {
        char *s = *r;
        static const char key[] = "LD_PRELOAD=";
        static const char alias[] = "AEMU_PRELD=";
        int i = 0;
        while (key[i] && s[i] == key[i]) i++;
        if (key[i]) continue;
        for (int k = 0; k < 11; k++) s[k] = alias[k];
    }
}
