package app.aemu.core

import android.telephony.TelephonyManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkTypeTest {
    @Test fun nrVariantsHaveDistinctIdsAndMapToWireRat20() {
        val nr = listOf(
            NetworkType.NR_NSA,
            NetworkType.NR_SA,
            NetworkType.NR_NSA_MMWAVE,
            NetworkType.NR_SA_MMWAVE,
        )
        assertEquals(nr.size, nr.toSet().size)
        for (tech in nr) {
            assertTrue(NetworkType.isNr(tech))
            assertEquals(NetworkType.NR_NSA, NetworkType.radioTech(tech))
        }
        assertFalse(NetworkType.isNr(NetworkType.LTE))
        assertFalse(NetworkType.isNr(NetworkType.LTE_CA))
        assertEquals(NetworkType.LTE, NetworkType.radioTech(NetworkType.LTE))
        assertEquals(NetworkType.LTE_CA, NetworkType.radioTech(NetworkType.LTE_CA))
    }

    @Test fun nrSaAndMmWaveFlagsMatchEachVariant() {
        assertFalse(NetworkType.isNrSa(NetworkType.NR_NSA))
        assertFalse(NetworkType.isMmWave(NetworkType.NR_NSA))

        assertTrue(NetworkType.isNrSa(NetworkType.NR_SA))
        assertFalse(NetworkType.isMmWave(NetworkType.NR_SA))

        assertFalse(NetworkType.isNrSa(NetworkType.NR_NSA_MMWAVE))
        assertTrue(NetworkType.isMmWave(NetworkType.NR_NSA_MMWAVE))

        assertTrue(NetworkType.isNrSa(NetworkType.NR_SA_MMWAVE))
        assertTrue(NetworkType.isMmWave(NetworkType.NR_SA_MMWAVE))

        assertFalse(NetworkType.isNrSa(NetworkType.LTE))
        assertFalse(NetworkType.isMmWave(NetworkType.LTE))
    }

    @Test fun halRatCommandEncodesRatSaAndMmWave() {
        assertEquals("rat 14 0 0", NetworkType.halRatCommand(NetworkType.LTE))
        assertEquals("rat 19 0 0", NetworkType.halRatCommand(NetworkType.LTE_CA))
        assertEquals("rat 20 0 0", NetworkType.halRatCommand(NetworkType.NR_NSA))
        assertEquals("rat 20 1 0", NetworkType.halRatCommand(NetworkType.NR_SA))
        assertEquals("rat 20 0 1", NetworkType.halRatCommand(NetworkType.NR_NSA_MMWAVE))
        assertEquals("rat 20 1 1", NetworkType.halRatCommand(NetworkType.NR_SA_MMWAVE))
    }

    @Test fun availabilityGatesNrOnApi29AndModernHal() {
        val nr = setOf(
            NetworkType.NR_NSA,
            NetworkType.NR_SA,
            NetworkType.NR_NSA_MMWAVE,
            NetworkType.NR_SA_MMWAVE,
        )

        val api28 = NetworkType.available(api = 28, modernHal = true).map { it.tech }.toSet()
        assertTrue(api28.intersect(nr).isEmpty())

        val api29LegacyHal = NetworkType.available(api = 29, modernHal = false).map { it.tech }.toSet()
        assertTrue(api29LegacyHal.intersect(nr).isEmpty())

        val api29ModernHal = NetworkType.available(api = 29, modernHal = true).map { it.tech }.toSet()
        assertTrue(api29ModernHal.containsAll(nr))
        assertFalse(api29ModernHal.contains(NetworkType.LTE_CA))
        assertFalse(api29ModernHal.contains(NetworkType.GSM))
        assertFalse(api29ModernHal.contains(NetworkType.TD_SCDMA))

        val api35ModernHal = NetworkType.available(api = 35, modernHal = true).map { it.tech }.toSet()
        assertTrue(api35ModernHal.containsAll(nr))
        assertTrue(api35ModernHal.contains(NetworkType.LTE_CA))
        assertTrue(api35ModernHal.contains(NetworkType.GSM))
        assertTrue(api35ModernHal.contains(NetworkType.TD_SCDMA))

        val cdma = NetworkType.available(api = 34, cdma = true, lteOnCdma = true, modernHal = true).map { it.tech }.toSet()
        assertTrue(cdma.intersect(nr).isEmpty())
    }

    @Test fun preferredModeAndNetworkMaskIncludeNrForAll5gVariants() {
        val nr = listOf(
            NetworkType.NR_NSA,
            NetworkType.NR_SA,
            NetworkType.NR_NSA_MMWAVE,
            NetworkType.NR_SA_MMWAVE,
        )
        val lteMask = NetworkType.preferredNetworkMask(NetworkType.LTE)
        for (tech in nr) {
            assertEquals(26, NetworkType.preferredMode(tech))
            assertEquals(lteMask or TelephonyManager.NETWORK_TYPE_BITMASK_NR, NetworkType.preferredNetworkMask(tech))
        }
        assertEquals(9, NetworkType.preferredMode(NetworkType.LTE))
        assertEquals(9, NetworkType.preferredMode(NetworkType.LTE_CA))
        assertEquals(18, NetworkType.preferredMode(NetworkType.TD_SCDMA))
        assertEquals(1, NetworkType.preferredMode(NetworkType.EDGE))
    }

    @Test fun normalizeAndSanitizeHandle5gFallbacks() {
        val nr = listOf(
            NetworkType.NR_NSA,
            NetworkType.NR_SA,
            NetworkType.NR_NSA_MMWAVE,
            NetworkType.NR_SA_MMWAVE,
        )
        for (tech in nr) {
            assertEquals(tech, NetworkType.normalize(tech))
            assertEquals(tech, NetworkType.sanitize(tech, api = 29, modernHal = true))
            assertEquals(tech, NetworkType.sanitize(tech, api = 34, modernHal = true))
            assertEquals(NetworkType.LTE, NetworkType.sanitize(tech, api = 29, modernHal = false))
            assertEquals(NetworkType.LTE, NetworkType.sanitize(tech, api = 28, modernHal = true))
            assertEquals(NetworkType.HSPA, NetworkType.sanitize(tech, api = 13, modernHal = true))
            assertEquals(NetworkType.DEFAULT_CDMA, NetworkType.sanitize(tech, api = 34, cdma = true, modernHal = true))
        }
        assertEquals(NetworkType.DEFAULT, NetworkType.normalize(999))
    }
}
