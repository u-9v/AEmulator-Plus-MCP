package app.aemu.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** HwcFallback.hasComposer64: what decides whether the firmware's own SurfaceFlinger (7.1+, aborts without a composer) can be swapped in */
class HwcFallbackComposerTest {
    private fun tree(): File = Files.createTempDirectory("hwc64").toFile().also { it.deleteOnExit() }

    @Test fun parkedBoardComposerDoesNotCount() {
        val root = tree()
        File(root, "system/.aemu-parked").mkdirs()
        File(root, "system/.aemu-parked/system#lib64#hw#hwcomposer.msm8996.so").writeText("x")
        File(root, "system/lib64/hw").mkdirs()
        File(root, "system/lib64/hw/gralloc.default.so").writeText("x")
        assertFalse(HwcFallback.hasComposer64(root))
    }

    @Test fun composerInVendorOrSystemCounts() {
        val a = tree(); File(a, "vendor/lib64/hw").mkdirs(); File(a, "vendor/lib64/hw/hwcomposer.default.so").writeText("x")
        assertTrue(HwcFallback.hasComposer64(a))
        val b = tree(); File(b, "system/lib64/hw").mkdirs(); File(b, "system/lib64/hw/hwcomposer.msm8996.so").writeText("x")
        assertTrue(HwcFallback.hasComposer64(b))
    }

    @Test fun thirtyTwoBitComposerDoesNotCountForA64BitSurfaceFlinger() {
        val root = tree(); File(root, "system/lib/hw").mkdirs(); File(root, "system/lib/hw/hwcomposer.default.so").writeText("x")
        assertFalse(HwcFallback.hasComposer64(root))
    }

    @Test fun markerPath() {
        val root = tree()
        assertFalse(HwcFallback.firmwareSfMarker(root).isFile)
        File(root, "system/.aemu-parked").mkdirs(); HwcFallback.firmwareSfMarker(root).writeText("1")
        assertTrue(HwcFallback.firmwareSfMarker(root).isFile)
    }
}
