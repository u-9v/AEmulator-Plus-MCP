/* Fault precision test: SIGSEGV inside Thumb IT blocks and ARM code must report the exact guest pc / ITSTATE and live registers. */
#define _GNU_SOURCE
#include "a32jit.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <signal.h>
#include <ucontext.h>
#include <sys/mman.h>
#include <setjmp.h>
static sigjmp_buf jb;
#define CODE 0x10000000u
static Jit *J; static A32FaultInfo got; static uint64_t regs_at[15]; static int fired;
static void on_segv(int sig, siginfo_t *si, void *uc_) {
    ucontext_t *uc = uc_; (void)sig; (void)si;
    fired = 1;
    a32jit_fault_info(J, (void *)uc->uc_mcontext.pc, &got);
    for (int i = 0; i < 15; i++) regs_at[i] = uc->uc_mcontext.regs[i];
    siglongjmp(jb, 1);
}

static int run_case(const char *name, int thumb, const uint16_t *hw, int n, uint32_t exp_pc, uint32_t exp_it, uint32_t r0, uint32_t r1, uint32_t nzcv) {
    a32jit_flush(J);
    memset((void *)(uintptr_t)CODE, 0, 4096);
    memcpy((void *)(uintptr_t)CODE, hw, n * 2);
    A32State s; memset(&s, 0, sizeof s);
    s.r[0] = r0; s.r[1] = r1; s.r[2] = 0x11111111; s.r[15] = CODE; s.thumb = thumb; s.nzcv = nzcv;
    fired = 0; memset(&got, 0, sizeof got);
    if (sigsetjmp(jb, 1) == 0) a32jit_run(J, &s);
    int ok = fired && got.pc == exp_pc && got.itstate == exp_it && got.thumb == thumb;
    printf("%-34s fault=%d pc=%08x it=%02x thumb=%d  (want pc=%08x it=%02x)  r2@fault=%llx  %s\n", name, fired, got.pc, got.itstate, got.thumb, exp_pc, exp_it, (unsigned long long)regs_at[2], ok ? "OK" : "WRONG");
    return ok;
}
int main(void) {
    mmap((void *)(uintptr_t)CODE, 0x10000, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
    struct sigaction sa; memset(&sa, 0, sizeof sa); sa.sa_sigaction = on_segv; sa.sa_flags = SA_SIGINFO | SA_NODEFER; sigaction(SIGSEGV, &sa, NULL); sigaction(SIGBUS, &sa, NULL);
    J = a32jit_new(4u << 20);
    int ok = 1;
    /* movs r2,#0x55 ; ITTE EQ ; addeq r2,r2,#1 ; ldreq r0,[r1] (faults) ; ldrne r0,[r1] */
    uint16_t a[] = { 0x2255, 0xbf0a /* ITTE EQ? firstcond=0 mask=1010 */, 0x3201, 0x6808, 0x6808, 0xdf00 };
    /* movs r2,#0x55 clears Z and mask 1010 is ITET, so the faulting instruction is the NE one: ITSTATE 0x14 */
    ok &= run_case("ITTE EQ: fault in 2nd (ldreq)", 1, a, 6, CODE + 6, 0x14, 0, 0x7fff0000, 0x40000000);
    uint16_t b[] = { 0x2200 /* movs r2,#0 sets Z */, 0xbf08 /* IT EQ */, 0x6808, 0xdf00 };
    ok &= run_case("IT EQ: fault in the only insn", 1, b, 4, CODE + 4, 0x08, 0, 0x7fff0000, 0x40000000);
    uint16_t c[] = { 0xbf04 /* ITT EQ */, 0x3201, 0x6808, 0xdf00 };
    ok &= run_case("ITT EQ: fault in 2nd", 1, c, 4, CODE + 4, 0x08, 0, 0x7fff0000, 0x40000000);
    uint16_t d[] = { 0x6808, 0xdf00 };
    ok &= run_case("no IT: plain ldr faults", 1, d, 2, CODE + 0, 0x00, 0, 0x7fff0000, 0);
    uint32_t arm[] = { 0xe3a02055, 0xe5910000, 0xef000000 };
    a32jit_flush(J); memcpy((void *)(uintptr_t)CODE, arm, sizeof arm);
    A32State s; memset(&s, 0, sizeof s); s.r[1] = 0x7fff0000; s.r[15] = CODE; fired = 0;
    if (sigsetjmp(jb, 1) == 0) a32jit_run(J, &s);
    printf("%-34s fault=%d pc=%08x thumb=%d r2@fault=%llx %s\n", "ARM: ldr r0,[r1] after movs", fired, got.pc, got.thumb, (unsigned long long)regs_at[2], (fired && got.pc == CODE + 4 && regs_at[2] == 0x55) ? "OK" : "WRONG");
    ok &= fired && got.pc == CODE + 4 && regs_at[2] == 0x55;
    printf(ok ? "ALL OK\n" : "SOME WRONG\n");
    return !ok;
}
