/* Added for AEmulator Plus: Android desktop mode emulation for Android 16 QPR3 (SDK 36.1)+ guests. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.File

/**
 * Android Desktop Mode emulation support for guests running Android 16 QPR3 (SDK 36.1) or newer.
 */
object DesktopMode {
    const val MIN_API = 36
    const val MIN_API_MINOR = 1

    /** Android 16 QPR3 (and QPR3 beta) build ID prefixes (e.g. CP1A, CP1B, CP11, CP2A). */
    private val QPR3_BUILD_ID = Regex("^(?:CP[1-9][A-Z0-9]|.*QPR3).*", RegexOption.IGNORE_CASE)

    /**
     * Parses the minor SDK level from build properties (e.g. `ro.build.version.sdk_minor=1` or
     * `ro.build.version.sdk_full=36.1`). Returns 0 when not present or not parseable.
     */
    fun parseApiMinor(props: Map<String, String>): Int {
        for (key in listOf(
            "ro.build.version.sdk_minor",
            "ro.system.build.version.sdk_minor",
            "ro.product.build.version.sdk_minor",
        )) {
            val v = props[key]?.trim()?.toIntOrNull()
            if (v != null && v > 0) return v
        }
        for (key in listOf(
            "ro.build.version.sdk_full",
            "ro.system.build.version.sdk_full",
        )) {
            val full = props[key]?.trim() ?: continue
            val dot = full.indexOf('.')
            if (dot > 0) {
                val minor = full.substring(dot + 1).toIntOrNull()
                if (minor != null && minor > 0) return minor
            }
        }
        return 0
    }

    /**
     * Fallback lookup for images imported before [GuestImage.apiMinor] was stored: reads
     * `ro.build.version.sdk_minor` / `ro.build.version.sdk_full` directly from the guest tree.
     */
    fun readApiMinorFromRoot(root: File?): Int {
        if (root == null || !root.isDirectory) return 0
        for (rel in listOf("system/build.prop", "system/etc/prop.default", "default.prop", "etc/build.prop")) {
            val f = File(root, rel)
            if (!f.isFile) continue
            val minor = runCatching { parseApiMinor(PropArea.parseProps(f.readText())) }.getOrDefault(0)
            if (minor > 0) return minor
        }
        return 0
    }

    fun isQpr3BuildId(buildId: String): Boolean {
        val trimmed = buildId.trim()
        return trimmed.isNotEmpty() && QPR3_BUILD_ID.matches(trimmed)
    }

    /**
     * Returns true when the guest runs Android 16 QPR3 (SDK 36.1) or newer (including Android 17 / API 37+).
     */
    fun isSupported(
        api: Int,
        apiMinor: Int = 0,
        buildId: String = "",
        release: String = "",
        root: File? = null,
    ): Boolean {
        if (api > MIN_API) return true
        if (api < MIN_API) return false
        val effectiveMinor = if (apiMinor > 0) apiMinor else readApiMinorFromRoot(root)
        if (effectiveMinor >= MIN_API_MINOR) return true
        if (isQpr3BuildId(buildId)) return true
        if (release.contains("16.1", ignoreCase = true) || release.contains("QPR3", ignoreCase = true)) return true
        return false
    }

    fun isSupported(img: GuestImage, root: File? = null): Boolean =
        isSupported(img.api, img.apiMinor, img.buildId, img.release, root)

    /** System properties that enable or disable Android desktop windowing / desktop mode in Android 16 QPR3+. */
    fun properties(enabled: Boolean): Map<String, String> {
        val flag = if (enabled) "1" else "0"
        return linkedMapOf(
            "persist.wm.debug.desktop_mode" to flag,
            "persist.wm.debug.desktop_mode_2" to flag,
            "persist.wm.debug.desktop_veiled_resizing" to flag,
            "persist.wm.debug.desktop_mode_enforce_device_restrictions" to if (enabled) "false" else "true",
            "persist.wm.debug.desktop_mode_on_default_display" to flag,
            "persist.sys.aemu.desktop_mode" to flag,
        )
    }

    /** Guest shell commands to toggle Android desktop mode live on a running Android 16 QPR3+ guest. */
    fun guestCommand(enabled: Boolean): String {
        val state = if (enabled) 1 else 0
        val boolVal = if (enabled) "true" else "false"
        val enforceRestrictions = if (enabled) "false" else "true"
        val shellAction = if (enabled) "moveToDesktop" else "exitDesktop"
        return listOf(
            "settings put global enable_freeform_support $state 2>/dev/null || true",
            "settings put global force_desktop_mode_on_external_displays $state 2>/dev/null || true",
            "settings put global enable_non_resizable_multi_window $state 2>/dev/null || true",
            "settings put global override_desktop_mode_experience $state 2>/dev/null || true",
            "settings put secure desktop_mode_enabled $state 2>/dev/null || true",
            "setprop persist.wm.debug.desktop_mode $state 2>/dev/null || true",
            "setprop persist.wm.debug.desktop_mode_2 $state 2>/dev/null || true",
            "setprop persist.wm.debug.desktop_veiled_resizing $state 2>/dev/null || true",
            "setprop persist.wm.debug.desktop_mode_enforce_device_restrictions $enforceRestrictions 2>/dev/null || true",
            "setprop persist.wm.debug.desktop_mode_on_default_display $state 2>/dev/null || true",
            "setprop persist.sys.aemu.desktop_mode $state 2>/dev/null || true",
            "cmd window set-desktop-mode $boolVal 2>/dev/null || wm set-desktop-mode $boolVal 2>/dev/null || true",
            "dumpsys activity service com.android.systemui/.SystemUIService WMShell desktopmode $shellAction 2>/dev/null || true",
        ).joinToString("; ")
    }
}
