// SPDX-License-Identifier: GPL-2.0-or-later
// Added for AEmulator Plus (2026-12-11): a split policy. Firmware without a precompiled policy (a GSI) ships CIL sources which
// its init compiles with secilc; no init does that here, so the daemon compiles them, with init's secilc options.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <cil/cil.h>
#include <sepol/policydb.h>
#include "aemusel_cil.h"

/* what the compiled sources declare (the fragment below only compiles when all of it exists) */
static unsigned g_have;
enum { H_INIT = 1, H_DOMAIN = 2, H_VENDOR = 4, H_SYSTEM = 8, H_UNLABELED = 16, H_ROLE = 32, H_PROCESS = 64, H_FILE = 128, H_ALL = 255 };

static void scan(const char *b, size_t n)
{
    static const struct { const char *s; unsigned h; } k[] = {
        { "(type init)", H_INIT }, { "(typeattribute domain)", H_DOMAIN }, { "(type vendor_file)", H_VENDOR },
        { "(type system_file)", H_SYSTEM }, { "(type unlabeled)", H_UNLABELED }, { "(role r)", H_ROLE },
        { "(class process ", H_PROCESS }, { "(class file ", H_FILE },
    };
    for (size_t i = 0; i < sizeof k / sizeof *k; i++) {
        size_t l = strlen(k[i].s);
        for (size_t j = 0; j + l <= n; j++) if (!memcmp(b + j, k[i].s, l)) { g_have |= k[i].h; break; }
    }
}

/*
 * 2026-12-11. The programs of a firmware that has no vendor policy (a GSI on a bare vendor partition: vendor_sepolicy.cil and
 * vendor_file_contexts are not there) are labeled vendor_file / system_file / unlabeled: nothing in the platform policy says
 * which domain a service started from them runs in, so init's exec of every HAL was denied (execute_no_trans, enforcing: the
 * service does not start, exit 126). They get a domain of their own, a permissive one: the transition is the one init would
 * have been given by the vendor policy, and what the service does stays audited ("permissive=1") instead of refused.
 */
static const char FRAG[] =
    "(type aemu_service)\n(roletype object_r aemu_service)\n(roletype r aemu_service)\n"
    "(typeattributeset domain (aemu_service))\n(typepermissive aemu_service)\n"
    "(allow init aemu_service (process (transition noatsecure siginh rlimitinh)))\n"
    "(allow aemu_service vendor_file (file (entrypoint execute read open getattr)))\n"
    "(allow aemu_service system_file (file (entrypoint execute read open getattr)))\n"
    "(allow aemu_service unlabeled (file (entrypoint execute read open getattr)))\n"
    "(typetransition init vendor_file process aemu_service)\n"
    "(typetransition init system_file process aemu_service)\n"
    "(typetransition init unlabeled process aemu_service)\n";

static int add_file(cil_db_t *db, const char *path)
{
    FILE *f = fopen(path, "rb");
    char *b = NULL;
    long n;
    int rc = -1;

    if (!f) return -1;
    if (!fseek(f, 0, SEEK_END) && (n = ftell(f)) >= 0 && !fseek(f, 0, SEEK_SET) && (b = malloc((size_t)n + 1)) &&
        fread(b, 1, (size_t)n, f) == (size_t)n) {
        scan(b, (size_t)n);
        rc = cil_add_file(db, path, b, (size_t)n) == SEPOL_OK ? 0 : -1;
    }
    free(b);
    fclose(f);
    return rc;
}

/* 0 and a malloc'ed binary policy, or -1 (libsepol's messages go to stderr) */
int aemusel_compile_cil(const char *const *files, int nfiles, void **data, size_t *len)
{
    cil_db_t *db = NULL;
    sepol_policydb_t *pdb = NULL;
    int rc = -1;

    cil_set_log_level(CIL_ERR);
    cil_db_init(&db);
    cil_set_multiple_decls(db, 1);          /* -m */
    cil_set_mls(db, 1);                     /* -M true */
    cil_set_attrs_expand_generated(db, 1);  /* -G */
    cil_set_disable_neverallow(db, 1);      /* -N */
    cil_set_target_platform(db, SEPOL_TARGET_SELINUX);
    cil_set_policy_version(db, 30);         /* -c 30 */
    g_have = 0;
    for (int i = 0; i < nfiles; i++)
        if (add_file(db, files[i])) goto out;
    if (g_have == H_ALL && cil_add_file(db, "aemu-service.cil", (char *)FRAG, sizeof FRAG - 1) != SEPOL_OK) goto out;
    if (cil_compile(db) != SEPOL_OK || cil_build_policydb(db, &pdb) != SEPOL_OK) goto out;
    if (sepol_policydb_to_image(NULL, pdb, data, len) == 0) rc = 0;
out:
    sepol_policydb_free(pdb);
    cil_db_destroy(&db);
    return rc;
}
