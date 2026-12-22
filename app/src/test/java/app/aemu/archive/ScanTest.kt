/* Added for AEmulator Plus, 2026-12-20. Runs with libaemuarc when it is loaded (-Daemu.nativearc.lib=...) and with the Java loops otherwise: same answers. */
package app.aemu.archive

import java.util.Random
import org.junit.Assert.*
import org.junit.Test

class ScanTest {
    private val pool = byteArrayOf(0x1f, 0x8b.toByte(), 0x08, 0x5d, 0x00, 0x80.toByte(), 0x40, 0x01, 0xfd.toByte(), '7'.code.toByte(), 'z'.code.toByte(),
        'X'.code.toByte(), 'Z'.code.toByte(), '0'.code.toByte(), '1'.code.toByte(), 0x41)

    private fun refKind(a: ByteArray, i: Int): Int {
        val n = a.size - i
        fun b(k: Int) = a[i + k].toInt() and 0xff
        if (n >= 3 && b(0) == 0x1f && b(1) == 0x8b && b(2) == 0x08) return Scan.GZIP
        if (n >= 4 && b(0) == 0x5d && b(1) == 0 && b(2) == 0 && (b(3) == 0x80 || b(3) == 0x40 || b(3) == 0 || b(3) == 1)) return Scan.LZMA
        if (n >= 5 && b(0) == 0xfd && String(a, i + 1, 4, Charsets.ISO_8859_1) == "7zXZ") return Scan.XZ
        if (n >= 6 && String(a, i, 6, Charsets.ISO_8859_1) == "070701") return Scan.CPIO
        return 0
    }

    @Test fun findAgreesWithAByteByByteLoop() {
        val rnd = Random(5)
        for (len in 0..70) repeat(150) { round ->
            val a = ByteArray(len) { pool[rnd.nextInt(pool.size)] }
            if (len >= 6 && round % 4 == 0) "070701".toByteArray().copyInto(a, round % (len - 5))
            val mask = 1 + rnd.nextInt(15)
            val from = rnd.nextInt(len + 3) - 1
            val to = rnd.nextInt(len + 6)
            var want = -1
            for (i in maxOf(from, 0) until minOf(to, len)) if (refKind(a, i) and mask != 0) { want = i; break }
            assertEquals("len $len mask $mask from $from to $to", want.toLong(), Scan.find(a, from, to, mask).toLong())
            if (want >= 0) assertEquals((refKind(a, want) and mask).toLong(), Scan.kindAt(a, want, mask).toLong())
        }
    }

    @Test fun zeroBlocksAreTold() {
        val bs = 4096
        val img = ByteArray(bs * 40)
        val rnd = Random(9)
        val dirty = HashSet<Int>()
        repeat(12) { val b = rnd.nextInt(40); img[b * bs + rnd.nextInt(bs)] = (1 + rnd.nextInt(255)).toByte(); dirty.add(b) }
        val flags = ByteArray(40) { 7 }
        assertEquals(dirty.size.toLong(), Scan.nonZeroBlocks(img, 0, bs, 40, flags).toLong())
        for (b in 0 until 40) assertEquals("block $b", if (b in dirty) 1 else 0, flags[b].toInt())
        // an offset into the array
        val flags2 = ByteArray(10)
        assertEquals(dirty.count { it in 3 until 13 }.toLong(), Scan.nonZeroBlocks(img, 3 * bs, bs, 10, flags2).toLong())
    }

    @Test fun isZeroEveryPositionAndLength() {
        for (len in 0..140) {
            val a = ByteArray(len + 20)
            assertTrue(Scan.isZero(a, 10, len))
            for (p in 0 until len step 3) {
                a[10 + p] = 1
                assertFalse("len $len at $p", Scan.isZero(a, 10, len))
                a[10 + p] = 0
            }
            // a non-zero byte just outside the range does not count
            a[9] = 1; a[10 + len] = 1
            assertTrue(Scan.isZero(a, 10, len))
        }
    }

    @Test fun badRangesAreRefused() {
        assertThrows(IndexOutOfBoundsException::class.java) { Scan.isZero(ByteArray(10), 5, 6) }
        assertThrows(IndexOutOfBoundsException::class.java) { Scan.nonZeroBlocks(ByteArray(10), 0, 4, 3, ByteArray(3)) }
        assertThrows(IllegalArgumentException::class.java) { Scan.nonZeroBlocks(ByteArray(10), 0, 4, 2, ByteArray(1)) }
        assertEquals(-1, Scan.find(ByteArray(0), 0, 10, Scan.GZIP))
    }
}
