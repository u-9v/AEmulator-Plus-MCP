#include "common.h"
#include <arm_neon.h>
static u32 hashb(const u8 *p, u32 n) { u32 h = 2166136261u; while (n--) h = (h ^ *p++) * 16777619u; return h; }
__attribute__((noinline)) static void rgb2gray(const u8 *rgb, u8 *g, int n) {
    for (int i = 0; i + 8 <= n; i += 8) { uint8x8x3_t px = vld3_u8(rgb + 3 * i); uint16x8_t y = vmull_u8(px.val[0], vdup_n_u8(77)); y = vmlal_u8(y, px.val[1], vdup_n_u8(150)); y = vmlal_u8(y, px.val[2], vdup_n_u8(29)); vst1_u8(g + i, vshrn_n_u16(y, 8)); }
}
__attribute__((noinline)) static void sat_ops(const u8 *a, const u8 *b, u8 *o, int n) {
    for (int i = 0; i + 16 <= n; i += 16) { uint8x16_t x = vld1q_u8(a + i), y = vld1q_u8(b + i); uint8x16_t r = vqaddq_u8(x, y); r = vsubq_u8(r, vqsubq_u8(x, vshrq_n_u8(y, 2))); r = vmaxq_u8(r, vminq_u8(x, y)); r = vabdq_u8(r, vrhaddq_u8(x, y)); vst1q_u8(o + i, r); }
}
__attribute__((noinline)) static float fdotn(const float *a, const float *b, int n) {
    float32x4_t acc = vdupq_n_f32(0); for (int i = 0; i + 4 <= n; i += 4) acc = vmlaq_f32(acc, vld1q_f32(a + i), vld1q_f32(b + i));
    float32x2_t s = vadd_f32(vget_low_f32(acc), vget_high_f32(acc)); s = vpadd_f32(s, s); return vget_lane_f32(s, 0);
}
__attribute__((noinline)) static void shuffle(const u8 *a, u8 *o) {
    uint8x16_t x = vld1q_u8(a), y = vld1q_u8(a + 16); uint8x16x2_t z = vzipq_u8(x, y); uint8x16x2_t u = vuzpq_u8(z.val[0], z.val[1]);
    uint8x8_t idx = vcreate_u8(0x0f0e0d0c03020100ULL); uint8x8_t t = vtbl2_u8((uint8x8x2_t){ { vget_low_u8(u.val[0]), vget_high_u8(u.val[1]) } }, idx);
    vst1q_u8(o, vcombine_u8(t, vrev64_u8(vext_u8(vget_low_u8(x), vget_high_u8(y), 3)))); vst1q_u8(o + 16, vtrnq_u8(x, y).val[1]);
}
__attribute__((noinline)) 
__attribute__((noinline)) static void wide(const short *a, int *o, int n) {
    for (int i = 0; i + 8 <= n; i += 8) { int16x8_t v = vld1q_s16(a + i); int32x4_t lo = vmull_n_s16(vget_low_s16(v), 3), hi = vmull_lane_s16(vget_high_s16(v), vget_low_s16(v), 1); lo = vqdmlal_s16(lo, vget_low_s16(v), vdup_n_s16(5)); vst1q_s32(o + i, vaddq_s32(lo, vshlq_n_s32(hi, 3))); }
}
__attribute__((noinline)) static void cvt(const float *a, int *o, float *r, int n) {
    for (int i = 0; i + 4 <= n; i += 4) { float32x4_t v = vld1q_f32(a + i); int32x4_t q = vcvtq_s32_f32(v); vst1q_s32(o + i, q); vst1q_f32(r + i, vmulq_n_f32(vcvtq_f32_s32(q), 0.5f)); }
}
int cmain(void) {
    static u8 rgb[3 * 256], g[256], a[256], b[256], o[256]; static short s16[128]; static int i32[128]; static float f[128], f2[128], fr[128];
    for (int i = 0; i < 3 * 256; i++) rgb[i] = (u8)(i * 7 + (i >> 3)); for (int i = 0; i < 256; i++) { a[i] = (u8)(i * 13 + 5); b[i] = (u8)(i * 29 + 3); }
    rgb2gray(rgb, g, 256); wr("gray "); putx(hashb(g, 256));
    sat_ops(a, b, o, 256); wr("sat "); putx(hashb(o, 256));
    for (int i = 0; i < 128; i++) { f[i] = (float)(i - 60) * 0.173f; f2[i] = 1.0f / (float)(i + 3); s16[i] = (short)(i * 977 - 30000); }
    float d = fdotn(f, f2, 128); union { float f; u32 u; } x; x.f = d; wr("fdot "); putx(x.u);
    shuffle(a, o); wr("shuf "); putx(hashb(o, 32));
    wide(s16, i32, 128); u32 ck = 0; for (int i = 0; i < 128; i++) ck = ck * 31 + (u32)i32[i]; wr("wide "); putx(ck);
    cvt(f, i32, fr, 128); ck = 0; for (int i = 0; i < 128; i++) { union { float f; u32 u; } y; y.f = fr[i]; ck = ck * 31 + (u32)i32[i] + y.u; } wr("cvt "); putx(ck);
    return 0;
}
