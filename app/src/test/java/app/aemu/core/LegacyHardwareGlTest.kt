package app.aemu.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LegacyHardwareGlTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun hardwareDriverIsSetAsideAndSoftwareRendererStays() {
        val lib = File(tmp.root, "system/lib").apply { mkdirs() }
        val hgl = File(lib, "libhgl.so").apply { writeText("hgl") }
        val agl = File(lib, "libagl.so").apply { writeText("agl") }
        assertTrue(LegacyHardwareGl.park(tmp.root))
        assertFalse(hgl.exists())
        assertTrue(File(tmp.root, "system/.aemu-parked/system#lib#libhgl.so").isFile)
        assertTrue(agl.isFile)
        assertFalse(LegacyHardwareGl.park(tmp.root))
    }
}
