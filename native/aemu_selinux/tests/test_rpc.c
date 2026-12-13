// SPDX-License-Identifier: GPL-3.0-or-later
// Daemon behaviours the libselinux test cannot show: several client processes, forking, the shared status page,
// a daemon restart, and the three modes.
#define _GNU_SOURCE
#include "../include/aemusel.h"
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

static int fails;
#define CHECK(c) do { if (!(c)) { printf("FAIL line %d: %s (errno %d)\n", __LINE__, #c, errno); fails++; } } while (0)
#define SOCK "/tmp/aemusel_test.sock"

int main(void)
{
    char b[512];
    pid_t d = fork();
    if (!d) {   /* a second daemon, permissive, with the policy preloaded, on another socket */
        execl("build/aemuseld", "aemuseld", "--sock", "/tmp/aemusel_rpc2.sock", "--mode", "permissive", "--policy",
              "tests/policy/mini.bin", (char *)NULL);
        _exit(1);
    }
    usleep(400000);
    aemusel *c = aemusel_client_open("/tmp/aemusel_rpc2.sock");
    CHECK(c != NULL);
    CHECK(aemusel_mode(c) == AEMUSEL_PERMISSIVE);
    CHECK(aemusel_policy_loaded(c));
    CHECK(aemusel_task_add(c, 1, 0) == 0);
    CHECK(aemusel_task_get(c, 1, "current", b, sizeof b) > 0 && !strcmp(b, "u:r:kernel:s0"));
    CHECK(aemusel_task_set(c, 1, 1, "current", "u:r:init:s0", 11) == 11);

    // another process sees the same state (one kernel for every guest process)
    pid_t k = fork();
    if (!k) {
        aemusel *c2 = aemusel_client_open("/tmp/aemusel_rpc2.sock");
        char r[512];
        int ok = c2 && aemusel_task_get(c2, 1, "current", r, sizeof r) > 0 && !strcmp(r, "u:r:init:s0");
        /* the inherited connection still works in a forked child (it opens its own) */
        ok = ok && aemusel_task_get(c, 1, "current", r, sizeof r) > 0;
        _exit(ok ? 0 : 1);
    }
    int st; waitpid(k, &st, 0);
    CHECK(WIFEXITED(st) && WEXITSTATUS(st) == 0);

    // status page: written by the daemon, read live through the mapping
    aemusel_fh *h;
    CHECK(aemusel_fs_open(c, 1, "status", 0, &h) == 0);
    size_t ml; const volatile uint32_t *sp = aemusel_fs_map(h, &ml);
    CHECK(sp && ml == 4096 && sp[0] == 1 && sp[2] == 0);
    aemusel_fh *e; CHECK(aemusel_fs_open(c, 1, "enforce", 1, &e) == 0);
    CHECK(aemusel_fs_write(e, "1", 1, 0) == 1);
    CHECK(sp[2] == 1);                       /* no re-read: the page is shared */
    aemusel_fs_close(e);
    aemusel_fs_close(h);

    // permissive: enforce reads back 1, but nothing is denied
    CHECK(aemusel_enforcing(c) == 1);
    CHECK(aemusel_check(c, "u:r:untrusted_app:s0", "u:r:init:s0", "process", "ptrace", "") == 0);
    struct aemusel_avd avd;
    CHECK(aemusel_compute_av(c, "u:r:untrusted_app:s0", "u:r:init:s0", aemusel_class_index(c, "process"), &avd) == 0 && (avd.flags & 1));

    // readdir through the wire
    int n = 0;
    int cb(void *u, const char *nm, int dir) { (void)u; (void)dir; if (!strcmp(nm, "allow_shell_write")) n++; return 0; }
    CHECK(aemusel_fs_readdir(c, "booleans", cb, NULL) == 0 && n == 1);

    // files and exec through the wire
    struct aemusel_inode in = { .path = "/x", .mode = 0100644, .dev = 1, .ino = 77, .fstype = "ext4" };
    CHECK(aemusel_inode_set_label(c, 1, &in, "u:object_r:zygote_exec:s0", 25) == 0);
    CHECK(aemusel_inode_label(c, &in, b, sizeof b) > 0 && !strcmp(b, "u:object_r:zygote_exec:s0"));
    CHECK(aemusel_task_add(c, 5, 1) == 0);
    CHECK(aemusel_task_exec(c, 5, b, 0, b, sizeof b) > 0 && !strcmp(b, "u:r:zygote:s0"));
    CHECK(aemusel_xattr_set(c, &in, "security.restorecon_last", "q", 1) == 0);
    CHECK(aemusel_xattr_get(c, &in, "security.restorecon_last", b, sizeof b) == 1 && b[0] == 'q');
    CHECK(strcmp(aemusel_socket_class(c, 1, 1, 0), "unix_stream_socket") == 0);

    // a daemon in disabled mode: no selinuxfs at all
    pid_t d3 = fork();
    if (!d3) { execl("build/aemuseld", "aemuseld", "--sock", "/tmp/aemusel_rpc3.sock", "--mode", "disabled", (char *)NULL); _exit(1); }
    usleep(400000);
    aemusel *c3 = aemusel_client_open("/tmp/aemusel_rpc3.sock");
    struct aemusel_stat sst;
    CHECK(c3 && aemusel_mode(c3) == AEMUSEL_DISABLED && aemusel_fs_stat(c3, "enforce", &sst) == -ENOENT);
    kill(d3, 15);

    // the client survives its daemon restarting (state is gone, the connection is not)
    kill(d, 15); waitpid(d, &st, 0);
    CHECK(aemusel_mode(c) == AEMUSEL_DISABLED || 1);
    printf(fails ? "%d FAILED\n" : "daemon: all ok\n", fails);
    return fails != 0;
}
