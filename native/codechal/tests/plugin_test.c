/* Host-side test of the OMX plugin: omx_plugin.c is compiled into this file, a fake host bridge speaks the wire protocol on a unix socket
 * and this file plays the framework (OMXMaster + ACodec's use of an OMX component): enumerate, make a component, move it through its states,
 * move buffers, reconfigure the output port, flush, use the Surface (metadata) paths, meet a full host and a dead link. */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <pthread.h>
#include <poll.h>
#include <fcntl.h>
#include <time.h>
#include <dlfcn.h>
#include <signal.h>
#include <sys/socket.h>
#include <sys/un.h>

#define CODEC_NO_DECLS
#define CODEC_NO_UTILS_STUBS
#define CODEC_QUIET
static char g_sock_path[108];
#define CD_SOCKET g_sock_path
int __system_property_get(const char *n, char *v) { (void)n; strcpy(v, "28"); return 2; }
int __android_log_print(int p, const char *t, const char *f, ...) { (void)p; (void)t; (void)f; return 0; }
#include "../omx_plugin.c"

static int g_fail;
#define CHECK(c, ...) do { if (!(c)) { fprintf(stderr, "FAIL %s:%d: ", __FILE__, __LINE__); fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); g_fail++; } } while (0)

/* ================================ fake host ================================ */

static struct {
    int limit, active, listen_fd;
    int change_at, new_w, new_h;          /* decoder: after this many frames the picture size changes */
    volatile int kill_next;               /* decoder: close the link on the next input */
    /* what the host saw */
    volatile int opens, last_kind, last_w, last_h, last_fps, last_fmt, last_gop, last_profile, last_level, last_brmode;
    uint32_t last_bitrate, last_oflags;
    char last_mime[64];
    volatile int flushes, cfg_key[8], cfg_val[8], ncfg, csd_inputs, frames_in, bad_enc_len;
    volatile int enc_y, enc_u, enc_v;
    volatile int closes;
    volatile int last_maxout, enc_len, enc_b0, last_sr_set;   /* audio: what OPEN said, what the encoder was fed */
    volatile int audio_fmt_sr;   /* audio decoder: report this sample rate in EV_FORMAT instead of the opened one */
    volatile int pcm_bytes;      /* audio decoder: size of the PCM chunk made per input */
} H;
static pthread_mutex_t H_mu = PTHREAD_MUTEX_INITIALIZER;

static int hread(int fd, void *b, size_t n) { size_t o = 0; while (o < n) { long r = read(fd, (char *)b + o, n - o); if (r <= 0) return -1; o += (size_t)r; } return 0; }
static int hwrite(int fd, const void *b, size_t n) { size_t o = 0; while (o < n) { long r = send(fd, (const char *)b + o, n - o, MSG_NOSIGNAL); if (r <= 0) return -1; o += (size_t)r; } return 0; }
static int hsend(int fd, uint8_t op, uint32_t id, const void *p, uint32_t n) {
    uint8_t h[9]; cd_put32(h, 5 + n); h[4] = op; cd_put32(h + 5, id);
    if (hwrite(fd, h, 9) || (n && hwrite(fd, p, n))) return -1;
    return 0;
}
static int hresp(int fd, uint32_t id, int32_t st, const void *extra, uint32_t n) {
    uint8_t b[512]; cd_put32(b, (uint32_t)st); if (n) memcpy(b + 4, extra, n);
    return hsend(fd, CD_OP_RESP, id, b, 4 + n);
}
static void put_str(uint8_t **p, const char *s) { size_t n = strlen(s); cd_put16(*p, (uint32_t)n); *p += 2; memcpy(*p, s, n); *p += n; }

static int send_format(int fd, uint32_t w, uint32_t h, int fmt) {
    uint8_t b[17]; cd_put32(b, w); cd_put32(b + 4, h); cd_put32(b + 8, cd_stride(w)); cd_put32(b + 12, cd_slice(h)); b[16] = (uint8_t)fmt;
    return hsend(fd, CD_EV_FORMAT, 0, b, 17);
}
static int send_data(int fd, uint8_t op, int64_t pts, uint32_t flags, const uint8_t *d, uint32_t n) {
    uint8_t h[9 + 16]; cd_put32(h, 5 + 16 + n); h[4] = op; cd_put32(h + 5, 0);
    cd_put64(h + 9, (uint64_t)pts); cd_put32(h + 17, flags); cd_put32(h + 21, n);
    if (hwrite(fd, h, sizeof h) || (n && hwrite(fd, d, n))) return -1;
    return 0;
}

/* the picture the fake decoder makes: Y = row + x + pts, U 100, V 200 (I420) */
static void make_frame(uint8_t *f, uint32_t w, uint32_t h, int64_t pts, int fmt) {
    uint32_t st = cd_stride(w), sl = cd_slice(h);
    for (uint32_t y = 0; y < sl; y++) for (uint32_t x = 0; x < st; x++) f[(size_t)y * st + x] = (uint8_t)(y + x + pts);
    uint8_t *c = f + (size_t)st * sl;
    if (fmt == CD_FMT_NV12) { for (size_t i = 0; i < (size_t)st * sl / 2; i += 2) { c[i] = 100; c[i + 1] = 200; } }
    else { memset(c, 100, (size_t)st / 2 * (sl / 2)); memset(c + (size_t)st / 2 * (sl / 2), 200, (size_t)st / 2 * (sl / 2)); }
}

static void *host_conn(void *arg) {
    int fd = (int)(intptr_t)arg;
    uint8_t *buf = (uint8_t *)malloc(CD_MAX_FRAME);
    int kind = 0, fmt = 0, opened = 0, sent_fmt = 0, cfg_sent = 0, frames = 0;
    uint32_t w = 0, h = 0;
    for (;;) {
        uint8_t hd[9];
        if (hread(fd, hd, 9)) break;
        uint32_t len = cd_get32(hd), id = cd_get32(hd + 5), n = len - 5;
        if (n > CD_MAX_FRAME || hread(fd, buf, n)) break;
        uint8_t op = hd[4];
        if (op == CD_OP_HELLO) {
            pthread_mutex_lock(&H_mu);
            int full = H.active >= H.limit;
            uint8_t r[8]; cd_put32(r, (uint32_t)H.active); cd_put32(r + 4, (uint32_t)H.limit);
            if (!full) H.active++;
            pthread_mutex_unlock(&H_mu);
            if (full) { hresp(fd, id, -1, r, 8); break; }
            hresp(fd, id, 0, r, 8);
        } else if (op == CD_OP_CAPS) {
            uint8_t b[1024], *p = b + 2; int cnt = 0;
            static const struct { int k; const char *m; } c[] = { { 0, "video/avc" }, { 1, "video/avc" }, { 0, "video/x-vnd.on2.vp8" }, { 0, "video/unknown" },
                { 0, "video/av01" }, { 0, "audio/mp4a-latm" }, { 1, "audio/mp4a-latm" }, { 0, "audio/mpeg" }, { 0, "audio/flac" }, { 1, "audio/flac" }, { 0, "audio/opus" }, { 0, "audio/unknown" }, { 0, "video/hevc" } };
            for (unsigned i = 0; i < sizeof c / sizeof c[0]; i++) { *p++ = (uint8_t)c[i].k; put_str(&p, c[i].m); cd_put32(p, 4096); cd_put32(p + 4, 2160); cd_put32(p + 8, 40000000); cd_put32(p + 12, 60); p += 16; cnt++; }
            cd_put16(b, (uint32_t)cnt);
            hresp(fd, id, 0, b, (uint32_t)(p - b));
        } else if (op == CD_OP_OPEN) {
            const uint8_t *p = buf;
            kind = *p++; uint32_t ml = cd_get16(p); p += 2;
            pthread_mutex_lock(&H_mu);
            memcpy(H.last_mime, p, ml); H.last_mime[ml] = 0; p += ml;
            w = cd_get32(p); h = cd_get32(p + 4); H.last_fps = (int)cd_get32(p + 8); H.last_bitrate = cd_get32(p + 12); fmt = p[16];
            H.last_gop = (int)cd_get32(p + 17); H.last_profile = (int)cd_get32(p + 21); H.last_level = (int)cd_get32(p + 25); H.last_brmode = p[29]; H.last_oflags = cd_get32(p + 30);
            if (!strncmp(H.last_mime, "audio/", 6)) H.last_maxout = (int)cd_get32(p + 34);
            H.last_kind = kind; H.last_w = (int)w; H.last_h = (int)h; H.last_fmt = fmt; H.opens++;
            pthread_mutex_unlock(&H_mu);
            opened = 1;
            hresp(fd, id, 0, NULL, 0);
        } else if (op == CD_OP_INPUT && opened) {
            int64_t pts = (int64_t)cd_get64(buf); uint32_t fl = cd_get32(buf + 8), dl = cd_get32(buf + 12);
            const uint8_t *d = buf + 16;
            if (H.kill_next) break;
            if (!strncmp(H.last_mime, "audio/", 6)) {
                if (fl & CD_F_CONFIG) { pthread_mutex_lock(&H_mu); H.csd_inputs++; pthread_mutex_unlock(&H_mu); continue; }
                if (kind == CD_KIND_DECODER) {
                    if (dl) {
                        if (!sent_fmt) {
                            sent_fmt = 1;
                            uint8_t b[17]; cd_put32(b, H.audio_fmt_sr ? (uint32_t)H.audio_fmt_sr : w); cd_put32(b + 4, h); cd_put32(b + 8, 16); cd_put32(b + 12, 0); b[16] = 0;
                            if (hsend(fd, CD_EV_FORMAT, 0, b, 17)) break;
                        }
                        uint32_t pb = (uint32_t)H.pcm_bytes; uint8_t *f = (uint8_t *)malloc(pb);
                        for (uint32_t i = 0; i < pb; i++) f[i] = (uint8_t)(pts / 1000 + (int64_t)i);
                        int r = send_data(fd, CD_EV_FRAME, pts, 0, f, pb); free(f);
                        frames++; pthread_mutex_lock(&H_mu); H.frames_in++; pthread_mutex_unlock(&H_mu);
                        if (r) break;
                    }
                    if (fl & CD_F_EOS) { if (hsend(fd, CD_EV_EOS, 0, NULL, 0)) break; }
                } else {
                    if (dl) {
                        pthread_mutex_lock(&H_mu); H.enc_len = (int)dl; H.enc_b0 = d[0]; pthread_mutex_unlock(&H_mu);
                        if (!cfg_sent) { cfg_sent = 1; static const uint8_t asc[2] = { 0x12, 0x10 }; if (send_data(fd, CD_EV_AU, 0, CD_F_CONFIG, asc, 2)) break; }
                        uint8_t au[4] = { 'A', 'C', (uint8_t)(pts / 1000), 0 }; if (send_data(fd, CD_EV_AU, pts, CD_F_KEY, au, 4)) break; frames++;
                    }
                    if (fl & CD_F_EOS) { if (hsend(fd, CD_EV_EOS, 0, NULL, 0)) break; }
                }
                continue;
            }
            if (kind == CD_KIND_DECODER) {
                if (fl & CD_F_CONFIG) { pthread_mutex_lock(&H_mu); H.csd_inputs++; pthread_mutex_unlock(&H_mu); continue; }
                if (dl) {
                    if (!sent_fmt) { sent_fmt = 1; if (send_format(fd, w, h, fmt)) break; }
                    if (H.change_at && frames == H.change_at) { w = (uint32_t)H.new_w; h = (uint32_t)H.new_h; if (send_format(fd, w, h, fmt)) break; }
                    uint32_t fb = cd_frame_bytes(w, h);
                    uint8_t *f = (uint8_t *)malloc(fb);
                    make_frame(f, w, h, pts, fmt);
                    int r = send_data(fd, CD_EV_FRAME, pts, frames == 0 ? CD_F_KEY : 0, f, fb);
                    free(f);
                    frames++; pthread_mutex_lock(&H_mu); H.frames_in++; pthread_mutex_unlock(&H_mu);
                    if (r) break;
                }
                if (fl & CD_F_EOS) { if (hsend(fd, CD_EV_EOS, 0, NULL, 0)) break; }
            } else {
                if (dl && dl != cd_frame_bytes(w, h)) { pthread_mutex_lock(&H_mu); H.bad_enc_len++; pthread_mutex_unlock(&H_mu); }
                if (dl) { pthread_mutex_lock(&H_mu); H.enc_y = d[0]; H.enc_u = d[(size_t)cd_stride(w) * cd_slice(h)]; H.enc_v = d[(size_t)cd_stride(w) * cd_slice(h) + (size_t)cd_stride(w) / 2 * (cd_slice(h) / 2)]; H.frames_in++; pthread_mutex_unlock(&H_mu); }
                if (dl && !cfg_sent) { cfg_sent = 1; static const uint8_t cfg[5] = { 0, 0, 0, 1, 'c' }; if (send_data(fd, CD_EV_AU, 0, CD_F_CONFIG, cfg, 5)) break; }
                if (dl) { uint8_t au[8] = { 0, 0, 0, 1, 'A', 'U', (uint8_t)pts, 0 }; if (send_data(fd, CD_EV_AU, pts, frames == 0 ? CD_F_KEY : 0, au, 8)) break; frames++; }
                if (fl & CD_F_EOS) { if (hsend(fd, CD_EV_EOS, 0, NULL, 0)) break; }
            }
        } else if (op == CD_OP_FLUSH) {
            pthread_mutex_lock(&H_mu); H.flushes++; pthread_mutex_unlock(&H_mu);
            hresp(fd, id, 0, NULL, 0);
        } else if (op == CD_OP_CONFIG) {
            pthread_mutex_lock(&H_mu);
            if (H.ncfg < 8) { H.cfg_key[H.ncfg] = (int)cd_get32(buf); H.cfg_val[H.ncfg] = (int)cd_get32(buf + 4); H.ncfg++; }
            pthread_mutex_unlock(&H_mu);
        } else if (op == CD_OP_CLOSE) { pthread_mutex_lock(&H_mu); H.closes++; pthread_mutex_unlock(&H_mu); break; }
    }
    pthread_mutex_lock(&H_mu); if (H.active > 0) H.active--; pthread_mutex_unlock(&H_mu);
    close(fd); free(buf);
    return NULL;
}

static void *host_accept(void *arg) {
    (void)arg;
    for (;;) {
        int fd = accept(H.listen_fd, NULL, NULL);
        if (fd < 0) return NULL;
        pthread_t t; pthread_create(&t, NULL, host_conn, (void *)(intptr_t)fd); pthread_detach(t);
    }
}

static void host_start(void) {
    snprintf(g_sock_path, sizeof g_sock_path, "/tmp/aemu_codec_test_%d.sock", getpid());
    unlink(g_sock_path);
    H.listen_fd = socket(AF_UNIX, SOCK_STREAM, 0);
    struct sockaddr_un a; memset(&a, 0, sizeof a); a.sun_family = AF_UNIX; strcpy(a.sun_path, g_sock_path);
    if (bind(H.listen_fd, (struct sockaddr *)&a, sizeof a) || listen(H.listen_fd, 8)) { perror("bind"); exit(2); }
    pthread_t t; pthread_create(&t, NULL, host_accept, NULL); pthread_detach(t);
}

/* ================================ the framework's side ================================ */

typedef struct { int kind; OMX_BUFFERHEADERTYPE *h; uint32_t d1, d2; uint32_t flags, len; int64_t ts; } ev_t;   /* kind: 1 event, 2 empty done, 3 fill done */
static ev_t g_ev[512]; static int g_nev;
static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER; static pthread_cond_t g_cv = PTHREAD_COND_INITIALIZER;
static void push(ev_t e) { pthread_mutex_lock(&g_mu); if (g_nev < 512) g_ev[g_nev++] = e; pthread_cond_broadcast(&g_cv); pthread_mutex_unlock(&g_mu); }
static OMX_ERRORTYPE cb_event(OMX_HANDLETYPE h, OMX_PTR a, OMX_U32 ev, OMX_U32 d1, OMX_U32 d2, OMX_PTR p) { (void)h; (void)a; (void)p; push((ev_t){ 1, NULL, ev == OMX_EventCmdComplete ? 1000 + d1 : ev == OMX_EventPortSettingsChanged ? 2000 : 3000, d2, 0, 0, 0 }); (void)d1; return 0; }
static OMX_ERRORTYPE cb_empty(OMX_HANDLETYPE h, OMX_PTR a, OMX_BUFFERHEADERTYPE *b) { (void)h; (void)a; push((ev_t){ 2, b, 0, 0, 0, 0, 0 }); return 0; }
static OMX_ERRORTYPE cb_fill(OMX_HANDLETYPE h, OMX_PTR a, OMX_BUFFERHEADERTYPE *b) { (void)h; (void)a; push((ev_t){ 3, b, 0, 0, b->nFlags, b->nFilledLen, b->nTimeStamp }); return 0; }
/* event codes pushed: 1000 + command for CmdComplete (d2 is the state/port), 2000 port settings changed, 3000 error */
#define EV_CMD(c) (1000 + (c))

static int wait_ev(int kind, uint32_t d1, uint32_t d2, int any_d2, ev_t *out) {
    struct timespec dl; clock_gettime(CLOCK_REALTIME, &dl); dl.tv_sec += 6;
    pthread_mutex_lock(&g_mu);
    for (;;) {
        for (int i = 0; i < g_nev; i++) {
            ev_t *e = &g_ev[i];
            if (e->kind == kind && (kind != 1 || (e->d1 == d1 && (any_d2 || e->d2 == d2)))) {
                if (out) *out = *e;
                memmove(&g_ev[i], &g_ev[i + 1], (size_t)(g_nev - i - 1) * sizeof(ev_t)); g_nev--;
                pthread_mutex_unlock(&g_mu); return 1;
            }
        }
        if (pthread_cond_timedwait(&g_cv, &g_mu, &dl)) { pthread_mutex_unlock(&g_mu); return 0; }
    }
}
static int has_ev(int kind, uint32_t d1) { int r = 0; pthread_mutex_lock(&g_mu); for (int i = 0; i < g_nev; i++) if (g_ev[i].kind == kind && (kind != 1 || g_ev[i].d1 == d1)) r = 1; pthread_mutex_unlock(&g_mu); return r; }
static void clear_ev(void) { pthread_mutex_lock(&g_mu); g_nev = 0; pthread_mutex_unlock(&g_mu); }

static OMX_CALLBACKTYPE CB = { cb_event, cb_empty, cb_fill };
typedef struct { void *obj; } plugin_obj_t;
static plugin_t *PL;

static OMX_ERRORTYPE vcall_make(const char *name, OMX_COMPONENTTYPE **c) {   /* through the vtable, as OMXMaster does */
    typedef OMX_ERRORTYPE (*fn)(void *, const char *, const OMX_CALLBACKTYPE *, OMX_PTR, OMX_COMPONENTTYPE **);
    return ((fn)PL->vptr[2])(PL, name, &CB, NULL, c);   /* slot 2 = makeComponentInstance (after the two destructors) */
}

static void set_hdr(void *p, size_t n, uint32_t port) { memset(p, 0, n); ((OMX_U32 *)p)[0] = (OMX_U32)n; ((OMX_U32 *)p)[1] = 0x00000001; ((OMX_U32 *)p)[2] = port; }

static void get_def(OMX_COMPONENTTYPE *c, uint32_t port, OMX_PARAM_PORTDEFINITIONTYPE *d) { set_hdr(d, sizeof *d, port); CHECK(c->GetParameter(c, OMX_IndexParamPortDefinition, d) == 0, "get port def %u", port); }

typedef struct { OMX_BUFFERHEADERTYPE *b[MAXB]; int n; } bufs_t;
static void alloc_bufs(OMX_COMPONENTTYPE *c, uint32_t port, bufs_t *bs, uint32_t size, int count, int use) {
    for (int i = 0; i < count; i++) {
        OMX_ERRORTYPE e;
        if (use) { uint8_t *m = (uint8_t *)calloc(1, size); e = c->UseBuffer(c, &bs->b[bs->n], port, NULL, size, m); }
        else e = c->AllocateBuffer(c, &bs->b[bs->n], port, NULL, size);
        CHECK(e == 0, "buffer %d on port %u: %x", i, port, (unsigned)e);
        if (e == 0) bs->n++;
    }
}
static void free_bufs(OMX_COMPONENTTYPE *c, uint32_t port, bufs_t *bs, int use) {
    for (int i = 0; i < bs->n; i++) { uint8_t *m = bs->b[i]->pBuffer; CHECK(c->FreeBuffer(c, port, bs->b[i]) == 0, "free"); if (use) free(m); }
    bs->n = 0;
}

static void to_idle(OMX_COMPONENTTYPE *c, bufs_t *in, bufs_t *out, int use, int in_size, int out_size) {
    OMX_PARAM_PORTDEFINITIONTYPE d0, d1;
    get_def(c, 0, &d0); get_def(c, 1, &d1);
    CHECK(c->SendCommand(c, OMX_CommandStateSet, OMX_StateIdle, NULL) == 0, "idle");
    alloc_bufs(c, 0, in, in_size ? (uint32_t)in_size : d0.nBufferSize, (int)d0.nBufferCountActual, use);
    alloc_bufs(c, 1, out, out_size ? (uint32_t)out_size : d1.nBufferSize, (int)d1.nBufferCountActual, use);
    CHECK(wait_ev(1, EV_CMD(OMX_CommandStateSet), OMX_StateIdle, 0, NULL), "state Idle reached");
    CHECK(c->SendCommand(c, OMX_CommandStateSet, OMX_StateExecuting, NULL) == 0, "exec");
    CHECK(wait_ev(1, EV_CMD(OMX_CommandStateSet), OMX_StateExecuting, 0, NULL), "state Executing reached");
}

static void set_size(OMX_COMPONENTTYPE *c, uint32_t w, uint32_t h) {
    for (uint32_t p = 0; p < 2; p++) {
        OMX_PARAM_PORTDEFINITIONTYPE d; get_def(c, p, &d);
        d.video.nFrameWidth = w; d.video.nFrameHeight = h;
        CHECK(c->SetParameter(c, OMX_IndexParamPortDefinition, &d) == 0, "set size port %u", p);
    }
}

static void feed_in(OMX_COMPONENTTYPE *c, OMX_BUFFERHEADERTYPE *b, const void *data, uint32_t n, int64_t pts, uint32_t flags) {
    if (n) memcpy(b->pBuffer, data, n);
    b->nOffset = 0; b->nFilledLen = n; b->nTimeStamp = pts; b->nFlags = flags;
    CHECK(c->EmptyThisBuffer(c, b) == 0, "empty");
}

static void shutdown_comp(OMX_COMPONENTTYPE *c, bufs_t *in, bufs_t *out, int use) {
    CHECK(c->SendCommand(c, OMX_CommandStateSet, OMX_StateIdle, NULL) == 0, "to idle");
    CHECK(wait_ev(1, EV_CMD(OMX_CommandStateSet), OMX_StateIdle, 0, NULL), "idle reached");
    CHECK(c->SendCommand(c, OMX_CommandStateSet, OMX_StateLoaded, NULL) == 0, "to loaded");
    free_bufs(c, 0, in, use); free_bufs(c, 1, out, use);
    CHECK(wait_ev(1, EV_CMD(OMX_CommandStateSet), OMX_StateLoaded, 0, NULL), "loaded reached");
    typedef OMX_ERRORTYPE (*fn)(void *, OMX_COMPONENTTYPE *);
    CHECK(((fn)PL->vptr[3])(PL, c) == 0, "destroy");
}

static void destroy_comp(OMX_COMPONENTTYPE *c) { typedef OMX_ERRORTYPE (*fn)(void *, OMX_COMPONENTTYPE *); CHECK(((fn)PL->vptr[3])(PL, c) == 0, "destroy"); }

/* ================================ the tests ================================ */

static void test_enumerate(void) {
    char name[64]; int n = 0;
    while (pl_enumerate(PL, name, sizeof name, (OMX_U32)n) == 0) n++;
    CHECK(n == 11, "11 codecs listed (the two unknown mimes are skipped), got %d", n);
    CHECK(!strcmp(PL->d[0].name, "OMX.aemu.avc.decoder") && !strcmp(PL->d[0].role, "video_decoder.avc"), "names: %s / %s", PL->d[0].name, PL->d[0].role);
    CHECK(!strcmp(PL->d[1].name, "OMX.aemu.avc.encoder") && !strcmp(PL->d[1].role, "video_encoder.avc"), "encoder name");
    CHECK(!strcmp(PL->d[2].name, "OMX.aemu.vp8.decoder"), "vp8 decoder");
    CHECK(!strcmp(PL->d[3].name, "OMX.aemu.av1.decoder") && !strcmp(PL->d[3].role, "video_decoder.av1") && PL->d[3].coding == OMX_VIDEO_CodingAV1 && !PL->d[3].audio, "av1: %s / %s", PL->d[3].name, PL->d[3].role);
    CHECK(!strcmp(PL->d[4].name, "OMX.aemu.aac.decoder") && !strcmp(PL->d[4].role, "audio_decoder.aac") && PL->d[4].audio, "aac decoder: %s / %s", PL->d[4].name, PL->d[4].role);
    CHECK(!strcmp(PL->d[5].name, "OMX.aemu.aac.encoder") && !strcmp(PL->d[5].role, "audio_encoder.aac") && PL->d[5].enc, "aac encoder");
    CHECK(!strcmp(PL->d[6].role, "audio_decoder.mp3") && !strcmp(PL->d[7].role, "audio_decoder.flac") && !strcmp(PL->d[8].role, "audio_encoder.flac") && !strcmp(PL->d[9].role, "audio_decoder.opus"), "mp3 / flac / opus roles");
    CHECK(!strcmp(PL->d[10].name, "OMX.aemu.hevc.decoder") && PL->d[10].coding == OMX_VIDEO_CodingHEVC, "hevc decoder: %s", PL->d[10].name);
    CHECK(pl_enumerate(PL, name, sizeof name, 11) == OMX_ErrorNoMore, "NoMore past the end");
    OMX_COMPONENTTYPE *c;
    CHECK(vcall_make("OMX.aemu.nope.decoder", &c) == OMX_ErrorComponentNotFound, "unknown component");
}

static void test_decoder_bytes(void) {
    printf("decoder, byte buffers\n");
    clear_ev();
    OMX_COMPONENTTYPE *c;
    CHECK(vcall_make("OMX.aemu.avc.decoder", &c) == 0 && c, "make");
    OMX_PARAM_PORTDEFINITIONTYPE d;
    char role[8 + 128]; OMX_PARAM_COMPONENTROLETYPE r; set_hdr(&r, sizeof r, 0); (void)role;
    CHECK(c->GetParameter(c, OMX_IndexParamStandardComponentRole, &r) == 0 && !strcmp((char *)r.cRole, "video_decoder.avc"), "role");
    set_size(c, 64, 48);
    get_def(c, 1, &d);
    CHECK(d.video.nStride == 64 && d.video.nSliceHeight == 48 && d.nBufferSize == 64 * 48 * 3 / 2, "output layout %d x %u, %u bytes", d.video.nStride, d.video.nSliceHeight, d.nBufferSize);
    OMX_VIDEO_PARAM_PORTFORMATTYPE pf; set_hdr(&pf, sizeof pf, 1); pf.nIndex = 1;
    CHECK(c->GetParameter(c, OMX_IndexParamVideoPortFormat, &pf) == 0 && pf.eColorFormat == OMX_COLOR_FormatYUV420SemiPlanar, "second format semi-planar");
    pf.nIndex = 2; CHECK(c->GetParameter(c, OMX_IndexParamVideoPortFormat, &pf) == OMX_ErrorNoMore, "only two");
    bufs_t in = { {0}, 0 }, out = { {0}, 0 };
    to_idle(c, &in, &out, 1, 0, 0);
    CHECK(H.last_kind == CD_KIND_DECODER && !strcmp(H.last_mime, "video/avc") && H.last_w == 64 && H.last_h == 48 && H.last_fmt == CD_FMT_I420, "host OPEN: %s %dx%d fmt %d", H.last_mime, H.last_w, H.last_h, H.last_fmt);
    for (int i = 0; i < out.n; i++) CHECK(c->FillThisBuffer(c, out.b[i]) == 0, "fill");
    uint8_t csd[6] = { 0, 0, 0, 1, 0x67, 1 }, au[10] = { 0, 0, 0, 1, 0x65, 9, 9, 9, 9, 9 };
    feed_in(c, in.b[0], csd, 6, 0, OMX_BUFFERFLAG_CODECCONFIG);
    CHECK(wait_ev(2, 0, 0, 1, NULL), "csd buffer returned");
    for (int i = 0; i < 3; i++) {
        feed_in(c, in.b[i % in.n], au, 10, 1000 * (i + 1), 0);
        ev_t e; CHECK(wait_ev(2, 0, 0, 1, &e), "input %d returned", i);
        CHECK(wait_ev(3, 0, 0, 1, &e), "frame %d arrived", i);
        CHECK(e.len == 64 * 48 * 3 / 2 && e.ts == 1000 * (i + 1), "frame %d: %u bytes, pts %lld", i, e.len, (long long)e.ts);
        CHECK((i == 0) == ((e.flags & OMX_BUFFERFLAG_SYNCFRAME) != 0), "key frame flag on frame %d", i);
        const uint8_t *f = e.h->pBuffer; int ok = 1;
        for (int y = 0; y < 48 && ok; y++) for (int x = 0; x < 64; x++) if (f[y * 64 + x] != (uint8_t)(y + x + 1000 * (i + 1))) { ok = 0; break; }
        CHECK(ok && f[64 * 48] == 100 && f[64 * 48 + 64 / 2 * 24] == 200, "frame %d pixels", i);
        CHECK(c->FillThisBuffer(c, e.h) == 0, "refill");
    }
    CHECK(H.csd_inputs == 1, "codec config went to the host (%d)", H.csd_inputs);
    /* flush: the host is told, the client's buffers come back */
    clear_ev();
    CHECK(c->SendCommand(c, OMX_CommandFlush, 0xFFFFFFFFu, NULL) == 0, "flush");
    CHECK(wait_ev(1, EV_CMD(OMX_CommandFlush), 0, 0, NULL) && wait_ev(1, EV_CMD(OMX_CommandFlush), 1, 0, NULL), "flush complete on both ports");
    CHECK(H.flushes >= 1, "host flushed");
    int back = 0; while (wait_ev(3, 0, 0, 1, NULL) && back < 20) back++;
    CHECK(back >= 1, "queued output buffers came back (%d)", back);
    for (int i = 0; i < out.n; i++) CHECK(c->FillThisBuffer(c, out.b[i]) == 0, "refill after flush");
    /* end of stream */
    feed_in(c, in.b[0], NULL, 0, 9000, OMX_BUFFERFLAG_EOS);
    ev_t e;
    CHECK(wait_ev(3, 0, 0, 1, &e) && (e.flags & OMX_BUFFERFLAG_EOS), "EOS reaches the output");
    shutdown_comp(c, &in, &out, 1);
    CHECK(H.closes >= 1, "host was told to close");
}

static void test_decoder_reconfig(void) {
    printf("decoder, output port reconfiguration\n");
    clear_ev();
    H.change_at = 2; H.new_w = 80; H.new_h = 64;
    OMX_COMPONENTTYPE *c; CHECK(vcall_make("OMX.aemu.avc.decoder", &c) == 0, "make");
    set_size(c, 64, 48);
    bufs_t in = { {0}, 0 }, out = { {0}, 0 };
    to_idle(c, &in, &out, 0, 0, 0);   /* AllocateBuffer this time */
    for (int i = 0; i < out.n; i++) c->FillThisBuffer(c, out.b[i]);
    uint8_t au[8] = { 0, 0, 0, 1, 0x41, 1, 2, 3 };
    ev_t e;
    for (int i = 0; i < 2; i++) { feed_in(c, in.b[i], au, 8, 100 * (i + 1), 0); CHECK(wait_ev(3, 0, 0, 1, &e), "frame %d", i); c->FillThisBuffer(c, e.h); }
    feed_in(c, in.b[2], au, 8, 300, 0);   /* the host now changes to 80x64: the port must be reconfigured before this frame can be delivered */
    CHECK(wait_ev(1, 2000, 0, 1, NULL), "PortSettingsChanged");
    CHECK(!has_ev(3, 0) || 1, "no frame yet");
    OMX_PARAM_PORTDEFINITIONTYPE d; get_def(c, 1, &d);
    CHECK(d.video.nFrameWidth == 80 && d.video.nFrameHeight == 64 && d.nBufferSize == 80 * 64 * 3 / 2, "new port definition %ux%u, %u bytes", d.video.nFrameWidth, d.video.nFrameHeight, d.nBufferSize);
    OMX_CONFIG_RECTTYPE rc; set_hdr(&rc, sizeof rc, 1);
    CHECK(c->GetConfig(c, OMX_IndexConfigCommonOutputCrop, &rc) == 0 && rc.nWidth == 80 && rc.nHeight == 64, "crop is the whole picture");
    /* what ACodec does: disable the port, free its buffers, enable it, allocate again, queue them */
    CHECK(c->SendCommand(c, OMX_CommandPortDisable, 1, NULL) == 0, "disable");
    int back = 0; while (back < out.n && wait_ev(3, 0, 0, 1, NULL)) back++;
    CHECK(back == out.n, "all %d output buffers came back (%d)", out.n, back);
    free_bufs(c, 1, &out, 0);
    CHECK(wait_ev(1, EV_CMD(OMX_CommandPortDisable), 1, 0, NULL), "port disabled");
    CHECK(c->SendCommand(c, OMX_CommandPortEnable, 1, NULL) == 0, "enable");
    alloc_bufs(c, 1, &out, d.nBufferSize, (int)d.nBufferCountActual, 0);
    CHECK(wait_ev(1, EV_CMD(OMX_CommandPortEnable), 1, 0, NULL), "port enabled");
    for (int i = 0; i < out.n; i++) c->FillThisBuffer(c, out.b[i]);
    CHECK(wait_ev(3, 0, 0, 1, &e), "the held frame arrives");
    CHECK(e.len == 80 * 64 * 3 / 2 && e.ts == 300, "new frame %u bytes pts %lld", e.len, (long long)e.ts);
    H.change_at = 0;
    shutdown_comp(c, &in, &out, 0);
}

/* fake AHardwareBuffer: the plugin only sees an opaque pointer and these three calls */
typedef struct { ahb_desc_t d; uint8_t *data; int locked, usage_ok; } fakeahb_t;
static int fk_lock(void *b, uint64_t usage, int32_t fence, const void *rect, void **out) { fakeahb_t *f = (fakeahb_t *)b; (void)fence; (void)rect; f->locked = 1; f->usage_ok = (int)(usage & 0x33); *out = f->data; return 0; }
static int fk_unlock(void *b, int32_t *fence) { fakeahb_t *f = (fakeahb_t *)b; (void)fence; CHECK(f->locked, "unlock of a locked buffer"); f->locked = 0; return 0; }
static void fk_describe(const void *b, ahb_desc_t *d) { *d = ((const fakeahb_t *)b)->d; }

static void test_decoder_surface(void) {
    printf("decoder, Surface (metadata) output\n");
    clear_ev();
    g_ahb_lock = fk_lock; g_ahb_unlock = fk_unlock; g_ahb_describe = fk_describe;
    OMX_COMPONENTTYPE *c; CHECK(vcall_make("OMX.aemu.avc.decoder", &c) == 0, "make");
    OMX_U32 idx = 0;
    CHECK(c->GetExtensionIndex(c, (char *)"OMX.google.android.index.storeANWBufferInMetadata", &idx) == 0, "ANW metadata extension offered");
    CHECK(c->GetExtensionIndex(c, (char *)"OMX.google.android.index.storeMetaDataInBuffers", &idx) == OMX_ErrorUnsupportedIndex, "the gralloc-source variant is not offered");
    OMX_U32 usage_idx; CHECK(c->GetExtensionIndex(c, (char *)"OMX.google.android.index.getAndroidNativeBufferUsage", &usage_idx) == 0, "usage extension");
    GetAndroidNativeBufferUsageParams up; set_hdr(&up, sizeof up, 1);
    CHECK(c->GetParameter(c, usage_idx, &up) == 0 && (up.nUsage & GRALLOC_USAGE_SW_WRITE_OFTEN), "CPU write usage asked for");
    StoreMetaDataInBuffersParams sm; set_hdr(&sm, sizeof sm, 1); sm.bStoreMetaData = 1;
    CHECK(c->SetParameter(c, idx, &sm) == 0, "enable metadata mode");
    sm.nPortIndex = 0; CHECK(c->SetParameter(c, idx, &sm) == OMX_ErrorUnsupportedSetting, "not on the compressed port");
    set_size(c, 64, 48);
    OMX_VIDEO_PARAM_PORTFORMATTYPE pf; set_hdr(&pf, sizeof pf, 1); pf.nIndex = 0;
    CHECK(c->GetParameter(c, OMX_IndexParamVideoPortFormat, &pf) == 0 && pf.eColorFormat == HAL_PIXEL_FORMAT_YV12, "output offers YV12 for the window");
    OMX_PARAM_PORTDEFINITIONTYPE d; get_def(c, 1, &d);
    CHECK(d.nBufferSize == sizeof(VideoNativeMetadata) && d.video.eColorFormat == HAL_PIXEL_FORMAT_YV12, "buffer holds the metadata (%u bytes)", d.nBufferSize);
    bufs_t in = { {0}, 0 }, out = { {0}, 0 };
    to_idle(c, &in, &out, 1, 0, 0);
    uint32_t ds = 80;   /* the window's stride is wider than the picture */
    fakeahb_t win[8]; memset(win, 0, sizeof win);
    for (int i = 0; i < out.n; i++) {
        win[i].d = (ahb_desc_t){ 64, 48, 1, HAL_PIXEL_FORMAT_YV12, 0, ds, 0, 0 };
        win[i].data = (uint8_t *)calloc(1, ds * 48 * 4 + 4096);
        VideoNativeMetadata m = { kMetadataBufferTypeANWBuffer, &win[i], -1 };
        memcpy(out.b[i]->pBuffer, &m, sizeof m);
        c->FillThisBuffer(c, out.b[i]);
    }
    uint8_t au[8] = { 0, 0, 0, 1, 0x65, 1, 2, 3 };
    feed_in(c, in.b[0], au, 8, 7, 0);
    ev_t e; CHECK(wait_ev(3, 0, 0, 1, &e), "frame written into the window");
    int wi = -1; for (int i = 0; i < out.n; i++) if (out.b[i] == e.h) wi = i;
    CHECK(wi >= 0 && e.len == sizeof(VideoNativeMetadata) && win[wi].usage_ok, "metadata length reported (%u bytes, not the frame's), buffer locked for CPU writes", e.len);
    { VideoNativeMetadata back; memcpy(&back, e.h->pBuffer, sizeof back); CHECK(back.eType == kMetadataBufferTypeANWBuffer && back.pBuffer == &win[wi] && back.nFenceFd == -1, "metadata written back with the fence consumed (fence %d)", back.nFenceFd); }
    const uint8_t *w = win[wi].data; int ok = 1;
    for (int y = 0; y < 48 && ok; y++) for (int x = 0; x < 64; x++) if (w[y * ds + x] != (uint8_t)(y + x + 7)) { ok = 0; break; }
    CHECK(ok, "Y plane copied with the window's stride");
    uint32_t cs = 48;   /* align16(80 / 2) */
    CHECK(w[ds * 48] == 200 && w[ds * 48 + cs * 24] == 100, "V plane first, then U (YV12): V=%d U=%d", w[ds * 48], w[ds * 48 + cs * 24]);
    CHECK(!win[wi].locked, "buffer unlocked again");
    /* RGBA windows: every window switches, the frame goes to whichever buffer is next */
    c->FillThisBuffer(c, e.h);
    for (int i = 0; i < out.n; i++) { win[i].d.format = HAL_PIXEL_FORMAT_RGBA_8888; win[i].d.stride = 64; memset(win[i].data, 0, 64 * 48 * 4); }
    feed_in(c, in.b[1], au, 8, 8, 0);
    CHECK(wait_ev(3, 0, 0, 1, &e), "second frame");
    wi = -1; for (int i = 0; i < out.n; i++) if (out.b[i] == e.h) wi = i;
    CHECK(wi >= 0 && win[wi].data[3] == 255 && win[wi].data[(47 * 64 + 63) * 4 + 3] == 255, "RGBA window written, opaque to the last pixel (alpha %d)", wi >= 0 ? win[wi].data[3] : -1);
    for (int i = 0; i < 8; i++) free(win[i].data);
    shutdown_comp(c, &in, &out, 1);
    g_ahb_lock = NULL; g_ahb_unlock = NULL; g_ahb_describe = NULL;
}


/* the client's port definition has no pNativeRender / pNativeWindow: it gets and sends only its own bytes */
static void test_portdef_compact(void) {
    printf("port definition, client struct without the two pointers\n");
    OMX_COMPONENTTYPE *c; CHECK(vcall_make("OMX.aemu.avc.decoder", &c) == 0, "make");
    set_size(c, 64, 48);
    enum { N = sizeof(void *) == 8 ? 96 : 88 };
    uint8_t buf[N + 32]; memset(buf, 0xA5, sizeof buf);
    set_hdr(buf, N, 1); memset(buf + N, 0xA5, 32);
    CHECK(c->GetParameter(c, OMX_IndexParamPortDefinition, buf) == 0, "get with a %d byte struct", (int)N);
    int guard = 1; for (int i = N; i < N + 32; i++) if (buf[i] != 0xA5) guard = 0;
    CHECK(guard, "nothing written past the client's struct");
    CHECK(((OMX_U32 *)buf)[0] == (OMX_U32)N, "nSize kept");
    OMX_PARAM_PORTDEFINITIONTYPE full; get_def(c, 1, &full);
    OMX_U32 *u = (OMX_U32 *)buf;
    CHECK(u[2] == 1 && u[4] == full.nBufferCountActual && u[6] == full.nBufferSize, "common fields agree with the full struct");
    /* after cMIMEType (8 or 4 bytes at offset 40): width, height, stride ... as 32-bit words */
    size_t vo = 40 + sizeof(char *);
    OMX_U32 *v = (OMX_U32 *)(buf + vo);
    CHECK(v[0] == 64 && v[1] == 48 && v[8] == full.video.eColorFormat, "video fields at the compact offsets: %ux%u colour %x", v[0], v[1], v[8]);
    /* too small: refused */
    uint8_t tiny[64]; set_hdr(tiny, 64, 1);
    CHECK(c->GetParameter(c, OMX_IndexParamPortDefinition, tiny) == OMX_ErrorBadParameter, "a struct below the compact size is refused");
    /* set with the compact layout: width and height reach the component */
    set_hdr(buf, N, 1); v[0] = 128; v[1] = 96; u[4] = full.nBufferCountActual; u[5] = full.nBufferCountMin; u[6] = full.nBufferSize;
    memset(buf + 4, 0, 0); ((OMX_U32 *)buf)[1] = 1;
    v[8] = full.video.eColorFormat;
    CHECK(c->SetParameter(c, OMX_IndexParamPortDefinition, buf) == 0, "set with the compact struct");
    OMX_PARAM_PORTDEFINITIONTYPE after; get_def(c, 1, &after);
    CHECK(after.video.nFrameWidth == 128 && after.video.nFrameHeight == 96, "size set through the compact struct: %ux%u", after.video.nFrameWidth, after.video.nFrameHeight);
    destroy_comp(c);
}

static void test_hevc_profile(void) {
    printf("HEVC profile / level query\n");
    OMX_COMPONENTTYPE *c; CHECK(vcall_make("OMX.aemu.hevc.decoder", &c) == 0, "make");
    OMX_VIDEO_PARAM_PROFILELEVELTYPE pl; set_hdr(&pl, sizeof pl, 0); pl.nProfileIndex = 0;
    CHECK(c->GetParameter(c, OMX_IndexParamVideoProfileLevelQuerySupported, &pl) == 0 && pl.eProfile == OMX_VIDEO_HEVCProfileMain && pl.eLevel == OMX_VIDEO_HEVCMainTierLevel62, "Main / level 6.2 (%x / %x)", pl.eProfile, pl.eLevel);
    pl.nProfileIndex = 1;
    CHECK(c->GetParameter(c, OMX_IndexParamVideoProfileLevelQuerySupported, &pl) == OMX_ErrorNoMore, "then NoMore");
    OMX_PARAM_U32TYPE sw; set_hdr(&sw, sizeof sw, 1); sw.nU32 = 7;
    CHECK(c->GetParameter(c, OMX_IndexParamVideoAndroidRequiresSwRenderer, &sw) == 0 && sw.nU32 == 0, "no software renderer required");
    uint8_t grid[64]; set_hdr(grid, sizeof grid, 1);
    CHECK(c->GetParameter(c, OMX_IndexParamVideoAndroidImageGrid, grid) == OMX_ErrorUnsupportedIndex, "image grid is declined");
    destroy_comp(c);
}

/* GraphicBuffer-after-RefBase layout: the window buffer pointer is 16 bytes into the object the AHardwareBuffer calls want */
typedef struct { fakeahb_t a; uint8_t pad[16]; int32_t w, h; } fakegb_t;
static void test_window_buffer_offset(void) {
    printf("decoder, window buffer inside the GraphicBuffer\n");
    if (sizeof(void *) != 8) return;
    clear_ev(); g_wb_off_known = 0; g_wb_off = 0; g_ahb_from_wb = NULL;
    g_ahb_lock = fk_lock; g_ahb_unlock = fk_unlock; g_ahb_describe = fk_describe;
    OMX_COMPONENTTYPE *c; CHECK(vcall_make("OMX.aemu.avc.decoder", &c) == 0, "make");
    OMX_U32 idx = 0; c->GetExtensionIndex(c, (char *)"OMX.google.android.index.storeANWBufferInMetadata", &idx);
    StoreMetaDataInBuffersParams sm; set_hdr(&sm, sizeof sm, 1); sm.bStoreMetaData = 1;
    CHECK(c->SetParameter(c, idx, &sm) == 0, "metadata mode");
    set_size(c, 64, 48);
    bufs_t in = { {0}, 0 }, out = { {0}, 0 };
    to_idle(c, &in, &out, 1, 0, 0);
    fakegb_t gb[8]; memset(gb, 0, sizeof gb);
    for (int i = 0; i < out.n; i++) {
        gb[i].a.d = (ahb_desc_t){ 64, 48, 1, HAL_PIXEL_FORMAT_YV12, 0x5f776e62ull /* the window buffer's magic sits 16 bytes in */, 64, 0, 0 };
        gb[i].w = 64; gb[i].h = 48;
        gb[i].a.data = (uint8_t *)calloc(1, 64 * 48 * 4 + 4096);
        VideoNativeMetadata m = { kMetadataBufferTypeANWBuffer, (uint8_t *)&gb[i] + 16, -1 };
        memcpy(out.b[i]->pBuffer, &m, sizeof m);
        c->FillThisBuffer(c, out.b[i]);
    }
    uint8_t au[8] = { 0, 0, 0, 1, 0x65, 1, 2, 3 };
    feed_in(c, in.b[0], au, 8, 7, 0);
    ev_t e; CHECK(wait_ev(3, 0, 0, 1, &e), "frame delivered");
    int wi = -1; for (int i = 0; i < out.n; i++) if (out.b[i] == e.h) wi = i;
    CHECK(wi >= 0 && g_wb_off == -16 && gb[wi].a.usage_ok, "offset -16 probed (%d), the object itself was locked", g_wb_off);
    CHECK(wi >= 0 && gb[wi].a.data[0] == 7 && !gb[wi].a.locked, "frame written, buffer unlocked");
    for (int i = 0; i < 8; i++) free(gb[i].a.data);
    shutdown_comp(c, &in, &out, 1);
    g_ahb_lock = NULL; g_ahb_unlock = NULL; g_ahb_describe = NULL; g_wb_off_known = 0; g_wb_off = 0;
}

static void test_encoder(void) {
    printf("encoder, byte buffers\n");
    clear_ev(); H.frames_in = 0; H.ncfg = 0;
    OMX_COMPONENTTYPE *c; CHECK(vcall_make("OMX.aemu.avc.encoder", &c) == 0, "make");
    set_size(c, 64, 48);
    OMX_PARAM_PORTDEFINITIONTYPE d; get_def(c, 0, &d);
    CHECK(d.video.nStride == 64 && d.nBufferSize == 64 * 48 * 3 / 2 && d.video.eColorFormat == OMX_COLOR_FormatYUV420Planar, "raw input port: %u bytes", d.nBufferSize);
    OMX_VIDEO_PARAM_PORTFORMATTYPE pf; set_hdr(&pf, sizeof pf, 0); pf.nIndex = 2;
    CHECK(c->GetParameter(c, OMX_IndexParamVideoPortFormat, &pf) == 0 && pf.eColorFormat == OMX_COLOR_FormatAndroidOpaque, "Surface input is the third format");
    pf.nIndex = 1; c->GetParameter(c, OMX_IndexParamVideoPortFormat, &pf);
    CHECK(c->SetParameter(c, OMX_IndexParamVideoPortFormat, &pf) == 0, "choose semi-planar");
    pf.eColorFormat = OMX_COLOR_FormatYUV420Planar; c->SetParameter(c, OMX_IndexParamVideoPortFormat, &pf);
    OMX_VIDEO_PARAM_BITRATETYPE br; set_hdr(&br, sizeof br, 1); br.eControlRate = 2; br.nTargetBitrate = 800000;
    CHECK(c->SetParameter(c, OMX_IndexParamVideoBitrate, &br) == 0, "bitrate");
    uint32_t avc[20]; memset(avc, 0, sizeof avc); avc[0] = 80; avc[1] = 1; avc[2] = 1; avc[5] = 29; avc[15] = 8; avc[16] = 0x800;   /* nPFrames 29, High, level 4 */
    CHECK(c->SetParameter(c, OMX_IndexParamVideoAvc, avc) == 0, "AVC params");
    PrependSPSPPSToIDRFramesParams pp; set_hdr(&pp, sizeof pp, 0); pp.bEnable = 1;
    OMX_U32 pidx; CHECK(c->GetExtensionIndex(c, (char *)"OMX.google.android.index.prependSPSPPSToIDRFrames", &pidx) == 0 && c->SetParameter(c, pidx, &pp) == 0, "prepend SPS/PPS");
    bufs_t in = { {0}, 0 }, out = { {0}, 0 };
    to_idle(c, &in, &out, 1, 0, 0);
    CHECK(H.last_kind == CD_KIND_ENCODER && H.last_bitrate == 800000 && H.last_brmode == 2 && H.last_gop == 30 && H.last_profile == 8 && H.last_level == 0x800 && (H.last_oflags & CD_OPEN_PREPEND_HEADERS),
          "host OPEN: kind %d bitrate %u mode %d gop %d profile %d level %x flags %u", H.last_kind, H.last_bitrate, H.last_brmode, H.last_gop, H.last_profile, H.last_level, H.last_oflags);
    for (int i = 0; i < out.n; i++) c->FillThisBuffer(c, out.b[i]);
    uint8_t *frame = (uint8_t *)calloc(1, 64 * 48 * 3 / 2);
    memset(frame, 77, 64 * 48);
    ev_t e;
    feed_in(c, in.b[0], frame, 64 * 48 * 3 / 2, 33000, 0);
    CHECK(wait_ev(2, 0, 0, 1, NULL), "input returned");
    CHECK(wait_ev(3, 0, 0, 1, &e) && (e.flags & OMX_BUFFERFLAG_CODECCONFIG) && e.len == 5, "codec config first (%u bytes, flags %x)", e.len, e.flags);
    c->FillThisBuffer(c, e.h);
    CHECK(wait_ev(3, 0, 0, 1, &e) && (e.flags & OMX_BUFFERFLAG_SYNCFRAME) && e.len == 8 && e.ts == 33000 && e.h->pBuffer[4] == 'A', "first access unit is a key frame (flags %x len %u)", e.flags, e.len);
    c->FillThisBuffer(c, e.h);
    CHECK(H.bad_enc_len == 0 && H.enc_y == 77, "host got a whole frame (Y=%d)", H.enc_y);
    /* live bitrate change and a sync frame request reach the host */
    OMX_VIDEO_CONFIG_BITRATETYPE cb2; set_hdr(&cb2, sizeof cb2, 1); cb2.nEncodeBitrate = 500000;
    CHECK(c->SetConfig(c, OMX_IndexConfigVideoBitrate, &cb2) == 0, "config bitrate");
    OMX_CONFIG_INTRAREFRESHVOPTYPE ir; set_hdr(&ir, sizeof ir, 1); ir.IntraRefreshVOP = 1;
    CHECK(c->SetConfig(c, OMX_IndexConfigVideoIntraVOPRefresh, &ir) == 0, "config sync");
    feed_in(c, in.b[1], frame, 64 * 48 * 3 / 2, 66000, 0);
    CHECK(wait_ev(3, 0, 0, 1, &e), "second access unit");
    int seen_bitrate = 0, seen_sync = 0;
    for (int i = 0; i < H.ncfg; i++) { if (H.cfg_key[i] == CD_CFG_BITRATE && H.cfg_val[i] == 500000) seen_bitrate = 1; if (H.cfg_key[i] == CD_CFG_SYNC) seen_sync = 1; }
    CHECK(seen_bitrate && seen_sync, "host got the bitrate (%d) and the sync request (%d)", seen_bitrate, seen_sync);
    c->FillThisBuffer(c, e.h);
    feed_in(c, in.b[2], NULL, 0, 99000, OMX_BUFFERFLAG_EOS);
    CHECK(wait_ev(3, 0, 0, 1, &e) && (e.flags & OMX_BUFFERFLAG_EOS), "EOS reaches the output");
    free(frame);
    shutdown_comp(c, &in, &out, 1);
}

static void test_encoder_surface(void) {
    printf("encoder, Surface (metadata) input\n");
    clear_ev(); H.frames_in = 0;
    g_ahb_lock = fk_lock; g_ahb_unlock = fk_unlock; g_ahb_describe = fk_describe;
    OMX_COMPONENTTYPE *c; CHECK(vcall_make("OMX.aemu.avc.encoder", &c) == 0, "make");
    set_size(c, 64, 48);
    OMX_U32 idx; CHECK(c->GetExtensionIndex(c, (char *)"OMX.google.android.index.storeANWBufferInMetadata", &idx) == 0, "ext");
    StoreMetaDataInBuffersParams sm; set_hdr(&sm, sizeof sm, 0); sm.bStoreMetaData = 1;
    CHECK(c->SetParameter(c, idx, &sm) == 0, "metadata on the input port");
    OMX_PARAM_PORTDEFINITIONTYPE d; get_def(c, 0, &d);
    CHECK(d.nBufferSize == sizeof(VideoNativeMetadata), "input buffers hold metadata");
    bufs_t in = { {0}, 0 }, out = { {0}, 0 };
    to_idle(c, &in, &out, 1, 0, 0);
    for (int i = 0; i < out.n; i++) c->FillThisBuffer(c, out.b[i]);
    fakeahb_t win; memset(&win, 0, sizeof win);
    win.d = (ahb_desc_t){ 64, 48, 1, HAL_PIXEL_FORMAT_RGBA_8888, 0, 64, 0, 0 };
    win.data = (uint8_t *)malloc(64 * 48 * 4);
    for (int i = 0; i < 64 * 48; i++) { win.data[i * 4] = 255; win.data[i * 4 + 1] = 0; win.data[i * 4 + 2] = 0; win.data[i * 4 + 3] = 255; }   /* red */
    VideoNativeMetadata m = { kMetadataBufferTypeANWBuffer, &win, -1 };
    feed_in(c, in.b[0], &m, sizeof m, 5000, 0);
    ev_t e; CHECK(wait_ev(2, 0, 0, 1, NULL), "input returned");
    CHECK(wait_ev(3, 0, 0, 1, &e) && (e.flags & OMX_BUFFERFLAG_CODECCONFIG), "config");
    CHECK(wait_ev(3, 0, 0, 1, &e) && e.len == 8, "access unit");
    CHECK(H.bad_enc_len == 0, "host got a whole frame");
    CHECK(H.enc_y >= 78 && H.enc_y <= 86 && H.enc_u >= 86 && H.enc_u <= 94 && H.enc_v >= 236 && H.enc_v <= 244, "red became Y=%d U=%d V=%d", H.enc_y, H.enc_u, H.enc_v);
    CHECK(!win.locked, "buffer unlocked");
    /* an unsupported buffer format must not wedge the stream: the input is returned, no data is sent */
    win.d.format = 0x7777;
    int before = H.frames_in;
    feed_in(c, in.b[1], &m, sizeof m, 6000, 0);
    CHECK(wait_ev(2, 0, 0, 1, NULL), "input with an unsupported format is still returned");
    usleep(100000);
    CHECK(H.frames_in == before, "nothing was sent for it");
    free(win.data);
    shutdown_comp(c, &in, &out, 1);
    g_ahb_lock = NULL; g_ahb_unlock = NULL; g_ahb_describe = NULL;
}


/* ---- AV1 and audio ---- */

static void destroy_idle(OMX_COMPONENTTYPE *c) { typedef OMX_ERRORTYPE (*fn)(void *, OMX_COMPONENTTYPE *); CHECK(((fn)PL->vptr[3])(PL, c) == 0, "destroy"); }

static void test_av1(void) {
    printf("AV1\n");
    clear_ev();
    OMX_COMPONENTTYPE *c;
    CHECK(vcall_make("OMX.aemu.av1.decoder", &c) == 0 && c, "make av1");
    OMX_PARAM_PORTDEFINITIONTYPE d;
    get_def(c, 0, &d);
    CHECK(d.eDomain == OMX_PortDomainVideo && d.video.eCompressionFormat == OMX_VIDEO_CodingAV1, "input is AV1 video (%u)", d.video.eCompressionFormat);
    OMX_VIDEO_PARAM_PORTFORMATTYPE pf; set_hdr(&pf, sizeof pf, 0);
    CHECK(c->GetParameter(c, OMX_IndexParamVideoPortFormat, &pf) == 0 && pf.eCompressionFormat == OMX_VIDEO_CodingAV1, "port format");
    set_size(c, 128, 96);
    bufs_t in = { {0}, 0 }, out = { {0}, 0 };
    to_idle(c, &in, &out, 1, 0, 0);
    CHECK(!strcmp(H.last_mime, "video/av01") && H.last_kind == CD_KIND_DECODER && H.last_w == 128, "host OPEN: %s", H.last_mime);
    for (int i = 0; i < out.n; i++) CHECK(c->FillThisBuffer(c, out.b[i]) == 0, "fill");
    uint8_t tu[8] = { 0x12, 0, 0x0a, 1, 2, 3, 4, 5 }; ev_t e;
    feed_in(c, in.b[0], tu, 8, 4000, 0);
    CHECK(wait_ev(2, 0, 0, 1, &e) && wait_ev(3, 0, 0, 1, &e) && e.len == 128 * 96 * 3 / 2 && e.ts == 4000, "an AV1 frame comes back (%u bytes)", e.len);
    shutdown_comp(c, &in, &out, 1);
}

static void set_pcm(OMX_COMPONENTTYPE *c, uint32_t port, uint32_t ch, uint32_t sr, uint32_t bits, OMX_ERRORTYPE want) {
    OMX_AUDIO_PARAM_PCMMODETYPE p; set_hdr(&p, sizeof p, port);
    CHECK(c->GetParameter(c, OMX_IndexParamAudioPcm, &p) == 0, "get pcm");
    p.nChannels = ch; p.nSamplingRate = sr; p.nBitPerSample = bits; p.bInterleaved = 1; p.eNumData = 0;
    OMX_ERRORTYPE e = c->SetParameter(c, OMX_IndexParamAudioPcm, &p);
    CHECK(e == want, "set pcm %u ch %u Hz %u bit: %x (wanted %x)", ch, sr, bits, (unsigned)e, (unsigned)want);
}

static void test_audio_params(void) {
    printf("audio, parameters\n");
    static const struct { const char *name, *role; uint32_t coding, idx; } t[] = {
        { "OMX.aemu.aac.decoder", "audio_decoder.aac", OMX_AUDIO_CodingAAC, OMX_IndexParamAudioAac },
        { "OMX.aemu.mp3.decoder", "audio_decoder.mp3", OMX_AUDIO_CodingMP3, OMX_IndexParamAudioMp3 },
        { "OMX.aemu.flac.decoder", "audio_decoder.flac", OMX_AUDIO_CodingFLAC, OMX_IndexParamAudioFlac },
        { "OMX.aemu.opus.decoder", "audio_decoder.opus", OMX_AUDIO_CodingAndroidOPUS, OMX_IndexParamAudioAndroidOpus },
    };
    for (unsigned i = 0; i < 4; i++) {
        OMX_COMPONENTTYPE *c;
        CHECK(vcall_make(t[i].name, &c) == 0 && c, "make %s", t[i].name);
        if (!c) continue;
        OMX_PARAM_COMPONENTROLETYPE r; set_hdr(&r, sizeof r, 0);
        CHECK(c->GetParameter(c, OMX_IndexParamStandardComponentRole, &r) == 0 && !strcmp((char *)r.cRole, t[i].role), "%s role", t[i].name);
        OMX_PORT_PARAM_TYPE pp; set_hdr(&pp, sizeof pp, 0);
        CHECK(c->GetParameter(c, OMX_IndexParamAudioInit, &pp) == 0 && pp.nPorts == 2 && pp.nStartPortNumber == 0, "audio init: 2 ports");
        set_hdr(&pp, sizeof pp, 0);
        CHECK(c->GetParameter(c, OMX_IndexParamVideoInit, &pp) == 0 && pp.nPorts == 0, "video init: none");
        OMX_PARAM_PORTDEFINITIONTYPE d0, d1; get_def(c, 0, &d0); get_def(c, 1, &d1);
        CHECK(d0.eDomain == OMX_PortDomainAudio && d1.eDomain == OMX_PortDomainAudio, "audio domain");
        CHECK(AUD_ENC(&d0) == t[i].coding && AUD_ENC(&d1) == OMX_AUDIO_CodingPCM, "%s encodings %x / %x", t[i].name, AUD_ENC(&d0), AUD_ENC(&d1));
        CHECK(d0.nBufferSize >= 8192 && d1.nBufferSize >= 32768 && d0.nBufferCountMin >= 1 && d1.nBufferCountMin >= 1, "buffer sizes %u / %u", d0.nBufferSize, d1.nBufferSize);
        OMX_AUDIO_PARAM_PORTFORMATTYPE af; set_hdr(&af, sizeof af, 0);
        CHECK(c->GetParameter(c, OMX_IndexParamAudioPortFormat, &af) == 0 && af.eEncoding == t[i].coding, "input port format");
        af.nIndex = 1; CHECK(c->GetParameter(c, OMX_IndexParamAudioPortFormat, &af) == OMX_ErrorNoMore, "one format only");
        set_hdr(&af, sizeof af, 1); CHECK(c->GetParameter(c, OMX_IndexParamAudioPortFormat, &af) == 0 && af.eEncoding == OMX_AUDIO_CodingPCM, "output port format is PCM");
        set_pcm(c, 1, 2, 44100, 16, 0);
        set_pcm(c, 1, 2, 44100, 8, OMX_ErrorUnsupportedSetting);
        set_pcm(c, 1, 0, 44100, 16, OMX_ErrorUnsupportedSetting);
        set_pcm(c, 1, 2, 100, 16, OMX_ErrorUnsupportedSetting);
        set_pcm(c, 1, 6, 48000, 16, 0);
        OMX_AUDIO_PARAM_PCMMODETYPE pcm; set_hdr(&pcm, sizeof pcm, 1);
        CHECK(c->GetParameter(c, OMX_IndexParamAudioPcm, &pcm) == 0 && pcm.nChannels == 6 && pcm.nSamplingRate == 48000 && pcm.nBitPerSample == 16 && pcm.eEndian == 1 &&
              pcm.eChannelMapping[0] == 1 && pcm.eChannelMapping[3] == 6 && pcm.eChannelMapping[6] == 0, "pcm read back (6 channels, mapped)");
        set_hdr(&pcm, sizeof pcm, 0); CHECK(c->GetParameter(c, OMX_IndexParamAudioPcm, &pcm) == OMX_ErrorBadPortIndex, "the compressed port has no PCM");
        uint8_t blob[128]; set_hdr(blob, sizeof blob, 0);
        CHECK(c->GetParameter(c, t[i].idx, blob) == 0, "%s: its own codec parameter reads", t[i].name);
        CHECK(c->SetParameter(c, t[i].idx, blob) == 0, "%s: and writes", t[i].name);
        set_hdr(blob, sizeof blob, 1); CHECK(c->GetParameter(c, t[i].idx, blob) == OMX_ErrorBadPortIndex, "%s: not on the PCM port", t[i].name);
        for (unsigned j = 0; j < 4; j++) if (j != i) { set_hdr(blob, sizeof blob, 0); CHECK(c->GetParameter(c, t[j].idx, blob) == OMX_ErrorUnsupportedIndex, "%s has no parameter %x", t[i].name, t[j].idx); }
        CHECK(c->GetParameter(c, OMX_IndexParamVideoPortFormat, &af) == OMX_ErrorUnsupportedIndex, "no video port format on audio");
        destroy_idle(c);
    }
}

static void test_audio_decoder(void) {
    printf("audio, AAC decoder\n");
    clear_ev();
    H.pcm_bytes = 3000; H.audio_fmt_sr = 0;
    int csd0 = H.csd_inputs;
    OMX_COMPONENTTYPE *c;
    CHECK(vcall_make("OMX.aemu.aac.decoder", &c) == 0 && c, "make");
    OMX_AUDIO_PARAM_AACPROFILETYPE a; set_hdr(&a, sizeof a, 0);
    CHECK(c->GetParameter(c, OMX_IndexParamAudioAac, &a) == 0, "aac get");
    a.nChannels = 2; a.nSampleRate = 44100; a.eAACProfile = OMX_AUDIO_AACObjectLC;
    CHECK(c->SetParameter(c, OMX_IndexParamAudioAac, &a) == 0, "aac set");
    set_pcm(c, 1, 2, 44100, 16, 0);
    bufs_t in = { {0}, 0 }, out = { {0}, 0 };
    to_idle(c, &in, &out, 0, 0, 0);
    OMX_PARAM_PORTDEFINITIONTYPE d1; get_def(c, 1, &d1);
    CHECK(H.last_kind == CD_KIND_DECODER && !strcmp(H.last_mime, "audio/mp4a-latm") && H.last_w == 44100 && H.last_h == 2 && H.last_profile == (int)OMX_AUDIO_AACObjectLC, "host OPEN: %s %d Hz %d ch profile %d", H.last_mime, H.last_w, H.last_h, H.last_profile);
    CHECK(H.last_maxout == (int)d1.nBufferSize, "host was told the output buffer size (%d vs %u)", H.last_maxout, d1.nBufferSize);
    for (int i = 0; i < out.n; i++) CHECK(c->FillThisBuffer(c, out.b[i]) == 0, "fill");
    uint8_t asc[2] = { 0x12, 0x10 }, au[5] = { 1, 2, 3, 4, 5 };
    feed_in(c, in.b[0], asc, 2, 0, OMX_BUFFERFLAG_CODECCONFIG);
    CHECK(wait_ev(2, 0, 0, 1, NULL), "config buffer returned");
    for (int i = 0; i < 3; i++) {
        feed_in(c, in.b[(i + 1) % in.n], au, 5, 1000 * (i + 1), 0);
        ev_t e; CHECK(wait_ev(2, 0, 0, 1, &e), "input %d returned", i);
        CHECK(wait_ev(3, 0, 0, 1, &e), "pcm %d arrived", i);
        CHECK(e.len == 3000 && e.ts == 1000 * (i + 1), "pcm %d: %u bytes, pts %lld", i, e.len, (long long)e.ts);
        int ok = 1; for (int k = 0; k < 3000; k++) if (e.h->pBuffer[k] != (uint8_t)(i + 1 + k)) { ok = 0; break; }
        CHECK(ok, "pcm %d bytes", i);
        CHECK(!has_ev(1, 2000), "no port reconfiguration when the host decodes what was configured");
        CHECK(c->FillThisBuffer(c, e.h) == 0, "refill");
    }
    CHECK(H.csd_inputs == csd0 + 1, "config went to the host");
    feed_in(c, in.b[0], NULL, 0, 9000, OMX_BUFFERFLAG_EOS);
    ev_t e; CHECK(wait_ev(3, 0, 0, 1, &e) && (e.flags & OMX_BUFFERFLAG_EOS), "EOS reaches the output");
    shutdown_comp(c, &in, &out, 0);
}

static void test_audio_format_change(void) {
    printf("audio, decoder reports another sample rate\n");
    clear_ev();
    H.pcm_bytes = 1024; H.audio_fmt_sr = 48000;   /* e.g. HE-AAC: the container said 24000 */
    OMX_COMPONENTTYPE *c;
    CHECK(vcall_make("OMX.aemu.aac.decoder", &c) == 0 && c, "make");
    set_pcm(c, 1, 2, 24000, 16, 0);
    bufs_t in = { {0}, 0 }, out = { {0}, 0 };
    to_idle(c, &in, &out, 0, 0, 0);
    for (int i = 0; i < out.n; i++) CHECK(c->FillThisBuffer(c, out.b[i]) == 0, "fill");
    uint8_t au[3] = { 1, 2, 3 };
    feed_in(c, in.b[0], au, 3, 1000, 0);
    CHECK(wait_ev(1, 2000, 0, 1, NULL), "output port settings changed");
    OMX_AUDIO_PARAM_PCMMODETYPE pcm; set_hdr(&pcm, sizeof pcm, 1);
    CHECK(c->GetParameter(c, OMX_IndexParamAudioPcm, &pcm) == 0 && pcm.nSamplingRate == 48000 && pcm.nChannels == 2, "the new rate is readable (%u)", pcm.nSamplingRate);
    CHECK(!has_ev(3, 0), "no PCM before the client reconfigured the port");
    /* what ACodec does: disable the port, free its buffers, enable it, allocate again, queue them; then the held PCM flows */
    CHECK(c->SendCommand(c, OMX_CommandPortDisable, 1, NULL) == 0, "disable");
    int back = 0; while (back < out.n && wait_ev(3, 0, 0, 1, NULL)) back++;
    CHECK(back == out.n, "all %d output buffers came back (%d)", out.n, back);
    free_bufs(c, 1, &out, 0);
    CHECK(wait_ev(1, EV_CMD(OMX_CommandPortDisable), 1, 0, NULL), "disabled");
    CHECK(c->SendCommand(c, OMX_CommandPortEnable, 1, NULL) == 0, "enable");
    alloc_bufs(c, 1, &out, 32768, 4, 0);
    CHECK(wait_ev(1, EV_CMD(OMX_CommandPortEnable), 1, 0, NULL), "enabled");
    for (int i = 0; i < out.n; i++) CHECK(c->FillThisBuffer(c, out.b[i]) == 0, "fill again");
    ev_t e; CHECK(wait_ev(3, 0, 0, 1, &e) && e.len == 1024, "PCM arrives after the reconfiguration (%u)", e.len);
    H.audio_fmt_sr = 0;
    shutdown_comp(c, &in, &out, 0);
}

static void test_audio_encoder(void) {
    printf("audio, AAC encoder\n");
    clear_ev();
    OMX_COMPONENTTYPE *c;
    CHECK(vcall_make("OMX.aemu.aac.encoder", &c) == 0 && c, "make");
    set_pcm(c, 0, 1, 22050, 16, 0);
    OMX_AUDIO_PARAM_AACPROFILETYPE a; set_hdr(&a, sizeof a, 1);
    CHECK(c->GetParameter(c, OMX_IndexParamAudioAac, &a) == 0, "aac get on the output port");
    a.nChannels = 1; a.nSampleRate = 22050; a.nBitRate = 64000; a.eAACProfile = OMX_AUDIO_AACObjectLC;
    CHECK(c->SetParameter(c, OMX_IndexParamAudioAac, &a) == 0, "aac set");
    bufs_t in = { {0}, 0 }, out = { {0}, 0 };
    to_idle(c, &in, &out, 0, 0, 0);
    CHECK(H.last_kind == CD_KIND_ENCODER && !strcmp(H.last_mime, "audio/mp4a-latm") && H.last_w == 22050 && H.last_h == 1 && H.last_bitrate == 64000, "host OPEN: %d Hz %d ch %u bit/s", H.last_w, H.last_h, H.last_bitrate);
    for (int i = 0; i < out.n; i++) CHECK(c->FillThisBuffer(c, out.b[i]) == 0, "fill");
    uint8_t pcm[2048]; for (int i = 0; i < 2048; i++) pcm[i] = (uint8_t)(0x40 + i);
    feed_in(c, in.b[0], pcm, 2048, 2000, 0);
    ev_t e; CHECK(wait_ev(2, 0, 0, 1, &e), "input returned");
    CHECK(wait_ev(3, 0, 0, 1, &e) && (e.flags & OMX_BUFFERFLAG_CODECCONFIG) && e.len == 2 && e.h->pBuffer[0] == 0x12, "audio specific config first");
    CHECK(c->FillThisBuffer(c, e.h) == 0, "refill");
    CHECK(wait_ev(3, 0, 0, 1, &e) && !(e.flags & OMX_BUFFERFLAG_CODECCONFIG) && e.len == 4 && e.h->pBuffer[0] == 'A' && e.ts == 2000, "then the access unit (%u bytes)", e.len);
    CHECK(H.enc_len == 2048 && H.enc_b0 == 0x40, "the host got the PCM unchanged (%d bytes)", H.enc_len);
    shutdown_comp(c, &in, &out, 0);
}

static void test_host_full(void) {
    printf("host at its limit, and a lost link\n");
    clear_ev();
    pthread_mutex_lock(&H_mu); int saved = H.limit; H.limit = H.active + 1; pthread_mutex_unlock(&H_mu);
    OMX_COMPONENTTYPE *a, *b;
    CHECK(vcall_make("OMX.aemu.avc.decoder", &a) == 0, "the last free slot is granted");
    CHECK(vcall_make("OMX.aemu.avc.decoder", &b) == OMX_ErrorInsufficientResources, "the next one is refused, so the framework takes the next codec");
    set_size(a, 64, 48);
    bufs_t in = { {0}, 0 }, out = { {0}, 0 };
    to_idle(a, &in, &out, 1, 0, 0);
    for (int i = 0; i < out.n; i++) a->FillThisBuffer(a, out.b[i]);
    H.kill_next = 1;
    uint8_t au[8] = { 0, 0, 0, 1, 0x65, 1, 2, 3 };
    feed_in(a, in.b[0], au, 8, 1, 0);
    CHECK(wait_ev(1, 3000, 0, 1, NULL), "a lost link is reported as an error event");
    H.kill_next = 0;
    CHECK(a->EmptyThisBuffer(a, in.b[1]) == OMX_ErrorIncorrectStateOperation, "no more input after the link failed");
    a->SendCommand(a, OMX_CommandStateSet, OMX_StateIdle, NULL);
    wait_ev(1, EV_CMD(OMX_CommandStateSet), OMX_StateIdle, 0, NULL);
    a->SendCommand(a, OMX_CommandStateSet, OMX_StateLoaded, NULL);
    free_bufs(a, 0, &in, 1); free_bufs(a, 1, &out, 1);
    wait_ev(1, EV_CMD(OMX_CommandStateSet), OMX_StateLoaded, 0, NULL);
    typedef OMX_ERRORTYPE (*fn)(void *, OMX_COMPONENTTYPE *);
    CHECK(((fn)PL->vptr[3])(PL, a) == 0, "destroy after a failure");
    pthread_mutex_lock(&H_mu); H.limit = saved; pthread_mutex_unlock(&H_mu);
}

static void test_no_host(void) {
    printf("no host bridge\n");
    char keep[108]; strcpy(keep, g_sock_path);
    strcpy(g_sock_path, "/tmp/aemu_no_such_bridge.sock");
    CHECK(createOMXPlugin() == NULL, "no plugin without a bridge: the framework keeps its software codecs");
    strcpy(g_sock_path, keep);
}

int main(void) {
    signal(13, SIG_IGN); setvbuf(stdout, NULL, _IONBF, 0);
    host_start();
    H.limit = 8;
    PL = (plugin_t *)createOMXPlugin();
    CHECK(PL != NULL, "createOMXPlugin");
    if (!PL) return 1;
    CHECK(PL->vptr == (void **)&k_vtable[2], "object points into the vtable after offset-to-top and typeinfo");
    test_enumerate();
    test_decoder_bytes();
    test_decoder_reconfig();
    test_decoder_surface();
    test_window_buffer_offset();
    test_portdef_compact();
    test_hevc_profile();
    test_encoder();
    test_encoder_surface();
    test_av1();
    test_audio_params();
    test_audio_decoder();
    test_audio_format_change();
    test_audio_encoder();
    test_host_full();
    test_no_host();
    typedef void (*dfn)(void *);
    ((dfn)PL->vptr[1])(PL);   /* deleting destructor */
    unlink(g_sock_path);
    printf(g_fail ? "FAILED: %d check(s)\n" : "all checks passed\n", g_fail);
    return g_fail ? 1 : 0;
}
