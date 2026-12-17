/* Added for AEmulator Plus: Samsung DeX compatibility detection and emulation. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.File

/**
 * Connection types supported for Samsung DeX emulation.
 *
 * Dock state values follow Samsung's SemDesktopModeManager / DockObserver constants:
 *  - 114: DeX Station
 *  - 115: DeX Pad
 *  - 110: HDMI / USB-C monitor adapter cable
 *  - 0: Wireless DeX (not physically docked)
 */
enum class DexConnectionType(
    val id: String,
    val label: String,
    val dockState: Int,
    val wired: Boolean,
    val dpDexVal: Int,
) {
    DEX_STATION("dex_station", "DeX Station", 114, true, 1),
    DEX_PAD("dex_pad", "DeX Pad", 115, true, 1),
    WIRELESS("wireless", "Wireless DeX", 0, false, 0),
    MONITOR("monitor", "Monitor connection", 110, true, 2);

    companion object {
        fun byId(id: String): DexConnectionType = entries.firstOrNull { it.id == id } ?: DEX_STATION
    }
}

/**
 * Detects Samsung devices compatible with Samsung DeX and provides sysfs nodes,
 * system properties, and guest shell commands to emulate DeX connections.
 *
 * Supported devices include:
 *  - Galaxy S8 and newer (S8/S8+/S8 Active, S9+, S10e/S10/S10+/S10 5G, S20/FE+, S21/FE+, S22+, S23/FE+, S24/FE+, S25/FE+, S26+, ...)
 *  - Galaxy Note 8 and newer (Note 8, Note 9, Note 10/10+, Note 20/20 Ultra)
 *  - Entire Galaxy Fold / Z Fold / Z TriFold series (and China W-series Fold variants)
 *  - Galaxy Z Flip 7, Z Flip 8, and newer Z Flip devices
 *  - Galaxy A90 5G, Galaxy XCover6 Pro / XCover7 Pro
 *  - Galaxy Tab S4 and newer (Tab S4, S5e, S6, S6 Lite, S7/S7+/S7 FE, S8/S9/S10/S11 series, Tab S9 FE/FE+, Tab S10 FE/FE+, ...)
 *  - Galaxy Tab A9+, Tab A11+ (and newer Tab A+ models), Tab Active Pro / Active3 / Active4 Pro / Active5
 */
object SamsungDex {
    /** Samsung DeX debuted on Galaxy S8 running Android 7.0 (API 24). */
    const val MIN_API = 24

    private val SAMSUNG_PREFIX = Regex("^SAMSUNG[-\\s]+", RegexOption.IGNORE_CASE)

    /** Model code prefixes (SM-XXXX) for DeX-compatible Samsung devices. */
    private val MODEL_CODE_PATTERNS = listOf(
        // Galaxy S8 / S8+ / S8 Active
        Regex("^SM-G95[05][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        Regex("^SM-G892[A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        // Galaxy S9 / S9+
        Regex("^SM-G96[05][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        // Galaxy S10e / S10 / S10+ / S10 5G (excludes S10 Lite SM-G770)
        Regex("^SM-G97[0357][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        // Galaxy S20 / S20+ / S20 Ultra / S20 FE
        Regex("^SM-G98[01568][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        Regex("^SM-G78[01][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        // Galaxy S21 / S21+ / S21 Ultra / S21 FE
        Regex("^SM-G99[0168][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        // Galaxy S22, S23, S24, S25, S26 and newer S series (SM-S9xx)
        Regex("^SM-S9[0-9]{2}[A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        // Galaxy S23 FE, S24 FE, S25 FE and newer S FE series (SM-S71x+)
        Regex("^SM-S7[1-9][0-9][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        // Galaxy Note 8, Note 9, Note 10/10+, Note 20/20 Ultra (excludes Note 7 SM-N930 and Note 10 Lite SM-N770)
        Regex("^SM-N9[5-9][0-9][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        // Entire Galaxy Fold / Z Fold / Z TriFold series
        Regex("^SM-F9[0-9]{2}[A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        // China W-series Fold variants (W20 5G, W21..W26+)
        Regex("^SM-W202[0-9][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        Regex("^SM-W902[3-9][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        // Galaxy Z Flip 7 (SM-F766), Z Flip 8 (SM-F776), and newer Z Flip models (excludes Flip 1-6 and Flip 7 FE SM-F761)
        Regex("^SM-F76[6-9][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        Regex("^SM-F7[7-9][0-9][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        // Galaxy A90 5G
        Regex("^SM-A908[A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        // Galaxy XCover6 Pro / XCover7 Pro
        Regex("^SM-G7[36]6[A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        // Galaxy Tab S4 (T83x), Tab S5e (T72x), Tab S6 (T86x), Tab S7 (T87x), Tab S7+ (T97x), Tab S7 FE (T73x)
        Regex("^SM-T(?:72|73|83|86|87|97)[0-9][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        // Galaxy Tab S6 Lite (2020/2022/2024: P61x / P62x)
        Regex("^SM-P6[12][0-9][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        // Galaxy Tab S8 / S9 / S10 / S11 series (X7xx, X8xx, X9xx) and Tab S9 FE / S10 FE (X51x+, X61x+)
        Regex("^SM-X[56][1-9][0-9][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        Regex("^SM-X[789][0-9]{2}[A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        // Galaxy Tab A9+ (X21x), Tab A11+ (X23x) and newer Tab A+ models (excludes Tab A8 X20x and Tab A9 X11x)
        Regex("^SM-X21[0-9][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        Regex("^SM-X2[3-9][0-9][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        // Galaxy Tab Active Pro (T54x), Tab Active3 (T57x), Tab Active4 Pro (T63x), Tab Active5/5 Pro (X30x, X35x)
        Regex("^SM-T(?:54|57|63)[0-9][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
        Regex("^SM-X3[05][0-9][A-Z0-9/_-]*$", RegexOption.IGNORE_CASE),
    )

    /** Japanese carrier model codes for Galaxy S8–S10, Note 8–10+, and Fold. */
    private val JP_CARRIER_CODES = setOf(
        "SC-02J", "SC-03J", "SCV35", "SCV36", // S8 / S8+
        "SC-01K", "SCV37", // Note 8
        "SC-02K", "SC-03K", "SCV38", "SCV39", // S9 / S9+
        "SC-01L", "SCV40", // Note 9
        "SC-03L", "SC-04L", "SC-05L", "SCV41", "SCV42", // S10 / S10+ / S10 5G
        "SC-01M", "SCV45", // Note 10+
        "SCV44", // Galaxy Fold
    )

    private val TAB_S_NAME = Regex("\\bTab\\s+S([4-9]|[1-9]\\d)(?:\\b|[+e])", RegexOption.IGNORE_CASE)
    private val TAB_A_PLUS_NAME = Regex("\\bTab\\s+A(9|1[1-9]|[2-9]\\d)\\s*(\\+|Plus\\b)", RegexOption.IGNORE_CASE)
    private val TAB_ACTIVE_NAME = Regex("\\bTab\\s+Active\\s*(Pro\\b|[3-9]\\b|[1-9]\\d\\b)", RegexOption.IGNORE_CASE)
    private val S_SERIES_NAME = Regex("\\b(?:Galaxy\\s+)?S([89]|[1-9]\\d)(?:\\b|[+e])", RegexOption.IGNORE_CASE)
    private val S10_LITE_NAME = Regex("\\bS10\\s*Lite\\b", RegexOption.IGNORE_CASE)
    private val NOTE_SERIES_NAME = Regex("\\b(?:Galaxy\\s+)?Note\\s*([89]|[1-9]\\d)(?:\\b|[+])", RegexOption.IGNORE_CASE)
    private val NOTE10_LITE_NAME = Regex("\\bNote\\s*10\\s*Lite\\b", RegexOption.IGNORE_CASE)
    private val FOLD_NAME = Regex("\\b(?:Galaxy\\s+)?(?:Z\\s+)?(?:Tri)?Fold(?:\\s*\\d+)?\\b", RegexOption.IGNORE_CASE)
    private val FLIP_7_PLUS_NAME = Regex("\\b(?:Galaxy\\s+)?(?:Z\\s+)?Flip\\s*([7-9]|[1-9]\\d)\\b", RegexOption.IGNORE_CASE)
    private val FLIP_FE_NAME = Regex("\\bFlip\\s*\\d+\\s*FE\\b", RegexOption.IGNORE_CASE)
    private val A90_NAME = Regex("\\b(?:Galaxy\\s+)?A90\\b", RegexOption.IGNORE_CASE)
    private val XCOVER_PRO_NAME = Regex("\\b(?:Galaxy\\s+)?XCover\\s*[6-9]\\s*Pro\\b", RegexOption.IGNORE_CASE)

    /** Returns true when [brand] / [model] identifies a Samsung device that supports Samsung DeX. */
    fun isCompatibleModel(brand: String, model: String): Boolean {
        val rawModel = model.trim()
        if (rawModel.isEmpty()) return false
        val norm = rawModel.replaceFirst(SAMSUNG_PREFIX, "").trim()
        val upper = norm.uppercase()

        val isSamsung = brand.contains("samsung", ignoreCase = true) ||
            rawModel.startsWith("SAMSUNG", ignoreCase = true) ||
            upper.startsWith("SM-") ||
            norm.startsWith("Galaxy", ignoreCase = true) ||
            upper in JP_CARRIER_CODES
        if (!isSamsung) return false

        if (upper in JP_CARRIER_CODES) return true
        if (MODEL_CODE_PATTERNS.any { it.matches(norm) }) return true

        // Marketing name matching
        if (norm.contains("Tab", ignoreCase = true)) {
            return TAB_S_NAME.containsMatchIn(norm) ||
                TAB_A_PLUS_NAME.containsMatchIn(norm) ||
                TAB_ACTIVE_NAME.containsMatchIn(norm)
        }
        if (FOLD_NAME.containsMatchIn(norm)) return true
        if (FLIP_7_PLUS_NAME.containsMatchIn(norm) && !FLIP_FE_NAME.containsMatchIn(norm)) return true
        if (NOTE_SERIES_NAME.containsMatchIn(norm) && !NOTE10_LITE_NAME.containsMatchIn(norm)) return true
        if (S_SERIES_NAME.containsMatchIn(norm) && !S10_LITE_NAME.containsMatchIn(norm)) return true
        if (A90_NAME.containsMatchIn(norm)) return true
        if (XCOVER_PRO_NAME.containsMatchIn(norm)) return true
        return false
    }

    /** Returns true when [img] is a DeX-compatible Samsung guest on Android 7.0+ (API 24+). */
    fun isSupported(img: GuestImage): Boolean = img.api >= MIN_API && isCompatibleModel(img.brand, img.model)

    /** Guest system properties representing the current Samsung DeX emulation state. */
    fun properties(connected: Boolean, type: DexConnectionType): Map<String, String> {
        val state = if (connected) "1" else "0"
        val mode = when {
            !connected -> "none"
            type == DexConnectionType.WIRELESS -> "dual"
            else -> "standalone"
        }
        val conn = if (connected) type.id else "none"
        val wireless = if (connected && !type.wired) "1" else "0"
        val dock = if (connected) type.dockState.toString() else "0"
        return linkedMapOf(
            "persist.service.dex.state" to state,
            "sys.dex.state" to state,
            "sys.dex.mode" to mode,
            "persist.sys.dex.mode" to mode,
            "sys.dex.connection" to conn,
            "persist.sys.dex.connection" to conn,
            "sys.dex.wireless" to wireless,
            "sys.dock.state" to dock,
            "persist.sys.dock_state" to dock,
        )
    }

    /**
     * Writes Samsung DeX sysfs switch and DisplayPort state files inside the guest rootfs.
     * Under qemu-user / runner path translation, the guest sees these nodes when they exist under [root].
     */
    fun provideSysfsState(root: File, connected: Boolean, type: DexConnectionType, log: (String) -> Unit) {
        runCatching {
            val rootPrefix = root.canonicalPath + File.separator
            fun writeNode(rel: String, value: String): Boolean {
                val f = File(root, rel)
                val parent = f.parentFile ?: return false
                parent.mkdirs()
                if (!parent.canonicalPath.startsWith(rootPrefix) && parent.canonicalPath != root.canonicalPath) return false
                if (!f.isFile || f.readText() != value) f.writeText(value)
                f.setReadable(true, false)
                return true
            }

            val dexVal = if (connected) "1\n" else "0\n"
            val dockVal = if (connected) "${type.dockState}\n" else "0\n"
            val hdmiVal = if (connected && type.wired) "1\n" else "0\n"
            val dpVal = if (connected) "${type.dpDexVal}\n" else "0\n"
            val nameVal = if (connected) "${type.label}\n" else "none\n"

            var count = 0
            for (rel in listOf(
                "sys/class/switch/dex/state",
                "sys/devices/virtual/switch/dex/state",
            )) if (writeNode(rel, dexVal)) count++

            for (rel in listOf(
                "sys/class/switch/dock/state",
                "sys/devices/virtual/switch/dock/state",
                "sys/class/switch/ccic_dock/state",
                "sys/devices/virtual/switch/ccic_dock/state",
            )) if (writeNode(rel, dockVal)) count++

            for (rel in listOf(
                "sys/class/switch/hdmi/state",
                "sys/devices/virtual/switch/hdmi/state",
            )) if (writeNode(rel, hdmiVal)) count++

            if (writeNode("sys/class/dp_sec/dex", dpVal)) count++

            for (rel in listOf(
                "sys/class/switch/dock/name",
                "sys/devices/virtual/switch/dock/name",
                "sys/class/switch/ccic_dock/name",
                "sys/devices/virtual/switch/ccic_dock/name",
            )) if (writeNode(rel, nameVal)) count++

            log("dex: state (connected=$connected, type=${type.id}, dock=${if (connected) type.dockState else 0}) written across $count sysfs nodes")
        }.onFailure { log("dex: cannot set Samsung DeX sysfs state (${it.message})") }
    }

    /** Guest shell commands to apply Samsung DeX state live in a running Samsung guest. */
    fun guestCommand(connected: Boolean, type: DexConnectionType): String {
        val state = if (connected) 1 else 0
        val dock = if (connected) type.dockState else 0
        val mode = if (!connected) "none" else if (type == DexConnectionType.WIRELESS) "dual" else "standalone"
        val dexCmd = if (connected) {
            "cmd desktopmode on 2>/dev/null || cmd desktopmode newdex on 2>/dev/null || true"
        } else {
            "cmd desktopmode off 2>/dev/null || cmd desktopmode newdex off 2>/dev/null || true"
        }
        val dexAction = if (connected) {
            "com.samsung.android.desktopmode.action.ENTER_DESKTOP_MODE"
        } else {
            "com.samsung.android.desktopmode.action.EXIT_DESKTOP_MODE"
        }
        return listOf(
            "settings put system sem_desktop_mode_enabled $state 2>/dev/null || true",
            "settings put system dexonpc_connection_state $state 2>/dev/null || true",
            "settings put global enable_freeform_support $state 2>/dev/null || true",
            "settings put global force_desktop_mode_on_external_displays $state 2>/dev/null || true",
            "setprop persist.service.dex.state $state 2>/dev/null || true",
            "setprop sys.dex.state $state 2>/dev/null || true",
            "setprop sys.dex.mode $mode 2>/dev/null || true",
            "setprop sys.dex.connection ${if (connected) type.id else "none"} 2>/dev/null || true",
            "setprop sys.dex.wireless ${if (connected && !type.wired) 1 else 0} 2>/dev/null || true",
            "setprop sys.dock.state $dock 2>/dev/null || true",
            dexCmd,
            "am broadcast -a android.intent.action.DOCK_EVENT --ei android.intent.extra.DOCK_STATE $dock 2>/dev/null || true",
            "am broadcast -a $dexAction --es connection_type ${type.id} 2>/dev/null || true",
        ).joinToString("; ")
    }
}
