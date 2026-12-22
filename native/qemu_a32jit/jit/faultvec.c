/* Checks fault reports against vectors produced by tests/gen_fault.py (oracle: Unicorn). */
#define _GNU_SOURCE
#include "a32jit.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <signal.h>
#include <ucontext.h>
#include <setjmp.h>
#include <sys/mman.h>
#define CODE 0x10000000u
#define DATA 0x20000000u
typedef struct { uint32_t isa, nhw; uint16_t hw[24]; uint32_t r_in[15], nzcv_in, exp_pc, exp_it, exp_r[15], exp_nzcv; } Rec;
static Jit *J; static sigjmp_buf jb; static A32FaultInfo got; static uint64_t regs_at[15]; static uint32_t pstate_at; static int fired;
static void on_fault(int sig, siginfo_t *si, void *uc_) {
    ucontext_t *uc = uc_; (void)sig; (void)si; fired = 1;
    a32jit_fault_info(J, (void *)uc->uc_mcontext.pc, &got);
    for (int i = 0; i < 15; i++) regs_at[i] = uc->uc_mcontext.regs[i];
    pstate_at = (uint32_t)uc->uc_mcontext.pstate;
    siglongjmp(jb, 1);
}
int main(int argc, char **argv) {
    FILE *f = fopen(argv[1], "rb"); uint32_t n; if (!f || fread(&n, 4, 1, f) != 1) return 2;
    mmap((void *)(uintptr_t)CODE, 0x10000, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
    mmap((void *)(uintptr_t)DATA, 0x10000, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
    struct sigaction sa; memset(&sa, 0, sizeof sa); sa.sa_sigaction = on_fault; sa.sa_flags = SA_SIGINFO | SA_NODEFER;
    sigaction(SIGSEGV, &sa, NULL); sigaction(SIGBUS, &sa, NULL);
    J = a32jit_new(4u << 20);
    int pass = 0, fail = 0, shown = 0; Rec r;
    for (uint32_t i = 0; i < n; i++) {
        if (fread(&r, sizeof r, 1, f) != 1) return 2;
        a32jit_flush(J); memset((void *)(uintptr_t)CODE, 0, 4096); memset((void *)(uintptr_t)DATA, 0x5a, 4096);
        memcpy((void *)(uintptr_t)CODE, r.hw, r.nhw * 2);
        *(uint16_t *)(uintptr_t)(CODE + r.nhw * 2) = 0xdf00;
        A32State s; memset(&s, 0, sizeof s); memcpy(s.r, r.r_in, 15 * 4); s.r[15] = CODE; s.thumb = r.isa; s.nzcv = r.nzcv_in;
        fired = 0; memset(&got, 0, sizeof got);
        if (sigsetjmp(jb, 1) == 0) a32jit_run(J, &s);
        int ok = fired && got.pc == r.exp_pc && got.itstate == r.exp_it && (pstate_at & 0xf0000000u) == (r.exp_nzcv & 0xf0000000u);
        for (int k = 0; k < 15 && ok; k++) if ((uint32_t)regs_at[k] != r.exp_r[k]) ok = 0;
        if (ok) pass++; else { fail++; if (shown++ < 6) { printf("FAIL #%u fired=%d pc=%08x it=%02x (want pc=%08x it=%02x) nzcv got %x want %x\n  code:", i, fired, got.pc, got.itstate, r.exp_pc, r.exp_it, pstate_at >> 28, r.exp_nzcv >> 28); for (uint32_t k = 0; k < r.nhw; k++) printf(" %04x", r.hw[k]); for (int k = 0; k < 15; k++) if ((uint32_t)regs_at[k] != r.exp_r[k]) printf("\n  r%d got %08x want %08x", k, (uint32_t)regs_at[k], r.exp_r[k]); printf("\n"); } }
    }
    printf("fault-precision pass=%d fail=%d\n", pass, fail);
    return fail != 0;
}
