package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** uname -v (QEMU_UNAME_VERSION) and /proc/version must carry the same build counter, flags and date. */
class KernelVersionTest {
    private val date = "Wed Aug 26 19:16:09 CST 2020"

    @Test fun procVersionEndsWithUnameVersion() {
        val s = VmSettings(kernel = "4.9.112", kernelBuild = "7", kernelFlags = "SMP PREEMPT", kernelDate = date)
        val v = VmSettings.kernelVersion(s)
        assertEquals("#7 SMP PREEMPT $date", v)
        assertTrue(VmSettings.procVersion(s).trimEnd().endsWith(v))
    }

    @Test fun blankSettingsUseGuestBuildDate() {
        val v = VmSettings.kernelVersion(VmSettings(), "Mon Jan 1 00:00:00 UTC 2024")
        assertEquals("#1 SMP PREEMPT Mon Jan 1 00:00:00 UTC 2024", v)
        assertTrue(VmSettings.procVersion(VmSettings(), 30, "Mon Jan 1 00:00:00 UTC 2024").trimEnd().endsWith(v))
    }

    @Test fun longFullBannerKeepsItsDate() {
        val line = "Linux version 5.10.43-android12-9-00001-gabcdef012345-ab7654321 (android-build@abfarm-host-12345.example) " +
            "(Android (7284624, based on r416183b) clang version 12.0.5, LLD 12.0.5) #1 SMP PREEMPT Thu Jul 15 11:22:33 UTC 2021"
        assertTrue(line.length > VmSettings.KERNEL_MAX)
        val s = VmSettings(kernel = VmSettings.cleanKernelField(line))
        assertEquals("#1 SMP PREEMPT Thu Jul 15 11:22:33 UTC 2021", VmSettings.kernelVersion(s))
        assertEquals(line + "\n", VmSettings.procVersion(s))
    }
}
