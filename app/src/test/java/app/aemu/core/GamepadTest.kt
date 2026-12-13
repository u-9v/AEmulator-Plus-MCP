package app.aemu.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GamepadTest {
    private data class Ev(val type: Int, val code: Int, val value: Int)

    private fun events(a: ByteArray): List<Ev> {
        val b = ByteBuffer.wrap(a).order(ByteOrder.LITTLE_ENDIAN)
        return (0 until a.size / 16).map { Ev(b.getShort(it * 16 + 8).toInt(), b.getShort(it * 16 + 10).toInt(), b.getInt(it * 16 + 12)) }
    }

    private val syn = Ev(0, 0, 0)

    @Test fun aButtonIsAKeyEventThenASync() {
        val g = GamepadProtocol()
        assertEquals(listOf(Ev(1, 304, 1), syn), events(g.button(GamepadProtocol.BTN_A, true, 1)))
        assertEquals(listOf(Ev(1, 304, 0), syn), events(g.button(GamepadProtocol.BTN_A, false, 2)))
    }

    @Test fun aRepeatedStateAndAForeignCodeSendNothing() {
        val g = GamepadProtocol()
        assertEquals(0, g.button(GamepadProtocol.BTN_B, false, 1).size)           // already up
        g.button(GamepadProtocol.BTN_B, true, 1)
        assertEquals(0, g.button(GamepadProtocol.BTN_B, true, 2).size)            // already down
        assertEquals(0, g.button(330 /* BTN_TOUCH */, true, 3).size)              // not a pad button
        assertEquals(0, g.button(272 /* BTN_LEFT */, true, 3).size)
    }

    @Test fun axesSendOnlyWhatChangedInOneFrame() {
        val g = GamepadProtocol()
        assertEquals(listOf(Ev(3, 0, 1000), Ev(3, 1, -2000), syn), events(g.axes(mapOf(0 to 1000, 1 to -2000), 1)))
        assertEquals(0, g.axes(mapOf(0 to 1000, 1 to -2000), 2).size)
        assertEquals(listOf(Ev(3, 1, 5), syn), events(g.axes(mapOf(0 to 1000, 1 to 5), 3)))
    }

    @Test fun axisValuesAreClampedToTheDeclaredRange() {
        val g = GamepadProtocol()
        assertEquals(listOf(Ev(3, 0, 32767), syn), events(g.axes(mapOf(GamepadProtocol.ABS_X to 99999), 1)))
        assertEquals(listOf(Ev(3, 9, 255), Ev(3, 16, -1), syn), events(g.axes(mapOf(GamepadProtocol.ABS_GAS to 300, GamepadProtocol.ABS_HAT0X to -5), 2)))
    }

    @Test fun anAxisTheDeviceDoesNotDeclareIsIgnored() {
        val g = GamepadProtocol()
        assertEquals(0, g.axes(mapOf(3 /* ABS_RX */ to 100, 53 /* ABS_MT_POSITION_X */ to 5), 1).size)
    }

    @Test fun releaseAllLetsGoOfButtonsAndCentresAxesOnce() {
        val g = GamepadProtocol()
        g.button(GamepadProtocol.BTN_X, true, 1)
        g.axes(mapOf(GamepadProtocol.ABS_X to 500, GamepadProtocol.ABS_Y to -500), 1)
        assertFalse(g.isIdle)
        val ev = events(g.releaseAll(2))
        assertEquals(syn, ev.last())
        assertTrue(Ev(1, 307, 0) in ev && Ev(3, 0, 0) in ev && Ev(3, 1, 0) in ev)
        assertEquals(4, ev.size)
        assertTrue(g.isIdle)
        assertEquals(0, g.releaseAll(3).size)
    }

    @Test fun frameCarriesTheTime() {
        val b = ByteBuffer.wrap(GamepadProtocol().button(GamepadProtocol.BTN_A, true, 7_000_250_000L)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(7, b.getInt(0)); assertEquals(250, b.getInt(4))
    }

    @Test fun hostPositionsMapOntoTheAxisRanges() {
        assertEquals(32767, GamepadProtocol.stick(1f)); assertEquals(-32767, GamepadProtocol.stick(-1f)); assertEquals(0, GamepadProtocol.stick(0f))
        assertEquals(32767, GamepadProtocol.stick(5f)); assertEquals(0, GamepadProtocol.stick(Float.NaN))
        assertEquals(255, GamepadProtocol.trigger(1f)); assertEquals(0, GamepadProtocol.trigger(-1f)); assertEquals(128, GamepadProtocol.trigger(0.5f))
        assertEquals(1, GamepadProtocol.hat(0.9f)); assertEquals(-1, GamepadProtocol.hat(-1f)); assertEquals(0, GamepadProtocol.hat(0.2f))
    }

    @Test fun keyLayoutLabelsEveryButtonAndAxisTheDeviceDeclares() {
        val kl = GamepadProtocol.keyLayout()
        val keys = kl.lines().filter { it.startsWith("key ") }.associate { l -> l.split(" ").let { it[1].toInt() to it[2] } }
        assertEquals(GamepadProtocol.BUTTONS, keys)
        assertEquals("BUTTON_A", keys[304]); assertEquals("BUTTON_X", keys[307]); assertEquals("BUTTON_L2", keys[312]); assertEquals("BUTTON_THUMBR", keys[318])
        val axes = kl.lines().filter { it.startsWith("axis ") }.associate { l -> l.split(" ").let { it[1].removePrefix("0x").toInt(16) to it[2] } }
        assertEquals(GamepadProtocol.AXIS_LABELS, axes)
        assertEquals(GamepadProtocol.AXES.keys, axes.keys)
        assertEquals("BRAKE", axes[GamepadProtocol.ABS_BRAKE]); assertEquals("HAT_X", axes[GamepadProtocol.ABS_HAT0X])
    }

    @Test fun anOlderGuestGetsNoAxisLinesBecauseItsParserWouldDropTheWholeFile() {
        val kl = GamepadProtocol.keyLayout(withAxes = false)
        assertFalse(kl.contains("axis"))
        assertTrue(kl.contains("key 304 BUTTON_A"))
    }

    @Test fun hostControllerKeysMapToPadButtonsAndDirections() {
        assertEquals(GamepadProtocol.BTN_A, HostGamepad.button(96)); assertEquals(GamepadProtocol.BTN_Y, HostGamepad.button(100))
        assertEquals(GamepadProtocol.BTN_SELECT, HostGamepad.button(109)); assertEquals(GamepadProtocol.BTN_MODE, HostGamepad.button(110))
        assertNull(HostGamepad.button(4 /* BACK */)); assertNull(HostGamepad.button(98 /* BUTTON_C */))
        assertEquals(0, HostGamepad.dpad(19)); assertEquals(1, HostGamepad.dpad(20)); assertEquals(2, HostGamepad.dpad(21)); assertEquals(3, HostGamepad.dpad(22))
        assertNull(HostGamepad.dpad(23))
        assertTrue(HostGamepad.isController(0x501)); assertTrue(HostGamepad.isController(0x01000010))
        assertFalse(HostGamepad.isController(0x101 /* keyboard */)); assertFalse(HostGamepad.isController(0x1002 /* touch screen */))
    }

    @Test fun offeredToAnyMachineFromAndroid31() {
        assertTrue(VirtualInputPolicy.gamepadSupported(false, false, false, 12))
        assertTrue(VirtualInputPolicy.gamepadSupported(false, false, false, 37))
        assertFalse(VirtualInputPolicy.gamepadSupported(false, false, false, 11))
        assertFalse(VirtualInputPolicy.gamepadSupported(true, false, false, 30))     // recovery
        assertFalse(VirtualInputPolicy.gamepadSupported(false, true, false, 30))     // framework-less boot
        assertFalse(VirtualInputPolicy.gamepadSupported(false, false, true, 30))     // pre-1.0
    }

    @Test fun settingSurvivesJsonAndIsOffByDefault() {
        assertTrue(VmSettings.fromJson(VmSettings(gamepad = true).toJson()).gamepad)
        assertFalse(VmSettings.fromJson(org.json.JSONObject()).gamepad)
        assertFalse(VmSettings().gamepad)
    }
}
