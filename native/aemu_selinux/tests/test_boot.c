// SPDX-License-Identifier: GPL-3.0-or-later
// Regression: the daemon's first task must be in u:r:init:s0 even when the policy's "init" initial SID is
// u:object_r:unlabeled:s0 (as in every AOSP policy), so that programs started under it get their service domains.
#define _GNU_SOURCE
#include "../include/aemusel.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static int fails;
#define CHECK(c) do { if (!(c)) { printf("FAIL line %d: %s\n", __LINE__, #c); fails++; } } while (0)
static char logbuf[8192];
static void logfn(void *u, const char *l) { (void)u; strncat(logbuf, l, sizeof logbuf - strlen(logbuf) - 2); strcat(logbuf, "\n"); }

static char *slurp(const char *p, size_t *n)
{
    FILE *f = fopen(p, "rb"); fseek(f, 0, SEEK_END); long l = ftell(f); rewind(f);
    char *b = malloc(l); fread(b, 1, l, f); fclose(f); *n = l; return b;
}

int main(int argc, char **argv)
{
    size_t n; char *pol = slurp(argc > 1 ? argv[1] : "tests/policy/mini_aosp_init.bin", &n);
    aemusel_cfg cfg = { .mode = AEMUSEL_PERMISSIVE, .log = logfn };
    aemusel *s = aemusel_new(&cfg);
    char cur[512];
    CHECK(aemusel_load_policy(s, pol, n) == 0);

    CHECK(aemusel_task_boot(s, 1, NULL) == 0);
    CHECK(aemusel_task_get(s, 1, "current", cur, sizeof cur) > 0 && !strcmp(cur, "u:r:init:s0"));

    // a program the app starts: a child of init, then exec of a service
    CHECK(aemusel_task_add(s, 10, 1) == 0);
    CHECK(aemusel_task_exec(s, 10, "u:object_r:zygote_exec:s0", 0, cur, sizeof cur) > 0 && !strcmp(cur, "u:r:zygote:s0"));
    CHECK(strstr(logbuf, "avc:") == NULL);                  // no denial at all, not even in permissive mode

    // a task whose parent is unknown starts like init's child, not in the kernel domain
    CHECK(aemusel_task_add(s, 11, 4242) == 0);
    CHECK(aemusel_task_exec(s, 11, "u:object_r:zygote_exec:s0", 0, cur, sizeof cur) > 0 && !strcmp(cur, "u:r:zygote:s0"));
    CHECK(strstr(logbuf, "avc:") == NULL);
    CHECK(aemusel_task_exec(s, 12, "u:object_r:shell_exec:s0", 0, cur, sizeof cur) > 0 && !strcmp(cur, "u:r:shell:s0"));   // never registered
    CHECK(strstr(logbuf, "avc:") == NULL);

    aemusel_free(s);
    printf(fails ? "test_boot: %d FAILED\n" : "test_boot: ok\n", fails);
    return fails != 0;
}
