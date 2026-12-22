/* Threads sharing one translation cache: code patched, unmapped and forked while others run it. Every line must say ok.
 * arm-linux-gnueabihf-gcc -O2 -march=armv7-a -mfpu=neon [-marm] -static tests/smp.c -lpthread */
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/time.h>
#include <sys/wait.h>
#include <unistd.h>
typedef unsigned (*fn)(void);
static int stop, bad;
static uint32_t *shared;                      /* movw r0,#v ; bx lr -- v only ever grows */
static void emit(uint32_t *c, unsigned v) { c[0] = 0xe3000000 | (v & 0xfff) | ((v & 0xf000) << 4); c[1] = 0xe12fff1e; __builtin___clear_cache((char *)c, (char *)c + 8); }
static void *reader(void *p) {
    unsigned last = 0, v;
    while (!__atomic_load_n(&stop, __ATOMIC_RELAXED)) { v = ((fn)shared)(); if (v < last) bad++; last = v; }
    return (void *)(uintptr_t)last;
}
static void *private_smc(void *p) {           /* its own page, rewritten: every call must give the new value */
    uint32_t *c = mmap(0, 4096, 7, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    for (unsigned i = 0; i < 1500; i++) { emit(c, i); if (((fn)c)() != i) bad++; }
    return 0;
}
static void *mapper(void *p) {                /* fresh executable mappings, often at a just freed address */
    for (unsigned i = 0; i < 1500; i++) {
        uint32_t *c = mmap(0, 8192, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        c[0] = 0xe3000000 | (i & 0xfff); c[1] = 0xe12fff1e;
        mprotect(c, 8192, PROT_READ | PROT_EXEC);
        if (((fn)c)() != (i & 0xfff)) bad++;
        munmap(c, 8192);
    }
    return 0;
}
static __thread sigjmp_buf jb;
static void on_segv(int s) { siglongjmp(jb, 1); }
static volatile int faults;
static void *faulter(void *p) {
    for (int i = 0; i < 2000; i++) if (!sigsetjmp(jb, 1)) *(volatile int *)16 = i; else __atomic_add_fetch(&faults, 1, __ATOMIC_RELAXED);
    return 0;
}
int main(void) {
    signal(SIGSEGV, on_segv);
    shared = mmap(0, 4096, 7, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0); emit(shared, 1);
    pthread_t r[4], w[4];
    for (int i = 0; i < 4; i++) pthread_create(&r[i], 0, reader, 0);
    pthread_create(&w[0], 0, private_smc, 0); pthread_create(&w[1], 0, private_smc, 0);
    pthread_create(&w[2], 0, mapper, 0); pthread_create(&w[3], 0, faulter, 0);
    int forks_ok = 1;
    for (unsigned v = 2; v < 600; v++) {
        emit(shared, v);
        if (!(v % 40)) { pid_t k = fork(); if (!k) _exit(((fn)shared)() == v ? 0 : 1); int st; waitpid(k, &st, 0); forks_ok &= WIFEXITED(st) && !WEXITSTATUS(st); }
        usleep(500);
    }
    for (int i = 0; i < 4; i++) pthread_join(w[i], 0);
    usleep(20000); __atomic_store_n(&stop, 1, __ATOMIC_RELAXED);
    int seen = 1; for (int i = 0; i < 4; i++) { void *x; pthread_join(r[i], &x); seen &= (uintptr_t)x == 599; }
    printf("%s no stale or wrong results (%d)\n%s all threads see the last patch\n%s fork while others translate\n%s faults in threads (%d)\n",
           bad ? "FAIL" : "ok  ", bad, seen ? "ok  " : "FAIL", forks_ok ? "ok  " : "FAIL", faults == 2000 ? "ok  " : "FAIL", faults);
    return bad || !seen || !forks_ok || faults != 2000;
}
