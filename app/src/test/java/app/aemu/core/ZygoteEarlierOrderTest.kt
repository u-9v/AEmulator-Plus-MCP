package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZygoteEarlierOrderTest {
    private fun svc(name: String, bin: String = "/system/bin/$name", onDemand: Boolean = false) =
        GuestService(name, listOf(bin), onDemand = onDemand)

    private val netd = svc("netd")
    private val zygote = svc("zygote", "/system/bin/app_process64")
    private val mediaserver = svc("mediaserver")
    private val audioserver = svc("audioserver")
    private val swcodec = svc("media.swcodec", "/apex/com.android.media.swcodec/bin/mediaswcodec")

    private fun names(l: List<GuestService>) = l.map { it.name }

    @Test fun recognisesTheSoftwareCodecService() {
        assertTrue(InitPlan.isSoftwareCodecService(swcodec))
        assertTrue(InitPlan.isSoftwareCodecService(svc("whatever", "/apex/com.android.media.swcodec/bin/mediaswcodec")))
        assertFalse(InitPlan.isSoftwareCodecService(mediaserver))
    }

    /** the boot of the log: mediaserver asked for the c2 "software" store 3 s before swcodec, behind zygote, registered it */
    @Test fun swcodecComesBeforeZygoteAndMediaserver() {
        val out = InitPlan.zygoteEarlierOrder(listOf(netd), listOf(zygote), listOf(mediaserver, audioserver, swcodec))
        assertEquals(listOf("netd", "media.swcodec", "zygote", "mediaserver", "audioserver"), names(out))
    }

    @Test fun planWithoutSwcodecKeepsTheOrderItHad() {
        val out = InitPlan.zygoteEarlierOrder(listOf(netd), listOf(zygote), listOf(mediaserver, audioserver))
        assertEquals(listOf("netd", "zygote", "mediaserver", "audioserver"), names(out))
    }

    @Test fun anOnDemandSwcodecIsNotMoved() {
        val lazy = swcodec.copy(onDemand = true)
        val out = InitPlan.zygoteEarlierOrder(listOf(netd), listOf(zygote), listOf(mediaserver, lazy))
        assertEquals(listOf("netd", "zygote", "mediaserver", "media.swcodec"), names(out))
    }

    @Test fun noServiceIsLostOrDuplicated() {
        val tail = listOf(mediaserver, swcodec, audioserver)
        val out = InitPlan.zygoteEarlierOrder(listOf(netd), listOf(zygote), tail)
        assertEquals(5, out.size)
        assertEquals((listOf(netd, zygote) + tail).map { it.name }.toSet(), out.map { it.name }.toSet())
    }

    /** GuestVm waits for apexd just before zygote: apexd behind zygote made that wait always time out (15 s) */
    @Test fun apexdComesBeforeZygote() {
        val out = InitPlan.zygoteEarlierOrder(listOf(netd), listOf(zygote), listOf(mediaserver, svc("apexd")))
        assertEquals(listOf("netd", "apexd", "zygote", "mediaserver"), names(out))
    }
}
