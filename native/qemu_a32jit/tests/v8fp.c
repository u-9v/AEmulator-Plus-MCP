/* ARMv8 AArch32 FP/NEON additions on many inputs and FPSCR modes. Prints one checksum per instruction: the output under
 * the JIT must be identical to the output with AEMU_JIT=0 (QEMU's translator).
 * arm-linux-gnueabihf-gcc -O2 -march=armv8-a -mfpu=neon-fp-armv8 -static [-marm] tests/v8fp.c */
#include <stdint.h>
#include <stdio.h>
#include <string.h>
static const uint32_t sp[] = { 0, 0x80000000, 0x3f000000, 0xbf000000, 0x3fc00000, 0xbfc00000, 0x40200000, 0xc0200000, 0x3effffff,
    0x4effffff, 0x4f000000, 0xcf000000, 0xcf000001, 0x4f800000, 0x7f7fffff, 0x7f800000, 0xff800000, 0x7fc00001, 0x7f800001, 0xffc00002,
    1, 0x807fffff, 0x3f800000, 0xbf800000, 0x4b000001, 0x00800000 };
static uint32_t seed = 1;
static uint32_t rnd(void) { seed ^= seed << 13; seed ^= seed >> 17; seed ^= seed << 5; return seed; }
static uint32_t rs(void) { uint32_t k = rnd() % 10; if (k < 6) return sp[rnd() % (sizeof sp / 4)]; if (k < 8) return rnd();
    float f = (float)((int)(rnd() % 4001) - 2000) / 4.0f; uint32_t u; memcpy(&u, &f, 4); return u; }
static uint64_t rd(void) { uint32_t k = rnd() % 10; if (k < 3) { uint64_t h = rnd(); return h << 32 | rnd(); }
    double f; if (k < 6) { float g; uint32_t u = rs(); memcpy(&g, &u, 4); f = g; } else f = (double)((int)(rnd() % 40000001) - 20000000) / 4.0 * (k == 9 ? 1000.0 : 1.0);
    uint64_t v; memcpy(&v, &f, 8); return v; }
static uint32_t h;
static void mix(const void *p, int n) { const uint8_t *b = p; while (n--) h = (h ^ *b++) * 16777619u; }
#define N 3000
/* a, b: inputs (q registers); r: result, preset so that untouched lanes show. q0=a q1=b q2=r */
#define OP(name, text) do { h = 2166136261u; seed = 12345; for (int i = 0; i < N; i++) {                                    \
    uint64_t a[2], b[2], r[2] = { 0x1111111122222222ull, 0x3333333344444444ull }; uint32_t fs, nz = rnd() << 28, mode = (rnd() & 3) << 22 | (rnd() & 3) << 24; \
    if (strstr(name, "f64")) { a[0] = rd(); a[1] = rd(); b[0] = rd(); b[1] = rd(); }                                        \
    else { a[0] = rs() | (uint64_t)rs() << 32; a[1] = rs() | (uint64_t)rs() << 32; b[0] = rs() | (uint64_t)rs() << 32; b[1] = rs() | (uint64_t)rs() << 32; } \
    asm volatile("vld1.64 {d0,d1}, [%1]\n vld1.64 {d2,d3}, [%2]\n vld1.64 {d4,d5}, [%3]\n vmsr fpscr, %4\n msr APSR_nzcvq, %5\n" \
                 text "\n vmrs %0, fpscr\n vst1.64 {d4,d5}, [%3]\n" : "=&r"(fs) : "r"(a), "r"(b), "r"(r), "r"(mode), "r"(nz)     \
                 : "d0", "d1", "d2", "d3", "d4", "d5", "cc", "memory");                                                     \
    mix(r, 16); fs &= 0x0800009f; mix(&fs, 4); } printf("%-24s %08x\n", name, h); } while (0)
#define SC(op) OP(op ".f32", op ".f32 s8, s0"); OP(op ".f64", op ".f64 d4, d0"); OP(op ".f32 odd", op ".f32 s9, s3")
#define BIN(op) OP(op ".f32", op ".f32 s8, s0, s4"); OP(op ".f64", op ".f64 d4, d0, d2"); OP(op ".f32 odd", op ".f32 s9, s1, s5")
#define CVT(op) OP(op ".s32.f32", op ".s32.f32 s8, s0"); OP(op ".u32.f32", op ".u32.f32 s9, s1"); OP(op ".s32.f64", op ".s32.f64 s8, d0"); OP(op ".u32.f64", op ".u32.f64 s9, d1")
#define VEC(op) OP(op " d", op " d4, d0"); OP(op " q", op " q2, q0")
int main(void) {
    BIN("vseleq"); BIN("vselvs"); BIN("vselge"); BIN("vselgt"); BIN("vmaxnm"); BIN("vminnm");
    SC("vrinta"); SC("vrintn"); SC("vrintp"); SC("vrintm"); SC("vrintz"); SC("vrintr"); SC("vrintx");
    CVT("vcvta"); CVT("vcvtn"); CVT("vcvtp"); CVT("vcvtm");
    VEC("vrinta.f32"); VEC("vrintn.f32"); VEC("vrintp.f32"); VEC("vrintm.f32"); VEC("vrintz.f32"); VEC("vrintx.f32");
    VEC("vcvta.s32.f32"); VEC("vcvta.u32.f32"); VEC("vcvtn.s32.f32"); VEC("vcvtn.u32.f32");
    VEC("vcvtp.s32.f32"); VEC("vcvtp.u32.f32"); VEC("vcvtm.s32.f32"); VEC("vcvtm.u32.f32");
    OP("vmaxnm.f32 d", "vmaxnm.f32 d4, d0, d2"); OP("vmaxnm.f32 q", "vmaxnm.f32 q2, q0, q1");
    OP("vminnm.f32 d", "vminnm.f32 d4, d0, d2"); OP("vminnm.f32 q", "vminnm.f32 q2, q0, q1");
    return 0;
}
