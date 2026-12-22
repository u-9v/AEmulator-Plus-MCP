/* Added for AEmulator Plus (2026-12-20). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.File

/**
 * Huawei's Android 9 audioserver (Alps k62v1_64_mex_a32, tug3eb) looks for audio_policy_configuration.xml only in
 * /odm/etc/audio, /vendor/etc/audio and odm/etc. The firmware keeps its file in /vendor/etc, a place this build never reads, so
 * AudioPolicyManager logged "Could not parse ... document" three times and started on its built-in defaults: no volume curves
 * (APM::VolumeCurve: missing device_category 3 and 5 for every stream), no audio_policy_volumes.xml.
 *
 * The firmware's own file and the files it includes (xi:include, relative to the including file) are copied into vendor/etc/audio.
 * Nothing is done when one of the searched directories already has a configuration; the originals stay where they are.
 */
object AudioPolicyXmlDir {
    private const val NAME = "audio_policy_configuration.xml"
    private val SEARCHED = listOf("odm/etc/audio", "vendor/etc/audio")
    private val SOURCES = listOf("vendor/etc", "odm/etc")
    private val INCLUDE = Regex("""<xi:include\s[^>]*href\s*=\s*"([^"]+)"""")

    /** Returns the directory that now holds the configuration, or null when nothing had to be or could be done. */
    fun install(root: File): String? {
        if (SEARCHED.any { File(root, "$it/$NAME").isFile }) return null
        val src = SOURCES.map { File(root, "$it/$NAME") }.firstOrNull { it.isFile } ?: return null
        val dstDir = File(root, "vendor/etc/audio")
        if (!dstDir.isDirectory && !dstDir.mkdirs()) return null
        dstDir.setReadable(true, false); dstDir.setExecutable(true, false)
        val seen = HashSet<String>()
        fun copy(from: File, name: String) {
            if (!seen.add(name) || !from.isFile) return
            val to = File(dstDir, name)
            to.parentFile?.mkdirs()
            from.copyTo(to, overwrite = true)
            to.setReadable(true, false)
            for (m in INCLUDE.findAll(runCatching { from.readText() }.getOrDefault(""))) {
                val href = m.groupValues[1]
                if (href.startsWith("/") || href.contains("://") || href.contains("..")) continue // absolute paths are resolved by the guest as they are
                copy(File(from.parentFile, href), href)
            }
        }
        copy(src, NAME)
        return "vendor/etc/audio"
    }
}
