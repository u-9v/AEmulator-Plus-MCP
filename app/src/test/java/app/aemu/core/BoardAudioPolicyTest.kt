package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BoardAudioPolicyTest {
    @get:Rule val tmp = TemporaryFolder()

    private val root get() = tmp.root
    private val installed get() = File(root, "system/lib/hw/audio_policy.default.so")
    private fun put(path: String, text: String) = File(root, path).apply { parentFile!!.mkdirs(); writeText(text) }
    private fun parked(board: String) = put("system/.aemu-parked/system#lib#hw#audio_policy.$board.so", board)
    private fun hw() = File(root, "system/lib/hw").mkdirs()

    @Test fun boardModuleBecomesTheDefault() {
        hw(); val kept = parked("scx15")
        assertEquals("audio_policy.scx15.so", BoardAudioPolicy.promote(root))
        assertEquals("scx15", installed.readText())
        assertEquals("scx15", kept.readText())
    }

    @Test fun existingDefaultIsNeverReplaced() {
        parked("scx15"); put("system/lib/hw/audio_policy.default.so", "stand-in")
        assertEquals(null, BoardAudioPolicy.promote(root))
        assertEquals("stand-in", installed.readText())
    }

    @Test fun vendorDefaultCounts() {
        hw(); parked("scx15"); put("vendor/lib/hw/audio_policy.default.so", "vendor")
        assertEquals(null, BoardAudioPolicy.promote(root))
        assertFalse(installed.exists())
    }

    @Test fun theBoardNamedInBuildPropWins() {
        hw(); parked("aaa"); parked("sc8830")
        put("system/build.prop", "ro.board.platform=sc8830\n")
        assertEquals("audio_policy.sc8830.so", BoardAudioPolicy.promote(root))
    }

    @Test fun nothingParkedNothingInstalled() {
        hw()
        assertEquals(null, BoardAudioPolicy.promote(root))
        assertFalse(installed.exists())
    }
}
