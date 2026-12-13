/* AEmulator Plus addition, 2026-12-12: Android 1.6-2.2 keeps an app's native libraries in /data/data/<package>/lib and
 * unpacks them from the APK only when it installs or re-scans a changed APK. An installed app whose folder is empty
 * stays broken ("Library fruitninja not found", then UnsatisfiedLinkError), so the missing files are unpacked here.
 * GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.File
import java.util.zip.ZipFile

object LegacyNativeLibs {
    /** Best first. Both run under the ARM translator. */
    private val ABIS = listOf("armeabi-v7a", "armeabi")
    private val ENTRY = Regex("lib/([^/]+)/(lib[A-Za-z0-9_.+-]*\\.so)")

    fun restore(root: File, log: (String) -> Unit) {
        val apks = File(root, "data/app").listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".apk") }
        for (apk in apks) runCatching { restoreOne(root, apk, log) }
            .onFailure { log("native libs: ${apk.name}: ${it.message}") }
    }

    private fun restoreOne(root: File, apk: File, log: (String) -> Unit) {
        // /data/app/com.example.apk or com.example-1.apk
        val pkg = apk.name.removeSuffix(".apk").substringBefore('-')
        val data = File(root, "data/data/$pkg")
        if (!data.isDirectory) return
        val libDir = File(data, "lib")
        // a folder that has libraries is the package manager's own work: leave it alone
        if (libDir.list().orEmpty().any { it.endsWith(".so") }) return

        ZipFile(apk).use { zip ->
            val libs = zip.entries().asSequence()
                .mapNotNull { e -> ENTRY.matchEntire(e.name)?.let { m -> Triple(m.groupValues[1], m.groupValues[2], e) } }
                .toList()
            if (libs.isEmpty()) return
            val abi = ABIS.firstOrNull { a -> libs.any { it.first == a } }
            if (abi == null) {
                log("native libs: $pkg ships only ${libs.map { it.first }.distinct()}, nothing the guest can run")
                return
            }
            libDir.mkdirs()
            libDir.setReadable(true, false); libDir.setExecutable(true, false)
            var count = 0
            for ((_, name, entry) in libs.filter { it.first == abi }) {
                val tmp = File(libDir, "$name.tmp")
                zip.getInputStream(entry).use { i -> tmp.outputStream().use { i.copyTo(it) } }
                tmp.setReadable(true, false); tmp.setExecutable(true, false)
                // same time stamp as the package manager writes, so it does not unpack the file again
                tmp.setLastModified(entry.time)
                if (tmp.renameTo(File(libDir, name))) count++ else tmp.delete()
            }
            log("native libs: $pkg had none, unpacked $count from lib/$abi (APK ships ${libs.map { it.first }.distinct()})")
        }
    }
}
