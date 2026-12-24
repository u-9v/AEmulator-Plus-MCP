package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ExtServicesOverlayTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file(root: File, rel: String, text: String = "x") = File(root, rel).also { it.parentFile!!.mkdirs(); it.writeText(text) }

    @Test fun goEditionModuleNameIsGoogles() {
        assertTrue(ExtServicesOverlay.isGoogleExtServicesModule("com.google.android.go.extservices_tplus.apex"))
        assertTrue(ExtServicesOverlay.isGoogleExtServicesModule("com.google.android.extservices.apex"))
        assertTrue(ExtServicesOverlay.isGoogleExtServicesModule("com.google.android.extservices_compressed.apex"))
        assertFalse(ExtServicesOverlay.isGoogleExtServicesModule("com.android.extservices.apex"))
        assertTrue(ExtServicesOverlay.isGoogleExtServicesModule("com.android.extservices.gms.apex"))
        assertTrue(ExtServicesOverlay.isGoogleExtServicesModule("com.android.extservices.gms"))
        assertFalse(ExtServicesOverlay.isGoogleExtServicesModule("com.google.android.go.wifi.apex"))
    }

    // the itel A681L tree of the log: the apex file already unpacked and parked, the overlay parked by the old rule
    @Test fun overlayParkedByTheOldRuleIsPutBack() {
        val root = tmp.newFolder("tree")
        file(root, "system/.aemu-parked/system#apex#com.google.android.go.extservices_tplus.apex")
        file(root, "system/.aemu-parked/system#product#overlay#GoogleExtServicesConfigOverlay.apk", "overlay")
        file(root, "apex/com.android.extservices/priv-app/GoogleExtServices@361153320/GoogleExtServices.apk")
        File(root, "system/product/overlay").mkdirs()
        val log = ArrayList<String>()

        assertEquals(-1, ExtServicesOverlay.apply(root, log::add))

        assertEquals("overlay", File(root, "system/product/overlay/GoogleExtServicesConfigOverlay.apk").readText())
        assertFalse(File(root, "system/.aemu-parked/system#product#overlay#GoogleExtServicesConfigOverlay.apk").exists())
        assertEquals(1, log.size)
        // and it is stable: the second start changes nothing
        assertEquals(0, ExtServicesOverlay.apply(root, log::add))
    }

    @Test fun unpackedModuleAloneIsRecognised() {
        val root = tmp.newFolder("tree")
        file(root, "apex/com.android.extservices/priv-app/GoogleExtServices@1/GoogleExtServices.apk")
        file(root, "product/overlay/GoogleExtServicesConfigOverlay.apk")
        assertTrue(ExtServicesOverlay.googleExtServices(root))
        assertEquals(0, ExtServicesOverlay.apply(root) {})
        assertTrue(File(root, "product/overlay/GoogleExtServicesConfigOverlay.apk").exists())
    }

    // the LG LM-V700N case of 2026-11-22 must keep working: AOSP ExtServices, Google overlay -> overlay set aside
    @Test fun aospExtServicesStillParksTheGoogleOverlay() {
        val root = tmp.newFolder("tree")
        file(root, "system/apex/com.android.extservices.apex")
        file(root, "system/product/overlay/GoogleExtServicesConfigOverlay.apk")
        val log = ArrayList<String>()

        assertEquals(1, ExtServicesOverlay.apply(root, log::add))

        assertFalse(File(root, "system/product/overlay/GoogleExtServicesConfigOverlay.apk").exists())
        assertTrue(File(root, "system/.aemu-parked/system#product#overlay#GoogleExtServicesConfigOverlay.apk").exists())
    }

    @Test fun existingOverlayIsNeverOverwrittenOnRestore() {
        val root = tmp.newFolder("tree")
        file(root, "system/apex/com.google.android.go.extservices_tplus.apex")
        file(root, "system/product/overlay/GoogleExtServicesConfigOverlay.apk", "live")
        file(root, "system/.aemu-parked/system#product#overlay#GoogleExtServicesConfigOverlay.apk", "old")
        assertEquals(0, ExtServicesOverlay.apply(root) {})
        assertEquals("live", File(root, "system/product/overlay/GoogleExtServicesConfigOverlay.apk").readText())
    }
}
