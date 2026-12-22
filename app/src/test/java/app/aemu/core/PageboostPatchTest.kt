package app.aemu.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.Adler32
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A tiny dex with Pageboost.DelayedInitPageboost()V and optional Pageboost$PageboostHandler.handleMessage()V. */
class PageboostPatchTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun mutf(s: String): ByteArray = ByteArrayOutputStream().apply { write(s.length); write(s.toByteArray(Charsets.UTF_8)); write(0) }.toByteArray()

    /** [cls] is the class' descriptor, [method] its method name, [mark] the helper method string (null leaves it out). */
    private fun dex(
        cls: String = PageboostPatch.CLASS_DESC,
        method: String = PageboostPatch.METHOD,
        mark: String? = PageboostPatch.MARK,
    ): ByteArray {
        val strings = listOfNotNull("V", cls, method, mark)
        val hdr = 0x70
        val typeIdsOff = hdr + (4 * strings.size)
        val protoIdsOff = typeIdsOff + (4 * 2)
        val methodIdsOff = protoIdsOff + 12
        val classDefsOff = methodIdsOff + 8
        val dataOff = classDefsOff + 32
        val strData = strings.map { mutf(it) }
        val strOffs = ArrayList<Int>(); var o = dataOff
        for (sd in strData) { strOffs += o; o += sd.size }
        val classDataOff = o
        val classDataLen = 8
        val codeOff = (classDataOff + classDataLen + 3) and 3.inv()
        require(codeOff < 1 shl 14)
        val total = codeOff + 20
        val b = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        b.put("dex\n035\u0000".toByteArray(Charsets.US_ASCII))
        b.putInt(32, total); b.putInt(36, hdr); b.putInt(40, 0x12345678)
        b.putInt(56, strings.size); b.putInt(60, hdr); b.putInt(64, 2); b.putInt(68, typeIdsOff); b.putInt(72, 1); b.putInt(76, protoIdsOff)
        b.putInt(88, 1); b.putInt(92, methodIdsOff); b.putInt(96, 1); b.putInt(100, classDefsOff); b.putInt(104, total - dataOff); b.putInt(108, dataOff)
        for ((i, so) in strOffs.withIndex()) b.putInt(hdr + 4 * i, so)
        b.putInt(typeIdsOff, 1); b.putInt(typeIdsOff + 4, 0)
        b.putInt(protoIdsOff, 0); b.putInt(protoIdsOff + 4, 1); b.putInt(protoIdsOff + 8, 0)
        b.putShort(methodIdsOff, 0); b.putShort(methodIdsOff + 2, 0); b.putInt(methodIdsOff + 4, 2)
        b.putInt(classDefsOff, 0); b.putInt(classDefsOff + 4, 1); b.putInt(classDefsOff + 8, -1); b.putInt(classDefsOff + 16, -1); b.putInt(classDefsOff + 24, classDataOff)
        var p = dataOff; for (sd in strData) { b.position(p); b.put(sd); p += sd.size }
        b.position(classDataOff)
        b.put(0); b.put(0); b.put(0); b.put(1)
        b.put(0); b.put(1); b.put((codeOff and 0x7f or 0x80).toByte()); b.put((codeOff ushr 7).toByte())
        b.putShort(codeOff, 1); b.putShort(codeOff + 2, 1); b.putShort(codeOff + 4, 0); b.putShort(codeOff + 6, 0); b.putInt(codeOff + 8, 0)
        b.putInt(codeOff + 12, 2)
        b.put(codeOff + 16, 0x12); b.put(codeOff + 17, 0); b.put(codeOff + 18, 0x0e); b.put(codeOff + 19, 0)
        val d = b.array()
        DexTools.fixHeader(d)
        return d
    }

    private fun headerValid(d: ByteArray): Boolean {
        val ck = (0..3).fold(0) { a, k -> a or ((d[8 + k].toInt() and 255) shl (8 * k)) }
        return Adler32().apply { update(d, 12, d.size - 12) }.value.toInt() == ck &&
            MessageDigest.getInstance("SHA-1").digest(d.copyOfRange(32, d.size)).contentEquals(d.copyOfRange(12, 32))
    }

    private fun firstInsn(d: ByteArray, cls: String = PageboostPatch.CLASS_DESC, method: String = PageboostPatch.METHOD): Int {
        val x = DexTools.Dex(d)
        return DexTools.methodCode(x, method, cls, voidOnly = true)!![0] + 16
    }

    @Test fun fixtureIsValid() { assertTrue(headerValid(dex())); firstInsn(dex()) }

    @Test fun delayedInitReturnsAtOnce() {
        val d = dex(); val at = firstInsn(d)
        assertEquals(0x12, d[at].toInt())
        assertEquals(WatchdogPatch.Outcome.PATCHED, PageboostPatch.patchDex(d).outcome)
        assertEquals(0x0e, d[at].toInt()); assertEquals(0, d[at + 1].toInt())
        assertTrue(headerValid(d))
    }

    @Test fun handlerHandleMessageReturnsAtOnce() {
        val d = dex(cls = PageboostPatch.HANDLER_CLASS_DESC, method = PageboostPatch.HANDLER_METHOD, mark = null)
        val at = firstInsn(d, cls = PageboostPatch.HANDLER_CLASS_DESC, method = PageboostPatch.HANDLER_METHOD)
        assertEquals(0x12, d[at].toInt())
        assertEquals(WatchdogPatch.Outcome.PATCHED, PageboostPatch.patchDex(d).outcome)
        assertEquals(0x0e, d[at].toInt()); assertEquals(0, d[at + 1].toInt())
        assertTrue(headerValid(d))
        assertEquals(WatchdogPatch.Outcome.ALREADY, PageboostPatch.patchDex(d).outcome)
    }

    @Test fun secondRunIsAlready() {
        val d = dex(); PageboostPatch.patchDex(d)
        assertEquals(WatchdogPatch.Outcome.ALREADY, PageboostPatch.patchDex(d).outcome)
    }

    @Test fun withoutMarkIsUnexpectedAndUntouched() {
        val d = dex(mark = null); val before = d.clone()
        assertEquals(WatchdogPatch.Outcome.UNEXPECTED, PageboostPatch.patchDex(d).outcome)
        assertArrayEquals(before, d)
    }

    @Test fun otherClassIsAbsent() {
        val d = dex(cls = "Lcom/android/server/SomethingElse;"); val before = d.clone()
        assertEquals(WatchdogPatch.Outcome.ABSENT, PageboostPatch.patchDex(d).outcome)
        assertArrayEquals(before, d)
    }

    @Test fun otherFilesAreAbsent() = assertEquals(WatchdogPatch.Outcome.ABSENT, PageboostPatch.patchDex(ByteArray(300)).outcome)

    private fun jar(stored: Boolean, extra: String? = null): File {
        val f = tmp.newFile()
        ZipOutputStream(f.outputStream()).use { z ->
            val d1 = dex()
            val e1 = ZipEntry("classes.dex")
            if (stored) { e1.method = ZipEntry.STORED; e1.size = d1.size.toLong(); e1.compressedSize = d1.size.toLong(); e1.crc = CRC32().apply { update(d1) }.value }
            z.putNextEntry(e1); z.write(d1); z.closeEntry()
            val d2 = dex(cls = PageboostPatch.HANDLER_CLASS_DESC, method = PageboostPatch.HANDLER_METHOD, mark = null)
            val e2 = ZipEntry("classes2.dex")
            if (stored) { e2.method = ZipEntry.STORED; e2.size = d2.size.toLong(); e2.compressedSize = d2.size.toLong(); e2.crc = CRC32().apply { update(d2) }.value }
            z.putNextEntry(e2); z.write(d2); z.closeEntry()
            z.putNextEntry(ZipEntry("META-INF/MANIFEST.MF")); z.write((extra ?: "Manifest-Version: 1.0\n").toByteArray()); z.closeEntry()
        }
        return f
    }

    private fun roundTrip(stored: Boolean) {
        val f = jar(stored); val bak = File(f.path + ".orig"); val stock = f.readBytes()
        assertEquals(WatchdogPatch.Outcome.PATCHED, PageboostPatch.patchJar(f, bak).outcome)
        assertArrayEquals(stock, bak.readBytes())
        ZipFile(f).use { z ->
            val e1 = z.getEntry("classes.dex")
            assertEquals(stored, e1.method == ZipEntry.STORED)
            val d1 = z.getInputStream(e1).readBytes()
            assertTrue(headerValid(d1)); assertEquals(0x0e, d1[firstInsn(d1)].toInt())
            val e2 = z.getEntry("classes2.dex")
            assertEquals(stored, e2.method == ZipEntry.STORED)
            val d2 = z.getInputStream(e2).readBytes()
            assertTrue(headerValid(d2))
            assertEquals(0x0e, d2[firstInsn(d2, PageboostPatch.HANDLER_CLASS_DESC, PageboostPatch.HANDLER_METHOD)].toInt())
        }
        assertEquals(WatchdogPatch.Outcome.ALREADY, PageboostPatch.patchJar(f, bak).outcome)
    }

    @Test fun storedJar() = roundTrip(stored = true)
    @Test fun deflatedJar() = roundTrip(stored = false)

    @Test fun watchdogComposition_recognisesPageboostOnlyAndRejectsOtherEdits() {
        val f = jar(true); val stock = File(f.path + ".orig")
        assertEquals(
            WatchdogPatch.Outcome.PATCHED,
            WatchdogPatch.patchJar(f, stock) { WatchdogPatch.patchDex(it, watchdog = false, perm = false, pageboost = true) }.outcome,
        )
        assertTrue(WatchdogPatch.isStockPlusPatch(f, stock, watchdog = false, perm = false, pageboost = true))
        assertTrue(WatchdogPatch.isStockPlusPatch(f, stock, watchdog = false, perm = true, pageboost = true))
        val other = jar(true, extra = "Manifest-Version: 1.0\nX-Other-Edit: 1\n")
        WatchdogPatch.patchJar(other, null) { WatchdogPatch.patchDex(it, watchdog = false, perm = false, pageboost = true) }
        assertFalse(WatchdogPatch.isStockPlusPatch(other, stock, watchdog = false, perm = false, pageboost = true))
        assertFalse(WatchdogPatch.isStockPlusPatch(stock, stock, watchdog = false, perm = false, pageboost = true))
        assertFalse(File(f.parentFile, f.name + ".aemu-chk").exists())
    }

    /** Builds a DEX 041 container with two logical dexes: Pageboost in slice 0, PageboostHandler in slice 1. */
    private fun container041(): Triple<ByteArray, Int, Int> {
        fun buildLogical(
            headerOff: Int,
            containerSize: Int,
            strings: List<String>,
        ): ByteArray {
            val hdr = 0x78
            val typeIdsOff = headerOff + hdr + (4 * strings.size)
            val protoIdsOff = typeIdsOff + (4 * 2)
            val methodIdsOff = protoIdsOff + 12
            val classDefsOff = methodIdsOff + 8
            val dataOff = classDefsOff + 32
            val strData = strings.map { mutf(it) }
            val strOffs = ArrayList<Int>(); var o = dataOff
            for (sd in strData) { strOffs += o; o += sd.size }
            val classDataOff = o
            val classDataLen = 8
            val codeOff = (classDataOff + classDataLen + 3) and 3.inv()
            require(codeOff < 1 shl 14)
            val sliceSize = codeOff + 20 - headerOff
            val b = ByteBuffer.allocate(sliceSize).order(ByteOrder.LITTLE_ENDIAN)
            b.put("dex\n041\u0000".toByteArray(Charsets.US_ASCII))
            b.putInt(32, sliceSize); b.putInt(36, hdr); b.putInt(40, 0x12345678)
            b.putInt(56, strings.size); b.putInt(60, headerOff + hdr); b.putInt(64, 2); b.putInt(68, typeIdsOff)
            b.putInt(72, 1); b.putInt(76, protoIdsOff)
            b.putInt(88, 1); b.putInt(92, methodIdsOff); b.putInt(96, 1); b.putInt(100, classDefsOff)
            b.putInt(104, 0); b.putInt(108, 0)
            b.putInt(112, containerSize); b.putInt(116, headerOff)
            for ((i, so) in strOffs.withIndex()) b.putInt(hdr + 4 * i, so)
            b.putInt(typeIdsOff - headerOff, 1); b.putInt(typeIdsOff - headerOff + 4, 0)
            b.putInt(protoIdsOff - headerOff, 0); b.putInt(protoIdsOff - headerOff + 4, 1); b.putInt(protoIdsOff - headerOff + 8, 0)
            b.putShort(methodIdsOff - headerOff, 0); b.putShort(methodIdsOff - headerOff + 2, 0); b.putInt(methodIdsOff - headerOff + 4, 2)
            b.putInt(classDefsOff - headerOff, 0); b.putInt(classDefsOff - headerOff + 4, 1)
            b.putInt(classDefsOff - headerOff + 8, -1); b.putInt(classDefsOff - headerOff + 16, -1)
            b.putInt(classDefsOff - headerOff + 24, classDataOff)
            var p = dataOff - headerOff; for (sd in strData) { b.position(p); b.put(sd); p += sd.size }
            b.position(classDataOff - headerOff)
            b.put(0); b.put(0); b.put(0); b.put(1)
            b.put(0); b.put(1); b.put((codeOff and 0x7f or 0x80).toByte()); b.put((codeOff ushr 7).toByte())
            val c = codeOff - headerOff
            b.putShort(c, 1); b.putShort(c + 2, 1); b.putShort(c + 4, 0); b.putShort(c + 6, 0); b.putInt(c + 8, 0)
            b.putInt(c + 12, 2)
            b.put(c + 16, 0x12); b.put(c + 17, 0); b.put(c + 18, 0x0e); b.put(c + 19, 0)
            return b.array()
        }

        val s0 = listOf("V", PageboostPatch.CLASS_DESC, PageboostPatch.METHOD, PageboostPatch.MARK)
        val s1 = listOf("V", PageboostPatch.HANDLER_CLASS_DESC, PageboostPatch.HANDLER_METHOD)
        val dummy0 = buildLogical(0, 0, s0)
        val dummy1 = buildLogical(dummy0.size, 0, s1)
        val total = dummy0.size + dummy1.size
        val part0 = buildLogical(0, total, s0)
        val part1 = buildLogical(part0.size, total, s1)
        val out = ByteArray(total)
        System.arraycopy(part0, 0, out, 0, part0.size)
        System.arraycopy(part1, 0, out, part0.size, part1.size)
        DexTools.fixHeader(out)
        return Triple(out, part0.size, part1.size)
    }

    private fun sliceValid(d: ByteArray, off: Int, end: Int): Boolean {
        val ck = (0..3).fold(0) { a, k -> a or ((d[off + 8 + k].toInt() and 255) shl (8 * k)) }
        return Adler32().apply { update(d, off + 12, end - off - 12) }.value.toInt() == ck &&
            MessageDigest.getInstance("SHA-1").digest(d.copyOfRange(off + 32, end)).contentEquals(d.copyOfRange(off + 12, off + 32))
    }

    @Test fun dex041ContainerPatchesBothSlicesAndPreservesPerSliceChecksums() {
        val (d, size0, size1) = container041()
        assertTrue(sliceValid(d, 0, size0))
        assertTrue(sliceValid(d, size0, size0 + size1))
        assertEquals(listOf(0 to size0, size0 to size0 + size1), DexTools.containerSlices(d))

        assertEquals(WatchdogPatch.Outcome.PATCHED, PageboostPatch.patchDex(d).outcome)

        assertTrue(sliceValid(d, 0, size0))
        assertTrue(sliceValid(d, size0, size0 + size1))
        val at0 = DexTools.methodCode(DexTools.Dex(d, 0), PageboostPatch.METHOD, PageboostPatch.CLASS_DESC, voidOnly = true)!![0] + 16
        val at1 = DexTools.methodCode(DexTools.Dex(d, size0), PageboostPatch.HANDLER_METHOD, PageboostPatch.HANDLER_CLASS_DESC, voidOnly = true)!![0] + 16
        assertEquals(0x0e, d[at0].toInt()); assertEquals(0, d[at0 + 1].toInt())
        assertEquals(0x0e, d[at1].toInt()); assertEquals(0, d[at1 + 1].toInt())
        assertEquals(WatchdogPatch.Outcome.ALREADY, PageboostPatch.patchDex(d).outcome)
    }
}
