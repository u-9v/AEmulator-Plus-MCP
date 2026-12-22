/*
 * Added for AEmulator Plus, 2026-12-19. GPL-3.0.
 *
 * gralloc.default.so for the Android container of an Ubuntu Touch image (Halium, 32-bit, Android 5.1 libhardware). libhybris loads it
 * for Mir's android platform in place of the phone's (Qualcomm) gralloc; the stock generic one needs /dev/ashmem and real fb ioctls.
 * Buffers are plain malloc memory of the process (nothing is shared with other processes: the shell draws on the display
 * only, and its GL goes through the GL bridge, see docs/ubuntu-touch.md), and the "fb0" device is a stub whose post() does nothing.
 *
 * Built by build-zig.sh like native/hwc1fb: imports only malloc, calloc, free, getenv from libc (bionic's, from hybris' linker).
 */
#include <stddef.h>
#include <stdint.h>

extern void *calloc(size_t n, size_t sz);
extern void free(void *p);
extern char *getenv(const char *name);

#define EXPORT __attribute__((visibility("default")))
#define HARDWARE_MODULE_TAG 0x48574d54u
#define HARDWARE_DEVICE_TAG 0x48574454u
#define MAGIC 0x41454d55

struct hw_module;
struct hw_device;
struct hw_module_methods { int (*open)(const struct hw_module *m, const char *id, struct hw_device **dev); };
struct hw_module {                         /* hw_module_t, 128 bytes in a 32-bit program */
    uint32_t tag;
    uint16_t module_api_version, hal_api_version;
    const char *id, *name, *author;
    struct hw_module_methods *methods;
    void *dso;
    uint32_t reserved[25];
};
struct hw_device {                         /* hw_device_t, 64 bytes */
    uint32_t tag, version;
    struct hw_module *module;
    uint32_t reserved[12];
    int (*close)(struct hw_device *dev);
};
_Static_assert(sizeof(struct hw_module) == 128, "hw_module_t");
_Static_assert(sizeof(struct hw_device) == 64, "hw_device_t");

struct native_handle { int version, numFds, numInts; int data[]; };
enum { H_MAGIC, H_W, H_H, H_FORMAT, H_USAGE, H_STRIDE, H_SIZE, H_PTR, H_INTS };

struct gralloc_module {                    /* gralloc_module_t (0.3): the first five are the ones used */
    struct hw_module common;
    int (*register_buffer)(const struct gralloc_module *m, const struct native_handle *h);
    int (*unregister_buffer)(const struct gralloc_module *m, const struct native_handle *h);
    int (*lock)(const struct gralloc_module *m, const struct native_handle *h, int usage, int l, int t, int w, int hh, void **vaddr);
    int (*unlock)(const struct gralloc_module *m, const struct native_handle *h);
    int (*perform)(const struct gralloc_module *m, int op, ...);
    int (*lock_ycbcr)(const struct gralloc_module *m, const struct native_handle *h, int usage, int l, int t, int w, int hh, void *ycbcr);
    int (*lock_async)(const struct gralloc_module *m, const struct native_handle *h, int usage, int l, int t, int w, int hh, void **v, int fd);
    int (*unlock_async)(const struct gralloc_module *m, const struct native_handle *h, int *fd);
    int (*lock_async_ycbcr)(const struct gralloc_module *m, const struct native_handle *h, int usage, int l, int t, int w, int hh, void *y, int fd);
    void *reserved_proc[3];
};
struct alloc_device {                      /* alloc_device_t */
    struct hw_device common;
    int (*alloc)(struct alloc_device *d, int w, int h, int format, int usage, const struct native_handle **handle, int *stride);
    int (*free)(struct alloc_device *d, const struct native_handle *handle);
    void (*dump)(struct alloc_device *d, char *buf, int len);
    void *reserved_proc[7];
};
struct fb_device {                         /* framebuffer_device_t (4.2+: numFramebuffers); post() is where 4.0 and 4.2 agree */
    struct hw_device common;
    uint32_t flags, width, height;
    int32_t stride, format;
    uint32_t xdpi, ydpi, fps;
    int32_t min_swap, max_swap, num_framebuffers;
    int32_t reserved[7];
    int (*set_swap_interval)(struct fb_device *d, int interval);
    int (*set_update_rect)(struct fb_device *d, int l, int t, int w, int h);
    int (*post)(struct fb_device *d, const struct native_handle *buffer);
    int (*composition_complete)(struct fb_device *d);
    void (*dump)(struct fb_device *d, char *buf, int len);
    int (*enable_screen)(struct fb_device *d, int enable);
    void *reserved_proc[6];
};

static int bytes_per_pixel(int format)
{
    switch (format) {
    case 1: case 2: case 5: return 4;      /* RGBA_8888, RGBX_8888, BGRA_8888 */
    case 3: return 3;                      /* RGB_888 */
    case 4: case 6: case 7: return 2;      /* RGB_565, RGBA_5551, RGBA_4444 */
    default: return 4;                     /* (YUV and the implementation-defined formats: a plane of 32-bit pixels is enough) */
    }
}

static int gr_alloc(struct alloc_device *d, int w, int h, int format, int usage, const struct native_handle **out, int *stride)
{
    (void)d;
    if (w <= 0 || h <= 0 || !out) return -22;
    int bpp = bytes_per_pixel(format), st = (w + 31) & ~31;
    size_t size = (size_t)st * h * bpp;
    struct native_handle *hd = calloc(1, sizeof(struct native_handle) + H_INTS * sizeof(int));
    void *mem = calloc(1, size);
    if (!hd || !mem) { free(hd); free(mem); return -12; }
    hd->version = sizeof(struct native_handle); hd->numFds = 0; hd->numInts = H_INTS;
    hd->data[H_MAGIC] = MAGIC; hd->data[H_W] = w; hd->data[H_H] = h; hd->data[H_FORMAT] = format; hd->data[H_USAGE] = usage;
    hd->data[H_STRIDE] = st; hd->data[H_SIZE] = (int)size; hd->data[H_PTR] = (int)(intptr_t)mem;
    *out = hd; if (stride) *stride = st;
    return 0;
}
static int gr_free(struct alloc_device *d, const struct native_handle *h)
{
    (void)d;
    if (!h || h->data[H_MAGIC] != MAGIC) return -22;
    free((void *)(intptr_t)h->data[H_PTR]); free((void *)h);
    return 0;
}
static int gr_close(struct hw_device *d) { free(d); return 0; }

static int gm_register(const struct gralloc_module *m, const struct native_handle *h) { (void)m; return h && h->data[H_MAGIC] == MAGIC ? 0 : -22; }
static int gm_unregister(const struct gralloc_module *m, const struct native_handle *h) { (void)m; (void)h; return 0; }
static int gm_lock(const struct gralloc_module *m, const struct native_handle *h, int usage, int l, int t, int w, int hh, void **vaddr)
{
    (void)m; (void)usage; (void)l; (void)t; (void)w; (void)hh;
    if (!h || h->data[H_MAGIC] != MAGIC || !vaddr) return -22;
    *vaddr = (void *)(intptr_t)h->data[H_PTR];
    return 0;
}
static int gm_unlock(const struct gralloc_module *m, const struct native_handle *h) { (void)m; (void)h; return 0; }
static int gm_perform(const struct gralloc_module *m, int op, ...) { (void)m; (void)op; return -22; }

static int fb_swap_interval(struct fb_device *d, int i) { (void)d; (void)i; return 0; }
static int fb_update_rect(struct fb_device *d, int l, int t, int w, int h) { (void)d; (void)l; (void)t; (void)w; (void)h; return 0; }
static int fb_post(struct fb_device *d, const struct native_handle *b) { (void)d; (void)b; return 0; }   /* the GL bridge puts the frame on the screen */
static int fb_complete(struct fb_device *d) { (void)d; return 0; }

static int parse_int(const char **s)
{
    int v = 0;
    while (**s >= '0' && **s <= '9') { v = v * 10 + (**s - '0'); (*s)++; }
    return v;
}

static int gm_open(const struct hw_module *m, const char *id, struct hw_device **dev)
{
    if (!id || !dev) return -22;
    if (id[0] == 'g' && id[1] == 'p' && id[2] == 'u') {                    /* "gpu0" */
        struct alloc_device *a = calloc(1, sizeof *a);
        if (!a) return -12;
        a->common.tag = HARDWARE_DEVICE_TAG; a->common.version = 0; a->common.module = (struct hw_module *)m; a->common.close = gr_close;
        a->alloc = gr_alloc; a->free = gr_free;
        *dev = &a->common; return 0;
    }
    if (id[0] == 'f' && id[1] == 'b') {                                      /* "fb0" */
        int w = 360, h = 640;
        const char *s = getenv("AEMU_FB_SIZE");                              /* "WxH", the size of the screen the GL bridge draws */
        if (s) { int a = parse_int(&s); if (*s == 'x') { s++; int b = parse_int(&s); if (a > 0 && b > 0) { w = a; h = b; } } }
        struct fb_device *f = calloc(1, sizeof *f);
        if (!f) return -12;
        f->common.tag = HARDWARE_DEVICE_TAG; f->common.version = 0; f->common.module = (struct hw_module *)m; f->common.close = gr_close;
        f->flags = 0; f->width = w; f->height = h; f->stride = w; f->format = 1;
        f->xdpi = 0x43200000; f->ydpi = 0x43200000; f->fps = 0x42700000;     /* 160.0f, 160.0f, 60.0f */
        f->min_swap = 0; f->max_swap = 1; f->num_framebuffers = 2;
        f->set_swap_interval = fb_swap_interval; f->set_update_rect = fb_update_rect; f->post = fb_post; f->composition_complete = fb_complete;
        *dev = &f->common; return 0;
    }
    return -22;
}

static struct hw_module_methods methods = { gm_open };
EXPORT struct gralloc_module HAL_MODULE_INFO_SYM = {
    .common = { .tag = HARDWARE_MODULE_TAG, .module_api_version = 0x0100, .hal_api_version = 0, .id = "gralloc",
                .name = "AEmulator gralloc for Ubuntu Touch", .author = "AEmulator Plus", .methods = &methods },
    .register_buffer = gm_register, .unregister_buffer = gm_unregister, .lock = gm_lock, .unlock = gm_unlock, .perform = gm_perform,
};
