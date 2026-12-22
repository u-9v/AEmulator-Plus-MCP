/* AEmulator Plus addition, 2026-12-20. GPL-3.0; see LICENSE. */
package app.aemu.core

import java.io.File

/**
 * Flyme (Meizu) firmware, Android 7.0 (Meizu M6T, id cdruvv): system_server dies a few seconds after the home screen is asked for.
 *
 *   DisplayPowerController.<init> -> initMultiColorDeviceBrightnessConfig()
 *     mDeviceColorType = SystemProperties.get("ro.meizu.tptype")      // "" here
 *     ... mDeviceHBMBrightnessMap.get(mDeviceColorType).intValue()    // the map has W, B, Blue, Gold only: null -> NullPointerException
 *
 * The constructor throws, PowerManagerService.systemReady() logs "BOOT FAILURE making Power Manager Service ready", and the
 * display power controller stays null. The first thread that takes a wake lock (NetworkTimeUpdateService, or WiredAccessoryManager
 * in InputManagerService.systemRunning) hits requestPowerState() on that null and dies with "FATAL EXCEPTION IN SYSTEM PROCESS";
 * system_server goes down and the zygote kills itself ("Exit zygote because system server has terminated", exit code 137).
 *
 * On a phone the property is set by a vendor init script that reads the touch-panel colour code; nothing here runs that script, and
 * build.prop does not carry it. So the property gets a value the map knows. Only the colour is needed: ro.meizu.tpid is null-checked
 * by the framework, and a value that starts with the DVT1 id would make the screen "very dark", so it is left alone.
 * No Android classes here, so it runs on a plain JVM.
 */
object MeizuProps {
    const val TP_TYPE = "ro.meizu.tptype"

    /** The colour codes DisplayPowerController.initMultiColorDeviceBrightnessConfig() has an entry for in every one of its maps. */
    val TP_TYPES = listOf("W", "B", "Blue", "Gold")
    const val DEFAULT_TP_TYPE = "W"

    private val BUILD_PROPS = listOf("system/build.prop", "vendor/build.prop", "system/vendor/build.prop", "odm/build.prop")

    /** The firmware's build.prop values (first file that defines a key wins). */
    fun treeProps(root: File): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (rel in BUILD_PROPS) runCatching {
            File(root, rel).takeIf { it.isFile }?.let { f -> PropArea.parseProps(f.readText()).forEach { (k, v) -> out.putIfAbsent(k, v) } }
        }
        return out
    }

    fun isFlyme(tree: Map<String, String>): Boolean =
        tree["ro.product.brand"].equals("Meizu", ignoreCase = true) ||
            tree["ro.product.manufacturer"].equals("Meizu", ignoreCase = true) ||
            !tree["ro.product.flyme.model"].isNullOrBlank()

    /**
     * The properties to add on top of [known] (what the boot will carry already: the settings' boot properties and the managed ones).
     * A valid colour from [known] or from the firmware is kept; an empty or unknown one is replaced.
     */
    fun defaults(tree: Map<String, String>, known: Map<String, String>): Map<String, String> {
        if (!isFlyme(tree)) return emptyMap()
        val have = known[TP_TYPE] ?: tree[TP_TYPE]
        if (have != null && have in TP_TYPES) return emptyMap()
        return mapOf(TP_TYPE to DEFAULT_TP_TYPE)
    }
}
