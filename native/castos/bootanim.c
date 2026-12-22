/* AEmulator Plus, 2026-12-19: plays a CastOS image's own boot animation frames on fb0. GPL-3.0 (stb_image.h is public domain).
 *
 * The images' boot_animation draws through Marvell's SoC libraries: PE (CastOS 1.16, replaced by castfb.c) or AMP (1.20 and later:
 * an RPC client of ampservice, a daemon that drives the hardware; it gives up with "Connect server fail"). This program does what
 * the animation does without any of that: it finds the logo frames the image ships (/system/res/images/logo720p_10fps0000.png on 1.16, SuperG_Boot_In_0024_Layer.png on 1.30),
 * and shows them in order, centred, at the rate the name gives (24 fps when it gives none, as CastOS 1.30's boot_animation does). Static (musl), so it needs nothing of the guest's libc.
 *
 * AEMU_ANIM_DIR  where the frames are (default: the image's own places)
 * AEMU_CAST_FB / AEMU_CAST_FB_SIZE=WxH  a plain file instead of fb0 (tests on a PC) */
#define _GNU_SOURCE
#include <ctype.h>
#include <dirent.h>
#include <fcntl.h>
#include <linux/fb.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

#define STB_IMAGE_IMPLEMENTATION
#define STBI_ONLY_PNG
#define STBI_NO_LINEAR
#define STBI_NO_HDR
#include "stb_image.h"

static struct { uint8_t *p; int w, h, stride, bytes, fd, red_low, real; struct fb_var_screeninfo v; } fb = { .fd = -1 };

static int fb_open(void)
{
    const char *file = getenv("AEMU_CAST_FB");
    if (file) {
        const char *s = getenv("AEMU_CAST_FB_SIZE");
        if (!s || sscanf(s, "%dx%d", &fb.w, &fb.h) != 2) { fb.w = 1280; fb.h = 720; }
        fb.stride = fb.w * 4; fb.bytes = 4;
        fb.fd = open(file, O_RDWR | O_CREAT, 0600);
        if (fb.fd < 0 || ftruncate(fb.fd, (off_t)fb.stride * fb.h)) return -1;
    } else {
        struct fb_fix_screeninfo f;
        fb.fd = open("/dev/graphics/fb0", O_RDWR);
        if (fb.fd < 0) fb.fd = open("/dev/fb0", O_RDWR);
        if (fb.fd < 0 || ioctl(fb.fd, FBIOGET_VSCREENINFO, &fb.v) || ioctl(fb.fd, FBIOGET_FSCREENINFO, &f)) { perror("bootanim: fb0"); return -1; }
        fb.real = 1;
        fb.w = fb.v.xres; fb.h = fb.v.yres; fb.stride = f.line_length;
        fb.bytes = fb.v.bits_per_pixel / 8; fb.red_low = fb.v.red.offset == 0;
    }
    if (fb.bytes != 4 && fb.bytes != 2) { fprintf(stderr, "bootanim: %d bytes per pixel not handled\n", fb.bytes); return -1; }
    void *m = mmap(NULL, (size_t)fb.stride * fb.h, PROT_READ | PROT_WRITE, MAP_SHARED, fb.fd, 0);
    if (m == MAP_FAILED) { perror("bootanim: mmap"); return -1; }
    fb.p = m;
    fprintf(stderr, "bootanim: screen %dx%d, %d bytes per pixel\n", fb.w, fb.h, fb.bytes);
    return 0;
}

static void put(uint8_t *out, int x, uint8_t r, uint8_t g, uint8_t b)
{
    if (fb.bytes == 2) ((uint16_t *)out)[x] = (uint16_t)((r >> 3) << 11 | (g >> 2) << 5 | b >> 3);
    else { out[4 * x] = fb.red_low ? r : b; out[4 * x + 1] = g; out[4 * x + 2] = fb.red_low ? b : r; out[4 * x + 3] = 255; }
}

/* one frame: black screen, the picture (RGBA, over black) scaled by [scale] and centred */
static void show(const uint8_t *rgba, int w, int h, double scale)
{
    int dw = (int)(w * scale + 0.5), dh = (int)(h * scale + 0.5);
    int ox = (fb.w - dw) / 2, oy = (fb.h - dh) / 2;
    for (int y = 0; y < fb.h; y++) {
        uint8_t *out = fb.p + (size_t)y * fb.stride;
        const uint8_t *row = (y >= oy && y < oy + dh) ? rgba + (size_t)((long long)(y - oy) * h / dh) * w * 4 : NULL;
        for (int x = 0; x < fb.w; x++) {
            uint8_t r = 0, g = 0, b = 0;
            if (row && x >= ox && x < ox + dw) {
                const uint8_t *s = row + 4 * (size_t)((long long)(x - ox) * w / dw);
                r = s[0] * s[3] / 255; g = s[1] * s[3] / 255; b = s[2] * s[3] / 255;
            }
            put(out, x, r, g, b);
        }
    }
    if (fb.real) { fb.v.yoffset = 0; ioctl(fb.fd, FBIOPAN_DISPLAY, &fb.v); }
}

struct set { char dir[160], prefix[96], suffix[48]; int pheight, fps, count; };

static int number_before(const char *s, const char *suffix)   /* the digits before "p" / "fps" in a name, or 0 */
{
    size_t n = strlen(suffix);
    for (const char *q = s; *q; q++) {
        if (strncmp(q, suffix, n)) continue;
        const char *d = q; while (d > s && isdigit((unsigned char)d[-1])) d--;
        if (d < q) return atoi(d);
    }
    return 0;
}

/* "logo720p_10fps0007.png" -> prefix "logo720p_10fps", frame 7, suffix "";  "SuperG_Boot_In_0024_Layer.png" -> "SuperG_Boot_In_", 24, "_Layer".
 * The frame number is the LAST run of digits of the name. */
static int split(const char *name, char *prefix, size_t psize, char *suffix, size_t ssize, int *frame)
{
    size_t n = strlen(name);
    if (n < 6 || strcmp(name + n - 4, ".png")) return 0;
    size_t end = n - 4, e = end;
    while (e > 0 && !isdigit((unsigned char)name[e - 1])) e--;
    if (e == 0) return 0;
    size_t b = e; while (b > 0 && isdigit((unsigned char)name[b - 1])) b--;
    if (b >= psize || end - e >= ssize || e - b > 9) return 0;
    memcpy(prefix, name, b); prefix[b] = 0;
    memcpy(suffix, name + e, end - e); suffix[end - e] = 0;
    *frame = atoi(name + b);
    return 1;
}

struct frame { int number; char *path; };
static int cmp(const void *a, const void *b) { return ((const struct frame *)a)->number - ((const struct frame *)b)->number; }

int main(void)
{
    if (fb_open()) return 1;
    const char *dirs[] = { getenv("AEMU_ANIM_DIR"), "/system/res/images", "/res/images", "/system/chrome/res/images", "/system/res", NULL };
    struct set found[48]; int nfound = 0;
    for (int i = 0; dirs[i]; i++) {
        DIR *d = dirs[i][0] ? opendir(dirs[i]) : NULL;
        if (!d) continue;
        struct dirent *e;
        while ((e = readdir(d))) {
            char prefix[96], suffix[48]; int frame;
            if (!split(e->d_name, prefix, sizeof prefix, suffix, sizeof suffix, &frame)) continue;
            int j; for (j = 0; j < nfound; j++) if (!strcmp(found[j].prefix, prefix) && !strcmp(found[j].suffix, suffix) && !strcmp(found[j].dir, dirs[i])) break;
            if (j == nfound) {
                if (nfound == 48) continue;
                snprintf(found[j].dir, sizeof found[j].dir, "%s", dirs[i]); strcpy(found[j].prefix, prefix); strcpy(found[j].suffix, suffix);
                found[j].pheight = number_before(prefix, "p_"); if (!found[j].pheight) found[j].pheight = number_before(prefix, "p");
                found[j].fps = number_before(prefix, "fps");
                if (found[j].fps <= 0 || found[j].fps > 60) found[j].fps = 24;   /* CastOS 1.30's boot_animation paces 41666666 ns */
                found[j].count = 0; nfound++;
            }
            found[j].count++;
        }
        closedir(d);
    }
    /* a set that looks like the boot logo (logo / boot in the name), whose picture fits the screen (the tallest that does), else the longest */
    int best = -1;
    for (int j = 0; j < nfound; j++) {
        if (found[j].count < 2) continue;
        if (best < 0) { best = j; continue; }
        int bl = strstr(found[best].prefix, "logo") || strstr(found[best].prefix, "ogo") || strstr(found[best].prefix, "Boot");
        int jl = strstr(found[j].prefix, "logo") || strstr(found[j].prefix, "ogo") || strstr(found[j].prefix, "Boot");
        int ph = found[j].pheight ? found[j].pheight : fb.h, bph = found[best].pheight ? found[best].pheight : fb.h;
        int fits = ph <= fb.h, bfits = bph <= fb.h;
        int better = jl != bl ? jl : fits != bfits ? fits : fits && ph != bph ? ph > bph : !fits && ph != bph ? ph < bph : found[j].count > found[best].count;
        if (better) best = j;
    }
    if (best < 0) { fprintf(stderr, "bootanim: no animation frames found (looked in /system/res/images and 3 more places)\n"); return 2; }
    struct set *s = &found[best];
    fprintf(stderr, "bootanim: %s/%s*%s.png: %d frames, %d fps%s\n", s->dir, s->prefix, s->suffix, s->count, s->fps, s->pheight ? ", made for a screen of that height" : "");

    struct frame *names = calloc(s->count, sizeof *names); int n = 0;
    DIR *d = opendir(s->dir); struct dirent *e;
    while (d && (e = readdir(d)) && n < s->count) {
        char prefix[96], suffix[48]; int frame;
        if (!split(e->d_name, prefix, sizeof prefix, suffix, sizeof suffix, &frame) || strcmp(prefix, s->prefix) || strcmp(suffix, s->suffix)) continue;
        names[n].number = frame; names[n].path = malloc(strlen(s->dir) + strlen(e->d_name) + 2); sprintf(names[n].path, "%s/%s", s->dir, e->d_name); n++;
    }
    if (d) closedir(d);
    qsort(names, n, sizeof *names, cmp);

    /* frames made for a given screen height (logo720p...) are scaled to ours; others (300x300 frames) are drawn as they are */
    double scale = s->pheight ? (double)fb.h / s->pheight : 1.0;
    struct timespec next; clock_gettime(CLOCK_MONOTONIC, &next);
    long step = 1000000000L / s->fps;
    for (int i = 0; i < n; i++) {
        int w, h, c; uint8_t *px = stbi_load(names[i].path, &w, &h, &c, 4);
        if (!px) { fprintf(stderr, "bootanim: %s: %s\n", names[i].path, stbi_failure_reason()); continue; }
        show(px, w, h, scale);
        stbi_image_free(px);
        next.tv_nsec += step; while (next.tv_nsec >= 1000000000L) { next.tv_nsec -= 1000000000L; next.tv_sec++; }
        clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &next, NULL);
    }
    fprintf(stderr, "bootanim: %d frames shown\n", n);
    return 0;
}
