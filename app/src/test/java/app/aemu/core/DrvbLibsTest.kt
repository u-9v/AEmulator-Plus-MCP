package app.aemu.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

/** Where libmtk_drvb.so is looked for: Android 7 MediaTek firmware keeps it in system/vendor/lib, behind the /vendor symlink. */
class DrvbLibsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun lib(root: File, path: String): File =
        File(root, path).also { it.parentFile.mkdirs(); it.writeBytes(byteArrayOf(0x7f, 'E'.code.toByte())) }

    private fun names(root: File) = ElfPatch.findDrvbLibs(root).map { it.relativeTo(root).path }

    @Test fun systemLib() {
        val root = tmp.newFolder()
        lib(root, "system/lib/libmtk_drvb.so")
        assertEquals(listOf("system/lib/libmtk_drvb.so"), names(root))
    }

    @Test fun vendorLibBehindSymlinkIsFoundOnce() {
        val root = tmp.newFolder()
        lib(root, "system/vendor/lib/libmtk_drvb.so")
        Files.createSymbolicLink(File(root, "vendor").toPath(), Paths.get("system/vendor"))
        assertEquals(listOf("system/vendor/lib/libmtk_drvb.so"), names(root))
    }

    @Test fun lib64IsReturned() {
        // 2026-12-20: a 64-bit zygote / system_server loads system/vendor/lib64/libmtk_drvb.so, and drvbAlwaysAnswer has an A64 form
        val root = tmp.newFolder()
        lib(root, "system/vendor/lib64/libmtk_drvb.so")
        assertEquals(listOf("system/vendor/lib64/libmtk_drvb.so"), names(root))
    }

    @Test fun noLibrary() {
        assertTrue(names(tmp.newFolder()).isEmpty())
    }

    @Test fun answerRoutineRefusesA64BitLibrary() {
        val f = tmp.newFile("libmtk_drvb.so")
        val d = ByteArray(64); d[0] = 0x7f; d[1] = 'E'.code.toByte(); d[2] = 'L'.code.toByte(); d[3] = 'F'.code.toByte()
        d[4] = 2; d[18] = 183.toByte() // ELFCLASS64, EM_AARCH64
        f.writeBytes(d)
        assertNull(ElfPatch.drvbAlwaysAnswer(f))
        assertArrayEquals(d, f.readBytes()) // nothing written
    }
    // ---- AArch64 answer routine (added 2026-12-20) -------------------------------------------------------------------------------

    /** A minimal AArch64 ELF64 with one PT_LOAD and a .dynsym naming the three functions; [checkSize] is the size of sec_drv_base_check. */
    private fun a64Lib(checkSize: Int = 0x80, withRespond: Boolean = true): ByteArray {
        val names = listOf("sec_drv_base_check" to 0x400, "mtk_drvb_respond_prepare" to 0x500, "mtk_drvb_respond" to 0x600)
            .filter { withRespond || it.first != "mtk_drvb_respond" }
        val d = java.nio.ByteBuffer.allocate(0x7c0).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        d.put(0, 0x7f); d.put(1, 'E'.code.toByte()); d.put(2, 'L'.code.toByte()); d.put(3, 'F'.code.toByte()); d.put(4, 2); d.put(5, 1)
        d.putShort(16, 3); d.putShort(18, 183); d.putLong(32, 0x40); d.putLong(40, 0x700)
        d.putShort(52, 64); d.putShort(54, 56); d.putShort(56, 1); d.putShort(58, 64); d.putShort(60, 3)
        d.putInt(0x40, 1); d.putInt(0x44, 5); d.putLong(0x48, 0); d.putLong(0x50, 0); d.putLong(0x58, 0); d.putLong(0x60, 0x7c0); d.putLong(0x68, 0x7c0)
        var str = 1; var sym = 0x200 + 24
        for ((n, va) in names) {
            n.toByteArray().forEachIndexed { i, c -> d.put(0x100 + str + i, c) }
            d.putInt(sym, str); d.put(sym + 4, 0x12); d.putShort(sym + 6, 1); d.putLong(sym + 8, va.toLong())
            d.putLong(sym + 16, if (n == "sec_drv_base_check") checkSize.toLong() else 0x20)
            str += n.length + 1; sym += 24
        }
        val symSize = 24L * (names.size + 1)
        d.putInt(0x700 + 64 + 4, 11); d.putLong(0x700 + 64 + 24, 0x200); d.putLong(0x700 + 64 + 32, symSize); d.putInt(0x700 + 64 + 40, 2); d.putLong(0x700 + 64 + 56, 24)
        d.putInt(0x700 + 128 + 4, 3); d.putLong(0x700 + 128 + 24, 0x100); d.putLong(0x700 + 128 + 32, str.toLong())
        // what the earlier "return 0" pass left at the entry of the check
        d.putInt(0x400, 0xd2800000.toInt()); d.putInt(0x404, 0xd65f03c0.toInt())
        return d.array()
    }

    private fun word(d: ByteArray, at: Int) = java.nio.ByteBuffer.wrap(d).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(at)

    @Test fun aarch64AnswerRoutineIsWrittenOnceAndBranchesToTheRightPlaces() {
        val f = tmp.newFile("libmtk_drvb64.so"); f.writeBytes(a64Lib())
        assertEquals(true, ElfPatch.drvbAlwaysAnswer(f))
        val d = f.readBytes()
        assertEquals(0xa9be7bfd.toInt(), word(d, 0x400))                       // stp x29, x30, [sp, #-32]!
        assertEquals(0x54000061, word(d, 0x400 + 8 * 4))                       // b.ne skip
        assertEquals(0x94000000.toInt() or ((0x500 - (0x400 + 40)) / 4), word(d, 0x400 + 10 * 4)) // bl mtk_drvb_respond_prepare
        assertEquals(0x14000000 or ((0x600 - (0x400 + 56)) / 4), word(d, 0x400 + 14 * 4))         // b mtk_drvb_respond
        assertEquals(0, d[0x400 + 60].toInt())                                  // nothing past the 60 bytes
        assertEquals(false, ElfPatch.drvbAlwaysAnswer(f))                       // second run: already there
        assertArrayEquals(d, f.readBytes())
    }

    @Test fun aarch64AnswerRoutineNeedsRoomAndAllThreeFunctions() {
        val short = tmp.newFile("short.so"); val shortBytes = a64Lib(checkSize = 0x20); short.writeBytes(shortBytes)
        assertNull(ElfPatch.drvbAlwaysAnswer(short)); assertArrayEquals(shortBytes, short.readBytes())
        val noResp = tmp.newFile("noresp.so"); val noRespBytes = a64Lib(withRespond = false); noResp.writeBytes(noRespBytes)
        assertNull(ElfPatch.drvbAlwaysAnswer(noResp)); assertArrayEquals(noRespBytes, noResp.readBytes())
    }
}
