/* AEmulator Plus, 2026-12-13. GPL-3.0.
 * Host codec passthrough, the part every guest front-end shares (today: the OMX vendor plugin, omx_plugin.c):
 *   - the wire protocol of the host codec bridge (/dev/aemu_codec, docs/emulated-codec.md, app CodecProtocol.kt);
 *   - blocking helpers for the control phase (HELLO, CAPS, OPEN): a request is sent, its answer read, with a time limit.
 * Header only and freestanding: libc comes in through the externs below (CODEC_NO_DECLS: the host test includes the real headers).
 *
 * Framing, as in the GPS and Bluetooth bridges: u32le length (= 5 + payload), u8 op, u32le id, payload; little endian throughout;
 * a string is u16 length + UTF-8. Every request that has an answer gets one CD_OP_RESP with the same id (i32 status, then data);
 * events from the host (op >= 0x90) arrive at any time with id 0. One connection = one codec instance. */
#ifndef AEMU_CODEC_CORE_H
#define AEMU_CODEC_CORE_H

#include <stdint.h>
#include <stddef.h>

#ifndef CODEC_NO_DECLS
extern void *memcpy(void *, const void *, size_t);
extern void *memset(void *, int, size_t);
extern size_t strlen(const char *);
extern int strcmp(const char *, const char *);
extern int memcmp(const void *, const void *, size_t);
extern int snprintf(char *, size_t, const char *, ...);
extern int socket(int, int, int);
extern int connect(int, const void *, unsigned);
extern int close(int);
extern long read(int, void *, size_t);
extern long send(int, const void *, size_t, int);
extern int poll(void *, unsigned long, int);
extern int fcntl(int, int, ...);
extern int clock_gettime(int, void *);
extern int __android_log_print(int, const char *, const char *, ...);
extern int __system_property_get(const char *, char *);
#endif

#ifndef CODEC_TAG
#define CODEC_TAG "aemu-codec"
#endif
#ifdef CODEC_QUIET
#define CD_LOG(...) ((void)0)
#else
#define CD_LOG(...) __android_log_print(4, CODEC_TAG, __VA_ARGS__)
#endif

#ifndef CD_SOCKET
#define CD_SOCKET "/dev/aemu_codec"
#endif
#define CD_PROTO_VERSION 1
#define CD_MAX_FRAME (48u << 20)        /* largest frame the host may send: a 4K raw frame is 12 MB */
#define CD_MAX_CTL 4096                  /* largest control frame (everything but frame data) */

/* guest -> host */
#define CD_OP_HELLO 0x01   /* "CDC1", u8 version, u8 api -> RESP: i32 status, u32 sessions in use, u32 session limit */
#define CD_OP_CAPS 0x02    /* -> RESP: i32 status, u16 n, n x { u8 kind, string mime, u32 maxW, u32 maxH, u32 maxBitrate, u32 maxFps } */
#define CD_OP_OPEN 0x10    /* see cd_open_t -> RESP: i32 status */
#define CD_OP_INPUT 0x11   /* i64 pts, u32 flags, u32 len, data (no answer) */
#define CD_OP_FLUSH 0x12   /* -> RESP once the host dropped what it had; frames sent before it are stale */
#define CD_OP_CONFIG 0x13  /* u32 key, u32 value (no answer) */
#define CD_OP_CLOSE 0x14   /* (no answer) */
#define CD_OP_RESP 0x7F
/* host -> guest */
#define CD_EV_FORMAT 0x90  /* decoder output layout: u32 width, u32 height, u32 stride, u32 sliceHeight, u8 fmt (before the first frame and on change) */
#define CD_EV_FRAME 0x91   /* decoder output: i64 pts, u32 flags, u32 len, data (packed per CD_EV_FORMAT) */
#define CD_EV_AU 0x92      /* encoder output: i64 pts, u32 flags, u32 len, data (an access unit, or codec config with CD_F_CONFIG) */
#define CD_EV_EOS 0x93     /* everything up to the end of stream has been delivered */
#define CD_EV_ERROR 0x94   /* i32 code, string message: the host codec failed */

#define CD_F_KEY 1u
#define CD_F_CONFIG 2u
#define CD_F_EOS 4u

#define CD_KIND_DECODER 0
#define CD_KIND_ENCODER 1
#define CD_FMT_I420 0      /* Y, U, V planes */
#define CD_FMT_NV12 1      /* Y, interleaved UV */

#define CD_CFG_BITRATE 1
#define CD_CFG_SYNC 2
#define CD_CFG_FRAMERATE 3

#define CD_OPEN_PREPEND_HEADERS 1u   /* open flag: repeat SPS/PPS before every key frame */

/* the frame layout both sides compute from the picture size: rows 16 apart, 16 rows per slice */
static inline uint32_t cd_align16(uint32_t v) { return (v + 15u) & ~15u; }
static inline uint32_t cd_stride(uint32_t w) { return cd_align16(w); }
static inline uint32_t cd_slice(uint32_t h) { return cd_align16(h); }
static inline uint32_t cd_frame_bytes(uint32_t w, uint32_t h) { return cd_stride(w) * cd_slice(h) * 3u / 2u; }

static inline void cd_put16(uint8_t *p, uint32_t v) { p[0] = (uint8_t)v; p[1] = (uint8_t)(v >> 8); }
static inline void cd_put32(uint8_t *p, uint32_t v) { p[0] = (uint8_t)v; p[1] = (uint8_t)(v >> 8); p[2] = (uint8_t)(v >> 16); p[3] = (uint8_t)(v >> 24); }
static inline void cd_put64(uint8_t *p, uint64_t v) { cd_put32(p, (uint32_t)v); cd_put32(p + 4, (uint32_t)(v >> 32)); }
static inline uint32_t cd_get16(const uint8_t *p) { return (uint32_t)p[0] | ((uint32_t)p[1] << 8); }
static inline uint32_t cd_get32(const uint8_t *p) { return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24); }
static inline uint64_t cd_get64(const uint8_t *p) { return (uint64_t)cd_get32(p) | ((uint64_t)cd_get32(p + 4) << 32); }

struct cd_ts { long sec, nsec; };
static inline int64_t cd_mono_ms(void) {
    struct cd_ts t;
    if (clock_gettime(1 /* CLOCK_MONOTONIC */, (void *)&t) != 0) return 0;
    return (int64_t)t.sec * 1000 + t.nsec / 1000000;
}

/* Connects to the host bridge (blocking socket, close-on-exec); -1 when it is not there. */
static inline int cd_connect(const char *path) {
    struct { uint16_t family; char path[108]; } a;
    memset(&a, 0, sizeof a);
    a.family = 1;   /* AF_UNIX */
    size_t n = strlen(path);
    if (n >= sizeof a.path) return -1;
    memcpy(a.path, path, n);
    int fd = socket(1, 1 /* SOCK_STREAM */, 0);
    if (fd < 0) return -1;
    fcntl(fd, 2 /* F_SETFD */, 1 /* FD_CLOEXEC */);
    if (connect(fd, (void *)&a, (unsigned)(2 + n + 1)) != 0) { close(fd); return -1; }
    return fd;
}

/* Writes all of buf within timeout_ms (the socket may be blocking or not); 0 or -1. */
static inline int cd_write_all(int fd, const void *buf, size_t n, int timeout_ms) {
    int64_t deadline = cd_mono_ms() + timeout_ms;
    size_t off = 0;
    while (off < n) {
        long r = send(fd, (const uint8_t *)buf + off, n - off, 0x4000 /* MSG_NOSIGNAL */ | 0x40 /* MSG_DONTWAIT */);
        if (r > 0) { off += (size_t)r; continue; }
        if (r == 0) return -1;
        int64_t left = deadline - cd_mono_ms();   /* r < 0: the socket is full (or broken: poll reports it) */
        if (left <= 0) return -1;
        struct { int fd; short events, revents; } p = { fd, 4 /* POLLOUT */, 0 };
        if (poll((void *)&p, 1, (int)left) > 0 && (p.revents & (8 | 16 | 32))) return -1;   /* POLLERR | POLLHUP | POLLNVAL */
    }
    return 0;
}

/* Reads exactly n bytes within timeout_ms; 0 or -1. */
static inline int cd_read_all(int fd, void *buf, size_t n, int timeout_ms) {
    int64_t deadline = cd_mono_ms() + timeout_ms;
    size_t off = 0;
    while (off < n) {
        int64_t left = deadline - cd_mono_ms();
        if (left <= 0) return -1;
        struct { int fd; short events, revents; } p = { fd, 1 /* POLLIN */, 0 };
        int pr = poll((void *)&p, 1, (int)left);
        if (pr < 0) continue;
        if (pr == 0) return -1;
        long r = read(fd, (uint8_t *)buf + off, n - off);
        if (r <= 0) return -1;
        off += (size_t)r;
    }
    return 0;
}

/* One request, one answer. Payload of the answer (after the status) goes to resp[0..*resp_n); returns the status (or -1 on a link error). */
static inline int cd_request(int fd, uint8_t op, uint32_t id, const uint8_t *payload, uint32_t n, uint8_t *resp, uint32_t cap, uint32_t *resp_n, int timeout_ms) {
    uint8_t head[9];
    if (n > CD_MAX_CTL) return -1;
    cd_put32(head, 5 + n);
    head[4] = op;
    cd_put32(head + 5, id);
    if (cd_write_all(fd, head, 9, timeout_ms) != 0) return -1;
    if (n && cd_write_all(fd, payload, n, timeout_ms) != 0) return -1;
    for (;;) {   /* events (op >= 0x90) may come first when a session is already streaming; only the control phase calls this */
        uint8_t h[9];
        if (cd_read_all(fd, h, 9, timeout_ms) != 0) return -1;
        uint32_t len = cd_get32(h);
        if (len < 5 || len > CD_MAX_FRAME) return -1;
        uint32_t body = len - 5;
        if (h[4] == CD_OP_RESP && cd_get32(h + 5) == id) {
            if (body < 4 || body > CD_MAX_CTL) return -1;
            uint8_t st[4];
            if (cd_read_all(fd, st, 4, timeout_ms) != 0) return -1;
            uint32_t extra = body - 4;
            if (resp && extra <= cap) { if (extra && cd_read_all(fd, resp, extra, timeout_ms) != 0) return -1; if (resp_n) *resp_n = extra; }
            else { uint8_t skip[256]; uint32_t left = extra; while (left) { uint32_t c = left < sizeof skip ? left : (uint32_t)sizeof skip; if (cd_read_all(fd, skip, c, timeout_ms) != 0) return -1; left -= c; } if (resp_n) *resp_n = 0; }
            return (int32_t)cd_get32(st);
        }
        uint8_t skip[512];   /* not ours: drop it */
        while (body) { uint32_t c = body < sizeof skip ? body : (uint32_t)sizeof skip; if (cd_read_all(fd, skip, c, timeout_ms) != 0) return -1; body -= c; }
    }
}

static inline int cd_api_level(void) {
    char v[96];
    v[0] = 0;
    int n = 0;
    if (__system_property_get("ro.build.version.sdk", v) > 0) for (const char *p = v; *p >= '0' && *p <= '9'; p++) n = n * 10 + (*p - '0');
    return n;
}

/* HELLO on a fresh connection; returns 0 when the host accepted it (status 0), otherwise its status (< 0) or -1.
 * *in_use / *limit tell how many codec instances the host runs. */
static inline int cd_hello(int fd, uint32_t *in_use, uint32_t *limit) {
    uint8_t p[6] = { 'C', 'D', 'C', '1', CD_PROTO_VERSION, (uint8_t)cd_api_level() }, r[16];
    uint32_t rn = 0;
    int st = cd_request(fd, CD_OP_HELLO, 1, p, sizeof p, r, sizeof r, &rn, 3000);
    if (st == 0 && rn >= 8) { if (in_use) *in_use = cd_get32(r); if (limit) *limit = cd_get32(r + 4); }
    return st;
}

#endif
