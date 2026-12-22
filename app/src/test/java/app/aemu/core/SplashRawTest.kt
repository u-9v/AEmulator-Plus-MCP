/* Added for AEmulator Plus, 2026-12-18. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.util.zip.Deflater

class SplashRawTest {
    /** White, a red ellipse, black bars and a soft gradient: what a boot logo looks like to a smoothness test. Opaque ARGB. */
    private fun picture(w: Int, h: Int): IntArray = IntArray(w * h) { i ->
        val x = i % w
        val y = i / w
        val dx = (x - w / 2).toDouble() / (w / 4)
        val dy = (y - h / 2).toDouble() / (h / 10)
        when {
            dx * dx + dy * dy < 1.0 -> 0xFFFF0840.toInt()
            y > h * 9 / 10 && (x / 12) % 2 == 0 && y < h * 95 / 100 -> 0xFF000000.toInt()
            y < h / 5 -> 0xFF000000.toInt() or (200 + 50 * x / w shl 16) or (200 + 50 * y / h shl 8) or 255
            else -> 0xFFFFFFFF.toInt()
        }
    }

    private fun encode(px: IntArray, bpp: Int): ByteArray {
        val out = ByteArray(px.size * bpp)
        for ((i, p) in px.withIndex()) {
            val r = p shr 16 and 255; val g = p shr 8 and 255; val b = p and 255
            when (bpp) {
                4 -> { out[i * 4] = b.toByte(); out[i * 4 + 1] = g.toByte(); out[i * 4 + 2] = r.toByte(); out[i * 4 + 3] = 0xFF.toByte() }
                3 -> { out[i * 3] = b.toByte(); out[i * 3 + 1] = g.toByte(); out[i * 3 + 2] = r.toByte() }
                else -> {
                    val v = ((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)
                    out[i * 2] = v.toByte(); out[i * 2 + 1] = (v shr 8).toByte()
                }
            }
        }
        return out
    }

    /** What a 565 pixel reads back as. */
    private fun through565(p: Int): Int {
        val r = p shr 19 and 31; val g = p shr 10 and 63; val b = p shr 3 and 31
        return -0x1000000 or (((r shl 3) or (r shr 2)) shl 16) or (((g shl 2) or (g shr 4)) shl 8) or ((b shl 3) or (b shr 2))
    }

    private fun zlib(data: ByteArray): ByteArray {
        val d = Deflater(6)
        d.setInput(data); d.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1 shl 16)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        d.end()
        return out.toByteArray()
    }

    private fun le(n: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    /** An MTK logo.bin of [logos] (zlib streams are made here). [tableRelative]: offsets count from the end of the offset list. */
    private fun logoBin(vararg logos: ByteArray, header: Boolean = true, tableRelative: Boolean = false, padTo: Int = 4096): ByteArray {
        val packed = logos.map { zlib(it) }
        val tableEnd = 8 + 4 * packed.size
        val out = ByteArrayOutputStream()
        val total = tableEnd + packed.sumOf { it.size }
        if (header) {
            val h = ByteArray(512) { 0xFF.toByte() }
            le(MtkConst.MAGIC).copyInto(h, 0)
            le(total).copyInto(h, 4)
            h.fill(0, 8, 0x28)
            "logo".toByteArray().copyInto(h, 8)
            le(MtkConst.EXT_MAGIC).copyInto(h, 0x30)
            le(512).copyInto(h, 0x34)
            out.write(h)
        }
        out.write(le(packed.size)); out.write(le(total))
        var at = if (tableRelative) 0 else tableEnd
        for (p in packed) { out.write(le(at)); at += p.size }
        for (p in packed) out.write(p)
        while (out.size() % padTo != 0) out.write(0xFF)
        return out.toByteArray()
    }

    private object MtkConst { const val MAGIC = 0x58881688; const val EXT_MAGIC = 0x58891689 }

    private fun assertDecodes(expected: IntArray, w: Int, h: Int, got: RawPicture?) {
        assertNotNull(got)
        assertEquals("width", w, got!!.width)
        assertEquals("height", h, got.height)
        assertArrayEquals(expected, got.argb)
    }

    @Test fun magicIsTheLittleEndianWordOfTheHeader() {
        // "88 16 88 58" on disk, as in a real logo.bin
        val d = ByteArray(1024).also { it[0] = 0x88.toByte(); it[1] = 0x16; it[2] = 0x88.toByte(); it[3] = 0x58 }
        assertTrue(SplashRaw.isMtkLogo(d))
        assertFalse(SplashRaw.isMtkLogo(ByteArray(1024).also { it[0] = 0x58; it[1] = 0x88.toByte(); it[2] = 0x16; it[3] = 0x88.toByte() }))
    }

    @Test fun bootPictureOfAnMtkLogoBinWhoseSizeIsNotInAnyTable() {
        // 720 x 1576 x 4: the geometry of the itel logo.bin this was written for
        val px = picture(720, 1576)
        val bin = logoBin(encode(px, 4), encode(picture(720, 1576).reversedArray(), 4), ByteArray(4480) { (it % 7).toByte() })
        assertDecodes(px, 720, 1576, SplashRaw.mtkLogo(bin))
    }

    @Test fun unusualGeometryIsWorkedOutFromTheByteCount() {
        val px = picture(600, 1200)
        assertDecodes(px, 600, 1200, SplashRaw.mtkLogo(logoBin(encode(px, 4))))
    }

    @Test fun rgb565AndBgr888Logos() {
        val a = picture(480, 800)
        assertDecodes(IntArray(a.size) { through565(a[it]) }, 480, 800, SplashRaw.mtkLogo(logoBin(encode(a, 2))))
        val b = picture(540, 960)
        assertDecodes(b, 540, 960, SplashRaw.mtkLogo(logoBin(encode(b, 3))))
    }

    @Test fun withoutThePartitionHeader() {
        val px = picture(720, 1280)
        assertDecodes(px, 720, 1280, SplashRaw.mtkLogo(logoBin(encode(px, 4), header = false)))
    }

    @Test fun offsetsFromTheEndOfTheOffsetList() {
        val px = picture(540, 960)
        assertDecodes(px, 540, 960, SplashRaw.mtkLogo(logoBin(encode(px, 4), encode(px, 4), tableRelative = true)))
    }

    @Test fun anUnreadableFirstLogoIsSkipped() {
        val px = picture(720, 1280)
        val junk = ByteArray(5000) { (it * 31).toByte() }
        assertDecodes(px, 720, 1280, SplashRaw.mtkLogo(logoBin(junk, encode(px, 4))))
    }

    @Test fun notAnMtkLogo() {
        assertNull(SplashRaw.mtkLogo(ByteArray(0)))
        assertNull(SplashRaw.mtkLogo(ByteArray(4096)))
        // a plausible count and size, but no zlib behind it
        val fake = ByteArray(8192).also { le(3).copyInto(it, 0); le(8000).copyInto(it, 4); le(20).copyInto(it, 8); le(300).copyInto(it, 12); le(900).copyInto(it, 16) }
        assertNull(SplashRaw.mtkLogo(fake))
    }

    @Test fun aFramebufferDumpOfAnySize() {
        val px = picture(720, 1576)
        assertDecodes(px, 720, 1576, SplashRaw.framebuffer(encode(px, 4)))
        val known = picture(480, 854)
        assertDecodes(known, 480, 854, SplashRaw.framebuffer(encode(known, 3)))
    }

    @Test fun noiseIsNoPicture() {
        val noise = ByteArray(720 * 1576 * 4).also { Random(7).nextBytes(it) }
        assertNull(SplashRaw.framebuffer(noise))
        assertNull(SplashRaw.framebuffer(ByteArray(1000)))
    }
}
