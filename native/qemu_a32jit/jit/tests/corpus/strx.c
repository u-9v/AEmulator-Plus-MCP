#include "common.h"
static void *mcpy(void *d, const void *s, u32 n) { u8 *a = d; const u8 *b = s; while (n--) *a++ = *b++; return d; }
static void *mmov(void *d, const void *s, u32 n) { u8 *a = d; const u8 *b = s; if (a < b) while (n--) *a++ = *b++; else { a += n; b += n; while (n--) *--a = *--b; } return d; }
static u32 hash(const u8 *p, u32 n) { u32 h = 2166136261u; while (n--) h = (h ^ *p++) * 16777619u; return h; }
struct rec { u8 a; u16 b; u32 c; i64 d; char name[12]; };
struct bits { unsigned x : 5, y : 11, z : 3, w : 13; };
static int slen(const char *s) { int n = 0; while (*s++) n++; return n; }
static int scmp(const char *a, const char *b) { while (*a && *a == *b) { a++; b++; } return (u8)*a - (u8)*b; }
static void utoa(u32 v, char *o, int base) { char t[34]; int i = 0; do { t[i++] = "0123456789abcdef"[v % base]; v /= base; } while (v); int k = 0; while (i) o[k++] = t[--i]; o[k] = 0; }
int cmain(void) {
    static u8 a[600], b[600]; for (int i = 0; i < 600; i++) a[i] = (u8)(i * 13 + 5);
    u32 ck = 0; for (int off = 0; off < 9; off++) for (int len = 0; len < 130; len += 17) { mcpy(b + off, a + 3, len); ck = ck * 31 + hash(b, 300); mmov(b + 7 + off, b + off, len); ck = ck * 31 + hash(b, 300); mmov(b + off, b + 11 + off, len); ck = ck * 31 + hash(b, 300); }
    wr("mem "); putx(ck);
    struct rec r[4]; for (int i = 0; i < 4; i++) { r[i].a = (u8)i; r[i].b = (u16)(i * 1000); r[i].c = 0x1000 * i; r[i].d = -(i64)i * 123456789012LL; utoa(i * 77777, r[i].name, 10); }
    struct rec t = r[2]; r[2] = r[3]; r[3] = t; ck = 0; for (int i = 0; i < 4; i++) ck = ck * 17 + r[i].a + r[i].b + r[i].c + (u32)r[i].d + (u32)(r[i].d >> 32) + (u32)slen(r[i].name); wr("rec "); putx(ck);
    struct bits bb = { 31, 2047, 5, 8191 }; bb.y += 3; bb.z ^= 2; bb.w -= 5; wr("bits "); putx(bb.x | bb.y << 5 | bb.z << 16 | bb.w << 19);
    char s1[40], s2[40]; utoa(0xdeadbeef, s1, 16); utoa(0xdeadbeef, s2, 2); wr(s1); wr(" "); wr(s2); wr(" cmp "); putu(scmp(s1, s2) > 0); putu(scmp(s1, s1)); nl();
    u32 v = 0x80000001; u32 res = 0; for (int i = 0; i < 40; i++) { res += (v << (i & 31)) ^ (v >> (i & 31)) ^ (u32)((int)v >> (i & 31)); res ^= (v * (u32)i) + ((v >> i) | (v << (32 - (i & 31)))); } wr("shifts "); putx(res);
    return 0;
}
