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

    @Test fun findsBoardSensorsModuleInOdm() {
        // itel S688LN / Unisoc, Android 15: hw_get_module("sensors") opens this one, whose device version is 0
        val root = tmp.newFolder()
        val board = put(root, "odm/lib64/hw/sensors.unisoc.so")
        put(root, "vendor/lib64/hw/sensors.default.so")
        assertEquals(listOf(board), TreeFixer.sensorsBoardModules(root))
    }

    @Test fun keepsTheEnginesOwnSensorsModules() {
        val root = tmp.newFolder()
        put(root, "vendor/lib64/hw/sensors.default.so")
        put(root, "vendor/lib64/hw/${HalNames.SENSORS}")
        put(root, "system/lib64/hw/${HalNames.SENSORS_LEGACY}")
        assertTrue(TreeFixer.sensorsBoardModules(root).isEmpty())
    }

    @Test fun ignoresOtherHalsAnd32BitDirectories() {
        val root = tmp.newFolder()
        put(root, "vendor/lib64/hw/android.hardware.sensors@1.0-impl.so")
        put(root, "vendor/lib64/hw/gralloc.unisoc.so")
        put(root, "vendor/lib64/libsensors.unisoc.so")
        put(root, "vendor/lib/hw/sensors.unisoc.so")
        assertTrue(TreeFixer.sensorsBoardModules(root).isEmpty())
    }

    @Test fun listsBoardModulesOfEveryDirectoryOnce() {
        val root = tmp.newFolder()
        val a = put(root, "odm/lib64/hw/sensors.unisoc.so")
        val b = put(root, "vendor/lib64/hw/sensors.ssc.so")
        val c = put(root, "system/lib64/hw/sensors.board.so")
        assertEquals(listOf(a, b, c), TreeFixer.sensorsBoardModules(root))
    }

    @Test fun deduplicatesSymlinkedVendorBoardModule() {
        val root = tmp.newFolder()
        val real = put(root, "system/vendor/lib64/hw/sensors.unisoc.so")
        runCatching { Files.createSymbolicLink(File(root, "vendor").toPath(), File("system/vendor").toPath()) }
        assertEquals(listOf(real), TreeFixer.sensorsBoardModules(root))
    }

    @Test fun api26WakelocksIncludesNonZeroIdleRow() {
        val table = Kernel64.A8_0.procFiles["wakelocks"].orEmpty()
        val rows = table.lines().filter { it.isNotBlank() }
        assertTrue("expected header and idle row in /proc/wakelocks", rows.size >= 2)
        val cols = rows[1].split('\t')
        assertTrue("expected total_time column > 0", (cols.getOrNull(5)?.toLongOrNull() ?: 0L) > 0L)
    }
}
