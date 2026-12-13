/* AEmulator Plus, 2026-12-09: gatekeeperd runs as system. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Test

class GatekeeperUserTest {
    @Test fun gatekeeperdRunsAsSystem() {
        val s = InitPlan.asInitUser(GuestService("gatekeeperd", listOf("/system/bin/gatekeeperd", "/data/misc/gatekeeper")))
        assertEquals(1000, s.uid)
        assertEquals(1000, s.gid)
    }

    @Test fun otherServicesAreLeftAlone() {
        val s = GuestService("keystore", listOf("/system/bin/keystore"))
        assertEquals(s, InitPlan.asInitUser(s))
    }
}
