/* Added for AEmulator Plus, 2026-12-20. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.archive;

/**
 * Byte scans over big arrays: libaemuarc (arc_scan.c) when it is loaded, the same loops in Java when it is not (JVM unit
 * tests, a device without arm64, a library built before these natives existed). Both give identical answers.
 */
public final class Scan {
    public static final int GZIP = 1;   // 1f 8b 08
    public static final int LZMA = 2;   // 5d 00 00 and 80 / 40 / 00 / 01
    public static final int XZ = 4;     // fd "7zXZ"
    public static final int CPIO = 8;   // "070701"

    /**
     * libaemuarc loaded AND it has the scan natives: a .so built before they were added (an old checked-in binary) loads fine
     * but does not register them, and calling one would throw UnsatisfiedLinkError in the middle of an import.
     */
    private static final boolean NATIVE = probe();

    private static boolean probe() {
        if (!NativeArc.AVAILABLE) return false;
        try { return NativeArc.scanFirstNonZero(new byte[1], 0, 0) == 0; }
        catch (Throwable t) { return false; }
    }

    private Scan() {}

    /** True when a[off .. off+len) is all zeros. */
    public static boolean isZero(byte[] a, int off, int len) {
        check(a, off, len);
        if (NATIVE) return NativeArc.scanFirstNonZero(a, off, len) >= len;
        for (int i = off; i < off + len; i++) if (a[i] != 0) return false;
        return true;
    }

    /**
     * flags[i] = 1 when block i (blk bytes at a[off + i*blk]) has a non-zero byte, else 0, for i < count.
     * Returns the number of non-zero blocks.
     */
    public static int nonZeroBlocks(byte[] a, int off, int blk, int count, byte[] flags) {
        if (blk <= 0 || count < 0 || flags.length < count) throw new IllegalArgumentException("bad block scan");
        check(a, off, (long) blk * count);
        if (NATIVE) return NativeArc.scanNonZeroBlocks(a, off, blk, count, flags);
        int hits = 0;
        for (int i = 0; i < count; i++) {
            boolean nz = !isZeroJava(a, off + i * blk, blk);
            flags[i] = (byte) (nz ? 1 : 0);
            if (nz) hits++;
        }
        return hits;
    }

    /**
     * The smallest i in [from, to) (clipped to the array) where a signature chosen by [mask] (GZIP | LZMA | XZ | CPIO)
     * starts with all of its bytes inside the array; -1 when there is none. [kindAt] says which one it is.
     */
    public static int find(byte[] a, int from, int to, int mask) {
        if (from < 0) from = 0;
        if (to > a.length) to = a.length;
        if (from >= to) return -1;
        if (NATIVE) return NativeArc.scanFindSig(a, from, to, mask);
        for (int i = from; i < to; i++) if (kindAt(a, i, mask) != 0) return i;
        return -1;
    }

    /** The signature (a GZIP / LZMA / XZ / CPIO bit within [mask]) that starts at a[at], 0 if none does. */
    public static int kindAt(byte[] a, int at, int mask) {
        int avail = a.length - at;
        if (at < 0 || avail <= 0) return 0;
        int k = 0;
        switch (a[at] & 0xff) {
            case 0x1f: if (avail >= 3 && a[at + 1] == (byte) 0x8b && a[at + 2] == 0x08) k = GZIP; break;
            case 0x5d:
                if (avail >= 4 && a[at + 1] == 0 && a[at + 2] == 0) {
                    int d = a[at + 3] & 0xff;
                    if (d == 0x80 || d == 0x40 || d == 0x00 || d == 0x01) k = LZMA;
                }
                break;
            case 0xfd: if (avail >= 5 && a[at + 1] == '7' && a[at + 2] == 'z' && a[at + 3] == 'X' && a[at + 4] == 'Z') k = XZ; break;
            case '0':
                if (avail >= 6 && a[at + 1] == '7' && a[at + 2] == '0' && a[at + 3] == '7' && a[at + 4] == '0' && a[at + 5] == '1') k = CPIO;
                break;
            default: break;
        }
        return k & mask;
    }

    private static boolean isZeroJava(byte[] a, int off, int len) {
        for (int i = off; i < off + len; i++) if (a[i] != 0) return false;
        return true;
    }

    private static void check(byte[] a, int off, long len) {
        if (off < 0 || len < 0 || (long) a.length - off < len) throw new IndexOutOfBoundsException("scan outside the array");
    }
}
