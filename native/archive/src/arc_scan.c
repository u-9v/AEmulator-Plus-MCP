/* Added for AEmulator Plus, 2026-12-20. Byte scans for the importer: "is this block all zeros" over a whole image, and the
 * search for the start of a compressed stream / cpio archive in a boot image. Pure functions, no allocation. */
#include <stdint.h>
#include <string.h>
#include "aemuarc.h"

/* 64 bytes at a time: the compiler turns the OR of eight words into vector loads; memcpy keeps unaligned input legal */
static int chunk_nonzero(const uint8_t *p) {
    uint64_t a[8];
    memcpy(a, p, 64);
    return (a[0] | a[1] | a[2] | a[3] | a[4] | a[5] | a[6] | a[7]) != 0;
}

size_t arc_first_nonzero(const uint8_t *p, size_t n) {
    size_t i = 0;
    while (i + 64 <= n && !chunk_nonzero(p + i)) i += 64;
    while (i < n && p[i] == 0) i++;
    return i;
}

size_t arc_nonzero_blocks(const uint8_t *p, size_t blk, size_t count, uint8_t *flags) {
    size_t i, hits = 0;
    for (i = 0; i < count; i++) {
        const uint8_t *b = p + i * blk;
        uint8_t nz = arc_first_nonzero(b, blk) < blk;
        flags[i] = nz;
        hits += nz;
    }
    return hits;
}

/* what can start at p[i] (n bytes are readable from p + i); the same tests as BootImage.kt always made byte by byte */
static unsigned sig_at(const uint8_t *p, size_t avail) {
    switch (p[0]) {
    case 0x1f: return (avail >= 3 && p[1] == 0x8b && p[2] == 0x08) ? ARC_SIG_GZIP : 0;
    case 0x5d: return (avail >= 4 && p[1] == 0 && p[2] == 0 && (p[3] == 0x80 || p[3] == 0x40 || p[3] == 0x00 || p[3] == 0x01)) ? ARC_SIG_LZMA : 0;
    case 0xfd: return (avail >= 5 && p[1] == '7' && p[2] == 'z' && p[3] == 'X' && p[4] == 'Z') ? ARC_SIG_XZ : 0;
    case '0':  return (avail >= 6 && memcmp(p, "070701", 6) == 0) ? ARC_SIG_CPIO : 0;
    default:   return 0;
    }
}

int64_t arc_find_sig(const uint8_t *p, size_t len, size_t from, size_t to, unsigned mask) {
    uint8_t first[256];
    size_t i;
    memset(first, 0, sizeof first);
    if (mask & ARC_SIG_GZIP) first[0x1f] = 1;
    if (mask & ARC_SIG_LZMA) first[0x5d] = 1;
    if (mask & ARC_SIG_XZ) first[0xfd] = 1;
    if (mask & ARC_SIG_CPIO) first['0'] = 1;
    if (to > len) to = len;
    for (i = from; i < to; i++) {
        if (!first[p[i]]) continue;
        if (sig_at(p + i, len - i) & mask) return (int64_t)i;
    }
    return -1;
}

unsigned arc_sig_kind(const uint8_t *p, size_t len, size_t at, unsigned mask) {
    return at < len ? (sig_at(p + at, len - at) & mask) : 0;
}
