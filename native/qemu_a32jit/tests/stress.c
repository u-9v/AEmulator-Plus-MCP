/* Guest-side integration test for a translator: everything must print "ok". */
#define _GNU_SOURCE
#include <sys/prctl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <signal.h>
#include <setjmp.h>
#include <unistd.h>
#include <pthread.h>
#include <sys/mman.h>
#include <sys/wait.h>
#include <sys/time.h>
#include <sys/auxv.h>
#include <math.h>
#include <ucontext.h>
static int fails;
#define CHECK(n, c) do { int k_ = !!(c); printf("%s %s\n", k_ ? "ok  " : "FAIL", n); fflush(stdout); fails += !k_; } while (0)

static volatile sig_atomic_t ticks;
static void on_tick(int s) { (void)s; ticks++; }

static uint32_t counter, excl;
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static __thread int tls_val;
static void *worker(void *p) {
    tls_val = (int)(intptr_t)p;
    for (int i = 0; i < 20000; i++) { pthread_mutex_lock(&mu); counter++; pthread_mutex_unlock(&mu); __atomic_add_fetch(&excl, 1, __ATOMIC_SEQ_CST); }
    return (void *)(intptr_t)(tls_val == (int)(intptr_t)p);
}

static sigjmp_buf jb;
static volatile uint32_t seen_addr, seen_code, seen_pc;
static void on_segv(int s, siginfo_t *si, void *u) {
    (void)s; seen_addr = (uint32_t)(uintptr_t)si->si_addr; seen_code = si->si_code; seen_pc = ((ucontext_t *)u)->uc_mcontext.arm_pc;
    siglongjmp(jb, 1);
}
static uint32_t fix_target;
static volatile int fixed;
static void on_segv_fix(int s, siginfo_t *si, void *u) {      /* make the page accessible and return: restart the insn */
    (void)s; (void)u; (void)si; fixed++; mprotect((void *)(uintptr_t)fix_target, 4096, PROT_READ | PROT_WRITE);
}
static void on_ill(int s) { (void)s; siglongjmp(jb, 2); }

typedef int (*fn)(void);
static int call_const(uint32_t *code, int imm) {
    code[0] = 0xe3000000 | (imm & 0xfff) | ((imm & 0xf000) << 4);   /* movw r0,#imm */
    code[1] = 0xe12fff1e;                                           /* bx lr */
    __builtin___clear_cache((char *)code, (char *)code + 8);
    return ((fn)code)();
}
static volatile int spin_flag;
static void *spinner(void *p) { fn f = (fn)p; int last = 0; while (spin_flag == 0) last = f(); return (void *)(intptr_t)last; }

int main(void) {
    /* asynchronous signals into a loop that makes no system calls */
    struct itimerval it = { { 0, 5000 }, { 0, 5000 } }, off = { { 0, 0 }, { 0, 0 } };
    signal(SIGALRM, on_tick); setitimer(ITIMER_REAL, &it, 0);
    volatile uint32_t x = 0; while (ticks < 20) x++;
    setitimer(ITIMER_REAL, &off, 0);
    CHECK("async signals leave a busy loop", ticks >= 20);

    pthread_t t[6]; void *r; int tls_ok = 1;
    for (int round = 0; round < 3; round++) {
        for (int i = 0; i < 6; i++) pthread_create(&t[i], 0, worker, (void *)(intptr_t)(i + 1));
        for (int i = 0; i < 6; i++) { pthread_join(t[i], &r); tls_ok &= (int)(intptr_t)r; }
    }
    CHECK("threads: mutex, atomics, TLS", counter == 360000 && excl == 360000 && tls_ok);

    struct sigaction sa; memset(&sa, 0, sizeof sa); sa.sa_sigaction = on_segv; sa.sa_flags = SA_SIGINFO; sigaction(SIGSEGV, &sa, 0);
    if (!sigsetjmp(jb, 1)) { *(volatile int *)0x44 = 1; CHECK("write fault", 0); } else CHECK("write fault: address and code", seen_addr == 0x44 && seen_code == SEGV_MAPERR && seen_pc);
    char *ro = mmap(0, 4096, PROT_READ, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (!sigsetjmp(jb, 1)) { *(volatile char *)ro = 1; CHECK("ro fault", 0); } else CHECK("read-only page: ACCERR", seen_addr == (uint32_t)(uintptr_t)ro && seen_code == SEGV_ACCERR);
    if (!sigsetjmp(jb, 1)) { ((fn)0x100)(); CHECK("fetch fault", 0); } else CHECK("call to unmapped address", seen_addr == 0x100 && seen_pc == 0x100);
    if (!sigsetjmp(jb, 1)) { ((fn)ro)(); CHECK("nx fault", 0); } else CHECK("call into non-executable page", seen_pc == (uint32_t)(uintptr_t)ro && seen_code == SEGV_ACCERR);

    /* fault in the middle of an IT block, handler repairs and returns: the rest of the block must stay conditional */
    char *np = mmap(0, 4096, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    fix_target = (uint32_t)(uintptr_t)np; sa.sa_sigaction = on_segv_fix; sigaction(SIGSEGV, &sa, 0);
    uint32_t a = 0, b = 0;
    asm volatile(".syntax unified\n cmp %2, %2\n itte eq\n ldreq %0, [%2]\n addeq %0, %0, #7\n movne %1, #9\n" : "+r"(a), "+r"(b) : "r"(np) : "cc", "memory");
    CHECK("resume inside an IT block", fixed == 1 && a == 7 && b == 0);

    signal(SIGILL, on_ill);
    int w = sigsetjmp(jb, 1);
    if (!w) { 
#ifdef __thumb__
        asm volatile(".inst.w 0xf7f0a123");
#else
        asm volatile(".inst 0xe7f000f0");
#endif
        CHECK("udf", 0); } else CHECK("undefined instruction raises SIGILL", w == 2);

    /* kuser helpers (ARMv5-style guests) */
    int cell = 5;
    int rc = ((int (*)(int, int, int *))0xffff0fc0)(5, 6, &cell);
    int rc2 = ((int (*)(int, int, int *))0xffff0fc0)(5, 7, &cell);
    CHECK("kuser cmpxchg", rc == 0 && rc2 != 0 && cell == 6);
    ((void (*)(void))0xffff0fa0)();
    CHECK("kuser get_tls / barrier", ((uint32_t (*)(void))0xffff0fe0)() != 0);

    /* code that changes: cacheflush, remapping, and another thread looping in it */
    uint32_t *code = mmap(0, 4096, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    int ok = 1; for (int i = 0; i < 300; i++) ok &= call_const(code, i) == i;
    CHECK("self-modifying code with cacheflush", ok);
    pthread_t sp; spin_flag = 0; call_const(code, 1); pthread_create(&sp, 0, spinner, code); usleep(20000);
    call_const(code, 2); usleep(20000); spin_flag = 1; pthread_join(sp, &r);
    CHECK("another thread sees patched code", (int)(intptr_t)r == 2);
    munmap(code, 4096);
    uint32_t *c2 = mmap(code, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
    c2[0] = 0xe3a0002a; c2[1] = 0xe12fff1e; mprotect(c2, 4096, PROT_READ | PROT_EXEC);
    CHECK("remap at the same address (no cacheflush)", ((fn)c2)() == 42);

    /* Android 8+ zygote aborts system_server if this fails (stock QEMU answers EINVAL) */
    static unsigned short allow_all[4] = { 0x06, 0, 0, 0x7fff };              /* BPF_RET | BPF_K, SECCOMP_RET_ALLOW */
    struct { unsigned short len; void *filter; } prog = { 1, allow_all };
    CHECK("prctl(PR_SET_SECCOMP) succeeds", prctl(22 /*PR_SET_SECCOMP*/, 2 /*FILTER*/, &prog, 0, 0) == 0);

    pid_t pid = fork();
    if (!pid) { volatile double s = 0; for (int i = 1; i < 2000; i++) s += sqrt(i); _exit(s > 59000 && s < 60000 ? 7 : 1); }
    int st = 0; waitpid(pid, &st, 0);
    CHECK("fork: child runs", WIFEXITED(st) && WEXITSTATUS(st) == 7);

    volatile double d = 1.0; for (int i = 0; i < 1000; i++) { d = d * 1.001 + 1e-3; if (!(i % 100)) getpid(); }
    char buf[64]; snprintf(buf, sizeof buf, "%.15g", d);
    printf("fp %s hwcap %lx hwcap2 %lx\n", buf, getauxval(AT_HWCAP), getauxval(AT_HWCAP2));
    printf("stress: %d failed\n", fails);
    return fails != 0;
}
