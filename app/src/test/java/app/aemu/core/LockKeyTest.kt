package app.aemu.core

import org.junit.Assert.*
import org.junit.Test

class LockKeyTest {
    private fun table(vararg s: String) = ("\u0000" + s.joinToString("\u0000") + "\u0000").toByteArray(Charsets.US_ASCII)

    @Test fun samsungTableHasTheLabel() =
        assertTrue(LockKey.hasLabel(table("SOFT_LEFT", "DUMP", "HOLD", "WAKE_DROPPED", "WAKE")))

    @Test fun stockTableAndStrayStringsDoNot() {
        assertFalse(LockKey.hasLabel(table("SOFT_LEFT", "DUMP", "WAKE_DROPPED")))
        assertFalse(LockKey.hasLabel(table("HOLD", "SOFT_LEFT", "WAKE_DROPPED")))
        assertFalse(LockKey.hasLabel(table("SOFT_LEFT", "THRESHOLD", "WAKE_DROPPED")))
        assertFalse(LockKey.hasLabel(table("SOFT_LEFT", "x".repeat(5000), "HOLD", "WAKE_DROPPED")))
    }
}
