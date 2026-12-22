#include "common.h"
static u32 crc_tab[256];
static u32 crc(const u8 *p, u32 n) { u32 c = ~0u; while (n--) c = crc_tab[(c ^ *p++) & 255] ^ (c >> 8); return ~c; }
static u32 adler(const u8 *p, u32 n) { u32 a = 1, b = 0; while (n--) { a = (a + *p++) % 65521; b = (b + a) % 65521; } return b << 16 | a; }
static u64 collatz(u64 n) { u64 steps = 0; while (n != 1) { n = (n & 1) ? 3 * n + 1 : n >> 1; steps++; } return steps; }
static u64 fib(int n) { u64 a = 0, b = 1; while (n--) { u64 t = a + b; a = b; b = t; } return a; }
static int rfib(int n) { return n < 2 ? n : rfib(n - 1) + rfib(n - 2); }
static u64 gcd(u64 a, u64 b) { return b ? gcd(b, a % b) : a; }
int cmain(void) {
    static u8 buf[20000]; static u8 sieve[100000];
    for (u32 i = 0; i < 256; i++) { u32 c = i; for (int k = 0; k < 8; k++) c = (c & 1) ? 0xedb88320u ^ (c >> 1) : c >> 1; crc_tab[i] = c; }
    for (u32 i = 0; i < sizeof buf; i++) buf[i] = (u8)(i * i + 7 * i);
    wr("crc "); putx(crc(buf, sizeof buf)); wr("adler "); putx(adler(buf, sizeof buf));
    int cnt = 0; for (u32 i = 2; i < 100000; i++) { if (!sieve[i]) { cnt++; for (u32 j = i * 2; j < 100000; j += i) sieve[j] = 1; } } wr("primes "); putu(cnt); nl();
    u64 mx = 0, at = 0; for (u64 n = 1; n < 3000; n++) { u64 s = collatz(n); if (s > mx) { mx = s; at = n; } } wr("collatz "); putu(at); wr(" "); putu(mx); nl();
    wr("fib90 "); putu(fib(90)); wr(" rfib22 "); putu(rfib(22)); nl();
    u64 x = 0x123456789abcdefULL; for (int i = 0; i < 50; i++) { x = x * 6364136223846793005ULL + 1442695040888963407ULL; } wr("lcg "); putu(x); wr(" "); putu(x / 1000003); wr(" "); putu(x % 1000003); nl();
    i64 y = -9876543210123LL; wr("sdiv "); putu((u64)(y / 7919)); wr(" "); putu((u64)(y % 7919)); wr(" "); putu((u64)(y >> 5)); wr(" "); putu((u64)((i64)(int)y * (i64)(int)(y >> 7))); nl();
    wr("gcd "); putu(gcd(0xfedcba987654321ULL, 0x123456789abcdefULL)); nl();
    int mat[12][12], res[12][12]; for (int i = 0; i < 12; i++) for (int j = 0; j < 12; j++) mat[i][j] = i * 3 - j * 2 + 1;
    for (int i = 0; i < 12; i++) for (int j = 0; j < 12; j++) { int s = 0; for (int k = 0; k < 12; k++) s += mat[i][k] * mat[k][j]; res[i][j] = s; }
    u32 ck = 0; for (int i = 0; i < 12; i++) for (int j = 0; j < 12; j++) ck = ck * 131 + (u32)res[i][j]; wr("mat "); putx(ck);
    return 0;
}
