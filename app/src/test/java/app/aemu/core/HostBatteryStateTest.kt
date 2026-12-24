package app.aemu.core

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class HostBatteryStateTest {
    @Test fun hostBatteryDefaultsOnAndCanBeDisabled() {
        assertTrue(VmSettings().hostBattery)
        assertTrue(VmSettings.fromJson(null).hostBattery)
        assertFalse(VmSettings().copy(hostBattery = false).hostBattery)
    }
    @Test fun percentageUsesScaleAndClampsWithoutOverflow() {
        assertEquals(50, HostBatteryState.from(100, 200, 3, 0)!!.percent)
        assertEquals(100, HostBatteryState.from(Int.MAX_VALUE, 1, 3, 0)!!.percent)
        assertEquals(0, HostBatteryState.from(0, 100, 3, 0)!!.percent)
    }
    @Test fun missingBatteryReadingDoesNotInventFullCharge() {
        assertNull(HostBatteryState.from(-1, 100, 3, 0))
        assertNull(HostBatteryState.from(50, 0, 3, 0))
        assertNull(HostBatteryState.from(50, -1, 3, 0))
    }
    @Test fun unpluggedReportsDischargingAndClearsAllChargers() {
        val state = HostBatteryState.from(43, 100, 3, 0)!!
        assertEquals("Discharging", state.statusText)
        val command = state.command(19)
        assertTrue(command.contains("set level 43")); assertTrue(command.contains("set status 3"))
        for (charger in listOf("ac", "usb", "wireless")) assertTrue(command.contains("set $charger 0"))
    }
    @Test fun wirelessUsesAcOnOlderFrameworks() {
        val state = HostBatteryState.from(95, 100, 2, 4)!!
        assertTrue(state.command(17).contains("set ac 1"))
        assertFalse(state.command(17).contains("wireless"))
        assertTrue(state.command(19).contains("set wireless 1"))
        assertTrue(state.command(19).contains("set ac 0"))
    }
    @Test fun statusesAndPlugTypesRemainDistinct() {
        val full = HostBatteryState.from(100, 100, 5, 2)!!
        assertEquals("Full", full.statusText); assertTrue(full.usb); assertFalse(full.ac)
        assertEquals("Not charging", HostBatteryState.from(80, 100, 4, 1)!!.statusText)
        assertEquals(1, HostBatteryState.from(80, 100, 999, 0)!!.status)
    }
    @Test fun virtualSysfsTracksLevelAndUnplugging() {
        val root = Files.createTempDirectory("battery-root").toFile()
        try {
            HostBatteryState.from(62, 100, 2, 1)!!.writeSysfs(root)
            assertEquals("62\n", root.resolve("sys/class/power_supply/battery/capacity").readText())
            HostBatteryState.from(61, 100, 3, 0)!!.writeSysfs(root)
            assertEquals("Discharging\n", root.resolve("sys/class/power_supply/battery/status").readText())
            assertEquals("0\n", root.resolve("sys/class/power_supply/ac/online").readText())
        } finally { root.deleteRecursively() }
    }
    @Test fun virtualSysfsRejectsLinksOutsideVm() {
        val root = Files.createTempDirectory("battery-root").toFile()
        val outside = Files.createTempDirectory("battery-outside").toFile()
        try {
            val power = root.resolve("sys/class/power_supply")
            power.mkdirs()
            Files.createSymbolicLink(power.resolve("battery").toPath(), outside.toPath())
            assertThrows(IllegalStateException::class.java) { HostBatteryState.from(12, 100, 3, 0)!!.writeSysfs(root) }
            assertTrue(outside.list()!!.isEmpty())
            Files.delete(power.resolve("battery").toPath())
        } finally { root.deleteRecursively(); outside.deleteRecursively() }
    }
    @Test fun ueventsLookLikeKernelPowerSupplyMessages() {
        val events = HostBatteryState.from(43, 100, 2, 1)!!.uevents().map { String(it).split('\u0000') }
        assertEquals(3, events.size)
        for (e in events) {
            assertTrue(e.contains("SUBSYSTEM=power_supply")); assertTrue(e.contains("ACTION=change"))
            assertTrue(e.first().startsWith("change@/class/power_supply/")); assertEquals("", e.last())   // NUL terminated
        }
        val battery = events.first { it.contains("POWER_SUPPLY_NAME=battery") }
        assertTrue(battery.contains("POWER_SUPPLY_CAPACITY=43")); assertTrue(battery.contains("POWER_SUPPLY_STATUS=Charging"))
        assertTrue(events.first { it.contains("POWER_SUPPLY_NAME=ac") }.contains("POWER_SUPPLY_ONLINE=1"))
        assertTrue(events.first { it.contains("POWER_SUPPLY_NAME=usb") }.contains("POWER_SUPPLY_ONLINE=0"))
    }
    @Test fun manualBatterySupportsWiredWirelessAndDischarging() {
        val wired = HostBatteryState.manual(72, charging = true, wireless = false, api = 34)
        assertEquals(72, wired.percent)
        assertEquals(2, wired.status)
        assertTrue(wired.ac)
        assertFalse(wired.wireless)

        val wireless = HostBatteryState.manual(72, charging = true, wireless = true, api = 34)
        assertEquals(72, wireless.percent)
        assertEquals(2, wireless.status)
        assertFalse(wireless.ac)
        assertFalse(wireless.usb)
        assertTrue(wireless.wireless)
        val cmd = wireless.command(34, wired)
        assertTrue(cmd.contains("set ac 0"))
        assertTrue(cmd.contains("set wireless 1"))

        val wirelessJb = HostBatteryState.manual(60, charging = true, wireless = true, api = 17)
        assertTrue(wirelessJb.wireless)
        assertFalse(wirelessJb.ac)

        val legacyFallback = HostBatteryState.manual(60, charging = true, wireless = true, api = 16)
        assertFalse(legacyFallback.wireless)
        assertTrue(legacyFallback.ac)

        val unplugged = HostBatteryState.manual(150, charging = false, wireless = true, api = 34)
        assertEquals(100, unplugged.percent)
        assertEquals(3, unplugged.status)
        assertEquals(0, unplugged.plugged)
    }
    @Test fun virtualSysfsWritesWirelessChargerNodes() {
        val root = Files.createTempDirectory("battery-wireless-root").toFile()
        try {
            HostBatteryState.manual(55, charging = true, wireless = true, api = 34).writeSysfs(root)
            assertEquals("55\n", root.resolve("sys/class/power_supply/battery/capacity").readText())
            assertEquals("Charging\n", root.resolve("sys/class/power_supply/battery/status").readText())
            assertEquals("0\n", root.resolve("sys/class/power_supply/ac/online").readText())
            assertEquals("0\n", root.resolve("sys/class/power_supply/usb/online").readText())
            assertEquals("Wireless\n", root.resolve("sys/class/power_supply/wireless/type").readText())
            assertEquals("1\n", root.resolve("sys/class/power_supply/wireless/online").readText())
        } finally { root.deleteRecursively() }
    }
    @Test fun forGuestApiFallsBackWirelessToAcBeforeApi17() {
        val state = HostBatteryState.from(80, 100, 2, 4)!!
        val preJb = state.forGuestApi(16)
        assertTrue(preJb.ac)
        assertFalse(preJb.wireless)
        val jbMr1 = state.forGuestApi(17)
        assertFalse(jbMr1.ac)
        assertTrue(jbMr1.wireless)
    }
    @Test fun chargingWattageSanitizesAndComputesProfiles() {
        assertEquals(0, HostBatteryState.sanitizeWatts(-5))
        assertEquals(0, HostBatteryState.sanitizeWatts(0))
        assertEquals(1, HostBatteryState.sanitizeWatts(1))
        assertEquals(240, HostBatteryState.sanitizeWatts(240))
        assertEquals(0, HostBatteryState.sanitizeWatts(241))

        assertEquals(0L to 0L, HostBatteryState.chargingProfile(0))
        assertNull(HostBatteryState.profileText(0))

        for (watts in listOf(3, 5, 10, 15, 18, 25, 30, 45, 65, 100, 120, 240)) {
            val (ua, uv) = HostBatteryState.chargingProfile(watts)
            assertTrue("Expected positive profile for ${watts}W", ua > 0 && uv > 0)
            // Matches AOSP BatteryStatus.getMaxChargingWattage() integer division
            val aospWatts = (ua / 1000L) * (uv / 1000L) / 1_000_000L
            assertEquals("Mismatch for ${watts}W ($uv uV x $ua uA)", watts.toLong(), aospWatts)
        }
        assertEquals("9 V · 2 A", HostBatteryState.profileText(18))
        assertEquals("20 V · 3.25 A", HostBatteryState.profileText(65))
        assertEquals("5 V · 0.6 A", HostBatteryState.profileText(3))
    }
    @Test fun manualBatteryTracksWattageAndClearsWhenDischarging() {
        val fast = HostBatteryState.manual(40, charging = true, wireless = false, api = 34, chargingWatts = 45)
        assertEquals(45, fast.chargingWatts)
        assertEquals(45, fast.effectiveWatts)

        val slow = HostBatteryState.manual(40, charging = true, wireless = false, api = 34, chargingWatts = 3)
        assertEquals(3, slow.effectiveWatts)
        // Only wattage changed: no invalid dumpsys battery set command should be emitted
        assertEquals("", slow.command(34, fast))

        val unplugged = HostBatteryState.manual(40, charging = false, wireless = false, api = 34, chargingWatts = 45)
        assertEquals(0, unplugged.chargingWatts)
        assertEquals(0, unplugged.effectiveWatts)
    }
    @Test fun virtualSysfsWritesWattageProfilesAndCurrent() {
        val root = Files.createTempDirectory("battery-wattage-root").toFile()
        try {
            fun node(rel: String) = root.resolve("sys/class/power_supply/$rel").readText().trim()

            // Default (0 W) keeps legacy 500 mA and zero charger max nodes
            HostBatteryState.manual(50, charging = true, wireless = false, api = 34, chargingWatts = 0).writeSysfs(root)
            assertEquals("500000", node("battery/current_now"))
            assertEquals("0", node("ac/current_max"))
            assertEquals("0", node("ac/voltage_max"))

            // 18 W wired AC: 9 V x 2 A on ac, 0 on usb/wireless, ~4.286 A at 4.2 V cell
            HostBatteryState.manual(50, charging = true, wireless = false, api = 34, chargingWatts = 18).writeSysfs(root)
            assertEquals("2000000", node("ac/current_max"))
            assertEquals("9000000", node("ac/voltage_max"))
            assertEquals("0", node("usb/current_max"))
            assertEquals("0", node("wireless/current_max"))
            assertEquals("4285714", node("battery/current_now"))
            assertEquals("4285714", node("battery/current_avg"))

            // 15 W wireless with spoofed 3.85 V battery voltage
            val spoof = BatterySpoof(mv = 3850)
            HostBatteryState.manual(50, charging = true, wireless = true, api = 34, chargingWatts = 15).writeSysfs(root, spoof)
            assertEquals("0", node("ac/current_max"))
            assertEquals("0", node("ac/voltage_max"))
            assertEquals("3000000", node("wireless/current_max"))
            assertEquals("5000000", node("wireless/voltage_max"))
            assertEquals("3896104", node("battery/current_now"))

            // Full on 30 W charger keeps charger rating while battery current drops to 0
            HostBatteryState(100, status = 5, plugged = 1, chargingWatts = 30).writeSysfs(root)
            assertEquals("2000000", node("ac/current_max"))
            assertEquals("15000000", node("ac/voltage_max"))
            assertEquals("0", node("battery/current_now"))

            // Unplugged resets charger limits to 0 and current_now to discharging default
            HostBatteryState.manual(49, charging = false, wireless = false, api = 34, chargingWatts = 45).writeSysfs(root)
            assertEquals("0", node("ac/current_max"))
            assertEquals("0", node("ac/voltage_max"))
            assertEquals("0", node("wireless/current_max"))
            assertEquals("-400000", node("battery/current_now"))
        } finally { root.deleteRecursively() }
    }
    @Test fun ueventsIncludeWattageFieldsWhenSet() {
        val events = HostBatteryState.manual(43, charging = true, wireless = false, api = 16, chargingWatts = 18)
            .uevents().map { String(it).split('\u0000') }
        val ac = events.first { it.contains("POWER_SUPPLY_NAME=ac") }
        assertTrue(ac.contains("POWER_SUPPLY_CURRENT_MAX=2000000"))
        assertTrue(ac.contains("POWER_SUPPLY_VOLTAGE_MAX=9000000"))
        val battery = events.first { it.contains("POWER_SUPPLY_NAME=battery") }
        assertTrue(battery.contains("POWER_SUPPLY_CURRENT_NOW=4285714"))
    }
}
