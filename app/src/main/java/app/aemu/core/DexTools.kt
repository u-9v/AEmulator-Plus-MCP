package app.aemu.core

import java.security.MessageDigest
import java.util.zip.Adler32

/**
 * Reading and re-signing a plain dex file: the part of the dex patches that does not depend on which method they change.
 * It used to live inside the lock-settings patch, which is gone; [WatchdogPatch] is what uses it now.
 * No Android classes here, so it runs on a plain JVM.
 */
object DexTools {
    // ---- dex reading -----------------------------------------------------------------------------------------------

    internal fun u2(d: ByteArray, o: Int) = (d[o].toInt() and 0xff) or ((d[o + 1].toInt() and 0xff) shl 8)
    internal fun u4(d: ByteArray, o: Int) = u2(d, o) or (u2(d, o + 2) shl 16)
    private fun u4l(d: ByteArray, o: Int) = u4(d, o).toLong() and 0xffff_ffffL

    /** Decimal dex format version at [off] (e.g. 35, 39, 41), or -1 if [off] does not start a valid dex header. */
    internal fun dexVersion(d: ByteArray, off: Int): Int {
        if (off < 0 || off.toLong() + 112L > d.size.toLong()) return -1
        if (d[off] != 'd'.code.toByte() || d[off + 1] != 'e'.code.toByte() ||
            d[off + 2] != 'x'.code.toByte() || d[off + 3] != '\n'.code.toByte() ||
            d[off + 7] != 0.toByte()
        ) return -1
        val a = d[off + 4].toInt() - '0'.code
        val b = d[off + 5].toInt() - '0'.code
        val c = d[off + 6].toInt() - '0'.code
        if (a !in 0..9 || b !in 0..9 || c !in 0..9) return -1
        return a * 100 + b * 10 + c
    }

    /**
     * `(start, end)` byte slices of each logical dex in [d].
     *
     * For DEX 041+ containers (Android 16+), multiple logical dex files are concatenated inside a single
     * `classes.dex` entry; each 120-byte `HeaderV41` stores its own `file_size` (+0x20), the shared
     * `container_size` (+0x70), and its `header_offset` (+0x74). For older dex versions (or if the
     * container metadata is inconsistent), this returns the single slice `[0, d.size)`.
     */
    internal fun containerSlices(d: ByteArray): List<Pair<Int, Int>> {
        if (dexVersion(d, 0) >= 41 && d.size >= 120) {
            val containerSize = u4l(d, 112)
            val firstHdrOff = u4l(d, 116)
            if (firstHdrOff == 0L && containerSize in 120L..d.size.toLong()) {
                val slices = ArrayList<Pair<Int, Int>>()
                var off = 0L
                var valid = true
                while (off < containerSize) {
                    val o = off.toInt()
                    if (dexVersion(d, o) < 41 || off + 120L > containerSize) { valid = false; break }
                    val fileSize = u4l(d, o + 32)
                    val hdrSize = u4l(d, o + 36)
                    val cSize = u4l(d, o + 112)
                    val hOff = u4l(d, o + 116)
                    val end = off + fileSize
                    if (hdrSize < 120L || cSize != containerSize || hOff != off || fileSize < 120L || end <= off || end > containerSize) {
                        valid = false; break
                    }
                    slices += o to end.toInt()
                    off = end
                }
                if (valid && slices.isNotEmpty()) return slices
            }
        }
        return listOf(0 to d.size)
    }

    /** (value, bytes read) of the unsigned LEB128 at [o]. */
    internal fun uleb(d: ByteArray, o: Int): Pair<Int, Int> {
        var r = 0; var shift = 0; var n = 0
        while (true) {
            val b = d[o + n].toInt() and 0xff; n++
            r = r or ((b and 0x7f) shl shift)
            if (b and 0x80 == 0) break
            shift += 7
            if (shift > 28) throw IllegalArgumentException("bad uleb128")
        }
        return r to n
    }

    internal class Dex(val d: ByteArray, headerOff: Int = 0) {
        val stringIds = u4(d, headerOff + 56); val stringIdsOff = u4(d, headerOff + 60)
        val typeIds = u4(d, headerOff + 64); val typeIdsOff = u4(d, headerOff + 68)
        val protoIdsOff = u4(d, headerOff + 76)
        val methodIds = u4(d, headerOff + 88); val methodIdsOff = u4(d, headerOff + 92)
        val classDefs = u4(d, headerOff + 96); val classDefsOff = u4(d, headerOff + 100)

        fun string(idx: Int): String {
            var o = u4(d, stringIdsOff + 4 * idx)
            o += uleb(d, o).second
            var e = o
            while (d[e] != 0.toByte()) e++
            return String(d, o, e - o, Charsets.UTF_8)
        }

        fun type(idx: Int) = string(u4(d, typeIdsOff + 4 * idx))
        fun methodClass(m: Int) = type(u2(d, methodIdsOff + 8 * m))
        fun methodProto(m: Int) = u2(d, methodIdsOff + 8 * m + 2)
        fun methodName(m: Int) = string(u4(d, methodIdsOff + 8 * m + 4))
        fun protoShorty(p: Int) = string(u4(d, protoIdsOff + 12 * p))
        fun protoReturn(p: Int) = type(u4(d, protoIdsOff + 12 * p + 4))
    }

    /** code_item offsets of every method called [name] in class [cls] (only void ones with [voidOnly], only those returning type [returns] when given). Null when the class is not in this dex. */
    internal fun methodCode(x: Dex, name: String, cls: String, voidOnly: Boolean = false, returns: String? = null): List<Int>? {
        val d = x.d
        for (c in 0 until x.classDefs) {
            val def = x.classDefsOff + 32 * c
            if (x.type(u4(d, def)) != cls) continue
            var o = u4(d, def + 24)                      // class_data_off
            if (o == 0) return emptyList()
            val sizes = IntArray(4)
            for (i in 0 until 4) { val (v, n) = uleb(d, o); sizes[i] = v; o += n }
            for (i in 0 until sizes[0] + sizes[1]) { o += uleb(d, o).second; o += uleb(d, o).second }   // fields
            val out = ArrayList<Int>()
            var method = 0
            for (list in 2..3) {                         // direct, then virtual (the index restarts for each list)
                method = 0
                for (i in 0 until sizes[list]) {
                    val (diff, n1) = uleb(d, o); o += n1
                    val (_, n2) = uleb(d, o); o += n2
                    val (code, n3) = uleb(d, o); o += n3
                    method += diff
                    if (code != 0 && x.methodName(method) == name && (!voidOnly || x.protoReturn(x.methodProto(method)) == "V") &&
                        (returns == null || x.protoReturn(x.methodProto(method)) == returns)) out += code
                }
            }
            return out
        }
        return null
    }

    /** Indexes of the strings that start with [prefix]. */
    internal fun stringsStartingWith(x: Dex, prefix: String): Set<Int> {
        val out = HashSet<Int>()
        for (i in 0 until x.stringIds) if (x.string(i).startsWith(prefix)) out += i
        return out
    }

    /** Length in code units of the instruction that starts with opcode [op] (payload pseudo-instructions are not needed here). */
    internal fun insnLength(op: Int): Int = when (op) {
        in 0x01..0x0d -> when (op) { 0x02, 0x05, 0x08 -> 2; 0x03, 0x06, 0x09 -> 3; else -> 1 }
        0x13, 0x15, 0x16, 0x19, 0x1a, 0x1c, 0x1f, 0x20, 0x22, 0x23, 0x29 -> 2
        0x14, 0x17, 0x1b, 0x24, 0x25, 0x26, 0x2a, 0x2b, 0x2c -> 3
        0x18 -> 5
        in 0x2d..0x3d, in 0x44..0x6d, in 0x90..0xaf, in 0xd0..0xe2, 0xfe, 0xff -> 2
        in 0x6e..0x72, in 0x74..0x78, 0xfc, 0xfd -> 3
        0xfa, 0xfb -> 4
        else -> 1
    }

    /**
     * SHA-1 signature (over everything after it), then the adler32 (over everything after itself).
     *
     * For DEX 041+ containers (Android 16+), ART verifies each logical dex slice `[off + 12, off + file_size)`
     * independently, and shared data (including code items) may sit inside another slice, so every logical
     * dex header in the container is updated.
     */
    internal fun fixHeader(d: ByteArray) {
        for ((off, end) in containerSlices(d)) {
            val sha = MessageDigest.getInstance("SHA-1").apply { update(d, off + 32, end - off - 32) }.digest()
            System.arraycopy(sha, 0, d, off + 12, 20)
            val ck = Adler32().apply { update(d, off + 12, end - off - 12) }.value.toInt()
            for (k in 0..3) d[off + 8 + k] = (ck ushr (8 * k)).toByte()
        }
    }
}
