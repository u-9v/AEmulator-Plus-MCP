/* AEmulator Plus, 2026-12-13. GPL-3.0.
 * Host codec passthrough as an OpenMAX IL vendor plugin: the guest's own media codec service (android.hardware.media.omx@1.0, the
 * "mediacodec" process of Android 8 - 16) loads libstagefrighthw.so and calls createOMXPlugin() (OMXMaster / OMXStore::addPlugin).
 * The plugin lists video decoders and encoders that the host app's hardware codecs (MediaCodec) can run, as OMX.aemu.<codec>.decoder /
 * .encoder, and each component instance is one connection to the host bridge (/dev/aemu_codec, codec_core.h): compressed data goes
 * to the host, raw frames come back (decode), or the other way round (encode). Same source for arm, arm64, x86, x86_64.
 *
 * What the plugin is, in OMX terms: ports 0 (input) and 1 (output), the states Loaded / Idle / Executing / Pause / Invalid, buffers
 * by UseBuffer and AllocateBuffer, planar and semi-planar 4:2:0 in byte-buffer mode, and Android's metadata mode (ANativeWindowBuffer
 * in the buffer, kMetadataBufferTypeANWBuffer) for a Surface: decoded frames are written into the window's buffer as YV12 or
 * RGBA, an encoder's input Surface is read as RGBA, BGRA or YV12. Threads: one runs the commands (SendCommand), one does the
 * socket I/O, non-blocking in both directions at once so that neither a full socket nor a missing output buffer can stall the other way.
 * No callback into the framework is made with the component's lock held (EmptyBufferDone may call EmptyThisBuffer again).
 * Audio (AAC, MP3, FLAC, Opus; AV1 is one more video type): the same two ports and the same socket, the "raw" side is interleaved
 * 16-bit PCM instead of a picture, and OMX_PortDomainAudio port definitions. Not here: tunnelling, secure buffers, EGL images, HDR,
 * kMetadataBufferTypeGrallocSource. docs/emulated-codec.md has the limits.
 *
 * Loaded as a C++ plugin by C++ code: OMXPluginBase is a class with virtual methods, built by hand below (Itanium C++ ABI: a vtable
 * of offset-to-top, typeinfo, the two destructors, then the four virtuals in declaration order). The same layout is in Android 8.1 and 16
 * (media/hardware/OMXPluginBase.h). Vector<String8> (the roles) is filled through libutils' exported String8 and VectorImpl. */
#include "omx_abi.h"
#include "codec_core.h"

#ifndef CODEC_NO_DECLS
extern void *malloc(size_t);
extern void *calloc(size_t, size_t);
extern void free(void *);
extern int strncmp(const char *, const char *, size_t);
extern int pthread_create(void *, const void *, void *(*)(void *), void *);
extern int pthread_join(unsigned long, void **);
extern int pthread_mutex_init(void *, const void *);
extern int pthread_mutex_lock(void *);
extern int pthread_mutex_unlock(void *);
extern int pthread_cond_init(void *, const void *);
extern int pthread_cond_wait(void *, void *);
extern int pthread_cond_broadcast(void *);
extern int pipe2(int *, int);
extern long write(int, const void *, size_t);
extern void *dlopen(const char *, int);
extern void *dlsym(void *, const char *);
#endif

#define EXPORT __attribute__((visibility("default")))
#define AEMU_OMX_UNUSED __attribute__((unused))

/* ---- libutils, for getRolesOfComponent(name, Vector<String8> *) ------------------------------------------------------------ */
#ifndef CODEC_NO_UTILS_STUBS
extern void aemu_s8_ctor(void *, const char *) __asm__("_ZN7android7String8C1EPKc");
extern void aemu_s8_dtor(void *) __asm__("_ZN7android7String8D1Ev");
extern long aemu_vec_add(void *, const void *) __asm__("_ZN7android10VectorImpl3addEPKv");
#endif

/* ---- what the plugin offers ---------------------------------------------------------------------------------------------- */

typedef struct {
    char name[48];            /* OMX.aemu.avc.decoder */
    char role[40];            /* video_decoder.avc */
    const char *mime;         /* video/avc (host side name) */
    const char *omx_mime;     /* the port definition's cMIMEType */
    uint32_t coding;          /* OMX_VIDEO_CODINGTYPE, or OMX_AUDIO_CODINGTYPE when audio */
    int enc, audio;
    uint32_t max_w, max_h, max_br, max_fps;
} cdesc_t;

static const struct { const char *mime, *tag; uint32_t coding; int audio; } k_codecs[] = {
    { "video/avc", "avc", OMX_VIDEO_CodingAVC, 0 },
    { "video/hevc", "hevc", OMX_VIDEO_CodingHEVC, 0 },
    { "video/x-vnd.on2.vp8", "vp8", OMX_VIDEO_CodingVP8, 0 },
    { "video/x-vnd.on2.vp9", "vp9", OMX_VIDEO_CodingVP9, 0 },
    { "video/mp4v-es", "mpeg4", OMX_VIDEO_CodingMPEG4, 0 },
    { "video/3gpp", "h263", OMX_VIDEO_CodingH263, 0 },
    { "video/av01", "av1", OMX_VIDEO_CodingAV1, 0 },
    { "audio/mp4a-latm", "aac", OMX_AUDIO_CodingAAC, 1 },
    { "audio/mpeg", "mp3", OMX_AUDIO_CodingMP3, 1 },
    { "audio/flac", "flac", OMX_AUDIO_CodingFLAC, 1 },
    { "audio/opus", "opus", OMX_AUDIO_CodingAndroidOPUS, 1 },
};
#define MAX_CODECS 32

typedef struct { void **vptr; int n; cdesc_t d[MAX_CODECS]; } plugin_t;

/* ---- component ------------------------------------------------------------------------------------------------------------ */

#define MAXB 48
#define QCAP 64
#define NCTL 8
typedef struct { uint64_t b[8]; } mu_t;
typedef struct { uint64_t b[8]; } cv_t;
#define MU_LOCK(m) pthread_mutex_lock((void *)(m))
#define MU_UNLOCK(m) pthread_mutex_unlock((void *)(m))
#define CV_WAIT(c, m) pthread_cond_wait((void *)(c), (void *)(m))
#define CV_WAKE(c) pthread_cond_broadcast((void *)(c))

typedef struct { OMX_BUFFERHEADERTYPE *h[QCAP]; int head, n; } hq_t;

typedef struct {
    OMX_PARAM_PORTDEFINITIONTYPE def;
    OMX_BUFFERHEADERTYPE *hdr[MAXB];
    uint8_t owned[MAXB];
    int nhdr;
    hq_t q;          /* buffers the client queued and the component holds */
    int meta;        /* metadata (ANativeWindowBuffer) mode */
} port_t;

typedef struct comp {
    OMX_COMPONENTTYPE ct;   /* first: the handle the framework holds */
    const cdesc_t *d;
    OMX_CALLBACKTYPE cb;
    OMX_PTR app;
    int have_cb;
    mu_t mu;
    cv_t cv;
    int state, dying, failed;
    port_t port[2];
    struct { uint32_t cmd, p1; } cq[32];
    int cq_head, cq_n;
    unsigned long cmd_th, io_th;
    int cmd_started, io_started, io_stop;
    int fd, wake[2];
    /* what the stream is */
    uint32_t w, h, bitrate, brmode, profile, level, gop_frames, prepend;
    uint32_t sr, ch, comp;   /* audio: sample rate, channels, compression level (FLAC) */
    /* io: outgoing */
    uint8_t txh[40];
    size_t txh_n, txh_off, txd_n, txd_off;
    const uint8_t *txd;
    OMX_BUFFERHEADERTYPE *txbuf;
    int want_flush, flush_wait;
    uint32_t flush_id, next_id;
    uint32_t ctl[NCTL][2];
    int nctl;
    uint8_t *scratch;
    size_t scratch_cap;
    /* io: incoming */
    uint8_t rxh[24];
    uint8_t rxc[CD_MAX_CTL];
    uint8_t *rx_ptr;
    size_t rx_left;
    int rx_phase;
    uint32_t rx_len, rx_op, rx_id, rx_dlen, rx_data_left;
    int64_t rx_pts;
    uint32_t rx_flags;
    OMX_BUFFERHEADERTYPE *rx_out;
    int rx_discard, rx_scratch_dest;
    int eos_pending, reconfig_hold;
    uint32_t host_w, host_h;
} comp_t;

static AEMU_OMX_UNUSED void note(const char *what) { CD_LOG("%s", what); }

/* ---- AHardwareBuffer (libnativewindow, API 26): the window's buffer in metadata mode ------------------------------------------ */
typedef struct { uint32_t width, height, layers, format; uint64_t usage; uint32_t stride, rfu0; uint64_t rfu1; } ahb_desc_t;
typedef int (*ahb_lock_fn)(void *, uint64_t, int32_t, const void *, void **);
typedef int (*ahb_unlock_fn)(void *, int32_t *);
typedef void (*ahb_describe_fn)(const void *, ahb_desc_t *);
static ahb_lock_fn g_ahb_lock;
static ahb_unlock_fn g_ahb_unlock;
static ahb_describe_fn g_ahb_describe;
/* libnativewindow's ANativeWindowBuffer_getHardwareBuffer (Android 10+ LL-NDK), when the guest has it */
typedef void *(*ahb_from_wb_fn)(void *);
static ahb_from_wb_fn g_ahb_from_wb;
static int g_wb_off, g_wb_off_known;   /* learned once: AHardwareBuffer address = window buffer address + g_wb_off */

static void ahb_init(void) {
    if (g_ahb_lock && g_ahb_unlock && g_ahb_describe) return;
    void *h = dlopen("libnativewindow.so", 2 /* RTLD_NOW */);
    if (!h) { CD_LOG("libnativewindow.so is missing: no Surface output or input"); return; }
    g_ahb_lock = (ahb_lock_fn)dlsym(h, "AHardwareBuffer_lock");
    g_ahb_unlock = (ahb_unlock_fn)dlsym(h, "AHardwareBuffer_unlock");
    g_ahb_describe = (ahb_describe_fn)dlsym(h, "AHardwareBuffer_describe");
    g_ahb_from_wb = (ahb_from_wb_fn)dlsym(h, "ANativeWindowBuffer_getHardwareBuffer");
}

/* In metadata mode the buffer pointer is an ANativeWindowBuffer* (what GraphicBuffer::getNativeBuffer() returns). The AHardwareBuffer_*
   calls want the GraphicBuffer object itself. The two are the same address where GraphicBuffer starts with its ANativeWindowBuffer base
   (older releases), and RefBase's two words apart where it does not (current ones: 16 bytes on 64-bit, 8 on 32-bit). The library's own
   conversion is used when it has one; otherwise the offset is probed once against the window buffer's width and height. */
#define ANWB_MAGIC 0x5f776e62   /* '_wnb' */
#define ANWB_WIDTH_OFF (8 + 6 * sizeof(void *))   /* android_native_base_t: magic, version, reserved[4], incRef, decRef; then width, height */
static void *ahb_of_window_buffer(void *wb) {
    if (!wb) return NULL;
    if (g_ahb_from_wb) { void *a = g_ahb_from_wb(wb); if (a) return a; }
    if (!g_wb_off_known) {
        if (*(const int32_t *)wb != (int32_t)ANWB_MAGIC || !g_ahb_describe) return wb;   /* not a window buffer: use as given, learn nothing */
        int32_t ww = *(const int32_t *)((const char *)wb + ANWB_WIDTH_OFF), wh = *(const int32_t *)((const char *)wb + ANWB_WIDTH_OFF + 4);
        const int cand[2] = { 0, -(int)(2 * sizeof(void *)) };
        int found = 0;
        for (int i = 0; i < 2 && !found; i++) {
            ahb_desc_t d; memset(&d, 0, sizeof d);
            g_ahb_describe((const char *)wb + cand[i], &d);
            if ((int32_t)d.width == ww && (int32_t)d.height == wh) { g_wb_off = cand[i]; found = 1; }
        }
        if (!found) { g_wb_off = 0; CD_LOG("window buffer %dx%d: no AHardwareBuffer offset matched, using the pointer as is", ww, wh); }
        else CD_LOG("window buffer: AHardwareBuffer at offset %d", g_wb_off);
        g_wb_off_known = 1;
    }
    return (char *)wb + g_wb_off;
}

/* ---- pixel conversions ------------------------------------------------------------------------------------------------------ */

static inline uint8_t clamp8(int v) { return v < 0 ? 0 : v > 255 ? 255 : (uint8_t)v; }

/* src frame layout (the bridge's): Y plane stride x slice, then U, V (I420) or interleaved UV (NV12) */
typedef struct { const uint8_t *y, *u, *v; uint32_t ys, cs; int semi; } srcimg_t;
static void src_layout(srcimg_t *s, const uint8_t *base, uint32_t w, uint32_t h, int fmt) {
    uint32_t st = cd_stride(w), sl = cd_slice(h);
    s->y = base; s->ys = st; s->semi = fmt == CD_FMT_NV12;
    if (s->semi) { s->u = base + (size_t)st * sl; s->v = s->u + 1; s->cs = st; }
    else { s->cs = st / 2; s->u = base + (size_t)st * sl; s->v = s->u + (size_t)s->cs * (sl / 2); }
}
static inline uint8_t src_u(const srcimg_t *s, uint32_t x, uint32_t y) { return s->u[(size_t)y * s->cs + (size_t)x * (s->semi ? 2 : 1)]; }
static inline uint8_t src_v(const srcimg_t *s, uint32_t x, uint32_t y) { return s->v[(size_t)y * s->cs + (size_t)x * (s->semi ? 2 : 1)]; }

/* decoded frame -> a YV12 gralloc buffer (Y, V, U; chroma stride = align16(stride / 2)) */
static void to_yv12(uint8_t *dst, uint32_t dstride, uint32_t w, uint32_t h, const srcimg_t *s) {
    uint32_t cstride = (dstride / 2 + 15u) & ~15u;
    uint8_t *dv = dst + (size_t)dstride * h, *du = dv + (size_t)cstride * (h / 2);
    for (uint32_t y = 0; y < h; y++) memcpy(dst + (size_t)y * dstride, s->y + (size_t)y * s->ys, w);
    for (uint32_t y = 0; y < h / 2; y++) for (uint32_t x = 0; x < w / 2; x++) {
        dv[(size_t)y * cstride + x] = src_v(s, x, y);
        du[(size_t)y * cstride + x] = src_u(s, x, y);
    }
}

/* decoded frame -> RGBA / BGRA (BT.601, limited range: what a decoder without colour information means) */
static void to_rgba(uint8_t *dst, uint32_t dstride_px, uint32_t w, uint32_t h, const srcimg_t *s, int bgra) {
    for (uint32_t y = 0; y < h; y++) {
        uint8_t *o = dst + (size_t)y * dstride_px * 4;
        for (uint32_t x = 0; x < w; x++) {
            int Y = s->y[(size_t)y * s->ys + x] - 16, U = src_u(s, x / 2, y / 2) - 128, V = src_v(s, x / 2, y / 2) - 128;
            int c = 298 * (Y < 0 ? 0 : Y);
            uint8_t r = clamp8((c + 409 * V + 128) >> 8), g = clamp8((c - 100 * U - 208 * V + 128) >> 8), b = clamp8((c + 516 * U + 128) >> 8);
            o[0] = bgra ? b : r; o[1] = g; o[2] = bgra ? r : b; o[3] = 255; o += 4;
        }
    }
}

/* an encoder's input Surface buffer (RGBA / BGRA / YV12) -> the bridge's I420 layout */
static void rgba_to_i420(uint8_t *dst, uint32_t w, uint32_t h, const uint8_t *src, uint32_t sstride_px, int bgra) {
    uint32_t st = cd_stride(w), sl = cd_slice(h);
    uint8_t *du = dst + (size_t)st * sl, *dv = du + (size_t)(st / 2) * (sl / 2);
    memset(dst, 16, (size_t)st * sl); memset(du, 128, (size_t)(st / 2) * (sl / 2)); memset(dv, 128, (size_t)(st / 2) * (sl / 2));
    for (uint32_t y = 0; y < h; y++) for (uint32_t x = 0; x < w; x++) {
        const uint8_t *p = src + ((size_t)y * sstride_px + x) * 4;
        int r = bgra ? p[2] : p[0], g = p[1], b = bgra ? p[0] : p[2];
        dst[(size_t)y * st + x] = (uint8_t)(((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
        if (!((x | y) & 1)) {   /* chroma from the top-left pixel of each 2x2 block */
            du[(size_t)(y / 2) * (st / 2) + x / 2] = clamp8(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
            dv[(size_t)(y / 2) * (st / 2) + x / 2] = clamp8(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
        }
    }
}
static void yv12_to_i420(uint8_t *dst, uint32_t w, uint32_t h, const uint8_t *src, uint32_t sstride) {
    uint32_t st = cd_stride(w), sl = cd_slice(h), cs = (sstride / 2 + 15u) & ~15u;
    uint8_t *du = dst + (size_t)st * sl, *dv = du + (size_t)(st / 2) * (sl / 2);
    const uint8_t *sv = src + (size_t)sstride * h, *su = sv + (size_t)cs * (h / 2);
    memset(dst, 16, (size_t)st * sl); memset(du, 128, (size_t)(st / 2) * (sl / 2)); memset(dv, 128, (size_t)(st / 2) * (sl / 2));
    for (uint32_t y = 0; y < h; y++) memcpy(dst + (size_t)y * st, src + (size_t)y * sstride, w);
    for (uint32_t y = 0; y < h / 2; y++) { memcpy(du + (size_t)y * (st / 2), su + (size_t)y * cs, w / 2); memcpy(dv + (size_t)y * (st / 2), sv + (size_t)y * cs, w / 2); }
}

/* ---- small helpers ---------------------------------------------------------------------------------------------------------- */

static void hq_push(hq_t *q, OMX_BUFFERHEADERTYPE *h) { if (q->n < QCAP) { q->h[(q->head + q->n) % QCAP] = h; q->n++; } }
static OMX_BUFFERHEADERTYPE *hq_pop(hq_t *q) {
    if (!q->n) return NULL;
    OMX_BUFFERHEADERTYPE *h = q->h[q->head];
    q->head = (q->head + 1) % QCAP; q->n--;
    return h;
}

static int is_raw_port(const comp_t *c, uint32_t p) { return c->d->enc ? p == 0 : p == 1; }
static uint32_t raw_color(const comp_t *c) { return c->port[c->d->enc ? 0 : 1].def.video.eColorFormat; }

static void emit(comp_t *c, uint32_t ev, uint32_t d1, uint32_t d2) {   /* never with the lock held */
    OMX_CALLBACKTYPE cb; OMX_PTR app;
    MU_LOCK(&c->mu); cb = c->cb; app = c->app; int ok = c->have_cb; MU_UNLOCK(&c->mu);
    if (ok && cb.EventHandler) cb.EventHandler(&c->ct, app, ev, d1, d2, NULL);
}
static void done_in(comp_t *c, OMX_BUFFERHEADERTYPE *h) {
    OMX_CALLBACKTYPE cb; OMX_PTR app;
    MU_LOCK(&c->mu); cb = c->cb; app = c->app; MU_UNLOCK(&c->mu);
    h->nFilledLen = 0; h->nOffset = 0;
    if (cb.EmptyBufferDone) cb.EmptyBufferDone(&c->ct, app, h);
}
static void done_out(comp_t *c, OMX_BUFFERHEADERTYPE *h) {
    OMX_CALLBACKTYPE cb; OMX_PTR app;
    MU_LOCK(&c->mu); cb = c->cb; app = c->app; MU_UNLOCK(&c->mu);
    if (cb.FillBufferDone) cb.FillBufferDone(&c->ct, app, h);
}
static void wake_io(comp_t *c) { if (c->wake[1] >= 0) { char b = 1; if (write(c->wake[1], &b, 1) < 0) { } } }

/* sizes and layout follow the picture size */
/* OMX_AUDIO_PORTDEFINITIONTYPE (cMIMEType, pNativeRender, bFlagErrorConcealment, eEncoding) overlays the video one in the format union */
#define AUD_CONC(d) ((d)->video.nFrameWidth)
#define AUD_ENC(d) ((d)->video.nFrameHeight)
#define PCM_BYTES_PER_SAMPLE 2u

/* the audio port sizes: what one buffer holds. A PCM buffer is a whole number of sample frames; the host cuts its output to it. */
static uint32_t audio_comp_size(const comp_t *c) {
    switch (c->d->coding) {
    case OMX_AUDIO_CodingFLAC: return 65536;
    case OMX_AUDIO_CodingAAC: return 16384;
    default: return 8192;
    }
}
static void audio_geometry(comp_t *c) {
    for (int i = 0; i < 2; i++) {
        port_t *p = &c->port[i];
        if (is_raw_port(c, (uint32_t)i)) { if (p->def.nBufferSize < 32768) p->def.nBufferSize = 32768; }
        else if (p->def.nBufferSize < audio_comp_size(c)) p->def.nBufferSize = audio_comp_size(c);
    }
}

static void geometry(comp_t *c) {
    if (c->d->audio) { audio_geometry(c); return; }
    uint32_t raw_bytes = cd_frame_bytes(c->w, c->h);
    for (int i = 0; i < 2; i++) {
        port_t *p = &c->port[i];
        p->def.video.nFrameWidth = c->w; p->def.video.nFrameHeight = c->h;
        if (is_raw_port(c, (uint32_t)i)) {
            p->def.video.nStride = (OMX_S32)cd_stride(c->w); p->def.video.nSliceHeight = cd_slice(c->h);
            p->def.nBufferSize = p->meta ? (uint32_t)sizeof(VideoNativeMetadata) : raw_bytes;
        } else {   /* the compressed side: room for a key frame, never below what the client asked for */
            p->def.video.nStride = 0; p->def.video.nSliceHeight = 0;
            uint32_t want = c->d->enc ? (raw_bytes > (1u << 20) ? raw_bytes : (1u << 20)) : (raw_bytes / 2 > (128u << 10) ? raw_bytes / 2 : (128u << 10));
            if (p->def.nBufferSize < want) p->def.nBufferSize = want;
        }
    }
}

static void init_ports(comp_t *c) {
    for (uint32_t i = 0; i < 2; i++) {
        port_t *p = &c->port[i];
        OMX_PARAM_PORTDEFINITIONTYPE *d = &p->def;
        d->nSize = sizeof *d; d->nVersion = (OMX_VERSIONTYPE){ 1, 0, 0, 0 };
        d->nPortIndex = i; d->eDir = i; d->eDomain = c->d->audio ? OMX_PortDomainAudio : OMX_PortDomainVideo; d->bEnabled = 1; d->bPopulated = 0;
        d->bBuffersContiguous = 0; d->nBufferAlignment = 0;
        d->video.cMIMEType = (char *)c->d->omx_mime;
        if (c->d->audio) {
            AUD_CONC(d) = 0; AUD_ENC(d) = is_raw_port(c, i) ? OMX_AUDIO_CodingPCM : c->d->coding;
            d->nBufferCountMin = 1; d->nBufferCountActual = 4; d->nBufferSize = 0;
            continue;
        }
        d->video.xFramerate = 30u << 16;
        int raw = is_raw_port(c, i);
        d->video.eCompressionFormat = raw ? OMX_VIDEO_CodingUnused : c->d->coding;
        d->video.eColorFormat = raw ? OMX_COLOR_FormatYUV420Planar : OMX_COLOR_FormatUnused;
        d->nBufferCountMin = raw ? (c->d->enc ? 2 : 4) : 1;
        d->nBufferCountActual = raw ? (c->d->enc ? 4 : 8) : (c->d->enc ? 4 : 4);
        d->nBufferSize = 0;
    }
    c->w = 176; c->h = 144; c->bitrate = 1000000; c->brmode = 1; c->state = OMX_StateLoaded;
    if (c->d->audio) { c->sr = 44100; c->ch = 2; c->bitrate = c->d->coding == OMX_AUDIO_CodingFLAC ? 0 : 128000; c->comp = 5; c->profile = OMX_AUDIO_AACObjectLC; }
    geometry(c);
}

/* ---- the I/O thread: socket both ways, no blocking -------------------------------------------------------------------------- */

static int io_send(comp_t *c) {   /* continues the frame being sent; 1 done, 0 more later, -1 link down */
    for (;;) {
        const uint8_t *p; size_t n;
        if (c->txh_off < c->txh_n) { p = c->txh + c->txh_off; n = c->txh_n - c->txh_off; }
        else if (c->txd_off < c->txd_n) { p = c->txd + c->txd_off; n = c->txd_n - c->txd_off; }
        else return 1;
        long r = send(c->fd, p, n, 0x4000 | 0x40);
        if (r > 0) { if (c->txh_off < c->txh_n) c->txh_off += (size_t)r; else c->txd_off += (size_t)r; continue; }
        if (r < 0) { return 0; }   /* EAGAIN: poll tells when; a broken link shows as POLLERR / POLLHUP */
        return -1;
    }
}

static int ensure_scratch(comp_t *c, size_t n) {
    if (c->scratch_cap >= n) return 1;
    free(c->scratch);
    c->scratch = (uint8_t *)malloc(n);
    c->scratch_cap = c->scratch ? n : 0;
    return c->scratch != NULL;
}

/* Metadata-mode input: an ANativeWindowBuffer from the encoder's input Surface becomes an I420 frame in the scratch buffer. */
static int convert_meta_input(comp_t *c, OMX_BUFFERHEADERTYPE *h) {
    VideoNativeMetadata m;
    if (h->nFilledLen < sizeof(int32_t) * 2 || !h->pBuffer) return 0;
    memcpy(&m, h->pBuffer + h->nOffset, h->nFilledLen < sizeof m ? h->nFilledLen : sizeof m);
    if (m.eType != kMetadataBufferTypeANWBuffer || !m.pBuffer) { CD_LOG("input buffer holds metadata type %d, only the window buffer type is supported", m.eType); return 0; }
    ahb_init();
    if (!g_ahb_lock || !g_ahb_unlock || !g_ahb_describe) return 0;
    void *ab = ahb_of_window_buffer(m.pBuffer);
    ahb_desc_t d;
    g_ahb_describe(ab, &d);
    void *addr = NULL;
    if (g_ahb_lock(ab, GRALLOC_USAGE_SW_READ_OFTEN, m.nFenceFd, NULL, &addr) != 0 || !addr) { CD_LOG("cannot lock the input window buffer"); return 0; }
    uint32_t w = d.width < c->w ? d.width : c->w, hh = d.height < c->h ? d.height : c->h;
    int ok = ensure_scratch(c, cd_frame_bytes(c->w, c->h));
    if (ok) {
        if (d.format == HAL_PIXEL_FORMAT_RGBA_8888 || d.format == HAL_PIXEL_FORMAT_RGBX_8888) rgba_to_i420(c->scratch, w, hh, (const uint8_t *)addr, d.stride, 0);
        else if (d.format == HAL_PIXEL_FORMAT_BGRA_8888) rgba_to_i420(c->scratch, w, hh, (const uint8_t *)addr, d.stride, 1);
        else if (d.format == HAL_PIXEL_FORMAT_YV12) yv12_to_i420(c->scratch, w, hh, (const uint8_t *)addr, d.stride);
        else { CD_LOG("input window buffer format %u is not supported", d.format); ok = 0; }
    }
    g_ahb_unlock(ab, NULL);
    return ok;
}

/* Starts the next outgoing message, if there is one. Returns the input header to fill in after the lock is dropped (metadata input),
 * or NULL; *started says whether something is queued to send. Lock held. */
static OMX_BUFFERHEADERTYPE *tx_begin(comp_t *c, int *started) {
    *started = 0;
    c->txh_n = c->txh_off = c->txd_n = c->txd_off = 0; c->txd = NULL;
    if (c->want_flush && !c->flush_wait) {
        cd_put32(c->txh, 5); c->txh[4] = CD_OP_FLUSH; c->flush_id = c->next_id++; cd_put32(c->txh + 5, c->flush_id);
        c->txh_n = 9; c->want_flush = 0; c->flush_wait = 1; *started = 1;
        return NULL;
    }
    if (c->nctl) {
        cd_put32(c->txh, 5 + 8); c->txh[4] = CD_OP_CONFIG; cd_put32(c->txh + 5, c->next_id++);
        cd_put32(c->txh + 9, c->ctl[0][0]); cd_put32(c->txh + 13, c->ctl[0][1]);
        for (int i = 1; i < c->nctl; i++) { c->ctl[i - 1][0] = c->ctl[i][0]; c->ctl[i - 1][1] = c->ctl[i][1]; }
        c->nctl--; c->txh_n = 17; *started = 1;
        return NULL;
    }
    if ((c->state == OMX_StateExecuting || c->state == OMX_StatePause) && !c->flush_wait && c->port[0].q.n) {
        OMX_BUFFERHEADERTYPE *h = hq_pop(&c->port[0].q);
        uint32_t flags = (h->nFlags & OMX_BUFFERFLAG_EOS ? CD_F_EOS : 0) | (h->nFlags & OMX_BUFFERFLAG_CODECCONFIG ? CD_F_CONFIG : 0) | (h->nFlags & OMX_BUFFERFLAG_SYNCFRAME ? CD_F_KEY : 0);
        c->txbuf = h;
        cd_put32(c->txh + 5, c->next_id++); c->txh[4] = CD_OP_INPUT;
        cd_put64(c->txh + 9, (uint64_t)h->nTimeStamp); cd_put32(c->txh + 17, flags);
        c->txh_n = 25; *started = 1;
        if (c->port[0].meta) return h;   /* the data is made after the unlock */
        c->txd = h->pBuffer + h->nOffset; c->txd_n = h->nFilledLen;
        cd_put32(c->txh + 21, (uint32_t)c->txd_n); cd_put32(c->txh, 5 + 16 + (uint32_t)c->txd_n);
    }
    return NULL;
}

static int rx_start_dest(comp_t *c);

static void rx_want(comp_t *c, uint8_t *p, size_t n) { c->rx_ptr = p; c->rx_left = n; }

static void link_down(comp_t *c, const char *why) {
    MU_LOCK(&c->mu);
    int first = !c->failed && !c->dying;
    c->failed = 1;
    CV_WAKE(&c->cv);
    MU_UNLOCK(&c->mu);
    if (first) { CD_LOG("host link lost: %s", why); emit(c, OMX_EventError, (uint32_t)OMX_ErrorUndefined, 0); }
}

/* a complete data event (frame or access unit) is in the destination: hand it to the client */
static void rx_deliver(comp_t *c) {
    OMX_BUFFERHEADERTYPE *o = c->rx_out;
    c->rx_out = NULL;
    if (!o) return;
    uint32_t n = c->rx_dlen;
    if (c->rx_scratch_dest) {   /* decoder, metadata output: the frame is in the scratch buffer; write it into the window's buffer */
        VideoNativeMetadata m;
        int ok = 0;
        memcpy(&m, o->pBuffer + o->nOffset, sizeof m < o->nAllocLen ? sizeof m : o->nAllocLen);
        ahb_init();
        if (m.eType == kMetadataBufferTypeANWBuffer && m.pBuffer && g_ahb_lock && g_ahb_unlock && g_ahb_describe) {
            ahb_desc_t d; void *addr = NULL;
            void *ab = ahb_of_window_buffer(m.pBuffer);
            g_ahb_describe(ab, &d);
            if (g_ahb_lock(ab, GRALLOC_USAGE_SW_WRITE_OFTEN, m.nFenceFd, NULL, &addr) == 0 && addr) {
                srcimg_t s; src_layout(&s, c->scratch, c->w, c->h, CD_FMT_I420);
                uint32_t w = d.width < c->w ? d.width : c->w, h = d.height < c->h ? d.height : c->h;
                if (d.format == HAL_PIXEL_FORMAT_YV12) { to_yv12((uint8_t *)addr, d.stride, w, h, &s); ok = 1; }
                else if (d.format == HAL_PIXEL_FORMAT_RGBA_8888 || d.format == HAL_PIXEL_FORMAT_RGBX_8888) { to_rgba((uint8_t *)addr, d.stride, w, h, &s, 0); ok = 1; }
                else if (d.format == HAL_PIXEL_FORMAT_BGRA_8888) { to_rgba((uint8_t *)addr, d.stride, w, h, &s, 1); ok = 1; }
                else CD_LOG("output window buffer format %u is not supported", d.format);
                g_ahb_unlock(ab, NULL);
            } else CD_LOG("cannot lock the output window buffer");
        }
        /* The buffer is the metadata (VideoNativeMetadata), not the picture: a length of the frame's size overruns ACodec's ABuffer
           (CHECK_LE(size, capacity), "663552 vs. 24") and aborts the process. The fence was consumed by the lock. */
        o->nFilledLen = ok ? (uint32_t)sizeof(VideoNativeMetadata) : 0;
        if (ok && o->nAllocLen >= sizeof m) { m.nFenceFd = -1; memcpy(o->pBuffer + o->nOffset, &m, sizeof m); }
    } else {
        o->nFilledLen = n < o->nAllocLen ? n : o->nAllocLen;
        if (n > o->nAllocLen) CD_LOG("a %u byte %s does not fit a %u byte buffer", n, c->d->enc ? "access unit" : "frame", o->nAllocLen);
    }
    o->nOffset = 0;
    o->nTimeStamp = c->rx_pts;
    o->nFlags = (c->rx_flags & CD_F_KEY ? OMX_BUFFERFLAG_SYNCFRAME : 0) | (c->rx_flags & CD_F_CONFIG ? OMX_BUFFERFLAG_CODECCONFIG : 0) | (c->rx_flags & CD_F_EOS ? OMX_BUFFERFLAG_EOS : 0);
    done_out(c, o);
}

/* picks where the data of the event being read goes; 1 when it can be read now, 0 when no output buffer is there yet */
static int rx_start_dest(comp_t *c) {
    c->rx_discard = 0; c->rx_scratch_dest = 0;
    MU_LOCK(&c->mu);
    int stale = c->flush_wait || c->state == OMX_StateInvalid;
    if (!stale && c->reconfig_hold) { MU_UNLOCK(&c->mu); return 0; }   /* new-format frames wait until the client has reconfigured the port */
    if (stale || !c->port[1].def.bEnabled) { MU_UNLOCK(&c->mu); c->rx_discard = 1; c->rx_out = NULL; return 1; }
    OMX_BUFFERHEADERTYPE *o = hq_pop(&c->port[1].q);
    MU_UNLOCK(&c->mu);
    if (!o) return 0;
    c->rx_out = o;
    if (!c->d->enc && c->port[1].meta) {
        if (!ensure_scratch(c, cd_frame_bytes(c->w, c->h))) { c->rx_discard = 1; return 1; }
        c->rx_scratch_dest = 1;
    }
    return 1;
}

static void rx_ctl_event(comp_t *c) {
    const uint8_t *b = c->rxc;
    uint32_t n = c->rx_len - 5;
    if (c->rx_op == CD_OP_RESP) {
        MU_LOCK(&c->mu);
        if (c->flush_wait && c->rx_id == c->flush_id) { c->flush_wait = 0; CV_WAKE(&c->cv); }
        MU_UNLOCK(&c->mu);
    } else if (c->rx_op == CD_EV_FORMAT && n >= 17) {
        uint32_t w = cd_get32(b), h = cd_get32(b + 4);
        int changed;
        MU_LOCK(&c->mu);
        c->host_w = w; c->host_h = h;
        if (c->d->audio) {   /* sample rate, channels (HE-AAC doubles the rate the container named, a stream may have more channels) */
            changed = !c->d->enc && (w != c->sr || h != c->ch) && w >= 4000 && w <= 192000 && h >= 1 && h <= OMX_AUDIO_MAXCHANNELS;
            if (changed) { c->sr = w; c->ch = h; c->reconfig_hold = 1; }
        } else {
        changed = !c->d->enc && (w != c->w || h != c->h) && w && h && w <= 8192 && h <= 8192;
        if (changed) { c->w = w; c->h = h; geometry(c); c->reconfig_hold = 1; }
        }
        MU_UNLOCK(&c->mu);
        if (changed) emit(c, OMX_EventPortSettingsChanged, 1, 0);
    } else if (c->rx_op == CD_EV_EOS) {
        MU_LOCK(&c->mu);
        OMX_BUFFERHEADERTYPE *o = c->flush_wait ? NULL : hq_pop(&c->port[1].q);
        if (!o && !c->flush_wait) c->eos_pending = 1;
        MU_UNLOCK(&c->mu);
        if (o) { o->nFilledLen = 0; o->nOffset = 0; o->nFlags = OMX_BUFFERFLAG_EOS; done_out(c, o); }
    } else if (c->rx_op == CD_EV_ERROR && n >= 4) {
        CD_LOG("host codec error %d", (int)cd_get32(b));
        emit(c, OMX_EventError, (uint32_t)OMX_ErrorUndefined, 0);
    }
}

/* Reads what the host sent, as far as the socket has it. Returns 0 when it would block (or waits for an output buffer), -1 when the link is gone. */
static int io_recv(comp_t *c) {
    for (;;) {
        if (c->rx_left) {
            int dropping = c->rx_discard && c->rx_phase == 3;
            long r = dropping ? read(c->fd, c->rxc, c->rx_left < sizeof c->rxc ? c->rx_left : sizeof c->rxc) : read(c->fd, c->rx_ptr, c->rx_left);
            if (r == 0) return -1;
            if (r < 0) return 0;   /* EAGAIN; a real error shows as POLLERR */
            if (!dropping) c->rx_ptr += r;
            c->rx_left -= (size_t)r;
            if (c->rx_left) continue;
        }
        switch (c->rx_phase) {
        case 0:   /* length known */
            c->rx_len = cd_get32(c->rxh);
            if (c->rx_len < 5 || c->rx_len > CD_MAX_FRAME) return -1;
            c->rx_phase = 1; rx_want(c, c->rxh, 5);
            break;
        case 1:   /* op and id known */
            c->rx_op = c->rxh[0]; c->rx_id = cd_get32(c->rxh + 1);
            if ((c->rx_op == CD_EV_FRAME || c->rx_op == CD_EV_AU) && c->rx_len >= 5 + 16) { c->rx_phase = 2; rx_want(c, c->rxh, 16); }
            else if (c->rx_len - 5 <= sizeof c->rxc) { c->rx_phase = 4; rx_want(c, c->rxc, c->rx_len - 5); }
            else return -1;
            break;
        case 2:   /* data event prefix known: needs a place for the data */
            c->rx_pts = (int64_t)cd_get64(c->rxh); c->rx_flags = cd_get32(c->rxh + 8); c->rx_dlen = cd_get32(c->rxh + 12);
            if (c->rx_dlen != c->rx_len - 5 - 16) return -1;
            c->rx_phase = 5;
            break;
        case 5: {
            if (!rx_start_dest(c)) return 0;   /* no output buffer yet: the caller waits for one */
            size_t room = c->rx_discard ? 0 : c->rx_scratch_dest ? c->scratch_cap : c->rx_out->nAllocLen;
            if (!c->rx_discard && c->rx_dlen > room) { CD_LOG("data event of %u bytes does not fit %zu", c->rx_dlen, room); c->rx_discard = 1; }
            if (c->rx_discard) rx_want(c, c->rxc, c->rx_dlen);
            else rx_want(c, c->rx_scratch_dest ? c->scratch : c->rx_out->pBuffer, c->rx_dlen);
            c->rx_phase = 3;
            break;
        }
        case 3:   /* data complete */
            if (c->rx_discard) {
                if (c->rx_out) { OMX_BUFFERHEADERTYPE *o = c->rx_out; c->rx_out = NULL; o->nFilledLen = 0; o->nOffset = 0; o->nFlags = 0; done_out(c, o); }
            } else rx_deliver(c);
            c->rx_phase = 0; rx_want(c, c->rxh, 4);
            break;
        case 4:   /* control event complete */
            rx_ctl_event(c);
            c->rx_phase = 0; rx_want(c, c->rxh, 4);
            break;
        }
    }
}

static void *io_main(void *arg) {
    comp_t *c = (comp_t *)arg;
    int sending = 0;
    c->rx_phase = 0; rx_want(c, c->rxh, 4);
    while (!__atomic_load_n(&c->io_stop, __ATOMIC_SEQ_CST)) {
        OMX_BUFFERHEADERTYPE *conv = NULL, *eos = NULL;
        int started = 0, blocked;
        MU_LOCK(&c->mu);
        if (c->eos_pending && c->port[1].q.n && !c->flush_wait) { eos = hq_pop(&c->port[1].q); c->eos_pending = 0; }   /* a held end of stream goes out when a buffer is there */
        if (!sending) { conv = tx_begin(c, &started); sending = started; }
        /* waiting for an output buffer is the one thing that stops the reading; a flush or a reconfiguration drops the data instead */
        blocked = c->rx_phase == 5 && !c->flush_wait && (c->reconfig_hold || (c->port[1].def.bEnabled && !c->port[1].q.n));
        MU_UNLOCK(&c->mu);
        if (eos) { eos->nFilledLen = 0; eos->nOffset = 0; eos->nFlags = OMX_BUFFERFLAG_EOS; done_out(c, eos); }
        if (conv) {   /* metadata input: build the frame (no lock held) */
            if (convert_meta_input(c, conv)) { c->txd = c->scratch; c->txd_n = cd_frame_bytes(c->w, c->h); } else { c->txd = NULL; c->txd_n = 0; }
            cd_put32(c->txh + 21, (uint32_t)c->txd_n); cd_put32(c->txh, 5 + 16 + (uint32_t)c->txd_n);
        }
        if (sending) {
            int r = io_send(c);
            if (r < 0) { link_down(c, "send"); break; }
            if (r == 1) {
                sending = 0;
                if (c->txbuf) { OMX_BUFFERHEADERTYPE *b = c->txbuf; c->txbuf = NULL; done_in(c, b); }
                MU_LOCK(&c->mu); CV_WAKE(&c->cv); MU_UNLOCK(&c->mu);   /* a flush may wait for the send */
                continue;
            }
        }
        if (c->rx_phase == 5 && !blocked) { if (io_recv(c) < 0) { link_down(c, "read"); break; } continue; }
        struct { int fd; short events, revents; } pf[2] = { { c->wake[0], 1, 0 }, { c->fd, (short)((blocked ? 0 : 1) | (sending ? 4 : 0)), 0 } };
        if (poll((void *)pf, 2, -1) < 0) continue;
        if (pf[0].revents & 1) { char buf[64]; if (read(c->wake[0], buf, sizeof buf) < 0) { } }
        if (pf[1].revents & (8 | 32)) { link_down(c, "error"); break; }   /* POLLERR | POLLNVAL */
        if (pf[1].revents & (1 | 16)) { if (io_recv(c) < 0) { link_down(c, "closed"); break; } }   /* POLLIN | POLLHUP */
    }
    return NULL;
}

/* ---- session ---------------------------------------------------------------------------------------------------------------- */

static int session_open(comp_t *c) {
    uint8_t p[256]; size_t n = 0;
    uint32_t fps = c->port[c->d->enc ? 0 : 1].def.video.xFramerate >> 16;
    if (c->d->enc) fps = c->port[0].def.video.xFramerate >> 16;
    if (!fps || fps > 240) fps = 30;
    uint32_t col = c->d->audio ? OMX_COLOR_FormatYUV420Planar : raw_color(c);
    p[n++] = (uint8_t)(c->d->enc ? CD_KIND_ENCODER : CD_KIND_DECODER);
    size_t ml = strlen(c->d->mime);
    cd_put16(p + n, (uint32_t)ml); n += 2; memcpy(p + n, c->d->mime, ml); n += ml;
    /* audio: the "width" is the sample rate, the "height" the channel count, the "profile" the AAC object type, the "GOP" the FLAC compression level */
    cd_put32(p + n, c->d->audio ? c->sr : c->w); n += 4; cd_put32(p + n, c->d->audio ? c->ch : c->h); n += 4; cd_put32(p + n, c->d->audio ? 0 : fps); n += 4; cd_put32(p + n, c->bitrate); n += 4;
    p[n++] = (uint8_t)(col == OMX_COLOR_FormatYUV420SemiPlanar ? CD_FMT_NV12 : CD_FMT_I420);
    cd_put32(p + n, c->d->audio ? c->comp : c->gop_frames); n += 4; cd_put32(p + n, c->profile); n += 4; cd_put32(p + n, c->level); n += 4;
    p[n++] = (uint8_t)c->brmode;
    cd_put32(p + n, c->prepend ? CD_OPEN_PREPEND_HEADERS : 0); n += 4;
    if (c->d->audio) { cd_put32(p + n, c->port[1].def.nBufferSize); n += 4; }   /* the host cuts decoded PCM to the size of one output buffer */
    uint8_t r[8]; uint32_t rn = 0;
    int st = cd_request(c->fd, CD_OP_OPEN, c->next_id++, p, (uint32_t)n, r, sizeof r, &rn, 10000);
    if (st != 0) { CD_LOG("the host cannot open the %s (status %d)", c->d->mime, st); return -1; }
    int fl = fcntl(c->fd, 3 /* F_GETFL */);
    fcntl(c->fd, 4 /* F_SETFL */, fl | 0x800 /* O_NONBLOCK */);
    if (pipe2(c->wake, 0x80800 /* O_CLOEXEC | O_NONBLOCK */) != 0) { c->wake[0] = c->wake[1] = -1; return -1; }
    c->io_stop = 0;
    if (pthread_create(&c->io_th, NULL, io_main, c) != 0) return -1;
    c->io_started = 1;
    return 0;
}

static void session_close(comp_t *c) {
    if (c->io_started) {
        __atomic_store_n(&c->io_stop, 1, __ATOMIC_SEQ_CST);
        wake_io(c);
        pthread_join(c->io_th, NULL);
        c->io_started = 0;
        uint8_t b[9]; cd_put32(b, 5); b[4] = CD_OP_CLOSE; cd_put32(b + 5, 0);
        cd_write_all(c->fd, b, 9, 200);
    }
    if (c->wake[0] >= 0) { close(c->wake[0]); close(c->wake[1]); c->wake[0] = c->wake[1] = -1; }
    free(c->scratch); c->scratch = NULL; c->scratch_cap = 0;
    c->txbuf = NULL; c->rx_out = NULL; c->eos_pending = 0; c->reconfig_hold = 0; c->flush_wait = 0; c->want_flush = 0;
}

/* ---- commands --------------------------------------------------------------------------------------------------------------- */

static int all_populated(comp_t *c) {
    for (int i = 0; i < 2; i++) if (c->port[i].def.bEnabled && c->port[i].nhdr < (int)c->port[i].def.nBufferCountActual) return 0;
    return 1;
}
static int none_populated(comp_t *c) { return c->port[0].nhdr == 0 && c->port[1].nhdr == 0; }

/* returns every buffer the component holds on a port to the client */
static void return_buffers(comp_t *c, int pi) {
    OMX_BUFFERHEADERTYPE *list[QCAP + 2]; int n = 0;
    MU_LOCK(&c->mu);
    while (c->port[pi].q.n && n < QCAP) list[n++] = hq_pop(&c->port[pi].q);
    if (pi == 0 && c->txbuf == NULL) { /* a buffer being sent comes back when its send is done */ }
    MU_UNLOCK(&c->mu);
    for (int i = 0; i < n; i++) { if (pi == 0) done_in(c, list[i]); else { list[i]->nFilledLen = 0; list[i]->nFlags = 0; done_out(c, list[i]); } }
}

static void host_flush(comp_t *c) {
    if (!c->io_started) return;
    MU_LOCK(&c->mu);
    c->want_flush = 1;
    MU_UNLOCK(&c->mu);
    wake_io(c);
    MU_LOCK(&c->mu);
    while ((c->want_flush || c->flush_wait || c->txbuf) && !c->failed && !c->dying) CV_WAIT(&c->cv, &c->mu);
    MU_UNLOCK(&c->mu);
}

static void cmd_flush(comp_t *c, int p) {
    for (int i = 0; i < 2; i++) if (p == -1 || p == i) return_buffers(c, i);
    host_flush(c);
    for (int i = 0; i < 2; i++) if (p == -1 || p == i) return_buffers(c, i);   /* what raced in while the host flushed */
    for (int i = 0; i < 2; i++) if (p == -1 || p == i) emit(c, OMX_EventCmdComplete, OMX_CommandFlush, (uint32_t)i);
}

static void cmd_state(comp_t *c, uint32_t to) {
    uint32_t from = (uint32_t)c->state;
    if (to == from) { emit(c, OMX_EventError, (uint32_t)OMX_ErrorSameState, 0); return; }
    if (to == OMX_StateInvalid) { c->state = OMX_StateInvalid; emit(c, OMX_EventError, (uint32_t)OMX_ErrorUndefined, 0); return; }
    if (from == OMX_StateLoaded && to == OMX_StateIdle) {
        MU_LOCK(&c->mu);
        while (!all_populated(c) && !c->dying) CV_WAIT(&c->cv, &c->mu);
        MU_UNLOCK(&c->mu);
        if (c->dying) return;
        if (session_open(c) != 0) { emit(c, OMX_EventError, (uint32_t)OMX_ErrorInsufficientResources, 0); return; }
        MU_LOCK(&c->mu); c->state = OMX_StateIdle; MU_UNLOCK(&c->mu);
    } else if (from == OMX_StateIdle && to == OMX_StateLoaded) {
        MU_LOCK(&c->mu);
        while (!none_populated(c) && !c->dying) CV_WAIT(&c->cv, &c->mu);
        MU_UNLOCK(&c->mu);
        session_close(c);
        MU_LOCK(&c->mu); c->state = OMX_StateLoaded; MU_UNLOCK(&c->mu);
    } else if ((from == OMX_StateIdle || from == OMX_StatePause) && to == OMX_StateExecuting) {
        MU_LOCK(&c->mu); c->state = OMX_StateExecuting; MU_UNLOCK(&c->mu); wake_io(c);
    } else if (from == OMX_StateExecuting && to == OMX_StatePause) {
        MU_LOCK(&c->mu); c->state = OMX_StatePause; MU_UNLOCK(&c->mu);
    } else if ((from == OMX_StateExecuting || from == OMX_StatePause) && to == OMX_StateIdle) {
        MU_LOCK(&c->mu); c->state = OMX_StateIdle; MU_UNLOCK(&c->mu);
        for (int i = 0; i < 2; i++) return_buffers(c, i);
        host_flush(c);
        for (int i = 0; i < 2; i++) return_buffers(c, i);
    } else { emit(c, OMX_EventError, (uint32_t)OMX_ErrorIncorrectStateTransition, 0); return; }
    emit(c, OMX_EventCmdComplete, OMX_CommandStateSet, to);
}

static void cmd_port(comp_t *c, int enable, int p) {
    for (int i = 0; i < 2; i++) {
        if (p != -1 && p != i) continue;
        if (!enable) {
            MU_LOCK(&c->mu); c->port[i].def.bEnabled = 0; MU_UNLOCK(&c->mu);
            return_buffers(c, i);
            MU_LOCK(&c->mu);
            if (c->state != OMX_StateLoaded) while (c->port[i].nhdr > 0 && !c->dying) CV_WAIT(&c->cv, &c->mu);
            MU_UNLOCK(&c->mu);
        } else {
            MU_LOCK(&c->mu);
            c->port[i].def.bEnabled = 1;
            if (c->state != OMX_StateLoaded) while (c->port[i].nhdr < (int)c->port[i].def.nBufferCountActual && !c->dying) CV_WAIT(&c->cv, &c->mu);
            if (i == 1) c->reconfig_hold = 0;
            MU_UNLOCK(&c->mu);
            wake_io(c);
        }
        emit(c, OMX_EventCmdComplete, enable ? OMX_CommandPortEnable : OMX_CommandPortDisable, (uint32_t)i);
    }
}

static void *cmd_main(void *arg) {
    comp_t *c = (comp_t *)arg;
    for (;;) {
        MU_LOCK(&c->mu);
        while (!c->cq_n && !c->dying) CV_WAIT(&c->cv, &c->mu);
        if (c->dying) { MU_UNLOCK(&c->mu); return NULL; }
        uint32_t cmd = c->cq[c->cq_head].cmd, p1 = c->cq[c->cq_head].p1;
        c->cq_head = (c->cq_head + 1) % 32; c->cq_n--;
        MU_UNLOCK(&c->mu);
        if (cmd == OMX_CommandStateSet) cmd_state(c, p1);
        else if (cmd == OMX_CommandFlush) cmd_flush(c, p1 == 0xFFFFFFFFu ? -1 : (int)p1);
        else if (cmd == OMX_CommandPortDisable) cmd_port(c, 0, p1 == 0xFFFFFFFFu ? -1 : (int)p1);
        else if (cmd == OMX_CommandPortEnable) cmd_port(c, 1, p1 == 0xFFFFFFFFu ? -1 : (int)p1);
    }
}

/* ---- the OMX_COMPONENTTYPE entry points --------------------------------------------------------------------------------------- */

#define COMP(h) ((comp_t *)(h))
static int bad_hdr(const void *p, size_t min) { return !p || ((const omx_hdr_t *)p)->nSize < min; }

static OMX_ERRORTYPE c_version(OMX_HANDLETYPE h, char *name, OMX_VERSIONTYPE *cv, OMX_VERSIONTYPE *sv, uint8_t *uuid) {
    comp_t *c = COMP(h);
    if (name) { size_t n = strlen(c->d->name); memcpy(name, c->d->name, n + 1); }
    if (cv) *cv = (OMX_VERSIONTYPE){ 1, 0, 0, 0 };
    if (sv) *sv = (OMX_VERSIONTYPE){ 1, 0, 0, 0 };
    if (uuid) memset(uuid, 0, 128);
    return OMX_ErrorNone;
}

static OMX_ERRORTYPE c_send(OMX_HANDLETYPE h, OMX_U32 cmd, OMX_U32 p1, OMX_PTR data) {
    comp_t *c = COMP(h);
    (void)data;
    if (cmd > OMX_CommandMarkBuffer) return OMX_ErrorBadParameter;
    if (cmd == OMX_CommandMarkBuffer) return OMX_ErrorNotImplemented;
    if ((cmd == OMX_CommandFlush || cmd == OMX_CommandPortDisable || cmd == OMX_CommandPortEnable) && p1 != 0xFFFFFFFFu && p1 > 1) return OMX_ErrorBadPortIndex;
    MU_LOCK(&c->mu);
    if (c->state == OMX_StateInvalid) { MU_UNLOCK(&c->mu); return OMX_ErrorInvalidState; }
    if (c->cq_n >= 32) { MU_UNLOCK(&c->mu); return OMX_ErrorInsufficientResources; }
    c->cq[(c->cq_head + c->cq_n) % 32].cmd = cmd; c->cq[(c->cq_head + c->cq_n) % 32].p1 = p1; c->cq_n++;
    CV_WAKE(&c->cv);
    MU_UNLOCK(&c->mu);
    return OMX_ErrorNone;
}

static int valid_raw_color(uint32_t f, int meta) {
    return f == OMX_COLOR_FormatYUV420Planar || f == OMX_COLOR_FormatYUV420SemiPlanar || (meta && (f == HAL_PIXEL_FORMAT_YV12 || f == OMX_COLOR_FormatAndroidOpaque));
}

/* the colour formats a raw port lists, in the order the client sees them */
static int color_list(const comp_t *c, uint32_t *out) {
    if (c->d->enc) { out[0] = OMX_COLOR_FormatYUV420Planar; out[1] = OMX_COLOR_FormatYUV420SemiPlanar; out[2] = OMX_COLOR_FormatAndroidOpaque; return 3; }
    if (c->port[1].meta) { out[0] = HAL_PIXEL_FORMAT_YV12; return 1; }   /* the window's buffer is YV12 (or RGBA, see rx_deliver) */
    out[0] = OMX_COLOR_FormatYUV420Planar; out[1] = OMX_COLOR_FormatYUV420SemiPlanar; return 2;
}

/* the audio parameters (lock held); set != 0 writes what the client says, 0 reads. The client reads, changes and writes these back, so the fields
 * that matter are the ones named here; the rest stays as it came in. */
static OMX_ERRORTYPE audio_param(comp_t *c, OMX_U32 idx, OMX_PTR pv, int set) {
    if (!c->d->audio) return OMX_ErrorUnsupportedIndex;
    switch (idx) {
    case OMX_IndexParamAudioPortFormat: {
        OMX_AUDIO_PARAM_PORTFORMATTYPE *p = (OMX_AUDIO_PARAM_PORTFORMATTYPE *)pv;
        if (bad_hdr(p, sizeof *p)) return OMX_ErrorBadParameter;
        if (p->nPortIndex > 1) return OMX_ErrorBadPortIndex;
        uint32_t enc = is_raw_port(c, p->nPortIndex) ? OMX_AUDIO_CodingPCM : c->d->coding;
        if (set) return p->eEncoding == enc ? OMX_ErrorNone : OMX_ErrorUnsupportedSetting;
        if (p->nIndex > 0) return OMX_ErrorNoMore;
        p->eEncoding = enc;
        return OMX_ErrorNone;
    }
    case OMX_IndexParamAudioPcm: {
        OMX_AUDIO_PARAM_PCMMODETYPE *p = (OMX_AUDIO_PARAM_PCMMODETYPE *)pv;
        if (bad_hdr(p, sizeof *p)) return OMX_ErrorBadParameter;
        if (p->nPortIndex > 1 || !is_raw_port(c, p->nPortIndex)) return OMX_ErrorBadPortIndex;
        if (set) {
            if (p->nChannels < 1 || p->nChannels > OMX_AUDIO_MAXCHANNELS || p->nSamplingRate < 4000 || p->nSamplingRate > 192000) return OMX_ErrorUnsupportedSetting;
            if (p->nBitPerSample != 8 * PCM_BYTES_PER_SAMPLE || p->eNumData != 0 /* signed */ || !p->bInterleaved) return OMX_ErrorUnsupportedSetting;   /* the host speaks 16-bit interleaved PCM */
            c->ch = p->nChannels; c->sr = p->nSamplingRate;
            return OMX_ErrorNone;
        }
        p->nChannels = c->ch; p->eNumData = 0; p->eEndian = 1; p->bInterleaved = 1; p->nBitPerSample = 8 * PCM_BYTES_PER_SAMPLE;
        p->nSamplingRate = c->sr; p->ePCMMode = 0;
        static const uint32_t map[8][8] = {   /* OMX_AUDIO_CHANNELTYPE: LF 1, RF 2, CF 3, LS 4, RS 5, LFE 6, LR 8, RR 9 */
            { 3 }, { 1, 2 }, { 1, 2, 3 }, { 1, 2, 8, 9 }, { 1, 2, 3, 8, 9 }, { 1, 2, 3, 6, 4, 5 }, { 1, 2, 3, 6, 8, 9, 4 }, { 1, 2, 3, 6, 8, 9, 4, 5 } };
        for (int i = 0; i < OMX_AUDIO_MAXCHANNELS; i++) p->eChannelMapping[i] = 0;
        if (c->ch >= 1 && c->ch <= 8) for (uint32_t i = 0; i < c->ch; i++) p->eChannelMapping[i] = map[c->ch - 1][i];
        return OMX_ErrorNone;
    }
    case OMX_IndexParamAudioAac: {
        OMX_AUDIO_PARAM_AACPROFILETYPE *p = (OMX_AUDIO_PARAM_AACPROFILETYPE *)pv;
        if (c->d->coding != OMX_AUDIO_CodingAAC) return OMX_ErrorUnsupportedIndex;
        if (bad_hdr(p, sizeof *p)) return OMX_ErrorBadParameter;
        if (p->nPortIndex > 1 || is_raw_port(c, p->nPortIndex)) return OMX_ErrorBadPortIndex;
        if (set) {
            if (p->nChannels >= 1 && p->nChannels <= OMX_AUDIO_MAXCHANNELS) c->ch = p->nChannels;
            if (p->nSampleRate >= 4000 && p->nSampleRate <= 192000) c->sr = p->nSampleRate;
            if (p->nBitRate) c->bitrate = p->nBitRate;
            if (p->eAACProfile) c->profile = p->eAACProfile;
            return OMX_ErrorNone;
        }
        p->nChannels = c->ch; p->nSampleRate = c->sr; p->nBitRate = c->bitrate; p->nAudioBandWidth = 0; p->nFrameLength = 0;
        p->nAACtools = OMX_AUDIO_AACToolAll; p->nAACERtools = 0; p->eAACProfile = c->profile; p->eAACStreamFormat = OMX_AUDIO_AACStreamFormatMP4FF;
        p->eChannelMode = c->ch == 1 ? 1 /* mono */ : 0 /* stereo */;
        return OMX_ErrorNone;
    }
    case OMX_IndexParamAudioMp3: {
        OMX_AUDIO_PARAM_MP3TYPE *p = (OMX_AUDIO_PARAM_MP3TYPE *)pv;
        if (c->d->coding != OMX_AUDIO_CodingMP3) return OMX_ErrorUnsupportedIndex;
        if (bad_hdr(p, sizeof *p)) return OMX_ErrorBadParameter;
        if (p->nPortIndex > 1 || is_raw_port(c, p->nPortIndex)) return OMX_ErrorBadPortIndex;
        if (set) {
            if (p->nChannels >= 1 && p->nChannels <= 2) c->ch = p->nChannels;
            if (p->nSampleRate >= 4000 && p->nSampleRate <= 192000) c->sr = p->nSampleRate;
            if (p->nBitRate) c->bitrate = p->nBitRate;
            return OMX_ErrorNone;
        }
        p->nChannels = c->ch; p->nSampleRate = c->sr; p->nBitRate = c->bitrate; p->nAudioBandWidth = 0; p->eChannelMode = c->ch == 1 ? 1 : 0; p->eFormat = 0;
        return OMX_ErrorNone;
    }
    case OMX_IndexParamAudioFlac: {
        OMX_AUDIO_PARAM_FLACTYPE *p = (OMX_AUDIO_PARAM_FLACTYPE *)pv;
        if (c->d->coding != OMX_AUDIO_CodingFLAC) return OMX_ErrorUnsupportedIndex;
        if (bad_hdr(p, sizeof *p)) return OMX_ErrorBadParameter;
        if (p->nPortIndex > 1 || is_raw_port(c, p->nPortIndex)) return OMX_ErrorBadPortIndex;
        if (set) {
            if (p->nChannels >= 1 && p->nChannels <= 8) c->ch = p->nChannels;
            if (p->nSampleRate >= 4000 && p->nSampleRate <= 655350) c->sr = p->nSampleRate;
            if (p->nCompressionLevel <= 8) c->comp = p->nCompressionLevel;
            return OMX_ErrorNone;
        }
        p->nChannels = c->ch; p->nSampleRate = c->sr; p->nCompressionLevel = c->comp;
        return OMX_ErrorNone;
    }
    case OMX_IndexParamAudioAndroidOpus: {
        OMX_AUDIO_PARAM_ANDROID_OPUSTYPE *p = (OMX_AUDIO_PARAM_ANDROID_OPUSTYPE *)pv;
        if (c->d->coding != OMX_AUDIO_CodingAndroidOPUS) return OMX_ErrorUnsupportedIndex;
        if (bad_hdr(p, sizeof *p)) return OMX_ErrorBadParameter;
        if (p->nPortIndex > 1 || is_raw_port(c, p->nPortIndex)) return OMX_ErrorBadPortIndex;
        if (set) {
            if (p->nChannels >= 1 && p->nChannels <= OMX_AUDIO_MAXCHANNELS) c->ch = p->nChannels;
            if (p->nSampleRate >= 4000 && p->nSampleRate <= 192000) c->sr = p->nSampleRate;
            return OMX_ErrorNone;
        }
        p->nChannels = c->ch; p->nSampleRate = c->sr; p->nBitRate = c->bitrate; p->nAudioBandWidth = 0;
        return OMX_ErrorNone;
    }
    default: return OMX_ErrorUnsupportedIndex;
    }
}

/* Some clients pass OMX_PARAM_PORTDEFINITIONTYPE without pNativeRender / pNativeWindow (96 bytes on 64-bit, 88 on 32-bit, against 112 / 96
   with them). The plugin's copy has them; a client that sends the shorter struct gets, and sends, only what its nSize covers. */
typedef struct {
    OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex, eDir, nBufferCountActual, nBufferCountMin, nBufferSize;
    OMX_U32 bEnabled, bPopulated, eDomain;
    char *cMIMEType;
    OMX_U32 nFrameWidth, nFrameHeight; OMX_S32 nStride; OMX_U32 nSliceHeight, nBitrate, xFramerate, bFlagErrorConcealment;
    OMX_U32 eCompressionFormat, eColorFormat;
    OMX_U32 bBuffersContiguous, nBufferAlignment;
} portdef_compact_t;

/* 0: too small, 1: the full struct, 2: the compact one */
static int portdef_layout(const OMX_PARAM_PORTDEFINITIONTYPE *p) {
    static int logged;
    uint32_t n = ((const omx_hdr_t *)p)->nSize;
    if (n != sizeof *p && !logged) { logged = 1; CD_LOG("port definition: client nSize %u, plugin struct %u, compact %u", n, (unsigned)sizeof *p, (unsigned)sizeof(portdef_compact_t)); }
    if (n >= sizeof *p) return 1;
    return n >= sizeof(portdef_compact_t) ? 2 : 0;
}
static void portdef_to_compact(portdef_compact_t *d, const OMX_PARAM_PORTDEFINITIONTYPE *s) {
    d->nSize = s->nSize; d->nVersion = s->nVersion; d->nPortIndex = s->nPortIndex; d->eDir = s->eDir;
    d->nBufferCountActual = s->nBufferCountActual; d->nBufferCountMin = s->nBufferCountMin; d->nBufferSize = s->nBufferSize;
    d->bEnabled = s->bEnabled; d->bPopulated = s->bPopulated; d->eDomain = s->eDomain;
    d->cMIMEType = s->video.cMIMEType; d->nFrameWidth = s->video.nFrameWidth; d->nFrameHeight = s->video.nFrameHeight; d->nStride = s->video.nStride;
    d->nSliceHeight = s->video.nSliceHeight; d->nBitrate = s->video.nBitrate; d->xFramerate = s->video.xFramerate;
    d->bFlagErrorConcealment = s->video.bFlagErrorConcealment; d->eCompressionFormat = s->video.eCompressionFormat; d->eColorFormat = s->video.eColorFormat;
    d->bBuffersContiguous = s->bBuffersContiguous; d->nBufferAlignment = s->nBufferAlignment;
}
static void portdef_from_compact(OMX_PARAM_PORTDEFINITIONTYPE *d, const portdef_compact_t *s) {
    memset(d, 0, sizeof *d);
    d->nSize = (OMX_U32)sizeof *d; d->nVersion = s->nVersion; d->nPortIndex = s->nPortIndex; d->eDir = s->eDir;
    d->nBufferCountActual = s->nBufferCountActual; d->nBufferCountMin = s->nBufferCountMin; d->nBufferSize = s->nBufferSize;
    d->bEnabled = s->bEnabled; d->bPopulated = s->bPopulated; d->eDomain = s->eDomain;
    d->video.cMIMEType = s->cMIMEType; d->video.nFrameWidth = s->nFrameWidth; d->video.nFrameHeight = s->nFrameHeight; d->video.nStride = s->nStride;
    d->video.nSliceHeight = s->nSliceHeight; d->video.nBitrate = s->nBitrate; d->video.xFramerate = s->xFramerate;
    d->video.bFlagErrorConcealment = s->bFlagErrorConcealment; d->video.eCompressionFormat = s->eCompressionFormat; d->video.eColorFormat = s->eColorFormat;
    d->bBuffersContiguous = s->bBuffersContiguous; d->nBufferAlignment = s->nBufferAlignment;
}

static OMX_ERRORTYPE c_get_param(OMX_HANDLETYPE h, OMX_U32 idx, OMX_PTR pv) {
    comp_t *c = COMP(h);
    if (!pv) return OMX_ErrorBadParameter;
    if (c->d->audio && ((idx >> 24) == 0x06 || (idx >> 20) == 0x6F6)) return OMX_ErrorUnsupportedIndex;   /* the video parameters (0x06......, the VP8/HEVC/VP9 ones) */
    MU_LOCK(&c->mu);
    OMX_ERRORTYPE e = OMX_ErrorNone;
    switch (idx) {
    case OMX_IndexParamVideoInit: case OMX_IndexParamAudioInit: case OMX_IndexParamImageInit: case OMX_IndexParamOtherInit: {
        OMX_PORT_PARAM_TYPE *p = (OMX_PORT_PARAM_TYPE *)pv;
        if (bad_hdr(p, sizeof *p)) { e = OMX_ErrorBadParameter; break; }
        p->nPorts = (idx == OMX_IndexParamVideoInit && !c->d->audio) || (idx == OMX_IndexParamAudioInit && c->d->audio) ? 2 : 0; p->nStartPortNumber = 0;
        break;
    }
    case OMX_IndexParamPortDefinition: {
        OMX_PARAM_PORTDEFINITIONTYPE *p = (OMX_PARAM_PORTDEFINITIONTYPE *)pv;
        int lay = p ? portdef_layout(p) : 0;
        if (lay == 2 && c->d->audio) lay = 0;   /* the compact layout is a video one */
        if (!lay) { e = OMX_ErrorBadParameter; break; }
        if (p->nPortIndex > 1) { e = OMX_ErrorBadPortIndex; break; }
        port_t *pt = &c->port[p->nPortIndex];
        pt->def.bPopulated = pt->nhdr >= (int)pt->def.nBufferCountActual;
        if (lay == 1) *p = pt->def;
        else { portdef_compact_t cp; portdef_to_compact(&cp, &pt->def); cp.nSize = ((omx_hdr_t *)p)->nSize; memcpy(p, &cp, sizeof cp); }   /* only what the client's struct holds */
        break;
    }
    case OMX_IndexParamVideoPortFormat: {
        OMX_VIDEO_PARAM_PORTFORMATTYPE *p = (OMX_VIDEO_PARAM_PORTFORMATTYPE *)pv;
        if (bad_hdr(p, sizeof *p)) { e = OMX_ErrorBadParameter; break; }
        if (p->nPortIndex > 1) { e = OMX_ErrorBadPortIndex; break; }
        p->xFramerate = c->port[p->nPortIndex].def.video.xFramerate;
        if (is_raw_port(c, p->nPortIndex)) {
            uint32_t l[4]; int n = color_list(c, l);
            if (p->nIndex >= (uint32_t)n) { e = OMX_ErrorNoMore; break; }
            p->eCompressionFormat = OMX_VIDEO_CodingUnused; p->eColorFormat = l[p->nIndex];
        } else {
            if (p->nIndex > 0) { e = OMX_ErrorNoMore; break; }
            p->eCompressionFormat = c->d->coding; p->eColorFormat = OMX_COLOR_FormatUnused;
        }
        break;
    }
    case OMX_IndexParamStandardComponentRole: {
        OMX_PARAM_COMPONENTROLETYPE *p = (OMX_PARAM_COMPONENTROLETYPE *)pv;
        if (bad_hdr(p, sizeof *p)) { e = OMX_ErrorBadParameter; break; }
        size_t n = strlen(c->d->role); memcpy(p->cRole, c->d->role, n + 1);
        break;
    }
    case OMX_IndexParamVideoProfileLevelQuerySupported: {
        OMX_VIDEO_PARAM_PROFILELEVELTYPE *p = (OMX_VIDEO_PARAM_PROFILELEVELTYPE *)pv;
        if (bad_hdr(p, sizeof *p)) { e = OMX_ErrorBadParameter; break; }
        if (c->d->coding == OMX_VIDEO_CodingHEVC) {   /* without an answer here findDecoderForFormat never picks the hardware decoder for HEVC */
            if (p->nProfileIndex >= 1) { e = OMX_ErrorNoMore; break; }
            p->eProfile = OMX_VIDEO_HEVCProfileMain; p->eLevel = OMX_VIDEO_HEVCMainTierLevel62; break;
        }
        static const uint32_t avc[3] = { 0x01, 0x02, 0x08 };   /* baseline, main, high: the highest level the host reports is checked there */
        if (c->d->coding != OMX_VIDEO_CodingAVC || p->nProfileIndex >= 3) { e = OMX_ErrorNoMore; break; }
        p->eProfile = avc[p->nProfileIndex]; p->eLevel = 0x8000;   /* OMX_VIDEO_AVCLevel51 */
        break;
    }
    case OMX_IndexParamVideoProfileLevelCurrent: {
        OMX_VIDEO_PARAM_PROFILELEVELTYPE *p = (OMX_VIDEO_PARAM_PROFILELEVELTYPE *)pv;
        if (bad_hdr(p, sizeof *p)) { e = OMX_ErrorBadParameter; break; }
        p->eProfile = c->profile; p->eLevel = c->level;
        break;
    }
    case OMX_IndexParamVideoBitrate: {
        OMX_VIDEO_PARAM_BITRATETYPE *p = (OMX_VIDEO_PARAM_BITRATETYPE *)pv;
        if (bad_hdr(p, sizeof *p)) { e = OMX_ErrorBadParameter; break; }
        p->eControlRate = c->brmode; p->nTargetBitrate = c->bitrate;
        break;
    }
    case OMX_IndexParamVideoAndroidRequiresSwRenderer: {   /* the frames are written into the window's buffer: no software renderer needed */
        OMX_PARAM_U32TYPE *p = (OMX_PARAM_U32TYPE *)pv;
        if (bad_hdr(p, sizeof *p)) { e = OMX_ErrorBadParameter; break; }
        p->nU32 = 0;
        break;
    }
    case OMX_IndexParamVideoAndroidImageGrid: e = OMX_ErrorUnsupportedIndex; break;   /* no tiled (HEIC grid) output */
    case AEMU_IdxGetNativeUsage: {
        GetAndroidNativeBufferUsageParams *p = (GetAndroidNativeBufferUsageParams *)pv;
        if (bad_hdr(p, sizeof *p)) { e = OMX_ErrorBadParameter; break; }
        p->nUsage = GRALLOC_USAGE_SW_WRITE_OFTEN;   /* the decoder writes the window's buffer with the CPU */
        break;
    }
    case OMX_IndexParamVideoAvc: case OMX_IndexParamVideoH263: case OMX_IndexParamVideoMpeg4: case OMX_IndexParamVideoVp8:
    case OMX_IndexParamVideoHevc: case OMX_IndexParamVideoVp9: case OMX_IndexParamVideoAndroidVp8Encoder:
        break;   /* the client reads, changes and writes these back: the struct it passed is a fine start */
    default: e = audio_param(c, idx, pv, 0);
    }
    MU_UNLOCK(&c->mu);
    return e;
}

static OMX_ERRORTYPE c_set_param(OMX_HANDLETYPE h, OMX_U32 idx, OMX_PTR pv) {
    comp_t *c = COMP(h);
    if (!pv) return OMX_ErrorBadParameter;
    if (c->d->audio && ((idx >> 24) == 0x06 || (idx >> 20) == 0x6F6)) return OMX_ErrorUnsupportedIndex;   /* the video parameters (0x06......, the VP8/HEVC/VP9 ones) */
    MU_LOCK(&c->mu);
    OMX_ERRORTYPE e = OMX_ErrorNone;
    switch (idx) {
    case OMX_IndexParamPortDefinition: {
        OMX_PARAM_PORTDEFINITIONTYPE *p = (OMX_PARAM_PORTDEFINITIONTYPE *)pv;
        OMX_PARAM_PORTDEFINITIONTYPE full;
        int lay = p ? portdef_layout(p) : 0;
        if (lay == 2 && c->d->audio) lay = 0;
        if (!lay) { e = OMX_ErrorBadParameter; break; }
        if (lay == 2) { portdef_from_compact(&full, (const portdef_compact_t *)p); p = &full; }
        if (p->nPortIndex > 1) { e = OMX_ErrorBadPortIndex; break; }
        port_t *pt = &c->port[p->nPortIndex];
        if (p->nBufferCountActual < pt->def.nBufferCountMin || p->nBufferCountActual > MAXB) { e = OMX_ErrorBadParameter; break; }
        if (c->d->audio) {   /* the encoding of a PCM port is set to PCM by the client; the buffers' number and size are what is open */
            pt->def.nBufferCountActual = p->nBufferCountActual;
            if (p->nBufferSize > pt->def.nBufferSize && p->nBufferSize <= (4u << 20)) pt->def.nBufferSize = p->nBufferSize;
            break;
        }
        uint32_t w = p->video.nFrameWidth, hh = p->video.nFrameHeight;
        if (w && hh) {
            if (w > 8192 || hh > 8192) { e = OMX_ErrorUnsupportedSetting; break; }
            c->w = w; c->h = hh;
        }
        pt->def.nBufferCountActual = p->nBufferCountActual;
        if (p->video.xFramerate) pt->def.video.xFramerate = p->video.xFramerate;
        if (is_raw_port(c, p->nPortIndex)) {
            if (p->video.eColorFormat != pt->def.video.eColorFormat && !valid_raw_color(p->video.eColorFormat, pt->meta)) { e = OMX_ErrorUnsupportedSetting; break; }
            pt->def.video.eColorFormat = p->video.eColorFormat;
        } else {
            if (p->video.nBitrate) c->bitrate = p->video.nBitrate;
            pt->def.video.nBitrate = c->bitrate;
            if (p->nBufferSize > pt->def.nBufferSize) pt->def.nBufferSize = p->nBufferSize;
        }
        geometry(c);
        break;
    }
    case OMX_IndexParamVideoPortFormat: {
        OMX_VIDEO_PARAM_PORTFORMATTYPE *p = (OMX_VIDEO_PARAM_PORTFORMATTYPE *)pv;
        if (bad_hdr(p, sizeof *p)) { e = OMX_ErrorBadParameter; break; }
        if (p->nPortIndex > 1) { e = OMX_ErrorBadPortIndex; break; }
        port_t *pt = &c->port[p->nPortIndex];
        if (is_raw_port(c, p->nPortIndex)) {
            if (!valid_raw_color(p->eColorFormat, pt->meta || c->d->enc)) { e = OMX_ErrorUnsupportedSetting; break; }
            pt->def.video.eColorFormat = p->eColorFormat;
        } else if (p->eCompressionFormat != c->d->coding) { e = OMX_ErrorUnsupportedSetting; break; }
        if (p->xFramerate) pt->def.video.xFramerate = p->xFramerate;
        break;
    }
    case OMX_IndexParamStandardComponentRole: {
        OMX_PARAM_COMPONENTROLETYPE *p = (OMX_PARAM_COMPONENTROLETYPE *)pv;
        if (bad_hdr(p, sizeof *p)) { e = OMX_ErrorBadParameter; break; }
        if (strcmp((const char *)p->cRole, c->d->role) != 0) e = OMX_ErrorUnsupportedSetting;
        break;
    }
    case OMX_IndexParamVideoBitrate: {
        OMX_VIDEO_PARAM_BITRATETYPE *p = (OMX_VIDEO_PARAM_BITRATETYPE *)pv;
        if (bad_hdr(p, sizeof *p)) { e = OMX_ErrorBadParameter; break; }
        c->brmode = p->eControlRate; if (p->nTargetBitrate) c->bitrate = p->nTargetBitrate;
        c->port[1].def.video.nBitrate = c->bitrate;
        break;
    }
    case OMX_IndexParamVideoProfileLevelCurrent: {
        OMX_VIDEO_PARAM_PROFILELEVELTYPE *p = (OMX_VIDEO_PARAM_PROFILELEVELTYPE *)pv;
        if (bad_hdr(p, sizeof *p)) { e = OMX_ErrorBadParameter; break; }
        c->profile = p->eProfile; c->level = p->eLevel;
        break;
    }
    case OMX_IndexParamVideoAvc: {   /* OMX_VIDEO_PARAM_AVCTYPE: nPFrames at 20, eProfile at 60, eLevel at 64 */
        uint32_t *u = (uint32_t *)pv;
        if (bad_hdr(pv, 68)) { e = OMX_ErrorBadParameter; break; }
        c->gop_frames = u[5] + 1; c->profile = u[15]; c->level = u[16];
        break;
    }
    case OMX_IndexParamVideoH263: case OMX_IndexParamVideoMpeg4: case OMX_IndexParamVideoVp8: case OMX_IndexParamVideoHevc:
    case OMX_IndexParamVideoVp9: case OMX_IndexParamVideoAndroidVp8Encoder:
        break;   /* accepted, the host codec decides these */
    case AEMU_IdxStoreANWBuffer: {
        StoreMetaDataInBuffersParams *p = (StoreMetaDataInBuffersParams *)pv;
        if (bad_hdr(p, sizeof *p)) { e = OMX_ErrorBadParameter; break; }
        if (p->nPortIndex > 1) { e = OMX_ErrorBadPortIndex; break; }
        if (!is_raw_port(c, p->nPortIndex)) { e = OMX_ErrorUnsupportedSetting; break; }   /* compressed data is never metadata */
        ahb_init();
        if (p->bStoreMetaData && !(g_ahb_lock && g_ahb_unlock && g_ahb_describe)) { e = OMX_ErrorUnsupportedSetting; break; }
        port_t *pt = &c->port[p->nPortIndex];
        pt->meta = p->bStoreMetaData != 0;
        if (!c->d->enc) pt->def.video.eColorFormat = pt->meta ? HAL_PIXEL_FORMAT_YV12 : OMX_COLOR_FormatYUV420Planar;
        else pt->def.video.eColorFormat = pt->meta ? OMX_COLOR_FormatAndroidOpaque : OMX_COLOR_FormatYUV420Planar;
        geometry(c);
        break;
    }
    case AEMU_IdxPrependSpsPps: {
        PrependSPSPPSToIDRFramesParams *p = (PrependSPSPPSToIDRFramesParams *)pv;
        if (bad_hdr(p, sizeof *p)) { e = OMX_ErrorBadParameter; break; }
        c->prepend = p->bEnable != 0;
        break;
    }
    case AEMU_IdxConsumerUsage: break;
    default: e = audio_param(c, idx, pv, 1);
    }
    MU_UNLOCK(&c->mu);
    return e;
}

static void queue_ctl(comp_t *c, uint32_t key, uint32_t value) {   /* lock held */
    if (!c->io_started) return;
    for (int i = 0; i < c->nctl; i++) if (c->ctl[i][0] == key) { c->ctl[i][1] = value; return; }
    if (c->nctl < NCTL) { c->ctl[c->nctl][0] = key; c->ctl[c->nctl][1] = value; c->nctl++; }
}

static OMX_ERRORTYPE c_set_config(OMX_HANDLETYPE h, OMX_U32 idx, OMX_PTR pv) {
    comp_t *c = COMP(h);
    if (!pv) return OMX_ErrorBadParameter;
    OMX_ERRORTYPE e = OMX_ErrorNone;
    MU_LOCK(&c->mu);
    switch (idx) {
    case OMX_IndexConfigVideoBitrate: {
        OMX_VIDEO_CONFIG_BITRATETYPE *p = (OMX_VIDEO_CONFIG_BITRATETYPE *)pv;
        if (bad_hdr(p, sizeof *p)) { e = OMX_ErrorBadParameter; break; }
        c->bitrate = p->nEncodeBitrate; queue_ctl(c, CD_CFG_BITRATE, c->bitrate);
        break;
    }
    case OMX_IndexConfigVideoFramerate: {
        OMX_CONFIG_FRAMERATETYPE *p = (OMX_CONFIG_FRAMERATETYPE *)pv;
        if (bad_hdr(p, sizeof *p)) { e = OMX_ErrorBadParameter; break; }
        queue_ctl(c, CD_CFG_FRAMERATE, p->xEncodeFramerate >> 16);
        break;
    }
    case OMX_IndexConfigVideoIntraVOPRefresh: {
        OMX_CONFIG_INTRAREFRESHVOPTYPE *p = (OMX_CONFIG_INTRAREFRESHVOPTYPE *)pv;
        if (bad_hdr(p, sizeof *p)) { e = OMX_ErrorBadParameter; break; }
        if (p->IntraRefreshVOP) queue_ctl(c, CD_CFG_SYNC, 1);
        break;
    }
    case OMX_IndexConfigAndroidIntraRefresh: break;
    default: e = OMX_ErrorUnsupportedIndex;
    }
    MU_UNLOCK(&c->mu);
    if (e == OMX_ErrorNone) wake_io(c);
    return e;
}

static OMX_ERRORTYPE c_get_config(OMX_HANDLETYPE h, OMX_U32 idx, OMX_PTR pv) {
    comp_t *c = COMP(h);
    if (!pv) return OMX_ErrorBadParameter;
    if (idx != OMX_IndexConfigCommonOutputCrop) return OMX_ErrorUnsupportedIndex;
    OMX_CONFIG_RECTTYPE *p = (OMX_CONFIG_RECTTYPE *)pv;
    if (bad_hdr(p, sizeof *p)) return OMX_ErrorBadParameter;
    if (p->nPortIndex != 1) return OMX_ErrorUndefined;
    MU_LOCK(&c->mu);
    p->nLeft = 0; p->nTop = 0; p->nWidth = c->w; p->nHeight = c->h;   /* the bridge delivers the visible picture only */
    MU_UNLOCK(&c->mu);
    return OMX_ErrorNone;
}

static OMX_ERRORTYPE c_ext_index(OMX_HANDLETYPE h, char *name, OMX_U32 *idx) {
    (void)h;
    if (!name || !idx) return OMX_ErrorBadParameter;
    static const struct { const char *n; uint32_t i; } t[] = {
        { "OMX.google.android.index.storeANWBufferInMetadata", AEMU_IdxStoreANWBuffer },
        { "OMX.google.android.index.getAndroidNativeBufferUsage", AEMU_IdxGetNativeUsage },
        { "OMX.google.android.index.prependSPSPPSToIDRFrames", AEMU_IdxPrependSpsPps },
        { "OMX.google.android.index.AndroidNativeBufferConsumerUsage", AEMU_IdxConsumerUsage },
    };
    for (unsigned i = 0; i < sizeof t / sizeof t[0]; i++) if (!strcmp(name, t[i].n)) { *idx = t[i].i; return OMX_ErrorNone; }
    return OMX_ErrorUnsupportedIndex;
}

static OMX_ERRORTYPE c_get_state(OMX_HANDLETYPE h, OMX_U32 *st) {
    comp_t *c = COMP(h);
    if (!st) return OMX_ErrorBadParameter;
    MU_LOCK(&c->mu); *st = (OMX_U32)c->state; MU_UNLOCK(&c->mu);
    return OMX_ErrorNone;
}

static OMX_ERRORTYPE c_tunnel(OMX_HANDLETYPE h, OMX_U32 a, OMX_HANDLETYPE b, OMX_U32 d, OMX_PTR e) { (void)h; (void)a; (void)b; (void)d; (void)e; return OMX_ErrorNotImplemented; }
static OMX_ERRORTYPE c_egl(OMX_HANDLETYPE h, OMX_BUFFERHEADERTYPE **b, OMX_U32 p, OMX_PTR a, void *i) { (void)h; (void)b; (void)p; (void)a; (void)i; return OMX_ErrorNotImplemented; }

static OMX_ERRORTYPE add_buffer(comp_t *c, OMX_BUFFERHEADERTYPE **out, OMX_U32 pi, OMX_PTR priv, OMX_U32 size, OMX_U8 *buf) {
    if (!out || pi > 1 || !size) return pi > 1 ? OMX_ErrorBadPortIndex : OMX_ErrorBadParameter;
    OMX_U8 *mem = buf;
    int owned = 0;
    if (!mem) { mem = (OMX_U8 *)malloc(size); if (!mem) return OMX_ErrorInsufficientResources; memset(mem, 0, size); owned = 1; }
    OMX_BUFFERHEADERTYPE *hd = (OMX_BUFFERHEADERTYPE *)calloc(1, sizeof *hd);
    if (!hd) { if (owned) free(mem); return OMX_ErrorInsufficientResources; }
    MU_LOCK(&c->mu);
    port_t *p = &c->port[pi];
    if (p->nhdr >= MAXB) { MU_UNLOCK(&c->mu); free(hd); if (owned) free(mem); return OMX_ErrorInsufficientResources; }
    hd->nSize = sizeof *hd; hd->nVersion = (OMX_VERSIONTYPE){ 1, 0, 0, 0 };
    hd->pBuffer = mem; hd->nAllocLen = size; hd->pAppPrivate = priv;
    if (pi == 0) hd->nInputPortIndex = 0; else hd->nOutputPortIndex = 1;
    p->hdr[p->nhdr] = hd; p->owned[p->nhdr] = (uint8_t)owned; p->nhdr++;
    p->def.bPopulated = p->nhdr >= (int)p->def.nBufferCountActual;
    CV_WAKE(&c->cv);
    MU_UNLOCK(&c->mu);
    *out = hd;
    return OMX_ErrorNone;
}
static OMX_ERRORTYPE c_use(OMX_HANDLETYPE h, OMX_BUFFERHEADERTYPE **o, OMX_U32 pi, OMX_PTR priv, OMX_U32 size, OMX_U8 *buf) { return buf ? add_buffer(COMP(h), o, pi, priv, size, buf) : OMX_ErrorBadParameter; }
static OMX_ERRORTYPE c_alloc(OMX_HANDLETYPE h, OMX_BUFFERHEADERTYPE **o, OMX_U32 pi, OMX_PTR priv, OMX_U32 size) { return add_buffer(COMP(h), o, pi, priv, size, NULL); }

static OMX_ERRORTYPE c_free(OMX_HANDLETYPE h, OMX_U32 pi, OMX_BUFFERHEADERTYPE *hd) {
    comp_t *c = COMP(h);
    if (pi > 1 || !hd) return OMX_ErrorBadParameter;
    MU_LOCK(&c->mu);
    port_t *p = &c->port[pi];
    int i = 0;
    while (i < p->nhdr && p->hdr[i] != hd) i++;
    if (i == p->nhdr) { MU_UNLOCK(&c->mu); return OMX_ErrorBadParameter; }
    int owned = p->owned[i];
    for (int k = i + 1; k < p->nhdr; k++) { p->hdr[k - 1] = p->hdr[k]; p->owned[k - 1] = p->owned[k]; }
    p->nhdr--; p->def.bPopulated = 0;
    CV_WAKE(&c->cv);
    MU_UNLOCK(&c->mu);
    if (owned) free(hd->pBuffer);
    free(hd);
    return OMX_ErrorNone;
}

static OMX_ERRORTYPE c_empty(OMX_HANDLETYPE h, OMX_BUFFERHEADERTYPE *hd) {
    comp_t *c = COMP(h);
    if (!hd || hd->nInputPortIndex != 0) return OMX_ErrorBadPortIndex;
    MU_LOCK(&c->mu);
    if (c->state < OMX_StateIdle || !c->port[0].def.bEnabled || c->failed) { MU_UNLOCK(&c->mu); return OMX_ErrorIncorrectStateOperation; }
    if (c->port[0].q.n >= QCAP) { MU_UNLOCK(&c->mu); return OMX_ErrorInsufficientResources; }
    hq_push(&c->port[0].q, hd);
    MU_UNLOCK(&c->mu);
    wake_io(c);
    return OMX_ErrorNone;
}

static OMX_ERRORTYPE c_fill(OMX_HANDLETYPE h, OMX_BUFFERHEADERTYPE *hd) {
    comp_t *c = COMP(h);
    if (!hd || hd->nOutputPortIndex != 1) return OMX_ErrorBadPortIndex;
    MU_LOCK(&c->mu);
    if (c->state < OMX_StateIdle || !c->port[1].def.bEnabled || c->failed) { MU_UNLOCK(&c->mu); return OMX_ErrorIncorrectStateOperation; }
    if (c->port[1].q.n >= QCAP) { MU_UNLOCK(&c->mu); return OMX_ErrorInsufficientResources; }
    hd->nFilledLen = 0; hd->nOffset = 0; hd->nFlags = 0;
    hq_push(&c->port[1].q, hd);
    MU_UNLOCK(&c->mu);
    wake_io(c);
    return OMX_ErrorNone;
}

static OMX_ERRORTYPE c_set_cb(OMX_HANDLETYPE h, OMX_CALLBACKTYPE *cb, OMX_PTR app) {
    comp_t *c = COMP(h);
    if (!cb) return OMX_ErrorBadParameter;
    MU_LOCK(&c->mu); c->cb = *cb; c->app = app; c->have_cb = 1; MU_UNLOCK(&c->mu);
    return OMX_ErrorNone;
}

static OMX_ERRORTYPE c_role(OMX_HANDLETYPE h, OMX_U8 *role, OMX_U32 i) {
    comp_t *c = COMP(h);
    if (i > 0) return OMX_ErrorNoMore;
    size_t n = strlen(c->d->role); memcpy(role, c->d->role, n + 1);
    return OMX_ErrorNone;
}

static OMX_ERRORTYPE c_deinit(OMX_HANDLETYPE h) {
    comp_t *c = COMP(h);
    MU_LOCK(&c->mu);
    c->dying = 1; c->have_cb = 0;
    CV_WAKE(&c->cv);
    MU_UNLOCK(&c->mu);
    if (c->cmd_started) { pthread_join(c->cmd_th, NULL); c->cmd_started = 0; }
    session_close(c);
    if (c->fd >= 0) { close(c->fd); c->fd = -1; }
    for (int i = 0; i < 2; i++) for (int k = 0; k < c->port[i].nhdr; k++) { if (c->port[i].owned[k]) free(c->port[i].hdr[k]->pBuffer); free(c->port[i].hdr[k]); }
    return OMX_ErrorNone;
}

/* ---- the plugin class -------------------------------------------------------------------------------------------------------- */

static const cdesc_t *find_desc(const plugin_t *p, const char *name) {
    for (int i = 0; i < p->n; i++) if (!strcmp(p->d[i].name, name)) return &p->d[i];
    return NULL;
}

static OMX_ERRORTYPE pl_make(plugin_t *pl, const char *name, const OMX_CALLBACKTYPE *cb, OMX_PTR app, OMX_COMPONENTTYPE **out) {
    if (!name || !out) return OMX_ErrorBadParameter;
    *out = NULL;
    const cdesc_t *d = find_desc(pl, name);
    if (!d) return OMX_ErrorComponentNotFound;
    comp_t *c = (comp_t *)calloc(1, sizeof *c);
    if (!c) return OMX_ErrorInsufficientResources;
    c->d = d; c->fd = -1; c->wake[0] = c->wake[1] = -1; c->next_id = 2;
    pthread_mutex_init((void *)&c->mu, NULL); pthread_cond_init((void *)&c->cv, NULL);
    /* one connection per instance; the host refuses it when it runs as many codecs as it can, and the framework then takes the next codec */
    c->fd = cd_connect(CD_SOCKET);
    uint32_t used = 0, limit = 0;
    if (c->fd < 0 || cd_hello(c->fd, &used, &limit) != 0) {
        CD_LOG("no codec on the host for %s (%u of %u in use)", name, used, limit);
        if (c->fd >= 0) close(c->fd);
        free(c);
        return OMX_ErrorInsufficientResources;
    }
    c->ct.nSize = sizeof c->ct; c->ct.nVersion = (OMX_VERSIONTYPE){ 1, 0, 0, 0 };
    c->ct.pComponentPrivate = c;
    c->ct.GetComponentVersion = c_version; c->ct.SendCommand = c_send; c->ct.GetParameter = c_get_param; c->ct.SetParameter = c_set_param;
    c->ct.GetConfig = c_get_config; c->ct.SetConfig = c_set_config; c->ct.GetExtensionIndex = c_ext_index; c->ct.GetState = c_get_state;
    c->ct.ComponentTunnelRequest = c_tunnel; c->ct.UseBuffer = c_use; c->ct.AllocateBuffer = c_alloc; c->ct.FreeBuffer = c_free;
    c->ct.EmptyThisBuffer = c_empty; c->ct.FillThisBuffer = c_fill; c->ct.SetCallbacks = c_set_cb; c->ct.ComponentDeInit = c_deinit;
    c->ct.UseEGLImage = c_egl; c->ct.ComponentRoleEnum = c_role;
    init_ports(c);
    if (cb) { c->cb = *cb; c->app = app; c->have_cb = 1; }
    if (pthread_create(&c->cmd_th, NULL, cmd_main, c) != 0) { close(c->fd); free(c); return OMX_ErrorInsufficientResources; }
    c->cmd_started = 1;
    *out = &c->ct;
    CD_LOG("%s opened (%u of %u codecs in use on the host)", name, used + 0, limit);
    return OMX_ErrorNone;
}

static OMX_ERRORTYPE pl_destroy(plugin_t *pl, OMX_COMPONENTTYPE *ct) {
    (void)pl;
    if (!ct) return OMX_ErrorBadParameter;
    c_deinit(ct);
    free(ct);   /* the component struct is the first member of comp_t */
    return OMX_ErrorNone;
}

static OMX_ERRORTYPE pl_enumerate(plugin_t *pl, char *name, size_t size, OMX_U32 index) {
    if (index >= (OMX_U32)pl->n) return OMX_ErrorNoMore;
    size_t n = strlen(pl->d[index].name);
    if (n + 1 > size) return OMX_ErrorUndefined;
    memcpy(name, pl->d[index].name, n + 1);
    return OMX_ErrorNone;
}

static OMX_ERRORTYPE pl_roles(plugin_t *pl, const char *name, void *vec) {
    const cdesc_t *d = find_desc(pl, name);
    if (!d || !vec) return OMX_ErrorComponentNotFound;
#ifndef CODEC_NO_UTILS_STUBS
    uint64_t s8[2];   /* android::String8 is one pointer */
    aemu_s8_ctor(s8, d->role);
    aemu_vec_add(vec, s8);
    aemu_s8_dtor(s8);
#endif
    return OMX_ErrorNone;
}

static void pl_dtor_complete(plugin_t *pl) { (void)pl; }
static void pl_dtor_deleting(plugin_t *pl) { free(pl); }

/* vtable of android::OMXPluginBase: offset-to-top, typeinfo, ~D1, ~D0, then the virtuals in declaration order */
static void *const k_vtable[8] = { 0, 0, (void *)pl_dtor_complete, (void *)pl_dtor_deleting, (void *)pl_make, (void *)pl_destroy, (void *)pl_enumerate, (void *)pl_roles };

static int add_codec(plugin_t *pl, int enc, const char *mime, uint32_t w, uint32_t h, uint32_t br, uint32_t fps) {
    if (pl->n >= MAX_CODECS) return 0;
    for (unsigned i = 0; i < sizeof k_codecs / sizeof k_codecs[0]; i++) {
        if (strcmp(k_codecs[i].mime, mime)) continue;
        cdesc_t *d = &pl->d[pl->n];
        memset(d, 0, sizeof *d);
        snprintf(d->name, sizeof d->name, "OMX.aemu.%s.%s", k_codecs[i].tag, enc ? "encoder" : "decoder");
        snprintf(d->role, sizeof d->role, "%s_%s.%s", k_codecs[i].audio ? "audio" : "video", enc ? "encoder" : "decoder", k_codecs[i].tag);
        d->mime = k_codecs[i].mime; d->omx_mime = k_codecs[i].mime; d->coding = k_codecs[i].coding; d->enc = enc; d->audio = k_codecs[i].audio;
        d->max_w = w; d->max_h = h; d->max_br = br; d->max_fps = fps;
        pl->n++;
        return 1;
    }
    return 0;
}

/* Asks the host which codecs it can run; NULL when it is not there or has none (the framework then keeps its software codecs). */
EXPORT void *createOMXPlugin(void) {
    int fd = cd_connect(CD_SOCKET);
    if (fd < 0) { CD_LOG("no host codec bridge, the guest keeps its software codecs"); return NULL; }
    uint8_t r[CD_MAX_CTL]; uint32_t rn = 0;
    plugin_t *pl = (plugin_t *)calloc(1, sizeof *pl);
    if (!pl) { close(fd); return NULL; }
    if (cd_hello(fd, NULL, NULL) != 0 || cd_request(fd, CD_OP_CAPS, 2, NULL, 0, r, sizeof r, &rn, 5000) != 0 || rn < 2) {
        CD_LOG("the host codec bridge did not answer");
        close(fd); free(pl); return NULL;
    }
    uint32_t n = cd_get16(r), off = 2;
    for (uint32_t i = 0; i < n; i++) {
        if (off + 3 > rn) break;
        int enc = r[off] == CD_KIND_ENCODER; uint32_t ml = cd_get16(r + off + 1);
        if (off + 3 + ml + 16 > rn || ml > 64) break;
        char mime[72]; memcpy(mime, r + off + 3, ml); mime[ml] = 0;
        const uint8_t *q = r + off + 3 + ml;
        add_codec(pl, enc, mime, cd_get32(q), cd_get32(q + 4), cd_get32(q + 8), cd_get32(q + 12));
        off += 3 + ml + 16;
    }
    close(fd);
    if (!pl->n) { CD_LOG("the host offers no hardware codec"); free(pl); return NULL; }
    pl->vptr = (void **)&k_vtable[2];
    CD_LOG("host codec passthrough: %d codec(s)", pl->n);
    return pl;
}

EXPORT void destroyOMXPlugin(void *plugin) { free(plugin); }
