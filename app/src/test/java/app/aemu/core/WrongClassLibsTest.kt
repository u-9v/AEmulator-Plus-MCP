package app.aemu.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * HUAWEI k62v1_64_mex_a32: hw_touchscreen.default.so (32-bit) needs /vendor/lib/libthpinterface.so, an ELF64 file, so the tp HAL
 * never registered and system_server died without an InputManagerService.
 */
class WrongClassLibsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun elf64(): ByteArray = ByteArray(64).also { it[0] = 0x7f; it[1] = 'E'.code.toByte(); it[2] = 'L'.code.toByte(); it[3] = 'F'.code.toByte(); it[4] = 2; it[5] = 1 }

    private fun put(root: File, path: String, bytes: ByteArray): File = File(root, path).also { it.parentFile!!.mkdirs(); it.writeBytes(bytes) }

    @Test fun stubIsAnElf32LibraryWithTheNeededNames() {
        val b = WrongClassLibs.stub("libm.so", listOf("liba.so", "libb.so"))
        val f = tmp.newFile().also { it.writeBytes(b) }
        assertEquals(1, WrongClassLibs.elfClass(f))
        assertEquals(listOf("liba.so", "libb.so"), ElfPatch.needed32(f))
        assertEquals(emptyList<String>(), ElfPatch.needed32(tmp.newFile().also { it.writeBytes(WrongClassLibs.stub("x.so")) }))
    }

    @Test fun elf64LibraryWithNo32BitCopy_isLeftAloneAndReported() {
        val root = tmp.newFolder()
        val module = put(root, "vendor/lib/hw/hw_touchscreen.default.so", WrongClassLibs.stub("hw_touchscreen.default.so", listOf("libthpinterface.so", "libc.so")))
        put(root, "system/lib/libc.so", WrongClassLibs.stub("libc.so"))
        val wrong = put(root, "vendor/lib/libthpinterface.so", elf64())
        val logs = ArrayList<String>()
        assertTrue(WrongClassLibs.repair(root, listOf(module), { logs += it }).isEmpty())
        assertEquals(2, WrongClassLibs.elfClass(wrong))
        assertFalse(File(root, "system/.aemu-parked").exists())
        assertTrue(logs.single().contains("import the firmware again"))
    }

    @Test fun parked32BitCopy_takesTheWrongFilesPlace() {
        val root = tmp.newFolder()
        val module = put(root, "vendor/lib/hw/m.so", WrongClassLibs.stub("m.so", listOf("libx.so")))
        val own = WrongClassLibs.stub("libx.so")
        put(root, "system/.aemu-parked/vendor#lib#libx.so", own)
        val wrong = put(root, "vendor/lib/libx.so", elf64())
        assertEquals(listOf("libx.so"), WrongClassLibs.repair(root, listOf(module)))
        assertTrue(wrong.readBytes().contentEquals(own))
        assertTrue(File(root, "system/.aemu-parked/vendor#lib#libx.so.elf64").let { it.isFile && WrongClassLibs.elfClass(it) == 2 })
        // judged on every start: the second pass has nothing to do
        assertTrue(WrongClassLibs.repair(root, listOf(module)).isEmpty())
    }

    @Test fun a32BitCopyInAnotherLibDir_meansNothingIsTouched() {
        val root = tmp.newFolder()
        val module = put(root, "vendor/lib/hw/m.so", WrongClassLibs.stub("m.so", listOf("libx.so")))
        val wrong = put(root, "vendor/lib/libx.so", elf64())
        put(root, "system/lib/libx.so", WrongClassLibs.stub("libx.so"))
        assertTrue(WrongClassLibs.repair(root, listOf(module)).isEmpty())
        assertEquals(2, WrongClassLibs.elfClass(wrong))
    }

    @Test fun missingLibraryAndNonElfFile_areLeftAlone() {
        val root = tmp.newFolder()
        val module = put(root, "vendor/lib/hw/m.so", WrongClassLibs.stub("m.so", listOf("libgone.so", "libtext.so")))
        put(root, "vendor/lib/libtext.so", "text".toByteArray())
        assertTrue(WrongClassLibs.repair(root, listOf(module)).isEmpty())
        assertFalse(File(root, "vendor/lib/libgone.so").exists())
        assertFalse(File(root, "system/.aemu-parked").exists())
    }

    @Test fun aModuleThatIsNot32Bit_isIgnored() {
        val root = tmp.newFolder()
        val module = put(root, "vendor/lib/hw/m.so", elf64())
        assertTrue(WrongClassLibs.repair(root, listOf(module)).isEmpty())
    }

    @Test fun scan_listsOnlyElf64FilesOfThe32BitLibDirs() {
        val root = tmp.newFolder()
        put(root, "vendor/lib/libthpinterface.so", elf64())
        put(root, "vendor/lib/hw/x.so", elf64())
        put(root, "vendor/lib/libok.so", WrongClassLibs.stub("libok.so"))
        put(root, "vendor/lib64/libfine.so", elf64())            // a 64-bit directory: not this scan's
        val hits = WrongClassLibs.scan(root)
        assertEquals(2, hits.size)
        assertTrue(hits.any { it.startsWith("vendor/lib/libthpinterface.so (64 bytes") })
        assertTrue(hits.any { it.startsWith("vendor/lib/hw/x.so") })
    }
}
