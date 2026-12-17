package app.aemu.core

import org.junit.Test
import org.junit.Assert.*

class OneTimeVmNoteTest {
    @Test fun boundedPlainText() {
        assertEquals("hello\nworld", OneTimeVmNote.normalize(" \u0000hello\nworld "))
        assertEquals("", OneTimeVmNote.normalize(" \t\n"))
        assertEquals(2000, OneTimeVmNote.normalize("x".repeat(4000)).length)
    }
}
