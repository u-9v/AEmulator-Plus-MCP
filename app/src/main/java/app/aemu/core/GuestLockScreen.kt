/* Added for AEmulator Plus X (2026-12-17): a screen lock for the emulated fingerprint.
 * GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

/**
 * The lock screen the emulated fingerprint needs.
 *
 * A fingerprint sensor is only asked for when the device has a secure lock screen: without one the
 * guest's FingerprintManager refuses every touch ("No hardware", "Not enrolled"), so the emulated
 * sensor cannot be used at all. This object builds the commands that put a PIN on the guest's lock
 * screen and take it away again.
 *
 * `locksettings` is the framework's own shell command (Lollipop on, API 21); it acts on the user the
 * shell runs as, which is the primary one (0). A fingerprint sensor itself only exists from API 23
 * on, so that is the range the lock is meant for.
 */
object GuestLockScreen {
    /** the first release with the `locksettings` command (Android 5.0) */
    const val MIN_API = 21
    /** the first release with a fingerprint sensor (Android 6.0) */
    const val FINGERPRINT_MIN_API = 23
    /** the shortest and the longest PIN the guest's locksettings takes */
    const val MIN_PIN = 4
    const val MAX_PIN = 16

    /** true when [pin] is a PIN the guest's locksettings accepts: digits only, of a length it takes */
    fun isValidPin(pin: String): Boolean =
        pin.length in MIN_PIN..MAX_PIN && pin.all { it in '0'..'9' }

    /**
     * The commands that put [pin] on the lock screen, best first. Empty when the guest is too old
     * for them or the PIN is not one it would take.
     */
    fun setPinCommands(pin: String, api: Int): List<String> {
        if (api < MIN_API || !isValidPin(pin)) return emptyList()
        return listOf("locksettings set-pin $pin")
    }

    /**
     * The commands that take the lock screen's PIN away again, best first: with the old PIN, which
     * the framework asks for, and without it, for the releases that do not want it.
     */
    fun clearPinCommands(pin: String, api: Int): List<String> {
        if (api < MIN_API) return emptyList()
        val out = ArrayList<String>()
        if (isValidPin(pin)) out.add("locksettings clear --old $pin")
        out.add("locksettings clear")
        return out
    }

    /** true when the guest has a command for the lock screen at all */
    fun supported(api: Int) = api >= MIN_API

    /** true when the guest's release has a fingerprint sensor, so a lock screen is of use to it */
    fun fingerprintSupported(api: Int) = api >= FINGERPRINT_MIN_API
}
