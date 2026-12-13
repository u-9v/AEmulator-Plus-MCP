// SPDX-License-Identifier: GPL-2.0-or-later
// A guest program (32-bit ARM, static) that does what libselinux and init do against the kernel, to run under the patched
// qemu-arm with GUEST_SELINUX_SOCK: tests/qemu/run.sh. argv[1]: "full" (as zygote), "ctx" (print the context and exit).
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <sys/xattr.h>
#include <unistd.h>

static int fails;
#define CHECK(name, c) do { if (c) printf("ok   %s\n", name); else { printf("FAIL %s (errno %d)\n", name, errno); fails++; } } while (0)

static int slurp(const char *p, char *b, size_t n)
{
    int fd = open(p, O_RDONLY);
    if (fd < 0) return -1;
    ssize_t r = read(fd, b, n - 1);
    close(fd);
    if (r >= 0) b[r] = 0;
    return (int)r;
}

static int wr(const char *p, const char *d, size_t n)
{
    int fd = open(p, O_WRONLY);
    if (fd < 0) return -1;
    ssize_t r = write(fd, d, n);
    close(fd);
    return (int)r;
}

static int txn(const char *p, const char *req, char *rep, size_t cap)
{
    int fd = open(p, O_RDWR);
    if (fd < 0) return -1;
    if (write(fd, req, strlen(req)) < 0) { close(fd); return -1; }
    ssize_t r = read(fd, rep, cap - 1);
    close(fd);
    if (r >= 0) rep[r] = 0;
    return (int)r;
}

int main(int argc, char **argv)
{
    char b[4096], c2[512];
    const char *mode = argc > 1 ? argv[1] : "full";
    int perm = argc > 2 && !strcmp(argv[2], "permissive");   /* permissive: the same questions, nothing is denied */

    int r = slurp("/proc/self/attr/current", b, sizeof b);
    if (!strcmp(mode, "ctx")) { printf("%s\n", r > 0 ? b : "(none)"); return 0; }

    CHECK("current is the domain of the program's file", r > 0 && !strcmp(b, "u:r:zygote:s0"));
    CHECK("enforce reads", slurp("/sys/fs/selinux/enforce", b, sizeof b) == 1 && b[0] == (perm ? '0' : '1'));
    CHECK("policyvers", slurp("/sys/fs/selinux/policyvers", b, sizeof b) > 0);
    CHECK("mls", slurp("/sys/fs/selinux/mls", b, sizeof b) == 1 && b[0] == '1');

    // class directory (listed from the daemon) and a class index
    int ok = 0;
    DIR *d = opendir("/sys/fs/selinux/class");
    if (d) { struct dirent *e; while ((e = readdir(d))) if (!strcmp(e->d_name, "process")) ok = 1; closedir(d); }
    CHECK("class/ lists the policy's classes", ok);
    CHECK("class/process/index", slurp("/sys/fs/selinux/class/process/index", b, sizeof b) > 0);
    int pc = atoi(b);
    CHECK("class/process/perms/transition", slurp("/sys/fs/selinux/class/process/perms/transition", b, sizeof b) > 0);
    ok = 0;
    d = opendir("/sys/fs/selinux/booleans");
    if (d) { struct dirent *e; while ((e = readdir(d))) if (!strcmp(e->d_name, "allow_shell_write")) ok = 1; closedir(d); }
    CHECK("booleans/ lists the policy's booleans", ok);
    CHECK("booleans/allow_shell_write", slurp("/sys/fs/selinux/booleans/allow_shell_write", b, sizeof b) > 0 && !strncmp(b, "0 0", 3));
    CHECK("initial_contexts/kernel", slurp("/sys/fs/selinux/initial_contexts/kernel", b, sizeof b) > 0 && !strncmp(b, "u:r:kernel:s0", 13));

    // decisions
    snprintf(c2, sizeof c2, "u:r:init:s0 u:r:zygote:s0 %d", pc);
    CHECK("access (init -> zygote)", txn("/sys/fs/selinux/access", c2, b, sizeof b) > 0 && strtoul(b, NULL, 16) != 0);
    CHECK("context canonicalises", txn("/sys/fs/selinux/context", "u:r:init:s0", b, sizeof b) > 0 && !strncmp(b, "u:r:init:s0", 11));
    CHECK("context rejects an unknown type", txn("/sys/fs/selinux/context", "u:r:nope:s0", b, sizeof b) < 0);
    CHECK("create with a name", ({ char q[256]; int fcls; slurp("/sys/fs/selinux/class/file/index", b, sizeof b); fcls = atoi(b);
        snprintf(q, sizeof q, "u:r:untrusted_app:s0 u:object_r:app_data_file:s0 %d special", fcls);
        txn("/sys/fs/selinux/create", q, b, sizeof b) > 0 && !strcmp(b, "u:object_r:system_data_file:s0"); }));

    // the status page, mapped
    int sfd = open("/sys/fs/selinux/status", O_RDONLY);
    volatile unsigned *st = sfd >= 0 ? mmap(NULL, 4096, PROT_READ, MAP_SHARED, sfd, 0) : MAP_FAILED;
    CHECK("status maps", st != MAP_FAILED && st[0] == 1 && st[2] == (perm ? 0u : 1u) && st[3] == 0);

    // labels of a file (from file_contexts), and a relabel denied by the policy for this domain
    r = (int)getxattr("/system/bin/zygote", "security.selinux", b, sizeof b);
    CHECK("getxattr security.selinux (file_contexts)", r > 0 && !strcmp(b, "u:object_r:zygote_exec:s0"));
    r = (int)setxattr("/system/bin/zygote", "security.selinux", "u:object_r:system_file:s0", 26, 0);
    CHECK(perm ? "setxattr allowed (permissive)" : "setxattr denied for zygote (relabelfrom)", perm ? r == 0 : (r == -1 && errno == EACCES));
    CHECK("listxattr has security.selinux", ({ char l[256]; ssize_t n = listxattr("/system/bin/zygote", l, sizeof l); n > 0 && memmem(l, n, "security.selinux", 16); }));

    // peer context
    int sv[2];
    socketpair(AF_UNIX, SOCK_STREAM, 0, sv);
    char pc2[128]; socklen_t pl = sizeof pc2;
    CHECK("SO_PEERSEC", getsockopt(sv[0], SOL_SOCKET, 31 /* SO_PEERSEC */, pc2, &pl) == 0 && !strcmp(pc2, "u:r:zygote:s0"));

    // dyntransition into an app domain, a child inherits it, setexeccon is kept for exec
    CHECK("setcon to untrusted_app", wr("/proc/self/attr/current", "u:r:untrusted_app:s0", 21) == 21);
    CHECK("current after setcon", slurp("/proc/self/attr/current", b, sizeof b) > 0 && !strcmp(b, "u:r:untrusted_app:s0"));
    { int w = wr("/proc/self/attr/current", "u:r:init:s0", 12); CHECK(perm ? "setcon back allowed (permissive)" : "setcon back is denied", perm ? w == 12 : (w == -1 && errno == EACCES)); }
    pid_t k = fork();
    if (!k) { char t[128]; int n = slurp("/proc/self/attr/current", t, sizeof t); _exit(n > 0 && !strcmp(t, perm ? "u:r:init:s0" : "u:r:untrusted_app:s0") ? 0 : 1); }
    int status = 0; waitpid(k, &status, 0);
    CHECK("forked child inherits the context", WIFEXITED(status) && WEXITSTATUS(status) == 0);
    { int w = wr("/sys/fs/selinux/enforce", "0", 1); CHECK(perm ? "setenforce allowed (permissive)" : "app cannot setenforce", perm ? w == 1 : (w == -1 && errno == EACCES)); }
    printf(fails ? "%d FAILED\n" : "guest: all ok\n", fails);
    return fails != 0;
}
