// SPDX-License-Identifier: GPL-2.0-or-later
// svc_guard.h: checks servicemanager lookups that come back as a LOCAL object.
// getService/checkService may give a process BINDER_TYPE_BINDER only for a service it registered
// itself, and it must be the very object it passed to addService. Anything else is wrong:
//   registered, different object -> restore the registered one
//   never registered here        -> null
#ifndef GUEST_SVC_GUARD_H
#define GUEST_SVC_GUARD_H
#include <stdint.h>
#include <string.h>
#include <pthread.h>

#define SVG_MAX 512
#define SVG_NAME 96
#define SVG_TYPE_BINDER 0x73622a85u

static struct { char name[SVG_NAME]; uint32_t binder, cookie; } g_svg[SVG_MAX];
static int g_svg_n, g_svg_full;
static pthread_mutex_t g_svg_lock = PTHREAD_MUTEX_INITIALIZER;

/* one String16 of a parcel as ASCII; returns the offset after it, 0 if it does not fit */
static size_t svg_str(const uint8_t *d, size_t n, size_t off, char *out) {
    int32_t len;
    if (off > n || n - off < 4) return 0;
    memcpy(&len, d + off, 4);
    if (len < 0 || len >= SVG_NAME) return 0;
    size_t bytes = (((size_t)len + 1) * 2 + 3) & ~(size_t)3;
    if (n - off - 4 < bytes) return 0;
    for (int i = 0; i < len; i++) out[i] = (char)d[off + 4 + 2 * i];
    out[len] = 0;
    return off + 4 + bytes;
}

/* An outgoing call to handle 0. Records addService; returns 1 and the name for get/checkService. */
static int svg_request(uint32_t code, const uint8_t *d, size_t n, char *name) {
    char iface[SVG_NAME];
    if (code < 1 || code > 3) return 0;
    size_t off = svg_str(d, n, 4, iface);
    if (!off || strcmp(iface, "android.os.IServiceManager")) return 0;
    off = svg_str(d, n, off, name);
    if (!off) return 0;
    if (code != 3) return 1;
    uint32_t o[4];
    if (n - off < sizeof o) return 0;
    memcpy(o, d + off, sizeof o);
    if (o[0] != SVG_TYPE_BINDER) return 0;
    pthread_mutex_lock(&g_svg_lock);
    int i = 0;
    while (i < g_svg_n && strcmp(g_svg[i].name, name)) i++;
    if (i < SVG_MAX) {
        if (i == g_svg_n) { strcpy(g_svg[i].name, name); g_svg_n++; }
        g_svg[i].binder = o[2]; g_svg[i].cookie = o[3];
    } else g_svg_full = 1;
    pthread_mutex_unlock(&g_svg_lock);
    return 0;
}

/* The reply to get/checkService. 0 = left alone, 1 = restored, 2 = nulled. */
static int svg_reply(const char *name, uint8_t *d, size_t n, uint32_t got[2]) {
    uint32_t o[4];
    if (n < sizeof o) return 0;
    memcpy(o, d, sizeof o);
    if (o[0] != SVG_TYPE_BINDER || (!o[2] && !o[3])) return 0;
    got[0] = o[2]; got[1] = o[3];
    int r = 0;
    pthread_mutex_lock(&g_svg_lock);
    int i = 0;
    while (i < g_svg_n && strcmp(g_svg[i].name, name)) i++;
    if (i < g_svg_n) {
        if (o[2] != g_svg[i].binder || o[3] != g_svg[i].cookie) { o[2] = g_svg[i].binder; o[3] = g_svg[i].cookie; r = 1; }
    } else if (!g_svg_full) { o[2] = o[3] = 0; r = 2; }
    pthread_mutex_unlock(&g_svg_lock);
    if (r) memcpy(d, o, sizeof o);
    return r;
}
#endif
