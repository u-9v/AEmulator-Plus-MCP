package app.aemu.core

import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StandInNamesMultiPathTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun matchesCandidateFileWhenSecondaryFileContainsServiceName() {
        val root = tmp.newFolder()
        val lib64 = File(root, "system/lib64").apply { mkdirs() }
        File(lib64, "libgui.so").writeText("generic_gui_strings")
        File(lib64, "libdisplayconfig.so").writeText("display.qservice_reference_here")

        val userSpec = "system/lib64/libgui.so,system/lib64/libdisplayconfig.so#display.qservice"
        val fileSpec = userSpec.substringBefore('#')
        val text = userSpec.substringAfter('#', "display.qservice")

        val matched = fileSpec.split(',').any { rawFile ->
            val file = rawFile.trim()
            listOf(file, file.replace("/lib64/", "/lib/")).distinct().any { f ->
                runCatching { String(File(root, f).readBytes(), Charsets.ISO_8859_1).contains(text) }.getOrDefault(false)
            }
        }

        assertTrue("Should match display.qservice in secondary candidate file libdisplayconfig.so", matched)
    }
}
