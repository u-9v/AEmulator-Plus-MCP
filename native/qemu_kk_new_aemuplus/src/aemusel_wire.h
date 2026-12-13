// SPDX-License-Identifier: GPL-2.0-or-later
// Wire format of the aemusel daemon. Request: u32 len | u32 op | items. Reply: u32 len | i64 rc | payload.
// len counts the bytes after the length field. An item is an i64 (8 bytes, little endian) or a string/blob:
// u32 length (0xffffffff = NULL) | bytes | NUL (the NUL is not counted).
#ifndef AEMUSEL_WIRE_H
#define AEMUSEL_WIRE_H
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define WIRE_MAX (72u << 20)

enum {
    OP_INFO = 1, OP_LOAD_POLICY, OP_CANON, OP_CLASS_INDEX, OP_COMPUTE_AV, OP_CHECK, OP_IOCTL,
    OP_FS_STAT = 20, OP_FS_READDIR, OP_FS_OPEN, OP_FS_READ, OP_FS_WRITE, OP_FS_CLOSE, OP_STATUS_FD,
    OP_TASK_ADD = 40, OP_TASK_DEL, OP_TASK_EXISTS, OP_TASK_GET, OP_TASK_SET, OP_TASK_EXEC,
    OP_INODE_LABEL = 60, OP_INODE_SET_LABEL, OP_INODE_CREATE_LABEL, OP_INODE_FORGET, OP_LOAD_FC, OP_CLEAR_FC,
    OP_XATTR_GET, OP_XATTR_SET, OP_XATTR_REMOVE, OP_XATTR_LIST,
    OP_SOCKET_LABEL = 80,
};

struct wbuf { uint8_t *p; size_t n, cap; int err; };

static inline void w_raw(struct wbuf *w, const void *d, size_t n)
{
    if (w->err) return;
    if (w->n + n > w->cap) {
        size_t nc = w->cap ? w->cap : 256;
        while (nc < w->n + n) nc *= 2;
        uint8_t *np = realloc(w->p, nc);
        if (!np) { w->err = 1; return; }
        w->p = np; w->cap = nc;
    }
    if (n) memcpy(w->p + w->n, d, n);
    w->n += n;
}
static inline void w_i64(struct wbuf *w, int64_t v) { w_raw(w, &v, 8); }
static inline void w_blob(struct wbuf *w, const void *d, size_t n)
{
    uint32_t l = (uint32_t)n;
    uint8_t z = 0;
    w_raw(w, &l, 4); w_raw(w, d, n); w_raw(w, &z, 1);
}
static inline void w_str(struct wbuf *w, const char *s)
{
    if (!s) { uint32_t l = 0xffffffffu; w_raw(w, &l, 4); return; }
    w_blob(w, s, strlen(s));
}

struct rbuf { const uint8_t *p; size_t n, pos; int err; };

static inline int64_t r_i64(struct rbuf *r)
{
    int64_t v = 0;
    if (r->err || r->pos + 8 > r->n) { r->err = 1; return 0; }
    memcpy(&v, r->p + r->pos, 8); r->pos += 8;
    return v;
}
/* pointer into the buffer, NUL terminated; NULL for a NULL item. */
static inline const char *r_blob(struct rbuf *r, size_t *len)
{
    uint32_t l;
    if (r->err || r->pos + 4 > r->n) { r->err = 1; return NULL; }
    memcpy(&l, r->p + r->pos, 4); r->pos += 4;
    if (l == 0xffffffffu) { if (len) *len = 0; return NULL; }
    if (r->pos + (size_t)l + 1 > r->n) { r->err = 1; return NULL; }
    const char *s = (const char *)r->p + r->pos;
    r->pos += (size_t)l + 1;
    if (len) *len = l;
    return s;
}
static inline const char *r_str(struct rbuf *r) { return r_blob(r, NULL); }
#endif
