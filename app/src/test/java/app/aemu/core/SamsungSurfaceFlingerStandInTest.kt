package app.aemu.core

import org.junit.Assert.assertTrue
import org.junit.Test

class SamsungSurfaceFlingerStandInTest {
    @Test
    fun nougatAndOtherPreTrebleReleasesContainSurfaceFlingerStandInServices() {
        for (api in listOf(21, 22, 23, 24, 25, 26)) {
            val standIns = Kernel64.standInServices(api)
            assertTrue("API $api must contain Exynos.HWCService", standIns.containsKey("Exynos.HWCService"))
            assertTrue("API $api must contain SveService", standIns.containsKey("SveService"))
            assertTrue("API $api must contain display.qservice", standIns.containsKey("display.qservice"))
            assertTrue(standIns.getValue("display.qservice").contains("display.qservice"))
            assertTrue(standIns.getValue("SveService").contains("SveService"))
            assertTrue(standIns.getValue("Exynos.HWCService").contains("Exynos.HWCService"))
        }
    }
}
