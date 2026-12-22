typedef unsigned int u32; typedef short s16; typedef unsigned long long u64; typedef long long i64; typedef unsigned char u8; typedef unsigned short u16;
static inline int sys3(int n, int a, int b, int c) {
    register int r0 __asm__("r0") = a, r1 __asm__("r1") = b, r2 __asm__("r2") = c;
    __asm__ volatile("mov r12, r7\n mov r7, %3\n svc 0\n mov r7, r12" : "+r"(r0) : "r"(r1), "r"(r2), "r"(n) : "r12", "memory"); return r0;
}
#define NOLOOP __attribute__((optimize("no-tree-loop-distribute-patterns"), used, noinline))
NOLOOP void *memcpy(void *d, const void *s, unsigned n) { unsigned char *a = d; const unsigned char *b = s; while (n--) *a++ = *b++; return d; }
NOLOOP void *memset(void *d, int v, unsigned n) { unsigned char *a = d; while (n--) *a++ = (unsigned char)v; return d; }
NOLOOP void *memmove(void *d, const void *s, unsigned n) { unsigned char *a = d; const unsigned char *b = s; if (a < b) while (n--) *a++ = *b++; else { a += n; b += n; while (n--) *--a = *--b; } return d; }
int raise(int sig) { (void)sig; for (;;); }
static void wr(const char *s) { int n = 0; while (s[n]) n++; sys3(4, 1, (int)s, n); }
static void putu(u64 v) { char b[24]; int i = 23; b[i] = 0; if (!v) b[--i] = '0'; while (v) { b[--i] = '0' + (int)(v % 10); v /= 10; } wr(b + i); }
static void putx(u32 v) { char b[11]; for (int i = 0; i < 8; i++) b[i] = "0123456789abcdef"[(v >> (28 - 4 * i)) & 15]; b[8] = '\n'; b[9] = 0; wr(b); }
static void nl(void) { wr("\n"); }
int cmain(void);
void cstart(u32 *sp) { (void)sp; int r = cmain(); sys3(248, r, 0, 0); for (;;); }
__attribute__((naked, used)) void _start(void) { __asm__ volatile("mov r0, sp\n bl cstart\n"); }
