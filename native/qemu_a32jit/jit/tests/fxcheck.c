/* Verifies flagfx.inc against the translator itself, instruction by instruction, on random encodings:
 *   - a flag NOT in `rd` must not influence registers, memory, FP state or any other flag;
 *   - a flag in `wr` but not `rd` must not be carried through from the input;
 *   - an instruction reported as non-exiting must fall through.
 * usage: fxcheck <iterations> <seed> arm|thumb|thumbit */
#define _GNU_SOURCE
#include "../a32jit.c"
#include <signal.h>
#include <setjmp.h>
#include <stdio.h>
#define CODE 0x10000000u
#define DATA 0x20000000u
#define DSZ 0x10000u
static sigjmp_buf jb;
static void on_sig(int s) { (void)s; siglongjmp(jb, 1); }
static uint64_t rs = 1;
static uint32_t rnd(void) { rs ^= rs << 13; rs ^= rs >> 7; rs ^= rs << 17; return (uint32_t)(rs >> 16); }
static uint8_t mem0[DSZ], memA[DSZ];
int main(int argc, char **argv) {
    long iters = atol(argv[1]); rs = 0x9e3779b97f4a7c15ull * (strtoull(argv[2], 0, 0) + 1);
    int thumb = argv[3][0] == 't', in_it = !strcmp(argv[3], "thumbit");
    mmap((void *)(uintptr_t)CODE, 0x2000, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
    mmap((void *)(uintptr_t)DATA, DSZ, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
    signal(SIGSEGV, on_sig); signal(SIGBUS, on_sig); signal(SIGILL, on_sig); signal(SIGTRAP, on_sig);
    for (uint32_t i = 0; i < DSZ; i++) mem0[i] = rnd();
    Jit *j = a32jit_new(4u << 20);
    long tested = 0, bad = 0; setvbuf(stdout, 0, _IOLBF, 0);
    for (long n = 0; n < iters; n++) {
        uint16_t *h = (uint16_t *)(uintptr_t)CODE; uint32_t *w = (uint32_t *)(uintptr_t)CODE;
        uint32_t insn = rnd(), len = 4, start = 0;
        FxI o; uint32_t itst = 0; char text[32];
        a32jit_flush(j); memset(h, 0, 32);
        if (thumb) {
            uint16_t h1 = insn >> 16, h2 = insn;
            if (rnd() & 1) h1 = 0xe800 | (h1 & 0x1fff);             /* bias towards 32-bit space */
            len = (h1 >> 11) >= 0x1d ? 4 : 2;
            if (in_it) { h[0] = 0xbf08 | ((rnd() % 14) << 4); start = 2; itst = h[0] & 0xff; }
            h[start / 2] = h1; if (len == 4) h[start / 2 + 1] = h2;
            h[(start + len) / 2] = 0xdf00;
            uint32_t tmp = itst; fx_thumb(CODE + start, &tmp, &o);
            snprintf(text, sizeof text, len == 4 ? "%04x %04x" : "%04x", h1, h2);
            if ((h1 & 0xff00) == 0xbf00 && (h1 & 15)) continue;                     /* IT itself (nested IT is UNPREDICTABLE) */
        } else {
            if (rnd() % 4) insn = (insn & 0x0fffffff) | ((rnd() % 4 ? 14u : rnd() % 15) << 28);
            w[0] = insn; w[1] = 0xef000000u; fx_arm(CODE, insn, &o); snprintf(text, sizeof text, "%08x", insn);
        }
        if (o.exit || o.ends) continue;
        A32State base; memset(&base, 0, sizeof base);
        for (int k = 0; k < 15; k++) base.r[k] = rnd() % 3 == 0 ? (rnd() % 40) : rnd() % 3 == 1 ? (rnd() & 0x3fffffffu) : DATA + 0x8000 + 8 * (rnd() % 64);
        for (int k = 0; k < 32; k++) base.d[k] = ((uint64_t)rnd() << 32) | rnd();
        base.q = rnd() & 1; base.ge = rnd() & 15;
        base.r[15] = CODE; base.thumb = thumb;
        static A32State out[16]; static uint64_t mh[16]; int ok = 1;
        for (int f = 0; f < 16; f++) {
            memcpy((void *)(uintptr_t)DATA, mem0, DSZ);
            out[f] = base; out[f].nzcv = (uint32_t)f << 28;
            if (sigsetjmp(jb, 1)) { ok = 0; break; }
            int why = a32jit_run(j, &out[f]);
            if (why == A32_EXIT_UNSUPPORTED || why == A32_EXIT_UNDEF || why == A32_EXIT_BKPT) { ok = 0; break; }
            if (why != A32_EXIT_SVC || out[f].r[15] != CODE + start + len + (thumb ? 2 : 4)) {
                if (bad++ < 40) printf("EXIT  %-10s fx says fall-through, got why=%d pc=%08x\n", text, why, out[f].r[15]);
                ok = 0; break;
            }
            uint64_t x = 1469598103934665603ull; const uint64_t *m = (const uint64_t *)(uintptr_t)DATA;
            for (uint32_t k = 0; k < DSZ / 8; k++) x = (x ^ m[k]) * 1099511628211ull;
            mh[f] = x;
        }
        if (!ok) continue;
        tested++;
        for (int bit = 8; bit; bit >>= 1) for (int f = 0; f < 16; f++) {
            if (f & bit) continue;
            A32State *a = &out[f], *b = &out[f | bit];
            uint32_t fa = a->nzcv >> 28, fb = b->nzcv >> 28;
            int state = memcmp(a->r, b->r, 60) || memcmp(a->d, b->d, sizeof a->d) || a->q != b->q || a->ge != b->ge || a->fpscr != b->fpscr || mh[f] != mh[f | bit];
            const char *why = 0;
            if (!(o.rd & bit) && (state || ((fa ^ fb) & ~bit))) why = "reads a flag not in rd";
            else if ((o.wr & bit) && !(o.rd & bit) && ((fa ^ fb) & bit)) why = "wr flag is carried through";
            if (why) { if (bad++ < 40) printf("FLAG  %-10s bit=%x rd=%x wr=%x: %s\n", text, bit, o.rd, o.wr, why); goto next; }
        }
    next:;
    }
    printf("fxcheck %s: tested=%ld violations=%ld\n", argv[3], tested, bad);
    return bad != 0;
}
