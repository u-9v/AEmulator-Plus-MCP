#include "common.h"
union fu { float f; u32 u; }; union du { double d; u64 u; };
static void pf(float f) { union fu x; x.f = f; putx(x.u); }
static void pd(double d) { union du x; x.d = d; putx((u32)(x.u >> 32)); putx((u32)x.u); }
static double dsqrt(double v) { if (v <= 0) return 0; double x = v > 1 ? v : 1; for (int i = 0; i < 40; i++) x = 0.5 * (x + v / x); return x; }
static float fsq(float v) { if (v <= 0) return 0; float x = v > 1 ? v : 1; for (int i = 0; i < 25; i++) x = 0.5f * (x + v / x); return x; }
static double dsin(double x) { double t = x, s = x, x2 = x * x; for (int i = 1; i < 12; i++) { t *= -x2 / ((2 * i) * (2 * i + 1)); s += t; } return s; }
static float poly(float x) { return ((((0.25f * x + 1.5f) * x - 2.75f) * x + 0.125f) * x - 7.0f) * x + 1.0f; }
int cmain(void) {
    float a[64], b[64]; double c[32];
    for (int i = 0; i < 64; i++) { a[i] = (float)(i * 3 - 90) * 0.37f; b[i] = 1.0f / (float)(i + 1); }
    for (int i = 0; i < 32; i++) c[i] = (double)(i - 16) * 1.234567891234;
    float dot = 0; for (int i = 0; i < 64; i++) dot += a[i] * b[i]; wr("dot "); pf(dot); nl();
    double ds = 0; for (int i = 0; i < 32; i++) ds += c[i] * c[31 - i]; wr("ddot "); pd(ds);
    wr("sqrt "); pd(dsqrt(2.0)); pf(fsq(10.0f)); nl();
    wr("sin "); pd(dsin(0.5)); pd(dsin(-1.25)); nl();
    float acc = 0; for (int i = 0; i < 64; i++) acc += poly(a[i] * 0.01f); wr("poly "); pf(acc); nl();
    int iacc = 0; for (int i = 0; i < 64; i++) iacc += (int)(a[i] * 3.7f) + (int)(c[i & 31] * -2.5); wr("cvt "); putx((u32)iacc);
    unsigned ucv = 0; for (int i = 0; i < 64; i++) ucv += (unsigned)(a[i] > 0 ? a[i] * 1000.0f : 0.0f); wr("ucvt "); putx(ucv);
    float m[4][4], r[4][4]; for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) m[i][j] = (float)(i * 4 + j) * 0.5f - 3.0f;
    for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) { float s = 0; for (int k = 0; k < 4; k++) s += m[i][k] * m[k][j]; r[i][j] = s; }
    u32 ck = 0; for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) { union fu x; x.f = r[i][j]; ck = ck * 31 + x.u; } wr("mat "); putx(ck);
    double e = 1.0, t = 1.0; for (int i = 1; i < 30; i++) { t /= i; e += t; } wr("e "); pd(e);
    float mx = a[0], mn = a[0]; for (int i = 1; i < 64; i++) { if (a[i] > mx) mx = a[i]; if (a[i] < mn) mn = a[i]; } wr("minmax "); pf(mn); pf(mx); nl();
    double big = 1e300; wr("ovf "); pd(big * big); pd(-big * big); pd(big * big - big * big); pd(1.0 / (big - big)); nl();
    float den = 1e-38f; wr("den "); pf(den * 0.1f); pf(den / 3.0f); nl();
    long long ll = 0x123456789abLL; wr("ll2d "); pd((double)ll); pd((double)(unsigned long long)ll * 3.0); putu((u64)(long long)(123456.789 * 1e6));
    return 0;
}
