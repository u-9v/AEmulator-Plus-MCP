package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DesktopModeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun settingsDefaultOffAndRoundTripJson() {
        val defaults = VmSettings()
        assertFalse(defaults.desktopModeEmulation)
        assertFalse(defaults.desktopModeEnabled)

        val updated = defaults.copy(desktopModeEmulation = true, desktopModeEnabled = true)
        val json = updated.toJson()
        assertTrue(json.optBoolean("desktopModeEmulation"))
        assertTrue(json.optBoolean("desktopModeEnabled"))

        val restored = VmSettings.fromJson(json)
        assertTrue(restored.desktopModeEmulation)
        assertTrue(restored.desktopModeEnabled)
    }

    @Test fun guestImageApiMinorRoundTrips() {
        val img = GuestImage(
            id = "test16",
            name = "Pixel Android 16 QPR3",
            release = "16",
            api = 36,
            brand = "Google",
            model = "Pixel 9",
            skin = "AOSP",
            engine = Engine.N64,
            bootclasspath = "",
            exports = emptyMap(),
            dirs = emptyList(),
            services = emptyList(),
            sdcardPath = "/storage/emulated/legacy",
            settings = VmSettings(),
            createdAt = 1L,
            buildId = "CP1A.260305.016",
            apiMinor = 1,
        )
        val json = img.toJson()
        assertEquals(1, json.optInt("apiMinor"))
        val restored = GuestImage.fromJson(json)
        assertEquals(1, restored.apiMinor)
        assertTrue(DesktopMode.isSupported(restored))
    }

    @Test fun parsesMinorSdkFromPropsAndRoot() {
        assertEquals(1, DesktopMode.parseApiMinor(mapOf("ro.build.version.sdk_minor" to "1")))
        assertEquals(1, DesktopMode.parseApiMinor(mapOf("ro.build.version.sdk_full" to "36.1")))
        assertEquals(2, DesktopMode.parseApiMinor(mapOf("ro.system.build.version.sdk_minor" to "2")))
        assertEquals(0, DesktopMode.parseApiMinor(mapOf("ro.build.version.sdk" to "36")))

        val root = temp.newFolder("guest_36_1")
        File(root, "system").mkdirs()
        File(root, "system/build.prop").writeText("ro.build.version.sdk=36\nro.build.version.sdk_minor=1\n")
        assertEquals(1, DesktopMode.readApiMinorFromRoot(root))
        assertTrue(DesktopMode.isSupported(api = 36, apiMinor = 0, root = root))
    }

    @Test fun supportedOnlyOnAndroid16Qpr3Sdk361OrNewer() {
        assertFalse(DesktopMode.isSupported(api = 35, apiMinor = 0))
        assertFalse(DesktopMode.isSupported(api = 36, apiMinor = 0))
        assertFalse(DesktopMode.isSupported(api = 36, apiMinor = 0, buildId = "BP2A.250605.031"))
        assertFalse(DesktopMode.isSupported(api = 36, apiMinor = 0, buildId = "BP3A.250905.014"))

        assertTrue(DesktopMode.isSupported(api = 36, apiMinor = 1))
        assertTrue(DesktopMode.isSupported(api = 36, apiMinor = 0, buildId = "CP1A.260305.016"))
        assertTrue(DesktopMode.isSupported(api = 36, apiMinor = 0, buildId = "CP11.251209.007"))
        assertTrue(DesktopMode.isSupported(api = 37, apiMinor = 0))
    }

    @Test fun propertiesAndCommandsReflectState() {
        val onProps = DesktopMode.properties(true)
        assertEquals("1", onProps["persist.wm.debug.desktop_mode"])
        assertEquals("1", onProps["persist.wm.debug.desktop_mode_2"])
        assertEquals("false", onProps["persist.wm.debug.desktop_mode_enforce_device_restrictions"])
        assertEquals("1", onProps["persist.wm.debug.desktop_mode_on_default_display"])

        val offProps = DesktopMode.properties(false)
        assertEquals("0", offProps["persist.wm.debug.desktop_mode"])
        assertEquals("true", offProps["persist.wm.debug.desktop_mode_enforce_device_restrictions"])
        assertEquals("0", offProps["persist.wm.debug.desktop_mode_on_default_display"])

        assertTrue(DesktopMode.guestCommand(true).contains("set-desktop-mode true"))
        assertTrue(DesktopMode.guestCommand(false).contains("set-desktop-mode false"))
    }
}
