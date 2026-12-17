/* AEmulator Plus, 2026-12-15: Marvell Berlin graphics calls of CastOS's boot_animation, drawn on fb0. GPL-3.0.
 *
 * boot_animation draws through Marvell's PE (libPEAgent -> PE_Single_CPU over shared memory /dev/shm_cache), which
 * needs the SoC. This library is LD_PRELOADed into
 * boot_animation only, so its symbols win over libPEAgent's, libOSAL's and libshm's (the program has an RPATH, so
 * same-named files on LD_LIBRARY_PATH would not be used). Signatures were read from the program's own call sites.
 *
 * AEMU_CAST_FB / AEMU_CAST_FB_SIZE=WxH replace fb0 with a plain file (tests on a PC). */
#include <fcntl.h>
#include <linux/fb.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <unistd.h>

#define EXPORT __attribute__((visibility("default")))

static struct { uint8_t *p; int w, h, stride, bytes, fd, red_low, real; struct fb_var_screeninfo v; } fb = { .fd = -1 };
static struct { uint8_t *p; int w, h, pitch; size_t size; } cel;

static void fb_open(void)
{
    if (fb.p) return;
    const char *file = getenv("AEMU_CAST_FB");
    if (file) {
        const char *s = getenv("AEMU_CAST_FB_SIZE");
        if (!s || sscanf(s, "%dx%d", &fb.w, &fb.h) != 2) { fb.w = 1280; fb.h = 720; }
        fb.stride = fb.w * 4; fb.bytes = 4;
        fb.fd = open(file, O_RDWR | O_CREAT, 0600);
        if (fb.fd < 0 || ftruncate(fb.fd, (off_t)fb.stride * fb.h)) return;
    } else {
        struct fb_fix_screeninfo f;
        fb.fd = open("/dev/graphics/fb0", O_RDWR);
        if (fb.fd < 0) fb.fd = open("/dev/fb0", O_RDWR);
        if (fb.fd < 0 || ioctl(fb.fd, FBIOGET_VSCREENINFO, &fb.v) || ioctl(fb.fd, FBIOGET_FSCREENINFO, &f)) {
            perror("castfb: fb0"); return;
        }
        fb.real = 1;
        fb.w = fb.v.xres; fb.h = fb.v.yres; fb.stride = f.line_length;
        fb.bytes = fb.v.bits_per_pixel / 8;
        fb.red_low = fb.v.red.offset == 0;
    }
    void *m = mmap(NULL, (size_t)fb.stride * fb.h, PROT_READ | PROT_WRITE, MAP_SHARED, fb.fd, 0);
    if (m == MAP_FAILED) { perror("castfb: mmap"); return; }
    fb.p = m;
    fprintf(stderr, "castfb: screen %dx%d, %d bytes per pixel\n", fb.w, fb.h, fb.bytes);
}

/* The program's screen is 1280x720 (the mode above); that screen is fitted into fb0 with its aspect kept, and the cel is
 * drawn at its destination rectangle. r[] is {x, y, width, height} as the program passes it. */
#define OUT_W 1280
#define OUT_H 720
static void present(const uint16_t *r4)
{
    fb_open();
    if (!fb.p || !cel.p || (fb.bytes != 4 && fb.bytes != 2)) return;
    int sw = fb.w, sh = (int)((long long)fb.w * OUT_H / OUT_W);
    if (sh > fb.h) { sh = fb.h; sw = (int)((long long)fb.h * OUT_W / OUT_H); }
    int ox = (fb.w - sw) / 2 + r4[0] * sw / OUT_W, oy = (fb.h - sh) / 2 + r4[1] * sh / OUT_H;
    int dw = r4[2] * sw / OUT_W, dh = r4[3] * sh / OUT_H;
    if (dw <= 0 || dh <= 0) return;
    for (int y = 0; y < fb.h; y++) {
        uint8_t *out = fb.p + (size_t)y * fb.stride;
        const uint8_t *in = y >= oy && y < oy + dh ? cel.p + (size_t)((long long)(y - oy) * cel.h / dh) * cel.pitch : NULL;
        for (int x = 0; x < fb.w; x++) {
            uint8_t r = 0, g = 0, b = 0;
            if (in && x >= ox && x < ox + dw) {
                /* the cel is ARGB8888, little endian: B G R A */
                const uint8_t *s = in + 4 * (size_t)((long long)(x - ox) * cel.w / dw);
                b = s[0]; g = s[1]; r = s[2];
            }
            if (fb.bytes == 2) ((uint16_t *)out)[x] = (uint16_t)((r >> 3) << 11 | (g >> 2) << 5 | b >> 3);
            else {
                out[4 * x] = fb.red_low ? r : b; out[4 * x + 1] = g;
                out[4 * x + 2] = fb.red_low ? b : r; out[4 * x + 3] = 255;
            }
        }
    }
    if (fb.real) { fb.v.yoffset = 0; ioctl(fb.fd, FBIOPAN_DISPLAY, &fb.v); }
}

/* ---- libOSAL / libshm ---- */
EXPORT int MV_OSAL_Init(void) { return 0; }
EXPORT int MV_OSAL_Exit(void) { return 0; }
EXPORT int MV_OSAL_Task_Sleep(unsigned ms) { usleep(ms * 1000u); return 0; }
EXPORT int MV_SHM_CleanCache(uintptr_t addr, unsigned size) { (void)addr; (void)size; return 0; }

/* ---- libPEAgent ---- */
EXPORT int MV_PE_Init(void **pe) { static int h; *pe = &h; return 0; }
EXPORT int MV_PE_Remove(void *pe) { (void)pe; return 0; }
EXPORT int MV_PE_RegisterEventCallBack(void) { return 0; }
/* The program takes the first mode of its own preference list whose bit (id - 1) is set in the word at +1080 of the
 * (zeroed) block; ids 11..16 are the ones it draws the 720p logo for. With none set it asks for "logo0p_*.png". */
EXPORT int MV_PE_VOutHDMIGetSinkCaps(void *pe, int port, uint8_t *caps)
{
    (void)pe; (void)port; uint32_t modes = 0xfc00; memcpy(caps + 1080, &modes, 4); return 0;
}
EXPORT int MV_PE_VOutHDMISetAudioFormat(void) { return 0; }
EXPORT int MV_PE_VOutHDMISetVideoFormat(void) { return 0; }
EXPORT int MV_PE_VOutSetCPCBResolutionBDEx(void) { return 0; }
EXPORT int MV_PE_VOutSetEnable(void) { return 0; }
EXPORT int MV_PE_VideoSetVisible(void) { return 0; }
EXPORT int MV_PE_GFX_Open(void *pe, int plane, const char *name, void **gfx)
{
    static int h; (void)pe; (void)plane; (void)name; *gfx = &h; fb_open(); return 0;
}
EXPORT int MV_PE_GFX_Close(void *gfx) { (void)gfx; return 0; }
EXPORT int MV_PE_GFX_CreateCel(void *gfx, int a, int format, uint32_t dims, void **out)
{
    (void)gfx; (void)a; (void)format;
    cel.h = dims & 0xffff; cel.w = dims >> 16;
    if (!cel.w || !cel.h || cel.w > 4096 || cel.h > 4096) return -1;
    cel.pitch = cel.w * 4; cel.size = (size_t)cel.pitch * cel.h;
    free(cel.p); cel.p = calloc(1, cel.size);
    if (!cel.p) return -1;
    static int logged; if (!logged) { logged = 1; fprintf(stderr, "castfb: cel %dx%d\n", cel.w, cel.h); }
    *out = &cel;
    return 0;
}
EXPORT int MV_PE_GFX_GetCelInfo(void *gfx, void *c, uint32_t *info)
{
    (void)gfx; (void)c;
    info[0] = (uint32_t)(uintptr_t)cel.p;   /* handed back to CleanCache */
    info[1] = (uint32_t)(uintptr_t)cel.p;   /* where the program writes pixels */
    info[4] = (uint32_t)cel.size;
    info[5] = (uint32_t)cel.pitch;
    return 0;
}
EXPORT int MV_PE_GFX_DestroyObject(void *gfx, void *c) { (void)gfx; (void)c; free(cel.p); cel.p = NULL; return 0; }
EXPORT int MV_PE_GFX_DispImg(void *gfx, int plane, const uint16_t *src, const uint16_t *dst)
{
    (void)gfx; (void)plane; (void)src; present(dst); return 0;
}
