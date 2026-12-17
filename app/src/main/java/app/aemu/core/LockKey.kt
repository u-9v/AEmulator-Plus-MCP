package app.aemu.core

import java.io.File

/**
 * Added for AEmulator Plus (2026-12-17): the Lock key of Samsung's Android 1.5 / 2.x handsets (GT-I5700 and kin).
 *
 * Its lock screen says "To unlock phone, press and hold LOCK key". The key is not one of Android's: Samsung's libui adds a
 * label, HOLD, to the keycode table of EventHub (after DUMP, before the WAKE flags), and the board's own layouts
 * (s3c-keypad-rev00x0.kl) map a scan code to it: `key 217 HOLD` (rev0000 / rev0010) or `key 251 HOLD` (rev0020).
 *
 * The emulator's input device has a layout of its own (TreeFixer.keyLayout), so the key needs a scan code there. Samsung's 217
 * is Search in that layout and 251 is not a code any other key of the bar uses but is not a named Linux key; Linux's own
 * KEY_SCREENLOCK (152) is free and says what the key is.
 *
 * Offered only when the firmware has the label: an unknown label in a layout makes the guest reject the whole file (2.3 and
 * later) or stop reading it (0.9 - 2.2), which would take Home, Back and Menu with it.
 */
object LockKey {
    /** Linux KEY_SCREENLOCK; no other key of the app's layout uses it */
    const val SCAN = 152

    /** the label Samsung's EventHub keycode table adds */
    const val LABEL = "HOLD"

    /** the labels either side of it in the table: the first of the keycodes and the first flag after them */
    private const val FIRST = "SOFT_LEFT"
    private const val FLAG = "WAKE_DROPPED"

    /** the table is a few hundred bytes of strings; a HOLD that is far from its neighbours is some other string */
    private const val MAX_SPAN = 4096

    /** where EventHub's label table lives: libui up to 4.0, libinput from 4.1 */
    private val LIBS = listOf("system/lib/libui.so", "system/lib/libinput.so")

    /** the line that goes into the emulator's own layout when [supported] */
    fun layoutLine(): String = "key $SCAN $LABEL\n"

    /** the firmware's keycode table knows the HOLD label */
    fun supported(root: File): Boolean = LIBS.any { rel ->
        val f = File(root, rel)
        f.isFile && f.length() in 1..8_000_000 && runCatching { hasLabel(f.readBytes()) }.getOrDefault(false)
    }

    /**
     * [lib] holds the keycode table with [LABEL] in it: HOLD, SOFT_LEFT before it and WAKE_DROPPED after it, each a whole
     * NUL-terminated string, close together. A library whose compiler has reordered the strings is reported as not having it,
     * which is the safe answer (the button is left out).
     */
    fun hasLabel(lib: ByteArray): Boolean {
        val first = indexOfToken(lib, FIRST, 0)
        if (first < 0) return false
        val hold = indexOfToken(lib, LABEL, first + 1)
        if (hold < 0 || hold - first > MAX_SPAN) return false
        return indexOfToken(lib, FLAG, hold + 1) in (hold + 1)..(first + MAX_SPAN)
    }

    /** the first place at or after [from] where [token] stands as a whole string (NUL before and after), or -1 */
    internal fun indexOfToken(data: ByteArray, token: String, from: Int): Int {
        val t = token.toByteArray(Charsets.US_ASCII)
        var i = maxOf(from, 0)
        val last = data.size - t.size - 1                     // a NUL must follow the token
        while (i <= last) {
            if (data[i + t.size] == 0.toByte() && (i == 0 || data[i - 1] == 0.toByte())) {
                var k = 0
                while (k < t.size && data[i + k] == t[k]) k++
                if (k == t.size) return i
            }
            i++
        }
        return -1
    }
}
