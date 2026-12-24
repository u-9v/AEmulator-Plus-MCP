/* CRC32 / CRC32C against a bitwise model; build for ARM and for Thumb.
 * arm-linux-gnueabihf-gcc -O2 -march=armv7-a -mfpu=neon-vfpv4 -static [-marm|-mthumb] tests/crc.c -o crc */
#include <stdio.h>
#include <stdint.h>
static uint32_t model(uint32_t c, uint32_t v, int bits, uint32_t poly) {
    c ^= bits == 32 ? v : v & ((1u << bits) - 1);
    for (int i = 0; i < bits; i++) c = (c >> 1) ^ (poly & -(c & 1));
    return c;
}
#define OP(name) static uint32_t name(uint32_t c, uint32_t v) { uint32_t r; \
    __asm__ volatile(".arch armv8-a\n.arch_extension crc\n" #name " %0, %1, %2" : "=r"(r) : "r"(c), "r"(v)); return r; }
OP(crc32b) OP(crc32h) OP(crc32w) OP(crc32cb) OP(crc32ch) OP(crc32cw)
int main(void) {
    static uint32_t (*const f[6])(uint32_t, uint32_t) = { crc32b, crc32h, crc32w, crc32cb, crc32ch, crc32cw };
    uint32_t x = 1, bad = 0;
    for (int n = 0; n < 200000; n++) {
        uint32_t c = x = x * 1664525u + 1013904223u, v = x = x * 1664525u + 1013904223u;
        int k = n % 6, bits = 8 << (k % 3);
        bad += f[k](c, v) != model(c, v, bits, k < 3 ? 0xedb88320u : 0x82f63b78u);
    }
    /* flags set before a CRC must survive it */
    for (uint32_t n = 0; n < 1000; n++) {
        uint32_t acc = 7, z = 0;
        __asm__ volatile(".arch armv8-a\n.arch_extension crc\n.syntax unified\n cmp %2, #500\n crc32w %0, %0, %2\n it eq\n moveq %1, #1"
                         : "+r"(acc), "+r"(z) : "r"(n) : "cc");
        bad += z != (n == 500) || acc != model(7, n, 32, 0xedb88320u);
    }
    printf("crc: %s (%u bad)\n", bad ? "FAIL" : "ok", bad);
    return bad != 0;
}
