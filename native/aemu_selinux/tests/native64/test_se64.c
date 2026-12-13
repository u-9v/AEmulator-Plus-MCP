// SPDX-License-Identifier: GPL-2.0-or-later
// selinux64.h (the freestanding client of the native engine) built for the host: the aarch64 system call numbers the header
// uses are mapped to x86-64 ones, the rest of run64's prelude is stubbed. Checks the protocol, the descriptor logic, the fd
// passing and the handlers against a running aemuseld. Usage: test_se64 <sock> <root> <enforcing|permissive>
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

typedef unsigned long u64; typedef long i64; typedef unsigned int u32; typedef unsigned short u16; typedef unsigned char u8;
enum {
    NR_fcntl = 25, NR_openat = 56, NR_close = 57, NR_read = 63, NR_write = 64, NR_readlinkat = 78, NR_newfstatat = 79, NR_fstat = 80,
    NR_exit_group = 94, NR_sched_yield = 124, NR_getpid = 172, NR_socket = 198, NR_connect = 203, NR_getsockopt = 209,
    NR_recvmsg = 212, NR_memfd_create = 279, NR_listxattr = 11, NR_llistxattr = 12, NR_getxattr = 8, NR_lgetxattr = 9,
    NR_setxattr = 5, NR_lsetxattr = 6, NR_removexattr = 14, NR_lremovexattr = 15, NR_mmap = 222, NR_getppid = 173,
};
#define AT_FDCWD (-100)
#define PATH_MAX 4096
struct kstat { u64 st_dev, st_ino; u32 st_mode, st_nlink, st_uid, st_gid; u64 st_rdev, __pad1; i64 st_size; int st_blksize, __pad2; i64 st_blocks; i64 at, atn, mt, mtn, ct, ctn; u32 __u4, __u5; };
struct sockaddr_un { u16 family; char path[108]; };

static long sc(long nr, long a, long b, long c, long d, long e, long f)
{
    switch (nr) {
    case NR_fcntl: return syscall(SYS_fcntl, a, b, c);
    case NR_openat: return syscall(SYS_openat, a, b, c, d);
    case NR_close: return syscall(SYS_close, a);
    case NR_read: return syscall(SYS_read, a, b, c);
    case NR_write: return syscall(SYS_write, a, b, c);
    case NR_readlinkat: return syscall(SYS_readlinkat, a, b, c, d);
    case NR_newfstatat: {
        struct stat st; int rc = (d & 0x1000) ? fstat((int)a, &st) : ((d & 0x100) ? lstat((const char *)b, &st) : stat((const char *)b, &st));
        if (rc) return -errno;
        struct kstat *k = (struct kstat *)c; memset(k, 0, sizeof *k);
        k->st_dev = st.st_dev; k->st_ino = st.st_ino; k->st_mode = st.st_mode; k->st_size = st.st_size;
        return 0;
    }
    case NR_fstat: {
        struct stat st; if (fstat((int)a, &st)) return -errno;
        struct kstat *k = (struct kstat *)b; memset(k, 0, sizeof *k); k->st_dev = st.st_dev; k->st_ino = st.st_ino; k->st_mode = st.st_mode; k->st_size = st.st_size; return 0;
    }
    case NR_exit_group: _exit((int)a);
    case NR_sched_yield: return syscall(SYS_sched_yield);
    case NR_getpid: return syscall(SYS_getpid);
    case NR_getppid: return syscall(SYS_getppid);
    case 168: { unsigned cpu, node; long r = syscall(SYS_getcpu, &cpu, &node, 0); if (r == 0) *(unsigned *)a = cpu; return r ? -errno : 0; }   /* getcpu (aarch64): se_begin tags the request */
    case NR_socket: return syscall(SYS_socket, a, b, c);
    case NR_connect: return syscall(SYS_connect, a, b, c);
    case NR_getsockopt: return syscall(SYS_getsockopt, a, b, c, d, e);
    case NR_recvmsg: return syscall(SYS_recvmsg, a, b, c);
    case NR_memfd_create: return syscall(SYS_memfd_create, a, b);
    case NR_mmap: { void *m = mmap((void *)a, (size_t)b, (int)c, (int)d, (int)e, (off_t)f); return m == MAP_FAILED ? -errno : (long)m; }
    }
    fprintf(stderr, "unmapped syscall %ld\n", nr); abort();
}
#define S0(n) sc(n, 0, 0, 0, 0, 0, 0)
#define S1(n, a) sc(n, (long)(a), 0, 0, 0, 0, 0)
#define S2(n, a, b) sc(n, (long)(a), (long)(b), 0, 0, 0, 0)
#define S3(n, a, b, c) sc(n, (long)(a), (long)(b), (long)(c), 0, 0, 0)
#define S4(n, a, b, c, d) sc(n, (long)(a), (long)(b), (long)(c), (long)(d), 0, 0)
#define S5(n, a, b, c, d, e) sc(n, (long)(a), (long)(b), (long)(c), (long)(d), (long)(e), 0)
#define S6(n, a, b, c, d, e, f) sc(n, (long)(a), (long)(b), (long)(c), (long)(d), (long)(e), (long)(f))
static u64 slen(const char *s) { return strlen(s); }
static int seq(const char *a, const char *b) { return strcmp(a, b) == 0; }
static int pre(const char *s, const char *p) { return strncmp(s, p, strlen(p)) == 0; }
static void say(const char *s) { fputs(s, stderr); }
static char *utoa(u64 v, char *end) { *--end = 0; do *--end = (char)('0' + v % 10); while (v /= 10); return end; }
static const char *env_get(char **envp, const char *k) { u64 n = strlen(k); for (; *envp; envp++) if (pre(*envp, k) && (*envp)[n] == '=') return *envp + n + 1; return 0; }
static char g_exe[64] = "test";
static char g_root[512]; static u64 g_rootlen;
static int g_uid = 10100;            /* se64_dir_check judges app uids only */

#include "../../../guest64/selinux64_state.h"
#include "../../../guest64/selinux64.h"

static int fails;
#define CHECK(name, c) do { if (c) printf("ok   %s\n", name); else { printf("FAIL %s (errno %d)\n", name, errno); fails++; } } while (0)

static long openf(const char *p, long flags) { long r; if (!se64_open(p, flags, &r)) return -1000; return r; }
static long rd(long fd, char *b, u64 n) { struct se_fd *e = se_slot(fd); return e ? se64_read(e, b, n) : S3(NR_read, fd, b, n); }
static long wr(long fd, const char *b, u64 n) { struct se_fd *e = se_slot(fd); return e ? se64_write(e, b, n) : S3(NR_write, fd, b, n); }
static long slurp(const char *p, char *b, u64 n) { long fd = openf(p, 0); if (fd < 0) return fd; long r = rd(fd, b, n - 1); if (r >= 0) b[r] = 0; se64_close(fd); S1(NR_close, fd); return r; }
static long txn(const char *p, const char *req, char *rep, u64 n) { long fd = openf(p, 2); if (fd < 0) return fd; long r = wr(fd, req, strlen(req)); if (r >= 0) { r = rd(fd, rep, n - 1); if (r >= 0) rep[r] = 0; } se64_close(fd); S1(NR_close, fd); return r; }

int main(int argc, char **argv)
{
    char b[8192], c2[600];
    int enf = !strcmp(argv[3], "enforcing");
    char *envp[] = { "AEMU64_SELINUX_SOCK=", 0, 0 };
    char sockenv[200]; snprintf(sockenv, sizeof sockenv, "AEMU64_SELINUX_SOCK=%s", argv[1]);
    char modeenv[64]; snprintf(modeenv, sizeof modeenv, "AEMU64_SELINUX_MODE=%s", argv[3]);
    envp[0] = sockenv; envp[1] = modeenv;
    snprintf(g_root, sizeof g_root, "%s", argv[2]); g_rootlen = strlen(g_root);
    se64_set(env_get(envp, "AEMU64_SELINUX_SOCK"), env_get(envp, "AEMU64_SELINUX_MODE"));
    CHECK("env enables daemon mode", g_se.on);

    se64_start("/system/bin/zygote");                 // init -> zygote by the file's label
    long r = slurp("/proc/self/attr/current", b, sizeof b);
    CHECK("current after the exec transition", r > 0 && !strcmp(b, "u:r:zygote:s0"));
    CHECK("attr of thread-self / self/task", slurp("/proc/thread-self/attr/current", b, sizeof b) > 0 && !strcmp(b, "u:r:zygote:s0") &&
          ({ char p[64]; snprintf(p, sizeof p, "/proc/self/task/%d/attr/current", getpid()); slurp(p, b, sizeof b) > 0; }));
    CHECK("not a selinuxfs/attr path: not ours", ({ long x; se64_open("/system/bin/sh", 0, &x) == 0 && se64_open("/proc/self/maps", 0, &x) == 0; }));

    CHECK("enforce", slurp("/sys/fs/selinux/enforce", b, sizeof b) == 1 && b[0] == (enf ? '1' : '0'));
    CHECK("unknown node is ENOENT", openf("/sys/fs/selinux/nonexistent", 0) == -2);
    CHECK("a directory is not ours", openf("/sys/fs/selinux/class", 0) == -1000 && openf("/sys/fs/selinux/booleans", 0) == -1000);
    CHECK("class/process/index", slurp("/sys/fs/selinux/class/process/index", b, sizeof b) > 0);
    int pc = atoi(b);
    snprintf(c2, sizeof c2, "u:r:init:s0 u:r:zygote:s0 %d", pc);
    CHECK("access", txn("/sys/fs/selinux/access", c2, b, sizeof b) > 0 && strtoul(b, NULL, 16) != 0);
    CHECK("context canonicalises", txn("/sys/fs/selinux/context", "u:r:init:s0", b, sizeof b) > 0 && !strncmp(b, "u:r:init:s0", 11));
    CHECK("context rejects an unknown type", txn("/sys/fs/selinux/context", "u:r:nope:s0", b, sizeof b) < 0);
    CHECK("booleans/allow_shell_write", slurp("/sys/fs/selinux/booleans/allow_shell_write", b, sizeof b) > 0 && !strncmp(b, "0 0", 3));
    CHECK("a guest cannot load a policy", ({ long fd = openf("/sys/fs/selinux/load", 2); char big[13000] = { 0 }; fd >= 0 && wr(fd, big, sizeof big) < 0; }));

    long sfd = openf("/sys/fs/selinux/status", 0);
    // 2026-12-12: the guest maps the status page through se64_status_mmap (the trap handler's answer), not through the descriptor
    volatile unsigned *st = MAP_FAILED;
    if (sfd >= 0) { long ma[6] = { 0, 4096, 1 /*PROT_READ*/, 1 /*MAP_SHARED*/, sfd, 0 }, mr = 0; if (se64_status_mmap(ma, &mr) && mr > 0) st = (volatile unsigned *)mr; }
    CHECK("status maps (descriptor passed by the daemon)", st != MAP_FAILED && st[0] == 1 && st[3] == 0);

    // files
    char host[600]; snprintf(host, sizeof host, "%s/system/bin/zygote", g_root);
    char name[] = "security.selinux";
    long a[6] = { 0, (long)name, (long)b, sizeof b, 0, 0 }, res = 0;
    CHECK("getxattr security.selinux", se64_xattr(NR_getxattr, "/system/bin/zygote", host, a, &res) && res > 0 && !strcmp(b, "u:object_r:zygote_exec:s0"));
    char lab[] = "u:object_r:system_file:s0"; long a2[6] = { 0, (long)name, (long)lab, sizeof lab, 0, 0 };
    CHECK(enf ? "setxattr denied (relabelfrom)" : "setxattr allowed (permissive)", se64_xattr(NR_setxattr, "/system/bin/zygote", host, a2, &res) && (enf ? res == -13 : res == 0));
    char other[] = "user.foo"; long a3[6] = { 0, (long)other, (long)b, sizeof b, 0, 0 };
    CHECK("user.* is not ours", se64_xattr(NR_getxattr, "/system/bin/zygote", host, a3, &res) == 0);
    { char l[256]; long a4[6] = { 0, (long)l, sizeof l, 0, 0, 0 };
      CHECK("listxattr has security.selinux", se64_xattr(NR_listxattr, "/system/bin/zygote", host, a4, &res) && res > 0 && memmem(l, res, "security.selinux", 16)); }
    { int fd = open(host, O_RDONLY); char nm[] = "security.selinux"; long a5[6] = { fd, (long)nm, (long)b, sizeof b, 0, 0 };
      CHECK("fgetxattr by descriptor", se64_xattr(10, NULL, NULL, a5, &res) && res > 0 && !strcmp(b, enf ? "u:object_r:zygote_exec:s0" : "u:object_r:system_file:s0")); close(fd); }

    // 2026-12-12: the inodes of /proc/<pid> carry the task's own context (selinux_task_to_inode): getfilecon("/proc/self")
    {
        char pp[64], tp[96], cur[128];
        long ca[6] = { 0, (long)name, (long)b, sizeof b, 0, 0 };
        slurp("/proc/self/attr/current", cur, sizeof cur);
        snprintf(pp, sizeof pp, "/proc/%d", getpid());
        snprintf(tp, sizeof tp, "/proc/self/task/%d", getpid());
        CHECK("getfilecon(/proc/self) is the process's own context", ({ memset(b, 0, sizeof b); se64_xattr(NR_getxattr, "/proc/self", "/proc/self", ca, &res) && res > 0 && !strcmp(b, cur) && !strcmp(b, "u:r:zygote:s0"); }));
        CHECK("getfilecon(/proc/thread-self)", ({ memset(b, 0, sizeof b); se64_xattr(NR_getxattr, "/proc/thread-self", "/proc/thread-self", ca, &res) && res > 0 && !strcmp(b, cur); }));
        CHECK("getfilecon(/proc/<pid>)", ({ memset(b, 0, sizeof b); se64_xattr(NR_getxattr, pp, pp, ca, &res) && res > 0 && !strcmp(b, cur); }));
        CHECK("getfilecon(/proc/self/task/<tid>)", ({ memset(b, 0, sizeof b); se64_xattr(NR_getxattr, tp, tp, ca, &res) && res > 0 && !strcmp(b, cur); }));
        CHECK("getfilecon(/proc/self/attr/current)", ({ char ap[] = "/proc/self/attr/current"; memset(b, 0, sizeof b); se64_xattr(NR_getxattr, ap, ap, ca, &res) && res > 0 && !strcmp(b, cur); }));
        CHECK("size query returns the length", ({ long q[6] = { 0, (long)name, 0, 0, 0, 0 }; se64_xattr(NR_getxattr, "/proc/self", "/proc/self", q, &res) && res == (long)strlen(cur) + 1; }));
        CHECK("small buffer is ERANGE", ({ long q[6] = { 0, (long)name, (long)b, 4, 0, 0 }; se64_xattr(NR_getxattr, "/proc/self", "/proc/self", q, &res) && res == -34; }));
        CHECK("lgetxattr of the /proc/self symlink itself is not the task's", ({ memset(b, 0, sizeof b); long r2 = se64_xattr(NR_lgetxattr, "/proc/self", "/proc/self", ca, &res); !r2 || res <= 0 || strcmp(b, cur) != 0; }));
        CHECK("/proc/self/net is the proc filesystem's", ({ memset(b, 0, sizeof b); long r3 = se64_xattr(NR_getxattr, "/proc/self/net", "/proc/self/net", ca, &res); !r3 || res <= 0 || strcmp(b, cur) != 0; }));
        { int fd = open("/proc/self", O_RDONLY); char nm[] = "security.selinux"; long fa[6] = { fd, (long)nm, (long)b, sizeof b, 0, 0 };
          CHECK("fgetxattr of an open /proc/self", ({ memset(b, 0, sizeof b); se64_xattr(10, NULL, NULL, fa, &res) && res > 0 && !strcmp(b, cur); })); close(fd); }
    }

    // peers
    int sv[2]; socketpair(AF_UNIX, SOCK_STREAM, 0, sv);
    char pc2[128]; u32 pl = sizeof pc2;
    CHECK("SO_PEERSEC", se64_peersec(sv[0], pc2, &pl) == 0 && !strcmp(pc2, "u:r:zygote:s0"));

    // setcon, fork inheritance, the exec attribute
    long fd = openf("/proc/self/attr/current", 1);
    CHECK("setcon to untrusted_app", fd >= 0 && wr(fd, "u:r:untrusted_app:s0", 21) == 21); se64_close(fd); S1(NR_close, fd);
    CHECK("current after setcon", slurp("/proc/self/attr/current", b, sizeof b) > 0 && !strcmp(b, "u:r:untrusted_app:s0"));
    fd = openf("/proc/self/attr/current", 1);
    long w = wr(fd, "u:r:init:s0", 12);
    CHECK(enf ? "setcon back is denied" : "setcon back allowed (permissive)", enf ? w == -13 : w == 12); se64_close(fd); S1(NR_close, fd);
    int ok = 0; pid_t k = fork();
    if (!k) { char t[128]; long n = slurp("/proc/self/attr/current", t, sizeof t); _exit(n > 0 && !strcmp(t, enf ? "u:r:untrusted_app:s0" : "u:r:init:s0") ? 0 : 1); }
    int status; waitpid(k, &status, 0); ok = WIFEXITED(status) && WEXITSTATUS(status) == 0;
    CHECK("forked child (own connection) inherits the context", ok);
    fd = openf("/sys/fs/selinux/enforce", 1);
    w = fd >= 0 ? wr(fd, "0", 1) : -1;
    CHECK(enf ? "an app cannot setenforce" : "setenforce allowed (permissive)", enf ? w == -13 : w == 1); if (fd >= 0) { se64_close(fd); S1(NR_close, fd); }
    CHECK("descriptors are in the reserved range", ({ long f2 = openf("/sys/fs/selinux/mls", 0); int in = f2 >= SE64_FD_BASE && f2 < SE64_FD_BASE + SE64_NFD; se64_close(f2); S1(NR_close, f2); in; }));
    printf(fails ? "%d FAILED\n" : "native64 client: all ok\n", fails);
    return fails != 0;
}
