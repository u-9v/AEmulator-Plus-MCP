/* Integration gaps: things Android runtimes do that the other tests do not. Every line must say ok, with and without AEMU_JIT=0.
 * arm-linux-gnueabihf-gcc -O2 -march=armv7-a -mfpu=neon-vfpv4 -masm-syntax-unified [-marm] -static tests/gaps.c -lpthread
 * Under qemu-aarch64 use -cpu cortex-a72: the default "max" CPU does not fault on unaligned LDREX. */
#define _GNU_SOURCE
#include <pthread.h>
#include <signal.h>
#include <setjmp.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <ucontext.h>
#include <unistd.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <sys/wait.h>

static int bad, sub;
#define CHECK(c) do { if (!(c)) { if (sub < 8) printf("     line %d: %s\n", __LINE__, #c); sub++; } } while (0)
static const char *only;
static void run(const char *name, void (*f)(void)) {
    if (only && !strstr(name, only)) return;
    fflush(stdout);
    pid_t p = fork();
    if (!p) { alarm(100); f(); fflush(stdout); _exit(sub != 0); }
    int st = 0; waitpid(p, &st, 0);
    int ok = WIFEXITED(st) && !WEXITSTATUS(st);
    printf("%s %s", ok ? "ok  " : "FAIL", name);
    if (WIFSIGNALED(st)) printf(" (signal %d)", WTERMSIG(st));
    printf("\n"); bad += !ok;
}
static void flush(void *a, size_t n) { __builtin___clear_cache((char *)a, (char *)a + n); }
static uint32_t movw(unsigned v) { return 0xe3000000 | (v & 0xfff) | ((v & 0xf000) << 4); }
#define BX_LR 0xe12fff1e
typedef unsigned (*fn)(void);

/* ---- lazy faults: the second page is inaccessible until the handler opens it, then the instruction is retried */
static uint8_t *page2; static volatile int faults;
static void open_page(int s, siginfo_t *si, void *u) { (void)s; (void)u; faults++; if ((uint8_t *)si->si_addr < page2 || (uint8_t *)si->si_addr >= page2 + 4096) _exit(7); mprotect(page2, 4096, PROT_READ | PROT_WRITE); }
typedef struct { uint32_t base, r[4]; uint64_t d[4]; } Out;
#define LAZY(name, offset, ...) \
    static void name(uint8_t *p, Out *o) { \
        register uint32_t b __asm__("r4") = (uint32_t)(p + 4096 - (offset)); \
        register uint32_t a0 __asm__("r0") = 0x11, a1 __asm__("r1") = 0x22, a2 __asm__("r2") = 0x33, a3 __asm__("r3") = 0x44; \
        uint64_t init[4] = { 0x0101010101010101ull, 0x0202020202020202ull, 0x0303030303030303ull, 0x0404040404040404ull }; \
        __asm__ volatile("vldm %[i], {d0-d3}\n\t" __VA_ARGS__ "\n\tvstm %[o], {d0-d3}" \
            : "+r"(b), "+r"(a0), "+r"(a1), "+r"(a2), "+r"(a3) : [i] "r"(init), [o] "r"(o->d) : "d0", "d1", "d2", "d3", "r5", "r6", "memory", "cc"); \
        o->base = b - (uint32_t)p; o->r[0] = a0; o->r[1] = a1; o->r[2] = a2; o->r[3] = a3; \
    }
LAZY(l_ldm,    8,  "ldmia r4!, {r0-r3}")
LAZY(l_ldmbase,8,  "mov r5, r4\n\tldmia r5, {r0, r1, r2, r5}")
LAZY(l_ldmdb,  -8, "ldmdb r4!, {r0-r3}")
LAZY(l_stm,    8,  "stmia r4!, {r0-r3}")
LAZY(l_ldrd,   4,  "ldrd r0, r1, [r4], #8")
LAZY(l_strd,   4,  "strd r0, r1, [r4, #0]!")
LAZY(l_ldrpre, -4, "ldr r0, [r4, #-4]!\n\tstr r1, [r4, #4]!")
LAZY(l_vld1,   16, "vld1.8 {d0-d3}, [r4]!")
LAZY(l_vst1,   16, "vst1.8 {d0-d3}, [r4]!")
LAZY(l_vld4,   12, "vld4.8 {d0-d3}, [r4]!")
LAZY(l_vst4,   12, "vst4.16 {d0-d3}, [r4]!")
LAZY(l_vld3r,  12, "mov r5, #24\n\tvld3.32 {d0,d1,d2}, [r4], r5")
LAZY(l_vldlane,-0, "vld1.32 {d1[1]}, [r4]!")
LAZY(l_vldm,   8,  "vldmia r4!, {d0-d3}")
LAZY(l_vstmdb, -8, "vstmdb r4!, {d0-d3}")
LAZY(l_vldr,   0,  "vldr d2, [r4]")
LAZY(l_push,   -8, "mov r5, sp\n\tmov sp, r4\n\tpush {r0-r3}\n\tmov r4, sp\n\tmov sp, r5")
LAZY(l_pop,    8,  "mov r5, sp\n\tmov sp, r4\n\tpop {r0-r3}\n\tmov r4, sp\n\tmov sp, r5")
LAZY(l_itldm,  8,  "cmp r0, r0\n\titt eq\n\tldmiaeq r4!, {r0-r3}\n\taddeq r0, r0, #1")
LAZY(l_flags,  0,  "cmp r0, r1\n\tldr r2, [r4]\n\tite lo\n\tmovlo r3, #5\n\tmovhs r3, #6")
static void t_lazy(void) {
    struct { const char *n; void (*f)(uint8_t *, Out *); } t[] = {
#define E(x) { #x, x }
        E(l_ldm), E(l_ldmbase), E(l_ldmdb), E(l_stm), E(l_ldrd), E(l_strd), E(l_ldrpre), E(l_vld1), E(l_vst1), E(l_vld4), E(l_vst4),
        E(l_vld3r), E(l_vldlane), E(l_vldm), E(l_vstmdb), E(l_vldr), E(l_push), E(l_pop), E(l_itldm), E(l_flags) };
    struct sigaction sa = { 0 }; sa.sa_sigaction = open_page; sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    static char alt[65536]; stack_t ss = { alt, 0, sizeof alt }; sigaltstack(&ss, 0); sigaction(SIGSEGV, &sa, 0);
    uint8_t *p = mmap(0, 8192, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0); page2 = p + 4096;
    for (unsigned i = 0; i < sizeof t / sizeof *t; i++) {
        Out good, lazy; static uint8_t gm[8192];
        mprotect(page2, 4096, PROT_READ | PROT_WRITE);
        for (int k = 0; k < 8192; k++) p[k] = k * 7 + 3;
        memset(&good, 0, sizeof good); t[i].f(p, &good); memcpy(gm, p, 8192);
        for (int k = 0; k < 8192; k++) p[k] = k * 7 + 3;
        mprotect(page2, 4096, PROT_NONE); faults = 0;
        memset(&lazy, 0, sizeof lazy); t[i].f(p, &lazy);
        if (faults != 1 || memcmp(&good, &lazy, sizeof good) || memcmp(gm, p, 8192)) { printf("     %s: faults=%d regs/mem differ=%d\n", t[i].n, faults, !!memcmp(&good, &lazy, sizeof good)); sub++; }
    }
}

/* ---- the handler moves execution on by editing the context (ART implicit null checks) */
#ifdef __thumb__
#define WIDE ".w"
#else
#define WIDE ""
#endif
static void skip(int s, siginfo_t *si, void *u) { ucontext_t *uc = u; (void)s; (void)si; uc->uc_mcontext.arm_pc += 4; uc->uc_mcontext.arm_r0 = 1234; faults++; }
static void t_ctx_edit(void) {
    struct sigaction sa = { 0 }; sa.sa_sigaction = skip; sa.sa_flags = SA_SIGINFO; sigaction(SIGSEGV, &sa, 0);
    for (int i = 0; i < 3000; i++) {
        register uint32_t r0 __asm__("r0") = 7;
        uint32_t fl;
        __asm__ volatile("cmp %[i], #100\n\tldr" WIDE " r0, [%[z]]\n\tite ge\n\tmovge %[f], #1\n\tmovlt %[f], #2" : "+r"(r0), [f] "=&r"(fl) : [i] "r"(i), [z] "r"(0) : "cc");
        CHECK(r0 == 1234); CHECK(fl == (i >= 100 ? 1u : 2u));
    }
    CHECK(faults == 3000);
}

/* ---- code generators */
static void t_wx_toggle(void) {                  /* V8 style: RW, write, RX */
    uint32_t *c = mmap(0, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    for (unsigned i = 0; i < 3000; i++) {
        mprotect(c, 4096, PROT_READ | PROT_WRITE); c[0] = movw(i); c[1] = BX_LR;
        mprotect(c, 4096, PROT_READ | PROT_EXEC);                   /* deliberately no cacheflush */
        CHECK(((fn)c)() == i);
    }
}
static void t_dual_map(void) {                   /* ART JIT cache: write through one view, execute through another */
    int fd = syscall(__NR_memfd_create, "jit", 0); CHECK(fd >= 0); CHECK(!ftruncate(fd, 4096));
    uint32_t *w = mmap(0, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0), *x = mmap(0, 4096, PROT_READ | PROT_EXEC, MAP_SHARED, fd, 0);
    for (unsigned i = 0; i < 3000; i++) { w[0] = movw(i); w[1] = BX_LR; flush(x, 8); CHECK(((fn)x)() == i); }
}
static void t_kernel_write(void) {               /* read() into a page that code was translated from */
    uint32_t *c = mmap(0, 4096, 7, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0); int p[2]; CHECK(!pipe(p));
    c[0] = movw(0); c[1] = BX_LR; flush(c, 8);
    for (unsigned i = 1; i < 500; i++) {
        uint32_t w = movw(i); CHECK(write(p[1], &w, 4) == 4);
        CHECK(((fn)c)() == i - 1);
        CHECK(read(p[0], c, 4) == 4); flush(c, 4);
        CHECK(((fn)c)() == i);
    }
}
static void t_mremap(void) {
    uint32_t *a = mmap(0, 4096, 7, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0), *b = mmap(0, 4096, 7, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    for (unsigned i = 0; i < 300; i++) {
        a[0] = movw(i); a[1] = BX_LR; flush(a, 8); b[0] = movw(i + 5000); b[1] = BX_LR; flush(b, 8);
        CHECK(((fn)a)() == i); CHECK(((fn)b)() == i + 5000);
        CHECK(mremap(b, 4096, 4096, MREMAP_MAYMOVE | MREMAP_FIXED, a) == a);     /* other code lands on a's address */
        CHECK(((fn)a)() == i + 5000);
        CHECK(mmap(b, 4096, 7, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0) == b);
    }
}

/* ---- enough retranslation in several threads to fill the block table / cache */
static void *churn(void *arg) {
    uint32_t *c = mmap(0, 4096, 7, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0); unsigned base = (uintptr_t)arg * 1000, n = 0;
    for (unsigned i = 0; i < 90000; i++) { c[0] = movw((base + i) & 0xffff); c[1] = BX_LR; flush(c, 8); if (((fn)c)() != ((base + i) & 0xffff)) n++; }
    return (void *)(uintptr_t)n;
}
static void t_cache_full(void) {
    pthread_t th[4]; void *r;
    for (int i = 0; i < 4; i++) pthread_create(&th[i], 0, churn, (void *)(uintptr_t)i);
    for (int i = 0; i < 4; i++) { pthread_join(th[i], &r); CHECK(!r); }
}

static long rss_kb(void) { FILE *f = fopen("/proc/self/statm", "r"); long a = 0, b = 0; if (f) { if (fscanf(f, "%ld %ld", &a, &b) != 2) b = 0; fclose(f); } return b * 4; }
static void *tiny(void *a) { return a; }
static void t_thread_churn(void) {
    pthread_t th[8]; long start = 0;
    for (int i = 0; i < 500; i++) { for (int k = 0; k < 8; k++) CHECK(!pthread_create(&th[k], 0, tiny, 0)); for (int k = 0; k < 8; k++) pthread_join(th[k], 0); if (i == 50) start = rss_kb(); }
    long grew = rss_kb() - start; printf("     rss growth over 3600 threads: %ld KB\n", grew);     /* informational: compare with AEMU_JIT=0 */
}

/* ---- timer signals landing in integer, IT, VFP and NEON code, with a handler that uses VFP itself */
static volatile int ticks; static volatile double sink = 1.0;
static void tick(int s) { (void)s; ticks++; for (int i = 0; i < 20; i++) sink = sink * 1.0000001 + 1e-9; }
static __attribute__((noinline)) uint64_t work(int n) {
    uint32_t x = 1; uint64_t h = 0; float f = 1.0f; uint32_t q[4] = { 1, 2, 3, 4 };
    for (int i = 0; i < n; i++) {
        x = x * 1664525u + 1013904223u;
        if (x & 0x100) h += x; else h ^= (uint64_t)x << 13;
        f = f * 0.5f + (float)(x >> 24); if (f > 100.0f) h++;
        __asm__ volatile("vld1.32 {q0}, [%0]\n\tvadd.i32 q0, q0, q0\n\tvdup.32 q1, %1\n\tveor q0, q0, q1\n\tvst1.32 {q0}, [%0]" :: "r"(q), "r"(x) : "q0", "q1", "memory");
    }
    return h + q[0] + q[3] + (uint64_t)f;
}
static void t_signal_storm(void) {
    uint64_t want = work(400000);
    signal(SIGALRM, tick);
    struct itimerval it = { { 0, 300 }, { 0, 300 } }; setitimer(ITIMER_REAL, &it, 0);
    for (int i = 0; i < 25; i++) CHECK(work(400000) == want);
    memset(&it, 0, sizeof it); setitimer(ITIMER_REAL, &it, 0);
    CHECK(ticks > 20);
}

static sigjmp_buf jb;
static void jump(int s) { (void)s; siglongjmp(jb, 1); }
static void t_longjmp(void) {
    signal(SIGSEGV, jump); signal(SIGILL, jump); signal(SIGTRAP, jump); signal(SIGBUS, jump);
    static volatile int n; static uint32_t m[2];
    for (int i = 0; i < 1500; i++) {
        if (!sigsetjmp(jb, 1)) {
            switch (i % 4) {
            case 0: *(volatile int *)4 = 0; break;
            case 1: __asm__ volatile("udf #0"); break;
            case 2: __asm__ volatile("bkpt #0"); break;
            case 3: { uint32_t v; __asm__ volatile("ldrex %0, [%1]" : "=r"(v) : "r"((char *)m + 1)); } break;
            }
            CHECK(!"no signal");
        } else n++;
    }
    CHECK(n == 1500);
}

int main(int argc, char **argv) {
    only = argc > 1 ? argv[1] : 0;
    run("lazy faults are restartable", t_lazy);
    run("handler edits the context", t_ctx_edit);
    run("W^X toggling JIT", t_wx_toggle);
    run("dual-mapped JIT", t_dual_map);
    run("read() into translated code", t_kernel_write);
    run("mremap over translated code", t_mremap);
    run("retranslation storm in 4 threads", t_cache_full);
    run("thread churn", t_thread_churn);
    run("signal storm over flags/VFP/NEON", t_signal_storm);
    run("SEGV/ILL/TRAP/BUS with longjmp", t_longjmp);
    printf("gaps: %d failed\n", bad);
    return bad != 0;
}
