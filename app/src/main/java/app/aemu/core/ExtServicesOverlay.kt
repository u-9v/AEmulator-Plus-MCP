package app.aemu.core

import java.io.File
import java.nio.file.Files

/**
 * Added for AEmulator Plus (2026-12-18): Transsion / itel Android 16 Go firmware ("Tssi", itel A681L) that died in
 * PackageManagerService with "Required services extension package is missing, config_servicesExtensionPackage had defined
 * with android.ext.services".
 *
 * The 2026-11-22 rule (see TreeFixer.parkExtServicesOverlayMismatch) sets GoogleExtServicesConfigOverlay.apk aside when
 * the firmware has no Google ExtServices module, because on an AOSP ExtServices the overlay points system_server at a
 * package that does not exist. It recognised Google's module only by the file name "com.google.android.extservices*".
 * The Go edition ships it as "com.google.android.go.extservices_tplus.apex" (apex name com.android.extservices, package
 * com.google.android.ext.services), and by the time the rule ran the apex had already been unpacked and the file itself
 * parked, so nothing matched: the overlay was parked although the firmware's ExtServices IS Google's. With the overlay
 * gone the config fell back to android.ext.services, which the guest never installs (installd only ever created
 * /data/data/com.google.android.ext.services), and system_server died; the zygote followed with exit code 137.
 *
 * This object decides by every trace Google's ExtServices can leave in a tree, and puts back an overlay that an earlier
 * run wrongly set aside (the rule runs on every start, so a tree imported before this fix is repaired without a re-import).
 */
internal object ExtServicesOverlay {
    private val OVERLAY = Regex("^GoogleExtServicesConfigOverlay[A-Za-z0-9_.-]*\\.apk$")

    private val OVERLAY_DIRS = listOf(
        "system/product/overlay", "product/overlay", "system/system_ext/overlay", "system_ext/overlay",
        "system/vendor/overlay", "vendor/overlay", "system/overlay", "odm/overlay",
    )

    private val APEX_DIRS = listOf(
        "system/apex", "system/system_ext/apex", "system_ext/apex", "system/product/apex", "product/apex", "apex",
        "vendor/apex", "system/vendor/apex",
    )

    private val APP_DIRS = listOf(
        "system/priv-app", "system/system_ext/priv-app", "system_ext/priv-app", "system/product/priv-app", "product/priv-app",
    )

    /**
     * "com.google.android.extservices", "com.google.android.go.extservices_tplus", "...extservices_compressed.apex" and the like,
     * and vivo's "com.android.extservices.gms" (2026-12-24, vivo 1907, Android 12: Google's module under an AOSP-looking name).
     */
    internal fun isGoogleExtServicesModule(name: String): Boolean {
        val n = name.lowercase()
        if (!n.contains("extservices")) return false
        return n.startsWith("com.google.android.") || n.removeSuffix(".apex").removeSuffix(".capex").removeSuffix("_compressed").endsWith(".gms")
    }

    private fun names(dir: File): List<String> = dir.list().orEmpty().toList()

    /** True when the firmware's ExtServices is Google's (package com.google.android.ext.services). */
    fun googleExtServices(root: File): Boolean {
        // the module file in an apex folder (a firmware that ships it as a file, or a link the unpacker left behind)
        if (APEX_DIRS.any { d -> names(File(root, d)).any(::isGoogleExtServicesModule) }) return true
        // the module file after the engine has unpacked and set it aside: "system#apex#com.google.android.go.extservices_tplus.apex"
        if (names(File(root, "system/.aemu-parked")).any { it.contains("#apex#") && isGoogleExtServicesModule(it.substringAfterLast('#')) }) return true
        // the unpacked module: apex/<name>/priv-app/GoogleExtServices@<version>/ (the apex is called com.android.extservices there)
        if (names(File(root, "apex")).any { a -> names(File(root, "apex/$a/priv-app")).any { it.startsWith("GoogleExtServices", true) } }) return true
        // ExtServices as a plain priv-app instead of a module: Google's build names the folder after Google
        return APP_DIRS.any { d ->
            File(root, d).listFiles().orEmpty().any {
                it.isDirectory && it.name.matches(Regex("(?i)(Google)?ExtServices(Google)?")) && it.name.contains("google", true)
            }
        }
    }

    private fun isLink(f: File) = Files.isSymbolicLink(f.toPath())

    /**
     * Brings the overlay and the ExtServices into agreement. Files only move between their place and system/.aemu-parked.
     * @return how many overlays were set aside (positive) or put back (negative); 0 when nothing changed
     */
    fun apply(root: File, log: (String) -> Unit): Int {
        val parked = File(root, "system/.aemu-parked")
        if (googleExtServices(root)) {
            // Google's own module: the overlay is right, and it must be where the framework reads it
            var back = 0
            for (f in parked.listFiles().orEmpty()) {
                val rel = f.name.replace('#', '/')
                if (!OVERLAY.matches(rel.substringAfterLast('/'))) continue
                val dst = File(root, rel)
                if (dst.exists() || isLink(dst)) continue
                dst.parentFile?.mkdirs()
                if (f.renameTo(dst)) back++
            }
            if (back > 0) log("ext services: $back Google ExtServices config overlay(s) put back (the firmware's ExtServices is Google's, package com.google.android.ext.services; without the overlay system_server looked for android.ext.services)")
            return -back
        }
        parked.mkdirs()
        var n = 0
        for (dir in OVERLAY_DIRS) {
            File(root, dir).listFiles().orEmpty().filter { (it.isFile || isLink(it)) && OVERLAY.matches(it.name) }.forEach { f ->
                val dst = File(parked, f.relativeTo(root).path.replace('/', '#'))
                dst.delete()
                if (f.renameTo(dst)) n++
            }
        }
        if (n > 0) log("ext services: $n Google ExtServices config overlay(s) set aside (no Google ExtServices module in this firmware; the overlay made system_server look for com.google.android.ext.services)")
        return n
    }
}
