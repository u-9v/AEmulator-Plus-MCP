// Added for AEmulator Plus (2026-12-10)
package app.aemu.core

import java.io.File

/**
 * A forced display size the guest kept from an earlier run (Settings.Global display_size_forced, with
 * Settings.Secure display_density_forced), which leaves the UI drawn in a small part of the screen. It is taken out
 * of the settings files before the guest starts, so WindowManager never sees it. Only an override narrower than any
 * Android device may be (320 dp) is touched. Text XML settings only (6.0 to 11).
 */
object DisplayOverrideRepair {
    private const val SIZE = "display_size_forced"
    private const val DENSITY = "display_density_forced"

    private fun line(name: String) = Regex("[ \\t]*<setting\\b[^>]*\\bname=\"$name\"[^>]*/>\\r?\\n?")
    private fun value(xml: String, name: String) =
        line(name).find(xml)?.value?.let { Regex("\\bvalue=\"([^\"]*)\"").find(it)?.groupValues?.get(1) }

    /** Removes a broken override under [usersDir] (data/system/users/0). Returns what was removed, or null. */
    fun repair(usersDir: File, vmDensity: Int): String? {
        // a .bak left by an interrupted write is what the guest reads instead of the main file
        fun current(n: String) = File(usersDir, "$n.bak").takeIf { it.isFile } ?: File(usersDir, n)
        val global = current("settings_global.xml").takeIf { it.isFile } ?: return null
        val secure = current("settings_secure.xml").takeIf { it.isFile }
        val globalXml = global.readText()
        val size = value(globalXml, SIZE) ?: return null
        val sides = size.split(',').mapNotNull { it.trim().toIntOrNull() }
        if (sides.size != 2) return null
        val secureXml = secure?.readText()
        val density = secureXml?.let { value(it, DENSITY)?.toIntOrNull() } ?: vmDensity
        if (density <= 0 || sides.min() * 160 / density >= 320) return null
        global.writeText(line(SIZE).replace(globalXml, ""))
        if (secure != null && secureXml != null) secure.writeText(line(DENSITY).replace(secureXml, ""))
        return "$size at $density dpi"
    }
}
