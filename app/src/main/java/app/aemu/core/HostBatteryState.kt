/* AEmulator Sunset addition, 2026-10-07. GPL-3.0. */
package app.aemu.core

import java.io.File

internal data class HostBatteryState(
    val percent: Int,
    val status: Int,
    val plugged: Int,
    val chargingWatts: Int = 0,
) {
    val ac get() = plugged and 1 != 0
    val usb get() = plugged and 2 != 0
    val wireless get() = plugged and 4 != 0
    val effectiveWatts get() = sanitizeWatts(chargingWatts)
    val statusText get() = when (status) {
        2 -> "Charging"; 3 -> "Discharging"; 4 -> "Not charging"; 5 -> "Full"; else -> "Unknown"
    }
    fun command(api: Int, previous: HostBatteryState? = null): String {
        val acValue = if (ac || wireless && api < 19) 1 else 0
        val usbValue = if (usb) 1 else 0
        val wirelessValue = if (wireless) 1 else 0
        return buildList {
            if (previous == null || (if (previous.ac || previous.wireless && api < 19) 1 else 0) != acValue)
                add("dumpsys battery set ac $acValue")
            if (previous == null || (if (previous.usb) 1 else 0) != usbValue)
                add("dumpsys battery set usb $usbValue")
            if (api >= 19 && (previous == null || (if (previous.wireless) 1 else 0) != wirelessValue))
                add("dumpsys battery set wireless $wirelessValue")
            if (previous == null || previous.status != status) add("dumpsys battery set status $status")
            if (previous == null || previous.percent != percent) add("dumpsys battery set level $percent")
        }.joinToString("; ")
    }

    /**
     * What the kernel sends over NETLINK_KOBJECT_UEVENT when a power_supply node changes (NUL separated, as on a phone). Android 2.3 - 4.3
     * BatteryService starts observing "SUBSYSTEM=power_supply" and re-reads every node on such a message: there is no
     * `dumpsys battery set` before 4.2 and no other trigger. libaemushim hands these to the guest (native/guestshim/uevent.h).
     */
    fun uevents(technology: String = "Li-ion"): List<ByteArray> {
        fun event(name: String, vararg more: String): ByteArray {
            val path = "/class/power_supply/$name"
            val parts = listOf("change@$path", "ACTION=change", "DEVPATH=$path", "SUBSYSTEM=power_supply", "POWER_SUPPLY_NAME=$name") + more
            return (parts.joinToString("\u0000") + "\u0000").toByteArray()
        }
        val (currentMaxUa, voltageMaxUv) = chargingProfile(effectiveWatts)
        val acOnline = ac || wireless
        val acExtra = if (acOnline && effectiveWatts > 0) arrayOf(
            "POWER_SUPPLY_ONLINE=1", "POWER_SUPPLY_CURRENT_MAX=$currentMaxUa", "POWER_SUPPLY_VOLTAGE_MAX=$voltageMaxUv"
        ) else arrayOf("POWER_SUPPLY_ONLINE=${if (acOnline) 1 else 0}")
        val usbExtra = if (usb && !acOnline && effectiveWatts > 0) arrayOf(
            "POWER_SUPPLY_ONLINE=1", "POWER_SUPPLY_CURRENT_MAX=$currentMaxUa", "POWER_SUPPLY_VOLTAGE_MAX=$voltageMaxUv"
        ) else arrayOf("POWER_SUPPLY_ONLINE=${if (usb) 1 else 0}")
        val batteryExtra = buildList {
            add("POWER_SUPPLY_STATUS=$statusText")
            add("POWER_SUPPLY_HEALTH=Good")
            add("POWER_SUPPLY_PRESENT=1")
            add("POWER_SUPPLY_TECHNOLOGY=$technology")
            add("POWER_SUPPLY_CAPACITY=$percent")
            if (effectiveWatts > 0 && status == 2) {
                add("POWER_SUPPLY_CURRENT_NOW=${batteryCurrentUa(effectiveWatts, status)}")
            }
        }.toTypedArray()
        return listOf(
            event("ac", *acExtra),
            event("usb", *usbExtra),
            event("battery", *batteryExtra))
    }

    /** Only emulator-created nodes: never follow ROM symlinks into the host filesystem. */
    fun writeSysfs(root: File, spoof: BatterySpoof? = null) {
        val base = root.canonicalFile
        val current = batteryCurrentUa(effectiveWatts, status, spoof?.mv ?: 0).toString()
        val (currentMaxUa, voltageMaxUv) = if (ac || usb || wireless) chargingProfile(effectiveWatts) else 0L to 0L
        val entries = mapOf("battery/capacity" to percent.toString(), "battery/status" to statusText,
            "battery/current_now" to current, "battery/current_avg" to current,
            "battery/charge_counter" to (40000L * percent).toString(),
            // the cell's identity, written every time so that a spoofed value turned off again goes back to these (see BatterySpoof)
            "battery/technology" to "Li-ion", "battery/temp" to "250", "battery/batt_temp" to "250",
            "battery/voltage_now" to "4200000", "battery/voltage_avg" to "4200000", "battery/batt_vol" to "4200",
            "battery/charge_full" to "4000000", "battery/charge_full_design" to "4000000", "battery/energy_full" to "4000000",
            "battery/energy_full_design" to "4000000", "battery/cycle_count" to "1",
            "battery/energy_now" to (40000L * percent).toString(),
            "battery/capacity_level" to when {
                percent >= 95 -> "Full"; percent >= 70 -> "High"; percent >= 30 -> "Normal"; percent >= 15 -> "Low"; else -> "Critical" },
            "ac/online" to if (ac) "1" else "0",
            "ac/current_max" to (if (ac) currentMaxUa else 0L).toString(),
            "ac/voltage_max" to (if (ac) voltageMaxUv else 0L).toString(),
            "usb/online" to if (usb) "1" else "0",
            "usb/current_max" to (if (usb) currentMaxUa else 0L).toString(),
            "usb/voltage_max" to (if (usb) voltageMaxUv else 0L).toString(),
            "wireless/type" to "Wireless", "wireless/online" to if (wireless) "1" else "0",
            "wireless/current_max" to (if (wireless) currentMaxUa else 0L).toString(),
            "wireless/voltage_max" to (if (wireless) voltageMaxUv else 0L).toString(),
            // Samsung's own node: 0 none, 1 USB, 2 AC
            "battery/charging_source" to if (ac || wireless) "2" else if (usb) "1" else "0")
        // spoofed cell (technology, temperature, voltage, capacity, cycle count) over the defaults above
        val all = if (spoof != null && spoof.active) entries + spoof.sysfs(percent) else entries
        for ((path, value) in all) {
            val file = File(base, "sys/class/power_supply/$path")
            check(file.canonicalFile == file.absoluteFile) { "Battery node is a symlink: $path" }
            file.parentFile!!.mkdirs()
            file.writeText("$value\n")
        }
        writeAndroidPower(base)
    }

    /**
     * Pre-1.0 BatteryService reads /sys/android_power/battery_level, _scale, _raw and charging_state (made by
     * TreeFixer.preOnePowerNodes, which is the only thing that creates battery_level: other releases are left alone).
     * Same source as the power_supply nodes above, so host following, the manual level / charging switch of the VM
     * menu and the default (100 %, full, plugged) all reach the guest. The wording of charging_state is a best guess.
     */
    private fun writeAndroidPower(base: File) {
        val dir = File(base, "sys/android_power")
        if (!File(dir, "battery_level").isFile) return
        val charging = when {
            status == 5 && (ac || usb || wireless) -> "Maintaining"
            status == 2 || (status != 3 && status != 4 && (ac || usb || wireless)) -> "Charging"
            else -> "Discharging"
        }
        val entries = mapOf("battery_level" to percent.toString(), "battery_level_scale" to "100",
            "battery_level_raw" to percent.toString(), "charging_state" to charging)
        for ((name, value) in entries) {
            val file = File(dir, name)
            check(file.canonicalFile == file.absoluteFile) { "Battery node is a symlink: $name" }
            file.writeText("$value\n")
            file.setReadable(true, false); file.setWritable(true, false)
        }
    }
    fun forGuestApi(api: Int): HostBatteryState =
        if (api < 17 && wireless && !ac) copy(plugged = (plugged and 4.inv()) or 1) else this

    companion object {
        /** USB-PD 3.1 EPR maximum wattage. */
        const val MAX_CHARGING_WATTS = 240
        /** Common charging wattage presets (0 = default / unspecified; 3 W is below AOSP's 5 W slow threshold). */
        val WATTAGE_PRESETS = listOf(0, 3, 5, 10, 15, 18, 25, 30, 45, 65, 100)

        fun sanitizeWatts(watts: Int): Int = if (watts in 1..MAX_CHARGING_WATTS) watts else 0

        /**
         * Returns `(currentMaxUa, voltageMaxUv)` using standard USB-PD / QC voltage tiers.
         * Current is rounded up to whole mA so AOSP's integer `(uA / 1000) * (uV / 1000) / 1_000_000`
         * matches the requested integer wattage.
         */
        fun chargingProfile(watts: Int): Pair<Long, Long> {
            val w = sanitizeWatts(watts)
            if (w == 0) return 0L to 0L
            val voltageV = when {
                w <= 15 -> 5L
                w <= 27 -> 9L
                w <= 45 -> 15L
                else -> 20L
            }
            val currentMa = (w * 1000L + voltageV - 1L) / voltageV
            return (currentMa * 1000L) to (voltageV * 1_000_000L)
        }

        /** Formats the negotiated charger profile (e.g. "9 V · 2 A"), or null when wattage is default. */
        fun profileText(watts: Int): String? {
            val (ua, uv) = chargingProfile(watts)
            if (ua == 0L || uv == 0L) return null
            val v = uv / 1_000_000L
            val ma = ua / 1000L
            val a = if (ma % 1000L == 0L) "${ma / 1000L} A"
            else "%.2f A".format(java.util.Locale.US, ma / 1000.0).trimEnd('0').trimEnd('.') + " A"
            return "$v V · $a"
        }

        /** Battery-side current in µA (positive when charging, negative when discharging). */
        fun batteryCurrentUa(watts: Int, status: Int, cellMv: Int = 0): Long = when (status) {
            2 -> {
                val w = sanitizeWatts(watts)
                if (w > 0) {
                    val mv = if (cellMv > 0) cellMv else 4200
                    (w * 1_000_000_000L + mv / 2) / mv
                } else 500_000L
            }
            3 -> -400_000L
            else -> 0L
        }

        fun from(level: Int, scale: Int, status: Int, plugged: Int): HostBatteryState? {
            if (level < 0 || scale <= 0) return null
            val percent = (level.toLong() * 100 / scale).coerceIn(0, 100).toInt()
            return HostBatteryState(percent, status.takeIf { it in 1..5 } ?: 1, plugged and 7)
        }

        fun manual(
            percent: Int,
            charging: Boolean,
            wireless: Boolean = false,
            api: Int = 19,
            chargingWatts: Int = 0,
        ): HostBatteryState {
            val clamped = percent.coerceIn(0, 100)
            val status = if (charging) 2 else 3
            val plugged = when {
                !charging -> 0
                wireless && api >= 17 -> 4
                else -> 1
            }
            val effectiveWatts = if (charging) sanitizeWatts(chargingWatts) else 0
            return HostBatteryState(clamped, status, plugged, effectiveWatts)
        }
    }
}
