/* Minimal user-mode runner: loads a static ARM32 ELF and runs it through the JIT, forwarding a few EABI syscalls. */
#define _GNU_SOURCE
#include "a32jit.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <time.h>
#include <elf.h>
#include <sys/mman.h>
#define HEAP_BASE 0x20000000u
#define HEAP_SIZE (96u << 20)
#define MMAP_BASE 0x40000000u
#define STACK_TOP 0x7ff00000u
#define STACK_SIZE (8u << 20)
static uint32_t brk_cur, mmap_cur = MMAP_BASE;
static int trace; static A32State *g_state; static int g_prof;
static void print_prof(void) { if (!g_prof || !g_state) return; fprintf(stderr, "PROF guest=%llu host=%llu ratio=%.3f blocks=%llu avg_blk_guest=%.2f\n", (unsigned long long)g_state->prof[1], (unsigned long long)g_state->prof[0], g_state->prof[1] ? (double)g_state->prof[0] / g_state->prof[1] : 0.0, (unsigned long long)g_state->prof[2], g_state->prof[2] ? (double)g_state->prof[1] / g_state->prof[2] : 0.0); }

static int sc(A32State *s, Jit *j) {
    uint32_t n = s->r[7], a0 = s->r[0], a1 = s->r[1], a2 = s->r[2];
    switch (n) {
    case 1: case 248: fflush(stdout); print_prof(); _exit(a0 & 0xff);
    case 4: return (int)write(a0, (void *)(uintptr_t)a1, a2);
    case 146: {                                   /* writev */
        int tot = 0; const uint32_t *iov = (const uint32_t *)(uintptr_t)a1;
        for (uint32_t i = 0; i < a2; i++) { int r = (int)write(a0, (void *)(uintptr_t)iov[2 * i], iov[2 * i + 1]); if (r < 0) return r; tot += r; }
        return tot;
    }
    case 45: if (a0 >= HEAP_BASE && a0 < HEAP_BASE + HEAP_SIZE) brk_cur = a0; return (int)brk_cur;
    case 192: {                                   /* mmap2: anonymous only */
        uint32_t len = (a1 + 0xfff) & ~0xfffu; uint32_t at = mmap_cur; mmap_cur += len;
        void *p = mmap((void *)(uintptr_t)at, len, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
        return p == MAP_FAILED ? -12 : (int)at;
    }
    case 91: case 125: return 0;
    case 20: case 224: return getpid();
    case 263: { struct timespec ts; clock_gettime(a0, &ts); ((uint32_t *)(uintptr_t)a1)[0] = ts.tv_sec; ((uint32_t *)(uintptr_t)a1)[1] = ts.tv_nsec; return 0; }
    case 0xf0005: s->tpidruro = a0; return 0;
    case 0xf0002: a32jit_invalidate(j, a0, a1); return 0;
    }
    fprintf(stderr, "jrun: unhandled syscall %u\n", n);
    return -38;
}

int main(int argc, char **argv) {
    if (argc < 2) return 2;
    trace = getenv("JRUN_TRACE") != NULL;
    FILE *f = fopen(argv[1], "rb"); if (!f) { perror(argv[1]); return 2; }
    fseek(f, 0, SEEK_END); long sz = ftell(f); fseek(f, 0, SEEK_SET);
    uint8_t *img = malloc(sz); if (fread(img, 1, sz, f) != (size_t)sz) return 2; fclose(f);
    Elf32_Ehdr *eh = (Elf32_Ehdr *)img; Elf32_Phdr *ph = (Elf32_Phdr *)(img + eh->e_phoff);
    uint32_t lo = ~0u, hi = 0;
    for (int i = 0; i < eh->e_phnum; i++) if (ph[i].p_type == PT_LOAD) { if (ph[i].p_vaddr < lo) lo = ph[i].p_vaddr; if (ph[i].p_vaddr + ph[i].p_memsz > hi) hi = ph[i].p_vaddr + ph[i].p_memsz; }
    lo &= ~0xfffu; hi = (hi + 0xfff) & ~0xfffu;
    if (mmap((void *)(uintptr_t)lo, hi - lo, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0) == MAP_FAILED) { perror("map image"); return 2; }
    for (int i = 0; i < eh->e_phnum; i++) if (ph[i].p_type == PT_LOAD) memcpy((void *)(uintptr_t)ph[i].p_vaddr, img + ph[i].p_offset, ph[i].p_filesz);
    if (mmap((void *)(uintptr_t)HEAP_BASE, HEAP_SIZE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0) == MAP_FAILED) { perror("heap"); return 2; }
    brk_cur = HEAP_BASE;
    if (mmap((void *)(uintptr_t)(STACK_TOP - STACK_SIZE), STACK_SIZE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0) == MAP_FAILED) { perror("stack"); return 2; }
    uint32_t sp = STACK_TOP - 256;
    uint32_t *st = (uint32_t *)(uintptr_t)sp;
    memcpy((char *)(uintptr_t)(sp + 128), "prog", 5);
    st[0] = 1; st[1] = sp + 128; st[2] = 0; st[3] = 0; st[4] = 6; st[5] = 4096; st[6] = 0; st[7] = 0;   /* argc argv NULL envp NULL auxv(AT_PAGESZ) AT_NULL */
    Jit *j = a32jit_new(64u << 20);
    g_prof = getenv("JRUN_PROF") != NULL; if (g_prof) a32jit_set_profile(j, 1);
    A32State s; memset(&s, 0, sizeof s); g_state = &s;
    s.r[13] = sp; s.r[15] = eh->e_entry & ~1u; s.thumb = eh->e_entry & 1;
    for (;;) {
        int why = a32jit_run(j, &s);
        if (why == A32_EXIT_SVC) {
            if (trace) fprintf(stderr, "svc r7=%u r0=%x\n", s.r[7], s.r[0]);
            s.r[0] = (uint32_t)sc(&s, j);
            continue;
        }
        fflush(stdout);
        fprintf(stderr, "jrun: stopped reason=%d info=%08x pc=%08x thumb=%u\n", why, s.exit_info, s.r[15], s.thumb);
        return 99;
    }
}
