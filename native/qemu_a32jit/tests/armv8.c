/* ARMv8 AArch32 instructions that armv8-a builds of Android use; run ARM and Thumb builds, every line must say ok.
 * arm-linux-gnueabihf-gcc -O2 -march=armv8-a -mfpu=neon-fp-armv8 -static [-marm] tests/armv8.c -lpthread */
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <sys/auxv.h>
#include <stdint.h>

static int bad;
static void ok(const char *n, int c) { printf("%s %s\n", c ? "ok  " : "FAIL", n); bad += !c; }

#define ORD(sfx, type) do { volatile type m = 0; uint32_t v, st; \
    __asm__ volatile("stl" sfx " %0, [%1]" :: "r"(0x81828384u), "r"(&m) : "memory"); \
    __asm__ volatile("lda" sfx " %0, [%1]" : "=r"(v) : "r"(&m) : "memory"); \
    ok("stl" sfx "/lda" sfx, v == (type)0x81828384u); \
    do __asm__ volatile("ldaex" sfx " %0, [%2]\n add %0, %0, #1\n stlex" sfx " %1, %0, [%2]" : "=&r"(v), "=&r"(st) : "r"(&m) : "memory"); while (st); \
    ok("ldaex" sfx "/stlex" sfx, m == (type)0x81828385u); } while (0)

static volatile uint32_t lock, ready, payload;
static uint32_t count, seen_stale;
static void *worker(void *a) {
    for (int i = 0; i < 100000; i++) {
        uint32_t v, st;
        do __asm__ volatile("ldaex %0, [%2]\n cmp %0, #0\n it eq\n strexeq %1, %3, [%2]\n it ne\n movne %1, #1"
                            : "=&r"(v), "=&r"(st) : "r"(&lock), "r"(1) : "cc", "memory"); while (st);
        count++;
        __asm__ volatile("stl %0, [%1]" :: "r"(0), "r"(&lock) : "memory");
    }
    return a;
}

/* Every VSEL condition, S and D, each with a later CMP that overwrites all of NZCV: the optimizer must still
 * produce the first CMP's flags. ".w b 1f" puts the VSEL in the next block, so the lookahead is covered too. */
static int vsel_s(int cc, int x, int y, int split) { float a = 1, b = 2, r = 0;
#define S(c, g) __asm__ volatile("cmp %3, %4\n" g "vsel" c ".f32 %0, %1, %2\n cmp %3, %3" : "=&t"(r) : "t"(a), "t"(b), "r"(x), "r"(y) : "cc")
    switch (cc * 2 + split) {
    case 0: S("eq", ""); break; case 1: S("eq", "b 1f\n1:\n"); break;
    case 2: S("vs", ""); break; case 3: S("vs", "b 1f\n1:\n"); break;
    case 4: S("ge", ""); break; case 5: S("ge", "b 1f\n1:\n"); break;
    case 6: S("gt", ""); break; case 7: S("gt", "b 1f\n1:\n"); break;
    }
    return r == 1; }
static int vsel_d(int cc, int x, int y, int split) { double a = 1, b = 2, r = 0;
#define D(c, g) __asm__ volatile("cmp %3, %4\n" g "vsel" c ".f64 %P0, %P1, %P2\n cmp %3, %3" : "=&w"(r) : "w"(a), "w"(b), "r"(x), "r"(y) : "cc")
    switch (cc * 2 + split) {
    case 0: D("eq", ""); break; case 1: D("eq", "b 1f\n1:\n"); break;
    case 2: D("vs", ""); break; case 3: D("vs", "b 1f\n1:\n"); break;
    case 4: D("ge", ""); break; case 5: D("ge", "b 1f\n1:\n"); break;
    case 6: D("gt", ""); break; case 7: D("gt", "b 1f\n1:\n"); break;
    }
    return r == 1; }
static void vsel_all(void)
{
    static const int v[][2] = { {5,5}, {6,5}, {4,5}, {-5,5}, {5,-5}, {INT32_MIN,1}, {INT32_MAX,-1} };
    static const char *n[4] = { "vseleq", "vselvs", "vselge", "vselgt" };
    for (int cc = 0; cc < 4; cc++) {
        int good = 1;
        for (unsigned i = 0; i < sizeof v / sizeof *v; i++) {
            volatile int x = v[i][0], y = v[i][1];
            int d, ovf = __builtin_sub_overflow(x, y, &d);
            int want = cc == 0 ? x == y : cc == 1 ? ovf : cc == 2 ? x >= y : x > y;
            for (int split = 0; split < 2; split++)
                good &= vsel_s(cc, x, y, split) == want && vsel_d(cc, x, y, split) == want;
        }
        ok(n[cc], good);
    }
}

int main(void)
{
    vsel_all();
    ORD("b", uint8_t); ORD("h", uint16_t); ORD("", uint32_t);
    { volatile uint64_t m = 0x1122334455667788ull; uint32_t st; register uint32_t lo __asm__("r4"), hi __asm__("r5");
      do __asm__ volatile("ldaexd %0, %1, [%3]\n adds %0, %0, #1\n stlexd %2, %0, %1, [%3]" : "=&r"(lo), "=&r"(hi), "=&r"(st) : "r"(&m) : "cc", "memory"); while (st);
      ok("ldaexd/stlexd", m == 0x1122334455667789ull); }
    pthread_t t[4];
    for (int i = 0; i < 4; i++) pthread_create(&t[i], 0, worker, 0);
    for (int i = 0; i < 4; i++) pthread_join(t[i], 0);
    ok("lock built on ldaex/stl, 4 threads", count == 400000);
    /* floating point of ARMv8: not translated by a32jit, runs on the TCG fallback */
    { float a = 2.5f, b = -3.0f, r; int i;
      __asm__ volatile("vmaxnm.f32 %0, %1, %2" : "=t"(r) : "t"(a), "t"(b)); ok("vmaxnm", r == 2.5f);
      __asm__ volatile("vrinta.f32 %0, %1" : "=t"(r) : "t"(a)); ok("vrinta", r == 3.0f);
      __asm__ volatile("vcvtm.s32.f32 %0, %1" : "=t"(r) : "t"(b)); __builtin_memcpy(&i, &r, 4); ok("vcvtm", i == -3);
      __asm__ volatile("vcmp.f32 %1, %2\n vmrs APSR_nzcv, fpscr\n vselgt.f32 %0, %1, %2" : "=t"(r) : "t"(a), "t"(b) : "cc"); ok("vselgt", r == 2.5f); }
    /* the flags VSEL reads must survive although a later compare overwrites them */
    { float a = 2.5f, b = -3.0f, r; int x = 5;
      __asm__ volatile("cmp %3, #5\n vseleq.f32 %0, %1, %2\n cmp %3, #6" : "=&t"(r) : "t"(a), "t"(b), "r"(x) : "cc"); ok("cmp/vseleq/cmp", r == 2.5f); }
    printf("hwcap2 %lx\narmv8: %d failed\n", getauxval(AT_HWCAP2), bad);
    return bad != 0;
}
