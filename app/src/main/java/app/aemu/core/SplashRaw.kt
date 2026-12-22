/* Added for AEmulator Plus, 2026-12-18: MediaTek logo.bin and framebuffer dumps as splash pictures (no Android types, so it runs in JVM tests). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** A decoded picture: opaque ARGB pixels, row by row. */
internal class RawPicture(val width: Int, val height: Int, val argb: IntArray)

/**
 * The two kinds of splash partition that carry no picture format of their own:
 *
 * - MediaTek's logo.bin: a header of 512 bytes (magic 0x58881688 and the name "logo", then an extension header 0x58891689 that
 *   gives the header's size), the number of logos, the size of the data, the offsets of the logos, and each logo as a zlib
 *   stream of a raw framebuffer. There is no width or height in it: the screen's geometry is worked out from the byte count.
 *   The first logo is the boot picture; the charging screens, the digits and the fastboot picture follow.
 * - a plain framebuffer dump (RGB565, BGR888 or BGRA_8888) of a screen.
 */
internal object SplashRaw {
    const val MTK_MAGIC = 0x58881688
    const val MTK_EXT_MAGIC = 0x58891689
    private const val MAX_SIDE = 4096
    private const val MIN_SIDE = 160
    /** The most that one logo is inflated to. */
    private const val MAX_INFLATED = 64 shl 20

    /** What an MTK logo.bin is looked for by: the magic of its header. */
    fun isMtkLogo(d: ByteArray) = d.size > 512 && le32(d, 0) == MTK_MAGIC

    fun le32(d: ByteArray, at: Int) =
        (d[at].toInt() and 255) or ((d[at + 1].toInt() and 255) shl 8) or ((d[at + 2].toInt() and 255) shl 16) or ((d[at + 3].toInt() and 255) shl 24)

    /** The size of the partition header: the extension header says so, else the 512 bytes every dump seen has. */
    private fun headerSize(d: ByteArray): Int {
        if (d.size > 0x38 && le32(d, 0x30) == MTK_EXT_MAGIC) {
            val size = le32(d, 0x34)
            if (size in 0x40..0x10000 && size % 4 == 0 && size < d.size) return size
        }
        return 512
    }

    /**
     * The boot picture of an MTK logo.bin, with or without the partition header: the first logo whose size gives a screen. Offsets
     * count from the start of the logo table (the usual), or from the end of its offset list; the first offset tells which.
     */
    fun mtkLogo(d: ByteArray): RawPicture? {
        val base = if (isMtkLogo(d)) headerSize(d) else 0
        if (d.size < base + 12) return null
        val count = le32(d, base)
        val total = le32(d, base + 4)
        if (count !in 1..1024 || total <= 0 || base.toLong() + 8 + 4L * count > d.size) return null
        val tableEnd = 8 + 4 * count
        val offsets = IntArray(count) { le32(d, base + 8 + 4 * it) }
        val dataStart = base + tableEnd
        val rel = if (offsets[0] >= tableEnd) base else dataStart
        val end = if (base.toLong() + total in dataStart.toLong()..d.size.toLong()) base + total else d.size
        for (i in 0 until count) {
            if (offsets[i] < 0 || i + 1 < count && offsets[i + 1] < 0) continue
            val from = rel + offsets[i]
            val to = if (i + 1 < count) rel + offsets[i + 1] else end
            if (from < dataStart || to <= from || to > d.size) continue
            val raw = inflate(d, from, to - from) ?: continue
            // the container vouches that this is a picture, so a rougher one is accepted than for a bare dump
            framebuffer(raw, MTK_ROUGHNESS)?.let { return it }
        }
        return null
    }

    private fun inflate(d: ByteArray, at: Int, len: Int): ByteArray? {
        val inf = Inflater()
        return try {
            inf.setInput(d, at, len)
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(1 shl 16)
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                if (out.size() + n > MAX_INFLATED) return null
                out.write(buf, 0, n)
            }
            if (!inf.finished()) null else out.toByteArray().takeIf { it.isNotEmpty() }
        } catch (e: DataFormatException) { null } finally { inf.end() }
    }

    /** Sizes of known screens (portrait), tried first. */
    private val KNOWN_SIZES = listOf(
        240 to 320, 240 to 400, 320 to 480, 480 to 800, 480 to 854, 540 to 960, 600 to 1024, 720 to 1280, 768 to 1280,
        800 to 1280, 1080 to 1920, 1200 to 1920, 1440 to 2560,
    )
    private val COMMON_WIDTHS = setOf(240, 320, 360, 400, 480, 540, 600, 640, 720, 768, 800, 1080, 1152, 1200, 1280, 1440, 1600, 1920, 2160, 2400, 2560)

    /** Mean difference (0..255) between neighbouring pixels up to which a bare dump counts as a picture; noise is near 85. */
    private const val DUMP_ROUGHNESS = 30.0
    private const val MTK_ROUGHNESS = 80.0

    private class Candidate(val width: Int, val height: Int, val bpp: Int, val known: Boolean) {
        var score = 0.0
    }

    /**
     * A raw framebuffer of any size that fits the screen of a phone or tablet: its byte count is split into every width, height and
     * pixel size (2 = RGB565, 3 = BGR888, 4 = BGRA_8888) that divides it, and the split whose neighbouring pixels differ least wins: a
     * picture read with the wrong width is torn into diagonal bands, one read with the wrong pixel size has stripes. Null when no
     * split is smooth enough ([maxRoughness]) to be a picture, as for a file that is no framebuffer.
     */
    fun framebuffer(d: ByteArray, maxRoughness: Double = DUMP_ROUGHNESS): RawPicture? {
        if (d.size < MIN_SIDE * MIN_SIDE * 2) return null
        val candidates = ArrayList<Candidate>()
        for (bpp in intArrayOf(4, 3, 2)) {
            if (d.size % bpp != 0) continue
            val pixels = d.size / bpp
            for (w in MIN_SIDE..MAX_SIDE) {
                if (pixels % w != 0) continue
                val h = pixels / w
                if (h !in MIN_SIDE..MAX_SIDE) continue
                if (maxOf(w, h).toDouble() / minOf(w, h) > 2.6) continue
                candidates.add(Candidate(w, h, bpp, KNOWN_SIZES.any { it.first == w && it.second == h }))
            }
        }
        if (candidates.isEmpty()) return null
        for (c in candidates) {
            // small additions that settle a tie between splits of an even picture: a known screen, a portrait one, a usual width, 4 bytes a pixel
            val prior = (if (c.known) 0.0 else 0.5) + (if (c.height >= c.width) 0.0 else 0.5) +
                (if (c.width in COMMON_WIDTHS) 0.0 else 0.5) + (when (c.bpp) { 4 -> 0.0; 3 -> 0.2; else -> 0.4 })
            c.score = roughness(d, c.width, c.height, c.bpp) + prior
        }
        val best = candidates.minByOrNull { it.score } ?: return null
        if (!best.known && best.score > maxRoughness) return null
        return decode(d, best.width, best.height, best.bpp)
    }

    private fun pixel(d: ByteArray, i: Int, bpp: Int): Int {
        if (bpp == 2) {
            val v = (d[i].toInt() and 255) or ((d[i + 1].toInt() and 255) shl 8)
            val r = v shr 11; val g = (v shr 5) and 63; val b = v and 31
            return -0x1000000 or (((r shl 3) or (r shr 2)) shl 16) or (((g shl 2) or (g shr 4)) shl 8) or ((b shl 3) or (b shr 2))
        }
        return -0x1000000 or ((d[i + 2].toInt() and 255) shl 16) or ((d[i + 1].toInt() and 255) shl 8) or (d[i].toInt() and 255)
    }

    private fun distance(a: Int, b: Int) =
        (Math.abs((a shr 16 and 255) - (b shr 16 and 255)) + Math.abs((a shr 8 and 255) - (b shr 8 and 255)) + Math.abs((a and 255) - (b and 255))) / 3

    /** The mean difference between a pixel and its right and lower neighbour, over up to 48 rows. For 4 bytes a pixel, a varying alpha byte counts against the split. */
    private fun roughness(d: ByteArray, w: Int, h: Int, bpp: Int): Double {
        val rows = minOf(h - 1, 48)
        var sum = 0L
        var n = 0L
        var odd = 0L
        val alpha = if (bpp == 4) d[3] else 0
        for (k in 0 until rows) {
            val y = (k.toLong() * (h - 1) / rows).toInt()
            val row = y * w * bpp
            val below = row + w * bpp
            for (x in 0 until w) {
                val at = row + x * bpp
                val p = pixel(d, at, bpp)
                if (x + 1 < w) { sum += distance(p, pixel(d, at + bpp, bpp)); n++ }
                sum += distance(p, pixel(d, below + x * bpp, bpp)); n++
                if (bpp == 4 && d[at + 3] != alpha) odd++
            }
        }
        if (n == 0L) return Double.MAX_VALUE
        return sum.toDouble() / n + if (bpp == 4) 60.0 * odd / (n / 2) else 0.0
    }

    private fun decode(d: ByteArray, w: Int, h: Int, bpp: Int): RawPicture {
        val px = IntArray(w * h) { pixel(d, it * bpp, bpp) }
        return RawPicture(w, h, px)
    }
}
