/* Differential test runner: reads vectors made by gen.py (oracle = Unicorn), runs them through the JIT. */
#define _GNU_SOURCE
#include "a32jit.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <signal.h>
#include <ucontext.h>
#include <unistd.h>
static Jit *g_j; static uint32_t g_vec;
static void on_segv(int sig, siginfo_t *si, void *uc_) {
    ucontext_t *uc = uc_; A32FaultInfo fi; (void)sig;
    int in = g_j ? a32jit_fault_info(g_j, (void *)uc->uc_mcontext.pc, &fi) : 0;
    fprintf(stderr, "SEGV in vector #%u: addr=%p host_pc=%llx %s guest_pc=%08x thumb=%d it=%02x\n", g_vec, si->si_addr, (unsigned long long)uc->uc_mcontext.pc, in ? "(generated code)" : "(translator/other)", in ? fi.pc : 0, in ? fi.thumb : 0, in ? fi.itstate : 0);
    _exit(3);
}
#define CODE_BASE 0x10000000u
#define DATA_BASE 0x20000000u
#define WIN_OFF 0x800u
#define WIN 256
typedef struct {
    uint32_t isa, nbytes;
    uint8_t code[64];
    uint32_t r_in[16], nzcv_in;
    uint8_t mem_in[WIN];
    uint32_t r_out[16], nzcv_out;
    uint8_t mem_out[WIN];
    uint32_t flags, pad1;
    uint64_t d_in[32];
    uint32_t fpscr_in, pad2;
    uint64_t d_out[32];
    uint32_t fpscr_out, pad3;
} Rec;
#define FPMASK 0xffc0009fu
int main(int argc, char **argv) {
    if (argc < 2) return 2;
    FILE *f = fopen(argv[1], "rb"); if (!f) { perror("open"); return 2; }
    uint32_t n; if (fread(&n, 4, 1, f) != 1) return 2;
    int verbose = argc > 2 ? atoi(argv[2]) : 3;
    void *c = mmap((void *)(uintptr_t)CODE_BASE, 0x10000, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
    void *d = mmap((void *)(uintptr_t)DATA_BASE, 0x10000, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
    if (c == MAP_FAILED || d == MAP_FAILED) { perror("mmap"); return 2; }
    Jit *j = a32jit_new(16u << 20); g_j = j;
    { struct sigaction sa; memset(&sa, 0, sizeof sa); sa.sa_sigaction = on_segv; sa.sa_flags = SA_SIGINFO; sigaction(SIGSEGV, &sa, NULL); sigaction(SIGBUS, &sa, NULL); }
    int pass = 0, fail = 0, unsup = 0, shown = 0;
    Rec *r = malloc(sizeof *r);
    for (uint32_t i = 0; i < n; i++) {
        if (fread(r, sizeof *r, 1, f) != 1) { fprintf(stderr, "short file\n"); return 2; }
        g_vec = i;
        if (r->nbytes > sizeof r->code) { fprintf(stderr, "bad vector #%u: nbytes=%u\n", i, r->nbytes); return 2; }
        if (getenv("HTRACE")) { fprintf(stderr, "#%u\n", i); fflush(stderr); }
        a32jit_flush(j);
        memset((void *)(uintptr_t)CODE_BASE, 0, 0x1000);
        memcpy((void *)(uintptr_t)CODE_BASE, r->code, r->nbytes);
        if (r->isa) *(uint16_t *)(uintptr_t)(CODE_BASE + r->nbytes) = 0xdf00; else *(uint32_t *)(uintptr_t)(CODE_BASE + r->nbytes) = 0xef000000u;
        memset((void *)(uintptr_t)DATA_BASE, 0xA5, 0x1000);
        memcpy((void *)(uintptr_t)(DATA_BASE + WIN_OFF), r->mem_in, WIN);
        A32State s; memset(&s, 0, sizeof s);
        memcpy(s.r, r->r_in, 15 * 4);
        if (r->flags & 1) { memcpy(s.d, r->d_in, sizeof s.d); a32_set_fpscr(&s, r->fpscr_in); }
        s.r[15] = CODE_BASE; s.thumb = r->isa; s.nzcv = r->nzcv_in & 0xf0000000u; s.q = (r->nzcv_in >> 27) & 1; s.ge = (r->nzcv_in >> 16) & 15;
        int why = a32jit_run(j, &s);
        int ok = 1; char msg[512]; msg[0] = 0;
        if (why == A32_EXIT_UNSUPPORTED) { unsup++; if (verbose >= 3 && unsup <= 40) { printf("UNSUP #%u isa=%u code=", i, r->isa); for (uint32_t k = 0; k < r->nbytes; k += 4) printf("%08x ", *(uint32_t *)(r->code + k)); printf(" at %08x\n", s.r[15]); } continue; }
        uint32_t endpc = CODE_BASE + r->nbytes + (r->isa ? 2 : 4);
        if (why != A32_EXIT_SVC || s.r[15] != endpc) { ok = 0; snprintf(msg, sizeof msg, "exit=%d pc=%08x want svc pc=%08x", why, s.r[15], endpc); }
        else {
            for (int k = 0; k < 15 && ok; k++) if (s.r[k] != r->r_out[k]) { ok = 0; snprintf(msg, sizeof msg, "r%d got %08x want %08x", k, s.r[k], r->r_out[k]); }
            uint32_t gotf = (s.nzcv & 0xf0000000u) | (s.q ? 0x08000000u : 0) | ((s.ge & 15) << 16);
            if (ok && gotf != (r->nzcv_out & 0xf80f0000u)) { ok = 0; snprintf(msg, sizeof msg, "flags(NZCVQ+GE) got %08x want %08x", gotf, r->nzcv_out & 0xf80f0000u); }
            if (ok && memcmp((void *)(uintptr_t)(DATA_BASE + WIN_OFF), r->mem_out, WIN)) { ok = 0; snprintf(msg, sizeof msg, "memory differs"); }
            if (ok && (r->flags & 1)) {
                for (int k = 0; k < 32 && ok; k++) if (s.d[k] != r->d_out[k]) { ok = 0; snprintf(msg, sizeof msg, "d%d got %016llx want %016llx", k, (unsigned long long)s.d[k], (unsigned long long)r->d_out[k]); }
                uint32_t fm = (r->flags & 2) ? (FPMASK & ~0x9fu) : FPMASK;
                if (r->flags & 4) fm &= ~0x10u;                          /* ignore IXC only */
                uint32_t gf = a32_get_fpscr(&s) & fm;
                if (ok && gf != (r->fpscr_out & fm)) { ok = 0; snprintf(msg, sizeof msg, "fpscr got %08x want %08x", gf, r->fpscr_out & fm); }
            }
        }
        if (ok) pass++; else {
            fail++;
            if (shown < verbose) {
                shown++;
                printf("FAIL #%u isa=%u code=", i, r->isa);
                for (uint32_t k = 0; k < r->nbytes; k += 4) printf("%08x ", *(uint32_t *)(r->code + k));
                printf("\n   %s\n   in:", msg);
                for (int k = 0; k < 15; k++) printf(" r%d=%08x", k, r->r_in[k]);
                printf(" nzcv=%x\n", r->nzcv_in >> 28);
            }
        }
    }
    A32Stats st; a32jit_stats(j, &st);
    printf("pass=%d fail=%d unsupported=%d (blocks=%llu)\n", pass, fail, unsup, (unsigned long long)st.blocks);
    return fail != 0;
}
