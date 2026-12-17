package app.aemu.core

import org.junit.Assert.assertTrue
import org.junit.Test

class ProcWakelocksTest {
    @Test
    fun wakelocksProcFileIsPresentForAndroidFiveToNine() {
        for (api in listOf(21, 22, 23, 24, 25, 26, 27, 28)) {
            val k = Kernel64.forApi(api)
            assertTrue("API $api must define /proc/wakelocks in procFiles", k.procFiles.containsKey("wakelocks"))
            val content = k.procFiles.getValue("wakelocks")
            assertTrue("API $api /proc/wakelocks must contain header", content.contains("name\tcount"))
            assertTrue("API $api /proc/wakelocks must contain idle entry", content.contains("aemu-idle"))
        }
    }
}
