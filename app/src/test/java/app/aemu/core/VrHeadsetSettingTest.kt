package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VrHeadsetSettingTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun defaultOffAndSerializesToFrom() {
        val s = VmSettings()
        assertFalse(s.vrHeadset)
        assertEquals("generic", s.vrHeadsetType)

        val on = s.copy(vrHeadset = true, vrHeadsetType = VrHeadsetType.DAYDREAM.id)
        val json = on.toJson()
        assertTrue(json.optBoolean("vrHeadset"))
        assertEquals("daydream", json.optString("vrHeadsetType"))

        val restored = VmSettings.fromJson(json)
        assertTrue(restored.vrHeadset)
        assertEquals("daydream", restored.vrHeadsetType)
    }

    @Test fun vrHeadsetTypeEnumParsing() {
        assertEquals(VrHeadsetType.CARDBOARD, VrHeadsetType.byId("cardboard"))
        assertEquals(VrHeadsetType.DAYDREAM, VrHeadsetType.byId("daydream"))
        assertEquals(VrHeadsetType.GEARVR, VrHeadsetType.byId("gearvr"))
        assertEquals(VrHeadsetType.OCULUS, VrHeadsetType.byId("oculus"))
        assertEquals(VrHeadsetType.GENERIC, VrHeadsetType.byId("unknown"))
    }

    @Test fun btEmuHasVrHeadsetTemplate() {
        val template = BtEmuTemplates.all.firstOrNull { it.key == "vr_headset" }
        assertTrue(template != null)

        val dev = template!!.build("vr1", "AA:BB:CC:DD:EE:FF")
        assertEquals("Emulated VR Headset", dev.name)
        assertEquals(0x000404, dev.deviceClass)
        assertTrue(dev.requirePairing)
    }

    @Test fun provideVrHeadsetStateWritesSysfsNodes() {
        val root = temp.newFolder("guest_root")
        val logs = mutableListOf<String>()

        LegacyLogoPatch.provideVrHeadsetState(root, true, VrHeadsetType.DAYDREAM) { logs.add(it) }

        val vrState = File(root, "sys/class/switch/vr/state")
        val dockState = File(root, "sys/class/switch/dock/state")
        val gearVrState = File(root, "sys/class/switch/gearvr/state")
        val vrName = File(root, "sys/class/switch/vr/name")

        assertTrue(vrState.isFile)
        assertTrue(dockState.isFile)
        assertTrue(gearVrState.isFile)
        assertTrue(vrName.isFile)

        assertEquals("1\n", vrState.readText())
        assertEquals("9\n", dockState.readText())
        assertEquals("1\n", gearVrState.readText())
        assertEquals("Google Daydream\n", vrName.readText())

        // Test disconnect
        LegacyLogoPatch.provideVrHeadsetState(root, false, VrHeadsetType.DAYDREAM) { logs.add(it) }
        assertEquals("0\n", vrState.readText())
        assertEquals("0\n", dockState.readText())
        assertEquals("0\n", gearVrState.readText())
        assertEquals("none\n", vrName.readText())
    }
}
