/* AEmulator Plus addition. GPL-3.0; see LICENSE. */
package app.aemu.core

import org.junit.Assert.*
import org.junit.Test

/**
 * The minui of Android 1.0 / 1.1 opens /dev/tty0 and runs KDSETMODE before it opens fb0 and returns silently when either fails
 * (the recovery then runs without a picture); from Android 1.5 a missing tty0 is fine and an unusable one is fatal.
 */
class RecoveryTty0Test {
    @Test fun android10And11NeedTheNode() {
        assertTrue(RecoveryImage.needsTty0(1))      // 1.0, and pre-1.0 builds (run as API 1, LegacyFirmware.PRE_RELEASE_API)
        assertTrue(RecoveryImage.needsTty0(2))      // 1.1
    }

    @Test fun cupcakeAndLaterDoNot() {
        for (api in 3..37) assertFalse("api $api", RecoveryImage.needsTty0(api))
    }

    @Test fun unknownApiKeepsTheOldBehaviour() {
        assertFalse(RecoveryImage.needsTty0(0))     // prepare()'s default when the caller does not know
        assertFalse(RecoveryImage.needsTty0(-1))
    }

    @Test fun preReleaseImagesAreCovered() {
        assertTrue(RecoveryImage.needsTty0(LegacyFirmware.PRE_RELEASE_API))
    }
}
