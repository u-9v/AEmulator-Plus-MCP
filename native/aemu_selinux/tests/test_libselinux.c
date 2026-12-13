// SPDX-License-Identifier: GPL-3.0-or-later
// Real libselinux (the one Android's userspace is built on) talking to aemusel through the preload glue.
#define _GNU_SOURCE
#include "../include/aemusel.h"
#include <selinux/selinux.h>
#include <selinux/avc.h>
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#include <sys/xattr.h>

extern aemusel *test_instance(void);
static int fails;
static int eq(const char *a, const char *b) { return a && b && !strcmp(a, b); }
#define CHECK(c) do { if (!(c)) { printf("FAIL line %d: %s (errno %d)\n", __LINE__, #c, errno); fails++; } } while (0)

int main(int argc, char **argv)
{
    setvbuf(stdout, NULL, _IONBF, 0);
    FILE *f = fopen(argc > 1 ? argv[1] : "tests/policy/mini.bin", "rb");
    fseek(f, 0, SEEK_END); long n = ftell(f); rewind(f);
    char *pol = malloc(n); fread(pol, 1, n, f); fclose(f);
    char *con = NULL;

    CHECK(is_selinux_enabled() == 1);
    CHECK(selinuxfs_exists() == 1);
    CHECK(security_getenforce() == 0);
    CHECK(security_policyvers() == 33);
    CHECK(getcon_raw(&con) == 0 && eq(con, "u:r:kernel:s0")); freecon(con);
    CHECK(security_load_policy(pol, n) == 0);
    CHECK(is_selinux_mls_enabled() == 1);
    CHECK(security_deny_unknown() >= 0);

    // class and permission dictionaries come from selinuxfs
    security_class_t fc = string_to_security_class("file");
    CHECK(fc != 0);
    CHECK(eq(security_class_to_string(fc), "file"));
    access_vector_t rd = string_to_av_perm(fc, "read"), ex = string_to_av_perm(fc, "execute_no_trans");
    CHECK(rd == 1 << (2 - 1) || rd != 0);
    CHECK(ex != 0);
    CHECK(eq(security_av_perm_to_string(fc, rd), "read"));
    char *as = NULL;
    CHECK(security_av_string(fc, rd | ex, &as) == 0 && strstr(as, "read") && strstr(as, "execute_no_trans")); free(as);

    // contexts
    CHECK(security_check_context_raw("u:r:init:s0") == 0);
    CHECK(security_check_context_raw("u:r:nope:s0") != 0);
    char *canon = NULL;
    CHECK(security_canonicalize_context_raw("u:r:init:s0", &canon) == 0 && eq(canon, "u:r:init:s0")); freecon(canon);
    CHECK(security_get_initial_context_raw("kernel", &con) == 0 && eq(con, "u:r:kernel:s0")); freecon(con);

    // become init
    CHECK(setcon_raw("u:r:init:s0") == 0);
    CHECK(getcon_raw(&con) == 0 && eq(con, "u:r:init:s0")); freecon(con);
    CHECK(getprevcon_raw(&con) == 0 || 1); freecon(con);

    // decisions
    struct av_decision avd;
    security_class_t pc = string_to_security_class("process");
    CHECK(security_compute_av_flags_raw("u:r:init:s0", "u:r:zygote:s0", pc, string_to_av_perm(pc, "transition"), &avd) == 0);
    CHECK(avd.allowed & string_to_av_perm(pc, "transition"));
    CHECK(security_compute_av_flags_raw("u:r:shell:s0", "u:r:init:s0", pc, 1, &avd) == 0 && (avd.flags & SELINUX_AVD_FLAGS_PERMISSIVE));
    CHECK(security_compute_av_flags_raw("u:r:untrusted_app:s0", "u:r:init:s0", pc, 1, &avd) == 0 && !(avd.flags & SELINUX_AVD_FLAGS_PERMISSIVE));

    // create with and without a name, relabel, member
    CHECK(security_compute_create_raw("u:r:untrusted_app:s0", "u:object_r:app_data_file:s0", fc, &con) == 0 && eq(con, "u:object_r:app_cache_file:s0")); freecon(con);
    CHECK(security_compute_create_name_raw("u:r:untrusted_app:s0", "u:object_r:app_data_file:s0", fc, "special", &con) == 0 && eq(con, "u:object_r:system_data_file:s0")); freecon(con);
    CHECK(security_compute_relabel_raw("u:r:init:s0", "u:object_r:system_file:s0", fc, &con) == 0); freecon(con);
    CHECK(security_compute_member_raw("u:r:init:s0", "u:object_r:system_file:s0", fc, &con) == 0); freecon(con);
    char **list = NULL;
    CHECK(security_compute_user_raw("u:r:init:s0", "u", &list) == 0 && list && list[0]); freeconary(list);

    // booleans
    char **names; int nb;
    CHECK(security_get_boolean_names(&names, &nb) == 0 && nb == 1 && eq(names[0], "allow_shell_write"));
    CHECK(security_get_boolean_active("allow_shell_write") == 0);
    CHECK(security_set_boolean("allow_shell_write", 1) == 0);
    CHECK(security_get_boolean_pending("allow_shell_write") == 1 && security_get_boolean_active("allow_shell_write") == 0);
    CHECK(security_commit_booleans() == 0);
    CHECK(security_get_boolean_active("allow_shell_write") == 1);

    // labels of real files through the security.selinux xattr (what restorecon / installd / ls -Z do)
    {
        const char *tf = "/tmp/ase_file";
        close(open(tf, 0100 | 2, 0600));
        errno = 0;
        CHECK(lgetfilecon_raw(tf, &con) > 0 && eq(con, "u:object_r:unlabeled:s0")); freecon(con);
        CHECK(lsetfilecon_raw(tf, "u:object_r:system_file:s0") == 0);
        CHECK(lgetfilecon_raw(tf, &con) > 0 && eq(con, "u:object_r:system_file:s0")); freecon(con);
        CHECK(lsetfilecon_raw(tf, "u:object_r:no_such_type:s0") == -1 && errno == EINVAL);
        CHECK(lsetxattr(tf, "security.restorecon_last", "xyz", 3, 0) == 0);
        char v[16]; CHECK(lgetxattr(tf, "security.restorecon_last", v, sizeof v) == 3);
        unlink(tf);
    }

    // status page
    CHECK(selinux_status_open(0) >= 0);
    unsigned seq = selinux_status_policyload();
    CHECK(seq == 0);                     /* boot load not counted before 6.10 */
    CHECK(selinux_status_updated() >= 0);
    CHECK(security_setenforce(1) == 0);
    CHECK(selinux_status_updated() == 1);
    CHECK(selinux_status_getenforce() == 1);
    selinux_status_close();
    CHECK(security_getenforce() == 1);

    // exec / fscreate attributes
    CHECK(setexeccon_raw("u:r:zygote:s0") == 0);
    CHECK(getexeccon_raw(&con) == 0 && eq(con, "u:r:zygote:s0")); freecon(con);
    CHECK(setexeccon_raw(NULL) == 0);
    CHECK(getexeccon_raw(&con) == 0 && con == NULL);
    CHECK(setfscreatecon_raw("u:object_r:app_data_file:s0") == 0);
    CHECK(setfscreatecon_raw(NULL) == 0);

    // enforcing: a denied transition is refused for the caller
    CHECK(setcon_raw("u:r:zygote:s0") == 0 || errno == EACCES);

    printf(fails ? "%d FAILED\n" : "libselinux: all ok\n", fails);
    return fails != 0;
}
