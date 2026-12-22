package app.aemu.core

import java.io.File

/**
 * system_server starts AppWidgetService only when android.software.app_widgets is declared. A generic system image (a GSI such
 * as Phh-Treble) leaves handheld_core_hardware.xml to the vendor partition, so without one AppWidgetManager is null in every app
 * and Launcher3 / Pixel Launcher die in their loader thread, over and over.
 */
object AppWidgetFeature {
    const val FILE = "system/etc/permissions/aemu-app-widgets.xml"

    private val DIRS = listOf("system", "system/product", "system/system_ext", "vendor", "system/vendor", "odm", "system/odm", "product", "system_ext")

    /** Declares the feature when no other file of the tree does, removes our file otherwise. True when it is declared by us. */
    fun apply(root: File): Boolean {
        val ours = File(root, FILE)
        val texts = DIRS.flatMap { File(root, "$it/etc/permissions").listFiles().orEmpty().toList() }
            .filter { it.isFile && it.name.endsWith(".xml") && it.name != ours.name && it.name != "aemu-absent.xml" && it.length() < 65536 }
            .mapNotNull { runCatching { it.readText() }.getOrNull() }
        fun declares(name: String) = texts.any { Regex("<feature\\s+name=\"${Regex.escape(name)}\"").containsMatchIn(it) }
        // TV and watch images have no widgets on purpose
        val wanted = !declares("android.software.app_widgets") && !declares("android.software.leanback") && !declares("android.hardware.type.watch")
        if (!wanted) { ours.delete(); return false }
        ours.parentFile?.mkdirs()
        ours.writeText("<permissions>\n    <feature name=\"android.software.app_widgets\" />\n</permissions>\n")
        return true
    }
}
