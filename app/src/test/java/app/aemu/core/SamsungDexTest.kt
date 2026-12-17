package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SamsungDexTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun settingsDefaultOffAndRoundTripJson() {
        val defaults = VmSettings()
        assertFalse(defaults.dexEmulation)
        assertFalse(defaults.dexConnected)
        assertEquals(DexConnectionType.DEX_STATION.id, defaults.dexConnectionType)

        val updated = defaults.copy(
            dexEmulation = true,
            dexConnected = true,
            dexConnectionType = DexConnectionType.WIRELESS.id,
        )
        val json = updated.toJson()
        assertTrue(json.optBoolean("dexEmulation"))
        assertTrue(json.optBoolean("dexConnected"))
        assertEquals("wireless", json.optString("dexConnectionType"))

        val restored = VmSettings.fromJson(json)
        assertTrue(restored.dexEmulation)
        assertTrue(restored.dexConnected)
        assertEquals(DexConnectionType.WIRELESS.id, restored.dexConnectionType)
    }

    @Test fun connectionTypeParsing() {
        assertEquals(DexConnectionType.DEX_STATION, DexConnectionType.byId("dex_station"))
        assertEquals(DexConnectionType.DEX_PAD, DexConnectionType.byId("dex_pad"))
        assertEquals(DexConnectionType.WIRELESS, DexConnectionType.byId("wireless"))
        assertEquals(DexConnectionType.MONITOR, DexConnectionType.byId("monitor"))
        assertEquals(DexConnectionType.DEX_STATION, DexConnectionType.byId("unknown"))
    }

    @Test fun compatibleSamsungDevicesDetected() {
        val compatible = listOf(
            // Galaxy S8 and newer
            "Samsung" to "SM-G950F",
            "Samsung" to "SAMSUNG-SM-G950A",
            "Samsung" to "SM-G955U",
            "Samsung" to "SM-G892A",
            "Samsung" to "SM-G960F",
            "Samsung" to "SM-G965U",
            "Samsung" to "SM-G970F",
            "Samsung" to "SM-G973F",
            "Samsung" to "SM-G975F/DS",
            "Samsung" to "SM-G977B",
            "Samsung" to "SM-G980F",
            "Samsung" to "SM-G988B",
            "Samsung" to "SM-G781B",
            "Samsung" to "SM-G990B",
            "Samsung" to "SM-G998U1",
            "Samsung" to "SM-S901B",
            "Samsung" to "SM-S908U",
            "Samsung" to "SM-S911B",
            "Samsung" to "SM-S711B",
            "Samsung" to "SM-S928B",
            "Samsung" to "SM-S721B",
            "Samsung" to "SM-S938B",
            "Samsung" to "SM-S731B",
            "Samsung" to "SM-S948B",
            "Samsung" to "Galaxy S8",
            "Samsung" to "Galaxy S8+",
            "Samsung" to "Galaxy S10e",
            "Samsung" to "Galaxy S20 FE",
            "Samsung" to "Galaxy S24 Ultra",
            "Samsung" to "Galaxy S26 Ultra",
            // Galaxy Note 8 and newer
            "Samsung" to "SM-N950F",
            "Samsung" to "SM-N960U",
            "Samsung" to "SM-N970F",
            "Samsung" to "SM-N975U",
            "Samsung" to "SM-N986B",
            "Samsung" to "Galaxy Note 8",
            "Samsung" to "Galaxy Note8",
            "Samsung" to "Galaxy Note 10+",
            "Samsung" to "Galaxy Note20 Ultra",
            // Entire Galaxy Fold series
            "Samsung" to "SM-F900F",
            "Samsung" to "SM-F916B",
            "Samsung" to "SM-F926B",
            "Samsung" to "SM-F936U",
            "Samsung" to "SM-F946B",
            "Samsung" to "SM-F956B",
            "Samsung" to "SM-F966B",
            "Samsung" to "SM-F976B",
            "Samsung" to "Galaxy Fold",
            "Samsung" to "Galaxy Z Fold2",
            "Samsung" to "Galaxy Z Fold 6",
            "Samsung" to "Galaxy Z TriFold",
            // Galaxy Z Flip 7 and Z Flip 8 (and newer)
            "Samsung" to "SM-F766B",
            "Samsung" to "SM-F776B",
            "Samsung" to "Galaxy Z Flip 7",
            "Samsung" to "Galaxy Z Flip7",
            "Samsung" to "Galaxy Z Flip 8",
            "Samsung" to "Galaxy Z Flip8",
            // Galaxy A90 5G
            "Samsung" to "SM-A908B",
            "Samsung" to "SM-A908N",
            "Samsung" to "Galaxy A90 5G",
            // Galaxy Tab S4 and newer, Tab S6 Lite, Tab S9 FE/FE+, Tab S10 FE/FE+
            "Samsung" to "SM-T830",
            "Samsung" to "SM-T835",
            "Samsung" to "SM-T720",
            "Samsung" to "SM-T860",
            "Samsung" to "SM-P610",
            "Samsung" to "SM-P613",
            "Samsung" to "SM-P620",
            "Samsung" to "SM-T870",
            "Samsung" to "SM-T970",
            "Samsung" to "SM-T730",
            "Samsung" to "SM-X700",
            "Samsung" to "SM-X800",
            "Samsung" to "SM-X900",
            "Samsung" to "SM-X710",
            "Samsung" to "SM-X916B",
            "Samsung" to "SM-X510",
            "Samsung" to "SM-X610",
            "Samsung" to "SM-X820",
            "Samsung" to "SM-X920",
            "Samsung" to "SM-X520",
            "Samsung" to "SM-X620",
            "Samsung" to "Galaxy Tab S4",
            "Samsung" to "Galaxy Tab S6 Lite",
            "Samsung" to "Galaxy Tab S9 FE",
            "Samsung" to "Galaxy Tab S9 FE+",
            "Samsung" to "Galaxy Tab S10 FE",
            "Samsung" to "Galaxy Tab S10 FE+",
            // Galaxy Tab A9+ and Tab A11+
            "Samsung" to "SM-X210",
            "Samsung" to "SM-X216B",
            "Samsung" to "SM-X230",
            "Samsung" to "SM-X236B",
            "Samsung" to "Galaxy Tab A9+",
            "Samsung" to "Galaxy Tab A11+",
            // Japanese carrier S8 / Fold
            "Samsung" to "SC-02J",
            "Samsung" to "SCV44",
            // Empty brand with Samsung model code
            "" to "SM-S928B",
        )
        for ((brand, model) in compatible) {
            assertTrue("Expected DeX-compatible: $brand / $model", SamsungDex.isCompatibleModel(brand, model))
        }
    }

    @Test fun incompatibleDevicesRejected() {
        val incompatible = listOf(
            "Google" to "Pixel 9 Pro",
            "OnePlus" to "CPH2581",
            "Samsung" to "SM-G930F",
            "Samsung" to "SM-G920F",
            "Samsung" to "GT-I9500",
            "Samsung" to "Galaxy S7",
            "Samsung" to "Galaxy S7 edge",
            "Samsung" to "SM-N920C",
            "Samsung" to "SM-N930F",
            "Samsung" to "Galaxy Note 5",
            "Samsung" to "Galaxy Note 7",
            "Samsung" to "SM-G770F",
            "Samsung" to "Galaxy S10 Lite",
            "Samsung" to "SM-N770F",
            "Samsung" to "Galaxy Note 10 Lite",
            "Samsung" to "SM-F700F",
            "Samsung" to "SM-F711B",
            "Samsung" to "SM-F721B",
            "Samsung" to "SM-F731B",
            "Samsung" to "SM-F741B",
            "Samsung" to "SM-F761B",
            "Samsung" to "Galaxy Z Flip 5",
            "Samsung" to "Galaxy Z Flip 6",
            "Samsung" to "Galaxy Z Flip7 FE",
            "Samsung" to "SM-A546B",
            "Samsung" to "SM-A556B",
            "Samsung" to "SM-T820",
            "Samsung" to "Galaxy Tab S3",
            "Samsung" to "SM-X200",
            "Samsung" to "SM-X110",
            "Samsung" to "Galaxy Tab A8",
            "Samsung" to "Galaxy Tab A9",
        )
        for ((brand, model) in incompatible) {
            assertFalse("Expected NOT DeX-compatible: $brand / $model", SamsungDex.isCompatibleModel(brand, model))
        }
    }

    @Test fun sysfsNodesWrittenForAllConnectionTypesAndDisconnect() {
        val root = temp.newFolder("guest_root")
        val logs = mutableListOf<String>()

        SamsungDex.provideSysfsState(root, true, DexConnectionType.DEX_STATION) { logs += it }
        assertEquals("1\n", File(root, "sys/class/switch/dex/state").readText())
        assertEquals("114\n", File(root, "sys/class/switch/dock/state").readText())
        assertEquals("114\n", File(root, "sys/class/switch/ccic_dock/state").readText())
        assertEquals("1\n", File(root, "sys/class/switch/hdmi/state").readText())
        assertEquals("1\n", File(root, "sys/class/dp_sec/dex").readText())
        assertEquals("DeX Station\n", File(root, "sys/class/switch/dock/name").readText())

        SamsungDex.provideSysfsState(root, true, DexConnectionType.DEX_PAD) { logs += it }
        assertEquals("115\n", File(root, "sys/class/switch/dock/state").readText())
        assertEquals("DeX Pad\n", File(root, "sys/class/switch/dock/name").readText())

        SamsungDex.provideSysfsState(root, true, DexConnectionType.WIRELESS) { logs += it }
        assertEquals("1\n", File(root, "sys/class/switch/dex/state").readText())
        assertEquals("0\n", File(root, "sys/class/switch/dock/state").readText())
        assertEquals("0\n", File(root, "sys/class/switch/hdmi/state").readText())
        assertEquals("0\n", File(root, "sys/class/dp_sec/dex").readText())

        SamsungDex.provideSysfsState(root, true, DexConnectionType.MONITOR) { logs += it }
        assertEquals("110\n", File(root, "sys/class/switch/dock/state").readText())
        assertEquals("1\n", File(root, "sys/class/switch/hdmi/state").readText())
        assertEquals("2\n", File(root, "sys/class/dp_sec/dex").readText())

        SamsungDex.provideSysfsState(root, false, DexConnectionType.MONITOR) { logs += it }
        assertEquals("0\n", File(root, "sys/class/switch/dex/state").readText())
        assertEquals("0\n", File(root, "sys/class/switch/dock/state").readText())
        assertEquals("0\n", File(root, "sys/class/switch/hdmi/state").readText())
        assertEquals("0\n", File(root, "sys/class/dp_sec/dex").readText())
        assertEquals("none\n", File(root, "sys/class/switch/dock/name").readText())
    }

    @Test fun propertiesAndCommandsReflectState() {
        val wirelessProps = SamsungDex.properties(true, DexConnectionType.WIRELESS)
        assertEquals("1", wirelessProps["sys.dex.state"])
        assertEquals("dual", wirelessProps["sys.dex.mode"])
        assertEquals("wireless", wirelessProps["sys.dex.connection"])
        assertEquals("1", wirelessProps["sys.dex.wireless"])
        assertEquals("0", wirelessProps["sys.dock.state"])

        val padProps = SamsungDex.properties(true, DexConnectionType.DEX_PAD)
        assertEquals("1", padProps["sys.dex.state"])
        assertEquals("standalone", padProps["sys.dex.mode"])
        assertEquals("dex_pad", padProps["sys.dex.connection"])
        assertEquals("0", padProps["sys.dex.wireless"])
        assertEquals("115", padProps["sys.dock.state"])

        val offProps = SamsungDex.properties(false, DexConnectionType.DEX_STATION)
        assertEquals("0", offProps["sys.dex.state"])
        assertEquals("none", offProps["sys.dex.mode"])
        assertEquals("none", offProps["sys.dex.connection"])
        assertEquals("0", offProps["sys.dock.state"])

        assertTrue(SamsungDex.guestCommand(true, DexConnectionType.DEX_STATION).contains("cmd desktopmode on"))
        assertTrue(SamsungDex.guestCommand(false, DexConnectionType.DEX_STATION).contains("cmd desktopmode off"))
    }
}
