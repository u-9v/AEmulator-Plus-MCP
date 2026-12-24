/* Regressions from the 2026-12 JIT review. Each test runs in a child, so one crash does not hide the others.
 * arm-linux-gnueabihf-gcc -O2 -march=armv7-a -mfpu=neon-vfpv4 -marm -static tests/review.c -o review   (also with -mthumb) */
#define _GNU_SOURCE
#include <signal.h>
#include <setjmp.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/auxv.h>
#include <sys/mman.h>
#include <sys/time.h>
#include <sys/wait.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>

#define CHECK(c) do { if (!(c)) { printf("     line %d: %s\n", __LINE__, #c); exit(1); } } while (0)
static double now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec + t.tv_nsec * 1e-9; }
static void on(int sig, void (*f)(int, siginfo_t *, void *)) { struct sigaction a = { 0 }; a.sa_sigaction = f; a.sa_flags = SA_SIGINFO; sigaction(sig, &a, 0); }

static void t_pli(void) {
    static volatile uint32_t w[4] = { 0x11223344, 0x55667788 };
    register volatile uint32_t *p __asm__("r0") = w;
    register uint32_t off __asm__("r1") = 4;
    __asm__ volatile("pli [r0]\n pli [r0, #4]\n pli [r0, r1]\n pld [r0]\n pld [r0, r1]" : "+r"(p), "+r"(off) :: "memory");
    CHECK(p == w); CHECK(off == 4); CHECK(w[0] == 0x11223344 && w[1] == 0x55667788);
}

static void t_setend(void) {
    static volatile uint32_t w = 0x11223344;
    uint32_t be, le, be2, n;
    __asm__ volatile("setend be\n ldr %0, [%1]\n setend le\n ldr %2, [%1]" : "=&r"(be), "+r"((uint32_t){ (uintptr_t)&w }), "=&r"(le) :: "memory");
    CHECK(be == 0x44332211); CHECK(le == 0x11223344);
    /* a loop and a branch while big-endian, then a system call, then normal code again */
    __asm__ volatile("setend be\n mov %1, #100\n1: ldr %0, [%2]\n subs %1, %1, #1\n bne 1b\n setend le" : "=&r"(be2), "=&r"(n) : "r"(&w) : "cc", "memory");
    CHECK(be2 == 0x44332211);
    getppid();
    CHECK(w == 0x11223344);
}

static void t_hwcap(void) {
    unsigned long h = getauxval(AT_HWCAP);
    CHECK(!(h & (0x3fu << 22)));                 /* fphp asimdhp asimddp asimdfhm asimdbf16 i8mm */
    CHECK(h & (1u << 12));                       /* NEON stays */
}

static uint32_t movw(unsigned v) { return 0xe3000000 | (v & 0xfff) | ((v & 0xf000) << 4); }
typedef unsigned (*fn)(void);
static void t_smc_nosync(void) {                 /* rewritten without cacheflush */
    uint32_t *c = mmap(0, 8192, 7, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    c[0] = movw(0); c[1] = 0xe12fff1e;
    __builtin___clear_cache((char *)c, (char *)(c + 2));
    for (unsigned i = 1; i < 2000; i++) {
        c[0] = movw(i);
        __asm__ volatile("" ::: "memory");
        CHECK(((fn)c)() == i);
    }
}

static void t_rewrite_speed(void) {              /* the same address, 6 x 20000 times, reached through a direct branch */
    uint32_t *c = mmap(0, 8192, 7, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    uint32_t *target = c + 1024;                 /* second page */
    c[0] = 0xea000000 | (1024 - 2);              /* b target */
    target[0] = movw(0); target[1] = 0xe12fff1e;
    __builtin___clear_cache((char *)c, (char *)(target + 2));
    double first = 0, last = 0;
    for (int batch = 0; batch < 6; batch++) {
        double t0 = now();
        for (unsigned i = 0; i < 20000; i++) {
            target[0] = movw(i);
            __builtin___clear_cache((char *)target, (char *)(target + 1));
            CHECK(((fn)c)() == i);
        }
        last = now() - t0;
        if (!batch) first = last;
        printf("     batch %d: %.2f s\n", batch + 1, last);
    }
    CHECK(last < first * 2 + 0.5);
}

static char *pages;
static volatile int faults;
static uint32_t fault_r0, fault_r1, want_r0;
static void ldm_segv(int s, siginfo_t *si, void *uc) {
    ucontext_t *u = uc;
    faults++;
    fault_r0 = u->uc_mcontext.arm_r0; fault_r1 = u->uc_mcontext.arm_r1;
    mprotect(pages + 4096, 4096, PROT_READ | PROT_WRITE);
    if (fault_r0 != want_r0) exit((printf("     base is %08x, want %08x\n", fault_r0, want_r0), 1));
}
static void t_fault_base(void) {
    pages = mmap(0, 8192, 3, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    uint32_t *w = (uint32_t *)(pages + 4096) - 2;
    on(SIGSEGV, ldm_segv);
    for (int kind = 0; kind < 4; kind++) {
        w[0] = 10; w[1] = 11; w[2] = 12; w[3] = 13;
        mprotect(pages + 4096, 4096, PROT_NONE);
        register uint32_t r0 __asm__("r0") = (uintptr_t)w;
        register uint32_t r1 __asm__("r1") = 0;
        register uint32_t r2 __asm__("r2") = 0;
        register uint32_t r3 __asm__("r3") = 0;
        want_r0 = r0;
        if (kind == 0) { __asm__ volatile("ldmia r0, {r0-r3}" : "+r"(r0), "=r"(r1), "=r"(r2), "=r"(r3) :: "memory"); CHECK(r0 == 10 && r1 == 11 && r2 == 12 && r3 == 13); }
        if (kind == 1) { __asm__ volatile("ldm r0, {r0, r2, r3}" : "+r"(r0), "=r"(r2), "=r"(r3) :: "memory"); CHECK(r0 == 10 && r2 == 11 && r3 == 12); }
        if (kind == 2) { r0 = want_r0 = r0 + 4; __asm__ volatile("ldrd r0, r1, [r0]" : "+r"(r0), "=r"(r1) :: "memory"); CHECK(r0 == 11 && r1 == 12); }
        if (kind == 3) { r1 = (uintptr_t)w + 4; r0 = want_r0 = 5; __asm__ volatile("ldrd r0, r1, [r1]" : "+r"(r0), "+r"(r1) :: "memory"); CHECK(r0 == 11 && r1 == 12); }
    }
    CHECK(faults == 4);
}

static sigjmp_buf jb;
static void jump(int s, siginfo_t *si, void *uc) { siglongjmp(jb, s); }
static void t_short_vector(void) {               /* FPSCR.LEN = 2: one VADD works on two registers */
    static const float in[2] = { 1, 2 };
    float r[2] = { 0, 0 };
    uint32_t fpscr;
    __asm__ volatile("vmrs %0, fpscr" : "=r"(fpscr));
    __asm__ volatile("vldmia %0, {s16-s17}\n vmsr fpscr, %1\n vadd.f32 s8, s16, s16\n vmsr fpscr, %2\n vstmia %3, {s8-s9}"
                     :: "r"(in), "r"(fpscr | (1 << 16)), "r"(fpscr), "r"(r) : "memory", "s8", "s9", "s16", "s17");
    CHECK(r[0] == 2 && r[1] == 4);
    getppid();
    volatile float a = 2, b = 3;
    CHECK(a * b == 6);
}

static void t_exec_only(void) {
    uint32_t *c = mmap(0, 4096, 3, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    c[0] = movw(77); c[1] = 0xe12fff1e;
    __builtin___clear_cache((char *)c, (char *)(c + 2));
    CHECK(!mprotect(c, 4096, PROT_EXEC));
    CHECK(((fn)c)() == 77);
}

static volatile unsigned ticks;
static void tick(int s, siginfo_t *si, void *uc) { ticks++; }
__attribute__((target("thumb"), noinline)) static uint32_t it_loop(uint32_t n) {
    uint32_t acc = 0;
    __asm__ volatile("1: cmp %1, #0\n tst %1, #1\n ite ne\n addne %0, %0, #3\n addeq %0, %0, #1\n subs %1, %1, #1\n bne 1b" : "+l"(acc), "+l"(n) :: "cc");
    return acc;
}
static void t_signals_in_it(void) {
    on(SIGALRM, tick);
    struct itimerval it = { { 0, 200 }, { 0, 200 } };
    setitimer(ITIMER_REAL, &it, 0);
    double t0 = now();
    while (now() - t0 < 1.0) CHECK(it_loop(100000) == 200000);
    CHECK(ticks > 100);
}

static void t_counter(void) {
    uint32_t lo, hi, f;
    on(SIGILL, jump);
    CHECK(!sigsetjmp(jb, 1));
    __asm__ volatile("mrc p15, 0, %0, c14, c0, 0" : "=r"(f));
    __asm__ volatile("mrrc p15, 1, %0, %1, c14" : "=r"(lo), "=r"(hi));
    uint64_t a = ((uint64_t)hi << 32) | lo;
    double t0 = now();
    while (now() - t0 < 0.2) ;
    __asm__ volatile("mrrc p15, 1, %0, %1, c14" : "=r"(lo), "=r"(hi));
    double s = (double)((((uint64_t)hi << 32) | lo) - a) / f;
    CHECK(f && s > 0.15 && s < 1.0);
}

int main(int argc, char **argv) {
    static const struct { const char *name; void (*f)(void); } T[] = {
        { "PLI is only a hint", t_pli }, { "SETEND BE", t_setend }, { "HWCAP has no untranslated features", t_hwcap },
        { "code rewritten without cacheflush", t_smc_nosync }, { "repeated rewrites stay fast", t_rewrite_speed },
        { "faulting LDM/LDRD keeps its base", t_fault_base }, { "VFP short vectors", t_short_vector },
        { "execute-only memory", t_exec_only }, { "signals inside IT blocks", t_signals_in_it }, { "CNTVCT / CNTFRQ", t_counter },
    };
    int bad = 0;
    setvbuf(stdout, 0, _IONBF, 0);
    for (unsigned i = 0; i < sizeof T / sizeof *T; i++) {
        if (argc > 1 && !strstr(T[i].name, argv[1])) continue;
        pid_t p = fork();
        if (!p) { alarm(T[i].f == t_signals_in_it ? 0 : 100); T[i].f(); exit(0); }
        int st; waitpid(p, &st, 0);
        int ok = WIFEXITED(st) && !WEXITSTATUS(st);
        printf("%s %s", ok ? "ok  " : "FAIL", T[i].name);
        if (WIFSIGNALED(st)) printf(" (signal %d)", WTERMSIG(st));
        printf("\n"); bad += !ok;
    }
    printf("review: %d failed\n", bad);
    return bad != 0;
}
