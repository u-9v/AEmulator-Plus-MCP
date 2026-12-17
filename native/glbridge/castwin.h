/* AEmulator Plus, 2026-12-15: the window of the glibc (CastOS) build of guest.c. GPL-3.0.
 *
 * CastOS has no window system to hand EGL a buffer queue: its native window is the Vivante driver's / Marvell's own, which
 * only those libraries can read. Every window surface is therefore the whole screen: one RGBA buffer in the program's
 * memory, copied to fb0 when it is queued. Included by guest.c after the window system's types.
 *
 * AEMU_CAST_FB / AEMU_CAST_FB_SIZE=WxH replace fb0 with a plain file (tests on a PC). */
#include <linux/fb.h>
#include <stdio.h>
#include <sys/mman.h>

static struct {
    struct ANativeWindow win;
    struct ANativeWindowBuffer buf;
    uint8_t *pixels, *fb;
    int fd, w, h, stride, bytes, red_low, real;
    struct fb_var_screeninfo v;
} cw;

static void cw_ref(struct native_base *b) { (void)b; }
static int cw_interval(struct ANativeWindow *w, int i) { (void)w; (void)i; return 0; }
static int cw_query(const struct ANativeWindow *w, int what, int *value) {
    (void)w;
    *value = what == 0 ? cw.w : what == 1 ? cw.h : what == 2 ? 1 /* RGBA_8888 */ : 0;
    return 0;
}
static int cw_perform(struct ANativeWindow *w, int op, ...) { (void)w; (void)op; return 0; }
static int cw_dequeue(struct ANativeWindow *w, struct ANativeWindowBuffer **b, int *fence) { (void)w; *b = &cw.buf; *fence = -1; return 0; }
static int cw_cancel(struct ANativeWindow *w, struct ANativeWindowBuffer *b, int fence) { (void)w; (void)b; (void)fence; return 0; }
static int cw_queue(struct ANativeWindow *w, struct ANativeWindowBuffer *b, int fence) {
    (void)w; (void)b; (void)fence;
    if (!cw.fb) return 0;
    for (int y = 0; y < cw.h; y++) {
        const uint8_t *s = cw.pixels + (size_t)y * cw.w * 4;
        uint8_t *d = cw.fb + (size_t)y * cw.stride;
        for (int x = 0; x < cw.w; x++, s += 4) {
            if (cw.bytes == 2) ((uint16_t *)d)[x] = (uint16_t)((s[0] >> 3) << 11 | (s[1] >> 2) << 5 | s[2] >> 3);
            else {
                d[4 * x] = s[cw.red_low ? 0 : 2]; d[4 * x + 1] = s[1];
                d[4 * x + 2] = s[cw.red_low ? 2 : 0]; d[4 * x + 3] = 255;
            }
        }
    }
    if (cw.real) { cw.v.yoffset = 0; ioctl(cw.fd, FBIOPAN_DISPLAY, &cw.v); }
    return 0;
}

static struct ANativeWindow *castos_window(void) {
    if (cw.pixels) return &cw.win;
    const char *file = getenv("AEMU_CAST_FB");
    if (file) {
        const char *s = getenv("AEMU_CAST_FB_SIZE");
        if (!s || sscanf(s, "%dx%d", &cw.w, &cw.h) != 2) { cw.w = 1280; cw.h = 720; }
        cw.stride = cw.w * 4; cw.bytes = 4;
        cw.fd = open(file, O_RDWR | O_CREAT, 0600);
        if (cw.fd < 0 || ftruncate(cw.fd, (off_t)cw.stride * cw.h)) return 0;
    } else {
        struct fb_fix_screeninfo f;
        cw.fd = open("/dev/graphics/fb0", O_RDWR | O_CLOEXEC);
        if (cw.fd < 0 || ioctl(cw.fd, FBIOGET_VSCREENINFO, &cw.v) || ioctl(cw.fd, FBIOGET_FSCREENINFO, &f)) return 0;
        cw.real = 1;
        cw.w = cw.v.xres; cw.h = cw.v.yres; cw.stride = f.line_length;
        cw.bytes = cw.v.bits_per_pixel / 8; cw.red_low = cw.v.red.offset == 0;
    }
    if (cw.bytes != 4 && cw.bytes != 2) return 0;
    void *m = mmap(0, (size_t)cw.stride * cw.h, PROT_READ | PROT_WRITE, MAP_SHARED, cw.fd, 0);
    cw.fb = m == MAP_FAILED ? 0 : m;
    cw.pixels = calloc((size_t)cw.w * cw.h, 4);
    if (!cw.pixels || !cw.fb) return 0;
    cw.buf.common.incRef = cw.buf.common.decRef = cw.win.common.incRef = cw.win.common.decRef = cw_ref;
    cw.buf.width = cw.buf.stride = cw.w; cw.buf.height = cw.h; cw.buf.format = 1;
    cw.win.common.version = sizeof(cw.win);
    cw.win.setSwapInterval = cw_interval; cw.win.query = cw_query; cw.win.perform = cw_perform;
    cw.win.dequeueBuffer = cw_dequeue; cw.win.queueBuffer = cw_queue; cw.win.cancelBuffer = cw_cancel;
    return &cw.win;
}
