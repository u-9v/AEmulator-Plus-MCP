/* Modified for AEmulator Plus, 2026-12-20: the scans for the start of a compressed kernel, an appended ramdisk or an initramfs cpio run in libaemuarc (Scan.find) instead of byte by byte in Kotlin. */
/* Modified for AEmulator Super Plus, 2026-10-11: Sony ELF boot images. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.importer

import app.aemu.core.LegacyFirmware
import app.aemu.archive.ArcStreams
import app.aemu.archive.Scan
import app.aemu.core.VmSettings
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater

/**
 * Достаёт рамдиск (init.rc, default.prop, sbin/…) из boot.img любого производителя:
 *  - стандартный заголовок "ANDROID!" (Google, HTC, Sony, MIUI, CM…), с MTK-заголовком рамдиска;
 *  - Samsung zImage со встроенным initramfs (2.2–4.x: в .tar из Odin лежит zImage/boot.img без "ANDROID!").
 */
object BootImage {
    // Sunset: bound untrusted decompression, including embedded Samsung kernels.
    private const val MAX_DECODED = 128 * 1024 * 1024
    /** The stream starts a compressed kernel can have inside a zImage. */
    private const val COMPRESSED_SIGS = Scan.GZIP or Scan.LZMA or Scan.XZ

    /**
     * Memory ceiling for the LZMA / XZ decoders, in KiB (the unit of the xz-java constructors). The decoder needs the stream's
     * dictionary plus ~100 KiB of tables, so a limit of exactly 64 MiB rejected every kernel packed with `lzma -9` (64 MiB
     * dictionary, e.g. CyanogenMod 3.0.x kernels for the i9100): MemoryLimitException, swallowed by the callers, and the boot
     * image looked like it had no ramdisk. 160 MiB admits those and still refuses a hostile header asking for gigabytes.
     */
    private const val CODEC_LIMIT_KIB = 160 * 1024
    private fun lzmaStream(d: ByteArray): InputStream = ArcStreams.lzma(ByteArrayInputStream(d))
    private fun xzStream(d: ByteArray): InputStream = ArcStreams.xz(ByteArrayInputStream(d))
    private fun InputStream.bounded(): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(65536)
        while (true) {
            val n = read(buf)
            if (n < 0) break
            require(out.size().toLong() + n <= MAX_DECODED) { "Boot ramdisk is too large" }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
    data class CpioEntry(val name: String, val mode: Int, val data: ByteArray)

    /**
     * HTC S-ON devices ship boot_signed.img / recovery_signed.img: a 256-byte RSA signature followed by the
     * ordinary "ANDROID!" image. Returns the image without it, or the input unchanged.
     */
    fun stripHtcSignature(img: ByteArray): ByteArray {
        if (img.size < 264) return img
        fun at(o: Int) = String(img, o, 8, Charsets.ISO_8859_1) == "ANDROID!"
        return if (!at(0) && at(256)) img.copyOfRange(256, img.size) else img
    }

    /**
     * Header version of a GKI-era boot image: 3 or 4, or 0 for the legacy v0-v2 layout. Android 13+ devices (GKI 2.0) ship
     * `boot` as kernel only (ramdisk_size 0, the ramdisk is in init_boot / vendor_boot). The v3/v4 header is not the old one:
     * kernel_size @8, ramdisk_size @12, os_version @16, header_size @20, header_version @40, a fixed 4096 byte page.
     * (Read with the legacy offsets, ramdisk_size would be os_version and the page size 0.)
     */
    private fun gkiVersion(img: ByteArray, bb: ByteBuffer): Int {
        if (img.size < 4096 || String(img, 0, 8, Charsets.ISO_8859_1) != "ANDROID!") return 0
        val version = bb.getInt(40)
        val headerSize = bb.getInt(20)
        return if ((version == 3 || version == 4) && headerSize in 1024..4096) version else 0
    }

    /** An "ANDROID!" image that carries a kernel but no ramdisk at all (GKI `boot`: the ramdisk lives in init_boot). */
    fun isKernelOnly(raw: ByteArray): Boolean {
        val img = stripHtcSignature(raw)
        if (img.size < 64 || String(img, 0, 8, Charsets.ISO_8859_1) != "ANDROID!") return false
        val bb = ByteBuffer.wrap(img).order(ByteOrder.LITTLE_ENDIAN)
        val kernelSize = bb.getInt(8).toLong() and 0xffffffffL
        val gki = gkiVersion(img, bb)
        val ramdiskSize = (if (gki != 0) bb.getInt(12) else bb.getInt(16)).toLong() and 0xffffffffL
        return kernelSize > 0 && ramdiskSize == 0L
    }

    /**
     * A partition dump of a v3/v4 image is padded with zeros up to the partition size (64 MiB for `boot`): cut it back to what the
     * header declares (header + kernel + ramdisk + boot signature, 4096 aligned). Anything else is returned unchanged.
     */
    fun trimmed(raw: ByteArray): ByteArray {
        val img = stripHtcSignature(raw)
        val bb = ByteBuffer.wrap(img).order(ByteOrder.LITTLE_ENDIAN)
        val gki = gkiVersion(img, bb)
        if (gki == 0) return raw
        fun align(n: Long) = (n + 4095L) / 4096L * 4096L
        val kernel = bb.getInt(8).toLong() and 0xffffffffL
        val ramdisk = bb.getInt(12).toLong() and 0xffffffffL
        val signature = if (gki >= 4 && img.size >= 1584) bb.getInt(1580).toLong() and 0xffffffffL else 0L
        val end = 4096L + align(kernel) + align(ramdisk) + align(signature)
        return if (end in 4097L until img.size.toLong()) img.copyOf(end.toInt()) else img
    }

    /**
     * For a kernel-only GKI image (header v3 / v4, no ramdisk): the bytes [trimmed] would keep, read from the first 4096
     * bytes in [head], so the partition's padding need not be loaded at all. Null for any other image.
     */
    fun kernelOnlyLength(head: ByteArray): Long? {
        if (head.size < 4096) return null
        val bb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        val gki = gkiVersion(head, bb)
        fun u(o: Int) = bb.getInt(o).toLong() and 0xffffffffL
        if (gki == 0 || u(8) == 0L || u(12) != 0L) return null
        fun align(n: Long) = (n + 4095L) / 4096L * 4096L
        return 4096L + align(u(8)) + align(if (gki >= 4) u(1580) else 0L)
    }

    /**
     * How many bytes from the start of an "ANDROID!" image hold its header, kernel and ramdisk, read from the header
     * in [head] (at least 44 bytes); null when [head] is no such header. A partition dump is padded far past this.
     */
    fun ramdiskEnd(head: ByteArray): Long? {
        if (head.size < 44 || String(head, 0, 8, Charsets.ISO_8859_1) != "ANDROID!") return null
        val bb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        fun u(o: Int) = bb.getInt(o).toLong() and 0xffffffffL
        val gki = u(40).let { it == 3L || it == 4L } && u(20) in 1024L..4096L
        val page = if (gki) 4096L else u(36).let { if (it in 2048L..131072L) it else 2048L }
        fun align(n: Long) = (n + page - 1) / page * page
        return page + align(u(8)) + align(u(if (gki) 12 else 16))
    }

    fun ramdisk(raw: ByteArray): List<CpioEntry>? {
        val img = stripHtcSignature(raw)
        val bb = ByteBuffer.wrap(img).order(ByteOrder.LITTLE_ENDIAN)
        if (gkiVersion(img, bb) != 0) {
            val kernelSize = bb.getInt(8).toLong() and 0xffffffffL
            val ramdiskSize = bb.getInt(12).toLong() and 0xffffffffL
            val off = 4096L + (kernelSize + 4095L) / 4096L * 4096L
            if (ramdiskSize < 6 || off + ramdiskSize > img.size) return null
            return cpio(decompress(img.copyOfRange(off.toInt(), (off + ramdiskSize).toInt())) ?: return null)
        }
        if (img.size > 64 && String(img, 0, 8, Charsets.ISO_8859_1) == "ANDROID!") {
            val kernelSize = bb.getInt(8).toLong() and 0xffffffffL
            val ramdiskSize = bb.getInt(16).toLong() and 0xffffffffL
            val pageSize = bb.getInt(36).let { if (it in 2048..131072) it else 2048 }
            val kPages = (kernelSize + pageSize - 1) / pageSize
            var off = (1 + kPages) * pageSize
            var len = ramdiskSize
            if (len < 4 || off + len > img.size) return null
            // MediaTek: перед сжатым рамдиском 512 байт своего заголовка
            if (bb.getInt(off.toInt()) == 0x58881688) { off += 512; len -= 512 }
            if (len < 6) return null
            val rd = img.copyOfRange(off.toInt(), (off + len).toInt())
            return cpio(decompress(rd) ?: return null)
        }
        // Sony kernel.sin / fotakernel.sin (2010-2013 Xperia): an ELF whose segments are the kernel and the ramdisk
        if (img.size > 64 && img[0] == 0x7f.toByte() && String(img, 1, 3, Charsets.ISO_8859_1) == "ELF") fromElf(img)?.let { return it }
        // иначе — zImage со встроенным initramfs
        return fromZImage(img) ?: fromAppendedRamdisk(img)
    }

    /**
     * Early Android kernels (HTC Sooner, OMAP, Linux 2.6.18-2.6.22) with no "ANDROID!" header: the boot partition is
     * the kernel followed by a gzip-compressed newc cpio, found by scanning for a gzip stream that holds init.rc.
     */
    private fun fromAppendedRamdisk(img: ByteArray): List<CpioEntry>? {
        var at = 0
        while (true) {
            val i = Scan.find(img, at, img.size - 16, Scan.GZIP)
            if (i < 0) break
            at = i + 1
            val entries = runCatching {
                val d = gunzipLenient(img.copyOfRange(i, img.size))
                if (d.size > 6 && String(d, 0, 6, Charsets.ISO_8859_1) == "070701") cpio(d) else null
            }.getOrNull()
            if (entries != null && holdsInitScript(entries)) return entries
        }
        return null
    }

    /**
     * True if [entries] hold an init script: /init.rc, or the pre-1.0 /etc/init.rc, which counts only if it is written in
     * the old block syntax (env { } startup { } service { }): a modern initramfs has an /etc, but no such file.
     */
    fun holdsInitScript(entries: List<CpioEntry>): Boolean = entries.any { e ->
        when (e.name.removePrefix("./").trimStart('/')) {
            "init.rc" -> true
            "etc/init.rc" -> LegacyFirmware.isLegacyInitRc(String(e.data, Charsets.ISO_8859_1))
            else -> false
        }
    }

    /**
     * The ramdisk partition of the 2007 HTC Sooner (mtdblock5 of a NAND dump): a 4 byte little endian length, then a gzip
     * stream of that length holding a newc cpio with /etc/init.rc in the old block syntax; the rest of the partition is
     * erased flash. The same stream without the length (a ramdisk.gz cut out of a dump) is read too. Null if [raw] is
     * neither, or the archive holds no init script.
     */
    fun legacyRamdisk(raw: ByteArray): List<CpioEntry>? {
        for (off in intArrayOf(4, 0)) {
            if (raw.size < off + 32) continue
            if (raw[off] != 0x1f.toByte() || raw[off + 1] != 0x8b.toByte() || raw[off + 2] != 0x08.toByte()) continue
            var end = raw.size
            if (off == 4) {
                val n = ByteBuffer.wrap(raw, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt().toLong() and 0xffffffffL
                if (n < 32 || n > raw.size - 4L) continue
                end = (4 + n).toInt()
            }
            val d = runCatching { gunzipLenient(raw.copyOfRange(off, end)) }.getOrNull() ?: continue
            if (d.size < 6 || String(d, 0, 6, Charsets.ISO_8859_1) != "070701") continue
            val entries = runCatching { cpio(d) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: continue
            if (holdsInitScript(entries)) return entries
        }
        return null
    }

    /** The program segment of a Sony ELF boot image that holds a (compressed) cpio with init.rc. */
    private fun fromElf(img: ByteArray): List<CpioEntry>? {
        val bb = ByteBuffer.wrap(img).order(if (img[5].toInt() == 2) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN)
        val is64 = img[4].toInt() == 2
        val phOff = if (is64) bb.getLong(0x20) else bb.getInt(0x1C).toLong() and 0xffffffffL
        val phSize = bb.getShort(if (is64) 0x36 else 0x2A).toInt() and 0xffff
        val phNum = bb.getShort(if (is64) 0x38 else 0x2C).toInt() and 0xffff
        if (phSize < (if (is64) 56 else 32) || phNum == 0 || phOff < 0 || phOff + phSize.toLong() * phNum > img.size) return null
        var fallback: List<CpioEntry>? = null
        for (i in 0 until phNum) {
            val ph = (phOff + i.toLong() * phSize).toInt()
            val off = if (is64) bb.getLong(ph + 8) else bb.getInt(ph + 4).toLong() and 0xffffffffL
            val len = if (is64) bb.getLong(ph + 32) else bb.getInt(ph + 16).toLong() and 0xffffffffL
            if (len < 6 || off < 0 || off + len > img.size) continue
            val seg = img.copyOfRange(off.toInt(), (off + len).toInt())
            val entries = runCatching { decompress(seg)?.let { cpio(it) } }.getOrNull() ?: continue
            if (entries.any { it.name == "init.rc" }) return entries
            if (fallback == null && entries.isNotEmpty()) fallback = nestedBoot(entries)
        }
        return fallback
    }

    private fun fromZImage(img: ByteArray): List<CpioEntry>? {
        // ищем сжатое ядро внутри zImage: gzip (большинство), LZMA/XZ (i9100 и др. кастомные ядра)
        // the scan for the next stream start runs in libaemuarc (Scan); the same three signatures as before
        var at = 0
        while (true) {
            val i = Scan.find(img, at, img.size - 6, COMPRESSED_SIGS).also { at = it + 1 }
            if (i < 0) break
            val kind = Scan.kindAt(img, i, COMPRESSED_SIGS)
            val gz = kind == Scan.GZIP
            val lz = kind == Scan.LZMA
            val kernel = runCatching {
                val tail = img.copyOfRange(i, img.size)
                when {
                    gz -> gunzipLenient(tail)
                    lz -> lzmaLenient(tail)
                    else -> xzStream(tail).use { it.bounded() }
                }
            }.getOrNull() ?: continue
            if (kernel.size < 1_000_000) continue
            findCpio(kernel)?.let { return it }
        }
        return null
    }

    /** LZMA без размера в заголовке может кончаться мусором — берём, сколько распаковалось. */
    private fun lzmaLenient(d: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        runCatching {
            lzmaStream(d).use { s ->
                val buf = ByteArray(1 shl 16)
                while (true) { val n = s.read(buf); if (n < 0) break; require(out.size().toLong() + n <= MAX_DECODED); out.write(buf, 0, n) }
            }
        }
        return out.toByteArray()
    }

    /**
     * Двухступенчатые рамдиски Samsung (i9100/i9300 на CM/Omni/MIUI): во встроенном initramfs лежит
     * только загрузчик, а настоящий рамдиск — вложенный архив stage1/boot.cpio, sbin/ramdisk.cpio…
     */
    private fun nestedBoot(entries: List<CpioEntry>): List<CpioEntry>? {
        val cand = entries.filter { e ->
            val n = e.name.substringAfterLast('/')
            (n.startsWith("boot") || n.startsWith("ramdisk")) && (n.endsWith(".cpio") || n.contains(".cpio."))
        }
        for (e in cand) {
            val inner = decompress(e.data) ?: continue
            val list = runCatching { cpio(inner) }.getOrNull() ?: continue
            if (list.any { it.name == "init.rc" }) return list
        }
        return null
    }

    /** initramfs внутри распакованного ядра: несжатый cpio или gzip/lzma с cpio. */
    private fun findCpio(k: ByteArray): List<CpioEntry>? {
        var at = 0
        while (true) {
            // the next "070701" or gzip start, found natively (a kernel is tens of MB, nearly all of it neither)
            val i = Scan.find(k, at, k.size - 6, Scan.CPIO or Scan.GZIP)
            if (i < 0) break
            at = i + 1
            if (Scan.kindAt(k, i, Scan.CPIO) != 0) {
                val entries = runCatching { cpio(k.copyOfRange(i, k.size)) }.getOrNull()
                if (entries != null && entries.any { it.name == "init.rc" }) return entries
                if (entries != null) nestedBoot(entries)?.let { return it }
            } else {
                val inner = runCatching { gunzipLenient(k.copyOfRange(i, minOf(k.size, i + 64 * 1024 * 1024))) }.getOrNull()
                if (inner != null && inner.size > 6 && String(inner, 0, 6) == "070701") {
                    val entries = runCatching { cpio(inner) }.getOrNull()
                    if (entries != null && entries.any { it.name == "init.rc" }) return entries
                    if (entries != null) nestedBoot(entries)?.let { return it }
                }
            }
        }
        return null
    }

    fun decompress(d: ByteArray): ByteArray? {
        if (d.size < 6) return null
        return runCatching {
            when {
                d[0] == 0x1f.toByte() && d[1] == 0x8b.toByte() -> gunzipLenient(d)
                d[0] == 0x5d.toByte() && d[1] == 0x00.toByte() -> lzmaStream(d).use { it.bounded() }
                d[0] == 0xfd.toByte() && String(d, 1, 4) == "7zXZ" -> xzStream(d).use { it.bounded() }
                d[0] == 0x02.toByte() && d[1] == 0x21.toByte() && d[2] == 0x4c.toByte() -> Lz4Legacy.decode(d)
                String(d, 0, 6) == "070701" -> d
                else -> null
            }
        }.getOrNull()
    }

    /** gzip, который не падает на мусоре после конца потока (частый случай в boot.img). */
    fun gunzipLenient(d: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        try {
            ArcStreams.gzip(ByteArrayInputStream(d)).use { g ->
                val b = ByteArray(65536)
                while (true) { val n = g.read(b); if (n < 0) break; require(out.size().toLong() + n <= MAX_DECODED); out.write(b, 0, n) }
            }
        } catch (e: Exception) {
            if (e is IllegalArgumentException) throw e
            if (out.size() == 0) {
                // сырой deflate после 10-байтного заголовка
                val inf = Inflater(true)
                inf.setInput(d, 10, d.size - 10)
                val b = ByteArray(65536)
                try {
                    while (!inf.finished()) { val n = inf.inflate(b); if (n == 0) break; require(out.size().toLong() + n <= MAX_DECODED); out.write(b, 0, n) }
                } finally { inf.end() }
            }
        }
        return out.toByteArray()
    }

    fun cpio(d: ByteArray): List<CpioEntry> {
        val out = ArrayList<CpioEntry>()
        var off = 0
        while (off + 110 <= d.size) {
            val m = String(d, off, 6, Charsets.ISO_8859_1)
            if (m != "070701" && m != "070702") break
            fun hex(i: Int) = String(d, off + 6 + i * 8, 8, Charsets.ISO_8859_1).toLong(16)
            val mode = hex(1).toInt()
            val fileSizeLong = hex(6)
            val nameSizeLong = hex(11)
            require(fileSizeLong in 0..MAX_DECODED.toLong() && nameSizeLong in 1..4096)
            val fileSize = fileSizeLong.toInt()
            val nameSize = nameSizeLong.toInt()
            val nameStart = off + 110
            require(nameStart.toLong() + nameSize <= d.size && d[nameStart + nameSize - 1] == 0.toByte())
            val name = String(d, nameStart, maxOf(0, nameSize - 1), Charsets.UTF_8)
            var dataStart = nameStart + nameSize
            dataStart = (dataStart + 3) and 3.inv()
            if (name == "TRAILER!!!") break
            require(dataStart.toLong() + fileSize <= d.size) { "Truncated ramdisk" }
            var data = d.copyOfRange(dataStart, dataStart + fileSize)
            // The kernel's gen_init_cpio (Samsung zImage initramfs) stores a symlink target with its trailing NUL
            // counted in the payload size; the NUL is not part of the target and made checkLink reject the link.
            if ((mode and 0xF000) == 0xA000) {
                var end = data.size
                while (end > 0 && data[end - 1] == 0.toByte()) end--
                if (end != data.size) data = data.copyOfRange(0, end)
            }
            out.add(CpioEntry(name.removePrefix("./").trimStart('/'), mode, data))
            off = (dataStart + fileSize + 3) and 3.inv()
        }
        return out
    }

    fun readAll(i: InputStream): ByteArray = i.readBytes()

    // ---- kernel version banner ("Linux version ...") ----

    /** The parsed linux_banner of a kernel; every part is already cleaned for [VmSettings]. */
    data class KernelBanner(val release: String, val user: String, val host: String, val compiler: String,
                            val build: String, val flags: String, val date: String)

    private val BANNER = Regex("""^Linux version (\S+)(?: \(([^()@\s]+)@([^()\s]+)\))?(?: \((.*)\))? #(\d+)\s*(.*)$""")
    private val BANNER_DATE = Regex("""\b(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun) \w{3} +\d+ [\d:]+ .*$""")

    /** First "Linux version <digit>..." line of [d], or null. */
    private fun findBannerLine(d: ByteArray): String? {
        val key = "Linux version ".toByteArray(Charsets.ISO_8859_1)
        var i = 0
        val last = d.size - key.size - 3
        while (i <= last) {
            if (d[i] == key[0]) {
                var k = 1
                while (k < key.size && d[i + k] == key[k]) k++
                if (k == key.size && d[i + key.size] in '0'.code.toByte()..'9'.code.toByte()) {
                    var e = i
                    while (e < d.size && e - i < 512 && d[e] != 0.toByte() && d[e] != '\n'.code.toByte()) e++
                    return String(d, i, e - i, Charsets.ISO_8859_1).trim().takeIf { it.length > 20 }
                }
            }
            i++
        }
        return null
    }

    /** linux_banner of the kernel inside a boot image / zImage / Sony ELF: plain text first, then inside the compressed payload. */
    fun kernelBanner(raw: ByteArray): KernelBanner? {
        val img = stripHtcSignature(raw)
        var from = 0; var to = img.size
        if (img.size > 64 && String(img, 0, 8, Charsets.ISO_8859_1) == "ANDROID!") {
            val bb = ByteBuffer.wrap(img).order(ByteOrder.LITTLE_ENDIAN)
            val kernelSize = bb.getInt(8).toLong() and 0xffffffffL
            val pageSize = if (gkiVersion(img, bb) != 0) 4096 else bb.getInt(36).let { if (it in 2048..131072) it else 2048 }
            if (kernelSize > 0 && pageSize + kernelSize <= img.size) { from = pageSize; to = (pageSize + kernelSize).toInt() }
        }
        val kernel = img.copyOfRange(from, to)
        val line = findBannerLine(kernel) ?: findBannerInCompressed(kernel) ?: return null
        return parseBanner(line)
    }

    private fun findBannerInCompressed(img: ByteArray): String? {
        var tries = 0
        var at = 0
        while (true) {
            val i = Scan.find(img, at, img.size - 6, COMPRESSED_SIGS).also { at = it + 1 }
            if (i < 0) break
            val kind = Scan.kindAt(img, i, COMPRESSED_SIGS)
            val gz = kind == Scan.GZIP
            val lz = kind == Scan.LZMA
            if (++tries > 64) return null
            val k = runCatching {
                val tail = img.copyOfRange(i, img.size)
                when {
                    gz -> gunzipLenient(tail)
                    lz -> lzmaLenient(tail)
                    else -> xzStream(tail).use { it.bounded() }
                }
            }.getOrNull() ?: continue
            if (k.size < 500_000) continue
            findBannerLine(k)?.let { return it }
        }
        return null
    }

    fun parseBanner(line: String): KernelBanner? {
        // not cleanKernel(): its 120-character cap cuts real banners (130-180 characters) before the build date
        val l = VmSettings.cleanBanner(line).trim()
        val m = BANNER.find(l)
        if (m == null) {
            val rel = Regex("""^Linux version (\S+)""").find(l)?.groupValues?.get(1) ?: return null
            return KernelBanner(VmSettings.cleanToken(rel, VmSettings.KERNEL_MAX), "", "", "", "", "", "")
        }
        val (rel, user, host, cc, build, rest) = m.destructured
        val date = BANNER_DATE.find(rest)?.value ?: ""
        val flags = if (date.isEmpty()) rest else rest.removeSuffix(date)
        return KernelBanner(
            VmSettings.cleanToken(rel, VmSettings.KERNEL_MAX), VmSettings.cleanToken(user, VmSettings.TOKEN_MAX),
            VmSettings.cleanToken(host, 64), VmSettings.cleanCompiler(cc), build.take(6),
            VmSettings.cleanText(flags, 40), VmSettings.cleanText(date, 40))
    }

    /**
     * [s] with the kernel version of [boot] filled in. Settings the user already customized are never touched;
     * returns [s] unchanged when the image has no readable banner.
     */
    fun withKernelBanner(s: VmSettings, boot: ByteArray): VmSettings {
        if (VmSettings.kernelCustom(s)) return s
        val b = runCatching { kernelBanner(boot) }.getOrNull() ?: return s
        return s.copy(kernel = b.release, kernelUser = b.user, kernelHost = b.host, kernelCompiler = b.compiler,
            kernelBuild = b.build, kernelFlags = b.flags, kernelDate = b.date)
    }
}

/**
 * LZ4 legacy (`lz4 -l`, magic 02 21 4C 18): ramdisks / initramfs of some 4.x kernels, and `*.lz4` files written with `-l`.
 * Decoded by libaemuarc (native/archive/src/c_lz4l.c; a Java fallback runs on a plain JVM). Like [BootImage.gunzipLenient], a stream
 * that goes bad after some blocks (trailing data behind it, a cut last block) gives what was decoded; one that yields nothing throws.
 */
object Lz4Legacy {
    private const val MAX_DECODED = 128 * 1024 * 1024

    fun decode(d: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        try {
            ArcStreams.lz4Legacy(ByteArrayInputStream(d)).use { s ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    require(out.size().toLong() + n <= MAX_DECODED) { "Boot ramdisk is too large" }
                    out.write(buf, 0, n)
                }
            }
        } catch (e: java.io.IOException) {
            if (out.size() == 0) throw e
        }
        return out.toByteArray()
    }
}
