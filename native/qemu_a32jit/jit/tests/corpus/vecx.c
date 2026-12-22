#include "common.h"
/* plain C that the auto-vectorizer (-O3 -mfpu=neon) turns into NEON */
#define N 512
static float fa[N], fb[N], fc[N]; static short sa[N], sb[N]; static unsigned char ua[N], ub[N], uc[N]; static int ia[N], ib[N];
__attribute__((noinline)) static void k1(void) { for (int i = 0; i < N; i++) fc[i] = fa[i] * fb[i] + fa[i] * 0.5f - fb[i]; }
__attribute__((noinline)) static void k2(void) { for (int i = 0; i < N; i++) sa[i] = (short)((sa[i] * 3 + sb[i]) >> 2); }
__attribute__((noinline)) static void k3(void) { for (int i = 0; i < N; i++) { int v = ua[i] + ub[i]; uc[i] = v > 255 ? 255 : (unsigned char)v; } }
__attribute__((noinline)) static int k4(void) { int s = 0; for (int i = 0; i < N; i++) s += ia[i] * ib[i]; return s; }
__attribute__((noinline)) static void k5(void) { for (int i = 0; i < N; i++) ia[i] = (int)(fa[i] * 100.0f) ^ ib[i]; }
__attribute__((noinline)) static float k6(void) { float m = fa[0]; for (int i = 1; i < N; i++) m = fa[i] > m ? fa[i] : m; return m; }
int cmain(void) {
    for (int i = 0; i < N; i++) { fa[i] = (float)(i % 37) * 0.31f - 5.0f; fb[i] = (float)((i * 7) % 23) * 0.17f + 0.5f; sa[i] = (short)(i * 311); sb[i] = (short)(i * 97 - 5000); ua[i] = (u8)(i * 3); ub[i] = (u8)(i * 5 + 100); ia[i] = i * 1013 - 100000; ib[i] = i ^ 0x55; }
    k1(); u32 ck = 0; for (int i = 0; i < N; i++) { union { float f; u32 u; } x; x.f = fc[i]; ck = ck * 33 + x.u; } wr("k1 "); putx(ck);
    k2(); ck = 0; for (int i = 0; i < N; i++) ck = ck * 33 + (u16)sa[i]; wr("k2 "); putx(ck);
    k3(); ck = 0; for (int i = 0; i < N; i++) ck = ck * 33 + uc[i]; wr("k3 "); putx(ck);
    wr("k4 "); putx((u32)k4()); k5(); ck = 0; for (int i = 0; i < N; i++) ck = ck * 33 + (u32)ia[i]; wr("k5 "); putx(ck);
    union { float f; u32 u; } m; m.f = k6(); wr("k6 "); putx(m.u);
    return 0;
}
