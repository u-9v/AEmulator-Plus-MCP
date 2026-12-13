package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Test

class DefaultResolutionTest {
    private fun pick(api: Int, hostH: Int = 2800, legacy: Boolean = false): String =
        DefaultResolution.pick(api, legacy, 1272, hostH, 480).let { "${it.width}x${it.height}" }

    @Test fun sizeByVersionOnABigScreen() {
        assertEquals("320x240", pick(1, legacy = true))
        for (api in 1..4) assertEquals("320x480", pick(api))
        for (api in 5..10) assertEquals("480x800", pick(api))
        for (api in 11..13) assertEquals("1280x800", pick(api))
        for (api in 14..20) assertEquals("720x1280", pick(api))
        for (api in 21..25) assertEquals("1080x1920", pick(api))
        for (api in 26..30) assertEquals("1080x2160", pick(api))
    }

    @Test fun hostSizeMinusHundredFor12Plus() {
        assertEquals("1272x2700", pick(31))
        assertEquals("1272x2700", pick(36))
        assertEquals(480, DefaultResolution.pick(31, false, 1272, 2800, 480).density)
    }

    @Test fun aTierNeedsTheMarginElseThePreviousOneIsTaken() {
        assertEquals("1080x2160", pick(30, hostH = 2260))      // 2160 <= 2260 - 100
        assertEquals("1080x1920", pick(30, hostH = 2259))      // one pixel short: previous tier
        assertEquals("720x1280", pick(30, hostH = 2000))       // 1920 > 1900: previous again
        assertEquals("720x1280", pick(22, hostH = 1380))
        assertEquals("480x800", pick(22, hostH = 1379))
        assertEquals("320x480", pick(15, hostH = 800))         // 480x800 does not fit either
        assertEquals("1280x800", pick(12, hostH = 900))
        assertEquals("320x480", pick(12, hostH = 899))       // 480x800 needs 900 as well
    }

    @Test fun theFirstTierIsAlwaysTaken() {
        assertEquals("320x240", pick(30, hostH = 300))
        assertEquals("320x240", pick(1, hostH = 100, legacy = true))
    }
}
