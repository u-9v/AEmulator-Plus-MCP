/* Modified for AEmulator Plus, 2026-11-25: Xperia Play input method (slider switch and gamepad keys); 2026-12-09: generic gamepad input method. */
package app.aemu.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure logic of the two optional input methods (VM settings › Controls):
 *  - "Mouse": an emulated touchpad replaces the touch screen ([TouchpadProtocol]);
 *  - "Keyboard": an emulated keyboard device ([KeyboardLatch]); never touches the touch screen or the mouse;
 *  - "Keypad": feature-phone keys sent through the ordinary key device ([Keypad]); never disables touch.
 *  - "S-Pen": an extra pen digitizer ([SPenProtocol]); a toggle decides whether touches go to it or to the touch screen.
 *  - "Gamepad": an extra external game controller ([GamepadProtocol]); never touches the touch screen or the keys.
 */
object VirtualKeys {
    const val ESC = 1; const val BACKSPACE = 14; const val TAB = 15; const val ENTER = 28
    const val CTRL = 29; const val SHIFT = 42; const val ALT = 56; const val SPACE = 57; const val CAPS = 58
    const val HOME = 102; const val UP = 103; const val PAGE_UP = 104; const val LEFT = 105; const val RIGHT = 106
    const val END = 107; const val DOWN = 108; const val PAGE_DOWN = 109; const val INSERT = 110; const val DELETE = 111
    const val KPASTERISK = 55; const val SEND = 231; const val ENDCALL = 107
    /** Linux KEY_STAR / KEY_NUMERIC_POUND style codes used by Generic.kl of 5.0+; older layouts map them to nothing, harmless. */
    const val STAR = 522; const val POUND = 523
    const val SELECT = 232
}

/** One key of the floating keyboard. [shifted] is the label shown while Shift is latched. */
data class VKey(val label: String, val code: Int, val weight: Float = 1f, val shifted: String? = null) {
    val isModifier: Boolean get() = code == VirtualKeys.SHIFT || code == VirtualKeys.CTRL || code == VirtualKeys.ALT
}

object VirtualKeyboardLayout {
    private fun k(label: String, code: Int, w: Float = 1f, shifted: String? = null) = VKey(label, code, w, shifted)
    private val numbers = "1234567890"
    private val numShift = "!@#$%^&*()"
    val rows: List<List<VKey>> = listOf(
        listOf(k("Esc", 1, 1.4f)) + numbers.mapIndexed { i, c -> k(c.toString(), if (i == 9) 11 else i + 2, 1f, numShift[i].toString()) } +
            listOf(k("-", 12, 1f, "_"), k("=", 13, 1f, "+"), k("⌫", VirtualKeys.BACKSPACE, 1.5f)),
        listOf(k("Tab", VirtualKeys.TAB, 1.4f)) + "qwertyuiop".mapIndexed { i, c -> k(c.toString(), 16 + i, 1f, c.uppercase()) } +
            listOf(k("[", 26, 1f, "{"), k("]", 27, 1f, "}"), k("\\", 43, 1f, "|")),
        listOf(k("Caps", VirtualKeys.CAPS, 1.7f)) + "asdfghjkl".mapIndexed { i, c -> k(c.toString(), 30 + i, 1f, c.uppercase()) } +
            listOf(k(";", 39, 1f, ":"), k("'", 40, 1f, "\""), k("⏎", VirtualKeys.ENTER, 1.9f)),
        listOf(k("⇧", VirtualKeys.SHIFT, 2.2f)) + "zxcvbnm".mapIndexed { i, c -> k(c.toString(), 44 + i, 1f, c.uppercase()) } +
            listOf(k(",", 51, 1f, "<"), k(".", 52, 1f, ">"), k("/", 53, 1f, "?"), k("↑", VirtualKeys.UP, 1f), k("`", 41, 1f, "~")),
        listOf(k("Ctrl", VirtualKeys.CTRL, 1.6f), k("Alt", VirtualKeys.ALT, 1.4f), k("Home", VirtualKeys.HOME, 1.4f),
            k("␣", VirtualKeys.SPACE, 5f), k("Del", VirtualKeys.DELETE, 1.4f), k("←", VirtualKeys.LEFT), k("↓", VirtualKeys.DOWN), k("→", VirtualKeys.RIGHT)),
    )
}

/**
 * Shift/Ctrl/Alt on a touch keyboard: a tap latches the modifier (held down in the guest) until the next ordinary key
 * has been released, then it is let go. A second tap before that releases it. Caps Lock is an ordinary key.
 */
internal class KeyboardLatch(private val send: (Int, Boolean) -> Unit) {
    private val latched = linkedSetOf<Int>()
    val latchedModifiers: Set<Int> get() = latched
    private val pressed = mutableSetOf<Int>()

    fun tapModifier(code: Int) {
        if (latched.remove(code)) send(code, false) else { latched.add(code); send(code, true) }
    }

    fun down(code: Int) { if (pressed.add(code)) send(code, true) }

    fun up(code: Int) {
        if (!pressed.remove(code)) return
        send(code, false)
        if (latched.isNotEmpty()) { latched.toList().forEach { send(it, false) }; latched.clear() }
    }

    /** Window closed, app backgrounded: nothing may stay held in the guest. */
    fun releaseAll() {
        pressed.toList().forEach { send(it, false) }; pressed.clear()
        latched.toList().forEach { send(it, false) }; latched.clear()
    }
}

/** Buttons of the feature-phone keypad window. */
data class PadKey(val label: String, val code: Int, val sub: String = "")

object Keypad {
    val softLeft = PadKey("◀ Menu", InputService.KEY_MENU)
    val softRight = PadKey("Back ▶", InputService.KEY_BACK)
    val call = PadKey("Call", VirtualKeys.SEND)
    val end = PadKey("End", VirtualKeys.ENDCALL)
    val up = PadKey("▲", VirtualKeys.UP)
    val down = PadKey("▼", VirtualKeys.DOWN)
    val left = PadKey("◀", VirtualKeys.LEFT)
    val right = PadKey("▶", VirtualKeys.RIGHT)
    val ok = PadKey("OK", VirtualKeys.SELECT)
    /** 1-9, then * 0 #, as on a phone keypad. */
    val digits: List<PadKey> = listOf(
        PadKey("1", 2), PadKey("2", 3, "abc"), PadKey("3", 4, "def"),
        PadKey("4", 5, "ghi"), PadKey("5", 6, "jkl"), PadKey("6", 7, "mno"),
        PadKey("7", 8, "pqrs"), PadKey("8", 9, "tuv"), PadKey("9", 10, "wxyz"),
        PadKey("*", VirtualKeys.STAR), PadKey("0", 11, "+"), PadKey("#", VirtualKeys.POUND),
    )
}

/**
 * The Xperia Play's slide-out gamepad (input method "Xperia Play", offered for an R800 machine): its keys go through the
 * ordinary key device like the keypad's, so touch stays on. The codes are the ones the pad has on the real phone: the
 * D-pad is DPAD_UP/DOWN/LEFT/RIGHT, Cross is DPAD_CENTER and Circle is BACK, the other buttons are the gamepad keycodes of
 * Android 2.3 (BUTTON_X for Square, BUTTON_Y for Triangle, BUTTON_L1 / BUTTON_R1 for the shoulders, BUTTON_SELECT,
 * BUTTON_START). Menu is MENU; the PlayStation-certified "Xperia Play" key is sent as BUTTON_MODE. Nothing here is read from
 * the ROM's own gamepad.gl: the emulated key layout (see [keyLayout]) gives the scan codes below their labels.
 *
 * The two analog touchpads of the real phone are not emulated: the firmware reads them through a joystick device
 * (/dev/input/js*) of its own, which the guest shim does not provide.
 */
object XperiaPlayPad {
    /** Linux gamepad scan codes (BTN_X ...); the label each one gets in the guest is in [keyLayout]. */
    const val BTN_X = 307; const val BTN_Y = 308; const val BTN_TL = 310; const val BTN_TR = 311
    const val BTN_SELECT = 314; const val BTN_START = 315; const val BTN_MODE = 316

    val up = PadKey("▲", VirtualKeys.UP)
    val down = PadKey("▼", VirtualKeys.DOWN)
    val left = PadKey("◀", VirtualKeys.LEFT)
    val right = PadKey("▶", VirtualKeys.RIGHT)
    val cross = PadKey("✕", VirtualKeys.SELECT)            // 232: DPAD_CENTER
    val circle = PadKey("○", InputService.KEY_BACK)         // BACK
    val square = PadKey("□", BTN_X)
    val triangle = PadKey("△", BTN_Y)
    val l = PadKey("L", BTN_TL)
    val r = PadKey("R", BTN_TR)
    val select = PadKey("Select", BTN_SELECT)
    val start = PadKey("Start", BTN_START)
    val menu = PadKey("Menu", InputService.KEY_MENU)
    val play = PadKey("Play", BTN_MODE)

    /** Every key of the window, for the tests and to release whatever is held when it closes. */
    val all: List<PadKey> = listOf(up, down, left, right, cross, circle, square, triangle, l, r, select, start, menu, play)

    /** First API level that knows the BUTTON_* labels (Android 2.3); an older layout parser drops the whole file at an unknown label. */
    const val MIN_API = 9

    /** Lines for the emulated key layout (dhd-touch.kl): the scan codes the keys above need and the stock layout does not give a label. */
    fun keyLayout(): String = buildString {
        append("# AEmulator: Xperia Play gamepad (input method \"Xperia Play\")\n")
        append("key $BTN_X BUTTON_X\nkey $BTN_Y BUTTON_Y\nkey $BTN_TL BUTTON_L1\nkey $BTN_TR BUTTON_R1\n")
        append("key $BTN_SELECT BUTTON_SELECT\nkey $BTN_START BUTTON_START\nkey $BTN_MODE BUTTON_MODE\n")
    }
}

/**
 * The Xperia Play's slider as a switch of its own: an evdev device named "AEmulator Slider" that only reports EV_SW / SW_LID
 * (emulated in the guest shim, see native/guestshim/vinput.h, like the S-Pen's digitizer). A phone with a slider reports it as
 * its lid: SW_LID 0 is "lid open" (slider out), 1 is "lid shut". The framework answers an open lid by dismissing the keyguard
 * (config_bypass_keyguard_if_slider_open) and by making the D-pad reachable (config_lidNavigationAccessibility), a shut one
 * by hiding them again. A VM boots with the slider shut; the shim's EVIOCGSW says so, and [InputService] sends the real state
 * as the first event of every connection. Keep the codes in step with vinput.h.
 */
class SliderProtocol {
    /** SW_LID then SYN_REPORT: the lid is open when the slider is out. */
    fun frame(open: Boolean, nanos: Long): ByteArray {
        val b = ByteBuffer.allocate(2 * EV).order(ByteOrder.LITTLE_ENDIAN)
        fun put(type: Int, code: Int, value: Int) {
            b.putInt((nanos / 1_000_000_000).toInt()).putInt(((nanos % 1_000_000_000) / 1000).toInt())
            b.putShort(type.toShort()).putShort(code.toShort()).putInt(value)
        }
        put(EV_SW, SW_LID, if (open) 0 else 1)
        put(EV_SYN, SYN_REPORT, 0)
        return b.array()
    }

    companion object {
        const val NODE_NAME = "AEmulator Slider"
        const val SW_LID = 0
        private const val EV = 16
        private const val EV_SYN = 0; private const val EV_SW = 5
        private const val SYN_REPORT = 0
    }
}

/**
 * The generic gamepad (input method "Gamepad"): an emulated external game controller, an evdev device named "AEmulator Gamepad"
 * (emulated in the guest shim / native runner, see native/guestshim/vinput.h) that the guest's EventHub takes for a USB or
 * Bluetooth pad plugged into the phone. Unlike the Xperia Play pad above it is a device of its own, so the guest sees real
 * joystick axes (two analog sticks, two analog triggers, a hat) next to the buttons, and the phone's own keys and touch screen
 * are left alone. The layout is the one Android's Generic.kl gives every ordinary pad: BTN_A/B/X/Y (south, east, west, north on
 * an Xbox-style pad), the shoulders and thumb clicks, Select/Start/Mode, left stick ABS_X/ABS_Y, right stick ABS_Z/ABS_RZ,
 * triggers ABS_BRAKE/ABS_GAS and the D-pad as ABS_HAT0X/ABS_HAT0Y. The triggers also press BTN_TL2/BTN_TR2, as many pads do, so
 * a game that only reads buttons sees them. Keep the codes and ranges in step with vinput.h and the runner's gamepad_ioctl().
 */
class GamepadProtocol {
    private val down = HashSet<Int>()
    private val axisValue = HashMap<Int, Int>()

    /** Events for [code] going down or up (a BTN_* of [BUTTONS]), or an empty array when nothing changes. */
    fun button(code: Int, pressed: Boolean, nanos: Long): ByteArray {
        if (code !in BUTTONS) return ByteArray(0)
        if (pressed == (code in down)) return ByteArray(0)
        if (pressed) down.add(code) else down.remove(code)
        val w = Writer(2, nanos)
        w.put(EV_KEY, code, if (pressed) 1 else 0); w.syn()
        return w.bytes()
    }

    /**
     * New values for some axes (keys are ABS_* of [AXES], values are clamped into the axis's range). Only the axes that
     * changed are sent, in one frame; an empty array when none did.
     */
    fun axes(values: Map<Int, Int>, nanos: Long): ByteArray {
        val w = Writer(values.size + 1, nanos)
        for ((axis, raw) in values) {
            val range = AXES[axis] ?: continue
            val v = raw.coerceIn(range.first, range.last)
            if (v == (axisValue[axis] ?: 0)) continue
            axisValue[axis] = v
            w.put(EV_ABS, axis, v)
        }
        if (w.count == 0) return ByteArray(0)
        w.syn()
        return w.bytes()
    }

    /** One frame that lets go of every button and centres every axis, for a window that closes or a pad that goes away. */
    fun releaseAll(nanos: Long): ByteArray {
        val w = Writer(down.size + axisValue.size + 1, nanos)
        for (c in down.toList()) w.put(EV_KEY, c, 0)
        for ((a, v) in axisValue.toList()) if (v != 0) w.put(EV_ABS, a, 0)
        down.clear(); axisValue.clear()
        if (w.count == 0) return ByteArray(0)
        w.syn()
        return w.bytes()
    }

    val isIdle: Boolean get() = down.isEmpty() && axisValue.values.all { it == 0 }

    private class Writer(events: Int, private val nanos: Long) {
        private val b = ByteBuffer.allocate(events * EV + EV).order(ByteOrder.LITTLE_ENDIAN)
        var count = 0
            private set
        fun put(type: Int, code: Int, value: Int) {
            b.putInt((nanos / 1_000_000_000).toInt()).putInt(((nanos % 1_000_000_000) / 1000).toInt())
            b.putShort(type.toShort()).putShort(code.toShort()).putInt(value)
            count++
        }
        fun syn() = put(EV_SYN, SYN_REPORT, 0)
        fun bytes(): ByteArray = b.array().copyOf(b.position())
    }

    companion object {
        const val NODE_NAME = "AEmulator Gamepad"
        /** The device's file name in the guest's key layout and input device configuration directories (the name with every odd character an underscore). */
        const val LAYOUT_NAME = "AEmulator_Gamepad"

        const val BTN_A = 304; const val BTN_B = 305; const val BTN_X = 307; const val BTN_Y = 308
        const val BTN_TL = 310; const val BTN_TR = 311; const val BTN_TL2 = 312; const val BTN_TR2 = 313
        const val BTN_SELECT = 314; const val BTN_START = 315; const val BTN_MODE = 316
        const val BTN_THUMBL = 317; const val BTN_THUMBR = 318

        const val ABS_X = 0; const val ABS_Y = 1; const val ABS_Z = 2; const val ABS_RZ = 5
        const val ABS_GAS = 9; const val ABS_BRAKE = 10; const val ABS_HAT0X = 16; const val ABS_HAT0Y = 17

        /** The buttons the device declares, with the label each one gets in the guest (see [keyLayout]). */
        val BUTTONS: Map<Int, String> = linkedMapOf(
            BTN_A to "BUTTON_A", BTN_B to "BUTTON_B", BTN_X to "BUTTON_X", BTN_Y to "BUTTON_Y",
            BTN_TL to "BUTTON_L1", BTN_TR to "BUTTON_R1", BTN_TL2 to "BUTTON_L2", BTN_TR2 to "BUTTON_R2",
            BTN_SELECT to "BUTTON_SELECT", BTN_START to "BUTTON_START", BTN_MODE to "BUTTON_MODE",
            BTN_THUMBL to "BUTTON_THUMBL", BTN_THUMBR to "BUTTON_THUMBR",
        )

        const val STICK_MIN = -32768
        const val STICK_MAX = 32767
        const val STICK_FLAT = 1024
        const val STICK_FUZZ = 16
        const val TRIGGER_MAX = 255

        /** Every axis the device declares: its range (min..max). The label each gets in the guest is in [AXIS_LABELS]. */
        val AXES: Map<Int, IntRange> = linkedMapOf(
            ABS_X to STICK_MIN..STICK_MAX, ABS_Y to STICK_MIN..STICK_MAX,
            ABS_Z to STICK_MIN..STICK_MAX, ABS_RZ to STICK_MIN..STICK_MAX,
            ABS_GAS to 0..TRIGGER_MAX, ABS_BRAKE to 0..TRIGGER_MAX,
            ABS_HAT0X to -1..1, ABS_HAT0Y to -1..1,
        )
        val AXIS_LABELS: Map<Int, String> = linkedMapOf(
            ABS_X to "X", ABS_Y to "Y", ABS_Z to "Z", ABS_RZ to "RZ",
            ABS_GAS to "GAS", ABS_BRAKE to "BRAKE", ABS_HAT0X to "HAT_X", ABS_HAT0Y to "HAT_Y",
        )

        /**
         * First API level that reads joystick axes from a key layout (Android 3.1, which also added the pad keycodes' AXIS_GAS and
         * AXIS_BRAKE): an older layout parser drops the whole file at the first `axis` line, and older input stacks have no
         * joystick class at all.
         */
        const val MIN_API = 12

        /** A stick or trigger position (host side, -1..1) on the stick axis. */
        fun stick(v: Float): Int = if (v.isNaN()) 0 else Math.round(v.coerceIn(-1f, 1f) * STICK_MAX)
        /** A trigger position (host side, 0..1) on the trigger axis. */
        fun trigger(v: Float): Int = if (v.isNaN()) 0 else Math.round(v.coerceIn(0f, 1f) * TRIGGER_MAX)
        /** A host hat or D-pad direction (-1, 0, 1) on a hat axis. */
        fun hat(v: Float): Int = if (v.isNaN()) 0 else if (v < -0.5f) -1 else if (v > 0.5f) 1 else 0

        /**
         * The key layout the guest loads for the device ("AEmulator_Gamepad.kl", written next to the other emulated layouts by
         * [InputService]): the same labels Android's Generic.kl gives a gamepad, spelled out so a firmware whose Generic.kl is
         * older or has been edited (and every 3.x/4.0 one) still labels them. [withAxes] is false for a guest before
         * [MIN_API]; its keys would still work, the axes would make the parser reject the whole file.
         */
        fun keyLayout(withAxes: Boolean = true): String = buildString {
            append("# AEmulator: generic gamepad (input method \"Gamepad\")\n")
            for ((code, label) in BUTTONS) append("key $code $label\n")
            if (withAxes) for ((axis, label) in AXIS_LABELS) append("axis 0x${axis.toString(16).padStart(2, '0')} $label\n")
        }

        /** The input device configuration: an external device, so the guest treats it as a pad someone plugged in. */
        const val DEVICE_CONFIG = "device.internal = 0\n"

        private const val EV = 16
        private const val EV_SYN = 0; private const val EV_KEY = 1; private const val EV_ABS = 3
        private const val SYN_REPORT = 0
    }
}

/**
 * What a physical controller connected to the host phone sends, as the codes of [GamepadProtocol]. Android reports its buttons as
 * KEYCODE_BUTTON_* key events and its sticks, triggers and hat as joystick motion events; the numbers below are those constants.
 * D-pad keys of a pad arrive as KEYCODE_DPAD_* and are turned into the hat by [InputService.padDpad].
 */
object HostGamepad {
    private const val KEYCODE_DPAD_UP = 19; private const val KEYCODE_DPAD_DOWN = 20
    private const val KEYCODE_DPAD_LEFT = 21; private const val KEYCODE_DPAD_RIGHT = 22
    private val buttons: Map<Int, Int> = mapOf(
        96 to GamepadProtocol.BTN_A, 97 to GamepadProtocol.BTN_B, 99 to GamepadProtocol.BTN_X, 100 to GamepadProtocol.BTN_Y,
        102 to GamepadProtocol.BTN_TL, 103 to GamepadProtocol.BTN_TR, 104 to GamepadProtocol.BTN_TL2, 105 to GamepadProtocol.BTN_TR2,
        106 to GamepadProtocol.BTN_THUMBL, 107 to GamepadProtocol.BTN_THUMBR,
        108 to GamepadProtocol.BTN_START, 109 to GamepadProtocol.BTN_SELECT, 110 to GamepadProtocol.BTN_MODE,
    )

    /** The pad button of a KEYCODE_BUTTON_* host key, or null for any other key. */
    fun button(keyCode: Int): Int? = buttons[keyCode]

    /** Which way a host D-pad key points: 0 up, 1 down, 2 left, 3 right, or null for any other key. */
    fun dpad(keyCode: Int): Int? = when (keyCode) {
        KEYCODE_DPAD_UP -> 0; KEYCODE_DPAD_DOWN -> 1; KEYCODE_DPAD_LEFT -> 2; KEYCODE_DPAD_RIGHT -> 3
        else -> null
    }

    /** Is this host input device a game controller (pad or joystick), as opposed to a keyboard or the touch screen? */
    fun isController(sources: Int): Boolean =
        (sources and SOURCE_GAMEPAD) == SOURCE_GAMEPAD || (sources and SOURCE_JOYSTICK) == SOURCE_JOYSTICK

    private const val SOURCE_GAMEPAD = 0x00000401
    private const val SOURCE_JOYSTICK = 0x01000010
}

/**
 * Touchpad frames (multi-touch protocol A, the one every Android from 3.2 reads). The device is a touchpad, not a
 * screen: the guest's own gesture code turns taps into clicks and two fingers into scrolling. Coordinates are
 * normalised to the pad range, so the whole guest screen is the pad.
 */
class TouchpadProtocol(
    /**
     * Multi-touch protocol B (ABS_MT_SLOT, tracking id -1 to lift): what Android 14+ needs. Its touchpad code (the gesture
     * library behind TouchpadInputMapper) does not understand protocol A, never moves the guest's pointer, and so the
     * cursor is never drawn.
     */
    private val slots: Boolean = false,
) {
    data class Contact(val id: Int, val x: Int, val y: Int)

    private var down = false
    private var last: List<Contact> = emptyList()
    private val slotOf = HashMap<Int, Int>()          // protocol B: contact id -> slot
    private val trackingOf = HashMap<Int, Int>()      // protocol B: contact id -> tracking id on the wire
    private var nextTracking = 1

    /** Events for the new contact set, or an empty array when nothing changed. */
    fun frame(now: List<Contact>, nanos: Long): ByteArray {
        if (now.isEmpty() && !down) return ByteArray(0)
        if (now.isNotEmpty() && now == last) return ByteArray(0)
        return if (slots) frameSlots(now, nanos) else frameLegacy(now, nanos)
    }

    private fun frameLegacy(now: List<Contact>, nanos: Long): ByteArray {
        val b = ByteBuffer.allocate((now.size * 6 + 6) * EV).order(ByteOrder.LITTLE_ENDIAN)
        fun put(type: Int, code: Int, value: Int) {
            b.putInt((nanos / 1_000_000_000).toInt()).putInt(((nanos % 1_000_000_000) / 1000).toInt())
            b.putShort(type.toShort()).putShort(code.toShort()).putInt(value)
        }
        for (c in now) {
            put(EV_ABS, ABS_MT_TRACKING_ID, c.id.coerceIn(0, 31))
            put(EV_ABS, ABS_MT_POSITION_X, c.x.coerceIn(0, PAD_MAX))
            put(EV_ABS, ABS_MT_POSITION_Y, c.y.coerceIn(0, PAD_MAX))
            put(EV_ABS, ABS_MT_TOUCH_MAJOR, 40)
            put(EV_ABS, ABS_MT_PRESSURE, 64)
            put(EV_SYN, SYN_MT_REPORT, 0)
        }
        val isDown = now.isNotEmpty()
        if (isDown != down) { put(EV_KEY, BTN_TOUCH, if (isDown) 1 else 0); down = isDown }
        if (!isDown) put(EV_SYN, SYN_MT_REPORT, 0)
        put(EV_SYN, SYN_REPORT, 0)
        last = now
        return b.array().copyOf(b.position())
    }

    private fun frameSlots(now: List<Contact>, nanos: Long): ByteArray {
        val b = ByteBuffer.allocate(((now.size + last.size) * 8 + 12) * EV).order(ByteOrder.LITTLE_ENDIAN)
        fun put(type: Int, code: Int, value: Int) {
            b.putInt((nanos / 1_000_000_000).toInt()).putInt(((nanos % 1_000_000_000) / 1000).toInt())
            b.putShort(type.toShort()).putShort(code.toShort()).putInt(value)
        }
        val nowIds = now.map { it.id }.toSet()
        // contacts that lifted: free their slot with tracking id -1
        for (old in last) if (old.id !in nowIds) {
            val slot = slotOf.remove(old.id) ?: continue
            trackingOf.remove(old.id)
            put(EV_ABS, ABS_MT_SLOT, slot)
            put(EV_ABS, ABS_MT_TRACKING_ID, -1)
        }
        for (c in now.take(SLOTS)) {
            var slot = slotOf[c.id]
            val fresh = slot == null
            if (slot == null) {
                slot = (0 until SLOTS).firstOrNull { it !in slotOf.values } ?: continue
                slotOf[c.id] = slot
                trackingOf[c.id] = nextTracking
                nextTracking = if (nextTracking >= 65535) 1 else nextTracking + 1
            }
            put(EV_ABS, ABS_MT_SLOT, slot)
            if (fresh) put(EV_ABS, ABS_MT_TRACKING_ID, trackingOf.getValue(c.id))
            put(EV_ABS, ABS_MT_POSITION_X, c.x.coerceIn(0, PAD_MAX))
            put(EV_ABS, ABS_MT_POSITION_Y, c.y.coerceIn(0, PAD_MAX))
            put(EV_ABS, ABS_MT_TOUCH_MAJOR, 40)
            put(EV_ABS, ABS_MT_PRESSURE, 64)
        }
        val fingers = slotOf.size
        val isDown = fingers > 0
        if (isDown != down) { put(EV_KEY, BTN_TOUCH, if (isDown) 1 else 0); down = isDown }
        put(EV_KEY, BTN_TOOL_FINGER, if (fingers == 1) 1 else 0)
        put(EV_KEY, BTN_TOOL_DOUBLETAP, if (fingers == 2) 1 else 0)
        put(EV_KEY, BTN_TOOL_TRIPLETAP, if (fingers >= 3) 1 else 0)
        put(EV_SYN, SYN_REPORT, 0)
        last = now
        return b.array().copyOf(b.position())
    }

    /** A click on the pad's own button (BTN_LEFT / BTN_RIGHT). */
    fun button(code: Int, pressed: Boolean, nanos: Long): ByteArray {
        val b = ByteBuffer.allocate(2 * EV).order(ByteOrder.LITTLE_ENDIAN)
        fun put(type: Int, c: Int, value: Int) {
            b.putInt((nanos / 1_000_000_000).toInt()).putInt(((nanos % 1_000_000_000) / 1000).toInt())
            b.putShort(type.toShort()).putShort(c.toShort()).putInt(value)
        }
        put(EV_KEY, code, if (pressed) 1 else 0); put(EV_SYN, SYN_REPORT, 0)
        return b.array()
    }

    companion object {
        const val PAD_MAX = 4095
        const val SLOTS = 10
        const val BTN_LEFT = 272
        const val BTN_RIGHT = 273
        private const val EV = 16
        private const val EV_SYN = 0; private const val EV_KEY = 1; private const val EV_ABS = 3
        private const val SYN_REPORT = 0; private const val SYN_MT_REPORT = 2
        private const val ABS_MT_SLOT = 47; private const val BTN_TOOL_FINGER = 325
        private const val BTN_TOOL_DOUBLETAP = 333; private const val BTN_TOOL_TRIPLETAP = 334
        private const val ABS_MT_TOUCH_MAJOR = 48; private const val ABS_MT_POSITION_X = 53
        private const val ABS_MT_POSITION_Y = 54; private const val ABS_MT_TRACKING_ID = 57; private const val ABS_MT_PRESSURE = 58
        private const val BTN_TOUCH = 330

        fun pad(v: Int, size: Int): Int = if (size <= 1) 0 else (v.toLong() * PAD_MAX / (size - 1)).toInt().coerceIn(0, PAD_MAX)
    }
}

/**
 * The emulated S-Pen digitizer (input method "S-Pen"): what the guest's EventHub reads from the evdev node named sec_e-pen.
 * Single-touch "Wacom" protocol, the one Samsung's Note digitizers speak: ABS_X/ABS_Y, ABS_PRESSURE, ABS_DISTANCE, BTN_TOUCH,
 * BTN_TOOL_PEN (pen in range) and BTN_STYLUS (side button). A pen is one contact: of several fingers down the first one is
 * the pen, and when it lifts the others are ignored until every finger is up, so the pen never jumps to another finger.
 * Like a real pen it hovers before it touches and after it lifts: tool in range, then contact; contact ends, then the tool
 * leaves. [hover] reports the pen in range without contact, and the side button can be pressed while it hovers: that is what
 * opens Samsung's Air Command (the guest's SpenGestureManagerService watches for a stylus hover whose side button goes down
 * and up again within 800 ms without a touch in between). Keep the axis ranges in step with native/guestshim/vinput.h and
 * the runner's spen_ioctl().
 */
class SPenProtocol {
    /** [x] and [y] are 0..[XY_MAX], [pressure] 1..[PRESSURE_MAX] (see [axis] and [pressureOf]). */
    data class Contact(val id: Int, val x: Int, val y: Int, val pressure: Int)

    private var trackId = -1
    private var armed = true          // may a new pen contact start? false from the moment the pen lifts until every finger is up
    private var inRange = false       // BTN_TOOL_PEN
    private var touching = false      // BTN_TOUCH
    private var side = false          // BTN_STYLUS
    private var lastX = -1
    private var lastY = -1
    private var lastPressure = -1

    /** Events for the new set of host contacts, or an empty array when nothing changed. */
    fun frame(now: List<Contact>, button: Boolean, nanos: Long): ByteArray {
        if (now.isEmpty()) armed = true
        val pen: Contact? = when {
            trackId >= 0 -> now.firstOrNull { it.id == trackId }.also { if (it == null) { trackId = -1; armed = now.isEmpty() } }
            armed && now.isNotEmpty() -> now[0].also { trackId = it.id; armed = false }
            else -> null
        }
        val b = ByteBuffer.allocate(24 * EV).order(ByteOrder.LITTLE_ENDIAN)
        fun put(type: Int, code: Int, value: Int) {
            b.putInt((nanos / 1_000_000_000).toInt()).putInt(((nanos % 1_000_000_000) / 1000).toInt())
            b.putShort(type.toShort()).putShort(code.toShort()).putInt(value)
        }
        if (pen == null) {
            if (!inRange) return ByteArray(0)
            // contact ends first (still hovering), then the pen leaves the digitizer's range
            if (touching) {
                if (side) { put(EV_KEY, BTN_STYLUS, 0); side = false }
                put(EV_ABS, ABS_PRESSURE, 0); put(EV_ABS, ABS_DISTANCE, HOVER_DISTANCE); put(EV_KEY, BTN_TOUCH, 0); put(EV_SYN, SYN_REPORT, 0)
                touching = false
            }
            if (side) { put(EV_KEY, BTN_STYLUS, 0); side = false }
            put(EV_ABS, ABS_DISTANCE, 0); put(EV_KEY, BTN_TOOL_PEN, 0); put(EV_SYN, SYN_REPORT, 0)
            inRange = false; lastX = -1; lastY = -1; lastPressure = -1
            return b.array().copyOf(b.position())
        }
        val x = pen.x.coerceIn(0, XY_MAX); val y = pen.y.coerceIn(0, XY_MAX)
        val p = pen.pressure.coerceIn(1, PRESSURE_MAX)
        if (!inRange) {
            put(EV_ABS, ABS_X, x); put(EV_ABS, ABS_Y, y); put(EV_ABS, ABS_PRESSURE, 0); put(EV_ABS, ABS_DISTANCE, HOVER_DISTANCE)
            put(EV_KEY, BTN_TOOL_PEN, 1); put(EV_SYN, SYN_REPORT, 0)
            inRange = true; lastX = x; lastY = y; lastPressure = 0
        }
        if (!touching) {
            // the pen may have been hovering somewhere else (see hover) and may already hold its button
            if (x != lastX) put(EV_ABS, ABS_X, x)
            if (y != lastY) put(EV_ABS, ABS_Y, y)
            put(EV_ABS, ABS_PRESSURE, p); put(EV_ABS, ABS_DISTANCE, 0); put(EV_KEY, BTN_TOUCH, 1)
            if (button != side) put(EV_KEY, BTN_STYLUS, if (button) 1 else 0)
            put(EV_SYN, SYN_REPORT, 0)
            touching = true; side = button; lastPressure = p
        } else {
            val moved = x != lastX || y != lastY
            if (!moved && p == lastPressure && button == side) return ByteArray(0)
            if (x != lastX) put(EV_ABS, ABS_X, x)
            if (y != lastY) put(EV_ABS, ABS_Y, y)
            if (p != lastPressure) put(EV_ABS, ABS_PRESSURE, p)
            if (button != side) { put(EV_KEY, BTN_STYLUS, if (button) 1 else 0); side = button }
            put(EV_SYN, SYN_REPORT, 0)
            lastPressure = p
        }
        lastX = x; lastY = y
        return b.array().copyOf(b.position())
    }

    /** Is the pen currently touching the screen (a contact started by [frame])? */
    val isTouching: Boolean get() = touching

    /**
     * The pen in range but not touching, at ([x], [y]) on the digitizer's axes, with its side [button] up or down. The first
     * call brings the tool into range; later calls send only what changed (position, button). Nothing while a contact is in
     * progress: the contact owns the pen. End the hover with `frame(emptyList(), false, ...)`, which takes the tool out of range.
     */
    fun hover(x0: Int, y0: Int, button: Boolean, nanos: Long): ByteArray {
        if (touching) return ByteArray(0)
        val x = x0.coerceIn(0, XY_MAX); val y = y0.coerceIn(0, XY_MAX)
        val first = !inRange
        if (!first && x == lastX && y == lastY && button == side) return ByteArray(0)
        val b = ByteBuffer.allocate(8 * EV).order(ByteOrder.LITTLE_ENDIAN)
        fun put(type: Int, code: Int, value: Int) {
            b.putInt((nanos / 1_000_000_000).toInt()).putInt(((nanos % 1_000_000_000) / 1000).toInt())
            b.putShort(type.toShort()).putShort(code.toShort()).putInt(value)
        }
        if (first) {
            put(EV_ABS, ABS_X, x); put(EV_ABS, ABS_Y, y); put(EV_ABS, ABS_PRESSURE, 0); put(EV_ABS, ABS_DISTANCE, HOVER_DISTANCE)
            put(EV_KEY, BTN_TOOL_PEN, 1)
            if (button) put(EV_KEY, BTN_STYLUS, 1)
            inRange = true; lastPressure = 0
        } else {
            if (x != lastX) put(EV_ABS, ABS_X, x)
            if (y != lastY) put(EV_ABS, ABS_Y, y)
            if (button != side) put(EV_KEY, BTN_STYLUS, if (button) 1 else 0)
        }
        put(EV_SYN, SYN_REPORT, 0)
        side = button; lastX = x; lastY = y
        return b.array().copyOf(b.position())
    }

    companion object {
        const val XY_MAX = 16383
        const val PRESSURE_MAX = 4095
        const val DISTANCE_MAX = 255
        const val TILT_MAX = 63
        /** ABS_DISTANCE reported while the pen only hovers (just before touching and just after lifting). */
        const val HOVER_DISTANCE = 24
        const val NODE_NAME = "sec_e-pen"
        /**
         * One click of the pen's side button as a series of hover frames: [CLICK_STEPS] holds the button down for
         * (steps * [CLICK_STEP_MS]) ms, which is inside the 0..800 ms window the guest accepts and long enough for the guest
         * to see a hover move that carries the button. Used by [InputService.penButtonClick].
         */
        const val CLICK_STEP_MS = 45L
        const val CLICK_STEPS = 4
        private const val EV = 16
        private const val EV_SYN = 0; private const val EV_KEY = 1; private const val EV_ABS = 3
        private const val SYN_REPORT = 0
        private const val ABS_X = 0; private const val ABS_Y = 1; private const val ABS_PRESSURE = 24; private const val ABS_DISTANCE = 25
        private const val BTN_TOOL_PEN = 320; private const val BTN_TOUCH = 330; private const val BTN_STYLUS = 331

        /** A position inside a view [size] pixels across (0 at the first pixel, [size] at the far edge) on the digitizer's axis. */
        fun axis(v: Float, size: Int): Int = if (size <= 0) 0 else Math.round(v / size * XY_MAX).coerceIn(0, XY_MAX)

        /**
         * Host pressure (0..1) on the digitizer's 0..4095 scale. A finger on most phones reports a constant 1.0 or nothing useful,
         * which would draw every stroke with the heaviest line a pen can make: a finger is mapped into the middle of the range
         * (0.15..0.75), a real stylus on the host keeps its whole range.
         */
        fun pressureOf(host: Float, stylus: Boolean): Int {
            val h = if (host.isNaN()) 1f else host.coerceIn(0f, 1f)
            val level = if (stylus) h else 0.15f + 0.6f * h
            return Math.round(level * PRESSURE_MAX).coerceIn(1, PRESSURE_MAX)
        }
    }
}

/** What the guest must provide for [VmSettings.mouse] and [VmSettings.keyboard]; the keypad needs nothing but the ordinary key device. */
object VirtualInputPolicy {
    /**
     * The emulated evdev nodes (aemu-touchpad, aemu-keyboard) come from the guest shim on the qemu engines (libaemushim,
     * ARM and x86-32 builds) and from the runner's own input emulation on the native arm64 engine (libaemu64_*, any
     * firmware architecture). Recovery and framework-less boots need none. A pre-1.0 build (see [LegacyFirmware]) has no
     * support for it at all: it gets the one combined keypad/keyboard window instead (see [LegacyKeys.rows]).
     */
    @Suppress("UNUSED_PARAMETER")
    fun mouseKeyboardSupported(engine: Engine, arch: GuestArch, recovery: Boolean, nativeUi: Boolean, preRelease: Boolean = false): Boolean =
        !recovery && !nativeUi && !preRelease   // a pre-1.0 build has neither the guest shim's nodes nor a pad-aware input stack

    /**
     * The S-Pen digitizer ([SPenProtocol]) needs the same nodes as the mouse and keyboard, plus a guest that knows stylus
     * tools: Android 4.0 (API 14) added TOOL_TYPE_STYLUS and BTN_TOOL_PEN handling. Older builds would see a second touch screen.
     */
    fun spenSupported(recovery: Boolean, nativeUi: Boolean, preRelease: Boolean, api: Int): Boolean =
        !recovery && !nativeUi && !preRelease && api >= 14

    /**
     * The generic gamepad ([GamepadProtocol]) is an evdev node of its own like the S-Pen's: the guest shim provides it on the qemu
     * engines and the runner on the native arm64 engine. The guest needs the joystick support of Android 3.1
     * ([GamepadProtocol.MIN_API]). Any machine may have it.
     */
    fun gamepadSupported(recovery: Boolean, nativeUi: Boolean, preRelease: Boolean, api: Int): Boolean =
        !recovery && !nativeUi && !preRelease && api >= GamepadProtocol.MIN_API

    /**
     * Only an R800 machine (Sony Ericsson Xperia Play: R800i, R800a, R800at, R800x ...) is offered the Xperia Play input
     * method: the model is what the image's ro.product.model says, "R800" followed by the variant letters.
     */
    fun isXperiaPlayModel(model: String): Boolean = XPERIA_PLAY_MODEL.matches(model.trim())
    private val XPERIA_PLAY_MODEL = Regex("R800[a-z]{0,3}", RegexOption.IGNORE_CASE)

    /**
     * The slider switch ([SliderProtocol]) is a node of the guest shim on the qemu engines (ARM and x86-32 builds); the native
     * arm64 engine's runner has no such node. The gamepad's keys need the BUTTON_* labels of Android 2.3 ([XperiaPlayPad.MIN_API]).
     */
    fun xperiaPlaySupported(engine: Engine, model: String, recovery: Boolean, nativeUi: Boolean, preRelease: Boolean, api: Int): Boolean =
        isXperiaPlayModel(model) && engine != Engine.N64 && !recovery && !nativeUi && !preRelease && api >= XperiaPlayPad.MIN_API
}
