package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class DisplayEngineFallbackTest {
    private fun tree(withProgram: Boolean): File {
        val root = File.createTempFile("dedir", "").also { it.delete(); it.mkdirs() }
        if (withProgram) File(root, "system/bin").apply { mkdirs() }.let { File(it, "displayengineserver").writeText("x") }
        return root
    }

    @Test fun startsTheProgramWhenNothingPlannedRunsIt() {
        val s = InitPlan.displayEngineFallback(emptyList(), tree(true), 28)
        assertNotNull(s)
        assertEquals(listOf("/system/bin/displayengineserver"), s!!.argv)
    }

    @Test fun nothingWithoutTheProgram() = assertNull(InitPlan.displayEngineFallback(emptyList(), tree(false), 28))

    @Test fun nothingWhenAlreadyPlanned() {
        val planned = listOf(GuestService("de", listOf("/system/bin/displayengineserver")))
        assertNull(InitPlan.displayEngineFallback(planned, tree(true), 28))
    }

    @Test fun nothingBeforeAndroid8() = assertNull(InitPlan.displayEngineFallback(emptyList(), tree(true), 24))
}
