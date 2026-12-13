// SPDX-License-Identifier: GPL-3.0-or-later
// File labels. A kernel keeps them in the security.selinux xattr of each inode; the host's filesystem refuses
// xattrs, so they live in a store keyed by inode and persist across boots in cfg.label_store. A file nobody ever
// labelled gets the label restorecon would give it (file_contexts), then the policy's genfscon / fs_use rules.
#define _GNU_SOURCE
#include "aemusel_priv.h"

#include <errno.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>

/* ------------------------------------------------------------------ store */

static unsigned hslot(unsigned long long ino, unsigned long long dev)
{
    (void)dev;                                   /* st_dev is not stable across boots; one image root = one fs */
    return (unsigned)((ino * 2654435761u) >> 7) & 1023;
}

static struct se_lbl *lbl_find(aemusel *s, unsigned long long ino, unsigned long long dev)
{
    for (struct se_lbl *l = s->lbl[hslot(ino, dev)]; l; l = l->next) if (l->ino == ino) return l;
    return NULL;
}

static struct se_lbl *lbl_new(aemusel *s, unsigned long long ino, unsigned long long dev)
{
    struct se_lbl *l = lbl_find(s, ino, dev);
    if (l) return l;
    l = calloc(1, sizeof *l);
    if (!l) return NULL;
    l->ino = ino;
    l->dev = dev;
    l->next = s->lbl[hslot(ino, dev)];
    s->lbl[hslot(ino, dev)] = l;
    s->store_live++;
    return l;
}

static void xats_free(struct se_xat *x)
{
    while (x) { struct se_xat *n = x->next; free(x->name); free(x->val); free(x); x = n; }
}

static void lbl_drop(aemusel *s, unsigned long long ino, unsigned long long dev)
{
    for (struct se_lbl **pp = &s->lbl[hslot(ino, dev)]; *pp; pp = &(*pp)->next) {
        if ((*pp)->ino == ino) {
            struct se_lbl *l = *pp;
            *pp = l->next;
            free(l->ctx);
            xats_free(l->xats);
            free(l);
            if (s->store_live) s->store_live--;
            return;
        }
    }
}

static void hex_put(FILE *f, const void *v, size_t n)
{
    const unsigned char *p = v;
    if (!n) fputc('-', f);
    for (size_t i = 0; i < n; i++) fprintf(f, "%02x", p[i]);
}

static int hexv(int c) { return c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1; }

static void store_apply(aemusel *s, char *line)
{
    unsigned long long ino, dev;
    char op = line[0], a[1024], b[8192];
    if (op == 'L' && sscanf(line + 2, "%llu %llu %1023s", &ino, &dev, a) == 3) {
        struct se_lbl *l = lbl_new(s, ino, dev);
        if (l) { free(l->ctx); l->ctx = strdup(a); }
    } else if (op == 'D' && sscanf(line + 2, "%llu %llu", &ino, &dev) == 2) {
        lbl_drop(s, ino, dev);
    } else if (op == 'X' && sscanf(line + 2, "%llu %llu %1023s %8191s", &ino, &dev, a, b) == 4) {
        struct se_lbl *l = lbl_new(s, ino, dev);
        size_t n = strcmp(b, "-") ? strlen(b) / 2 : 0;
        unsigned char *v = malloc(n + 1);
        if (!l || !v) { free(v); return; }
        for (size_t i = 0; i < n; i++) v[i] = (unsigned char)(hexv(b[2 * i]) * 16 + hexv(b[2 * i + 1]));
        struct se_xat *x = calloc(1, sizeof *x);
        x->name = strdup(a); x->val = v; x->len = n;
        for (struct se_xat **pp = &l->xats; *pp; pp = &(*pp)->next)
            if (!strcmp((*pp)->name, a)) { struct se_xat *o = *pp; *pp = o->next; free(o->name); free(o->val); free(o); break; }
        x->next = l->xats; l->xats = x;
    }
}

void se_labels_open(aemusel *s)
{
    char line[20000];
    FILE *f;
    if (!s->cfg.label_store) return;
    if ((f = fopen(s->cfg.label_store, "r"))) {
        while (fgets(line, sizeof line, f)) {
            size_t n = strlen(line);
            if (n && line[n - 1] == '\n') line[n - 1] = 0;
            s->store_lines++;
            if (line[0] && line[1] == ' ') store_apply(s, line);
        }
        fclose(f);
    }
    s->store = fopen(s->cfg.label_store, "a");
}

void se_labels_free(aemusel *s)
{
    for (int i = 0; i < 1024; i++) {
        struct se_lbl *l = s->lbl[i];
        while (l) { struct se_lbl *n = l->next; free(l->ctx); xats_free(l->xats); free(l); l = n; }
        s->lbl[i] = NULL;
    }
    if (s->store) fclose(s->store);
    s->store = NULL;
}

static void store_set_label(aemusel *s, unsigned long long ino, unsigned long long dev, const char *ctx)
{
    struct se_lbl *l = lbl_new(s, ino, dev);
    if (!l) return;
    free(l->ctx);
    l->ctx = strdup(ctx);
    if (s->store) { fprintf(s->store, "L %llu %llu %s\n", ino, dev, ctx); fflush(s->store); s->store_lines++; }
}

/* ------------------------------------------------------------------ file_contexts */

void aemusel_clear_file_contexts(aemusel *s)
{
    for (int i = 0; i < s->nfc; i++) { regfree(&s->fc[i].re); free(s->fc[i].ctx); }
    free(s->fc);
    s->fc = NULL;
    s->nfc = 0;
}

int aemusel_load_file_contexts(aemusel *s, const char *path)
{
    FILE *f = fopen(path, "r");
    char line[4096];
    int added = 0;
    if (!f) return -errno;
    pthread_mutex_lock(&s->mu);
    while (fgets(line, sizeof line, f)) {
        char *tok[4], *save, *p = line;
        int n = 0;
        unsigned type = 0;
        char re[4200];
        regex_t rx;
        if (line[0] == '#') continue;
        for (char *t = strtok_r(p, " \t\r\n", &save); t && n < 4; t = strtok_r(NULL, " \t\r\n", &save)) tok[n++] = t;
        if (n < 2) continue;
        if (n == 3) {
            if (!strcmp(tok[1], "--")) type = S_IFREG;
            else if (!strcmp(tok[1], "-d")) type = S_IFDIR;
            else if (!strcmp(tok[1], "-l")) type = S_IFLNK;
            else if (!strcmp(tok[1], "-c")) type = S_IFCHR;
            else if (!strcmp(tok[1], "-b")) type = S_IFBLK;
            else if (!strcmp(tok[1], "-s")) type = S_IFSOCK;
            else if (!strcmp(tok[1], "-p")) type = S_IFIFO;
            tok[1] = tok[2];
        }
        if (!strcmp(tok[1], "<<none>>")) continue;
        snprintf(re, sizeof re, "^(%s)$", tok[0]);
        if (regcomp(&rx, re, REG_EXTENDED | REG_NOSUB)) { s->fc_skipped++; continue; }
        struct se_fcspec *nf = realloc(s->fc, (size_t)(s->nfc + 1) * sizeof *nf);
        if (!nf) { regfree(&rx); break; }
        s->fc = nf;
        struct se_fcspec *sp = &s->fc[s->nfc++];
        sp->re = rx;
        sp->ctx = strdup(tok[1]);
        sp->type = type;
        int plen = 0;
        while (tok[0][plen] && !strchr(".^$?*+|[({\\", tok[0][plen])) plen++;
        sp->prefix_len = plen;
        sp->has_meta = tok[0][plen] != 0;
        /* keep the literal prefix for the quick reject: stored in the padding-free tail of the regex_t is not
           possible, so keep it in ctx after a NUL */
        {
            size_t cl = strlen(sp->ctx);
            char *c2 = realloc(sp->ctx, cl + 1 + (size_t)plen + 1);
            if (c2) { sp->ctx = c2; memcpy(c2 + cl + 1, tok[0], (size_t)plen); c2[cl + 1 + plen] = 0; }
        }
        added++;
    }
    fclose(f);
    pthread_mutex_unlock(&s->mu);
    return added;
}

static const char *fc_lookup(aemusel *s, const char *path, unsigned mode)
{
    int best = -1;
    for (int i = 0; i < s->nfc; i++) {
        struct se_fcspec *sp = &s->fc[i];
        const char *pre = sp->ctx + strlen(sp->ctx) + 1;
        if (sp->type && sp->type != (mode & S_IFMT)) continue;
        if (strncmp(path, pre, (size_t)sp->prefix_len)) continue;
        if (regexec(&sp->re, path, 0, NULL, 0)) continue;
        if (best < 0) { best = i; continue; }
        struct se_fcspec *b = &s->fc[best];
        if (!sp->has_meta && b->has_meta) best = i;
        else if (sp->has_meta == b->has_meta && sp->prefix_len >= b->prefix_len) best = i;
    }
    return best < 0 ? NULL : s->fc[best].ctx;
}

/* ------------------------------------------------------------------ resolution */

const char *se_class_of_mode(unsigned mode)
{
    switch (mode & S_IFMT) {
    case S_IFDIR: return "dir";
    case S_IFLNK: return "lnk_file";
    case S_IFCHR: return "chr_file";
    case S_IFBLK: return "blk_file";
    case S_IFIFO: return "fifo_file";
    case S_IFSOCK: return "sock_file";
    default: return "file";
    }
}

static int put(char *out, size_t cap, const char *c)
{
    size_t n = strlen(c) + 1;
    if (n > cap) return -ERANGE;
    memcpy(out, c, n);
    return (int)n;
}

static int isid_ctx(aemusel *s, unsigned sid, char *out, size_t cap)
{
    char *c = NULL;
    size_t n;
    int rc;
    if (!s->pdb) return put(out, cap, "u:object_r:unlabeled:s0");
    se_bind(s);
    if (sepol_sid_to_context(sid, &c, &n) < 0) return put(out, cap, "u:object_r:unlabeled:s0");
    rc = put(out, cap, c);
    free(c);
    return rc;
}

void aemusel_set_image_root(aemusel *s, const char *root)
{
    free(s->image_root);
    s->image_root = root ? strdup(root) : NULL;
}

/*
 * 2026-12-12 (Termux: "usr/bin/bash: exec denied by the policy"). A kernel labels a new file from its directory; the native
 * engine does not report file creation, so what an app unpacked into its data directory got the file_contexts label of
 * /data (system_data_file), which no app may execute. A file there that nobody labelled takes the stored label of its
 * nearest labelled parent, no higher than the app's own directory (the one installd labelled, categories included).
 */
static const char *app_dir_label(aemusel *s, const char *path)
{
    static const char *const base[] = { "/data/data/", "/data/user/", "/data/user_de/" };
    const char *pkg = NULL, *end;
    char host[4096];
    size_t rl, top;
    struct stat st;
    if (!s->image_root) return NULL;
    for (int i = 0; i < 3 && !pkg; i++) {
        size_t n = strlen(base[i]);
        if (strncmp(path, base[i], n)) continue;
        pkg = path + n;
        if (i) {                                          /* /data/user[_de]/<user id>/<package> */
            while (*pkg >= '0' && *pkg <= '9') pkg++;
            if (*pkg++ != '/') return NULL;
        }
    }
    if (!pkg || !(end = strchr(pkg, '/')) || strstr(path, "/../")) return NULL;   /* the app directory itself: its own label */
    rl = strlen(s->image_root);
    if (rl + strlen(path) >= sizeof host) return NULL;
    memcpy(host, s->image_root, rl);
    strcpy(host + rl, path);
    top = rl + (size_t)(end - path);
    for (size_t n = strlen(host); n > top; ) {
        while (n > top && host[n - 1] != '/') n--;
        while (n > top && host[n - 1] == '/') n--;
        host[n] = 0;
        if (stat(host, &st)) continue;
        struct se_lbl *l = lbl_find(s, st.st_ino, st.st_dev);
        if (l && l->ctx) return l->ctx;
    }
    return NULL;
}

static int label_locked(aemusel *s, const struct aemusel_inode *in, char *out, size_t cap)
{
    struct se_lbl *l = lbl_find(s, in->ino, in->dev);
    unsigned beh = 0;
    uint32_t sid;
    unsigned cls;
    const char *fcctx;
    char *c = NULL;
    int rc;

    /*
     * 2026-12-12: the store is keyed by inode number alone (st_dev is not stable across boots), so a node of a filesystem that
     * has no xattr labels of its own (/proc, /sys, selinuxfs, cgroupfs, debugfs: labelled by genfscon) could take the label
     * stored for an image file that happens to have the same small inode number. Only filesystems that can carry a label look
     * in the store.
     */
    int pseudo = in->fstype && (!strcmp(in->fstype, "proc") || !strcmp(in->fstype, "sysfs") || !strcmp(in->fstype, "selinuxfs") ||
                                !strcmp(in->fstype, "cgroup") || !strcmp(in->fstype, "cgroup2") || !strcmp(in->fstype, "debugfs"));
    if (l && l->ctx && !pseudo) return put(out, cap, l->ctx);
    if (!pseudo && in->path && (fcctx = app_dir_label(s, in->path))) return put(out, cap, fcctx);
    if (!s->pdb) return put(out, cap, "u:object_r:unlabeled:s0");
    se_bind(s);

    int has_use = in->fstype && sepol_fs_use(in->fstype, &beh, &sid) == 0;
    int genfs = !has_use || beh == SECURITY_FS_USE_GENFS || beh == SECURITY_FS_USE_NONE;
    if (!genfs) {
        if (in->path && (fcctx = fc_lookup(s, in->path, in->mode))) return put(out, cap, fcctx);
        if (beh == SECURITY_FS_USE_TASK || beh == SECURITY_FS_USE_TRANS) {
            if (sepol_sid_to_context(sid, &c, (size_t[]){0}) == 0) { rc = put(out, cap, c); free(c); return rc; }
        }
        return isid_ctx(s, SE_SID_UNLABELED, out, cap);
    }
    cls = (unsigned)se_class_by_name(s, se_class_of_mode(in->mode));
    if (in->fstype && cls && sepol_genfs_sid(in->fstype, in->fspath ? in->fspath : in->path ? in->path : "/", cls, &sid) == 0) {
        if (sepol_sid_to_context(sid, &c, (size_t[]){0}) == 0) { rc = put(out, cap, c); free(c); return rc; }
    }
    if (in->path && (fcctx = fc_lookup(s, in->path, in->mode))) return put(out, cap, fcctx);
    return isid_ctx(s, SE_SID_UNLABELED, out, cap);
}

int aemusel_inode_label(aemusel *s, const struct aemusel_inode *in, char *out, size_t cap)
{
    int rc;
    if (s->cfg.mode == AEMUSEL_DISABLED) return -ENODATA;
    pthread_mutex_lock(&s->mu);
    rc = label_locked(s, in, out, cap);
    pthread_mutex_unlock(&s->mu);
    return rc;
}

int aemusel_inode_set_label(aemusel *s, int pid, const struct aemusel_inode *in, const char *val, size_t len)
{
    char nc[SE_CTX_MAX], old[SE_CTX_MAX], act[SE_CTX_MAX], tmp[SE_CTX_MAX];
    const char *cls = se_class_of_mode(in->mode);
    int rc;
    size_t n = len;
    if (s->cfg.mode == AEMUSEL_DISABLED) return -EOPNOTSUPP;
    if (len >= sizeof tmp) return -EINVAL;
    memcpy(tmp, val, len);
    while (n && (tmp[n - 1] == 0 || tmp[n - 1] == '\n')) n--;
    tmp[n] = 0;
    if (!n) return -EINVAL;
    pthread_mutex_lock(&s->mu);
    if (s->pdb) {
        uint32_t sid;
        char *c = NULL;
        size_t l;
        se_bind(s);
        if (sepol_context_to_sid(tmp, n, &sid) < 0 || sepol_sid_to_context(sid, &c, &l) < 0) { rc = -EINVAL; goto out; }
        snprintf(nc, sizeof nc, "%s", c);
        free(c);
        if (label_locked(s, in, old, sizeof old) < 0) snprintf(old, sizeof old, "u:object_r:unlabeled:s0");
        se_task_cur(s, pid, act, sizeof act);
        rc = se_check(s, act, old, cls, "relabelfrom", "");
        if (!rc) rc = se_check(s, act, nc, cls, "relabelto", "");
        /*
         * Added for AEmulator Plus (2026-12-11): an app / WebView zygote isolates its app data: it mounts a tmpfs over
         * /data/user_de, /data/data... and labels the new mount. The engine makes no real mount (the directory stays the
         * image's own, labelled system_data_file / system_userdir_file), so the policy judged a relabel of a directory the
         * zygote domain may not relabel from that type: the child zygote died ("Unable to setfilecon"), the carrier never came
         * up and the app's startChildZygote timed out. On a phone the old label would have been tmpfs, which zygote may
         * relabel. Only the zygote domain, and only directories, are let through; every other domain is judged as before.
         *
         * Extended (2026-12-11): /data/user/0 is a symlink to /data/data in the image, so the zygote's
         * lsetfilecon("/data/user/0") relabels a lnk_file (system_data_file), not a directory. Enforcing mode denied that
         * relabelfrom and the app zygote died ("Failed to lsetfilecon /data/user/0 Permission denied"; permissive mode only
         * logged it). The same exception now covers symlinks, still only for the zygote domain.
         */
        if (rc == -EACCES && (!strcmp(cls, "dir") || !strcmp(cls, "lnk_file")) && strstr(act, ":zygote:")) {
            se_log(s, "aemusel: zygote relabel of a %s (%s -> %s) allowed: the engine makes no real tmpfs mount",
                   !strcmp(cls, "dir") ? "directory" : "symlink", old, nc);
            rc = 0;
        }
        if (rc) goto out;
    } else {
        snprintf(nc, sizeof nc, "%s", tmp);
    }
    store_set_label(s, in->ino, in->dev, nc);
    rc = 0;
out:
    pthread_mutex_unlock(&s->mu);
    return rc;
}

int aemusel_inode_create_label(aemusel *s, int pid, const char *dir_ctx, unsigned mode, const char *name,
                               char *out, size_t cap)
{
    char cur[SE_CTX_MAX], *nc = NULL;
    const char *cls = se_class_of_mode(mode), *fsc;
    int rc;
    pthread_mutex_lock(&s->mu);
    se_task_cur(s, pid, cur, sizeof cur);
    fsc = se_task_attr(s, pid, SA_FSCREATE);
    if (!s->pdb) { rc = put(out, cap, fsc && *fsc ? fsc : dir_ctx); goto out; }
    if ((rc = se_check(s, cur, dir_ctx, "dir", "add_name search", ""))) goto out;
    if (fsc && *fsc) {
        nc = strdup(fsc);
    } else {
        unsigned c = (unsigned)se_class_by_name(s, cls);
        if (!c || se_compute_sid(s, 0, cur, dir_ctx, c, name, &nc)) nc = strdup(dir_ctx);
    }
    if ((rc = se_check(s, cur, nc, cls, "create", ""))) goto out;
    rc = put(out, cap, nc);
out:
    free(nc);
    pthread_mutex_unlock(&s->mu);
    return rc;
}

void aemusel_inode_forget(aemusel *s, unsigned long long dev, unsigned long long ino)
{
    pthread_mutex_lock(&s->mu);
    if (lbl_find(s, ino, dev)) {
        lbl_drop(s, ino, dev);
        if (s->store) { fprintf(s->store, "D %llu %llu\n", ino, dev); fflush(s->store); }
    }
    pthread_mutex_unlock(&s->mu);
}

/* ------------------------------------------------------------------ other attributes */

int aemusel_xattr_get(aemusel *s, const struct aemusel_inode *in, const char *name, void *buf, size_t cap)
{
    int rc = -ENODATA;
    pthread_mutex_lock(&s->mu);
    if (!strcmp(name, "security.selinux") && s->cfg.mode == AEMUSEL_DISABLED) {
        rc = -ENODATA;
    } else if (!strcmp(name, "security.selinux")) {
        char c[SE_CTX_MAX];
        rc = label_locked(s, in, c, sizeof c);
        if (rc > 0) {
            if (!cap) { /* size query */ }
            else if ((size_t)rc > cap) rc = -ERANGE;
            else memcpy(buf, c, (size_t)rc);
        }
    } else {
        struct se_lbl *l = lbl_find(s, in->ino, in->dev);
        for (struct se_xat *x = l ? l->xats : NULL; x; x = x->next) {
            if (strcmp(x->name, name)) continue;
            if (!cap) rc = (int)x->len;
            else if (x->len > cap) rc = -ERANGE;
            else { memcpy(buf, x->val, x->len); rc = (int)x->len; }
            break;
        }
    }
    pthread_mutex_unlock(&s->mu);
    return rc;
}

int aemusel_xattr_set(aemusel *s, const struct aemusel_inode *in, const char *name, const void *v, size_t n)
{
    struct se_lbl *l;
    struct se_xat *x;
    unsigned char *copy;
    int rc = 0;
    if (!strncmp(name, "security.selinux", 17)) return -EINVAL;     /* goes through aemusel_inode_set_label */
    pthread_mutex_lock(&s->mu);
    l = lbl_new(s, in->ino, in->dev);
    copy = malloc(n + 1);
    x = calloc(1, sizeof *x);
    if (!l || !copy || !x) { free(copy); free(x); rc = -ENOMEM; goto out; }
    if (n) memcpy(copy, v, n);
    x->name = strdup(name); x->val = copy; x->len = n;
    for (struct se_xat **pp = &l->xats; *pp; pp = &(*pp)->next)
        if (!strcmp((*pp)->name, name)) { struct se_xat *o = *pp; *pp = o->next; free(o->name); free(o->val); free(o); break; }
    x->next = l->xats; l->xats = x;
    if (s->store) {
        fprintf(s->store, "X %llu %llu %s ", in->ino, in->dev, name);
        hex_put(s->store, v, n);
        fputc('\n', s->store);
        fflush(s->store);
    }
out:
    pthread_mutex_unlock(&s->mu);
    return rc;
}

int aemusel_xattr_remove(aemusel *s, const struct aemusel_inode *in, const char *name)
{
    int rc = -ENODATA;
    pthread_mutex_lock(&s->mu);
    struct se_lbl *l = lbl_find(s, in->ino, in->dev);
    if (l) for (struct se_xat **pp = &l->xats; *pp; pp = &(*pp)->next)
        if (!strcmp((*pp)->name, name)) {
            struct se_xat *o = *pp;
            *pp = o->next; free(o->name); free(o->val); free(o);
            rc = 0;
            break;
        }
    pthread_mutex_unlock(&s->mu);
    return rc;
}

int aemusel_xattr_list(aemusel *s, const struct aemusel_inode *in, char *buf, size_t cap)
{
    size_t need = 0, pos = 0;
    pthread_mutex_lock(&s->mu);
    struct se_lbl *l = lbl_find(s, in->ino, in->dev);
    const char *names[64];
    int nn = 0;
    names[nn++] = "security.selinux";
    for (struct se_xat *x = l ? l->xats : NULL; x && nn < 64; x = x->next) names[nn++] = x->name;
    for (int i = 0; i < nn; i++) need += strlen(names[i]) + 1;
    if (cap) {
        if (need > cap) { pthread_mutex_unlock(&s->mu); return -ERANGE; }
        for (int i = 0; i < nn; i++) { size_t k = strlen(names[i]) + 1; memcpy(buf + pos, names[i], k); pos += k; }
    }
    pthread_mutex_unlock(&s->mu);
    return (int)need;
}
