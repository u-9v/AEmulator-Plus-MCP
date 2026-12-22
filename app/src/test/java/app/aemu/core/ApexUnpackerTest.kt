package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Regression tests for Samsung SM-G981N (Android 10 / API 29) boot crashes:
 * - Android 10 APEX packages carry apex_manifest.json (not apex_manifest.pb); unpacking com.google.android.media.apex
 *   under its filename caused Zygote to abort with "Not whitelisted : /apex/com.google.android.media/..."
 * - Kernel64.A10 replaces vendor/etc/vintf/manifest.xml via ownVendorUnderGsi, so firmware fragments must go aside
 *   to avoid VINTF conflicts (e.g. vendor.qti.hardware.display.composer-service.xml) breaking hwservicemanager.
 */
class ApexUnpackerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun parsesModuleNameFromAndroid10JsonManifest() {
        val json = """{"name": "com.android.media", "version": 291900801}"""
        assertEquals("com.android.media", ApexUnpacker.moduleNameFromJson(json))
        assertEquals(
            "com.android.media.swcodec",
            ApexUnpacker.moduleNameFromJson("""{ "name":"com.android.media.swcodec", "version": 291900801 }"""),
        )
    }

    @Test
    fun rejectsInvalidModuleNames() {
        assertFalse(ApexUnpacker.isValidModuleName(""))
        assertFalse(ApexUnpacker.isValidModuleName("../evil"))
        assertFalse(ApexUnpacker.isValidModuleName("com/android/media"))
        assertNull(ApexUnpacker.moduleNameFromJson("""{"name": "../bad"}"""))
        assertNull(ApexUnpacker.moduleNameFromJson("""{"version": 1}"""))
    }

    @Test
    fun parsesModuleNameFromProtobufManifest() {
        val nameBytes = "com.android.tzdata".toByteArray(Charsets.UTF_8)
        val pb = byteArrayOf(0x0A, nameBytes.size.toByte()) + nameBytes
        assertEquals("com.android.tzdata", ApexUnpacker.moduleNameFromPb(pb))
    }

    @Test
    fun manifestModuleNamePrefersPbAndFallsBackToJson() {
        val dir = tmp.newFolder("com.google.android.media")
        assertNull(ApexUnpacker.manifestModuleName(dir))

        File(dir, "apex_manifest.json").writeText("""{"name": "com.android.media", "version": 291900801}""")
        assertEquals("com.android.media", ApexUnpacker.manifestModuleName(dir))

        val pbName = "com.android.media.pb".toByteArray(Charsets.UTF_8)
        File(dir, "apex_manifest.pb").writeBytes(byteArrayOf(0x0A, pbName.size.toByte()) + pbName)
        assertEquals("com.android.media.pb", ApexUnpacker.manifestModuleName(dir))
    }

    @Test
    fun api29KernelSetsManifestFragmentsAside() {
        assertTrue(Kernel64.A10.ownVendorUnderGsi)
        assertTrue(Kernel64.A10.manifestFragmentsAside)
    }
}
