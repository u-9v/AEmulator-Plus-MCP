// SPDX-License-Identifier: GPL-3.0-or-later
// The virtual /sys/fs/selinux: the files, formats and permission checks of the Linux kernel's selinuxfs, answered
// from the loaded policy. Paths are relative to the mount point ("" is the root, "booleans/foo", "class/file/index").
#define _GNU_SOURCE
#include "aemusel_priv.h"

#include <errno.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>

#define TXN_LIMIT (4096 - 8)

enum {
    N_NONE, N_ROOT, N_LOAD, N_ENFORCE, N_CONTEXT, N_ACCESS, N_CREATE, N_RELABEL, N_USER, N_POLICYVERS, N_COMMIT,
    N_MLS, N_MEMBER, N_CHECKREQ, N_REJECT, N_DENY, N_STATUS, N_POLICY, N_VALIDATE, N_NULL,
    N_DIR_BOOLS, N_BOOL, N_DIR_CLASS, N_DIR_CLASSC, N_CLASS_INDEX, N_DIR_PERMS, N_PERM,
    N_DIR_CAPS, N_CAP, N_DIR_ICTX, N_ICTX, N_DIR_AVC, N_AVC_THRESHOLD, N_AVC_HASH, N_AVC_STATS, N_DIR_SS, N_SS_HASH,
};

static const struct { const char *name; int kind; unsigned mode; } ROOT[] = {
    { "load", N_LOAD, 0600 }, { "enforce", N_ENFORCE, 0644 }, { "context", N_CONTEXT, 0666 },
    { "access", N_ACCESS, 0666 }, { "create", N_CREATE, 0666 }, { "relabel", N_RELABEL, 0666 },
    { "user", N_USER, 0666 }, { "policyvers", N_POLICYVERS, 0444 }, { "commit_pending_bools", N_COMMIT, 0200 },
    { "mls", N_MLS, 0444 }, { "member", N_MEMBER, 0666 }, { "checkreqprot", N_CHECKREQ, 0644 },
    { "reject_unknown", N_REJECT, 0444 }, { "deny_unknown", N_DENY, 0444 }, { "status", N_STATUS, 0444 },
    { "policy", N_POLICY, 0444 }, { "validatetrans", N_VALIDATE, 0222 }, { "null", N_NULL, 0666 },
    { "booleans", N_DIR_BOOLS, 0755 }, { "class", N_DIR_CLASS, 0755 }, { "policy_capabilities", N_DIR_CAPS, 0755 },
    { "initial_contexts", N_DIR_ICTX, 0755 }, { "avc", N_DIR_AVC, 0755 }, { "ss", N_DIR_SS, 0755 },
};

static const char *const ISID[] = {
    NULL, "kernel", "security", "unlabeled", "fs", "file", "file_labels", "init", "any_socket", "port", "netif",
    "netmsg", "node", "igmp_packet", "icmp_socket", "tcp_socket", "sysctl_modprobe", "sysctl", "sysctl_fs",
    "sysctl_kernel", "sysctl_net", "sysctl_net_unix", "sysctl_vm", "sysctl_dev", "kmod", "policy", "scmp_packet",
    "devnull",
};
#define NISID ((int)(sizeof ISID / sizeof ISID[0]))

static const char *const POLCAP[] = {
    "network_peer_controls", "open_perms", "extended_socket_class", "always_check_network", "cgroup_seclabel",
    "nnp_nosuid_transition", "genfs_seclabel_symlinks", "ioctl_skip_cloexec", "userspace_initial_context",
    "netlink_xperm", "netif_wildcard", "genfs_seclabel_wildcard", "functionfs_seclabel", "memfd_class",
};
#define NPOLCAP ((int)(sizeof POLCAP / sizeof POLCAP[0]))

struct node {
    int kind;
    unsigned mode;
    int idx, cls;                  /* bool index / class value / perm value / isid / capability */
    char name[128];
};

struct aemusel_fh {
    aemusel *s;
    struct node n;
    int actor, writable;
    char *reply;
    size_t reply_len;
    int have_reply;
    int txn_used;                  /* simple_transaction: one write per open, whatever its outcome (a later one is EBUSY) */
    char *copy;                    /* a snapshot where the content has to stay stable between reads */
    size_t copy_len;
};

/* ------------------------------------------------------------------ path -> node */

struct permcollect { char *name[64]; unsigned val[64]; int n; };

static int collect_perm(hashtab_key_t k, hashtab_datum_t d, void *arg)
{
    struct permcollect *pc = arg;
    if (pc->n < 64) { pc->name[pc->n] = (char *)k; pc->val[pc->n] = ((perm_datum_t *)d)->s.value; pc->n++; }
    return 0;
}

static void class_perms(aemusel *s, unsigned cls, struct permcollect *pc)
{
    class_datum_t *c;
    pc->n = 0;
    if (!s->pdb || cls < 1 || cls > s->pdb->p_classes.nprim) return;
    c = s->pdb->class_val_to_struct[cls - 1];
    if (!c) return;
    if (c->comdatum) hashtab_map(c->comdatum->permissions.table, collect_perm, pc);
    hashtab_map(c->permissions.table, collect_perm, pc);
}

static int class_by_name_val(aemusel *s, const char *name)
{
    if (!s->pdb) return 0;
    for (unsigned i = 0; i < s->pdb->p_classes.nprim; i++)
        if (s->pdb->p_class_val_to_name[i] && !strcmp(s->pdb->p_class_val_to_name[i], name)) return (int)i + 1;
    return 0;
}

static int resolve(aemusel *s, const char *rel, struct node *n)
{
    char buf[256], *p[4] = { 0 };
    int np = 0;
    memset(n, 0, sizeof *n);
    while (*rel == '/') rel++;
    snprintf(buf, sizeof buf, "%s", rel);
    for (size_t l = strlen(buf); l && buf[l - 1] == '/'; ) buf[--l] = 0;
    if (!buf[0]) { n->kind = N_ROOT; n->mode = 0755; return 0; }
    /* 2026-12-11: "." names the directory itself: libselinux stats class/<c>/perms/. before it trusts a class, and without this
     * the lookup ended in ENOENT = "Unknown class" (servicemanager / hwservicemanager refuse every registration when enforcing) */
    for (char *t = strtok(buf, "/"); t; t = strtok(NULL, "/")) {
        if (!strcmp(t, ".")) continue;
        if (!strcmp(t, "..")) { if (np) np--; continue; }   /* libselinux then stats class/<c>/perms/.. */
        if (np == 4) return -ENOENT;
        p[np++] = t;
    }
    if (!np) { n->kind = N_ROOT; n->mode = 0755; return 0; }
    snprintf(n->name, sizeof n->name, "%s", p[np - 1]);
    for (unsigned i = 0; i < sizeof ROOT / sizeof ROOT[0]; i++) {
        if (strcmp(p[0], ROOT[i].name)) continue;
        n->kind = ROOT[i].kind;
        n->mode = ROOT[i].mode;
        if (np == 1) return 0;
        break;
    }
    if (!n->kind) return -ENOENT;
    switch (n->kind) {
    case N_DIR_BOOLS:
        if (np != 2 || !s->pdb) return -ENOENT;
        for (unsigned i = 0; i < s->nbools; i++)
            if (s->pdb->p_bool_val_to_name[i] && !strcmp(s->pdb->p_bool_val_to_name[i], p[1])) {
                n->kind = N_BOOL; n->idx = (int)i; n->mode = 0644; return 0;
            }
        return -ENOENT;
    case N_DIR_CLASS: {
        int c = np >= 2 ? class_by_name_val(s, p[1]) : 0;
        if (!c) return -ENOENT;
        n->cls = c;
        if (np == 2) { n->kind = N_DIR_CLASSC; n->mode = 0755; return 0; }
        if (!strcmp(p[2], "index") && np == 3) { n->kind = N_CLASS_INDEX; n->mode = 0444; return 0; }
        if (!strcmp(p[2], "perms")) {
            struct permcollect pc;
            if (np == 3) { n->kind = N_DIR_PERMS; n->mode = 0755; return 0; }
            class_perms(s, (unsigned)c, &pc);
            for (int i = 0; i < pc.n; i++)
                if (!strcmp(pc.name[i], p[3])) { n->kind = N_PERM; n->idx = (int)pc.val[i]; n->mode = 0444; return 0; }
        }
        return -ENOENT;
    }
    case N_DIR_CAPS:
        if (np != 2) return -ENOENT;
        for (int i = 0; i < NPOLCAP; i++) if (!strcmp(POLCAP[i], p[1])) { n->kind = N_CAP; n->idx = i; n->mode = 0444; return 0; }
        return -ENOENT;
    case N_DIR_ICTX:
        if (np != 2) return -ENOENT;
        for (int i = 1; i < NISID; i++) if (!strcmp(ISID[i], p[1])) { n->kind = N_ICTX; n->idx = i; n->mode = 0444; return 0; }
        return -ENOENT;
    case N_DIR_AVC:
        if (np != 2) return -ENOENT;
        if (!strcmp(p[1], "cache_threshold")) { n->kind = N_AVC_THRESHOLD; n->mode = 0644; return 0; }
        if (!strcmp(p[1], "hash_stats")) { n->kind = N_AVC_HASH; n->mode = 0444; return 0; }
        if (!strcmp(p[1], "cache_stats")) { n->kind = N_AVC_STATS; n->mode = 0444; return 0; }
        return -ENOENT;
    case N_DIR_SS:
        if (np == 2 && !strcmp(p[1], "sidtab_hash_stats")) { n->kind = N_SS_HASH; n->mode = 0444; return 0; }
        return -ENOENT;
    default:
        return -ENOENT;                          /* a plain file has no children */
    }
}

static int is_dir(int k)
{
    return k == N_ROOT || k == N_DIR_BOOLS || k == N_DIR_CLASS || k == N_DIR_CLASSC || k == N_DIR_PERMS ||
           k == N_DIR_CAPS || k == N_DIR_ICTX || k == N_DIR_AVC || k == N_DIR_SS;
}

static unsigned long long fake_ino(const char *rel)
{
    unsigned long long h = 1469598103934665603ull;
    for (; *rel; rel++) h = (h ^ (unsigned char)*rel) * 1099511628211ull;
    return (h & 0xfffffff) + 0x10000;
}

int aemusel_fs_stat(aemusel *s, const char *rel, struct aemusel_stat *st)
{
    struct node n;
    int rc;
    if (s->cfg.mode == AEMUSEL_DISABLED) return -ENOENT;
    pthread_mutex_lock(&s->mu);
    rc = resolve(s, rel, &n);
    if (!rc) {
        memset(st, 0, sizeof *st);
        st->is_dir = is_dir(n.kind);
        st->is_chr = n.kind == N_NULL;
        st->mode = n.mode;
        st->ino = fake_ino(rel);
        st->size = n.kind == N_STATUS ? 4096 : n.kind == N_POLICY ? s->blob_len : 0;
    }
    pthread_mutex_unlock(&s->mu);
    return rc;
}

int aemusel_fs_readdir(aemusel *s, const char *rel, int (*cb)(void *, const char *, int), void *u)
{
    struct node n;
    int rc;
    if (s->cfg.mode == AEMUSEL_DISABLED) return -ENOENT;
    pthread_mutex_lock(&s->mu);
    rc = resolve(s, rel, &n);
    if (rc || !is_dir(n.kind)) { pthread_mutex_unlock(&s->mu); return rc ? rc : -ENOTDIR; }
    switch (n.kind) {
    case N_ROOT:
        for (unsigned i = 0; i < sizeof ROOT / sizeof ROOT[0]; i++) if (cb(u, ROOT[i].name, is_dir(ROOT[i].kind))) break;
        break;
    case N_DIR_BOOLS:
        for (unsigned i = 0; s->pdb && i < s->nbools; i++) if (cb(u, s->pdb->p_bool_val_to_name[i], 0)) break;
        break;
    case N_DIR_CLASS:
        for (unsigned i = 0; s->pdb && i < s->pdb->p_classes.nprim; i++)
            if (s->pdb->p_class_val_to_name[i] && cb(u, s->pdb->p_class_val_to_name[i], 1)) break;
        break;
    case N_DIR_CLASSC:
        if (!cb(u, "index", 0)) cb(u, "perms", 1);
        break;
    case N_DIR_PERMS: {
        struct permcollect pc;
        class_perms(s, (unsigned)n.cls, &pc);
        for (int i = 0; i < pc.n; i++) if (cb(u, pc.name[i], 0)) break;
        break;
    }
    case N_DIR_CAPS:
        for (int i = 0; i < NPOLCAP; i++) if (cb(u, POLCAP[i], 0)) break;
        break;
    case N_DIR_ICTX:
        for (int i = 1; i < NISID; i++) if (cb(u, ISID[i], 0)) break;
        break;
    case N_DIR_AVC:
        if (!cb(u, "cache_threshold", 0) && !cb(u, "hash_stats", 0)) cb(u, "cache_stats", 0);
        break;
    case N_DIR_SS:
        cb(u, "sidtab_hash_stats", 0);
        break;
    }
    pthread_mutex_unlock(&s->mu);
    return 0;
}

/* ------------------------------------------------------------------ open / close */

int aemusel_fs_open(aemusel *s, int actor, const char *rel, int writable, aemusel_fh **out)
{
    struct node n;
    aemusel_fh *h;
    int rc;
    if (s->cfg.mode == AEMUSEL_DISABLED) return -ENOENT;
    pthread_mutex_lock(&s->mu);
    rc = resolve(s, rel, &n);
    if (rc) goto out;
    if (is_dir(n.kind)) { rc = -EISDIR; goto out; }
    if (writable && !(n.mode & 0222)) { rc = -EACCES; goto out; }
    if (n.kind == N_POLICY && (rc = se_check_security(s, actor, "read_policy"))) goto out;
    h = calloc(1, sizeof *h);
    if (!h) { rc = -ENOMEM; goto out; }
    h->s = s; h->n = n; h->actor = actor; h->writable = writable;
    if (n.kind == N_STATUS && actor > 0) se_status_open(s);   /* actor 0: the daemon itself */
    if (n.kind == N_POLICY && s->blob) {
        h->copy = malloc(s->blob_len);
        if (h->copy) { memcpy(h->copy, s->blob, s->blob_len); h->copy_len = s->blob_len; }
    }
    *out = h;
out:
    pthread_mutex_unlock(&s->mu);
    return rc;
}

void aemusel_fs_close(aemusel_fh *h)
{
    if (!h) return;
    free(h->reply);
    free(h->copy);
    free(h);
}

/* ------------------------------------------------------------------ read */

static ssize_t serve(const void *src, size_t len, void *dst, size_t n, long long off)
{
    if (off < 0 || (size_t)off >= len) return 0;
    if (n > len - (size_t)off) n = len - (size_t)off;
    memcpy(dst, (const char *)src + off, n);
    return (ssize_t)n;
}

ssize_t aemusel_fs_read(aemusel_fh *h, void *buf, size_t n, long long off)
{
    aemusel *s = h->s;
    char tmp[4096];
    int len = 0;
    ssize_t rc;
    pthread_mutex_lock(&s->mu);
    switch (h->n.kind) {
    case N_ENFORCE: len = snprintf(tmp, sizeof tmp, "%d", s->enforce); break;
    case N_POLICYVERS: len = snprintf(tmp, sizeof tmp, "%d", s->cfg.policyvers); break;
    case N_MLS: len = snprintf(tmp, sizeof tmp, "%d", s->pdb ? s->pdb->mls : 0); break;
    /* 2026-12-11: permissive answers like aemusel_compute_av does: an unknown class is allowed, so libselinux's "Unknown class" path
     * (selinux_check_access: deny_unknown == 0 -> allow) cannot keep servicemanager/hwservicemanager from registering anything */
    case N_DENY: len = snprintf(tmp, sizeof tmp, "%d", s->pdb && s->pdb->handle_unknown == DENY_UNKNOWN && !s->cfg.force_permissive); break;
    case N_REJECT: len = snprintf(tmp, sizeof tmp, "%d", s->pdb && s->pdb->handle_unknown == REJECT_UNKNOWN); break;
    case N_CHECKREQ: len = snprintf(tmp, sizeof tmp, "%u", s->checkreqprot); break;
    case N_STATUS: rc = serve(s->status, 4096, buf, n, off); goto done;
    case N_POLICY:
        rc = h->copy ? serve(h->copy, h->copy_len, buf, n, off) : 0;
        goto done;
    case N_BOOL:
        len = snprintf(tmp, sizeof tmp, "%d %d", s->pdb->bool_val_to_struct[h->n.idx]->state, s->bool_pending[h->n.idx]);
        break;
    case N_CLASS_INDEX: len = snprintf(tmp, sizeof tmp, "%d", h->n.cls); break;
    case N_PERM: len = snprintf(tmp, sizeof tmp, "%d", h->n.idx); break;
    case N_CAP: len = snprintf(tmp, sizeof tmp, "%d", s->pdb ? ebitmap_get_bit(&s->pdb->policycaps, (unsigned)h->n.idx) != 0 : 0); break;
    case N_ICTX: {
        char *c = NULL;
        size_t l;
        if (!s->pdb) { rc = -ENOENT; goto done; }
        se_bind(s);
        if (sepol_sid_to_context((unsigned)h->n.idx, &c, &l) < 0) { rc = -ENOENT; goto done; }
        rc = serve(c, strlen(c) + 1, buf, n, off);
        free(c);
        goto done;
    }
    case N_AVC_THRESHOLD: len = snprintf(tmp, sizeof tmp, "%u", s->avc_threshold); break;
    case N_AVC_HASH: len = (int)se_avc_hash_stats(s, 0, tmp, sizeof tmp); break;
    case N_AVC_STATS: len = (int)se_avc_cache_stats(s, tmp, sizeof tmp); break;
    case N_SS_HASH: len = (int)se_avc_hash_stats(s, 1, tmp, sizeof tmp); break;
    case N_NULL: rc = 0; goto done;
    case N_CONTEXT: case N_ACCESS: case N_CREATE: case N_RELABEL: case N_USER: case N_MEMBER:
        /* simple_transaction_read: nothing written yet (or the write gave no answer) reads as an empty file */
        if (!h->have_reply) { rc = 0; goto done; }
        rc = serve(h->reply, h->reply_len, buf, n, off);
        goto done;
    default: rc = -EINVAL; goto done;
    }
    rc = serve(tmp, (size_t)len, buf, n, off);
done:
    pthread_mutex_unlock(&s->mu);
    return rc;
}

const void *aemusel_fs_map(aemusel_fh *h, size_t *len)
{
    if (h->n.kind == N_STATUS) { *len = 4096; return h->s->status; }
    if (h->n.kind == N_POLICY && h->copy) { *len = h->copy_len; return h->copy; }
    return NULL;
}

/* ------------------------------------------------------------------ write */

static void set_reply(aemusel_fh *h, const void *d, size_t n)
{
    free(h->reply);
    h->reply = malloc(n + 1);
    if (h->reply) { memcpy(h->reply, d, n); h->reply_len = n; h->have_reply = 1; }
}

/* %-decoding of the object name in "create" (see sel_write_create) */
static int pct_decode(char *s)
{
    char *r = s, *w = s;
    int c1, c2;
    do {
        c1 = (unsigned char)*r++;
        if (c1 == '+') c1 = ' ';
        else if (c1 == '%') {
            c1 = *r ? *r++ : -1; c2 = c1 >= 0 && *r ? *r++ : -1;
            if (c1 < 0 || c2 < 0) return -1;
#define HX(c) ((c) >= '0' && (c) <= '9' ? (c) - '0' : (c) >= 'a' && (c) <= 'f' ? (c) - 'a' + 10 : (c) >= 'A' && (c) <= 'F' ? (c) - 'A' + 10 : -1)
            int a = HX(c1), b = HX(c2);
            if (a < 0 || b < 0) return -1;
            c1 = (a << 4) | b;
        }
        *w++ = (char)c1;
    } while (c1 != 0);
    return 0;
}

static ssize_t txn(aemusel_fh *h, const char *in, size_t size)
{
    aemusel *s = h->s;
    char a[SE_CTX_MAX], b[SE_CTX_MAX], name[512], buf[TXN_LIMIT + 1], *nc = NULL;
    unsigned short cls;
    int rc;
    size_t n;
    static const char *const PERM[] = { [N_ACCESS] = "compute_av", [N_CREATE] = "compute_create",
        [N_RELABEL] = "compute_relabel", [N_USER] = "compute_user", [N_MEMBER] = "compute_member",
        [N_CONTEXT] = "check_context" };

    if (size > TXN_LIMIT) return -EFBIG;
    memcpy(buf, in, size);
    buf[size] = 0;
    if ((rc = se_check_security(s, h->actor, PERM[h->n.kind]))) return rc;
    if (h->n.kind != N_CONTEXT && !s->pdb) return -EINVAL;

    switch (h->n.kind) {
    case N_CONTEXT: {
        char *c = NULL;
        uint32_t sid;
        size_t l, k = size;
        while (k && (buf[k - 1] == '\n' || buf[k - 1] == 0)) buf[--k] = 0;
        if (!s->pdb) {                          /* no policy (yet, or one that would not read): a context is accepted as written, as   */
            if (!k || k >= TXN_LIMIT) return -EINVAL;    /* aemusel_task_set's canon() does for the attribute writes */
            n = k + 1;
            set_reply(h, buf, n);
            return (ssize_t)n;
        }
        se_bind(s);
        if (sepol_context_to_sid(buf, k, &sid) < 0 || sepol_sid_to_context(sid, &c, &l) < 0) return -EINVAL;
        n = strlen(c) + 1;
        if (n > TXN_LIMIT) { free(c); return -ERANGE; }
        set_reply(h, c, n);
        free(c);
        return (ssize_t)n;
    }
    case N_ACCESS: {
        struct aemusel_avd d;
        char out[160];
        if (sscanf(buf, "%255s %255s %hu", a, b, &cls) != 3) return -EINVAL;
        if ((rc = se_compute_av(s, a, b, cls, &d))) {
            /* libselinux reports this as a plain failed check, with no avc line: say why */
            se_log(s, "aemusel: access %s -> %s class %hu failed (%d): a context the policy does not know", a, b, cls, rc);
            return rc;
        }
        {
            const char *cn = s->pdb && cls >= 1 && cls <= s->pdb->p_classes.nprim ? s->pdb->p_class_val_to_name[cls - 1] : NULL;
            /* the userspace object managers: a reply that allows nothing, or that is not audited, leaves no trace elsewhere */
            if (cn && (!strcmp(cn, "service_manager") || !strcmp(cn, "hwservice_manager")) && (!(d.allowed & 7) || !d.auditdeny))
                se_log(s, "aemusel: access %s -> %s class %s allowed=%x auditdeny=%x flags=%x", a, b, cn, d.allowed, d.auditdeny, d.flags);
        }
        n = (size_t)snprintf(out, sizeof out, "%x %x %x %x %u %x", d.allowed, 0xffffffffu, d.auditallow,
                             d.auditdeny, d.seqno, d.flags);
        set_reply(h, out, n);
        return (ssize_t)size;
    }
    case N_CREATE: {
        int nargs = sscanf(buf, "%255s %255s %hu %511s", a, b, &cls, name);
        if (nargs < 3 || nargs > 4) return -EINVAL;
        if (nargs == 4 && pct_decode(name)) return -EINVAL;
        rc = se_compute_sid(s, 0, a, b, cls, nargs == 4 ? name : NULL, &nc);
        break;
    }
    case N_RELABEL:
        if (sscanf(buf, "%255s %255s %hu", a, b, &cls) != 3) return -EINVAL;
        rc = se_compute_sid(s, 2, a, b, cls, NULL, &nc);
        break;
    case N_MEMBER:
        if (sscanf(buf, "%255s %255s %hu", a, b, &cls) != 3) return -EINVAL;
        rc = se_compute_sid(s, 1, a, b, cls, NULL, &nc);
        break;
    case N_USER: {
        uint32_t sid, *sids = NULL, nsids = 0;
        size_t pos;
        char user[128], out[TXN_LIMIT + 1];
        if (sscanf(buf, "%255s %127s", a, user) != 2) return -EINVAL;
        {
            uint32_t ss;
            char *c;
            if (ctx2sid_pub(s, a, &ss)) return -EINVAL;
            sid = ss;
            se_bind(s);
            if (sepol_get_user_sids(sid, user, &sids, &nsids) < 0) return -EINVAL;
            pos = (size_t)snprintf(out, sizeof out, "%u", nsids) + 1;
            for (size_t i = 0; i < nsids; i++) {
                size_t l;
                if (sepol_sid_to_context(sids[i], &c, &l) < 0) { free(sids); return -EINVAL; }
                l = strlen(c) + 1;
                if (pos + l >= TXN_LIMIT) { free(c); free(sids); return -ERANGE; }
                memcpy(out + pos, c, l);
                pos += l;
                free(c);
            }
            free(sids);
            set_reply(h, out, pos);
            return (ssize_t)pos;
        }
    }
    default: return -EINVAL;
    }
    if (rc) return rc;
    n = strlen(nc) + 1;
    if (n > TXN_LIMIT) { free(nc); return -ERANGE; }
    set_reply(h, nc, n);
    free(nc);
    return (ssize_t)n;
}

ssize_t aemusel_fs_write(aemusel_fh *h, const void *buf, size_t n, long long off)
{
    aemusel *s = h->s;
    char tmp[256];
    ssize_t rc;
    int v;

    if (!h->writable) return -EBADF;
    pthread_mutex_lock(&s->mu);
    switch (h->n.kind) {
    case N_NULL: rc = (ssize_t)n; break;
    case N_ENFORCE:
        if (n >= sizeof tmp || off != 0) { rc = -EINVAL; break; }
        if ((rc = se_check_security(s, h->actor, "setenforce"))) break;
        memcpy(tmp, buf, n); tmp[n] = 0;
        if (sscanf(tmp, "%d", &v) != 1) { rc = -EINVAL; break; }
        v = v ? 1 : 0;
        if (v != s->enforce) {
            s->enforce = v;
            se_status_update(s, 0);
            se_log(s, "aemusel: enforcing=%d", v);
        }
        rc = (ssize_t)n;
        break;
    case N_CHECKREQ:
        if (n >= sizeof tmp || off != 0) { rc = -EINVAL; break; }
        if ((rc = se_check_security(s, h->actor, "setcheckreqprot"))) break;
        memcpy(tmp, buf, n); tmp[n] = 0;
        if (sscanf(tmp, "%d", &v) != 1) { rc = -EINVAL; break; }
        s->checkreqprot = v ? 1 : 0;
        rc = (ssize_t)n;
        break;
    case N_LOAD:
        if (off != 0) { rc = -EINVAL; break; }
        if ((rc = se_check_security(s, h->actor, "load_policy"))) break;
        rc = se_load_policy_locked(s, buf, n);
        if (!rc) rc = (ssize_t)n;
        break;
    case N_BOOL:
        if (n >= sizeof tmp || off != 0) { rc = -EINVAL; break; }
        if ((rc = se_check_security(s, h->actor, "setbool"))) break;
        memcpy(tmp, buf, n); tmp[n] = 0;
        if (sscanf(tmp, "%d", &v) != 1) { rc = -EINVAL; break; }
        s->bool_pending[h->n.idx] = v ? 1 : 0;
        rc = (ssize_t)n;
        break;
    case N_COMMIT:
        if (n >= sizeof tmp || off != 0) { rc = -EINVAL; break; }
        if ((rc = se_check_security(s, h->actor, "setbool"))) break;
        memcpy(tmp, buf, n); tmp[n] = 0;
        if (sscanf(tmp, "%d", &v) != 1) { rc = -EINVAL; break; }
        if (v && s->pdb) {
            for (unsigned i = 0; i < s->nbools; i++) s->pdb->bool_val_to_struct[i]->state = s->bool_pending[i];
            evaluate_conds(s->pdb);
            s->policyload++;
            se_status_update(s, 1);
        }
        rc = (ssize_t)n;
        break;
    case N_AVC_THRESHOLD:
        if (n >= sizeof tmp) { rc = -EINVAL; break; }
        memcpy(tmp, buf, n); tmp[n] = 0;
        if (sscanf(tmp, "%u", &s->avc_threshold) != 1) { rc = -EINVAL; break; }
        rc = (ssize_t)n;
        break;
    case N_VALIDATE: {
        char o[SE_CTX_MAX], nw[SE_CTX_MAX], t[SE_CTX_MAX], req[TXN_LIMIT + 1];
        unsigned short cls;
        uint32_t os, ns, ts;
        char *why = NULL;
        if (n >= TXN_LIMIT || off != 0) { rc = -EINVAL; break; }
        if ((rc = se_check_security(s, h->actor, "validate_trans"))) break;
        memcpy(req, buf, n); req[n] = 0;
        if (sscanf(req, "%511s %511s %hu %511s", o, nw, &cls, t) != 4) { rc = -EINVAL; break; }
        if (!s->pdb) { rc = (ssize_t)n; break; }
        if (ctx2sid_pub(s, o, &os) || ctx2sid_pub(s, nw, &ns) || ctx2sid_pub(s, t, &ts)) { rc = -EINVAL; break; }
        se_bind(s);
        rc = sepol_validate_transition_reason_buffer(os, ns, ts, cls, &why, 0) == 0 ? (ssize_t)n : -EPERM;
        free(why);
        break;
    }
    case N_CONTEXT: case N_ACCESS: case N_CREATE: case N_RELABEL: case N_USER: case N_MEMBER:
        /*
         * selinux_transaction_write (kernel): too big -> EFBIG (nothing taken), a second write on the same open -> EBUSY,
         * otherwise the handler runs; a positive answer is kept for reads and the caller is told the size it wrote (the
         * context handler's answer length is not the return value). The write offset is ignored. Added 2026-12-12 so the
         * "same-FD transaction" controls of app-side checkers see what a stock selinuxfs does.
         */
        if (n >= TXN_LIMIT) { rc = -EFBIG; break; }
        if (h->txn_used) { rc = -EBUSY; break; }
        h->txn_used = 1;
        rc = txn(h, buf, n);
        if (rc > 0) rc = (ssize_t)n;
        break;
    default: rc = -EACCES; break;
    }
    pthread_mutex_unlock(&s->mu);
    return rc;
}
