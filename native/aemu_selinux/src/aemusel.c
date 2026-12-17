// SPDX-License-Identifier: GPL-3.0-or-later
// aemusel core: policy, decisions, tasks, file labels, sockets. See include/aemusel.h.
#define _GNU_SOURCE
#include "aemusel_priv.h"
#include <sepol/debug.h>
#include <sepol/handle.h>

#include <ctype.h>
#include <errno.h>
#include <regex.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sched.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/stat.h>

/* ------------------------------------------------------------------ small helpers */

char *se_strdup(const char *s) { return s ? strdup(s) : NULL; }

void se_log(aemusel *s, const char *fmt, ...)
{
    char line[1024];
    va_list ap;
    if (!s->cfg.log) return;
    va_start(ap, fmt);
    vsnprintf(line, sizeof line, fmt, ap);
    va_end(ap);
    s->cfg.log(s->cfg.log_user, line);
}

/* sepol keeps its policydb / sidtab in globals: point them at ours before every use (the big lock is held). */
void se_bind(aemusel *s)
{
    sepol_set_policydb(s->pdb);
    sepol_set_sidtab(&s->sidtab);
}

int se_has_policy(aemusel *s) { return s->pdb != NULL; }

static void copy_ctx(char *out, size_t cap, const char *ctx, int *rc)
{
    size_t n = strlen(ctx) + 1;
    if (n > cap) { *rc = -ERANGE; return; }
    memcpy(out, ctx, n);
    *rc = (int)n;
}

/* context string -> sid (0 + *sid) or -EINVAL */
static int ctx2sid(aemusel *s, const char *c, uint32_t *sid)
{
    if (!s->pdb || !c) return -EINVAL;
    se_bind(s);
    if (sepol_context_to_sid(c, strlen(c), sid) < 0) return -EINVAL;
    return 0;
}

int ctx2sid_pub(aemusel *s, const char *c, uint32_t *sid) { return ctx2sid(s, c, sid); }

static int sid2ctx(aemusel *s, uint32_t sid, char **out)
{
    size_t len;
    se_bind(s);
    if (sepol_sid_to_context(sid, out, &len) < 0) return -EINVAL;
    return 0;
}

static int type_permissive(aemusel *s, uint32_t sid)
{
    context_struct_t *c;
    if (s->cfg.force_permissive) return 1;
    c = sepol_sidtab_search(&s->sidtab, sid);
    return c && ebitmap_get_bit(&s->pdb->permissive_map, c->type);
}

/* ------------------------------------------------------------------ policy */

/*
 * Added for AEmulator Plus (2026-12-16). The engine starts stand-ins of its own (app_process services, the radio HAL) as the
 * guest's init, and a firmware's policy has no transition for them: enforcing, their exec is refused (exit 126), and so would
 * be what they register. A split policy gets a permissive domain for such services (aemusel_cil.c); a binary policy cannot be
 * extended that way, so there init's own domain is marked permissive. Only this daemon's copy changes, not the policy image.
 */
static void permit_init(aemusel *s, policydb_t *p)
{
    type_datum_t *t = hashtab_search(p->p_types.table, "init");
    if (!t) { se_log(s, "aemusel: the policy has no type \"init\", nothing made permissive"); return; }
    if (ebitmap_set_bit(&p->permissive_map, t->s.value, 1)) se_log(s, "aemusel: init could not be made permissive");
    else se_log(s, "aemusel: init is permissive (the engine's services run in it)");
}

aemusel *aemusel_new(const aemusel_cfg *cfg)
{
    aemusel *s = calloc(1, sizeof *s);
    if (!s) return NULL;
    sepol_debug(0);                              /* libsepol's own messages go to stderr otherwise */
    if (cfg) s->cfg = *cfg;
    if (!s->cfg.policyvers) s->cfg.policyvers = POLICYDB_VERSION_MAX;   /* 35 with libsepol 3.9: Android 17 ships 34+ (netlink_xperm) */
    if (s->cfg.mode == AEMUSEL_PERMISSIVE) s->cfg.force_permissive = 1;
    if (s->cfg.mode != AEMUSEL_ENFORCING) s->cfg.initial_enforce = 0;
    pthread_mutex_init(&s->mu, NULL);
    s->enforce = s->cfg.initial_enforce ? 1 : 0;
    s->checkreqprot = s->cfg.checkreqprot ? 1 : 0;
    s->avc_threshold = 512;
    s->static_status = calloc(1, 4096);
    s->status = s->static_status;
    se_status_update(s, 0);
    se_labels_open(s);
    return s;
}

static void policy_free(aemusel *s)
{
    if (s->pdb) {
        sepol_sidtab_destroy(&s->sidtab);
        policydb_destroy(s->pdb);
        free(s->pdb);
        s->pdb = NULL;
    }
    free(s->bool_pending);
    s->bool_pending = NULL;
    s->nbools = 0;
}

void aemusel_free(aemusel *s)
{
    if (!s) return;
    policy_free(s);
    se_tasks_free(s);
    free(s->boot_ctx);
    free(s->image_root);
    se_labels_free(s);
    aemusel_clear_file_contexts(s);
    free(s->blob);
    free(s->static_status);
    pthread_mutex_destroy(&s->mu);
    free(s);
}

void aemusel_set_status_page(aemusel *s, void *page)
{
    pthread_mutex_lock(&s->mu);
    if (page) {
        memcpy(page, s->status, 4096);
        s->status = page;
    } else {
        memcpy(s->static_status, s->status, 4096);
        s->status = s->static_status;
    }
    pthread_mutex_unlock(&s->mu);
}

/* struct selinux_kernel_status: version, sequence (odd while being changed), enforcing, policyload, deny_unknown */
/*
 * Before 6.10 the kernel allocates the page at its first open, with sequence 0 and policyload 0: the boot's policy load and
 * setenforce happen before that and are never counted. From 6.10 on they are.
 */
void se_status_update(aemusel *s, int policy_event)
{
    volatile uint32_t *p = (volatile uint32_t *)s->status;
    if (!s->status_live && !s->cfg.status_from_boot) {
        p[0] = 1;
        p[2] = (uint32_t)s->enforce;
        p[4] = s->pdb ? (s->pdb->handle_unknown == DENY_UNKNOWN && !s->cfg.force_permissive) : 0;
        return;
    }
    p[1]++;                                  /* odd: update in progress */
    __sync_synchronize();
    p[0] = 1;
    p[2] = (uint32_t)s->enforce;
    if (policy_event) p[3] = s->policyload;   /* setenforce leaves it alone */
    p[4] = s->pdb ? (s->pdb->handle_unknown == DENY_UNKNOWN && !s->cfg.force_permissive) : 0;   /* see N_DENY in aemusel_fs.c */
    __sync_synchronize();
    p[1]++;                                  /* even: done */
}

void se_status_open(aemusel *s) { s->status_live = 1; }

uint32_t aemusel_policy_generation(aemusel *s)
{
    uint32_t v;
    pthread_mutex_lock(&s->mu);
    v = s->policyload;
    pthread_mutex_unlock(&s->mu);
    return v;
}

int aemusel_mode(aemusel *s) { return s->cfg.mode; }

int aemusel_policy_loaded(aemusel *s)
{
    int r;
    pthread_mutex_lock(&s->mu);
    r = s->pdb != NULL;
    pthread_mutex_unlock(&s->mu);
    return r;
}

const void *aemusel_policy_blob(aemusel *s, size_t *len)
{
    const void *r;
    pthread_mutex_lock(&s->mu);
    r = s->blob;
    if (len) *len = s->blob_len;
    pthread_mutex_unlock(&s->mu);
    return r;
}

/* libsepol's own reason for a refusal (a policy version past its range, an unknown record, ...) goes to the daemon's log: the
 * bare "the policy cannot be read" said nothing, and the default handler writes to a stderr nobody keeps. */
/* the version field of a binary policy: magic, length of the "SE Linux" string, the string, then the version (little endian) */
static unsigned policy_version_field(const void *data, size_t len)
{
    const uint8_t *b = data;
    uint32_t l;
    if (len < 12) return 0;
    l = b[4] | b[5] << 8 | b[6] << 16 | (uint32_t)b[7] << 24;
    if (l > 32 || len < 8 + (size_t)l + 4) return 0;
    b += 8 + l;
    return b[0] | b[1] << 8 | b[2] << 16 | (unsigned)b[3] << 24;
}

static void sepol_to_log(void *varg, sepol_handle_t *h, const char *fmt, ...)
{
    char msg[512];
    va_list ap;
    aemusel *s = varg;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof msg, fmt, ap);
    va_end(ap);
    se_log(s, "libsepol %s.%s: %s", sepol_msg_get_channel(h), sepol_msg_get_fname(h), msg);
}

int se_load_policy_locked(aemusel *s, const void *data, size_t len)
{
    policydb_t *np;
    sidtab_t ns;
    struct policy_file pf;
    uint8_t *copy;

    if (s->cfg.mode == AEMUSEL_DISABLED) return -ENOENT;
    if (len < 16 || len > (64u << 20)) return -EINVAL;
    np = calloc(1, sizeof *np);
    copy = malloc(len);
    if (!np || !copy) { free(np); free(copy); return -ENOMEM; }
    memcpy(copy, data, len);
    if (policydb_init(np)) { free(np); free(copy); return -ENOMEM; }
    policy_file_init(&pf);
    pf.type = PF_USE_MEMORY;
    pf.data = (char *)copy;
    pf.len = len;
    sepol_handle_t *sh = sepol_handle_create();
    if (sh) { sepol_msg_set_callback(sh, sepol_to_log, s); pf.handle = sh; }
    int rd = policydb_read(np, &pf, 0);
    if (sh) sepol_handle_destroy(sh);
    if (rd) {
        policydb_destroy(np); free(np); free(copy);
        se_log(s, "aemusel: the policy cannot be read (%zu bytes, policy version field %u; this libsepol reads %d to %d)", len,
               policy_version_field(data, len),
               POLICYDB_VERSION_MIN, POLICYDB_VERSION_MAX);
        return -EINVAL;
    }
    if (np->policy_type != POLICY_KERN) {
        policydb_destroy(np); free(np); free(copy);
        return -EINVAL;
    }
    if (policydb_load_isids(np, &ns)) {                 /* (this initialises the sidtab itself) */
        policydb_destroy(np); free(np); free(copy);
        return -EINVAL;
    }
    evaluate_conds(np);
    if (s->cfg.permissive_init) permit_init(s, np);
    if ((int)np->policyvers > s->cfg.policyvers) {
        se_log(s, "aemusel: policy version %u is newer than policyvers %d", np->policyvers, s->cfg.policyvers);
        sepol_sidtab_destroy(&ns); policydb_destroy(np); free(np); free(copy);
        return -EINVAL;
    }

    policy_free(s);
    s->pdb = np;
    s->sidtab = ns;
    free(s->blob);
    s->blob = copy;
    s->blob_len = len;
    s->nbools = np->p_bools.nprim;
    s->bool_pending = calloc(s->nbools ? s->nbools : 1, sizeof(int));
    for (unsigned i = 0; i < s->nbools; i++)
        s->bool_pending[i] = np->bool_val_to_struct[i]->state;
    s->policyload++;
    se_avc_flush(s);                                    /* avc_ss_reset(): the cache is dropped with the old policy (its counters stay) */
    se_status_update(s, 1);
    se_log(s, "aemusel: policy loaded, version %u, %u classes, mls %d", np->policyvers, np->p_classes.nprim, np->mls);
    return 0;
}

int aemusel_load_policy(aemusel *s, const void *data, size_t len)
{
    int rc;
    pthread_mutex_lock(&s->mu);
    rc = se_load_policy_locked(s, data, len);
    pthread_mutex_unlock(&s->mu);
    return rc;
}

/* ------------------------------------------------------------------ decisions */

int se_class_by_name(aemusel *s, const char *name)
{
    sepol_security_class_t c;
    if (!s->pdb) return 0;
    se_bind(s);
    if (sepol_string_to_security_class(name, &c) < 0) return 0;
    return (int)c;
}

int aemusel_class_index(aemusel *s, const char *name)
{
    int r;
    pthread_mutex_lock(&s->mu);
    r = se_class_by_name(s, name);
    pthread_mutex_unlock(&s->mu);
    return r;
}

/* av bit mask of a space separated list. *unknown is set when a name is not in the policy. */
static uint32_t perms_mask(aemusel *s, unsigned cls, const char *perms, int *unknown)
{
    char buf[256], *tok, *save;
    uint32_t m = 0;
    strncpy(buf, perms, sizeof buf - 1);
    buf[sizeof buf - 1] = 0;
    se_bind(s);
    for (tok = strtok_r(buf, " \t,{}", &save); tok; tok = strtok_r(NULL, " \t,{}", &save)) {
        sepol_access_vector_t v;
        if (sepol_string_to_av_perm(cls, tok, &v) < 0) { *unknown = 1; continue; }
        m |= v;
    }
    return m;
}

static int compute_av_sid(aemusel *s, uint32_t ss, uint32_t ts, unsigned cls, struct aemusel_avd *a)
{
    struct sepol_av_decision d;
    memset(a, 0, sizeof *a);
    se_bind(s);
    /*
     * Added 2026-12-12: a class the policy does not have (0, or above the last one). The kernel's selinuxfs "access" answers
     * that with a normal six-field reply that allows nothing (allowed=0, auditdeny=ffffffff), after both contexts were
     * checked; only an unknown context is an EINVAL. Apps use class 0 as a "does this context exist" oracle (DirtySepolicy's
     * original queries), so EINVAL for two valid contexts made every such control fail.
     */
    if (s->pdb && (cls == 0 || cls > s->pdb->p_classes.nprim)) {
        a->decided = 0xffffffffu;
        a->auditdeny = 0xffffffffu;
        a->seqno = s->policyload;
        a->flags = type_permissive(s, ss) ? AEMUSEL_AVD_PERMISSIVE : 0;
        return 0;
    }
    if (sepol_compute_av(ss, ts, cls, 0, &d) < 0) return -EINVAL;
    a->allowed = d.allowed;
    a->decided = 0xffffffffu;
    a->auditallow = d.auditallow;
    a->auditdeny = d.auditdeny;
    a->seqno = s->policyload;
    a->flags = type_permissive(s, ss) ? AEMUSEL_AVD_PERMISSIVE : 0;
    return 0;
}

int se_compute_av(aemusel *s, const char *scon, const char *tcon, unsigned cls, struct aemusel_avd *a)
{
    uint32_t ss, ts;
    int rc = ctx2sid(s, scon, &ss);
    if (!rc) rc = ctx2sid(s, tcon, &ts);
    if (rc) return rc;
    return compute_av_sid(s, ss, ts, cls, a);
}

int aemusel_compute_av(aemusel *s, const char *scon, const char *tcon, unsigned cls, struct aemusel_avd *a)
{
    int rc;
    pthread_mutex_lock(&s->mu);
    rc = se_compute_av(s, scon, tcon, cls, a);
    pthread_mutex_unlock(&s->mu);
    return rc;
}

int aemusel_enforcing(aemusel *s)
{
    int r;
    pthread_mutex_lock(&s->mu);
    r = s->enforce;
    pthread_mutex_unlock(&s->mu);
    return r;
}


/* ------------------------------------------------------------------ AVC statistics (see struct se_avc) */

static __thread int se_cpu_hint = -1;
void se_set_cpu(int cpu) { se_cpu_hint = cpu; }

static unsigned se_possible_cpus(void)
{
    unsigned n = 0;
    FILE *f = fopen("/sys/devices/system/cpu/possible", "r");     /* "0-7" */
    if (f) {
        char b[64] = { 0 };
        if (fgets(b, sizeof b, f)) {
            const char *d = strrchr(b, '-');
            n = (unsigned)atoi(d ? d + 1 : b) + 1;
        }
        fclose(f);
    }
    if (!n) { long c = sysconf(_SC_NPROCESSORS_CONF); n = c > 0 ? (unsigned)c : 1; }
    return n > SE_AVC_CPUS ? SE_AVC_CPUS : n;
}

static uint64_t fnv(uint64_t h, const char *s)
{
    for (; *s; s++) { h ^= (unsigned char)*s; h *= 1099511628211ull; }
    return (h ^ 0xff) * 1099511628211ull;
}

static int avc_has(struct se_avcent **tab, uint64_t key)
{
    for (struct se_avcent *e = tab[key % SE_AVC_SLOTS]; e; e = e->next) if (e->key == key) return 1;
    return 0;
}

static void avc_add(struct se_avcent **tab, unsigned *n, uint64_t key)
{
    struct se_avcent *e = calloc(1, sizeof *e);
    if (!e) return;
    e->key = key;
    e->next = tab[key % SE_AVC_SLOTS];
    tab[key % SE_AVC_SLOTS] = e;
    (*n)++;
}

/* a kernel's avc_reclaim_node(): the node of the longest... any slot's first entry, AVC_CACHE_RECLAIM (16) at a time */
static unsigned avc_reclaim(struct se_avc *a)
{
    unsigned done = 0;
    for (unsigned i = 0, k = (unsigned)(a->entries * 2654435761u) % SE_AVC_SLOTS; i < SE_AVC_SLOTS && done < 16; i++) {
        struct se_avcent **pp = &a->cache[(k + i) % SE_AVC_SLOTS];
        if (*pp) { struct se_avcent *e = *pp; *pp = e->next; free(e); a->entries--; done++; }
    }
    return done;
}

void se_avc_flush(aemusel *s)
{
    struct se_avc *a = &s->avc;
    for (int i = 0; i < SE_AVC_SLOTS; i++) {
        while (a->cache[i]) { struct se_avcent *e = a->cache[i]; a->cache[i] = e->next; free(e); }
    }
    a->entries = 0;
}

/* one decision for the guest, made under s->mu: avc_has_perm() */
void se_avc_note(aemusel *s, const char *scon, const char *tcon, const char *tclass)
{
    struct se_avc *a = &s->avc;
    uint64_t key = fnv(fnv(fnv(1469598103934665603ull, scon), tcon), tclass);
    unsigned cpu;

    if (!a->ncpu) a->ncpu = se_possible_cpus();
    cpu = se_cpu_hint >= 0 ? (unsigned)se_cpu_hint : (unsigned)sched_getcpu();
    if (cpu >= a->ncpu) cpu %= a->ncpu;
    a->row[cpu][0]++;                                              /* lookups */
    if (!avc_has(a->sids, fnv(1469598103934665603ull, scon))) avc_add(a->sids, &a->sid_entries, fnv(1469598103934665603ull, scon));
    if (!avc_has(a->sids, fnv(1469598103934665603ull, tcon))) avc_add(a->sids, &a->sid_entries, fnv(1469598103934665603ull, tcon));
    if (avc_has(a->cache, key)) { a->row[cpu][1]++; return; }      /* hits */
    a->row[cpu][2]++;                                              /* misses */
    if (a->entries >= (s->avc_threshold ? s->avc_threshold : 512)) {
        unsigned r = avc_reclaim(a);
        a->row[cpu][4] += r;                                       /* reclaims */
        a->row[cpu][5] += r;                                       /* frees */
    }
    avc_add(a->cache, &a->entries, key);
    a->row[cpu][3]++;                                              /* allocations */
}

size_t se_avc_cache_stats(aemusel *s, char *out, size_t cap)
{
    struct se_avc *a = &s->avc;
    size_t n = (size_t)snprintf(out, cap, "lookups hits misses allocations reclaims frees\n");
    if (!a->ncpu) a->ncpu = se_possible_cpus();
    for (unsigned c = 0; c < a->ncpu && n < cap; c++)               /* one row per possible CPU, as avc_get_cache_stats' seq file */
        n += (size_t)snprintf(out + n, cap - n, "%llu %llu %llu %llu %llu %llu\n",
                              (unsigned long long)a->row[c][0], (unsigned long long)a->row[c][1],
                              (unsigned long long)a->row[c][2], (unsigned long long)a->row[c][3],
                              (unsigned long long)a->row[c][4], (unsigned long long)a->row[c][5]);
    return n < cap ? n : cap - 1;
}

/* "entries: N\nbuckets used: U/512\nlongest chain: L\n" of the AVC cache (sidtab = 0) or of the SID table's hash */
size_t se_avc_hash_stats(aemusel *s, int sidtab, char *out, size_t cap)
{
    struct se_avc *a = &s->avc;
    struct se_avcent **tab = sidtab ? a->sids : a->cache;
    unsigned used = 0, longest = 0, entries = sidtab ? (a->sid_entries > (unsigned)s->sidtab.nel ? a->sid_entries : (unsigned)s->sidtab.nel) : a->entries;

    for (int i = 0; i < SE_AVC_SLOTS; i++) {
        unsigned c = 0;
        for (struct se_avcent *e = tab[i]; e; e = e->next) c++;
        if (c) used++;
        if (c > longest) longest = c;
    }
    return (size_t)snprintf(out, cap, "entries: %u\nbuckets used: %u/%d\nlongest chain: %u\n", entries, used, SE_AVC_SLOTS, longest);
}

/* the actual check: 0 allowed, -EACCES denied */
int se_check(aemusel *s, const char *scon, const char *tcon, const char *tclass, const char *perms,
             const char *extra)
{
    uint32_t ss, ts, req, denied;
    unsigned cls;
    int unk = 0;
    struct aemusel_avd a;

    if (!s->pdb) return 0;                       /* no policy: the kernel allows everything */
    if (ctx2sid(s, scon, &ss) || ctx2sid(s, tcon, &ts)) {
        /* a context the policy does not know: the unlabeled one is judged instead, as after a reload */
        if (ctx2sid(s, scon, &ss)) ss = SE_SID_KERNEL;
        if (ctx2sid(s, tcon, &ts)) ts = SE_SID_UNLABELED;
    }
    cls = (unsigned)se_class_by_name(s, tclass);
    if (!cls) return s->pdb->handle_unknown == DENY_UNKNOWN && !s->cfg.force_permissive ? -EACCES : 0;
    req = perms_mask(s, cls, perms, &unk);
    if (compute_av_sid(s, ss, ts, cls, &a)) return -EINVAL;
    se_avc_note(s, scon, tcon, tclass);
    denied = req & ~a.allowed;
    if (unk && s->pdb->handle_unknown == DENY_UNKNOWN) denied |= 0x80000000u;
    if (denied) {
        int perm = (a.flags & AEMUSEL_AVD_PERMISSIVE) || !s->enforce;
        if (denied & a.auditdeny) {
            const char *pl = sepol_av_to_string(s->pdb, cls, denied & 0x7fffffff);
            se_log(s, "avc:  denied  { %s } for %s%sscontext=%s tcontext=%s tclass=%s permissive=%d",
                   pl ? pl + (pl[0] == ' ' ? 1 : 0) : "?", extra ? extra : "", extra && *extra ? " " : "",
                   scon, tcon, tclass, perm);
            (void)0;
        }
        return perm ? 0 : -EACCES;
    }
    if (req & a.auditallow) {
        const char *pl = sepol_av_to_string(s->pdb, cls, req & a.auditallow);
        se_log(s, "avc:  granted  { %s } for %s%sscontext=%s tcontext=%s tclass=%s",
               pl ? pl + (pl[0] == ' ' ? 1 : 0) : "?", extra ? extra : "", extra && *extra ? " " : "", scon, tcon,
               tclass);
        (void)0;
    }
    return 0;
}

int aemusel_check(aemusel *s, const char *scon, const char *tcon, const char *tclass, const char *perms,
                  const char *extra)
{
    int rc;
    pthread_mutex_lock(&s->mu);
    rc = se_check(s, scon, tcon, tclass, perms, extra);
    pthread_mutex_unlock(&s->mu);
    return rc;
}

/* actor -> security:<perm> (target is the "security" initial SID) */
int se_check_security(aemusel *s, int actor_pid, const char *perm)
{
    char *tc = NULL, ac[SE_CTX_MAX];
    int rc;
    if (!s->pdb) return 0;
    if (sid2ctx(s, SE_SID_SECURITY, &tc)) return 0;
    se_task_cur(s, actor_pid, ac, sizeof ac);
    rc = se_check(s, ac, tc, "security", perm, "");
    free(tc);
    return rc;
}

int aemusel_canon_context(aemusel *s, const char *in, size_t inlen, char *out, size_t cap)
{
    uint32_t sid;
    char *c = NULL, tmp[SE_CTX_MAX];
    int rc;
    if (inlen >= sizeof tmp) return -EINVAL;
    memcpy(tmp, in, inlen);
    tmp[inlen] = 0;
    while (inlen && (tmp[inlen - 1] == '\n' || tmp[inlen - 1] == 0)) tmp[--inlen] = 0;
    pthread_mutex_lock(&s->mu);
    rc = ctx2sid(s, tmp, &sid);
    if (!rc) rc = sid2ctx(s, sid, &c);
    if (!rc) { int n; copy_ctx(out, cap, c, &n); rc = n; free(c); }
    pthread_mutex_unlock(&s->mu);
    return rc;
}

/* sid-level compute helpers for the transactional files; the result is a freshly allocated canonical context */
int se_compute_sid(aemusel *s, int kind, const char *scon, const char *tcon, unsigned cls, const char *name,
                   char **out)
{
    uint32_t ss, ts, ns;
    int rc = ctx2sid(s, scon, &ss);
    if (!rc) rc = ctx2sid(s, tcon, &ts);
    if (rc) return rc;
    se_bind(s);
    switch (kind) {
    case 0: rc = name ? sepol_transition_sid_name(ss, ts, cls, name, &ns) : sepol_transition_sid(ss, ts, cls, &ns); break;
    case 1: rc = sepol_member_sid(ss, ts, cls, &ns); break;
    default: rc = sepol_change_sid(ss, ts, cls, &ns); break;
    }
    if (rc < 0) return rc == -EACCES ? -EACCES : -EINVAL;
    return sid2ctx(s, ns, out);
}

int aemusel_ioctl_allowed(aemusel *s, const char *scon, const char *tcon, const char *tclass, unsigned cmd)
{
    uint32_t ss, ts;
    unsigned cls;
    context_struct_t *sc, *tc;
    int res = 1;
    pthread_mutex_lock(&s->mu);
    if (!s->pdb || ctx2sid(s, scon, &ss) || ctx2sid(s, tcon, &ts) || !(cls = (unsigned)se_class_by_name(s, tclass)))
        goto out;
    sc = sepol_sidtab_search(&s->sidtab, ss);
    tc = sepol_sidtab_search(&s->sidtab, ts);
    if (!sc || !tc) goto out;
    {
        /* a type attribute pair may carry the rule: walk the attributes of source and target */
        ebitmap_node_t *sn, *tn;
        unsigned sb, tb;
        int found = 0, allowed = 0;
        ebitmap_for_each_positive_bit(&s->pdb->type_attr_map[sc->type - 1], sn, sb) {
            ebitmap_for_each_positive_bit(&s->pdb->type_attr_map[tc->type - 1], tn, tb) {
                avtab_key_t k;
                avtab_ptr_t n;
                k.source_type = sb + 1; k.target_type = tb + 1; k.target_class = cls;
                k.specified = AVTAB_XPERMS_ALLOWED;
                for (n = avtab_search_node(&s->pdb->te_avtab, &k); n;
                     n = avtab_search_node_next(n, AVTAB_XPERMS_ALLOWED)) {
                    avtab_extended_perms_t *x = n->datum.xperms;
                    if (!x || x->specified != AVTAB_XPERMS_IOCTLFUNCTION) continue;
                    found = 1;
                    if (x->driver == (cmd >> 8) && (x->perms[(cmd & 0xff) >> 5] & (1u << (cmd & 31)))) allowed = 1;
                }
            }
        }
        if (found) res = allowed;
    }
out:
    pthread_mutex_unlock(&s->mu);
    return res;
}

/* ------------------------------------------------------------------ sockets */

int aemusel_socket_label(aemusel *s, int pid, int domain, int type, int protocol, char *out, size_t cap)
{
    char cur[SE_CTX_MAX], *nc = NULL;
    const char *cls = aemusel_socket_class(s, domain, type, protocol);
    int rc;
    pthread_mutex_lock(&s->mu);
    se_task_cur(s, pid, cur, sizeof cur);
    {
        const char *sc = se_task_attr(s, pid, 3 /* sockcreate */);
        if (sc && *sc) { copy_ctx(out, cap, sc, &rc); goto done; }
    }
    if (!s->pdb) { copy_ctx(out, cap, cur, &rc); goto done; }
    {
        unsigned c = (unsigned)se_class_by_name(s, cls);
        if (!c) c = (unsigned)se_class_by_name(s, "socket");
        if (!c || se_compute_sid(s, 0, cur, cur, c, NULL, &nc)) { copy_ctx(out, cap, cur, &rc); goto done; }
        copy_ctx(out, cap, nc, &rc);
        free(nc);
    }
done:
    pthread_mutex_unlock(&s->mu);
    return rc;
}
