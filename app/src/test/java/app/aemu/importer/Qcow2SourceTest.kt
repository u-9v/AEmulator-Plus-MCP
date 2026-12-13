/* Added for AEmulator Plus, 2026-12-12: tests for the QCOW2 reader. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.importer

import java.io.IOException
import java.nio.ByteBuffer
import java.util.zip.Deflater
import org.junit.Assert.*
import org.junit.Test

class Qcow2SourceTest {
    private class Mem(val data: ByteArray) : RandomSource {
        override val size get() = data.size.toLong()
        override fun read(pos: Long, dst: ByteBuffer) {
            for (i in 0 until dst.remaining()) { val p = pos + i; dst.put(if (p >= 0 && p < data.size) data[p.toInt()] else 0) }
        }
    }

    private fun readAll(s: RandomSource, pos: Long, n: Int): ByteArray = ByteBuffer.allocate(n).also { s.read(pos, it) }.array()

    /**
     * A small image of 512-byte clusters (cluster_bits 9, 64 entries per L2 table), laid out by hand:
     *   cluster 0 header, 1 L1 table, 2 L2 table, 3.. data. [guest] maps a guest cluster to the L2 entry to write.
     * The guest disk is [guestClusters] clusters long.
     */
    private class Img(val version: Int = 3, val guestClusters: Int = 16, val crypt: Int = 0, val incompatible: Long = 0, val backing: String? = null) {
        val cs = 512
        private val out = java.io.ByteArrayOutputStream()
        private val l2 = LongArray(cs / 8)
        private var next = 3        // next free cluster (data)
        private val data = ArrayList<ByteArray>()

        /** a plain allocated cluster holding [fill] */
        fun put(guest: Int, fill: Byte): ByteArray {
            val b = ByteArray(cs) { fill }
            l2[guest] = (next.toLong() * cs) or (1L shl 63)
            next++; data.add(b)
            return b
        }
        /** the version 3 "reads as zeros" flag, with a stale offset behind it */
        fun zero(guest: Int) { l2[guest] = 1L or (7L * cs) }
        /** a deflate-compressed cluster holding [content], stored at the next free cluster (sector aligned) */
        fun packed(guest: Int, content: ByteArray) {
            val d = Deflater(Deflater.BEST_COMPRESSION, true)
            d.setInput(content); d.finish()
            val buf = ByteArray(cs * 2); val n = d.deflate(buf); d.end()
            val sectors = (n + 511) / 512
            val shift = 62 - (9 - 8)
            l2[guest] = (1L shl 62) or ((sectors - 1).toLong() shl shift) or (next.toLong() * cs)
            val chunk = ByteArray(sectors * 512); System.arraycopy(buf, 0, chunk, 0, n)
            // a compressed cluster takes whole sectors; at 512 B that is whole clusters
            for (i in 0 until sectors) { data.add(chunk.copyOfRange(i * 512, (i + 1) * 512)); next++ }
        }

        fun build(): ByteArray {
            val header = ByteBuffer.allocate(cs)
            header.putInt(0x514649fb.toInt()).putInt(version)
            val nameAt = 200L
            header.putLong(if (backing != null) nameAt else 0L).putInt(backing?.length ?: 0)
            header.putInt(9).putLong(guestClusters.toLong() * cs).putInt(crypt)
            header.putInt(1).putLong(1L * cs)          // l1_size 1, L1 at cluster 1
            header.putLong(0).putInt(0).putInt(0).putLong(0)     // refcount table, snapshots
            if (version >= 3) {
                header.putLong(incompatible).putLong(0).putLong(0).putInt(4).putInt(104)
            }
            if (backing != null) { header.position(nameAt.toInt()); header.put(backing.toByteArray()) }
            val all = java.io.ByteArrayOutputStream()
            all.write(header.array())
            all.write(ByteBuffer.allocate(cs).putLong(2L * cs or (1L shl 63)).array())      // L1: the L2 table at cluster 2
            val t = ByteBuffer.allocate(cs); for (e in l2) t.putLong(e); all.write(t.array())
            for (d in data) all.write(d)
            return all.toByteArray()
        }
    }

    @Test fun probesTheMagic() {
        assertTrue(Qcow2Source.probe(Img().build()))
        assertFalse(Qcow2Source.probe(ByteArray(512)))
        assertFalse(Qcow2Source.probe("QFI".toByteArray()))
        assertTrue(Qcow2Source.probe(Mem(Img().build())))
    }

    @Test fun rawNameIsWhatTheNameMatchersLookFor() {
        assertEquals("system.img", Qcow2Source.rawName("system.qcow2"))
        assertEquals("system.img", Qcow2Source.rawName("system.QCOW2"))
        assertEquals("disk.img", Qcow2Source.rawName("disk.img.qcow2"))
        assertEquals("android-x86.img", Qcow2Source.rawName("android-x86.qcow"))
        assertEquals("Android_13.0.img", Qcow2Source.rawName("Android_13.0.qcow2"))
    }

    @Test fun readsAllocatedZeroAndUnallocatedClusters() {
        val img = Img()
        val c0 = img.put(0, 0x11)
        val c1 = img.put(1, 0x22)          // follows cluster 0 in the file: one coalesced read
        img.zero(3)
        img.put(5, 0x66)
        val q = Qcow2Source(Mem(img.build()))
        assertEquals(3, q.version); assertEquals(512, q.clusterSize); assertEquals(16L * 512, q.size)
        assertArrayEquals(c0 + c1, readAll(q, 0, 1024))
        assertArrayEquals(ByteArray(512), readAll(q, 2 * 512L, 512))             // unallocated
        assertArrayEquals(ByteArray(512), readAll(q, 3 * 512L, 512))             // zero flag (the stale offset is not read)
        assertArrayEquals(ByteArray(512) { 0x66 }, readAll(q, 5 * 512L, 512))
        // a read that starts mid-cluster and runs across several kinds of cluster
        val span = readAll(q, 500, 600)
        assertEquals(0x11, span[0].toInt()); assertEquals(0x11, span[11].toInt()); assertEquals(0x22, span[12].toInt()); assertEquals(0x22, span[523].toInt()); assertEquals(0, span[524].toInt())
        assertNull(q.backingFile)
    }

    @Test fun readsPastTheEndAsZeros() {
        val img = Img(guestClusters = 2); img.put(1, 0x7f)
        val q = Qcow2Source(Mem(img.build()))
        val b = readAll(q, 1000, 100)           // 24 bytes of the disk, the rest past its end
        assertEquals(0x7f, b[0].toInt()); assertEquals(0x7f, b[23].toInt()); assertEquals(0, b[24].toInt()); assertEquals(0, b[99].toInt())
    }

    @Test fun inflatesCompressedClusters() {
        val img = Img()
        val text = ByteArray(512) { (it % 7).toByte() }
        img.packed(2, text)
        val c = img.put(3, 0x33)
        val q = Qcow2Source(Mem(img.build()))
        assertArrayEquals(text, readAll(q, 2 * 512L, 512))
        assertArrayEquals(c, readAll(q, 3 * 512L, 512))
        assertArrayEquals(text, readAll(q, 2 * 512L, 512))       // again: from the cluster cache
    }

    @Test fun version2HasNoZeroFlag() {
        val img = Img(version = 2); img.put(0, 0x44)
        val q = Qcow2Source(Mem(img.build()))
        assertEquals(2, q.version)
        assertArrayEquals(ByteArray(512) { 0x44 }, readAll(q, 0, 512))
    }

    @Test fun backingFileIsNamedAndReadsThroughWhenGiven() {
        val img = Img(backing = "base.img"); img.put(0, 0x11)
        val bytes = img.build()
        assertEquals("base.img", Qcow2Source(Mem(bytes)).backingFile)
        assertArrayEquals(ByteArray(512), readAll(Qcow2Source(Mem(bytes)), 512, 512))          // not opened: zeros
        val base = ByteArray(16 * 512) { 0x5a }
        val q = Qcow2Source(Mem(bytes), Mem(base))
        assertArrayEquals(ByteArray(512) { 0x11 }, readAll(q, 0, 512))                           // in the overlay
        assertArrayEquals(ByteArray(512) { 0x5a }, readAll(q, 512, 512))                         // from the backing image
    }

    @Test fun saysWhatItCannotRead() {
        fun msg(b: ByteArray) = try { Qcow2Source(Mem(b)); "" } catch (e: IOException) { e.message ?: "" }
        assertTrue(msg(Img(crypt = 1).build()).contains("encrypted"))
        assertTrue(msg(Img(crypt = 2).build()).contains("LUKS"))
        assertTrue(msg(Img(incompatible = 1L shl 4).build()).contains("extended L2"))
        assertTrue(msg(Img(incompatible = 1L shl 2).build()).contains("external data file"))
        assertTrue(msg(Img(incompatible = 1L shl 9).build()).contains("does not know"))
        assertTrue(msg(Img(version = 7).build()).contains("version 7"))
        // a dirty or corrupt flag is the writer's business: the tables are still read
        assertEquals("", msg(Img(incompatible = 3L).build()))
        // cut short: the L1 table is past the end of the file
        assertTrue(msg(Img().build().copyOf(512)).contains("truncated"))
    }
}
