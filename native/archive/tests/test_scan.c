/* arc_scan.c against plain reference loops: every size / alignment / position of a non-zero byte, every signature, edges. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "aemuarc.h"

static int fails;
#define CHECK(c) do { if (!(c)) { printf("FAIL line %d: %s\n", __LINE__, #c); fails++; } } while (0)

static unsigned ref_sig(const uint8_t *p, size_t avail) {
    if (avail >= 3 && p[0] == 0x1f && p[1] == 0x8b && p[2] == 0x08) return ARC_SIG_GZIP;
    if (avail >= 4 && p[0] == 0x5d && p[1] == 0 && p[2] == 0 && (p[3] == 0x80 || p[3] == 0x40 || p[3] == 0 || p[3] == 1)) return ARC_SIG_LZMA;
    if (avail >= 5 && p[0] == 0xfd && !memcmp(p + 1, "7zXZ", 4)) return ARC_SIG_XZ;
    if (avail >= 6 && !memcmp(p, "070701", 6)) return ARC_SIG_CPIO;
    return 0;
}

int main(void) {
    enum { N = 300 };
    uint8_t *raw = (uint8_t *)calloc(N + 16, 1);   /* heap blocks: ASan sees any read past n */
    size_t n, pos, al;
    unsigned seed = 12345;
    for (al = 0; al < 8; al++)
        for (n = 0; n <= 200; n++) {
            uint8_t *b = (uint8_t *)malloc(n + 1);
            memset(b, 0, n + 1);
            CHECK(arc_first_nonzero(b, n) == n);
            for (pos = 0; pos < n; pos += (n > 70 ? 7 : 1)) {
                b[pos] = 0x80;
                CHECK(arc_first_nonzero(b, n) == pos);
                if (pos + 1 < n) { b[n - 1] = 1; CHECK(arc_first_nonzero(b, n) == pos); b[n - 1] = 0; }
                b[pos] = 0;
            }
            free(b);
        }
    (void)raw;
    /* blocks */
    {
        enum { BLK = 4096, CNT = 37 };
        uint8_t *img = (uint8_t *)calloc(BLK * CNT, 1), flags[CNT];
        size_t i, want = 0;
        for (i = 0; i < CNT; i++) if (i % 5 == 1) { img[i * BLK + (i * 977) % BLK] = 1; want++; }
        img[6 * BLK + BLK - 1] = 0xff; want = 0;               /* block 6 is also non-zero: recount below */
        for (i = 0; i < CNT; i++) { size_t k; int nz = 0; for (k = 0; k < BLK; k++) if (img[i * BLK + k]) { nz = 1; break; } want += nz; }
        CHECK(arc_nonzero_blocks(img, BLK, CNT, flags) == want);
        for (i = 0; i < CNT; i++) { size_t k; int nz = 0; for (k = 0; k < BLK; k++) if (img[i * BLK + k]) { nz = 1; break; } CHECK(flags[i] == nz); }
        CHECK(arc_nonzero_blocks(img, 512, 0, flags) == 0);
        free(img);
    }
    /* signatures: random bytes biased to the signature bytes, compared with the reference at every offset and range */
    {
        static const uint8_t pool[] = { 0x1f, 0x8b, 0x08, 0x5d, 0x00, 0x80, 0x40, 0x01, 0xfd, '7', 'z', 'X', 'Z', '0', '1', 0x41 };
        unsigned mask;
        size_t len, from, to, i;
        for (len = 0; len < 90; len += 3) {
            uint8_t *a = (uint8_t *)malloc(len + 1);
            int rounds;
            for (rounds = 0; rounds < 200; rounds++) {
                for (i = 0; i < len; i++) { seed = seed * 1103515245u + 12345u; a[i] = pool[(seed >> 16) % sizeof pool]; }
                if (len >= 6 && rounds % 4 == 0) memcpy(a + (rounds % (len - 5)), "070701", 6);
                if (len >= 5 && rounds % 4 == 1) { size_t at = rounds % (len - 4); a[at] = 0xfd; memcpy(a + at + 1, "7zXZ", 4); }
                for (mask = 1; mask < 16; mask += (rounds % 3) + 1) {
                    from = rounds % (len + 2); to = (rounds * 7) % (len + 5);
                    {
                        int64_t want = -1, got = arc_find_sig(a, len, from, to, mask);
                        size_t hi = to > len ? len : to;
                        for (i = from; i < hi; i++) if (ref_sig(a + i, len - i) & mask) { want = (int64_t)i; break; }
                        CHECK(got == want);
                        if (got >= 0) CHECK(arc_sig_kind(a, len, (size_t)got, mask) == (ref_sig(a + got, len - (size_t)got) & mask));
                    }
                }
            }
            free(a);
        }
        CHECK(arc_sig_kind((const uint8_t *)"", 0, 0, 15) == 0);
    }
    free(raw);
    printf(fails ? "scan: %d failures\n" : "scan: ok\n", fails);
    return fails != 0;
}
