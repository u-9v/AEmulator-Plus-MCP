package app.aemu.core

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SensorsMultihalConfigTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun put(root: File, rel: String, text: String = "sensors.ssc.so\n"): File =
        File(root, rel).apply { parentFile!!.mkdirs(); writeText(text) }

    @Test fun emptyTreeHasNoMultihalConfigs() {
        assertTrue(TreeFixer.sensorsMultihalConfigs(tmp.newFolder()).isEmpty())
    }

    @Test fun findsVendorSystemAndOdmMultihalConfigs() {
        val root = tmp.newFolder()
        val v = put(root, "vendor/etc/sensors/hals.conf")
        val s = put(root, "system/etc/sensors/hals.conf")
        val o = put(root, "odm/etc/sensors/hals.conf")
        assertEquals(listOf(v, s, o), TreeFixer.sensorsMultihalConfigs(root))
    }

    @Test fun deduplicatesSymlinkedVendorPartition() {
        val root = tmp.newFolder()
        val real = put(root, "system/vendor/etc/sensors/hals.conf")
        val linkOk = runCatching {
            Files.createSymbolicLink(File(root, "vendor").toPath(), File("system/vendor").toPath())
        }.isSuccess
        val found = TreeFixer.sensorsMultihalConfigs(root)
        assertEquals(listOf(real), found)
        if (linkOk) assertTrue(File(root, "vendor/etc/sensors/hals.conf").isFile)
    }

    @Test fun detects64BitSensorsDefaultModuleOnly() {
        val root = tmp.newFolder()
        assertFalse(TreeFixer.hasSensorsDefaultModule(root))
        put(root, "system/lib/hw/sensors.default.so", "32bit")
        assertFalse(TreeFixer.hasSensorsDefaultModule(root))
        put(root, "system/lib64/hw/sensors.default.so", "64bit")
        assertTrue(TreeFixer.hasSensorsDefaultModule(root))
    }

    @Test fun detectsVendorSensorsDefaultModule() {
        val root = tmp.newFolder()
        put(root, "vendor/lib64/hw/sensors.default.so", "64bit")
        assertTrue(TreeFixer.hasSensorsDefaultModule(root))
    }

    @Test fun api26WakelocksIncludesNonZeroIdleRow() {
        val table = Kernel64.A8_0.procFiles["wakelocks"].orEmpty()
        val rows = table.lines().filter { it.isNotBlank() }
        assertTrue("expected header and idle row in /proc/wakelocks", rows.size >= 2)
        val cols = rows[1].split('\t')
        assertTrue("expected total_time column > 0", (cols.getOrNull(5)?.toLongOrNull() ?: 0L) > 0L)
    }
}
