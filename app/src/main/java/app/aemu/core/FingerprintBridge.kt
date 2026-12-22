package app.aemu.core

import kotlin.concurrent.thread

/**
 * Fingerprint emulation bridge for guest VMs.
 * Allows simulating fingerprint sensor events on the guest system:
 *  - touch(fingerId): simulates touching sensor with enrolled finger (authentication match)
 *  - touchReject(): simulates touching sensor with unrecognized finger (authentication failure)
 *  - enroll(fingerId): enrolls a new finger
 *  - remove(fingerId): removes an enrolled finger
 *  - setPin(pin) / clearPin(pin): the screen lock the guest asks for before it uses a sensor
 */
class FingerprintBridge(
    private val vm: GuestVm,
    private val log: (String) -> Unit
) {
    /**
     * Simulates touching the fingerprint sensor with [fingerId] (default 1).
     */
    fun touch(fingerId: Int = 1, onResult: ((Boolean) -> Unit)? = null) {
        thread {
            val cmd = "cmd fingerprint touch $fingerId || cmd biometrics finger touch $fingerId || cmd fingerprint fingerprint_touch $fingerId"
            val out = vm.guestShell(cmd, 15_000).trim()
            val ok = out.isNotEmpty() && !out.contains("Error", ignoreCase = true) && !out.contains("Unknown command", ignoreCase = true)
            log("fingerprint: touch $fingerId output='$out' ok=$ok")
            onResult?.invoke(ok)
        }
    }

    /**
     * Simulates touching the sensor with an unrecognized finger (rejection/mismatch).
     */
    fun touchReject(onResult: ((Boolean) -> Unit)? = null) {
        thread {
            val cmd = "cmd fingerprint touch 0 || cmd biometrics finger touch 0"
            val out = vm.guestShell(cmd, 15_000).trim()
            val ok = out.isNotEmpty() && !out.contains("Error", ignoreCase = true) && !out.contains("Unknown command", ignoreCase = true)
            log("fingerprint: touch reject output='$out' ok=$ok")
            onResult?.invoke(ok)
        }
    }

    /**
     * Enrolls finger [fingerId].
     */
    fun enroll(fingerId: Int = 1, onResult: ((Boolean) -> Unit)? = null) {
        thread {
            val cmd = "cmd fingerprint enroll $fingerId || cmd biometrics finger enroll $fingerId"
            val out = vm.guestShell(cmd, 15_000).trim()
            val ok = out.isNotEmpty() && !out.contains("Error", ignoreCase = true) && !out.contains("Unknown command", ignoreCase = true)
            log("fingerprint: enroll $fingerId output='$out' ok=$ok")
            onResult?.invoke(ok)
        }
    }

    /**
     * Removes enrolled finger [fingerId].
     */
    fun remove(fingerId: Int = 1, onResult: ((Boolean) -> Unit)? = null) {
        thread {
            val cmd = "cmd fingerprint remove $fingerId || cmd biometrics finger remove $fingerId"
            val out = vm.guestShell(cmd, 15_000).trim()
            val ok = out.isNotEmpty() && !out.contains("Error", ignoreCase = true) && !out.contains("Unknown command", ignoreCase = true)
            log("fingerprint: remove $fingerId output='$out' ok=$ok")
            onResult?.invoke(ok)
        }
    }

    /**
     * Puts [pin] on the guest's lock screen.
     *
     * A fingerprint sensor is only asked for when the device has a secure lock screen: without one
     * the guest's FingerprintManager refuses every touch, so the emulated sensor is of no use. The
     * lock screen itself is the framework's own `locksettings` command (see [GuestLockScreen]).
     */
    fun setPin(pin: String, onResult: ((Boolean) -> Unit)? = null) {
        thread {
            val cmds = GuestLockScreen.setPinCommands(pin, vm.img.api)
            if (cmds.isEmpty()) {
                log("fingerprint: no locksettings command for this guest")
                onResult?.invoke(false)
                return@thread
            }
            val (ok, out) = runFirst(cmds)
            log("fingerprint: set lock screen pin ok=$ok output='$out'")
            onResult?.invoke(ok)
        }
    }

    /** Takes the lock screen's PIN away again, so the guest stops asking for one. */
    fun clearPin(pin: String, onResult: ((Boolean) -> Unit)? = null) {
        thread {
            val cmds = GuestLockScreen.clearPinCommands(pin, vm.img.api)
            if (cmds.isEmpty()) {
                log("fingerprint: no locksettings command for this guest")
                onResult?.invoke(false)
                return@thread
            }
            val (ok, out) = runFirst(cmds)
            log("fingerprint: clear lock screen pin ok=$ok output='$out'")
            onResult?.invoke(ok)
        }
    }

    /** the first of [cmds] the guest takes; the output of the last one otherwise */
    private fun runFirst(cmds: List<String>): Pair<Boolean, String> {
        var last = ""
        for (cmd in cmds) {
            val out = runCatching { vm.guestShell(cmd, 15_000).trim() }.getOrDefault("")
            last = out
            val ok = out.isNotEmpty() &&
                !out.contains("Error", ignoreCase = true) &&
                !out.contains("Unknown command", ignoreCase = true) &&
                !out.contains("Exception", ignoreCase = true)
            if (ok) return true to out
        }
        return false to last
    }
}
