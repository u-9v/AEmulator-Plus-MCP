package app.aemu.core

import org.junit.Assert.*
import org.junit.Test

/**
 * Added for AEmulator Plus X (2026-12-17): the lock screen the emulated fingerprint needs.
 */
class GuestLockScreenTest {

    @Test fun onlyDigitsOfTheRightLengthAreAPin() {
        assertTrue(GuestLockScreen.isValidPin("1234"))
        assertTrue(GuestLockScreen.isValidPin("0000"))
        assertTrue(GuestLockScreen.isValidPin("1234567890123456"))
        assertFalse(GuestLockScreen.isValidPin("123"))
        assertFalse(GuestLockScreen.isValidPin("12345678901234567"))
        assertFalse(GuestLockScreen.isValidPin("12a4"))
        assertFalse(GuestLockScreen.isValidPin("12 4"))
        assertFalse(GuestLockScreen.isValidPin(""))
    }

    @Test fun theLockIsSetWithTheFrameworksOwnCommand() {
        val cmds = GuestLockScreen.setPinCommands("1234", 23)
        assertEquals(1, cmds.size)
        assertEquals("locksettings set-pin 1234", cmds[0])
    }

    @Test fun anOldGuestHasNoCommandForIt() {
        assertTrue(GuestLockScreen.setPinCommands("1234", 20).isEmpty())
        assertTrue(GuestLockScreen.setPinCommands("1234", 21).isNotEmpty())
        assertFalse(GuestLockScreen.supported(20))
        assertTrue(GuestLockScreen.supported(21))
    }

    @Test fun aPinTheGuestWouldNotTakeIsRefused() {
        assertTrue(GuestLockScreen.setPinCommands("12", 23).isEmpty())
        assertTrue(GuestLockScreen.setPinCommands("abcd", 23).isEmpty())
    }

    @Test fun theLockIsTakenAwayWithAndWithoutTheOldPin() {
        val cmds = GuestLockScreen.clearPinCommands("1234", 23)
        assertEquals(2, cmds.size)
        assertEquals("locksettings clear --old 1234", cmds[0])
        assertEquals("locksettings clear", cmds[1])
        // a PIN that is not one cannot be handed over, but the lock still goes away
        assertEquals(listOf("locksettings clear"), GuestLockScreen.clearPinCommands("", 23))
    }

    @Test fun theFingerprintNeedsTheLockFromApi23On() {
        assertFalse(GuestLockScreen.fingerprintSupported(22))
        assertTrue(GuestLockScreen.fingerprintSupported(23))
        assertTrue(GuestLockScreen.fingerprintSupported(34))
    }
}
