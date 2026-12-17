/* Added for AEmulator Plus, 2026-12-16: editable on-screen controls (what a binding can be). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.util.Locale

/** The things the controls editor offers to bind an element to, with the short names it shows. */
object PadChoices {
    /** Buttons of the guest's gamepad, in the order the picker lists them. */
    val padButtons: List<Pair<String, Int>> = listOf(
        "A" to GamepadProtocol.BTN_A, "B" to GamepadProtocol.BTN_B, "X" to GamepadProtocol.BTN_X, "Y" to GamepadProtocol.BTN_Y,
        "L1" to GamepadProtocol.BTN_TL, "R1" to GamepadProtocol.BTN_TR, "L2" to GamepadProtocol.BTN_TL2, "R2" to GamepadProtocol.BTN_TR2,
        "Select" to GamepadProtocol.BTN_SELECT, "Start" to GamepadProtocol.BTN_START, "Mode" to GamepadProtocol.BTN_MODE,
        "L3" to GamepadProtocol.BTN_THUMBL, "R3" to GamepadProtocol.BTN_THUMBR,
    )

    val dpadDirections: List<Pair<String, Int>> = listOf("↑" to 0, "↓" to 1, "←" to 2, "→" to 3)

    /** Groups of keyboard keys (name of the group, then the keys with their Linux scan codes). */
    val keyGroups: List<Pair<String, List<Pair<String, Int>>>> = listOf(
        "Letters" to ("QWERTYUIOP".mapIndexed { i, c -> c.toString() to 16 + i } +
            "ASDFGHJKL".mapIndexed { i, c -> c.toString() to 30 + i } +
            "ZXCVBNM".mapIndexed { i, c -> c.toString() to 44 + i }).sortedBy { it.first },
        "Numbers" to (("1234567890").mapIndexed { i, c -> c.toString() to if (i == 9) 11 else i + 2 }),
        "Move" to listOf(
            "↑" to VirtualKeys.UP, "↓" to VirtualKeys.DOWN, "←" to VirtualKeys.LEFT, "→" to VirtualKeys.RIGHT,
            "Home" to VirtualKeys.HOME, "End" to 107, "PgUp" to VirtualKeys.PAGE_UP, "PgDn" to VirtualKeys.PAGE_DOWN,
        ),
        "Control" to listOf(
            "Space" to VirtualKeys.SPACE, "Enter" to VirtualKeys.ENTER, "Esc" to VirtualKeys.ESC, "Tab" to VirtualKeys.TAB,
            "Backspace" to VirtualKeys.BACKSPACE, "Delete" to VirtualKeys.DELETE, "Insert" to VirtualKeys.INSERT,
            "Shift" to VirtualKeys.SHIFT, "Ctrl" to VirtualKeys.CTRL, "Alt" to VirtualKeys.ALT, "Caps" to VirtualKeys.CAPS,
        ),
        "Function" to ((1..10).map { "F$it" to 58 + it } + listOf("F11" to 87, "F12" to 88)),
        "Symbols" to listOf(
            "-" to 12, "=" to 13, "[" to 26, "]" to 27, "\\" to 43, ";" to 39, "'" to 40, "," to 51, "." to 52, "/" to 53, "`" to 41,
        ),
    )

    private val keyNames: Map<Int, String> by lazy { keyGroups.flatMap { it.second }.associate { (n, c) -> c to n } }

    fun keyName(code: Int): String = keyNames[code] ?: "#$code"

    fun padName(code: Int): String = padButtons.firstOrNull { it.second == code }?.first ?: "#$code"

    /** A short name for what [b] drives, without saying which kind it is (the editor shows the kind next to it). */
    fun name(b: PadBinding): String = when (b.kind) {
        BindKind.NONE -> "–"
        BindKind.PAD -> padName(b.code)
        BindKind.DPAD -> dpadDirections.firstOrNull { it.second == b.code }?.first ?: "#${b.code}"
        BindKind.TRIGGER -> if (b.code == 0) "L2" else "R2"
        BindKind.KEY -> keyName(b.code)
        BindKind.TOUCH -> String.format(Locale.ROOT, "%d%%, %d%%", Math.round(b.x * 100), Math.round(b.y * 100))
    }

    /** The slot names of a four-way element, in the order of its bindings. */
    val directionNames = listOf("↑", "↓", "←", "→")
}
