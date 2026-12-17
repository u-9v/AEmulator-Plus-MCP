package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GpsFirmwareModulesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val root get() = tmp.root
    private val parked get() = File(root, "system/.aemu-parked")
    private fun put(path: String, text: String = "firmware") = File(root, path).apply { parentFile!!.mkdirs(); writeText(text) }
    private fun settle() = GpsEmu.settleFirmwareModules(root, parked) {}

    @Test fun moduleParkedAtImportStaysAside() {
        val kept = put("system/.aemu-parked/system#lib#hw#gps.sc8810.so")
        File(root, "system/lib/hw").mkdirs()
        settle()
        assertTrue(kept.isFile)
        assertFalse(File(root, "system/lib/hw/gps.sc8810.so").exists())
    }

    @Test fun moduleRestoredByAnEarlierBuildIsSetAsideAgain() {
        val live = put("system/lib/hw/gps.sc8810.so")
        settle()
        assertFalse(live.exists())
        assertTrue(File(parked, "system#lib#hw#gps.sc8810.so").isFile)
    }

    @Test fun parkedFirmwareCopyIsNotOverwritten() {
        val kept = put("system/.aemu-parked/system#lib#hw#gps.default.so")
        val stale = put("system/lib/hw/gps.default.so", "an older emulated module")
        settle()
        assertFalse(stale.exists())
        assertEquals("firmware", kept.readText())
    }

    @Test fun moduleOutsideThePreparedDirectoriesComesBack() {
        put("system/.aemu-parked/vendor#lib64#hw#gps.default.so")
        File(root, "vendor/lib64/hw").mkdirs()
        settle()
        assertTrue(File(root, "vendor/lib64/hw/gps.default.so").isFile)
    }

    @Test fun otherModulesAreLeftAlone() {
        val other = put("system/lib/hw/lights.sc8810.so")
        settle()
        assertTrue(other.isFile)
    }
}
