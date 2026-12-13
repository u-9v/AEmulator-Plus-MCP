/* Host test of layers.h:  cc -Wall test_layers.c -o /tmp/t && /tmp/t */
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include "../grallocwrap/note.h"
#include "layers.h"

static int handle[4] = { 12, 1, 38, 0 };
static int bad;
#define CHECK(x) do { if (!(x)) { printf("FAIL line %d: %s\n", __LINE__, #x); bad = 1; } } while (0)

/* n layers `stride` apart, the vendor's extra bytes filled with `junk`, the target last */
static struct contents *make(size_t n, size_t stride, int junk) {
    struct contents *c = malloc(sizeof *c + n * stride);
    c->n = n;
    unsigned char *p = (unsigned char *)c->layers;
    for (size_t i = 0; i < n * stride; i++) p[i] = (unsigned char)junk;
    for (size_t i = 0; i < n; i++) {
        struct layer *l = layer_at(c, i, stride);
        l->type = i + 1 == n ? L_TARGET : L_FRAMEBUFFER;
        l->blending = i + 1 == n ? BLEND_PREMULT : BLEND_NONE;
        l->handle = i % 2 ? NULL : handle;
    }
    return c;
}

int main(void) {
    const size_t aosp = sizeof(struct layer);
    for (size_t stride = aosp; stride <= 512; stride += sizeof(void *))
        for (size_t n = 2; n <= 8; n++)
            for (int junk = 0; junk <= 0xff; junk += 0xff) {
                struct contents *c = make(n, stride, junk);
                CHECK(find_stride(c) == stride);
                if (stride != aosp) CHECK(!stride_fits(c, aosp));      /* what the composer assumed before */
                free(c);
            }
    struct contents *c = make(3, aosp, 0);
    layer_at(c, 2, aosp)->type = L_FRAMEBUFFER;      /* no target anywhere: no size is made up */
    CHECK(find_stride(c) == 0);
    free(c);
    printf(bad ? "failed\n" : "ok\n");
    return bad;
}
