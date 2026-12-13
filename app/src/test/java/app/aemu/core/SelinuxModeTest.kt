package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SelinuxModeTest {
    @Test fun unknownIsDisabled() {
        assertEquals(SelinuxMode.DISABLED, SelinuxMode.parse(null))
        assertEquals(SelinuxMode.DISABLED, SelinuxMode.parse("nonsense"))
    }

    @Test fun parsesEveryMode() {
        for (m in SelinuxMode.entries) assertEquals(m, SelinuxMode.parse(m.id))
        assertEquals(SelinuxMode.ENFORCING, SelinuxMode.parse("Enforcing"))
    }

    @Test fun bootArg() {
        assertEquals("permissive", SelinuxMode.PERMISSIVE.bootArg)
        assertEquals("enforcing", SelinuxMode.ENFORCING.bootArg)
        assertNull(SelinuxMode.DISABLED.bootArg)
    }

    @Test fun savedInVmSettings() {
        val s = VmSettings(selinuxMode = SelinuxMode.ENFORCING.id)
        assertEquals(SelinuxMode.ENFORCING.id, VmSettings.fromJson(s.toJson()).selinuxMode)
        assertEquals(SelinuxMode.DISABLED.id, VmSettings.fromJson(org.json.JSONObject()).selinuxMode)
    }
}
