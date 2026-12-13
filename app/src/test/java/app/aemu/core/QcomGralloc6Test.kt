package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/**
 * Added for AEmulator Plus (2026-12-08): Android 6.0 (kernel 23) Qualcomm firmware (e.g. Samsung SM-G930U / msm8996)
 * running its own Qualcomm SurfaceFlinger needs the Qualcomm-handle-layout gralloc wrapper, otherwise byte +0x18 of
 * the default gralloc's handle (buffer byte size) is read as Qualcomm's private_handle_t::flags and hides every layer.
 */
class QcomGralloc6Test {
    private fun enginesDir(): File =
        listOf(File("src/main/assets/engines"), File("app/src/main/assets/engines")).first { it.isDirectory }

    @Test fun kernel23ShipsQcomGrallocAssets() {
        assertTrue(Kernel64.A6.qcomHandles)
        val dir = File(enginesDir(), "n64-23")
        val lib64 = File(dir, "system#lib64#libgralloc_qcom.so")
        val lib32 = File(dir, "system#lib#libgralloc_qcom.so")
        assertTrue("missing ${lib64.path}", lib64.isFile)
        assertTrue("missing ${lib32.path}", lib32.isFile)

        val d64 = lib64.readBytes()
        assertEquals(2, d64[4].toInt()) // ELFCLASS64
        assertEquals(183, ByteBuffer.wrap(d64).order(ByteOrder.LITTLE_ENDIAN).getShort(18).toInt() and 0xffff) // EM_AARCH64
        val s64 = String(d64, Charsets.ISO_8859_1)
        assertTrue(s64.contains("HMI\u0000"))
        assertTrue(s64.contains("libc.so\u0000"))
        assertTrue(s64.contains("libdl.so\u0000"))
        assertTrue(s64.contains("/system/lib64/libgralloc_rom.so\u0000"))

        val d32 = lib32.readBytes()
        assertEquals(1, d32[4].toInt()) // ELFCLASS32
        assertEquals(40, ByteBuffer.wrap(d32).order(ByteOrder.LITTLE_ENDIAN).getShort(18).toInt() and 0xffff) // EM_ARM
        val s32 = String(d32, Charsets.ISO_8859_1)
        assertTrue(s32.contains("HMI\u0000"))
        assertTrue(s32.contains("libc.so\u0000"))
        assertTrue(s32.contains("libdl.so\u0000"))
        assertTrue(s32.contains("/system/lib/libgralloc_rom.so\u0000"))
    }

    @Test fun qcomSurfaceFlingerDetection() {
        assertTrue(TreeFixer.isQcomSurfaceFlinger("\u007fELF..ExSurfaceFlinger..".toByteArray(Charsets.ISO_8859_1)))
        assertTrue(TreeFixer.isQcomSurfaceFlinger("\u007fELF..libqdutils.so\u0000..".toByteArray(Charsets.ISO_8859_1)))
        assertFalse(TreeFixer.isQcomSurfaceFlinger("\u007fELF..SurfaceFlinger..libui.so".toByteArray(Charsets.ISO_8859_1)))
        assertFalse(TreeFixer.isQcomSurfaceFlinger(null as ByteArray?))
    }

    @Test fun qcomSurfaceFlingerChecksActiveBitWidthOnly() {
        val root = Files.createTempDirectory("qcom-sf-test").toFile()
        try {
            val sf32 = File(root, "system/lib/libsurfaceflinger.so").apply { parentFile?.mkdirs() }
            val sf64 = File(root, "system/lib64/libsurfaceflinger.so").apply { parentFile?.mkdirs() }

            // 32-bit-only tree with Qualcomm SF -> detected
            sf32.writeBytes("\u007fELF..libqdutils.so\u0000".toByteArray(Charsets.ISO_8859_1))
            assertTrue(TreeFixer.isQcomSurfaceFlinger(root))

            // 64-bit tree where active 64-bit SF is AOSP engine SF, even though unused 32-bit firmware SF is Qualcomm -> NOT detected
            sf64.writeBytes("\u007fELF..SurfaceFlinger..libgui.so".toByteArray(Charsets.ISO_8859_1))
            assertFalse(TreeFixer.isQcomSurfaceFlinger(root))

            // 64-bit tree where active 64-bit SF is Qualcomm firmware SF -> detected
            sf64.writeBytes("\u007fELF..libqdutils.so\u0000".toByteArray(Charsets.ISO_8859_1))
            assertTrue(TreeFixer.isQcomSurfaceFlinger(root))
        } finally {
            root.deleteRecursively()
        }
    }
}
