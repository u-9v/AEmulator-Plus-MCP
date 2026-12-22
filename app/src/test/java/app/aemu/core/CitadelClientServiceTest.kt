package app.aemu.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CitadelClientServiceTest {
    private fun client(n: String) = TreeFixer.CITADEL_CLIENT_SERVICE.matches(n)

    @Test fun pixelCitadelClientsMatch() {
        // akita (Pixel 8a), Android 17: these abort with "Failed to open citadeld client" when citadeld is missing
        assertTrue(client("android.hardware.weaver-service.citadel"))
        assertTrue(client("android.hardware.authsecret-service.citadel"))
        assertTrue(client("android.hardware.oemlock-service.citadel"))
        assertTrue(client("android.hardware.security.keymint-service.citadel"))
        assertTrue(client("android.hardware.security.sharedsecret-service.citadel"))
    }

    @Test fun citadelDaemonAndToolsAreNotClients() {
        assertFalse(client("citadeld"))
        assertFalse(client("citadel_updater"))
        assertFalse(client("init_citadel"))
    }

    @Test fun otherHalsAreLeftAlone() {
        assertFalse(client("android.hardware.weaver-service.trusty"))
        assertFalse(client("android.hardware.authsecret-service.example"))
        assertFalse(client("android.hardware.weaver-service.citadel.bak"))
        assertFalse(client("android.hardware.sensors@1.0-service"))
    }
}
