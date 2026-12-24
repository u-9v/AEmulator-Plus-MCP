package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FutexProbeTest {
    private val maps = FutexProbe.parseMaps(listOf("7c86e79000-7c86f3c000 r-xp 00001000 fe:2d 39  /system/lib64/libc.so"))

    @Test fun addressIsGivenAsFileAndOffset() {
        assertEquals("libc.so+0x1010", FutexProbe.locate(maps, 0x7c86e79010))
        assertNull(FutexProbe.locate(maps, 0x1000))
    }

    @Test fun onlyFutexWaitsAreRead() {
        assertEquals(0x7000L to 0x8000L, FutexProbe.futexWait("98 0x7000 0x80 0x2 0x0 0x0 0x0 0x8000 0x9000"))
        assertNull(FutexProbe.futexWait("22 0x1 0x2 0x3 0x4 0x5 0x6 0x8000 0x9000"))
        assertNull(FutexProbe.futexWait("running"))
    }
}
