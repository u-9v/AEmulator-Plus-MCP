package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AudioPolicyXmlDirTest {
    @get:Rule val tmp = TemporaryFolder()

    private val root get() = tmp.root
    private fun put(path: String, text: String) = File(root, path).apply { parentFile!!.mkdirs(); writeText(text) }
    private val main = """<audioPolicyConfiguration><xi:include href="audio_policy_volumes.xml"/><xi:include href="/system/etc/x.xml"/></audioPolicyConfiguration>"""

    @Test fun vendorEtcFileIsCopiedWithItsIncludes() {
        put("vendor/etc/audio_policy_configuration.xml", main); put("vendor/etc/audio_policy_volumes.xml", "vol")
        assertEquals("vendor/etc/audio", AudioPolicyXmlDir.install(root))
        assertEquals(main, File(root, "vendor/etc/audio/audio_policy_configuration.xml").readText())
        assertEquals("vol", File(root, "vendor/etc/audio/audio_policy_volumes.xml").readText())
        assertTrue(File(root, "vendor/etc/audio_policy_configuration.xml").isFile)
        assertFalse(File(root, "vendor/etc/audio/x.xml").exists())
    }

    @Test fun searchedDirectoryAlreadyHasOne() {
        put("vendor/etc/audio_policy_configuration.xml", main); put("odm/etc/audio/audio_policy_configuration.xml", "odm")
        assertNull(AudioPolicyXmlDir.install(root))
        assertFalse(File(root, "vendor/etc/audio").exists())
    }

    @Test fun noConfigurationNothingDone() {
        File(root, "vendor/etc").mkdirs()
        assertNull(AudioPolicyXmlDir.install(root))
    }

    @Test fun secondRunIsHarmless() {
        put("vendor/etc/audio_policy_configuration.xml", main)
        AudioPolicyXmlDir.install(root)
        assertNull(AudioPolicyXmlDir.install(root))
    }
}
