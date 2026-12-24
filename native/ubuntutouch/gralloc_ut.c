/*
 * Added for AEmulator Plus, 2026-12-19. GPL-3.0.
 *
 * gralloc.default.so for the Android container of an Ubuntu Touch image (Halium, 32-bit, Android 5.1 libhardware). libhybris loads it
 * for Mir's android platform in place of the phone's (Qualcomm) gralloc; the stock generic one needs /dev/ashmem and real fb ioctls.
 * Each buffer is a mapping of an unlinked file whose descriptor is in the handle (numFds 1): Mir passes it to the app's process, where
 * register_buffer() maps the same pages, so the frame the app's GL bridge writes is what Unity8 reads (changed 2026-12-22; they were plain
 * malloc memory). The "fb0" device is a stub whose post() does nothing.
 *
 * Built by build-zig.sh like native/hwc1fb: imports only a few calls from libc (bionic's, from hybris' linker).
 */
#include <stddef.h>
#include <stdint.h>

extern void *calloc(size_t n, size_t sz);
extern void free(void *p);
extern char *getenv(const char *name);
extern int open(const char *path, int flags, ...);
extern int close(int fd);
extern int unlink(const char *path);
extern int ftruncate(int fd, long size);
extern void *mmap(void *addr, size_t len, int prot, int flags, int fd, long off);
extern int munmap(void *addr, size_t len);
extern int getpid(void);
#define MAP_FAILED_ ((void *)-1)
static void *map_shared(int fd, size_t size) { return mmap(0, size, 3 /* read, write */, 1 /* MAP_SHARED */, fd, 0); }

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
/* data[0] is the descriptor, the rest are the ints. H_PTR is only good in process H_PID; H_OWN: allocated here, not registered */
enum { H_FD, H_MAGIC, H_W, H_H, H_FORMAT, H_USAGE, H_STRIDE, H_SIZE, H_PTR, H_PID, H_OWN, H_END };
#define H_INTS (H_END - 1)
static int ours(const struct native_handle *h) { return h && h->numFds == 1 && h->numInts == H_INTS && h->data[H_MAGIC] == MAGIC; }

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

/* an unnamed shared file: created, unlinked, kept alive by its descriptors and mappings */
static int shared_file(size_t size)
{
    static unsigned next;
    static const char hex[] = "0123456789abcdef";
    char name[] = "/tmp/aemu-gr-00000000-00000000";
    unsigned pid = (unsigned)getpid(), n = __sync_add_and_fetch(&next, 1);
    for (int i = 0; i < 8; i++) { name[13 + i] = hex[(pid >> (28 - 4 * i)) & 15]; name[22 + i] = hex[(n >> (28 - 4 * i)) & 15]; }
    int fd = open(name, 2 | 0100 | 0200 | 02000000 /* O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC */, 0600);
    if (fd < 0) return -1;
    unlink(name);
    if (ftruncate(fd, (long)size) != 0) { close(fd); return -1; }
    return fd;
}

static int gr_alloc(struct alloc_device *d, int w, int h, int format, int usage, const struct native_handle **out, int *stride)
{
    (void)d;
    if (w <= 0 || h <= 0 || !out) return -22;
    int bpp = bytes_per_pixel(format), st = (w + 31) & ~31;
    size_t size = (size_t)st * h * bpp;
    struct native_handle *hd = calloc(1, sizeof(struct native_handle) + H_END * sizeof(int));
    int fd = hd ? shared_file(size) : -1;
    void *mem = fd >= 0 ? map_shared(fd, size) : MAP_FAILED_;
    if (mem == MAP_FAILED_) { if (fd >= 0) close(fd); free(hd); return -12; }
    hd->version = sizeof(struct native_handle); hd->numFds = 1; hd->numInts = H_INTS;
    hd->data[H_FD] = fd;
    hd->data[H_MAGIC] = MAGIC; hd->data[H_W] = w; hd->data[H_H] = h; hd->data[H_FORMAT] = format; hd->data[H_USAGE] = usage;
    hd->data[H_STRIDE] = st; hd->data[H_SIZE] = (int)size; hd->data[H_PTR] = (int)(intptr_t)mem;
    hd->data[H_PID] = getpid(); hd->data[H_OWN] = 1;
    *out = hd; if (stride) *stride = st;
    return 0;
}
static int gr_free(struct alloc_device *d, const struct native_handle *h)
{
    (void)d;
    if (!ours(h)) return -22;
    munmap((void *)(intptr_t)h->data[H_PTR], (size_t)h->data[H_SIZE]);
    close(h->data[H_FD]);
    free((void *)h);
    return 0;
}
static int gr_close(struct hw_device *d) { free(d); return 0; }

/* A handle that came over Mir's socket carries the allocator's pointer: map the descriptor here and put our own in. */
static int gm_register(const struct gralloc_module *m, const struct native_handle *h)
{
    (void)m;
    if (!ours(h)) return -22;
    if (h->data[H_PID] == getpid()) return 0;
    void *mem = map_shared(h->data[H_FD], (size_t)h->data[H_SIZE]);
    if (mem == MAP_FAILED_) return -12;
    int *data = ((struct native_handle *)h)->data;
    data[H_PTR] = (int)(intptr_t)mem; data[H_PID] = getpid(); data[H_OWN] = 0;
    return 0;
}
static int gm_unregister(const struct gralloc_module *m, const struct native_handle *h)
{
    (void)m;
    if (!ours(h)) return -22;
    if (h->data[H_PID] == getpid() && !h->data[H_OWN]) {
        munmap((void *)(intptr_t)h->data[H_PTR], (size_t)h->data[H_SIZE]);
        ((struct native_handle *)h)->data[H_PID] = 0;
    }
    return 0;
}
static int gm_lock(const struct gralloc_module *m, const struct native_handle *h, int usage, int l, int t, int w, int hh, void **vaddr)
{
    (void)usage; (void)l; (void)t; (void)w; (void)hh;
    if (!vaddr || gm_register(m, h) != 0) return -22;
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
