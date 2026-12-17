package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class GuestPreloadHookTest {
    private val hook = "/vendor/lib/libaemu_attest.so"

    @Test fun qemuKeepsTheXattrShimAndAddsTheHook() {
        val e = mutableMapOf("LD_PRELOAD" to hook, "QEMU_SET_ENV" to "A=b,LD_PRELOAD=/vendor/lib/libaemuxattr.so")
        GuestRunner.qemuGuestPreload(e, hook)
        assertEquals("A=b,LD_PRELOAD=/vendor/lib/libaemuxattr.so:$hook", e["QEMU_SET_ENV"])
        assertFalse("LD_PRELOAD" in e)
    }

    @Test fun dhdKeepsTheShimsAndAddsTheHook() {
        val e = mutableMapOf("LD_PRELOAD" to hook, "DHD_ENV_LD_PRELOAD" to GuestPreload.SHIM)
        GuestRunner.dhdGuestPreload(e, hook)
        assertEquals("${GuestPreload.SHIM}:$hook", e["DHD_ENV_LD_PRELOAD"])
        assertFalse("LD_PRELOAD" in e)
    }
}
