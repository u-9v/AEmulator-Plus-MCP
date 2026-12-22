package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class QcomComposerExtnTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun writeFile(root: File, rel: String, bytes: ByteArray): File {
        val f = File(root, rel)
        f.parentFile?.mkdirs()
        f.writeBytes(bytes)
        return f
    }

    /** Minimal ELF64 little-endian shared object carrying a single DT_NEEDED entry for [needed]. */
    private fun minimalElf64WithNeeded(needed: String): ByteArray {
        val str = ("\u0000" + needed + "\u0000").toByteArray(Charsets.US_ASCII)
        val ehdrSize = 64
        val phdrSize = 56
        val phoff = ehdrSize
        val phnum = 2 // PT_LOAD, PT_DYNAMIC
        val dynOff = ehdrSize + phnum * phdrSize
        val dynSize = 3 * 16 // DT_STRTAB, DT_NEEDED, DT_NULL
        val strOff = dynOff + dynSize
        val total = strOff + str.size

        val b = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        // ELF64 header
        b.put(0x7f); b.put('E'.code.toByte()); b.put('L'.code.toByte()); b.put('F'.code.toByte())
        b.put(2) // ELFCLASS64
        b.put(1) // ELFDATA2LSB
        b.put(1) // EV_CURRENT
        b.putShort(16, 3) // ET_DYN
        b.putShort(18, 183.toShort()) // EM_AARCH64
        b.putInt(20, 1) // EV_CURRENT
        b.putLong(32, phoff.toLong())
        b.putShort(52, ehdrSize.toShort())
        b.putShort(54, phdrSize.toShort())
        b.putShort(56, phnum.toShort())

        // PT_LOAD covering the whole file at vaddr 0
        b.putInt(phoff, 1)
        b.putInt(phoff + 4, 5)
        b.putLong(phoff + 8, 0L)
        b.putLong(phoff + 16, 0L)
        b.putLong(phoff + 24, 0L)
        b.putLong(phoff + 32, total.toLong())
        b.putLong(phoff + 40, total.toLong())
        b.putLong(phoff + 48, 0x1000L)

        // PT_DYNAMIC
        val ph1 = phoff + phdrSize
        b.putInt(ph1, 2)
        b.putInt(ph1 + 4, 6)
        b.putLong(ph1 + 8, dynOff.toLong())
        b.putLong(ph1 + 16, dynOff.toLong())
        b.putLong(ph1 + 24, dynOff.toLong())
        b.putLong(ph1 + 32, dynSize.toLong())
        b.putLong(ph1 + 40, dynSize.toLong())
        b.putLong(ph1 + 48, 8L)

        // .dynamic entries
        b.putLong(dynOff, 5L); b.putLong(dynOff + 8, strOff.toLong()) // DT_STRTAB
        b.putLong(dynOff + 16, 1L); b.putLong(dynOff + 24, 1L)       // DT_NEEDED -> offset 1
        b.putLong(dynOff + 32, 0L); b.putLong(dynOff + 40, 0L)       // DT_NULL

        // .dynstr
        System.arraycopy(str, 0, b.array(), strOff, str.size)
        return b.array()
    }

    /** Minimal ELF32 little-endian shared object carrying a single DT_NEEDED entry for [needed]. */
    private fun minimalElf32WithNeeded(needed: String): ByteArray {
        val str = ("\u0000" + needed + "\u0000").toByteArray(Charsets.US_ASCII)
        val ehdrSize = 52
        val phdrSize = 32
        val phoff = ehdrSize
        val phnum = 2 // PT_LOAD, PT_DYNAMIC
        val dynOff = ehdrSize + phnum * phdrSize
        val dynSize = 3 * 8
        val strOff = dynOff + dynSize
        val total = strOff + str.size

        val b = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        b.put(0x7f); b.put('E'.code.toByte()); b.put('L'.code.toByte()); b.put('F'.code.toByte())
        b.put(1) // ELFCLASS32
        b.put(1) // ELFDATA2LSB
        b.put(1) // EV_CURRENT
        b.putShort(16, 3) // ET_DYN
        b.putShort(18, 40) // EM_ARM
        b.putInt(20, 1)
        b.putInt(28, phoff)
        b.putShort(40, ehdrSize.toShort())
        b.putShort(42, phdrSize.toShort())
        b.putShort(44, phnum.toShort())

        // PT_LOAD
        b.putInt(phoff, 1)
        b.putInt(phoff + 4, 0)
        b.putInt(phoff + 8, 0)
        b.putInt(phoff + 12, 0)
        b.putInt(phoff + 16, total)
        b.putInt(phoff + 20, total)
        b.putInt(phoff + 24, 5)
        b.putInt(phoff + 28, 0x1000)

        // PT_DYNAMIC
        val ph1 = phoff + phdrSize
        b.putInt(ph1, 2)
        b.putInt(ph1 + 4, dynOff)
        b.putInt(ph1 + 8, dynOff)
        b.putInt(ph1 + 12, dynOff)
        b.putInt(ph1 + 16, dynSize)
        b.putInt(ph1 + 20, dynSize)
        b.putInt(ph1 + 24, 6)
        b.putInt(ph1 + 28, 4)

        b.putInt(dynOff, 5); b.putInt(dynOff + 4, strOff)
        b.putInt(dynOff + 8, 1); b.putInt(dynOff + 12, 1)
        b.putInt(dynOff + 16, 0); b.putInt(dynOff + 20, 0)

        System.arraycopy(str, 0, b.array(), strOff, str.size)
        return b.array()
    }

    @Test
    fun parksBothAbisWhenEngineComposerIsPresentAndNotDtNeeded() {
        val root = tmp.newFolder()
        writeFile(root, "vendor/bin/hw/android.hardware.graphics.composer@2.1-service", byteArrayOf(1))
        val extn64 = writeFile(root, "system/system_ext/lib64/libcomposerextn.qti.so", byteArrayOf(2))
        val extn32 = writeFile(root, "system/system_ext/lib/libcomposerextn.qti.so", byteArrayOf(3))
        // dlopen string reference (not DT_NEEDED) must not block parking
        writeFile(root, "system/lib64/libsurfaceflinger.so", "dlopen libcomposerextn.qti.so".toByteArray(Charsets.US_ASCII))

        val moved = TreeFixer.parkQcomComposerExtn(root)

        assertEquals(2, moved)
        assertFalse(extn64.exists())
        assertFalse(extn32.exists())
        assertTrue(File(root, "system/.aemu-parked/system#system_ext#lib64#libcomposerextn.qti.so").isFile)
        assertTrue(File(root, "system/.aemu-parked/system#system_ext#lib#libcomposerextn.qti.so").isFile)
    }

    @Test
    fun skipsParkingWithoutEngineComposer() {
        val root = tmp.newFolder()
        val extn64 = writeFile(root, "system/system_ext/lib64/libcomposerextn.qti.so", byteArrayOf(2))

        val moved = TreeFixer.parkQcomComposerExtn(root)

        assertEquals(0, moved)
        assertTrue(extn64.isFile)
    }

    @Test
    fun keepsAbiListedInDtNeeded() {
        val root = tmp.newFolder()
        writeFile(root, "vendor/bin/hw/android.hardware.graphics.composer@2.1-service", byteArrayOf(1))
        val extn64 = writeFile(root, "system/system_ext/lib64/libcomposerextn.qti.so", byteArrayOf(2))
        val extn32 = writeFile(root, "system/system_ext/lib/libcomposerextn.qti.so", byteArrayOf(3))
        writeFile(root, "system/lib64/libsurfaceflinger.so", minimalElf64WithNeeded("libcomposerextn.qti.so"))
        val logs = ArrayList<String>()

        val moved = TreeFixer.parkQcomComposerExtn(root) { logs += it }

        assertEquals(1, moved)
        assertTrue(extn64.isFile)
        assertFalse(extn32.exists())
        assertTrue(logs.any { it.contains("lib64/libcomposerextn.qti.so: kept") })
    }

    @Test
    fun keeps32BitAbiListedInDtNeeded() {
        val root = tmp.newFolder()
        writeFile(root, "vendor/bin/hw/android.hardware.graphics.composer@2.1-service", byteArrayOf(1))
        val extn32 = writeFile(root, "system/system_ext/lib/libcomposerextn.qti.so", byteArrayOf(3))
        writeFile(root, "system/lib/libsurfaceflinger.so", minimalElf32WithNeeded("libcomposerextn.qti.so"))

        val moved = TreeFixer.parkQcomComposerExtn(root)

        assertEquals(0, moved)
        assertTrue(extn32.isFile)
    }
}
