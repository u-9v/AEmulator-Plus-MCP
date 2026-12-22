/* Hand-written cases the random generators cannot reach: speculative fetch, cross-block invalidation, mid-IT resume. */
#define _GNU_SOURCE
#include "../a32jit.h"
#include <stdio.h>
#include <string.h>
#include <signal.h>
#include <setjmp.h>
#include <unistd.h>
#include <sys/mman.h>
#define CODE 0x10000000u
#define DATA 0x20000000u
static sigjmp_buf jb;
static A32State *volatile irq_target;
static void on_alarm(int s) { (void)s; if (irq_target) irq_target->irq = 1; }
static void on_segv(int s) { (void)s; siglongjmp(jb, 1); }
static int fails;
#define CHECK(name, c) do { int ok_ = (c); printf("%s %s\n", ok_ ? "ok  " : "FAIL", name); fails += !ok_; } while (0)
static void put16(uint32_t a, const uint16_t *h, int n) { memcpy((void *)(uintptr_t)a, h, n * 2); }
static void put32(uint32_t a, const uint32_t *w, int n) { memcpy((void *)(uintptr_t)a, w, n * 4); }
static int run(Jit *j, A32State *s) { if (sigsetjmp(jb, 1)) return -1; return a32jit_run(j, s); }
static A32State st(uint32_t pc, int thumb) { A32State s; memset(&s, 0, sizeof s); s.r[15] = pc; s.thumb = thumb; return s; }
int main(void) {
    /* 2 pages of code, then an unmapped hole */
    mmap((void *)(uintptr_t)CODE, 0x2000, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
    mmap((void *)(uintptr_t)DATA, 0x1000, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
    signal(SIGSEGV, on_segv); signal(SIGBUS, on_segv);
    Jit *j = a32jit_new(4u << 20);
    {   /* never-taken branch to an unmapped address must not make the translator read it */
        uint16_t c[] = { 0x2000, 0x2800, 0xd17f, 0xdf00 };                 /* movs r0,#0; cmp r0,#0; bne far; svc */
        put16(CODE + 0x1f00, c, 4); A32State s = st(CODE + 0x1f00, 1);
        CHECK("untaken branch to unmapped page", run(j, &s) == A32_EXIT_SVC);
    }
    {   /* UDF as the last mapped instruction (ARM): nothing after it may be fetched */
        a32jit_flush(j);
        uint32_t c[] = { 0xe3500000, 0xe7f000f0 };                         /* cmp r0,#0; udf #0 */
        put32(CODE + 0x1ff8, c, 2); A32State s = st(CODE + 0x1ff8, 0);
        int why = run(j, &s);
        CHECK("ARM udf at end of mapping", why == A32_EXIT_UNDEF || why == A32_EXIT_UNSUPPORTED);
    }
    {   /* predecessor dropped flags because of its successor; the successor is then patched before it was ever translated */
        a32jit_flush(j);
        uint16_t a[] = { 0x2800, 0xb1e9, 0x2a01, 0xdf00 };                 /* cmp r0,#0; cbz r1,+0x40; cmp r2,#1; svc */
        uint16_t b1[] = { 0x2a01, 0xdf00 };                                /* cmp r2,#1; svc        (overwrites all flags) */
        uint16_t b2[] = { 0xbf00, 0xdf00 };                                /* nop; svc              (keeps flags) */
        put16(CODE, a, 4); put16(CODE + 0x40, b1, 2);
        A32State s = st(CODE, 1); s.r[1] = 1; run(j, &s);                   /* cbz not taken: successor never translated */
        put16(CODE + 0x40, b2, 2); a32jit_invalidate(j, CODE + 0x40, CODE + 0x44);
        s = st(CODE, 1); run(j, &s);                                       /* r0 = r1 = 0: taken, flags come from cmp r0 */
        CHECK("invalidating a peeked successor drops the predecessor", (s.nzcv >> 28) == 6);
    }
    {   /* RRX in a load/store offset reads C */
        a32jit_flush(j);
        uint32_t c[] = { 0xe1500000,          /* cmp r0,r0           -> C=1 */
                         0xe7912062,          /* ldr r2,[r1,r2,rrx]  */
                         0xe1500000, 0xef000000 };
        put32(CODE, c, 4); *(uint32_t *)(uintptr_t)DATA = 0x1234;
        A32State s = st(CODE, 0); s.r[1] = DATA - 0x80000000u; s.r[2] = 0;
        int why = run(j, &s);
        CHECK("ldr [rn, rm, rrx] sees carry", why == A32_EXIT_SVC && s.r[2] == 0x1234);
    }
    {   /* resume in the middle of an IT block (signal return, context switch from the interpreter) */
        a32jit_flush(j);
        uint16_t c[] = { 0xbf0c, 0x2011, 0x2122, 0xdf00 };                 /* ite eq; moveq r0,#0x11; movne r1,#0x22; svc */
        put16(CODE, c, 4);
        A32State s = st(CODE + 4, 1); s.nzcv = 0x40000000; s.itstate = 0x18; /* at the "ne" instruction, Z=1 */
        int why = run(j, &s);
        CHECK("resume mid-IT honours ITSTATE", why == A32_EXIT_SVC && s.r[1] == 0 && s.itstate == 0);
    }
    {   /* SVC inside an IT block that is not the last slot: the rest of the block is still conditional afterwards */
        a32jit_flush(j);
        uint16_t c[] = { 0xbf04, 0xdf00, 0x2122, 0xdf01 };                 /* itt eq; svceq 0; moveq r1,#0x22; svc 1 */
        put16(CODE, c, 4);
        A32State s = st(CODE, 1); s.nzcv = 0x40000000;
        int why = run(j, &s);
        int mid = why == A32_EXIT_SVC && s.exit_info == 0 && s.itstate == 0x08;
        s.nzcv = 0;                                                        /* "kernel" returns with other flags */
        why = run(j, &s);
        CHECK("SVC mid-IT exports and resumes ITSTATE", mid && why == A32_EXIT_SVC && s.r[1] == 0);
    }
    {   /* an asynchronous interrupt must get out of every kind of loop (a hang here is the failure) */
        static const struct { const char *name; uint16_t code[8]; int n; } L[] = {
            { "irq leaves a self loop",              { 0x3001, 0xe7fd }, 2 },                  /* adds r0,#1; b .-2 */
            { "irq leaves a two-block loop",         { 0x3001, 0xe000, 0xbf00, 0xe7fb }, 4 },  /* adds; b +2; nop; b back */
            { "irq leaves a conditional-branch loop",{ 0x3001, 0x2800, 0xd1fc, 0xe7fb }, 4 },  /* adds; cmp r0,#0; bne; b */
            { "irq leaves an indirect-branch loop",  { 0x4708 }, 1 },                          /* bx r1 (r1 = itself) */
        };
        signal(SIGALRM, on_alarm);
        for (int i = 0; i < 4; i++) {
            a32jit_flush(j); put16(CODE, L[i].code, L[i].n);
            A32State s = st(CODE, 1); s.r[1] = CODE | 1;
            irq_target = &s; ualarm(100000, 0);
            CHECK(L[i].name, run(j, &s) == A32_EXIT_IRQ && s.r[15] >= CODE && s.r[15] < CODE + 16);
            irq_target = 0;
        }
        A32State s = st(CODE, 1); s.irq = 1; s.r[1] = CODE | 1; s.r[0] = 7;
        CHECK("pending irq runs nothing", a32jit_run(j, &s) == A32_EXIT_IRQ && s.r[0] == 7 && s.r[15] == CODE);
    }
    {   /* Thumb TLS read and STRD with the same register twice (both found by running real programs) */
        a32jit_flush(j);
        uint16_t c[] = { 0xee1d, 0x0f70, 0xe9c1, 0x0000, 0xdf00 };        /* mrc p15,0,r0,c13,c0,3; strd r0,r0,[r1]; svc */
        put16(CODE, c, 5);
        A32State s = st(CODE, 1); s.tpidruro = 0xcafe1234; s.r[1] = DATA + 64;
        int why = run(j, &s);
        CHECK("Thumb MRC TLS + STRD rt==rt2", why == A32_EXIT_SVC && ((uint32_t *)(uintptr_t)(DATA + 64))[0] == 0xcafe1234 && ((uint32_t *)(uintptr_t)(DATA + 64))[1] == 0xcafe1234);
    }
    {   /* BX pc: continue in ARM state at the next word */
        a32jit_flush(j);
        uint16_t c[] = { 0x4778, 0xe7fd };                                 /* bx pc; b . (never executed) */
        uint32_t a[] = { 0xe3a00007, 0xef000000 };                         /* mov r0,#7; svc */
        put16(CODE, c, 2); put32(CODE + 4, a, 2);
        A32State s = st(CODE, 1);
        int why = run(j, &s);
        CHECK("Thumb bx pc switches to ARM", why == A32_EXIT_SVC && s.r[0] == 7 && !s.thumb);
    }
    printf("edge tests: %d failed\n", fails);
    return fails != 0;
}
