/* Added for AEmulator Plus (2026-12-16). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.File

/**
 * sanitize() sets a firmware's audio_policy.<board>.so aside and counts on an audio_policy.default.so staying behind. Some firmware
 * has only the board's module (Samsung SM-G130H 4.4.2: audio_policy.scx15.so). AudioPolicyService then finds no module and returns
 * without a word: it is registered, no output is ever opened, every AudioTrack says "Could not get audio output". The emulator's
 * guest loads "default", so the board's module is copied there. Only when there is no default at all: what already stands there
 * (the firmware's own, or the stand-in GuestVm installs after a mediaserver crash) is never replaced.
 */
object BoardAudioPolicy {
    private const val DEFAULT = "audio_policy.default.so"
    private val HW_DIRS = listOf("system/lib/hw", "vendor/lib/hw", "system/vendor/lib/hw")
    private val PARKED = Regex("(system|vendor|system#vendor)#lib#hw#audio_policy\\.(.+)\\.so")

    /** Installs the board's module as the default one; returns its name, or null when nothing had to be or could be done. */
    fun promote(root: File): String? {
        if (HW_DIRS.any { File(root, "$it/$DEFAULT").exists() }) return null
        val hw = File(root, "system/lib/hw")
        if (!hw.isDirectory) return null
        val props = runCatching {
            File(root, "system/build.prop").readLines()
                .filter { it.startsWith("ro.board.platform=") || it.startsWith("ro.product.board=") }
                .map { it.substringAfter('=').trim().lowercase() }
        }.getOrDefault(emptyList())
        val (file, board) = File(root, "system/.aemu-parked").listFiles().orEmpty()
            .mapNotNull { f -> PARKED.matchEntire(f.name)?.let { f to it.groupValues[2] } }
            .filter { (f, board) -> f.isFile && board != "default" && board != "goldfish" }
            .sortedWith(compareBy({ it.second.lowercase() !in props }, { it.first.name }))
            .firstOrNull() ?: return null
        val dst = File(hw, DEFAULT)
        file.copyTo(dst)
        dst.setReadable(true, false)
        dst.setExecutable(true, false)
        return "audio_policy.$board.so"
    }
}
