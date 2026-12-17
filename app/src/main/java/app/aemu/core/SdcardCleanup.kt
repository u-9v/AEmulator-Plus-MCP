/* Added for AEmulator Plus, 2026-12-13: app folders of uninstalled packages on the shared card. GPL-3.0. */
package app.aemu.core

import java.io.File

/**
 * The guest's /sdcard (and /storage/emulated/0...) is the phone's shared folder, see [Sdcard]. When a package is uninstalled,
 * the guest's installd removes Android/{data,obb,media}/<package> under ITS /data/media/0, which is not that folder, so on the
 * shared card they stay behind. Android itself leaves nothing there, and Duck Detector reads the leftover Android/data/<package>
 * (directory listing, zero-width-character and FUSE stat probes) as an app that is installed but hidden from PackageManager:
 * "HMA mismatch", for Termux after Termux had been uninstalled.
 *
 * Two ways in, neither of them touches a folder whose package is installed:
 *  - [watch]: while the VM runs, a package that has left /data/system/packages.list (and stays away for two polls) has its
 *    folders removed from the card;
 *  - [sweep] at boot: folders in Android/data of a package that is not installed and that the guest has demonstrably had
 *    (it still has graphicsstats or profile traces of it), which is what an uninstall made before this existed leaves.
 *    A folder of a package the guest never had (game data put there before the install) is left alone.
 *
 * No Android classes here, so it can be tested on a plain JVM.
 */
object SdcardCleanup {
    private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
    private val KINDS = listOf("Android/data", "Android/obb", "Android/media")

    /** Package names of data/system/packages.list; null when the file is missing or empty (PackageManager has not written it). */
    fun installed(root: File): Set<String>? {
        val names = runCatching {
            File(root, "data/system/packages.list").readLines().mapNotNull { it.substringBefore(' ').trim().takeIf { n -> PACKAGE.matches(n) } }
        }.getOrNull().orEmpty().toSet()
        return if (names.isEmpty()) null else names
    }

    /** Same names from packages.xml (text form; a binary one gives nothing): packages that are still known to the guest. */
    private fun known(root: File): Set<String> = runCatching {
        Regex("<(?:package|updated-package)\\s[^>]*?name=\"([^\"]+)\"").findAll(File(root, "data/system/packages.xml").readText())
            .map { it.groupValues[1] }.toSet()
    }.getOrDefault(emptySet())

    /** Removes the folders [pkg] has on the card. Returns the paths (relative to the card) that were removed. */
    fun removeFolders(card: File, pkg: String): List<String> {
        if (!PACKAGE.matches(pkg)) return emptyList()
        val base = runCatching { card.canonicalFile }.getOrNull() ?: return emptyList()
        val done = ArrayList<String>()
        for (kind in KINDS) {
            val d = File(File(base, kind), pkg)
            // never through a link, never out of the card
            if (!runCatching { d.canonicalFile == File(File(base, kind).canonicalFile, pkg) && d.canonicalPath.startsWith(base.path + File.separator) }.getOrDefault(false)) continue
            if (!d.exists()) continue
            if (runCatching { d.deleteRecursively() }.getOrDefault(false) || !d.exists()) done += "$kind/$pkg"
        }
        return done
    }

    /** Did the guest ever have [pkg]? Its graphics statistics and profiles outlive the uninstall (profiles are removed, the statistics are not). */
    private fun hadPackage(root: File, pkg: String): Boolean {
        val stats = File(root, "data/system/graphicsstats").listFiles().orEmpty()
        if (stats.any { File(it, pkg).exists() }) return true
        return File(root, "data/misc/profiles/cur/0/$pkg").exists() || File(root, "data/misc/profiles/ref/$pkg").exists()
    }

    /** Boot: removes Android/data/<package> of packages that are gone from the guest. Returns what was removed. */
    fun sweep(root: File, card: File, log: (String) -> Unit): List<String> {
        val now = installed(root) ?: return emptyList()          // no list to compare with: touch nothing
        val keep = now + known(root)
        val removed = ArrayList<String>()
        for (dir in File(card, "Android/data").listFiles().orEmpty()) {
            val pkg = dir.name
            if (!dir.isDirectory || pkg in keep || !PACKAGE.matches(pkg) || !hadPackage(root, pkg)) continue
            removed += removeFolders(card, pkg)
        }
        if (removed.isNotEmpty()) log("sdcard: folders of uninstalled packages removed: ${removed.joinToString()}")
        return removed
    }

    /** While the VM runs: a package that left packages.list takes its card folders with it. [stopped] ends the thread. */
    fun watch(root: File, card: File, log: (String) -> Unit, stopped: () -> Boolean): Thread =
        Thread({
            var before = installed(root).orEmpty()
            var gone = emptySet<String>()                         // missing at the last poll too
            while (!stopped()) {
                runCatching { Thread.sleep(4000) }
                val now = installed(root) ?: continue             // (a list that is being rewritten reads as empty: ignore that poll)
                val missing = before - now
                val confirmed = missing.intersect(gone)           // two polls in a row, not a list caught half-written
                for (pkg in confirmed) {
                    val r = removeFolders(card, pkg)
                    if (r.isNotEmpty()) log("sdcard: $pkg uninstalled, removed ${r.joinToString()}")
                }
                gone = missing - confirmed
                before = now + gone                               // a package still unconfirmed stays in the comparison
            }
        }, "aemu-sdcard-cleanup").apply { isDaemon = true; start() }
}
