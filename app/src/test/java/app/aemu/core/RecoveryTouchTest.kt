package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecoveryTouchTest {
    private val prop = "ro.product.model=Gemini PDA\nro.product.device=geminipda\n"
    private val gemini = RecoveryTouch.of(prop, twrp = true, override = null)!!

    @Test fun geminiTwrpGetsItsTransformUndone() {
        for ((x, y) in listOf(0 to 0, 100 to 200, 600 to 1400, 719 to 1559)) {
            val (rx, ry) = gemini.raw(x, y, 720, 1560)
            // what libminuitwrp of that build does with the raw values
            val seenX = ry * 719 / 1559
            val seenY = 1560 - rx * 1559 / 719
            assertEquals(x.toDouble(), seenX.toDouble(), 2.0)
            assertEquals(y.toDouble(), seenY.toDouble(), 3.0)
        }
    }

    @Test fun otherRecoveriesAreLeftAlone() {
        assertNull(RecoveryTouch.of("ro.product.device=hammerhead\n", true, null))
        assertNull(RecoveryTouch.of(prop, false, null))
        assertNull(RecoveryTouch.of(prop, true, "none"))
        assertEquals(RecoveryTouch(flipX = true), RecoveryTouch.of("", false, "flipx\n"))
    }
}
