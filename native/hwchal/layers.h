/*
 * The layer list SurfaceFlinger hands a HWC 1.x composer, and how far apart its layers are.
 *
 * AOSP's hwc_layer_1_t is 120 bytes (64-bit) / 96 bytes (32-bit), but a vendor's SurfaceFlinger may be built with
 * fields of its own behind AOSP's (see HwcAbi.kt). Walked with AOSP's size, only the first layer is read right: the
 * framebuffer target, which is the last one, is not found, and every frame with something on it comes out black while
 * writes land in the middle of other layers. So the size is read off the list itself: SurfaceFlinger puts the
 * framebuffer target last and gives every layer a valid blending mode.
 *
 * Include after grallocwrap/note.h (note_byte_mapped). Tested on the host by test_layers.c.
 */
enum { L_FRAMEBUFFER = 0, L_OVERLAY = 1, L_BACKGROUND = 2, L_TARGET = 3 };
#define BLEND_NONE 0x100
#define BLEND_PREMULT 0x105
#define BLEND_COVERAGE 0x405
#define STRIDE_MAX 1024

struct rect { int l, t, r, b; };
struct region { size_t n; const struct rect *rects; };
struct layer {
    int32_t type;
    uint32_t hints, flags;
    const void *handle;
    uint32_t transform;
    int32_t blending;
    struct rect crop, frame;
    struct region visible;
    int acquire_fence, release_fence;
    uint8_t plane_alpha, pad[3];
    struct region damage;
#ifdef __LP64__
    uint8_t reserved[120 - 112];    /* hwcomposer.h pads a layer to 120 bytes (64-bit) / 96 bytes (32-bit) */
#else
    uint8_t reserved[96 - 84];
#endif
};
struct contents {
    int retire_fence;
    void *dpy, *sur;
    uint32_t flags;
    size_t n;
    struct layer layers[];
};

static inline struct layer *layer_at(const struct contents *c, size_t i, size_t stride) {
    return (struct layer *)((char *)c->layers + i * stride);
}

/* do all the layers make sense at this distance? */
static int stride_fits(const struct contents *c, size_t stride) {
    for (size_t i = 0; i < c->n; i++) {
        const struct layer *l = layer_at(c, i, stride);
        if (!note_byte_mapped((uintptr_t)l) || !note_byte_mapped((uintptr_t)l + sizeof *l - 1)) return 0;
        if (i + 1 == c->n ? l->type != L_TARGET : l->type == L_TARGET || (uint32_t)l->type > 8) return 0;
        if (l->blending != BLEND_NONE && l->blending != BLEND_PREMULT && l->blending != BLEND_COVERAGE) return 0;
        if (l->handle) {        /* a native_handle_t starts with its own size, 12 */
            uintptr_t h = (uintptr_t)l->handle;
            if ((h & 3) || !note_byte_mapped(h) || *(const int *)l->handle != 12) return 0;
        }
    }
    return 1;
}

/* the smallest size from AOSP's up that fits (so AOSP's own SurfaceFlinger gets AOSP's); 0: none does */
static size_t find_stride(const struct contents *c) {
    for (size_t s = sizeof(struct layer); s <= STRIDE_MAX; s += sizeof(void *))
        if (stride_fits(c, s)) return s;
    return 0;
}

/*
 * Where a layer's acquire and release fences are. In AOSP they follow the visible region (byte 80 of a 64-bit layer).
 * Samsung's 6.0 SurfaceFlinger (SM-N930V: 160-byte layers) has fields of its own in the middle: byte 80 is the visible
 * region's rectangle count there and the fences are at byte 128. Read as AOSP's, the usual count of 1 was "acquire fence 1":
 * the composer closed descriptor 1 on every list, the number went to an eventfd and later to an ashmem buffer, and
 * SurfaceFlinger's screenshot hung.
 *
 * Told apart before SurfaceFlinger has set a fence (in prepare), when both fences of every layer are -1: the 8 bytes at
 * AOSP's place then are all ones, never a small count. Returns the offset of acquire_fence (release_fence follows it).
 * 32-bit layouts are not known to differ this way and are left as AOSP's.
 */
#define AOSP_FENCES offsetof(struct layer, acquire_fence)
#define SAMSUNG64_FENCES 128
static inline size_t find_fences(const struct contents *c, size_t stride) {
#ifdef __LP64__
    if (stride < SAMSUNG64_FENCES + 2 * sizeof(int)) stride = 0;
    for (size_t i = 0; i < c->n; i++) {
        const char *l = (const char *)c->layers + i * stride;
        if (!note_byte_mapped((uintptr_t)l + AOSP_FENCES) || *(const uint64_t *)(l + AOSP_FENCES) >= 0x10000) return AOSP_FENCES;
        if (!note_byte_mapped((uintptr_t)l + SAMSUNG64_FENCES + 7) || *(const uint64_t *)(l + SAMSUNG64_FENCES) != UINT64_MAX)
            return AOSP_FENCES;
        if (!stride) break;     /* one layer, or a stride not seen yet: the first one answers */
    }
    return c->n ? SAMSUNG64_FENCES : AOSP_FENCES;
#else
    (void)c; (void)stride;
    return AOSP_FENCES;
#endif
}
static inline int *fences_of(struct layer *l, size_t off) { return (int *)((char *)l + off); }  /* [0] acquire, [1] release */
