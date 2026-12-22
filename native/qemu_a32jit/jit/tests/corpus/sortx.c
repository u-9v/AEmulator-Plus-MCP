#include "common.h"
static u32 seed = 12345; static u32 rnd(void) { seed = seed * 1664525u + 1013904223u; return seed >> 8; }
static void qs(int *a, int lo, int hi) { while (lo < hi) { int p = a[(lo + hi) / 2], i = lo, j = hi; while (i <= j) { while (a[i] < p) i++; while (a[j] > p) j--; if (i <= j) { int t = a[i]; a[i] = a[j]; a[j] = t; i++; j--; } } if (j - lo < hi - i) { qs(a, lo, j); lo = i; } else { qs(a, i, hi); hi = j; } } }
static void ins(short *a, int n) { for (int i = 1; i < n; i++) { short v = a[i]; int j = i - 1; while (j >= 0 && a[j] > v) { a[j + 1] = a[j]; j--; } a[j + 1] = v; } }
typedef int (*cmpf)(const void *, const void *);
static int cmpi(const void *a, const void *b) { int x = *(const int *)a, y = *(const int *)b; return (x > y) - (x < y); }
static void isort(void *base, int n, int sz, cmpf c) { char *b = base; char tmp[16]; for (int i = 1; i < n; i++) { for (int k = 0; k < sz; k++) tmp[k] = b[i * sz + k]; int j = i - 1; while (j >= 0 && c(b + j * sz, tmp) > 0) { for (int k = 0; k < sz; k++) b[(j + 1) * sz + k] = b[j * sz + k]; j--; } for (int k = 0; k < sz; k++) b[(j + 1) * sz + k] = tmp[k]; } }
int cmain(void) {
    static int a[3000]; static short s[400]; static int c[300];
    for (int i = 0; i < 3000; i++) a[i] = (int)(rnd() & 0xffff) - 30000;
    qs(a, 0, 2999); u32 ck = 0; int ok = 1; for (int i = 0; i < 3000; i++) { ck = ck * 33 + (u32)a[i]; if (i && a[i - 1] > a[i]) ok = 0; }
    wr("qs "); putx(ck); wr("sorted "); putu(ok); nl();
    for (int i = 0; i < 400; i++) s[i] = (short)rnd(); ins(s, 400); ck = 0; for (int i = 0; i < 400; i++) ck = ck * 31 + (u16)s[i]; wr("ins "); putx(ck);
    for (int i = 0; i < 300; i++) c[i] = (int)rnd() % 1000; isort(c, 300, 4, cmpi); ck = 0; for (int i = 0; i < 300; i++) ck = ck * 7 + (u32)c[i]; wr("isort "); putx(ck);
    int lo = 0, hi = 2999, key = a[1234], found = -1; while (lo <= hi) { int m = (lo + hi) >> 1; if (a[m] == key) { found = m; break; } if (a[m] < key) lo = m + 1; else hi = m - 1; }
    wr("bs "); putu(found >= 0 && a[found] == key); nl();
    return 0;
}
