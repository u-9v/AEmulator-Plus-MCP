// SPDX-License-Identifier: GPL-3.0-or-later
// The aemusel daemon: one thread per client connection, every request runs the public API on the shared instance.
#define _GNU_SOURCE
#include "aemusel_priv.h"
#include "aemusel_wire.h"

#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#define MAXH 256

/* The start time of a process (field 22 of /proc/<pid>/stat), 0 if it does not exist. A pid the kernel reuses has another one. */
static unsigned long long proc_start(int pid)
{
    char p[40], b[1024];
    FILE *f;
    unsigned long long v = 0;
    char *q;
    snprintf(p, sizeof p, "/proc/%d/stat", pid);
    f = fopen(p, "r");
    if (!f) return 0;
    if (fgets(b, sizeof b, f) && (q = strrchr(b, ')'))) {
        int field = 3;                                   /* after "(comm)" comes field 3 */
        for (q += 2; *q && field < 22; q++) if (*q == ' ') field++;
        v = strtoull(q, NULL, 10);
    }
    fclose(f);
    return v;
}

static unsigned long long task_start[65536];             /* by pid & 0xffff; collisions only cost a re-registration */

struct server {
    aemusel *s;
    int lfd;
    int status_fd;
};

struct conn {
    struct server *sv;
    int fd;
    aemusel_fh *h[MAXH];
};

/* the parent of a host process, 0 when it cannot be read */
static int proc_parent(int pid)
{
    char path[48], b[512], *e;
    snprintf(path, sizeof path, "/proc/%d/stat", pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    ssize_t n = read(fd, b, sizeof b - 1);
    close(fd);
    if (n <= 0) return 0;
    b[n] = 0;
    e = strrchr(b, ')');                                  /* "pid (comm) S ppid ..." */
    return e && strlen(e) > 4 ? atoi(e + 4) : 0;
}

/*
 * A process that never registered (a fork of a 32-bit program: qemu's calls are not intercepted) still talks to
 * servicemanager and hwservicemanager, which ask for its context. It is a child of its nearest registered ancestor, as a
 * fork is in the kernel. With none (changed 2026-12-12, "cmd: Can't find service: package" when installing an APK): a program the host app started itself (pm, am, settings...: its environment has no
 * daemon socket, which every guest service and its children carry) is a shell; anything else is the guest's init's.
 * A pid that is no process stays unknown.
 */
static int host_started(int pid)
{
    char path[48], *line = NULL;
    size_t cap = 0;
    int n = 0, guest = 0;
    FILE *f;
    snprintf(path, sizeof path, "/proc/%d/environ", pid);
    if (!(f = fopen(path, "re"))) return 0;              /* cannot tell: as before */
    while (!guest && getdelim(&line, &cap, '\0', f) > 0) {
        n++;
        guest = !strncmp(line, "AEMU64_SELINUX_SOCK=", 20) || !strncmp(line, "GUEST_SELINUX_SOCK=", 19);
    }
    free(line);
    fclose(f);
    return n && !guest;
}

/* the nearest ancestor of pid that is a registered task (not a stale entry of a reused pid), else 1 (init) */
static int registered_ancestor(aemusel *s, int pid)
{
    int p = pid;
    for (int depth = 0; depth < 16 && (p = proc_parent(p)) > 1; depth++)
        if (aemusel_task_exists(s, p) && !(task_start[p & 0xffff] && task_start[p & 0xffff] != proc_start(p))) return p;
    return 1;
}

static void adopt_task(aemusel *s, int pid)
{
    int from;
    if (pid <= 1) return;
    if (aemusel_task_exists(s, pid) &&
        !(task_start[pid & 0xffff] && task_start[pid & 0xffff] != proc_start(pid))) return;
    if (!proc_parent(pid)) return;
    from = registered_ancestor(s, pid);
    if (from == 1 && host_started(pid) && !aemusel_task_host_shell(s, pid)) { task_start[pid & 0xffff] = proc_start(pid); return; }
    if (!aemusel_task_add(s, pid, from)) task_start[pid & 0xffff] = proc_start(pid);
}

static int read_full(int fd, void *b, size_t n)
{
    uint8_t *p = b;
    while (n) {
        ssize_t r = read(fd, p, n);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return -1;
        p += r; n -= (size_t)r;
    }
    return 0;
}

static int write_full(int fd, const void *b, size_t n)
{
    const uint8_t *p = b;
    while (n) {
        ssize_t r = write(fd, p, n);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return -1;
        p += r; n -= (size_t)r;
    }
    return 0;
}

static int send_reply(struct conn *c, int64_t rc, const struct wbuf *pl, int pass_fd)
{
    uint32_t total = 8 + (uint32_t)(pl ? pl->n : 0);
    struct wbuf w = { 0 };
    w_raw(&w, &total, 4);
    w_i64(&w, rc);
    if (pl && pl->n) w_raw(&w, pl->p, pl->n);
    int r = -1;
    if (w.err) { free(w.p); return -1; }
    if (pass_fd >= 0) {
        struct msghdr m = { 0 };
        struct iovec iov = { w.p, w.n };
        char cb[CMSG_SPACE(sizeof(int))] = { 0 };
        m.msg_iov = &iov; m.msg_iovlen = 1;
        m.msg_control = cb; m.msg_controllen = sizeof cb;
        struct cmsghdr *ch = CMSG_FIRSTHDR(&m);
        ch->cmsg_level = SOL_SOCKET; ch->cmsg_type = SCM_RIGHTS; ch->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(ch), &pass_fd, sizeof(int));
        r = sendmsg(c->fd, &m, 0) == (ssize_t)w.n ? 0 : -1;
    } else {
        r = write_full(c->fd, w.p, w.n);
    }
    free(w.p);
    return r;
}

static void get_inode(struct rbuf *r, struct aemusel_inode *in)
{
    in->path = r_str(r);
    in->mode = (unsigned)r_i64(r);
    in->dev = (unsigned long long)r_i64(r);
    in->ino = (unsigned long long)r_i64(r);
    in->fstype = r_str(r);
    in->fspath = r_str(r);
}

struct dircb { struct wbuf *w; int64_t n; };
static int dir_cb(void *u, const char *name, int is_dir)
{
    struct dircb *d = u;
    w_i64(d->w, is_dir);
    w_str(d->w, name);
    d->n++;
    return 0;
}

/* returns -1 to drop the connection */
static int dispatch(struct conn *c, uint32_t op, struct rbuf *r)
{
    aemusel *s = c->sv->s;
    struct wbuf pl = { 0 };
    int64_t rc = -ENOSYS;
    int pass = -1;

    switch (op) {
    case OP_INFO:
        rc = aemusel_mode(s) | (aemusel_policy_loaded(s) << 8) | (aemusel_enforcing(s) << 9);
        break;
    case OP_LOAD_POLICY: {
        size_t n; const char *d = r_blob(r, &n);
        rc = r->err ? -EINVAL : aemusel_load_policy(s, d, n);
        break;
    }
    case OP_CANON: {
        size_t n; const char *d = r_blob(r, &n);
        int64_t cap = r_i64(r);
        char out[SE_CTX_MAX];
        if (r->err || cap > (int64_t)sizeof out) { rc = -EINVAL; break; }
        rc = aemusel_canon_context(s, d, n, out, (size_t)cap);
        if (rc > 0) w_raw(&pl, out, (size_t)rc);
        break;
    }
    case OP_CLASS_INDEX: rc = aemusel_class_index(s, r_str(r)); break;
    case OP_COMPUTE_AV: {
        const char *a = r_str(r), *b = r_str(r);
        unsigned cls = (unsigned)r_i64(r);
        struct aemusel_avd d;
        if (r->err || !a || !b) { rc = -EINVAL; break; }
        rc = aemusel_compute_av(s, a, b, cls, &d);
        if (!rc) w_raw(&pl, &d, sizeof d);
        break;
    }
    case OP_CHECK: {
        const char *a = r_str(r), *b = r_str(r), *cl = r_str(r), *pm = r_str(r), *ex = r_str(r);
        rc = (r->err || !a || !b || !cl || !pm) ? -EINVAL : aemusel_check(s, a, b, cl, pm, ex);
        break;
    }
    case OP_IOCTL: {
        const char *a = r_str(r), *b = r_str(r), *cl = r_str(r);
        unsigned cmd = (unsigned)r_i64(r);
        rc = (r->err || !a || !b || !cl) ? -EINVAL : aemusel_ioctl_allowed(s, a, b, cl, cmd);
        break;
    }

    case OP_FS_STAT: {
        struct aemusel_stat st;
        const char *rel = r_str(r);
        if (r->err || !rel) { rc = -EINVAL; break; }
        rc = aemusel_fs_stat(s, rel, &st);
        if (!rc) {
            w_i64(&pl, st.is_dir); w_i64(&pl, st.is_chr); w_i64(&pl, st.mode);
            w_i64(&pl, (int64_t)st.size); w_i64(&pl, (int64_t)st.ino);
        }
        break;
    }
    case OP_FS_READDIR: {
        struct dircb d = { &pl, 0 };
        const char *rel = r_str(r);
        if (r->err || !rel) { rc = -EINVAL; break; }
        rc = aemusel_fs_readdir(s, rel, dir_cb, &d);
        if (!rc) rc = d.n;
        break;
    }
    case OP_FS_OPEN: {
        int actor = (int)r_i64(r), wr = (int)r_i64(r);
        const char *rel = r_str(r);
        aemusel_fh *h;
        int i;
        if (r->err || !rel) { rc = -EINVAL; break; }
        for (i = 0; i < MAXH && c->h[i]; i++) ;
        if (i == MAXH) { rc = -EMFILE; break; }
        rc = aemusel_fs_open(s, actor, rel, wr, &h);
        if (!rc) { c->h[i] = h; rc = i; }
        break;
    }
    case OP_FS_READ: {
        int i = (int)r_i64(r);
        int64_t n = r_i64(r), off = r_i64(r);
        if (r->err || i < 0 || i >= MAXH || !c->h[i] || n < 0 || n > (int64_t)WIRE_MAX) { rc = -EBADF; break; }
        uint8_t *b = malloc((size_t)n + 1);
        if (!b) { rc = -ENOMEM; break; }
        rc = aemusel_fs_read(c->h[i], b, (size_t)n, off);
        if (rc > 0) w_raw(&pl, b, (size_t)rc);
        free(b);
        break;
    }
    case OP_FS_WRITE: {
        int i = (int)r_i64(r);
        int64_t off = r_i64(r);
        size_t n; const char *d = r_blob(r, &n);
        if (r->err || i < 0 || i >= MAXH || !c->h[i]) { rc = -EBADF; break; }
        rc = aemusel_fs_write(c->h[i], d, n, off);
        break;
    }
    case OP_FS_CLOSE: {
        int i = (int)r_i64(r);
        if (i >= 0 && i < MAXH && c->h[i]) { aemusel_fs_close(c->h[i]); c->h[i] = NULL; rc = 0; } else rc = -EBADF;
        break;
    }
    case OP_STATUS_FD:                        /* only asked for on behalf of a guest that opens the page */
        pthread_mutex_lock(&s->mu);
        se_status_open(s);
        pthread_mutex_unlock(&s->mu);
        rc = 4096;
        pass = c->sv->status_fd;
        break;

    case OP_TASK_ADD: {
        int p = (int)r_i64(r), q = (int)r_i64(r);
        /* 2026-12-12 (Termux second stage, "usr/bin/id: exec denied"): the engine names init when the parent is not
         * registered (a subshell that only forked). A fork inherits, so take the nearest registered ancestor. */
        if (q == 1 && p > 1) q = registered_ancestor(s, p);
        rc = aemusel_task_add(s, p, q);
        if (!rc) task_start[p & 0xffff] = proc_start(p);
        break;
    }
    case OP_TASK_DEL: aemusel_task_del(s, (int)r_i64(r)); rc = 0; break;
    case OP_TASK_EXISTS: {
        int p = (int)r_i64(r);
        rc = aemusel_task_exists(s, p);
        if (rc && p > 1 && task_start[p & 0xffff] && task_start[p & 0xffff] != proc_start(p)) {
            aemusel_task_del(s, p);                       /* the pid was reused: that task is long gone */
            rc = 0;
        }
        break;
    }
    case OP_TASK_GET: {
        int p = (int)r_i64(r);
        const char *which = r_str(r);
        char out[SE_CTX_MAX];
        if (r->err || !which) { rc = -EINVAL; break; }
        adopt_task(s, p);
        rc = aemusel_task_get(s, p, which, out, sizeof out);
        if (rc > 0) w_raw(&pl, out, (size_t)rc);
        break;
    }
    case OP_TASK_SET: {
        int p = (int)r_i64(r), actor = (int)r_i64(r);
        const char *which = r_str(r);
        size_t n; const char *v = r_blob(r, &n);
        rc = (r->err || !which || !v) ? -EINVAL : aemusel_task_set(s, p, actor, which, v, n);
        break;
    }
    case OP_TASK_EXEC: {
        int p = (int)r_i64(r);
        unsigned fl = (unsigned)r_i64(r);
        const char *fctx = r_str(r);
        char out[SE_CTX_MAX];
        if (r->err || !fctx) { rc = -EINVAL; break; }
        rc = aemusel_task_exec(s, p, fctx, fl, out, sizeof out);
        if (rc > 0) w_raw(&pl, out, (size_t)rc);
        break;
    }

    case OP_INODE_LABEL: {
        struct aemusel_inode in;
        char out[SE_CTX_MAX];
        get_inode(r, &in);
        if (r->err) { rc = -EINVAL; break; }
        rc = aemusel_inode_label(s, &in, out, sizeof out);
        if (rc > 0) w_raw(&pl, out, (size_t)rc);
        break;
    }
    case OP_INODE_SET_LABEL: {
        struct aemusel_inode in;
        int p = (int)r_i64(r);
        size_t n; const char *v;
        get_inode(r, &in);
        v = r_blob(r, &n);
        rc = (r->err || !v) ? -EINVAL : aemusel_inode_set_label(s, p, &in, v, n);
        break;
    }
    case OP_INODE_CREATE_LABEL: {
        int p = (int)r_i64(r);
        const char *dir = r_str(r);
        unsigned mode = (unsigned)r_i64(r);
        const char *name = r_str(r);
        char out[SE_CTX_MAX];
        if (r->err || !dir) { rc = -EINVAL; break; }
        rc = aemusel_inode_create_label(s, p, dir, mode, name, out, sizeof out);
        if (rc > 0) w_raw(&pl, out, (size_t)rc);
        break;
    }
    case OP_INODE_FORGET: {
        unsigned long long dev = (unsigned long long)r_i64(r), ino = (unsigned long long)r_i64(r);
        aemusel_inode_forget(s, dev, ino);
        rc = 0;
        break;
    }
    case OP_LOAD_FC: { const char *p = r_str(r); rc = (r->err || !p) ? -EINVAL : aemusel_load_file_contexts(s, p); break; }
    case OP_CLEAR_FC: aemusel_clear_file_contexts(s); rc = 0; break;
    case OP_XATTR_GET: {
        struct aemusel_inode in;
        const char *name;
        int64_t cap;
        get_inode(r, &in);
        name = r_str(r);
        cap = r_i64(r);
        if (r->err || !name || cap < 0 || cap > 65536) { rc = -EINVAL; break; }
        uint8_t *b = malloc((size_t)cap + 1);
        rc = aemusel_xattr_get(s, &in, name, b, (size_t)cap);
        if (rc > 0 && cap) w_raw(&pl, b, (size_t)rc);
        free(b);
        break;
    }
    case OP_XATTR_SET: {
        struct aemusel_inode in;
        const char *name;
        size_t n; const char *v;
        get_inode(r, &in);
        name = r_str(r);
        v = r_blob(r, &n);
        rc = (r->err || !name) ? -EINVAL : aemusel_xattr_set(s, &in, name, v, n);
        break;
    }
    case OP_XATTR_REMOVE: {
        struct aemusel_inode in;
        get_inode(r, &in);
        const char *name = r_str(r);
        rc = (r->err || !name) ? -EINVAL : aemusel_xattr_remove(s, &in, name);
        break;
    }
    case OP_XATTR_LIST: {
        struct aemusel_inode in;
        get_inode(r, &in);
        int64_t cap = r_i64(r);
        if (r->err || cap < 0 || cap > 65536) { rc = -EINVAL; break; }
        char *b = malloc((size_t)cap + 1);
        rc = aemusel_xattr_list(s, &in, b, (size_t)cap);
        if (rc > 0 && cap) w_raw(&pl, b, (size_t)rc);
        free(b);
        break;
    }
    case OP_SOCKET_LABEL: {
        int p = (int)r_i64(r), dom = (int)r_i64(r), type = (int)r_i64(r), proto = (int)r_i64(r);
        char out[SE_CTX_MAX];
        rc = aemusel_socket_label(s, p, dom, type, proto, out, sizeof out);
        if (rc > 0) w_raw(&pl, out, (size_t)rc);
        break;
    }
    default: rc = -ENOSYS; break;
    }
    /*
     * Added 2026-12-11: nothing said why a guest's request was refused (a refused getpidcon / context / access / selinuxfs open
     * leaves no trace anywhere: servicemanager only prints "PERMISSION DENIED"). The first few refusals of each kind are logged.
     * Lookups that fail in normal operation are left out (a missing file, a missing xattr, a task that is not there yet).
     */
    if (rc < 0 && !((op == OP_FS_STAT || op == OP_XATTR_GET || op == OP_INODE_LABEL) && (rc == -ENOENT || rc == -ENODATA)) &&
        op != OP_TASK_EXISTS) {
        static volatile int seen[256][2];
        int k = (int)(op & 255), e = rc == -EACCES ? 0 : 1;
        if (seen[k][e] < 5) {
            seen[k][e]++;
            se_log(s, "aemusel: request op %u refused: %s (%d)", op, strerror((int)-rc), (int)rc);
        }
    }
    int ret = send_reply(c, pl.err ? -ENOMEM : rc, &pl, pass);
    free(pl.p);
    return ret;
}

static void *conn_main(void *arg)
{
    struct conn *c = arg;
    for (;;) {
        uint32_t len;
        if (read_full(c->fd, &len, 4) || len < 4 || len > WIRE_MAX) break;
        uint8_t *buf = malloc(len);
        if (!buf || read_full(c->fd, buf, len)) { free(buf); break; }
        uint32_t op;
        memcpy(&op, buf, 4);
        /* 2026-12-12: the high half of the op is the CPU the client was on, plus one (0: unknown); the AVC statistics are per CPU */
        se_set_cpu(op >> 16 ? (int)(op >> 16) - 1 : -1);
        op &= 0xffff;
        struct rbuf r = { buf, len, 4, 0 };
        int rc = dispatch(c, op, &r);
        free(buf);
        if (rc) break;
    }
    for (int i = 0; i < MAXH; i++) if (c->h[i]) aemusel_fs_close(c->h[i]);
    close(c->fd);
    free(c);
    return NULL;
}

static int listen_on(struct server *sv, const char *path)
{
    struct sockaddr_un a = { .sun_family = AF_UNIX };
    char stpath[sizeof a.sun_path + 8];
    if (strlen(path) >= sizeof a.sun_path) return -ENAMETOOLONG;
    strcpy(a.sun_path, path);
    unlink(path);
    sv->lfd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (sv->lfd < 0) return -errno;
    if (bind(sv->lfd, (struct sockaddr *)&a, sizeof a) || listen(sv->lfd, 64)) { int e = errno; close(sv->lfd); return -e; }
    chmod(path, 0600);

    /* the status page every guest process maps (selinux_status_open): one shared file */
    snprintf(stpath, sizeof stpath, "%s.status", path);
    sv->status_fd = open(stpath, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (sv->status_fd >= 0) {
        unlink(stpath);
        if (ftruncate(sv->status_fd, 4096) == 0) {
            void *pg = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, sv->status_fd, 0);
            if (pg != MAP_FAILED) aemusel_set_status_page(sv->s, pg);
        }
    }
    return 0;
}

static void accept_loop(struct server *sv)
{
    for (;;) {
        int fd = accept4(sv->lfd, NULL, NULL, SOCK_CLOEXEC);
        if (fd < 0) { if (errno == EINTR) continue; break; }
        struct conn *c = calloc(1, sizeof *c);
        pthread_t t;
        if (!c) { close(fd); continue; }
        c->sv = sv; c->fd = fd;
        pthread_attr_t at;
        pthread_attr_init(&at);
        pthread_attr_setstacksize(&at, 512 << 10);                /* libc defaults can be 128 KB (musl) */
        if (pthread_create(&t, &at, conn_main, c)) { close(fd); free(c); continue; }
        pthread_detach(t);
    }
}

int aemusel_serve(aemusel *s, const char *sock_path)
{
    struct server *sv = calloc(1, sizeof *sv);
    int rc;
    if (!sv) return -ENOMEM;
    sv->s = s;
    rc = listen_on(sv, sock_path);
    if (rc) { free(sv); return rc; }
    accept_loop(sv);
    return -errno;
}

static void *thread_main(void *a) { accept_loop(a); return NULL; }

int aemusel_serve_thread(aemusel *s, const char *sock_path)
{
    struct server *sv = calloc(1, sizeof *sv);
    pthread_t t;
    int rc;
    if (!sv) return -ENOMEM;
    sv->s = s;
    rc = listen_on(sv, sock_path);
    if (rc) { free(sv); return rc; }
    if (pthread_create(&t, NULL, thread_main, sv)) return -errno;
    pthread_detach(t);
    return 0;
}
