package app.aemu.core

/** Stable IDs in image metadata; unknown IDs and duplicates are ignored. */
enum class NavButton(val id: String, val scanCode: Int) {
    BACK("back", 158), HOME("home", 102), RECENTS("recents", 580), MENU("menu", 139),
    SEARCH("search", 217), POWER("power", 116), VOLUME_DOWN("volume_down", 114),
    VOLUME_UP("volume_up", 115), UP("up", 103), DOWN("down", 108),
    LEFT("left", 105), RIGHT("right", 106), CENTER("center", 353),
    /** Green and red phone keys of feature-phone era handsets: KEY_SEND (CALL) and KEY_END (ENDCALL). */
    CALL("call", 231), END_CALL("end_call", 107),
    /** The two soft keys under the screen of a KaiOS phone (Linux KEY_... codes 357 and 358, SOFT_LEFT / SOFT_RIGHT in its keypad layout). */
    SOFT_LEFT("soft_left", 357), SOFT_RIGHT("soft_right", 358),
    /** Samsung's Lock key, see [LockKey]. Not a choice in the settings: [NavControls.withLockKey] adds it for firmware that has it. */
    LOCK("lock", LockKey.SCAN);
}

object NavControls {
    const val DEFAULT_BUTTONS = "back,home,recents,menu"
    /** Framework-less factory/MMI builds are driven by hardware keys: volume moves the highlight, power selects. */
    const val MMI_BUTTONS = "volume_up,volume_down,power,home,back"
    /** Added for AEmulator Plus (2026-12-13): Firefox OS phones have a Home key, a volume rocker and power; Back is the Escape key Gaia's screens answer to. */
    const val FIREFOX_BUTTONS = "home,back,volume_up,volume_down,power"
    /**
     * Added for AEmulator Plus (2026-12-21): the keypad of a KaiOS phone as the navigation strip: soft keys, the D-pad, its centre key, Call and
     * End (the red key also ends the call and, held, is power). The digits are the Keypad input method's.
     */
    const val KAIOS_BUTTONS = "soft_left,up,center,down,soft_right,left,right,call,back,end_call,volume_up,volume_down,power"
    /**
     * Recoveries (CWM, stock AOSP, vendor ones) have no touch menu on old devices: volume moves the highlight, power
     * selects, back goes up a level. Used while booted into recovery when the user kept the default buttons.
     */
    const val RECOVERY_BUTTONS = "volume_up,volume_down,power,back"
    fun parse(value: String): List<NavButton> = value.split(',').mapNotNull { id ->
        NavButton.entries.firstOrNull { it.id == id.trim() }
    }.distinct()
    /** [buttons] with the Lock key last when the guest has one ([present]), and without it otherwise, whatever was stored. */
    fun withLockKey(buttons: List<NavButton>, present: Boolean): List<NavButton> =
        (buttons - NavButton.LOCK).let { if (present) it + NavButton.LOCK else it }
    fun encode(buttons: List<NavButton>): String = buttons.distinct().joinToString(",") { it.id }
}

/** Fractional relative motion is carried between samples, never discarded per MOVE. */
class TrackballMotion(private val dpPerStep: Float) {
    private var x = 0f
    private var y = 0f
    init { require(dpPerStep.isFinite() && dpPerStep > 0) }
    fun move(dxDp: Float, dyDp: Float, dpad: Boolean): Pair<Int, Int> {
        if (!dxDp.isFinite() || !dyDp.isFinite()) return 0 to 0
        // AOSP trackballs use 6 raw counts per navigation step. Preserve finer motion
        // in real mode so apps can apply their own acceleration/selection sensitivity.
        val scale = (if (dpad) 1f else 6f) / dpPerStep
        x += dxDp * scale
        y += dyDp * scale
        val dx = x.toInt(); val dy = y.toInt()
        x -= dx; y -= dy
        return dx to dy
    }
}

object TrackballEvents {
    fun frame(dx: Int = 0, dy: Int = 0, button: Boolean? = null, nanos: Long): ByteArray {
        val count = (if (dx != 0) 1 else 0) + (if (dy != 0) 1 else 0) + (if (button != null) 1 else 0)
        if (count == 0) return byteArrayOf()
        val b = java.nio.ByteBuffer.allocate((count + 1) * 16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        fun put(type: Int, code: Int, value: Int) {
            b.putInt((nanos / 1_000_000_000).toInt()).putInt(((nanos % 1_000_000_000) / 1000).toInt())
            b.putShort(type.toShort()).putShort(code.toShort()).putInt(value)
        }
        if (dx != 0) put(2, 0, dx) // EV_REL / REL_X
        if (dy != 0) put(2, 1, dy) // EV_REL / REL_Y
        button?.let { put(1, 272, if (it) 1 else 0) } // BTN_MOUSE
        put(0, 0, 0) // SYN_REPORT
        return b.array()
    }
}
