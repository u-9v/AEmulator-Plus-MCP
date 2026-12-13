/* Added for AEmulator Plus, 2026-12-09. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import org.junit.Assert.*
import org.junit.Test

class DisplayResolutionPolicyTest {

    @Test fun parsesDisplaySettingsXmlAndPrefersBuiltinDisplay() {
        val xml = """
            <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
            <display-settings>
              <display name="overlay:1" forcedWidth="400" forcedHeight="400" />
              <display name="Built-in Screen" forcedWidth="1080" forcedHeight="1920" forcedDensity="480" />
            </display-settings>
        """.trimIndent()
        val parsed = DisplayResolutionPolicy.parseDisplaySettingsXml(xml)
        assertEquals(ParsedDisplaySettings(1080, 1920, 480), parsed)

        val local0 = """
            <display-settings>
              <display name="local:0" forcedWidth="720" forcedHeight="1280" />
            </display-settings>
        """.trimIndent()
        assertEquals(ParsedDisplaySettings(720, 1280, null), DisplayResolutionPolicy.parseDisplaySettingsXml(local0))
    }

    @Test fun parsesSettingsXmlAndSizePairs() {
        val globalXml = """
            <settings version="130">
              <setting id="12" name="display_size_forced" value="1080,1920" package="android" />
            </settings>
        """.trimIndent()
        val raw = DisplayResolutionPolicy.parseSettingsXml(globalXml, "display_size_forced")
        assertEquals("1080,1920", raw)
        assertEquals(1080 to 1920, DisplayResolutionPolicy.parseSizePair(raw))
        assertEquals(720 to 1280, DisplayResolutionPolicy.parseSizePair("720x1280"))
        assertNull(DisplayResolutionPolicy.parseSizePair("50x50"))
        assertNull(DisplayResolutionPolicy.parseSizePair("null"))
    }

    @Test fun parsesWmSizeAndDensityOutput() {
        val out = """
            Physical size: 1440x2560
            Override size: 1080x1920
            Physical density: 640
            Override density: 480
        """.trimIndent()
        assertEquals(
            ParsedWmDisplay(1440, 2560, 1080, 1920, 640, 480),
            DisplayResolutionPolicy.parseWmOutput(out),
        )

        val resetOut = """
            Physical size: 1440x2560
            Physical density: 640
        """.trimIndent()
        assertEquals(
            ParsedWmDisplay(1440, 2560, null, null, 640, null),
            DisplayResolutionPolicy.parseWmOutput(resetOut),
        )
    }

    @Test fun parsesDumpsysDisplayAndInputFrames() {
        val disp = """
            DisplayDeviceInfo{"Built-in Screen": uniqueId="local:0", 1440 x 2560}
            mCurrentLayerStackRect=Rect(0, 0 - 720, 960)
            mCurrentDisplayRect=Rect(0, 320 - 1440, 2240)
        """.trimIndent()
        assertEquals(
            DisplayRectPx(0, 320, 1440, 1920),
            DisplayResolutionPolicy.parseDumpsysDisplayRect(disp, 1440, 2560),
        )

        val modernInput = """
            Input Reader State:
              Device 2: Touch Input Mapper:
                DisplayViewport{type=INTERNAL, physicalFrame=[0, 320, 1440, 2240], deviceSize=[1440, 2560]}
              Device 3: Virtual Mouse:
                DisplayViewport{type=EXTERNAL, physicalFrame=[0, 0, 100, 100], deviceSize=[100, 100]}
        """.trimIndent()
        assertEquals(
            ParsedInputFrame(DisplayRectPx(0, 320, 1440, 1920), 1440, 2560),
            DisplayResolutionPolicy.parseDumpsysInput(modernInput),
        )

        val legacyInput = """
            Touch Input Mapper:
              SurfaceLeft: 180
              SurfaceTop: 0
              SurfaceWidth: 720px
              SurfaceHeight: 1280px
        """.trimIndent()
        assertEquals(
            ParsedInputFrame(DisplayRectPx(180, 0, 720, 1280), null, null),
            DisplayResolutionPolicy.parseDumpsysInput(legacyInput),
        )
    }

    @Test fun convertsGlBottomLeftViewportToAndroidTopLeft() {
        // On a 1440x2560 surface, top-left (0, 0, 1080, 1920) sits at GL y = 2560 - 1920 = 640
        assertEquals(
            DisplayRectPx(0, 0, 1080, 1920),
            DisplayResolutionPolicy.glViewportToTopLeft(1440, 2560, 0, 640, 1080, 1920),
        )
        assertNull(DisplayResolutionPolicy.glViewportToTopLeft(1440, 2560, 0, 0, 100, 100))
        assertNull(DisplayResolutionPolicy.glViewportToTopLeft(1440, 2560, 1000, 0, 600, 600))
    }

    @Test fun calculatesEquivalentProportionalDensityDpi() {
        // WQHD 1440x2560 @ 640 -> FHD 480, HD 320
        assertEquals(480, DisplayResolutionPolicy.equivalentDensityDpi(1440, 2560, 640, 1080, 1920))
        assertEquals(320, DisplayResolutionPolicy.equivalentDensityDpi(1440, 2560, 640, 720, 1280))
        // WQHD 1440x2560 @ 560 -> FHD 420, HD 280
        assertEquals(420, DisplayResolutionPolicy.equivalentDensityDpi(1440, 2560, 560, 1080, 1920))
        assertEquals(280, DisplayResolutionPolicy.equivalentDensityDpi(1440, 2560, 560, 720, 1280))
        // Pure orientation swap keeps boot density
        assertEquals(420, DisplayResolutionPolicy.equivalentDensityDpi(1080, 1920, 420, 1920, 1080))
        // Clamps within [120, 640]
        assertEquals(120, DisplayResolutionPolicy.equivalentDensityDpi(1440, 2560, 480, 240, 320))
        assertEquals(640, DisplayResolutionPolicy.equivalentDensityDpi(720, 1280, 480, 1440, 2560))
    }

    @Test fun samsungWqhdToFhdAndBackReconcilesCropAndAutoDensity() {
        val boot = DisplayResolutionPolicy.bootDefault(1440, 2560, 640)

        // Step 1: Guest switches resolution to 1080x1920 without changing density yet;
        // SurfaceFlinger shrinks glViewport inside 1440x2560 FBO to top-left 1080x1920.
        val fhdGl = GlActiveViewport(1, 1440, 2560, DisplayRectPx(0, 0, 1080, 1920))
        val fhdWm = ParsedWmDisplay(1440, 2560, 1080, 1920, 640, null)
        val r1 = DisplayResolutionPolicy.reconcile(
            bootW = 1440, bootH = 2560, bootDensity = 640, screenDiagonal10 = 51,
            glViewport = fhdGl, xmlSettings = null, globalSizeForced = null, secureDensityForced = null,
            wm = fhdWm, dumpsysDisplayRect = null, inputFrame = null,
            previousState = boot, lastAutoAppliedDensity = null,
        )
        assertEquals(1080, r1.state.logicalWidth)
        assertEquals(1920, r1.state.logicalHeight)
        assertEquals(480, r1.state.densityDpi)
        assertEquals(DisplayRectPx(0, 0, 1080, 1920), r1.state.cropRect)
        assertEquals(DisplayRectPx(0, 0, 1440, 2560), r1.state.touchRect)
        assertEquals(DensityAction.Apply(480), r1.densityAction)
        assertEquals(DisplaySpoof.dpiMilli(1080, 1920, 51), r1.physicalDpiMilli)

        // Step 2: Guest resets resolution back to WQHD 1440x2560; host's auto-applied 480 dpi should be reset.
        val wqhdGl = GlActiveViewport(2, 1440, 2560, DisplayRectPx(0, 0, 1440, 2560))
        val resetWm = ParsedWmDisplay(1440, 2560, null, null, 640, 480)
        val r2 = DisplayResolutionPolicy.reconcile(
            bootW = 1440, bootH = 2560, bootDensity = 640, screenDiagonal10 = 51,
            glViewport = wqhdGl, xmlSettings = null, globalSizeForced = null, secureDensityForced = null,
            wm = resetWm, dumpsysDisplayRect = null, inputFrame = null,
            previousState = r1.state, lastAutoAppliedDensity = 480,
        )
        assertEquals(1440, r2.state.logicalWidth)
        assertEquals(2560, r2.state.logicalHeight)
        assertEquals(640, r2.state.densityDpi)
        assertFalse(r2.state.isOverride)
        assertEquals(DisplayRectPx(0, 0, 1440, 2560), r2.state.cropRect)
        assertEquals(DensityAction.Reset, r2.densityAction)
        assertEquals(DisplaySpoof.dpiMilli(1440, 2560, 51), r2.physicalDpiMilli)
    }

    @Test fun respectsGuestOwnDensityOverride() {
        val boot = DisplayResolutionPolicy.bootDefault(1440, 2560, 640)
        // Guest explicitly sets 1080x1920 with custom density 440 dpi -> host must not overwrite it
        val wm = ParsedWmDisplay(1440, 2560, 1080, 1920, 640, 440)
        val r = DisplayResolutionPolicy.reconcile(
            bootW = 1440, bootH = 2560, bootDensity = 640, screenDiagonal10 = 0,
            glViewport = null, xmlSettings = null, globalSizeForced = null, secureDensityForced = null,
            wm = wm, dumpsysDisplayRect = null, inputFrame = null,
            previousState = boot, lastAutoAppliedDensity = null,
        )
        assertEquals(440, r.state.densityDpi)
        assertTrue(r.state.guestDensityForced)
        assertEquals(DensityAction.None, r.densityAction)
        assertNull(r.physicalDpiMilli)
    }

    @Test fun aspectRatioChangeCropsLetterboxAndMapsTouchToPhysicalFrame() {
        val boot = DisplayResolutionPolicy.bootDefault(1080, 1920, 420)
        val wm = ParsedWmDisplay(1080, 1920, 720, 960, 420, null)
        // 720x960 (3:4) letterboxed inside 1080x1920 -> 1080x1440 centered vertically at top=240
        val dispRect = DisplayRectPx(0, 240, 1080, 1440)
        val inputFrame = ParsedInputFrame(DisplayRectPx(0, 240, 1080, 1440), 1080, 1920)
        val r = DisplayResolutionPolicy.reconcile(
            bootW = 1080, bootH = 1920, bootDensity = 420, screenDiagonal10 = 0,
            glViewport = null, xmlSettings = null, globalSizeForced = null, secureDensityForced = null,
            wm = wm, dumpsysDisplayRect = dispRect, inputFrame = inputFrame,
            previousState = boot, lastAutoAppliedDensity = null,
        )
        assertEquals(720, r.state.logicalWidth)
        assertEquals(960, r.state.logicalHeight)
        assertEquals(280, r.state.densityDpi)
        assertEquals(DensityAction.Apply(280), r.densityAction)
        assertEquals(DisplayRectPx(0, 240, 1080, 1440), r.state.cropRect)
        assertEquals(DisplayRectPx(0, 240, 1080, 1440), r.state.touchRect)
    }

    @Test fun glSubViewportAloneTriggersImmediateResizeAndCrop() {
        val boot = DisplayResolutionPolicy.bootDefault(1440, 2560, 640)
        val gl = GlActiveViewport(1, 1440, 2560, DisplayRectPx(0, 0, 720, 1280))
        val r = DisplayResolutionPolicy.reconcile(
            bootW = 1440, bootH = 2560, bootDensity = 640, screenDiagonal10 = 0,
            glViewport = gl, xmlSettings = null, globalSizeForced = null, secureDensityForced = null,
            wm = null, dumpsysDisplayRect = null, inputFrame = null,
            previousState = boot, lastAutoAppliedDensity = null,
        )
        assertEquals(720, r.state.logicalWidth)
        assertEquals(1280, r.state.logicalHeight)
        assertEquals(DisplayRectPx(0, 0, 720, 1280), r.state.cropRect)
        assertEquals(DensityAction.Apply(320), r.densityAction)
    }
}
