// SPDX-License-Identifier: GPL-3.0-or-later
#define _GNU_SOURCE
#include "../include/aemusel.h"
#include <assert.h>
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static int fails;
#define CHECK(c) do { if (!(c)) { printf("FAIL line %d: %s\n", __LINE__, #c); fails++; } } while (0)
static char logbuf[16384];
static void logfn(void *u, const char *l) { (void)u; strncat(logbuf, l, sizeof logbuf - strlen(logbuf) - 2); strcat(logbuf, "\n"); }

static char *slurp(const char *p, size_t *n)
{
    FILE *f = fopen(p, "rb"); fseek(f, 0, SEEK_END); long l = ftell(f); rewind(f);
    char *b = malloc(l); fread(b, 1, l, f); fclose(f); *n = l; return b;
}
static int fsw(aemusel *s, int pid, const char *p, const char *d, char *reply, size_t cap)
{
    aemusel_fh *h; int rc = aemusel_fs_open(s, pid, p, 1, &h);
    if (rc) return rc;
    rc = (int)aemusel_fs_write(h, d, strlen(d), 0);
    if (rc >= 0 && reply) rc = (int)aemusel_fs_read(h, reply, cap, 0) , rc = rc;
    aemusel_fs_close(h); return rc;
}
static int fsr(aemusel *s, const char *p, char *b, size_t cap)
{
    aemusel_fh *h; int rc = aemusel_fs_open(s, 1, p, 0, &h);
    if (rc) return rc;
    rc = (int)aemusel_fs_read(h, b, cap - 1, 0); if (rc >= 0) b[rc] = 0;
    aemusel_fs_close(h); return rc;
}

int main(int argc, char **argv)
{
    size_t n; char *pol = slurp(argc > 1 ? argv[1] : "tests/policy/mini.bin", &n);
    aemusel_cfg cfg = { .mode = AEMUSEL_ENFORCING, .log = logfn, .label_store = "/tmp/ase_labels.txt" };
    unlink("/tmp/ase_labels.txt");
    aemusel *s = aemusel_new(&cfg);
    char b[4096], c2[512];
    struct aemusel_avd d0;

    // before a policy: everything allowed, init's context is the placeholder kernel one
    CHECK(aemusel_check(s, "u:r:x:s0", "u:r:y:s0", "file", "read", "") == 0);
    CHECK(aemusel_task_add(s, 1, 0) == 0);
    CHECK(fsr(s, "enforce", b, sizeof b) == 1 && !strcmp(b, "0"));

    // load through selinuxfs as init does
    aemusel_fh *h; CHECK(aemusel_fs_open(s, 1, "load", 1, &h) == 0);
    CHECK(aemusel_fs_write(h, pol, n, 0) == (ssize_t)n); aemusel_fs_close(h);
    CHECK(aemusel_policy_loaded(s));
    CHECK(fsr(s, "mls", b, sizeof b) == 1 && !strcmp(b, "1"));
    CHECK(fsr(s, "policyvers", b, sizeof b) > 0);
    CHECK(fsr(s, "class/file/index", b, sizeof b) > 0);
    CHECK(fsr(s, "class/file/perms/read", b, sizeof b) > 0);
    CHECK(fsr(s, "class/dir/perms/add_name", b, sizeof b) > 0);        // class perm
    CHECK(fsr(s, "class/dir/perms/getattr", b, sizeof b) > 0);         // inherited from common
    CHECK(fsr(s, "initial_contexts/kernel", b, sizeof b) > 0 && !strcmp(b, "u:r:kernel:s0"));
    CHECK(fsr(s, "policy_capabilities/open_perms", b, sizeof b) == 1);
    CHECK(fsr(s, "booleans/allow_shell_write", b, sizeof b) > 0 && !strcmp(b, "0 0"));

    // context canonicalisation
    CHECK(aemusel_canon_context(s, "u:r:init:s0\n", 12, b, sizeof b) == 12 && !strcmp(b, "u:r:init:s0"));
    CHECK(aemusel_canon_context(s, "u:r:nonexistent:s0", 18, b, sizeof b) == -EINVAL);
    CHECK(fsw(s, 1, "context", "u:object_r:system_file:s0", b, sizeof b) > 0);

    // access vector: init (kernel context at the start) cannot fork in zygote:process transition etc.
    int pc = aemusel_class_index(s, "process");
    struct aemusel_avd d;
    CHECK(aemusel_compute_av(s, "u:r:init:s0", "u:r:zygote:s0", pc, &d) == 0 && d.allowed);
    CHECK(aemusel_compute_av(s, "u:r:untrusted_app:s0", "u:r:init:s0", pc, &d) == 0 && !(d.allowed & 1));
    CHECK(!(d.flags & AEMUSEL_AVD_PERMISSIVE));
    CHECK(aemusel_compute_av(s, "u:r:shell:s0", "u:r:init:s0", pc, &d) == 0 && (d.flags & AEMUSEL_AVD_PERMISSIVE));
    int fc = aemusel_class_index(s, "file");
    // via the "access" file
    snprintf(c2, sizeof c2, "u:r:init:s0 u:object_r:system_file:s0 %d", fc);
    CHECK(fsw(s, 1, "access", c2, b, sizeof b) > 0);
    unsigned a1, a2, a3, a4, a5, a6; CHECK(sscanf(b, "%x %x %x %x %u %x", &a1, &a2, &a3, &a4, &a5, &a6) == 6 && a1);

    // create / relabel / member
    snprintf(c2, sizeof c2, "u:r:untrusted_app:s0 u:object_r:app_data_file:s0 %d", fc);
    CHECK(fsw(s, 1, "create", c2, b, sizeof b) > 0 && !strcmp(b, "u:object_r:app_cache_file:s0"));
    int dc = aemusel_class_index(s, "dir");
    snprintf(c2, sizeof c2, "u:r:untrusted_app:s0 u:object_r:app_data_file:s0 %d cache", dc);
    CHECK(fsw(s, 1, "create", c2, b, sizeof b) > 0 && !strcmp(b, "u:object_r:app_cache_file:s0"));
    snprintf(c2, sizeof c2, "u:r:untrusted_app:s0 u:object_r:app_data_file:s0 %d special", fc);
    CHECK(fsw(s, 1, "create", c2, b, sizeof b) > 0 && !strcmp(b, "u:object_r:system_data_file:s0"));   // filename transition
    snprintf(c2, sizeof c2, "u:r:untrusted_app:s0 u:object_r:app_data_file:s0 %d nothing", fc);
    CHECK(fsw(s, 1, "create", c2, b, sizeof b) > 0 && !strcmp(b, "u:object_r:app_cache_file:s0"));

    // user
    CHECK(fsw(s, 1, "user", "u:r:init:s0 u", b, sizeof b) > 0 && b[0] > '0');

    // validatetrans: allowed when task is init, denied otherwise
    snprintf(c2, sizeof c2, "u:object_r:system_file:s0 u:object_r:app_data_file:s0 %d u:r:init:s0", fc);
    CHECK(fsw(s, 1, "validatetrans", c2, NULL, 0) > 0);
    snprintf(c2, sizeof c2, "u:object_r:system_file:s0 u:object_r:app_data_file:s0 %d u:r:zygote:s0", fc);
    CHECK(fsw(s, 1, "validatetrans", c2, NULL, 0) == -EPERM);

    // tasks: pid 1 is the kernel; setcon to init (dyntransition allowed), then exec zygote
    char cur[512];
    CHECK(aemusel_task_get(s, 1, "current", cur, sizeof cur) > 0 && !strcmp(cur, "u:r:kernel:s0"));
    CHECK(aemusel_task_set(s, 1, 1, "current", "u:r:init:s0", 11) == 11);
    CHECK(aemusel_task_get(s, 1, "current", cur, sizeof cur) > 0 && !strcmp(cur, "u:r:init:s0"));
    CHECK(aemusel_task_set(s, 1, 2, "current", "u:r:init:s0", 11) == -EACCES);   // another task writing
    // init in permissive mode: dyntransition not allowed for init→app, but allowed()→ not enforcing: still ok
    CHECK(aemusel_task_add(s, 10, 1) == 0);
    CHECK(aemusel_task_exec(s, 10, "u:object_r:zygote_exec:s0", 0, cur, sizeof cur) > 0 && !strcmp(cur, "u:r:zygote:s0"));
    CHECK(aemusel_task_get(s, 10, "prev", cur, sizeof cur) > 0 && !strcmp(cur, "u:r:init:s0"));
    // zygote → app via dyntransition
    CHECK(aemusel_task_add(s, 11, 10) == 0);
    CHECK(aemusel_task_set(s, 11, 11, "current", "u:r:untrusted_app:s0", 20) == 20);

    // enforcing: now zygote cannot setcurrent into init (no dyntransition rule)
    CHECK(fsw(s, 1, "enforce", "1", NULL, 0) == 1);
    CHECK(fsr(s, "enforce", b, sizeof b) == 1 && !strcmp(b, "1"));
    CHECK(aemusel_task_add(s, 12, 10) == 0);
    CHECK(aemusel_task_set(s, 12, 12, "current", "u:r:init:s0", 11) == -EACCES);
    CHECK(strstr(logbuf, "avc:  denied  { dyntransition } for") != NULL);
    CHECK(strstr(logbuf, "permissive=0") != NULL);
    // an app may not read selinuxfs "load": security:load_policy not allowed
    CHECK(aemusel_fs_open(s, 11, "policy", 0, &h) == -EACCES);
    CHECK(fsw(s, 11, "enforce", "0", NULL, 0) == -EACCES);                    // and cannot setenforce
    // exec from adbd into shell without a type_transition: process:transition allowed, entrypoint fine
    CHECK(aemusel_task_add(s, 20, 1) == 0);
    CHECK(aemusel_task_exec(s, 20, "u:object_r:init_exec:s0", 0, cur, sizeof cur) > 0);  // init→init no trans: ok (execute_no_trans)

    // status page
    CHECK(aemusel_fs_open(s, 1, "status", 0, &h) == 0);
    size_t ml; const uint32_t *st = aemusel_fs_map(h, &ml);
    CHECK(ml == 4096 && st[0] == 1 && (st[1] & 1) == 0 && st[2] == 1 && st[1] == 0 && st[3] == 0);   /* a fresh page, as before 6.10 */
    aemusel_fs_close(h);

    // booleans: commit changes the decision
    int fcl = aemusel_class_index(s, "file");
    CHECK(aemusel_compute_av(s, "u:r:adbd:s0", "u:object_r:system_file:s0", fcl, &d) == 0);
    unsigned adb_before = d.allowed;
    CHECK(fsw(s, 1, "booleans/allow_shell_write", "1", NULL, 0) > 0);
    CHECK(fsr(s, "booleans/allow_shell_write", b, sizeof b) > 0 && !strcmp(b, "0 1"));
    CHECK(fsw(s, 1, "commit_pending_bools", "1", NULL, 0) > 0);
    CHECK(fsr(s, "booleans/allow_shell_write", b, sizeof b) > 0 && !strcmp(b, "1 1"));
    /* a change after the page was opened is counted */
    CHECK(aemusel_fs_open(s, 1, "status", 0, &h) == 0);
    st = aemusel_fs_map(h, &ml);
    CHECK(st[1] == 2 && st[3] >= 1);
    aemusel_fs_close(h);
    CHECK(aemusel_compute_av(s, "u:r:shell:s0", "u:object_r:system_file:s0", fcl, &d) == 0 && d.allowed);
    (void)adb_before;

    // files: labels via file_contexts, genfs, xattr store, creation
    FILE *f = fopen("/tmp/ase_fc", "w");
    fputs("# test\n/system(/.*)?\tu:object_r:system_file:s0\n/system/bin/zyg.*\t--\tu:object_r:zygote_exec:s0\n/data(/.*)?\tu:object_r:system_data_file:s0\n/data/app_x(/.*)?\tu:object_r:app_data_file:s0\n", f); fclose(f);
    CHECK(aemusel_load_file_contexts(s, "/tmp/ase_fc") == 4);
    struct aemusel_inode in = { .path = "/system/bin/zygote", .mode = S_IFREG | 0755, .dev = 1, .ino = 100, .fstype = "ext4" };
    CHECK(aemusel_inode_label(s, &in, cur, sizeof cur) > 0 && !strcmp(cur, "u:object_r:zygote_exec:s0"));
    struct aemusel_inode in2 = { .path = "/data/app_x/foo", .mode = S_IFREG | 0600, .dev = 1, .ino = 101, .fstype = "ext4" };
    CHECK(aemusel_inode_label(s, &in2, cur, sizeof cur) > 0 && !strcmp(cur, "u:object_r:app_data_file:s0"));
    struct aemusel_inode in3 = { .path = "/proc/sys/kernel/x", .fspath = "/sys/kernel/x", .mode = S_IFREG, .dev = 2, .ino = 5, .fstype = "proc" };
    CHECK(aemusel_inode_label(s, &in3, cur, sizeof cur) > 0 && !strcmp(cur, "u:object_r:system_file:s0"));  // genfscon longest prefix? /sys/kernel
    struct aemusel_inode in4 = { .path = "/x", .mode = S_IFREG, .dev = 1, .ino = 9, .fstype = "ext4" };
    CHECK(aemusel_inode_label(s, &in4, cur, sizeof cur) > 0 && !strcmp(cur, "u:object_r:unlabeled:s0"));
    // relabel by init (allowed), by app (denied in enforcing)
    CHECK(aemusel_inode_set_label(s, 1, &in4, "u:object_r:system_file:s0", 25) == 0);
    CHECK(aemusel_inode_label(s, &in4, cur, sizeof cur) > 0 && !strcmp(cur, "u:object_r:system_file:s0"));
    CHECK(aemusel_inode_set_label(s, 11, &in4, "u:object_r:app_data_file:s0", 28) == -EACCES);
    CHECK(aemusel_inode_set_label(s, 1, &in4, "u:object_r:bogus:s0", 20) == -EINVAL);
    CHECK(aemusel_xattr_get(s, &in4, "security.selinux", cur, sizeof cur) == 26);
    CHECK(aemusel_xattr_set(s, &in4, "security.restorecon_last", "abc", 3) == 0);
    CHECK(aemusel_xattr_get(s, &in4, "security.restorecon_last", cur, sizeof cur) == 3);
    CHECK(aemusel_xattr_list(s, &in4, b, sizeof b) > 0);
    // create: app creates a file in its data dir
    CHECK(aemusel_inode_create_label(s, 11, "u:object_r:app_data_file:s0", S_IFREG, "x.txt", cur, sizeof cur) > 0 && !strcmp(cur, "u:object_r:app_cache_file:s0"));
    CHECK(aemusel_task_set(s, 11, 11, "fscreate", "u:object_r:app_data_file:s0", 27) == -EACCES);   // no setfscreate for the app
    // sockets
    CHECK(aemusel_socket_label(s, 11, 1, 1, 0, cur, sizeof cur) > 0 && strstr(cur, ":untrusted_app:"));

    // persistence
    aemusel_free(s);
    s = aemusel_new(&cfg);
    CHECK(aemusel_load_policy(s, pol, n) == 0);
    CHECK(aemusel_inode_label(s, &in4, cur, sizeof cur) > 0 && !strcmp(cur, "u:object_r:system_file:s0"));
    CHECK(aemusel_xattr_get(s, &in4, "security.restorecon_last", cur, sizeof cur) == 3);
    aemusel_inode_forget(s, 1, 9);
    CHECK(aemusel_inode_label(s, &in4, cur, sizeof cur) > 0 && !strcmp(cur, "u:object_r:unlabeled:s0"));
    aemusel_free(s);
    // disabled: a kernel without SELinux
    {
        aemusel_cfg dc = { .mode = AEMUSEL_DISABLED };
        aemusel *d = aemusel_new(&dc);
        struct aemusel_stat st;
        CHECK(aemusel_fs_stat(d, "enforce", &st) == -ENOENT);
        CHECK(aemusel_load_policy(d, pol, n) == -ENOENT);
        CHECK(aemusel_check(d, "u:r:a:s0", "u:r:b:s0", "file", "read", "") == 0);
        struct aemusel_inode di = { .path = "/x", .mode = S_IFREG, .ino = 1, .fstype = "ext4" };
        CHECK(aemusel_xattr_get(d, &di, "security.selinux", b, sizeof b) == -ENODATA);
        CHECK(aemusel_mode(d) == AEMUSEL_DISABLED);
        aemusel_free(d);
    }
    // permissive (the default): the guest may enforce, nothing is denied, and it reads back what it wrote
    {
        aemusel_cfg pc = { 0 };
        aemusel *p = aemusel_new(&pc);
        aemusel_task_add(p, 1, 0);
        CHECK(aemusel_load_policy(p, pol, n) == 0);
        CHECK(fsw(p, 1, "enforce", "1", NULL, 0) == 1);
        CHECK(fsr(p, "enforce", b, sizeof b) == 1 && !strcmp(b, "1"));
        aemusel_task_add(p, 2, 1);
        CHECK(aemusel_check(p, "u:r:untrusted_app:s0", "u:r:init:s0", "process", "ptrace", "") == 0);
        CHECK(aemusel_compute_av(p, "u:r:untrusted_app:s0", "u:r:init:s0", aemusel_class_index(p, "process"), &d0) == 0 && (d0.flags & AEMUSEL_AVD_PERMISSIVE));
        aemusel_free(p);
    }
    printf(fails ? "%d FAILED\n" : "all ok\n", fails);
    if (fails) printf("--- log\n%s", logbuf);
    return fails != 0;
}
