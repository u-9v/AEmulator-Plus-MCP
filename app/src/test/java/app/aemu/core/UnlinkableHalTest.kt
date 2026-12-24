package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UnlinkableHalTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun readsRefusedProgramsFromServiceLogs() {
        val logs = tmp.newFolder("run")
        File(logs, "ExynosHWCConfigs.log").writeText(
            "CANNOT LINK EXECUTABLE \"/vendor/bin/hw/vendor.samsung_slsi.hardware.configstore@1.0-service\": cannot locate symbol\n")
        File(logs, "other.log").writeText("started\n")
        assertEquals(setOf("vendor.samsung_slsi.hardware.configstore@1.0-service"), TreeFixer.unlinkablePrograms(logs))
    }
}
