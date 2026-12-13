package app.aemu.importer

import app.aemu.core.LocalizedIOException
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Added for AEmulator Plus (2026-12-12): a QEMU QCOW2 disk image (.qcow2, version 2 and 3) as the raw disk it stands for.
 *
 * Like [SparseSource] nothing is expanded to disk: the requested bytes are produced from the image's two-level cluster table on
 * demand, so the importer reads the virtual disk (a GPT / MBR disk, or a bare ext4 / erofs / sparse partition) exactly as it
 * would a raw .img, and the guest's own partition and file system detection does the rest.
 *
 * Supported: any cluster size (512 B - 2 MiB), allocated, zero ("all zeros" flag of version 3) and unallocated clusters,
 * deflate-compressed clusters and, with the compression-type extension of version 3, zstd-compressed ones, dirty / lazy-refcount
 * images (the reference counts are not needed to read). Not supported, with a message that says so: encrypted images (legacy AES
 * and LUKS), an external data file, and extended L2 entries (sub-clusters, "-o extended_l2=on"). Internal snapshots are ignored:
 * the active state of the disk is read.
 *
 * A backing file (a copy-on-write overlay over another image) is not opened here, the file it names is not part of what was
 * picked: pass it as [backing] to read through to it, otherwise clusters that are not in this image read as zeros and
 * [backingFile] tells the caller.
 *
 * Layout (all fields big-endian), see docs/interop/qcow2.rst of QEMU:
 * ```
 *  0 magic "QFI\xfb"  4 version  8 backing_file_offset(u64)  16 backing_file_size  20 cluster_bits  24 size(u64)  32 crypt_method
 *  36 l1_size  40 l1_table_offset(u64)  48 refcount_table_offset  56 refcount_table_clusters  60 nb_snapshots  64 snapshots_offset
 *  v3: 72 incompatible_features(u64)  80 compatible_features  88 autoclear_features  96 refcount_order  100 header_length
 *      104 compression_type(u8, header_length > 104)
 * ```
 */
class Qcow2Source(private val src: RandomSource, private val backing: RandomSource? = null) : RandomSource {

    /** 2 or 3 */
    val version: Int

    /** the cluster size in bytes */
    val clusterSize: Int

    /** the file the image is an overlay of, as written in the header (null: the image stands alone) */
    val backingFile: String?

    /** "deflate" or "zstd" */
    val compression: String

    override val size: Long

    private val clusterBits: Int
    private val l2Entries: Int
    private val l1: LongArray
    private val zstd: Boolean

    /** L2 tables by their file offset (access order: the least recently read goes first) */
    private val l2Cache = object : LinkedHashMap<Long, LongArray>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, LongArray>?) = size > L2_CACHE
    }

    /** the last compressed clusters read, by the file offset they start at */
    private val clusterCache = object : LinkedHashMap<Long, ByteArray>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?) = size > CLUSTER_CACHE
    }

    init {
        val head = ByteBuffer.allocate(HEADER_READ)
        src.read(0, head)
        val h = head.array()
        if (!probe(h)) throw bad("not a QCOW2 image")
        fun u32(o: Int) = (((h[o].toLong() and 255) shl 24) or ((h[o + 1].toLong() and 255) shl 16) or
            ((h[o + 2].toLong() and 255) shl 8) or (h[o + 3].toLong() and 255))
        fun u64(o: Int) = (u32(o) shl 32) or u32(o + 4)

        version = u32(4).toInt()
        if (version != 2 && version != 3) throw bad("unsupported QCOW2 version $version (2 and 3 are read)")
        val backingOff = u64(8)
        val backingLen = u32(16).toInt()
        clusterBits = u32(20).toInt()
        if (clusterBits < 9 || clusterBits > 21) throw bad("QCOW2 cluster size 2^$clusterBits is outside 512 B - 2 MiB")
        clusterSize = 1 shl clusterBits
        l2Entries = clusterSize / 8
        size = u64(24)
        if (size < 0) throw bad("QCOW2 virtual size is not valid")
        val crypt = u32(32).toInt()
        if (crypt != 0) throw bad(if (crypt == 2) "the QCOW2 image is LUKS-encrypted; decrypt or convert it first (qemu-img convert -O raw)"
            else "the QCOW2 image is encrypted; decrypt or convert it first (qemu-img convert -O raw)")
        val l1Size = u32(36)
        val l1Off = u64(40)

        var incompatible = 0L
        var compType = 0
        if (version >= 3) {
            incompatible = u64(72)
            val headerLength = u32(100).toInt()
            // bit 0 dirty, bit 1 corrupt (both are about the writer's bookkeeping, the tables are still read), bit 3 compression type
            if (incompatible and EXTERNAL_DATA != 0L) throw bad("the QCOW2 image keeps its data in an external data file; convert it first (qemu-img convert -O raw)")
            if (incompatible and EXTENDED_L2 != 0L) throw bad("the QCOW2 image uses extended L2 entries (sub-clusters); convert it first (qemu-img convert -O raw)")
            val unknown = incompatible and (DIRTY or CORRUPT or COMPRESSION_TYPE).inv()
            if (unknown != 0L) throw bad("the QCOW2 image needs features this reader does not know (0x${java.lang.Long.toHexString(unknown)})")
            if (incompatible and COMPRESSION_TYPE != 0L && headerLength > 104) compType = h[104].toInt() and 255
        }
        zstd = compType == 1
        if (compType > 1) throw bad("the QCOW2 image uses an unknown compression type ($compType)")
        compression = if (zstd) "zstd" else "deflate"

        backingFile = if (backingOff > 0 && backingLen in 1..MAX_BACKING_NAME) {
            val b = ByteBuffer.allocate(backingLen)
            src.read(backingOff, b)
            String(b.array(), Charsets.UTF_8)
        } else null

        // the active L1 table: ceil(size / bytes one L2 table maps) entries are needed
        val perL2 = clusterSize.toLong() * l2Entries
        val need = (size + perL2 - 1) / perL2
        if (l1Size < need) throw bad("the QCOW2 L1 table ($l1Size entries) is too small for a disk of $size bytes")
        if (need > MAX_L1) throw bad("the QCOW2 image is too large to read")
        val n = need.toInt()
        l1 = LongArray(n)
        if (n > 0) {
            if (l1Off <= 0) throw bad("the QCOW2 L1 table offset is not valid")
            // a file cut short (an interrupted download or copy) would otherwise read as an empty disk
            if (l1Off + n * 8L > src.size) throw bad("the QCOW2 file is truncated (its tables end after the end of the file)")
            val t = ByteBuffer.allocate(n * 8)
            src.read(l1Off, t)
            t.flip()
            for (i in 0 until n) l1[i] = t.getLong()
        }
    }

    private fun bad(msg: String) = LocalizedIOException(msg, 0)

    /** one-line description for the import log */
    fun describe(): String =
        "QCOW2 v$version, ${size shr 20} MB virtual, ${if (clusterSize >= 1024) "${clusterSize shr 10} KB" else "$clusterSize B"} clusters, $compression" + (if (backingFile != null) ", backing file $backingFile" else "")

    // ---------------------------------------------------------------------------------------------------------------- reading

    override fun read(pos: Long, dst: ByteBuffer) {
        var p = pos
        while (dst.hasRemaining()) {
            if (p < 0 || p >= size) { zeros(dst, dst.remaining()); return }
            val inCluster = (p and (clusterSize - 1).toLong()).toInt()
            val first = minOf(dst.remaining().toLong(), clusterSize - inCluster.toLong(), size - p).toInt()
            val cluster = p ushr clusterBits
            val e = entry(cluster)
            val n: Int
            when {
                e and COMPRESSED != 0L -> {
                    n = first
                    val data = compressed(e)
                    dst.put(data, inCluster, n)
                }
                isZero(e) -> { n = first; zeros(dst, n) }
                e and OFFSET_MASK == 0L -> { n = first; unallocated(p, dst, n) }
                else -> {
                    // allocated: clusters that follow each other in the file are read with one request
                    val host = (e and OFFSET_MASK) + inCluster
                    var len = first
                    var next = (cluster + 1)
                    var hostNext = (e and OFFSET_MASK) + clusterSize
                    while (len < dst.remaining() && (p + len) < size) {
                        val e2 = entry(next)
                        if (e2 and COMPRESSED != 0L || isZero(e2) || e2 and OFFSET_MASK != hostNext) break
                        len += minOf((dst.remaining() - len).toLong(), clusterSize.toLong(), size - (p + len)).toInt()
                        next++
                        hostNext += clusterSize
                    }
                    n = len
                    val lim = dst.limit()
                    dst.limit(dst.position() + n)
                    src.read(host, dst)
                    dst.limit(lim)
                }
            }
            p += n
        }
    }

    /** Version 3: bit 0 of a standard cluster descriptor says "reads as zeros" (even when an offset is there). */
    private fun isZero(e: Long) = version >= 3 && e and COMPRESSED == 0L && e and ZERO_FLAG != 0L

    private fun unallocated(pos: Long, dst: ByteBuffer, n: Int) {
        val b = backing
        if (b == null) { zeros(dst, n); return }
        val lim = dst.limit()
        dst.limit(dst.position() + n)
        b.read(pos, dst)
        dst.limit(lim)
    }

    /** The L2 entry of virtual cluster [cluster]: 0 when its L2 table is not allocated either. */
    private fun entry(cluster: Long): Long {
        val i = cluster / l2Entries
        if (i >= l1.size) return 0
        val l2 = l1[i.toInt()] and OFFSET_MASK
        if (l2 == 0L) return 0
        return l2Table(l2)[(cluster % l2Entries).toInt()]
    }

    private fun l2Table(off: Long): LongArray {
        synchronized(l2Cache) { l2Cache[off]?.let { return it } }
        val b = ByteBuffer.allocate(clusterSize)
        src.read(off, b)
        b.flip()
        val t = LongArray(l2Entries)
        for (i in t.indices) t[i] = b.getLong()
        synchronized(l2Cache) { l2Cache[off] = t }
        return t
    }

    /** The whole of a compressed cluster, inflated (or unzstd-ed). */
    private fun compressed(e: Long): ByteArray {
        // the descriptor: host offset in the low bits, the number of 512-byte sectors after the first one above it
        val shift = 62 - (clusterBits - 8)
        val offset = e and ((1L shl shift) - 1)
        val sectors = ((e ushr shift) and ((1L shl (clusterBits - 8)) - 1)) + 1
        val length = (sectors * 512 - (offset and 511)).toInt()
        synchronized(clusterCache) { clusterCache[offset]?.let { return it } }
        val comp = ByteArray(length)
        src.read(offset, ByteBuffer.wrap(comp))
        val out = ByteArray(clusterSize)
        var got = 0
        if (zstd) {
            ImageCodecs.open(ImageCodecs.Codec.ZSTD, ByteArrayInputStream(comp)).use { s ->
                while (got < out.size) { val k = s.read(out, got, out.size - got); if (k <= 0) break; got += k }
            }
        } else {
            val inf = Inflater(true)       // raw deflate, no zlib header
            try {
                inf.setInput(comp)
                while (got < out.size) {
                    val k = inf.inflate(out, got, out.size - got)
                    if (k == 0 && (inf.finished() || inf.needsInput() || inf.needsDictionary())) break
                    got += k
                }
            } catch (ex: DataFormatException) {
                throw IOException("QCOW2: a compressed cluster at 0x${java.lang.Long.toHexString(offset)} is damaged (${ex.message})")
            } finally { inf.end() }
        }
        if (got < out.size) throw IOException("QCOW2: a compressed cluster at 0x${java.lang.Long.toHexString(offset)} is damaged (only $got of ${out.size} bytes)")
        synchronized(clusterCache) { clusterCache[offset] = out }
        return out
    }

    private fun zeros(dst: ByteBuffer, n: Int) {
        var left = n
        while (left > 0) { val k = minOf(left, ZERO.size); dst.put(ZERO, 0, k); left -= k }
    }

    companion object {
        /** "QFI" and 0xfb */
        const val MAGIC = 0x514649fb

        private const val HEADER_READ = 512
        private const val L2_CACHE = 64
        private const val CLUSTER_CACHE = 8
        private const val MAX_L1 = 1L shl 22
        private const val MAX_BACKING_NAME = 1023

        private const val OFFSET_MASK = 0x00fffffffffffe00L
        private const val COMPRESSED = 1L shl 62
        private const val ZERO_FLAG = 1L

        private const val DIRTY = 1L
        private const val CORRUPT = 1L shl 1
        private const val EXTERNAL_DATA = 1L shl 2
        private const val COMPRESSION_TYPE = 1L shl 3
        private const val EXTENDED_L2 = 1L shl 4

        private val ZERO = ByteArray(64 * 1024)

        /** the first bytes of a file */
        fun probe(h: ByteArray): Boolean =
            h.size >= 72 && h[0] == 'Q'.code.toByte() && h[1] == 'F'.code.toByte() && h[2] == 'I'.code.toByte() && h[3] == 0xfb.toByte()

        fun probe(src: RandomSource): Boolean {
            if (src.size < 72) return false
            val b = ByteBuffer.allocate(72)
            src.read(0, b)
            return probe(b.array())
        }

        /** "system.qcow2" -> "system.img", "disk.img.qcow2" -> "disk.img": the name the raw disk is handled under (the name matchers look for .img) */
        fun rawName(name: String): String {
            val base = name.replace(Regex("(?i)\\.qcow2?$"), "")
            return if (base.endsWith(".img", true)) base else "$base.img"
        }
    }
}
