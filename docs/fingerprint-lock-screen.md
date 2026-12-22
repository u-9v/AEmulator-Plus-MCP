# The lock screen of the emulated fingerprint

The ⋮ menu of a running guest has **Fingerprint**, which simulates a finger on the sensor of the
guest (touch, reject, enroll, remove). A fingerprint sensor is only asked for when the device has a
**secure lock screen**: without one the guest’s own `FingerprintManager` refuses every touch (“No
hardware”, “Not enrolled”), so the emulated sensor cannot be used at all.

The fingerprint dialog therefore has two more buttons (Android 6.0 and newer, API 23):

| Button | What it does |
|---|---|
| **Put a PIN on the lock screen** | sets a PIN on the guest’s lock screen (`locksettings set-pin <pin>`) |
| **Take the PIN away** | removes it again (`locksettings clear --old <pin>`, and `locksettings clear` for the releases that do not want the old one) |

The PIN is 4 to 16 digits; the guest is told what it accepted in the log of the machine.

## How it works

`GuestLockScreen.kt` builds the commands (and says which releases can have them: `locksettings` is
there from Android 5.0 on, a fingerprint sensor from Android 6.0 on), `FingerprintBridge.kt` runs
them in the guest through the same shell the other fingerprint commands use, and the dialog of
`VmActivity.kt` shows the buttons and their result.

The commands act on the user the shell runs as, which is the primary one (0) — the same lock screen
the guest’s own settings show.
