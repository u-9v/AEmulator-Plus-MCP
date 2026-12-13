// SPDX-License-Identifier: GPL-3.0-or-later
// Per-process SELinux state: /proc/<pid>/attr/..., fork inheritance and the exec domain transition.
#define _GNU_SOURCE
#include "aemusel_priv.h"

#include <errno.h>
#include <stdlib.h>
#include <string.h>

static const char *const ATTR[6] = { "current", "exec", "fscreate", "keycreate", "sockcreate", "prev" };
static const char *const SETPERM[6] = { "setcurrent", "setexec", "setfscreate", "setkeycreate", "setsockcreate", NULL };

static int attr_index(const char *w)
{
    for (int i = 0; i < 6; i++) if (!strcmp(w, ATTR[i])) return i;
    return -1;
}

static struct se_task *task_find(aemusel *s, int pid)
{
    for (struct se_task *t = s->tasks[pid & 255]; t; t = t->next) if (t->pid == pid) return t;
    return NULL;
}

static char *kernel_ctx(aemusel *s)
{
    if (s->pdb) {
        char *c = NULL;
        size_t n;
        se_bind(s);
        if (sepol_sid_to_context(SE_SID_KERNEL, &c, &n) == 0) return c;
    }
    return strdup("u:r:kernel:s0");
}

/*
 * The domain of a task nobody told us the parent of (a program the app started, a pid whose parent is gone): the domain of
 * the guest's init once there is one, the kernel's before that. A task left in the kernel domain would never match a
 * type_transition (those are all written for init), so every service it starts would stay in the wrong domain.
 */
static char *default_ctx(aemusel *s)
{
    return s->boot_ctx ? strdup(s->boot_ctx) : kernel_ctx(s);
}

static struct se_task *task_get_or_new(aemusel *s, int pid)
{
    struct se_task *t = task_find(s, pid);
    if (t) return t;
    t = calloc(1, sizeof *t);
    if (!t) return NULL;
    t->pid = pid;
    t->attr[SA_CUR] = default_ctx(s);
    t->next = s->tasks[pid & 255];
    s->tasks[pid & 255] = t;
    return t;
}

/* a command the host started (not a child of the guest's boot): the domain of "adb shell"; nothing changes without that domain */
int aemusel_task_host_shell(aemusel *s, int pid)
{
    static const char ctx[] = "u:r:shell:s0";
    struct se_task *t;
    uint32_t sid;
    char *c;
    int rc = -ENOENT;
    pthread_mutex_lock(&s->mu);
    if (s->pdb) {
        se_bind(s);
        if (sepol_context_to_sid(ctx, sizeof ctx - 1, &sid) == 0) {
            t = task_get_or_new(s, pid);
            c = t ? strdup(ctx) : NULL;
            if (c) { free(t->attr[SA_CUR]); t->attr[SA_CUR] = c; rc = 0; }
            else rc = -ENOMEM;
        }
    }
    pthread_mutex_unlock(&s->mu);
    return rc;
}

void se_task_cur(aemusel *s, int pid, char *out, size_t cap)
{
    struct se_task *t = pid > 0 ? task_find(s, pid) : NULL;
    if (t && t->attr[SA_CUR]) { snprintf(out, cap, "%s", t->attr[SA_CUR]); return; }
    char *k = kernel_ctx(s);
    snprintf(out, cap, "%s", k);
    free(k);
}

const char *se_task_attr(aemusel *s, int pid, int which)
{
    struct se_task *t = task_find(s, pid);
    return t ? t->attr[which] : NULL;
}

void se_tasks_free(aemusel *s)
{
    for (int i = 0; i < 256; i++) {
        struct se_task *t = s->tasks[i];
        while (t) {
            struct se_task *n = t->next;
            for (int a = 0; a < 6; a++) free(t->attr[a]);
            free(t);
            t = n;
        }
        s->tasks[i] = NULL;
    }
}

int aemusel_task_add(aemusel *s, int pid, int parent)
{
    struct se_task *t, *p;
    int rc = 0;
    if (pid <= 0) return -EINVAL;
    pthread_mutex_lock(&s->mu);
    t = task_find(s, pid);
    if (t) {                                     /* the pid is reused: forget the old process */
        for (int a = 0; a < 6; a++) { free(t->attr[a]); t->attr[a] = NULL; }
    } else {
        t = calloc(1, sizeof *t);
        if (!t) { rc = -ENOMEM; goto out; }
        t->pid = pid;
        t->next = s->tasks[pid & 255];
        s->tasks[pid & 255] = t;
    }
    p = parent > 0 ? task_find(s, parent) : NULL;
    if (p) {
        for (int a = 0; a < 5; a++) t->attr[a] = se_strdup(p->attr[a]);
        t->attr[SA_PREV] = se_strdup(p->attr[SA_PREV]);
    } else {
        t->attr[SA_CUR] = default_ctx(s);
    }
out:
    pthread_mutex_unlock(&s->mu);
    return rc;
}

void aemusel_task_del(aemusel *s, int pid)
{
    pthread_mutex_lock(&s->mu);
    for (struct se_task **pp = &s->tasks[pid & 255]; *pp; pp = &(*pp)->next) {
        if ((*pp)->pid == pid) {
            struct se_task *t = *pp;
            *pp = t->next;
            for (int a = 0; a < 6; a++) free(t->attr[a]);
            free(t);
            break;
        }
    }
    pthread_mutex_unlock(&s->mu);
}

int aemusel_task_exists(aemusel *s, int pid)
{
    int r;
    pthread_mutex_lock(&s->mu);
    r = task_find(s, pid) != NULL;
    pthread_mutex_unlock(&s->mu);
    return r;
}

int aemusel_task_get(aemusel *s, int pid, const char *which, char *out, size_t cap)
{
    int a = attr_index(which), rc = 0;
    struct se_task *t;
    if (a < 0) return -EINVAL;
    pthread_mutex_lock(&s->mu);
    t = task_find(s, pid);
    if (!t) {
        /* getpidcon() of a process the daemon never saw: the caller (servicemanager, ...) then denies it without a word */
        se_log(s, "aemusel: attr/%s of pid %d: no such task (never registered, or a thread id)", which, pid);
        rc = -ESRCH; goto out;
    }
    if (a == SA_CUR && !t->attr[a]) t->attr[a] = kernel_ctx(s);
    if (t->attr[a]) {
        size_t n = strlen(t->attr[a]) + 1;
        if (n > cap) rc = -ERANGE; else { memcpy(out, t->attr[a], n); rc = (int)n; }
    }
out:
    pthread_mutex_unlock(&s->mu);
    return rc;
}

/* a context string the attr files accept: canonical or -EINVAL; an empty value resets */
static int canon(aemusel *s, const char *val, size_t len, char *out, size_t cap)
{
    char tmp[SE_CTX_MAX], *c = NULL;
    size_t n = len;
    uint32_t sid;
    if (len >= sizeof tmp) return -EINVAL;
    memcpy(tmp, val, len);
    while (n && (tmp[n - 1] == '\n' || tmp[n - 1] == 0)) n--;
    tmp[n] = 0;
    if (!n) { out[0] = 0; return 0; }
    if (!s->pdb) { snprintf(out, cap, "%s", tmp); return 1; }       /* nothing to validate against yet */
    se_bind(s);
    if (sepol_context_to_sid(tmp, n, &sid) < 0) return -EINVAL;
    { size_t l; if (sepol_sid_to_context(sid, &c, &l) < 0) return -EINVAL; }
    snprintf(out, cap, "%s", c);
    free(c);
    return 1;
}

int aemusel_task_set(aemusel *s, int pid, int actor, const char *which, const char *val, size_t len)
{
    int a = attr_index(which), rc;
    char nc[SE_CTX_MAX], cur[SE_CTX_MAX];
    struct se_task *t;
    if (a < 0 || a == SA_PREV) return -EACCES;
    pthread_mutex_lock(&s->mu);
    t = task_get_or_new(s, pid);
    if (!t) { rc = -ENOMEM; goto out; }
    if (actor != pid) { rc = -EACCES; goto out; }            /* a task writes only its own attributes */
    se_task_cur(s, pid, cur, sizeof cur);
    /*
     * Changed 2026-12-12: selinux_setprocattr asks process:setcurrent before it looks at the value, so a domain that may not
     * set its context gets EACCES for any write, a valid context or not; only a domain that may gets EINVAL for a bad one.
     * Parsing first answered EINVAL to an untrusted app, which a checker that compares the two errnos reads as a hooked kernel.
     */
    if (a == SA_CUR) {
        rc = se_check(s, cur, cur, "process", SETPERM[a], "");
        if (rc) goto out;
    }
    rc = canon(s, val, len, nc, sizeof nc);
    if (rc < 0) goto out;
    if (a == SA_CUR && rc == 0) { rc = -EINVAL; goto out; }  /* "current" cannot be cleared */
    if (rc == 1 || a != SA_CUR) {
        if (a != SA_CUR) {
            rc = se_check(s, cur, cur, "process", SETPERM[a], "");
            if (rc) goto out;
        }
        if (a == SA_CUR) {
            rc = se_check(s, cur, nc, "process", "dyntransition", "");
            if (rc) goto out;
        }
    }
    {
        char *dup = nc[0] ? strdup(nc) : NULL;
        free(t->attr[a]);
        t->attr[a] = dup;
        rc = 0;
    }
out:
    pthread_mutex_unlock(&s->mu);
    return rc < 0 ? rc : (int)len;
}

int aemusel_task_exec(aemusel *s, int pid, const char *file_ctx, unsigned flags, char *newctx, size_t cap)
{
    struct se_task *t;
    char old[SE_CTX_MAX], *nc = NULL;
    int rc = 0;
    (void)flags;
    pthread_mutex_lock(&s->mu);
    t = task_get_or_new(s, pid);
    if (!t) { rc = -ENOMEM; goto out; }
    se_task_cur(s, pid, old, sizeof old);
    if (!s->pdb) { nc = strdup(t->attr[SA_EXEC] ? t->attr[SA_EXEC] : old); goto commit; }
    if (t->attr[SA_EXEC]) nc = strdup(t->attr[SA_EXEC]);
    else {
        unsigned proc = (unsigned)se_class_by_name(s, "process");
        if (!proc || se_compute_sid(s, 0, old, file_ctx, proc, NULL, &nc)) nc = strdup(old);
    }
    if (!strcmp(nc, old)) {
        rc = se_check(s, old, file_ctx, "file", "execute_no_trans", "");
    } else {
        rc = se_check(s, old, nc, "process", "transition", "");
        if (!rc) rc = se_check(s, nc, file_ctx, "file", "entrypoint", "");
    }
    if (rc) goto out;
commit:
    free(t->attr[SA_PREV]);
    t->attr[SA_PREV] = strdup(old);
    free(t->attr[SA_CUR]);
    t->attr[SA_CUR] = strdup(nc);
    /* the exec/create attributes apply to one program only */
    for (int a = SA_EXEC; a <= SA_SOCKCREATE; a++) { free(t->attr[a]); t->attr[a] = NULL; }
    if (newctx) { size_t n = strlen(nc) + 1; if (n > cap) rc = -ERANGE; else { memcpy(newctx, nc, n); rc = (int)n; } }
out:
    free(nc);
    pthread_mutex_unlock(&s->mu);
    return rc;
}

/* the context of the guest's init: u:r:init:s0 when the policy has it (see aemusel_task_boot) */
static char *init_domain_ctx(aemusel *s)
{
    char *c = NULL;
    size_t n;
    uint32_t sid;
    if (!s->pdb) return NULL;
    se_bind(s);
    if (sepol_context_to_sid("u:r:init:s0", 11, &sid) == 0 && sepol_sid_to_context(sid, &c, &n) == 0) return c;
    /* a policy without that context: the "init" initial SID, if it names a domain and not a file type */
    c = NULL;
    if (sepol_sid_to_context(7 /* SECINITSID_INIT */, &c, &n) == 0 && c) {
        if (!strstr(c, ":object_r:")) return c;
        free(c);
    }
    return NULL;
}

/*
 * The first guest process. Not the "init" initial SID: Android's policy gives that one u:object_r:unlabeled:s0 (the kernel
 * starts init in the kernel domain, init loads the policy and re-executes itself into u:r:init:s0), so taking it made every
 * service of the boot a child of an "unlabeled" file type: no type_transition of init matched, each program kept that
 * context and every SELinux-aware daemon (servicemanager, hwservicemanager, property_service, ...) judged its clients as
 * unlabeled.
 */
int aemusel_task_boot(aemusel *s, int pid, const char *ctx)
{
    struct se_task *t;
    char *c = NULL;
    int rc = 0;
    pthread_mutex_lock(&s->mu);
    t = task_get_or_new(s, pid);
    if (!t) { rc = -ENOMEM; goto out; }
    c = ctx ? strdup(ctx) : init_domain_ctx(s);
    if (!c) c = strdup("u:r:init:s0");
    free(t->attr[SA_CUR]);
    t->attr[SA_CUR] = c;
    free(s->boot_ctx);
    s->boot_ctx = strdup(c);
out:
    pthread_mutex_unlock(&s->mu);
    return rc;
}
