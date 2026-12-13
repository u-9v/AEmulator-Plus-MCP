// SPDX-License-Identifier: GPL-2.0-or-later
// Added for AEmulator Plus (2026-12-10): the guest's SELinux from aemuseld, for the native arm64 engine.
//
// The native engine runs the firmware's programs on the phone's own kernel, which knows nothing about the firmware's
// policy. With AEMU64_SELINUX_SOCK (aemuseld's socket) the trap handler answers what a kernel with SELinux would:
// /sys/fs/selinux/* (files; the directories are placeholders in the image, made by aemuseld --tree), /proc/<pid>/attr/*,
// the security.* xattrs, SO_PEERSEC, statfs of selinuxfs, and this process's domain transition at its exec. Everything is
// asked of the daemon (native/aemu_selinux), over its wire protocol (aemusel_wire.h), with raw system calls: the runner
// has no libc. Without the variable nothing here runs and the older spoofs of run64.c answer as before.
//
// The descriptors of selinuxfs files and attr files are memfds moved into [SE64_FD_BASE, SE64_FD_BASE + SE64_NFD): the
// filter traps read/write only for those, and se64_read/se64_write forward them to the daemon.
//
// Included by run64.c after the system call macros (S0..S6, NR_*), slen/seq/pre/memcpy/memset, g_root, struct kstat,
// struct sockaddr_un and env_get.
#ifndef SELINUX64_H
#define SELINUX64_H

#define SE64_FD_BASE 3000
#define SE64_NFD 256
#define SE64_CONN_FD 3500           /* the daemon connection lives above the range that is trapped */
#define SE64_BUF 20480

enum {
    SEOP_INFO = 1, SEOP_CHECK = 6, SEOP_FS_STAT = 20, SEOP_FS_OPEN = 22, SEOP_FS_READ, SEOP_FS_WRITE, SEOP_FS_CLOSE, SEOP_STATUS_FD,
    SEOP_TASK_ADD = 40, SEOP_TASK_DEL, SEOP_TASK_EXISTS, SEOP_TASK_GET, SEOP_TASK_SET, SEOP_TASK_EXEC,
    SEOP_INODE_LABEL = 60, SEOP_INODE_SET_LABEL, SEOP_INODE_CREATE_LABEL, SEOP_INODE_FORGET, SEOP_LOAD_FC, SEOP_CLEAR_FC,
    SEOP_XATTR_GET, SEOP_XATTR_SET, SEOP_XATTR_REMOVE, SEOP_XATTR_LIST,
};

/* g_se (the state) is in selinux64_state.h: do_exec, further up in run64.c, needs it */



/* 2026-12-11 diagnostics: <root>/dev/aemu-se.log (stderr of services is not kept): the lookups of the service manager classes */
static void se_diag(const char *a, const char *b, long v)
{
    char l[400], t[24], *q = l, *d;
    u64 n;
    int fd;
    if (g_rootlen + 16 > 300) return;
    memcpy(q, g_root, g_rootlen); q += g_rootlen; memcpy(q, "/dev/aemu-se.log", 17);
    fd = (int)S4(NR_openat, AT_FDCWD, l, 02101, 0666);
    if (fd < 0) return;
    q = l;
    d = utoa((u64)S0(NR_getpid), t + sizeof t); n = slen(d); memcpy(q, d, n); q += n; *q++ = ' ';
    n = slen(g_exe); if (n > 60) n = 60; memcpy(q, g_exe, n); q += n; *q++ = ' ';
    n = slen(a); if (n > 30) n = 30; memcpy(q, a, n); q += n; *q++ = ' ';
    if (b) { n = slen(b); if (n > 150) n = 150; memcpy(q, b, n); q += n; *q++ = ' '; }
    if (v < 0) { *q++ = '-'; v = -v; }
    d = utoa((u64)v, t + sizeof t); n = slen(d); memcpy(q, d, n); q += n; *q++ = '\n';
    S3(NR_write, fd, l, (u64)(q - l));
    S1(NR_close, fd);
}
static int se_isdiag(const char *leaf) { return pre(leaf, "class/service_manager") || pre(leaf, "class/hwservice_manager"); }

struct se_fd { u8 used, attr; int h, pid; u64 off; char name[12]; };
static struct se_fd g_sefd[SE64_NFD];
static u8 se_req[SE64_BUF], se_rep[SE64_BUF];
static u32 se_wn;                   /* bytes in se_req (the lock is held) */

static void se_lock(void) { while (__atomic_exchange_n(&g_se.lock, 1, __ATOMIC_ACQUIRE)) S0(NR_sched_yield); }
static void se_unlock(void) { __atomic_store_n(&g_se.lock, 0, __ATOMIC_RELEASE); }

// ---------------------------------------------------------------------------------------------------- wire

static void se_raw(const void *d, u64 n) { if (se_wn + n > SE64_BUF) { se_wn = SE64_BUF + 1; return; } memcpy(se_req + se_wn, d, n); se_wn += (u32)n; }
static void se_i(i64 v) { se_raw(&v, 8); }
static void se_blob(const void *d, u64 n) { u32 l = (u32)n; u8 z = 0; se_raw(&l, 4); se_raw(d, n); se_raw(&z, 1); }
static void se_s(const char *s) { if (!s) { u32 l = 0xffffffffu; se_raw(&l, 4); } else se_blob(s, slen(s)); }
/* 2026-12-12: the CPU this request is made on travels in the high half of the op (+1; 0 = unknown): the daemon keeps the AVC
 * statistics of selinuxfs (avc/cache_stats) per CPU, as the kernel does */
static void se_begin(u32 op)
{
    unsigned cpu = 0;
    se_wn = 8;
    if (S3(168 /* getcpu */, (long)&cpu, 0, 0) == 0 && cpu < 0xfffe) op |= (cpu + 1) << 16;
    memcpy(se_req + 4, &op, 4);
}

struct se_rd { const u8 *p; u32 n, pos; int bad; };
static i64 se_ri(struct se_rd *r) { i64 v = 0; if (r->bad || r->pos + 8 > r->n) { r->bad = 1; return 0; } memcpy(&v, r->p + r->pos, 8); r->pos += 8; return v; }

static long se_xfer(int fd, void *b, u64 n, int send) { u8 *p = b; while (n) { long r = send ? S3(NR_write, fd, p, n) : S3(NR_read, fd, p, n); if (r == -4) continue; if (r <= 0) return -1; p += r; n -= (u64)r; } return 0; }

struct se_iov { void *base; u64 len; };
struct se_msg { void *name; u32 namelen; u32 pad0; struct se_iov *iov; u64 iovlen; void *ctl; u64 ctllen; u32 flags; u32 pad1; };

/* the first read of a reply, taking a descriptor that comes with it */
static long se_recv_fd(int fd, void *b, u64 n, int *got)
{
    u8 *p = b;
    while (n) {
        struct se_iov v = { p, n };
        u64 ctl[4] = { 0 };
        struct se_msg m = { 0, 0, 0, &v, 1, ctl, sizeof ctl, 0, 0 };
        long r = S3(NR_recvmsg, fd, &m, 0x40000000 /*MSG_CMSG_CLOEXEC*/);
        if (r == -4) continue;
        if (r <= 0) return -1;
        if (m.ctllen >= 20 && ctl[1] == (1 | (1UL << 32)) /* SOL_SOCKET, SCM_RIGHTS */ && got) *got = *(int *)&ctl[2];
        p += r; n -= (u64)r;
    }
    return 0;
}

static int se_connect(void)
{
    struct sockaddr_un sa;
    long s = S3(NR_socket, 1, 1 | 0x80000 /*SOCK_STREAM|SOCK_CLOEXEC*/, 0), hi;
    u64 pl = slen(g_se.sock);
    if (s < 0) return -1;
    sa.family = 1;
    memcpy(sa.path, g_se.sock, pl + 1);
    if (S3(NR_connect, s, &sa, 2 + pl + 1) < 0) { S1(NR_close, s); return -1; }
    hi = S3(NR_fcntl, s, 1030 /*F_DUPFD_CLOEXEC*/, SE64_CONN_FD);      /* out of the guest's way; below a small RLIMIT_NOFILE: stays */
    if (hi >= 0) { S1(NR_close, s); s = hi; }
    return (int)s;
}

/*
 * Added 2026-12-11: is fd our connection to the daemon? The guest has to see it as /dev/null (fstat, readlink of
 * /proc/self/fd): zygote looks at every descriptor before a fork and aborts on a socket with no name ("Unable to get
 * socket name"). It then puts a real /dev/null on that number in the child, which connects again (se_call).
 */
static int se_own_conn(long fd)
{
    struct kstat st;
    if (!g_se.on || g_se.fd < 0 || fd != g_se.fd) return 0;
    return S2(NR_fstat, fd, &st) == 0 && (st.st_mode & 0170000) == 0140000;     /* S_IFSOCK: still ours */
}

/* One request built by se_begin/se_i/se_s. Returns the daemon's rc (or -EIO); *pl: the payload in se_rep. The lock is held. */
static long se_call(const u8 **pl, u32 *pln, int *fdp)
{
    u32 total, len;
    i64 rc;
    int me = (int)S0(NR_getpid);

    if (pl) *pl = 0;
    if (pln) *pln = 0;
    if (se_wn > SE64_BUF) return -90;                           /* EMSGSIZE */
    total = se_wn - 4;
    memcpy(se_req, &total, 4);
    for (int attempt = 0; attempt < 2; attempt++) {
        if (g_se.fd >= 0 && g_se.cpid != me) { S1(NR_close, g_se.fd); g_se.fd = -1; }   /* forked: a connection of our own */
        if (g_se.fd < 0) { g_se.fd = se_connect(); g_se.cpid = me; if (g_se.fd < 0) return -111; }
        if (se_xfer(g_se.fd, se_req, se_wn, 1) ||
            (fdp ? se_recv_fd(g_se.fd, &len, 4, fdp) : se_xfer(g_se.fd, &len, 4, 0)) || len < 8 || len > SE64_BUF) {
            S1(NR_close, g_se.fd); g_se.fd = -1;
            continue;                                           /* the daemon may have restarted: one more try */
        }
        if (se_xfer(g_se.fd, se_rep, len, 0)) { S1(NR_close, g_se.fd); g_se.fd = -1; return -5; }
        memcpy(&rc, se_rep, 8);
        if (pl) *pl = se_rep + 8;
        if (pln) *pln = len - 8;
        return (long)rc;
    }
    return -5;
}

// ---------------------------------------------------------------------------------------------------- tasks

/*
 * This process is a task of the daemon: after a fork the child of its parent, a program the app started a child of init.
 *
 * Changed 2026-12-12: g_se is shared memory for a vfork child (Runtime.exec, posix_spawn), so g_se.pid can name our own child
 * here, not our parent. It used to be taken for the parent and this process was added again from it: an app got the context of
 * init, or of the program it had started ("u:r:aemu_service:s0", Duck Detector's "Abnormal root context"). A task the daemon
 * already has is now never added again (it drops a reused pid itself), and the parent is asked of the kernel first.
 */
static int se_exists(int pid) { se_begin(SEOP_TASK_EXISTS); se_i(pid); return se_call(0, 0, 0) > 0; }

static void se_task(void)
{
    int me = (int)S0(NR_getpid), last = g_se.pid;

    if (last == me) return;
    se_lock();
    if (!se_exists(me)) {
        /* A process nobody registered yet (a child that forked and exec'd at once never trapped a call that registers it) is
         * a child of the process that started it, as in the kernel, and inherits its domain: an app's child that ran as
         * "init" was refused its exec by an enforcing policy. Without a registered parent, init. */
        int pp = (int)S0(173 /* getppid, aarch64 */), from = 1;
        if (pp > 1 && se_exists(pp)) from = pp;
        else if (last > 1 && se_exists(last)) from = last;          /* the parent is gone: the one we were forked with */
        se_begin(SEOP_TASK_ADD); se_i(me); se_i(from); se_call(0, 0, 0);
    }
    g_se.pid = me;                                                  /* only now: other threads must find the task */
    se_unlock();
}

/* the filesystem a guest path is on, as the policy knows it (genfscon / fs_use) */
static void se_fs_of(const char *g, const char **type, const char **inner, char *buf, u64 cap)
{
    static const struct { const char *prefix, *type; } fs[] = {
        { "/sys/fs/selinux", "selinuxfs" }, { "/sys/fs/cgroup", "cgroup" }, { "/sys/kernel/debug", "debugfs" },
        { "/proc", "proc" }, { "/sys", "sysfs" }, { "/dev/pts", "devpts" }, { "/dev", "tmpfs" },
    };
    *type = "ext4";
    *inner = 0;
    for (u64 i = 0; i < sizeof fs / sizeof fs[0]; i++) {
        u64 n = slen(fs[i].prefix);
        if (pre(g, fs[i].prefix) && (g[n] == 0 || g[n] == '/')) {
            const char *r = g[n] ? g + n : "/";
            u64 l = slen(r);
            if (l >= cap) l = cap - 1;
            memcpy(buf, r, l); buf[l] = 0;
            *type = fs[i].type;
            *inner = buf;
            return;
        }
    }
}

/* an inode as the daemon wants it (path, mode, dev, ino, fstype, fspath) */
static void se_inode(const char *gpath, const struct kstat *st)
{
    static char inner[PATH_MAX];
    const char *type, *in;
    se_fs_of(gpath, &type, &in, inner, sizeof inner);
    se_s(gpath); se_i(st->st_mode); se_i((i64)st->st_dev); se_i((i64)st->st_ino); se_s(type); se_s(in);
}

/* the guest path of a host path inside the image (or NULL) */
static const char *se_guest_of(const char *host)
{
    if (!pre(host, g_root)) return 0;
    host += g_rootlen;
    return *host == '/' ? host : (*host ? 0 : "/");
}

/*
 * Start of a program (run64's main, with the guest path of the program): register, then the domain transition of the
 * program's file label. An enforcing policy that denies it: the program does not run (126), as a failed exec would.
 */
static void se64_start(const char *gexe)
{
    static char host[PATH_MAX + 600];
    struct kstat st;
    long rc;
    int me;

    if (!g_se.on || !gexe || gexe[0] != '/') return;
    if (pre(gexe, "/system/bin/servicemanager") || pre(gexe, "/system/bin/hwservicemanager")) se_diag("start", 0, g_se.on);
    se_task();
    me = (int)S0(NR_getpid);
    u64 gl = slen(gexe);
    if (g_rootlen + gl + 1 > sizeof host) return;
    memcpy(host, g_root, g_rootlen); memcpy(host + g_rootlen, gexe, gl + 1);
    if (S4(NR_newfstatat, AT_FDCWD, host, &st, 0) != 0) return;
    se_lock();
    static char label[512];
    se_begin(SEOP_INODE_LABEL); se_inode(gexe, &st);
    const u8 *pl; u32 pn;
    rc = se_call(&pl, &pn, 0);
    if (rc > 0 && pn >= (u32)rc && rc < (long)sizeof label) {
        memcpy(label, pl, (u64)rc);
        se_begin(SEOP_TASK_EXEC); se_i(me); se_i(0); se_s(label);
        rc = se_call(0, 0, 0);
    } else rc = 0;
    se_unlock();
    if (rc == -13) {                                            /* EACCES */
        say("aemu64-selinux: "); say(gexe); say(": exec denied by the policy\n");
        S1(NR_exit_group, 126);
    }
}

/*
 * Added 2026-12-11: a 32-bit program. qemu runs it, but the daemon has to know the process: hwservicemanager and servicemanager
 * ask for the context of every client, and a pid without one is refused (every 32-bit HAL failed to register). Register it and
 * apply its exec transition before qemu takes over.
 *
 * Changed 2026-12-12: interception stays on. It used to be switched off here, so a 32-bit program's libselinux found no
 * selinuxfs and a write to attr/current went into a throwaway memfd: every 32-bit app stayed u:r:zygote:s0 and was refused
 * "find activity" (Chrome, NullPointerException in ActivityThread.attach). qemu's system calls are trapped like any other
 * program's, so a 32-bit program gets the same SELinux as a 64-bit one.
 */
static void se32_register(const char *gexe)
{
    se64_start(gexe);
    if (g_se.fd >= 0) { S1(NR_close, g_se.fd); g_se.fd = -1; }
}

// ---------------------------------------------------------------------------------------------------- descriptors

static long se_newfd(const char *name, int attr, int h, int pid, const char *an, long flags)
{
    long m = S2(NR_memfd_create, name, 1 /*MFD_CLOEXEC*/), f;

    if (m < 0) return m;
    f = S3(NR_fcntl, m, 1030 /*F_DUPFD_CLOEXEC*/, SE64_FD_BASE);
    S1(NR_close, m);
    if (f < 0) return f;
    if (f >= SE64_FD_BASE + SE64_NFD) { S1(NR_close, f); return -24; }       /* EMFILE */
    if (!(flags & 0x80000)) S3(NR_fcntl, f, 2 /*F_SETFD*/, 0);
    struct se_fd *e = &g_sefd[f - SE64_FD_BASE];
    memset(e, 0, sizeof *e);
    e->used = 1; e->attr = (u8)attr; e->h = h; e->pid = pid;
    if (an) { u64 l = slen(an); if (l > 11) l = 11; memcpy(e->name, an, l); }
    return f;
}

static struct se_fd *se_slot(long fd)
{
    if (!g_se.on || fd < SE64_FD_BASE || fd >= SE64_FD_BASE + SE64_NFD) return 0;
    return g_sefd[fd - SE64_FD_BASE].used ? &g_sefd[fd - SE64_FD_BASE] : 0;
}

/* /proc/{self,thread-self,<pid>,self/task/<tid>}/attr/<name>: 0 = not one; else the pid (0: this process) via *pid */
static int se_attr_path(const char *p, int *pid, const char **name)
{
    const char *a;
    int v = 0;
    if (!pre(p, "/proc/")) return 0;
    for (a = p + 6; *a; a++) if (a[0] == '/' && a[1] == 'a' && pre(a, "/attr/")) break;
    if (!*a) return 0;
    *name = a + 6;
    if (!(seq(*name, "current") || seq(*name, "exec") || seq(*name, "fscreate") || seq(*name, "keycreate") ||
          seq(*name, "sockcreate") || seq(*name, "prev"))) return 0;
    p += 6;
    if (pre(p, "self/task/") || pre(p, "thread-self/") || pre(p, "self/")) { *pid = 0; return 1; }
    if (*p < '0' || *p > '9') return 0;
    for (; *p >= '0' && *p <= '9'; p++) v = v * 10 + (*p - '0');
    *pid = v == (int)S0(NR_getpid) ? 0 : v;
    return 1;
}

/*
 * Added 2026-12-12: the inodes of /proc/<pid> (and /proc/self, /proc/thread-self once followed, /proc/<pid>/task/<tid> and the
 * entries made for the task) carry the SID of the task they describe: selinux_task_to_inode() in the kernel, run by
 * proc_pid_make_inode(). getfilecon("/proc/self") is therefore the process's own context ("u:r:untrusted_app:s0:c100,..."), which
 * the app zygote of an app's own SELinux check compares with /proc/self/attr/current ("Carrier /proc/self context did not match").
 * It was answered by genfscon instead ("u:object_r:proc:s0"). Not the task's: the symlinks /proc/self and /proc/thread-self
 * themselves (a no-follow call), and what is made by the proc filesystem itself (/proc/<pid>/net/...).
 * Returns 1 if p is such a path; *pid is the pid (0: this process).
 */
static int se_proc_task_path(const char *p, int nofollow, int *pid)
{
    const char *q;
    int v = 0;

    if (!p || !pre(p, "/proc/")) return 0;
    q = p + 6;
    if (pre(q, "thread-self") && (q[11] == 0 || q[11] == '/')) { q += 11; *pid = 0; if (nofollow && (!*q || (q[0] == '/' && !q[1]))) return 0; }
    else if (pre(q, "self") && (q[4] == 0 || q[4] == '/')) { q += 4; *pid = 0; if (nofollow && (!*q || (q[0] == '/' && !q[1]))) return 0; }
    else if (*q >= '1' && *q <= '9') {
        for (; *q >= '0' && *q <= '9'; q++) v = v * 10 + (*q - '0');
        if (*q && *q != '/') return 0;
        *pid = v == (int)S0(NR_getpid) ? 0 : v;
    } else return 0;
    while (*q == '/') q++;
    if (pre(q, "net") && (q[3] == 0 || q[3] == '/')) return 0;
    return 1;
}

/* openat of a guest path: returns 1 if handled, the descriptor or -errno in *res */
static int se64_open(const char *gp, long flags, long *res)
{
    const char *name;
    int pid;

    if (!g_se.on || !gp) return 0;
    if (se_attr_path(gp, &pid, &name)) {
        se_task();
        *res = se_newfd("aemu-attr", 1, 0, pid, name, flags);
        return 1;
    }
    if (pre(gp, "/sys/fs/selinux/") && gp[16]) {
        const char *leaf = gp + 16;
        const u8 *pl;
        u32 pn;
        long rc;
        int isdir;

        while (*leaf == '/') leaf++;
        if (!*leaf) return 0;
        se_lock();
        se_begin(SEOP_FS_STAT); se_s(leaf);
        rc = se_call(&pl, &pn, 0);
        isdir = 0;
        if (rc == 0 && pn >= 8) { struct se_rd r = { pl, pn, 0, 0 }; isdir = (int)se_ri(&r); }
        se_unlock();
        if (se_isdiag(leaf)) se_diag("stat", leaf, rc == 0 ? (isdir ? 1000 : 2000) : rc);
        if (rc == -2) { *res = -2; return 1; }
        if (rc != 0) {                                          /* 2026-12-11: never fall back to the empty placeholder file:  */
            static int said;                                    /* libselinux read "" from class/<c>/index = "Unknown class"   */
            if (said++ < 8) { say("aemu64-selinux: stat of "); say(gp); say(" failed\n"); }
            *res = rc < 0 ? rc : -5;                            /* the daemon's error (EIO if it was not reachable) */
            return 1;
        }
        if (isdir) return 0;                                    /* directories are the image's (placeholders) */
        if (seq(leaf, "status")) {                              /* the page every process maps */
            char l[40], *q = l;
            int fd = -1;
            se_lock();
            if (g_se.sfd < 0) { se_begin(SEOP_STATUS_FD); if (se_call(0, 0, &fd) > 0 && fd >= 0) g_se.sfd = fd; }
            se_unlock();
            if (g_se.sfd < 0) { *res = -19; return 1; }         /* ENODEV */
            (void)l; (void)q;
            /*
             * Changed 2026-12-12: the guest gets a descriptor of the reserved range (an empty memfd, h == -2) instead of a
             * second descriptor of the daemon's page, so that the filter traps its mmap (see se64_status_mmap): the real
             * node maps one page from offset 0, read-only, and refuses everything else.
             */
            *res = se_newfd("aemu-status", 0, -2, 0, 0, flags);
            return 1;
        }
        se_task();
        se_lock();
        se_begin(SEOP_FS_OPEN); se_i((i64)S0(NR_getpid)); se_i((flags & 3) != 0); se_s(leaf);
        rc = se_call(0, 0, 0);
        se_unlock();
        *res = rc < 0 ? rc : se_newfd("aemu-sefs", 0, (int)rc, 0, se_isdiag(leaf) ? "D" : 0, flags);
        if (se_isdiag(leaf)) se_diag("open", leaf, *res);
        if (rc >= 0 && *res < 0) {                              /* no descriptor for it: let the daemon forget the handle */
            se_lock(); se_begin(SEOP_FS_CLOSE); se_i(rc); se_call(0, 0, 0); se_unlock();
        }
        return 1;
    }
    return 0;
}

static long se64_read(struct se_fd *e, void *buf, u64 n)
{
    const u8 *pl;
    u32 pn;
    long rc;

    if (n > 8192) n = 8192;
    if (e->h == -2) {                                           /* the status page: read from the daemon's memfd at our offset */
        if (g_se.sfd < 0) return -19;
        rc = S4(67 /* pread64 */, g_se.sfd, buf, n, e->off);
        if (rc > 0) e->off += (u64)rc;
        return rc;
    }
    se_task();
    se_lock();
    if (e->attr) {
        se_begin(SEOP_TASK_GET); se_i(e->pid ? e->pid : (i64)S0(NR_getpid)); se_s(e->name);
        rc = se_call(&pl, &pn, 0);
        if (rc > 0 && pn >= (u32)rc) {
            if (e->off >= (u64)rc) rc = 0;
            else { u64 k = (u64)rc - e->off; if (k > n) k = n; memcpy(buf, pl + e->off, k); e->off += k; rc = (long)k; }
        }
        se_unlock();
        return rc;
    }
    se_begin(SEOP_FS_READ); se_i(e->h); se_i((i64)n); se_i((i64)e->off);
    rc = se_call(&pl, &pn, 0);
    if (rc > 0 && pn >= (u32)rc) { memcpy(buf, pl, (u64)rc); e->off += (u64)rc; }
    se_unlock();
    if (e->name[0] == 'D') se_diag("read", 0, rc);
    return rc;
}

static long se64_write(struct se_fd *e, const void *buf, u64 n)
{
    long rc;

    if (e->h == -2) return -22;                                 /* status has no write operation: EINVAL */
    if (n > 12000) return -27;                                  /* EFBIG: a policy is loaded by the daemon, not by a guest write */
    se_task();
    se_lock();
    if (e->attr) {
        int me = (int)S0(NR_getpid);
        if (e->pid) { se_unlock(); return -13; }
        se_begin(SEOP_TASK_SET); se_i(me); se_i(me); se_s(e->name); se_blob(buf, n);
        rc = se_call(0, 0, 0);
    } else {
        se_begin(SEOP_FS_WRITE); se_i(e->h); se_i(0); se_blob(buf, n);
        rc = se_call(0, 0, 0);
        if (rc >= 0) e->off = 0;                                /* the answer to a request is read from its start */
    }
    se_unlock();
    return rc;
}

static void se64_close(long fd)
{
    struct se_fd *e = se_slot(fd);
    if (!e) return;
    if (!e->attr && e->h >= 0) { se_lock(); se_begin(SEOP_FS_CLOSE); se_i(e->h); se_call(0, 0, 0); se_unlock(); }
    e->used = 0;
}

/*
 * Added 2026-12-12: mmap of the status descriptor, as sel_mmap_handle_status answers it (the page every process maps for
 * selinux_status_*): offset 0 and exactly one page, else EIO; a writable mapping EPERM (a writable MAP_SHARED of a read-only
 * open is EACCES before that); and the mapping can never be made writable later. The daemon's page is mapped through a
 * read-only open of it as a MAP_SHARED mapping (a private one could be mprotect()ed writable). Returns 1 if fd is the status.
 */
static int se64_status_mmap(const long *a, long *res)
{
    struct se_fd *e = se_slot(a[4]);
    char l[40], *q = l, t[24], *d;
    long fd, r;

    if (!e || e->h != -2) return 0;
    if (a[1] == 0 || (a[5] & 4095)) { *res = -22; return 1; }                           /* EINVAL */
    if ((a[3] & 3) == 1 && (a[2] & 2)) { *res = -13; return 1; }                        /* EACCES: MAP_SHARED + PROT_WRITE on a read-only open */
    if ((u64)a[5] != 0 || (u64)a[1] != 4096) { *res = -5; return 1; }                   /* EIO */
    if (a[2] & 2) { *res = -1; return 1; }                                              /* EPERM */
    if (g_se.sfd < 0) { *res = -19; return 1; }
    memcpy(q, "/proc/self/fd/", 14); q += 14;
    d = utoa((u64)g_se.sfd, t + sizeof t); memcpy(q, d, slen(d) + 1);
    fd = S4(NR_openat, AT_FDCWD, l, 0 | 0x80000 /*O_RDONLY|O_CLOEXEC*/, 0);
    if (fd < 0) { *res = fd; return 1; }
    r = S6(NR_mmap, a[0], a[1], a[2] & 1 /*PROT_READ only*/, (a[3] & ~3L) | 1 /*MAP_SHARED*/, fd, 0);
    S1(NR_close, fd);
    *res = r;
    return 1;
}

/*
 * Added 2026-12-12: dir { read open } for the app zygote, on what openat() has just opened (opendir). The phone's kernel does
 * not know the firmware's policy, so the open itself succeeds; an enforcing SELinux would have refused it: the app zygote may
 * not list /mnt (tmpfs), which Duck Detector's "App zygote mount permissions" check tries. Only this domain is judged: the
 * other per-open checks of a kernel are not emulated. /proc and /sys are left out (their labels here are not exact enough to
 * refuse on, and the app zygote lists /proc/self/fd before every fork). Returns fd, or -EACCES with fd closed.
 */
static long se64_dir_check(long fd, const char *path, long flags)
{
    static char host[PATH_MAX + 600], link[48], ctx[512], label[512];
    struct kstat st;
    const char *g;
    const u8 *pl;
    u32 pn;
    long rc, k;

    if (fd < 0 || !g_se.on || !g_se.mode || g_uid < 10000 || (flags & 010000000 /*O_PATH*/)) return fd;
    if (S2(NR_fstat, fd, &st) != 0 || (st.st_mode & 0170000) != 0040000) return fd;
    /* /proc and /sys are left before the daemon is asked anything: a vfork child lists /proc/self/fd before its exec */
    if (path && (pre(path, "/proc") || pre(path, "/sys"))) return fd;
    se_task();
    se_lock();
    se_begin(SEOP_TASK_GET); se_i((i64)S0(NR_getpid)); se_s("current");
    rc = se_call(&pl, &pn, 0);
    if (rc <= 0 || rc >= (long)sizeof ctx || pn < (u32)rc) goto out;
    memcpy(ctx, pl, (u64)rc); ctx[rc] = 0;
    if (!pre(ctx, "u:r:app_zygote:")) goto out;
    {
        char t[24], *d = utoa((u64)fd, t + sizeof t);
        memcpy(link, "/proc/self/fd/", 14); memcpy(link + 14, d, slen(d) + 1);
    }
    k = S4(NR_readlinkat, AT_FDCWD, link, host, sizeof host - 1);
    if (k <= 0) goto out;
    host[k] = 0;
    g = se_guest_of(host);
    if (!g) g = path && path[0] == '/' ? path : 0;              /* a directory the engine keeps outside the image */
    if (!g || pre(g, "/proc") || pre(g, "/sys")) goto out;
    se_begin(SEOP_INODE_LABEL); se_inode(g, &st);
    rc = se_call(&pl, &pn, 0);
    if (rc <= 0 || rc >= (long)sizeof label || pn < (u32)rc) goto out;
    memcpy(label, pl, (u64)rc); label[rc] = 0;
    se_begin(SEOP_CHECK); se_s(ctx); se_s(label); se_s("dir"); se_s("read open"); se_s(0);
    rc = se_call(0, 0, 0);                                      /* logs the avc; 0 as well when the domain is permissive */
    se_unlock();
    if (rc == -13 /*EACCES*/) { S1(NR_close, fd); return -13; }
    return fd;
out:
    se_unlock();
    return fd;
}

// ---------------------------------------------------------------------------------------------------- xattrs, peers

/*
 * The security.* attributes of a file. nr: any of the twelve xattr calls; gpath is the guest path (NULL: the descriptor a[0],
 * a path by /proc/self/fd), host the translated path (path calls), a the call's arguments. Returns 1 if handled.
 */
static int se64_xattr(long nr, const char *gpath, const char *host, const long *a, long *res)
{
    static char hb[PATH_MAX + 64], link[48];
    struct kstat st;
    const char *g = gpath, *name = (nr == NR_listxattr || nr == NR_llistxattr || nr == 13) ? 0 : (const char *)a[1];
    int fdcall = nr == 7 || nr == 10 || nr == 13 || nr == 16;
    long rc;
    const u8 *pl;
    u32 pn;

    if (!g_se.on) return 0;
    if (name && !pre(name, "security.")) return 0;             /* user.* and the rest: as before */
    if (!name && !(nr == NR_listxattr || nr == NR_llistxattr || nr == 13)) return 0;
    se_task();
    if (fdcall) {
        char *q = link;
        memcpy(q, "/proc/self/fd/", 14); q += 14;
        { char t[24], *d = utoa((u64)a[0], t + sizeof t); memcpy(q, d, slen(d) + 1); }
        long k = S4(NR_readlinkat, AT_FDCWD, link, hb, sizeof hb - 1);
        if (k <= 0) return 0;
        hb[k] = 0;
        host = hb;
        g = se_guest_of(hb);
        if (S4(NR_newfstatat, a[0], "", &st, 0x1000 /*AT_EMPTY_PATH*/) != 0) return 0;
    } else {
        if (!host || !g) return 0;
        if (S4(NR_newfstatat, AT_FDCWD, host, &st, (nr == NR_lsetxattr || nr == NR_lgetxattr || nr == NR_llistxattr || nr == NR_lremovexattr) ? 0x100 : 0) != 0) return 0;
    }
    if (!g) g = "/";
    se_lock();
    switch (nr) {
    case NR_getxattr: case NR_lgetxattr: case 10: {
        u64 size = (u64)a[3];
        int tpid;
        if (seq(name, "security.selinux") && se_proc_task_path(fdcall ? host : gpath, nr == NR_lgetxattr, &tpid)) {
            se_begin(SEOP_TASK_GET); se_i(tpid ? tpid : (i64)S0(NR_getpid)); se_s("current");
            rc = se_call(&pl, &pn, 0);
            if (rc > 0 && pn >= (u32)rc) {
                if (size) { if ((u64)rc > size) rc = -34; else memcpy((void *)a[2], pl, (u64)rc); }
                break;
            }
            /* a task the daemon does not know: the file's own label, as before */
        }
        se_begin(SEOP_XATTR_GET); se_inode(g, &st); se_s(name); se_i((i64)(size > 4096 ? 4096 : size));
        rc = se_call(&pl, &pn, 0);
        if (rc > 0 && size) { if ((u64)rc > size) rc = -34; else memcpy((void *)a[2], pl, (u64)rc); }
        break;
    }
    case NR_setxattr: case NR_lsetxattr: case 7: {
        u64 size = (u64)a[3];
        if (size > 4096) { rc = -7; break; }                     /* E2BIG */
        if (seq(name, "security.selinux")) { se_begin(SEOP_INODE_SET_LABEL); se_i((i64)S0(NR_getpid)); se_inode(g, &st); se_blob((const void *)a[2], size); }
        else { se_begin(SEOP_XATTR_SET); se_inode(g, &st); se_s(name); se_blob((const void *)a[2], size); }
        rc = se_call(0, 0, 0);
        break;
    }
    case NR_removexattr: case NR_lremovexattr: case 16:
        se_begin(SEOP_XATTR_REMOVE); se_inode(g, &st); se_s(name);
        rc = se_call(0, 0, 0);
        break;
    default: {                                                   /* list: the daemon's names; the other namespaces are the phone's */
        u64 size = (u64)a[2];
        se_begin(SEOP_XATTR_LIST); se_inode(g, &st); se_i((i64)(size > 4096 ? 4096 : size));
        rc = se_call(&pl, &pn, 0);
        if (rc > 0 && size) { if ((u64)rc > size) rc = -34; else memcpy((void *)a[1], pl, (u64)rc); }
        break;
    }
    }
    se_unlock();
    *res = rc;
    return 1;
}

/* SO_PEERSEC: the context of the process on the other end (the peer's own, as init-less sockets have no label of their own) */
static long se64_peersec(long fd, char *val, u32 *len)
{
    struct { u32 pid, uid, gid; } cr;
    u32 cl = sizeof cr;
    char ctx[512];
    long rc;
    const u8 *pl;
    u32 pn;

    if (S5(NR_getsockopt, fd, 1, 17 /*SO_PEERCRED*/, &cr, &cl) < 0) return -92;      /* ENOPROTOOPT */
    se_task();
    se_lock();
    se_begin(SEOP_TASK_GET); se_i(cr.pid); se_s("current");
    rc = se_call(&pl, &pn, 0);
    if (rc > 0 && rc < (long)sizeof ctx && pn >= (u32)rc) memcpy(ctx, pl, (u64)rc);
    else { memcpy(ctx, "u:r:init:s0", 12); rc = 12; }
    se_unlock();
    if (*len < (u32)rc) { *len = (u32)rc; return -34; }
    memcpy(val, ctx, (u64)rc);
    *len = (u32)rc;
    return 0;
}

/*
 * 2026-12-11: the context of a process by its pid, from the daemon: the sender of a binder transaction (bclient.c hands it to
 * the receiver as BR_TRANSACTION_SEC_CTX; it was "u:r:su:s0" for everybody, so servicemanager, hwservicemanager and
 * keystore2 judged system_server, the HALs and every app as su and an enforcing policy refused them all). Returns the length with
 * the NUL, or 0 when the daemon cannot say.
 */
static long se64_pid_ctx(int pid, char *out, unsigned cap)
{
    long rc;
    const u8 *pl;
    u32 pn;

    if (!g_se.on || pid <= 0) return 0;
    se_task();
    se_lock();
    se_begin(SEOP_TASK_GET); se_i(pid); se_s("current");
    rc = se_call(&pl, &pn, 0);
    if (rc > 1 && (unsigned long)rc <= cap && pn >= (u32)rc) memcpy(out, pl, (u64)rc); else rc = 0;
    se_unlock();
    if (rc > 0 && out[rc - 1]) { if ((unsigned long)rc >= cap) rc = 0; else out[rc++] = 0; }
    return rc;
}

/* from the environment at start: AEMU64_SELINUX_SOCK (the daemon), AEMU64_SELINUX_MODE (run64.c reads them with env_get) */
static void se64_set(const char *s, const char *m)
{
    if (s && s[0] && slen(s) < sizeof g_se.sock && !(m && seq(m, "disabled"))) {
        memcpy(g_se.sock, s, slen(s) + 1);
        g_se.mode = m && seq(m, "enforcing");
        g_se.on = 1;
    }
}

#endif
