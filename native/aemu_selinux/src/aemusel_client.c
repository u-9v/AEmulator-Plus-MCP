// SPDX-License-Identifier: GPL-2.0-or-later
// Client side of the aemusel daemon: the public API of aemusel.h over the unix socket (no libsepol needed).
// A process that forks gets its own connection (the parent's would interleave).
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include "../include/aemusel.h"
#include "aemusel_wire.h"

#include <errno.h>
#include <pthread.h>
#include <stdio.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

struct aemusel {
    int fd;
    pid_t pid;
    char path[108];
    pthread_mutex_t mu;
    void *status_map;
    int status_fd;
};

struct aemusel_fh {
    aemusel *c;
    int h;
    int is_status;
    void *copy;
};

static int connect_sock(const char *path)
{
    struct sockaddr_un a = { .sun_family = AF_UNIX };
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    snprintf(a.sun_path, sizeof a.sun_path, "%s", path);
    if (connect(fd, (struct sockaddr *)&a, sizeof a)) { int e = errno; close(fd); errno = e; return -1; }
    return fd;
}

aemusel *aemusel_client_open(const char *path)
{
    aemusel *c = calloc(1, sizeof *c);
    if (!c) return NULL;
    snprintf(c->path, sizeof c->path, "%s", path);
    c->fd = connect_sock(path);
    if (c->fd < 0) { int e = errno; free(c); errno = e; return NULL; }
    c->pid = getpid();
    c->status_fd = -1;
    pthread_mutex_init(&c->mu, NULL);
    return c;
}

void aemusel_free(aemusel *c)
{
    if (!c) return;
    if (c->fd >= 0) close(c->fd);
    if (c->status_fd >= 0) close(c->status_fd);
    free(c);
}

static int rd_full(int fd, void *b, size_t n, int *got_fd)
{
    uint8_t *p = b;
    while (n) {
        struct msghdr m = { 0 };
        struct iovec iov = { p, n };
        char cb[CMSG_SPACE(sizeof(int))];
        m.msg_iov = &iov; m.msg_iovlen = 1;
        m.msg_control = cb; m.msg_controllen = sizeof cb;
        ssize_t r = recvmsg(fd, &m, MSG_CMSG_CLOEXEC);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return -1;
        for (struct cmsghdr *ch = CMSG_FIRSTHDR(&m); ch; ch = CMSG_NXTHDR(&m, ch))
            if (ch->cmsg_level == SOL_SOCKET && ch->cmsg_type == SCM_RIGHTS && got_fd)
                memcpy(got_fd, CMSG_DATA(ch), sizeof(int));
        p += r; n -= (size_t)r;
    }
    return 0;
}

static int wr_full(int fd, const void *b, size_t n)
{
    const uint8_t *p = b;
    while (n) {
        ssize_t r = send(fd, p, n, MSG_NOSIGNAL);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return -1;
        p += r; n -= (size_t)r;
    }
    return 0;
}

/* One request. Returns the daemon's rc; *pl is malloc'd reply payload (caller frees), *fdp a passed descriptor. */
static int64_t rpc(aemusel *c, uint32_t op, const struct wbuf *items, uint8_t **pl, size_t *pln, int *fdp)
{
    int64_t rc = -EIO;
    struct wbuf w = { 0 };
    uint32_t len = 4 + (uint32_t)(items ? items->n : 0);
    uint32_t total;
    uint8_t *body = NULL;
    if (pl) *pl = NULL;
    if (pln) *pln = 0;
    if (fdp) *fdp = -1;
    if (len > WIRE_MAX) return -EFBIG;
    w_raw(&w, &len, 4);
    w_raw(&w, &op, 4);
    if (items && items->n) w_raw(&w, items->p, items->n);
    if (w.err) { free(w.p); return -ENOMEM; }

    if (c->pid != getpid()) pthread_mutex_init(&c->mu, NULL);   /* forked: another thread of the parent may have held it */
    pthread_mutex_lock(&c->mu);
    for (int attempt = 0; attempt < 2; attempt++) {
        if (c->pid != getpid()) {                /* forked: a connection of our own */
            int nfd = connect_sock(c->path);
            if (nfd < 0) { rc = -errno; break; }
            c->fd = nfd;                         /* the parent's descriptor stays open in the parent only */
            c->pid = getpid();
        }
        if (wr_full(c->fd, w.p, w.n) || rd_full(c->fd, &total, 4, fdp) || total < 8 || total > WIRE_MAX) {
            close(c->fd);
            int nfd = connect_sock(c->path);     /* the daemon may have been restarted: one retry */
            if (nfd < 0) { c->fd = -1; rc = -ECONNRESET; break; }
            c->fd = nfd;
            continue;
        }
        body = malloc(total);
        if (!body || rd_full(c->fd, body, total, fdp)) { free(body); body = NULL; rc = -EIO; break; }
        memcpy(&rc, body, 8);
        break;
    }
    pthread_mutex_unlock(&c->mu);
    free(w.p);
    if (body) {
        if (pl && total > 8) {
            *pl = malloc(total - 8 + 1);
            if (*pl) { memcpy(*pl, body + 8, total - 8); *pln = total - 8; }
        }
        free(body);
    }
    return rc;
}

/* common shapes */
static int64_t rpc_copy(aemusel *c, uint32_t op, const struct wbuf *w, void *out, size_t cap)
{
    uint8_t *pl;
    size_t n;
    int64_t rc = rpc(c, op, w, &pl, &n, NULL);
    if (rc > 0 && pl && out) memcpy(out, pl, n < cap ? n : cap);
    free(pl);
    return rc;
}

#define W struct wbuf w = { 0 }
#define DONE(x) do { int64_t _r = (x); free(w.p); return (int)_r; } while (0)

static void put_inode(struct wbuf *w, const struct aemusel_inode *in)
{
    w_str(w, in->path); w_i64(w, in->mode); w_i64(w, (int64_t)in->dev); w_i64(w, (int64_t)in->ino);
    w_str(w, in->fstype); w_str(w, in->fspath);
}

/* ------------------------------------------------------------------ policy and decisions */

int aemusel_mode(aemusel *c) { int64_t r = rpc(c, OP_INFO, NULL, NULL, NULL, NULL); return r < 0 ? AEMUSEL_DISABLED : (int)(r & 0xff); }
int aemusel_policy_loaded(aemusel *c) { int64_t r = rpc(c, OP_INFO, NULL, NULL, NULL, NULL); return r > 0 && (r >> 8 & 1); }
int aemusel_enforcing(aemusel *c) { int64_t r = rpc(c, OP_INFO, NULL, NULL, NULL, NULL); return r > 0 && (r >> 9 & 1); }
const void *aemusel_policy_blob(aemusel *c, size_t *len) { (void)c; if (len) *len = 0; return NULL; }

int aemusel_load_policy(aemusel *c, const void *d, size_t n)
{
    W; w_blob(&w, d, n);
    DONE(rpc(c, OP_LOAD_POLICY, &w, NULL, NULL, NULL));
}

int aemusel_canon_context(aemusel *c, const char *in, size_t inlen, char *out, size_t cap)
{
    W; w_blob(&w, in, inlen); w_i64(&w, (int64_t)cap);
    DONE(rpc_copy(c, OP_CANON, &w, out, cap));
}

int aemusel_class_index(aemusel *c, const char *name)
{
    W; w_str(&w, name);
    int64_t r = rpc(c, OP_CLASS_INDEX, &w, NULL, NULL, NULL);
    free(w.p);
    return r < 0 ? 0 : (int)r;
}

int aemusel_compute_av(aemusel *c, const char *s, const char *t, unsigned cls, struct aemusel_avd *avd)
{
    W; w_str(&w, s); w_str(&w, t); w_i64(&w, cls);
    uint8_t *pl; size_t n;
    int64_t rc = rpc(c, OP_COMPUTE_AV, &w, &pl, &n, NULL);
    if (rc == 0 && pl && n >= sizeof *avd) memcpy(avd, pl, sizeof *avd); else if (rc == 0) rc = -EIO;
    free(pl);
    DONE(rc);
}

int aemusel_check(aemusel *c, const char *s, const char *t, const char *cl, const char *perms, const char *extra)
{
    W; w_str(&w, s); w_str(&w, t); w_str(&w, cl); w_str(&w, perms); w_str(&w, extra);
    DONE(rpc(c, OP_CHECK, &w, NULL, NULL, NULL));
}

int aemusel_ioctl_allowed(aemusel *c, const char *s, const char *t, const char *cl, unsigned cmd)
{
    W; w_str(&w, s); w_str(&w, t); w_str(&w, cl); w_i64(&w, cmd);
    DONE(rpc(c, OP_IOCTL, &w, NULL, NULL, NULL));
}

/* ------------------------------------------------------------------ selinuxfs */

int aemusel_fs_stat(aemusel *c, const char *rel, struct aemusel_stat *st)
{
    W; w_str(&w, rel);
    uint8_t *pl; size_t n;
    int64_t rc = rpc(c, OP_FS_STAT, &w, &pl, &n, NULL);
    if (rc == 0 && pl && n >= 40) {
        struct rbuf r = { pl, n, 0, 0 };
        st->is_dir = (int)r_i64(&r); st->is_chr = (int)r_i64(&r); st->mode = (unsigned)r_i64(&r);
        st->size = (unsigned long long)r_i64(&r); st->ino = (unsigned long long)r_i64(&r);
    } else if (rc == 0) rc = -EIO;
    free(pl);
    DONE(rc);
}

int aemusel_fs_readdir(aemusel *c, const char *rel, int (*cb)(void *, const char *, int), void *u)
{
    W; w_str(&w, rel);
    uint8_t *pl; size_t n;
    int64_t rc = rpc(c, OP_FS_READDIR, &w, &pl, &n, NULL);
    if (rc >= 0 && pl) {
        struct rbuf r = { pl, n, 0, 0 };
        for (int64_t i = 0; i < rc; i++) {
            int dir = (int)r_i64(&r);
            const char *name = r_str(&r);
            if (r.err) break;
            if (cb(u, name, dir)) break;
        }
        rc = 0;
    } else if (rc > 0) rc = 0;
    free(pl);
    DONE(rc);
}

int aemusel_fs_open(aemusel *c, int actor, const char *rel, int wr, aemusel_fh **out)
{
    W; w_i64(&w, actor); w_i64(&w, wr); w_str(&w, rel);
    int64_t rc = rpc(c, OP_FS_OPEN, &w, NULL, NULL, NULL);
    free(w.p);
    if (rc < 0) return (int)rc;
    aemusel_fh *h = calloc(1, sizeof *h);
    if (!h) return -ENOMEM;
    h->c = c; h->h = (int)rc;
    h->is_status = !strcmp(rel, "status");
    *out = h;
    return 0;
}

ssize_t aemusel_fs_read(aemusel_fh *h, void *buf, size_t n, long long off)
{
    W; w_i64(&w, h->h); w_i64(&w, (int64_t)n); w_i64(&w, off);
    int64_t rc = rpc_copy(h->c, OP_FS_READ, &w, buf, n);
    free(w.p);
    return (ssize_t)rc;
}

ssize_t aemusel_fs_write(aemusel_fh *h, const void *buf, size_t n, long long off)
{
    W; w_i64(&w, h->h); w_i64(&w, off); w_blob(&w, buf, n);
    int64_t rc = rpc(h->c, OP_FS_WRITE, &w, NULL, NULL, NULL);
    free(w.p);
    return (ssize_t)rc;
}

const void *aemusel_fs_map(aemusel_fh *h, size_t *len)
{
    aemusel *c = h->c;
    if (h->is_status) {
        if (!c->status_map) {
            int fd = -1;
            int64_t rc = rpc(c, OP_STATUS_FD, NULL, NULL, NULL, &fd);
            if (rc > 0 && fd >= 0) {
                void *m = mmap(NULL, 4096, PROT_READ, MAP_SHARED, fd, 0);
                if (m != MAP_FAILED) c->status_map = m;
                c->status_fd = fd;
            } else if (fd >= 0) close(fd);
        }
        if (c->status_map) { *len = 4096; return c->status_map; }
        return NULL;
    }
    {   /* the policy file: a private copy read once */
        if (!h->copy) {
            size_t cap = 1 << 20, n = 0;
            char *b = malloc(cap);
            for (;;) {
                if (n == cap) { cap *= 2; b = realloc(b, cap); }
                ssize_t r = aemusel_fs_read(h, b + n, cap - n, (long long)n);
                if (r <= 0) break;
                n += (size_t)r;
            }
            h->copy = b;
            *len = n;
            if (!n) { free(b); h->copy = NULL; return NULL; }
        }
        return h->copy;
    }
}

void aemusel_fs_close(aemusel_fh *h)
{
    if (!h) return;
    W; w_i64(&w, h->h);
    rpc(h->c, OP_FS_CLOSE, &w, NULL, NULL, NULL);
    free(w.p);
    free(h->copy);
    free(h);
}

void aemusel_set_status_page(aemusel *c, void *page) { (void)c; (void)page; }

int aemusel_status_fd(aemusel *c)
{
    aemusel_fh *h = NULL;
    size_t n;
    if (c->status_fd < 0 && aemusel_fs_open(c, 0, "status", 0, &h) == 0) { aemusel_fs_map(h, &n); aemusel_fs_close(h); }
    return c->status_fd;
}

/* ------------------------------------------------------------------ tasks */

int aemusel_task_add(aemusel *c, int pid, int parent)
{
    W; w_i64(&w, pid); w_i64(&w, parent);
    DONE(rpc(c, OP_TASK_ADD, &w, NULL, NULL, NULL));
}
void aemusel_task_del(aemusel *c, int pid)
{
    W; w_i64(&w, pid);
    rpc(c, OP_TASK_DEL, &w, NULL, NULL, NULL);
    free(w.p);
}
int aemusel_task_exists(aemusel *c, int pid)
{
    W; w_i64(&w, pid);
    int64_t r = rpc(c, OP_TASK_EXISTS, &w, NULL, NULL, NULL);
    free(w.p);
    return r > 0;
}
int aemusel_task_get(aemusel *c, int pid, const char *which, char *out, size_t cap)
{
    W; w_i64(&w, pid); w_str(&w, which);
    DONE(rpc_copy(c, OP_TASK_GET, &w, out, cap));
}
int aemusel_task_set(aemusel *c, int pid, int actor, const char *which, const char *val, size_t len)
{
    W; w_i64(&w, pid); w_i64(&w, actor); w_str(&w, which); w_blob(&w, val, len);
    DONE(rpc(c, OP_TASK_SET, &w, NULL, NULL, NULL));
}
int aemusel_task_exec(aemusel *c, int pid, const char *file_ctx, unsigned flags, char *newctx, size_t cap)
{
    W; w_i64(&w, pid); w_i64(&w, flags); w_str(&w, file_ctx);
    DONE(rpc_copy(c, OP_TASK_EXEC, &w, newctx, cap));
}

/* ------------------------------------------------------------------ files */

int aemusel_inode_label(aemusel *c, const struct aemusel_inode *in, char *out, size_t cap)
{
    W; put_inode(&w, in);
    DONE(rpc_copy(c, OP_INODE_LABEL, &w, out, cap));
}
int aemusel_inode_set_label(aemusel *c, int pid, const struct aemusel_inode *in, const char *val, size_t len)
{
    W; w_i64(&w, pid); put_inode(&w, in); w_blob(&w, val, len);
    DONE(rpc(c, OP_INODE_SET_LABEL, &w, NULL, NULL, NULL));
}
int aemusel_inode_create_label(aemusel *c, int pid, const char *dir, unsigned mode, const char *name, char *out, size_t cap)
{
    W; w_i64(&w, pid); w_str(&w, dir); w_i64(&w, mode); w_str(&w, name);
    DONE(rpc_copy(c, OP_INODE_CREATE_LABEL, &w, out, cap));
}
void aemusel_inode_forget(aemusel *c, unsigned long long dev, unsigned long long ino)
{
    W; w_i64(&w, (int64_t)dev); w_i64(&w, (int64_t)ino);
    rpc(c, OP_INODE_FORGET, &w, NULL, NULL, NULL);
    free(w.p);
}
int aemusel_load_file_contexts(aemusel *c, const char *path)
{
    W; w_str(&w, path);
    DONE(rpc(c, OP_LOAD_FC, &w, NULL, NULL, NULL));
}
void aemusel_clear_file_contexts(aemusel *c) { rpc(c, OP_CLEAR_FC, NULL, NULL, NULL, NULL); }

int aemusel_xattr_get(aemusel *c, const struct aemusel_inode *in, const char *name, void *buf, size_t cap)
{
    W; put_inode(&w, in); w_str(&w, name); w_i64(&w, (int64_t)cap);
    DONE(rpc_copy(c, OP_XATTR_GET, &w, buf, cap));
}
int aemusel_xattr_set(aemusel *c, const struct aemusel_inode *in, const char *name, const void *v, size_t n)
{
    W; put_inode(&w, in); w_str(&w, name); w_blob(&w, v, n);
    DONE(rpc(c, OP_XATTR_SET, &w, NULL, NULL, NULL));
}
int aemusel_xattr_remove(aemusel *c, const struct aemusel_inode *in, const char *name)
{
    W; put_inode(&w, in); w_str(&w, name);
    DONE(rpc(c, OP_XATTR_REMOVE, &w, NULL, NULL, NULL));
}
int aemusel_xattr_list(aemusel *c, const struct aemusel_inode *in, char *buf, size_t cap)
{
    W; put_inode(&w, in); w_i64(&w, (int64_t)cap);
    DONE(rpc_copy(c, OP_XATTR_LIST, &w, buf, cap));
}

int aemusel_socket_label(aemusel *c, int pid, int domain, int type, int protocol, char *out, size_t cap)
{
    W; w_i64(&w, pid); w_i64(&w, domain); w_i64(&w, type); w_i64(&w, protocol);
    DONE(rpc_copy(c, OP_SOCKET_LABEL, &w, out, cap));
}
