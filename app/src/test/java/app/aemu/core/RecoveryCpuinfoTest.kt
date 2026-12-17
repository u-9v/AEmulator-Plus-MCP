package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryCpuinfoTest {
    @Test fun addsSerialWhenMissing() {
        val out = RecoveryImage.cpuinfoWithSerial("Features\t: fp asimd\nHardware\t: X", "9iwsne")
        assertTrue(out.startsWith("Features\t: fp asimd\nHardware\t: X\n"))
        assertTrue(Regex("\nSerial\t\t: [0-9a-f]{16}\n$").containsMatchIn(out))
    }

    @Test fun keepsAnExistingSerial() {
        val text = "Hardware\t: X\nSerial\t\t: 0123456789abcdef\n"
        assertEquals(text, RecoveryImage.cpuinfoWithSerial(text, "9iwsne"))
    }
}
