package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BootAnimLayerTest {
    private val stuck = """
Visible layers (count = 3)
+ Layer 0x41b800 (Keyguard)
      layerStack=   0, z=   131000, pos=(0,0), size=( 540, 960)
+ Layer 0x4167e8 (StatusBar)
      layerStack=   0, z=   161000, pos=(0,0), size=( 540,  38)
+ Layer 0x40cfd8 (BootAnimation)
      layerStack=   0, z=1073741824, pos=(0,0), size=( 540, 960)
   type=0, hwcId=0, layerStack=0, ( 540x 960), ANativeWindow=0x40aec0
"""

    @Test fun detectsDeadBootAnimOnTop() {
        assertEquals(listOf("Keyguard", "StatusBar", "BootAnimation"), BootAnimLayer.visibleLayers(stuck))
        assertTrue(BootAnimLayer.topIsBootAnim(stuck))
    }

    @Test fun normalTopLayer() {
        assertFalse(BootAnimLayer.topIsBootAnim(stuck.replace("BootAnimation", "NavigationBar")))
    }

    @Test fun emptyDump() { assertFalse(BootAnimLayer.topIsBootAnim("")) }

    private fun dumpWith(detail: String) = """
Visible layers (count = 2)
+ Layer 0x41b800 (com.android.launcher3/com.android.launcher3.Launcher)
      Region visibleRegion (this=0x1, count=1)
        [  0,   0, 720, 1280]
+ Layer 0x40cfd8 (BootAnimation)
$detail
"""

    @Test fun deadLayerWithEmptyVisibleRegionIsNotDrawn() {
        val d = dumpWith("""      Region visibleRegion (this=0x2, count=1)
        [  0,   0,   0,   0]
      layerStack=   0, z=1073741824, pos=(0,0), size=( 720,1280), isOpaque=1, alpha=0xff, flags=0x00000002""")
        assertTrue(BootAnimLayer.topIsBootAnim(d))
        assertEquals(false, BootAnimLayer.coverage(BootAnimLayer.layers(d).last()).covers)
    }

    @Test fun hiddenAlphaAndNoBufferAreNotDrawn() {
        for (line in listOf("alpha=0x00, flags=0x00000002", "alpha=0xff, flags=0x00000001",
                "alpha=0xff, flags=0x00000002\n      format= 1, activeBuffer=[   0x   0:   0,  0]")) {
            val d = dumpWith("      layerStack=   0, z=1, size=( 720,1280), $line")
            assertEquals(line, false, BootAnimLayer.coverage(BootAnimLayer.layers(d).last()).covers)
        }
    }

    @Test fun realCoveringLayerIsDrawn() {
        val d = dumpWith("""      Region visibleRegion (this=0x2, count=1)
        [  0,   0, 720, 1280]
      layerStack=   0, z=1073741824, size=( 720,1280), alpha=0xff, flags=0x00000002
      format= 1, activeBuffer=[ 720x1280: 720,  1]""")
        assertEquals(true, BootAnimLayer.coverage(BootAnimLayer.layers(d).last()).covers)
    }

    @Test fun unknownFormatCannotTell() {
        assertEquals(null, BootAnimLayer.coverage(BootAnimLayer.layers(stuck.replace("size=( 540, 960)", "")).last()
            .let { BootAnimLayer.Layer(it.name, "") }).covers)
    }

    // Added for AEmulator Plus (2026-12-09): the animation is on top of a system that has no windows yet: not a stuck layer
    @Test fun uiIsUpOnlyWithRealWindows() {
        assertTrue(BootAnimLayer.uiUp(BootAnimLayer.layers(stuck)))
        val early = """
Visible layers (count = 3)
+ LayerDim 0x411508 (DimLayer)
      layerStack=   0, z=    21009, pos=(0,0), size=(1272,2800)
+ Layer 0x41a6d8 (com.android.systemui.ImageWallpaper)
      layerStack=   0, z=    21010, pos=(0,0), size=(1272,2800)
+ Layer 0x40cfd8 (BootAnimation)
      layerStack=   0, z=1073741824, pos=(0,0), size=(1272,2800)
"""
        assertTrue(BootAnimLayer.topIsBootAnim(early))
        assertFalse(BootAnimLayer.uiUp(BootAnimLayer.layers(early)))
        assertTrue(BootAnimLayer.uiUp(BootAnimLayer.layers(early.replace("DimLayer", "com.android.launcher/com.android.launcher2.Launcher"))))
        assertFalse(BootAnimLayer.uiUp(emptyList()))
    }

    @Test fun samsungLayerLinesWithIdSuffixAreParsed() {
        val samsungDump = """
Visible layers (count = 3)
+ LayerDim 0x6fc8547000 (DimLayer(DimLayer)) id=3
      layerStack=   0, z=   110999, pos=(-360,-640), size=(2160,3840)
+ Layer 0x6fce182000 (com.sec.android.app.SecSetupWizard/com.sec.android.app.SecSetupWizard.IntroLanguageActivity) id=16
      layerStack=   0, z=    21005, pos=(0,0), size=(1440,2560)
+ Layer 0x6fce58e800 (StatusBar) id=13
      layerStack=   0, z=   161000, pos=(0,0), size=(1440,  87)
Displays (1 entries)
"""
        assertEquals(
            listOf(
                "DimLayer(DimLayer)",
                "com.sec.android.app.SecSetupWizard/com.sec.android.app.SecSetupWizard.IntroLanguageActivity",
                "StatusBar"
            ),
            BootAnimLayer.visibleLayers(samsungDump)
        )
        assertFalse(BootAnimLayer.topIsBootAnim(samsungDump))
    }
}
