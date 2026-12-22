/* Added for AEmulator Plus. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import android.content.Context
import android.os.Environment
import java.io.File

/**
 * Where screenshots and screen recordings are saved. Two separate choices, one for each kind:
 *  - [Mode.PHONE]  (default) Pictures/AEmulator for screenshots, Videos/AEmulator for recordings, in the phone's shared storage;
 *  - [Mode.GUEST]  the machine's own card folder: AEmulator/<machine>/Pictures/AEmulator (screenshots) or .../Videos/AEmulator;
 *  - [Mode.CUSTOM] a folder the person typed or picked ([Choice.path]).
 *
 * Each machine runs in a process of its own, so the choice lives in an atomic file (like [app.aemu.AppPrefs.hostUiOptions]) and is
 * read at the moment of the capture, not cached.
 */
object CaptureLocation {
    enum class Kind(val key: String, val phoneRel: String, val guestRel: String, val mediaRel: String) {
        // [mediaRel] is only for the MediaStore fallback (no all-files access): its video collection accepts Movies, not "Videos"
        SCREENSHOT("screenshot", "Pictures/AEmulator", "Pictures/AEmulator", "Pictures/AEmulator"),
        VIDEO("video", "Videos/AEmulator", "Videos/AEmulator", "Movies/AEmulator"),
    }

    enum class Mode { PHONE, GUEST, CUSTOM }

    data class Choice(val mode: Mode = Mode.PHONE, val path: String = "")

    /** A folder to write into. [shown] is the path the person sees in the "Saved" message. */
    class Target(val dir: File, val shown: String, val mediaRel: String?, val guestPath: String? = null)

    private const val FILE = "capture-location.json"

    fun get(ctx: Context, kind: Kind): Choice = runCatching {
        val json = org.json.JSONObject(android.util.AtomicFile(File(ctx.applicationContext.filesDir, FILE)).openRead().bufferedReader().use { it.readText() })
        val o = json.optJSONObject(kind.key) ?: return Choice()
        Choice(runCatching { Mode.valueOf(o.optString("mode", "PHONE")) }.getOrDefault(Mode.PHONE), o.optString("path", ""))
    }.getOrDefault(Choice())

    fun set(ctx: Context, kind: Kind, choice: Choice) {
        val file = android.util.AtomicFile(File(ctx.applicationContext.filesDir, FILE))
        val all = org.json.JSONObject()
        for (k in Kind.values()) {
            val c = if (k == kind) choice else get(ctx, k)
            all.put(k.key, org.json.JSONObject().put("mode", c.mode.name).put("path", c.path))
        }
        val stream = file.startWrite()
        try {
            stream.write(all.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Throwable) { file.failWrite(stream); throw error }
    }

    /** A typed path: absolute, or relative to the phone's shared storage; "~" is not special. */
    fun normalize(path: String): String {
        val p = path.trim().replace('\\', '/')
        if (p.isEmpty()) return ""
        val root = Environment.getExternalStorageDirectory().path
        val abs = if (p.startsWith("/")) p else "$root/$p"
        return abs.replace(Regex("/{2,}"), "/").trimEnd('/').ifEmpty { "/" }
    }

    /** The phone's own folder for [kind]. */
    fun phoneTarget(kind: Kind): Target {
        val dir = when (kind) {
            Kind.SCREENSHOT -> File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "AEmulator")
            Kind.VIDEO -> File(Environment.getExternalStorageDirectory(), kind.phoneRel)
        }
        return Target(dir, "/sdcard/${kind.phoneRel}", kind.mediaRel)
    }

    /**
     * The folder for [kind] now. The guest and custom choices fall back to the phone's folder when theirs cannot be made or written,
     * so a capture is never lost to a bad setting.
     */
    fun resolve(ctx: Context, kind: Kind, img: GuestImage, paths: VmPaths): Target {
        val c = get(ctx, kind)
        when (c.mode) {
            Mode.PHONE -> {}
            Mode.GUEST -> {
                val card = runCatching { Sdcard.resolve(ctx, img, paths) }.getOrNull()
                if (card != null) {
                    val dir = File(card, kind.guestRel)
                    if (usable(dir)) return Target(dir, dir.path, null, img.sdcardPath.trimEnd('/') + "/" + kind.guestRel)
                }
            }
            Mode.CUSTOM -> {
                val p = normalize(c.path)
                if (p.isNotEmpty()) {
                    val dir = File(p)
                    if (usable(dir)) return Target(dir, dir.path, null)
                }
            }
        }
        return phoneTarget(kind)
    }

    /**
     * The screenshot folder of one machine: its own setting ([VmSettings.screenshotDir], see [ScreenshotDest]) when it has one,
     * otherwise the app-wide choice. A folder that cannot be written falls back to the phone's folder.
     * Callers handle [ScreenshotDest.OFF] before asking.
     */
    fun resolveScreenshot(ctx: Context, img: GuestImage, paths: VmPaths): Target {
        val own = ScreenshotDest.normalize(img.settings.screenshotDir)
        when (own) {
            ScreenshotDest.DEFAULT -> return resolve(ctx, Kind.SCREENSHOT, img, paths)
            ScreenshotDest.CARD -> {
                val card = runCatching { Sdcard.resolve(ctx, img, paths) }.getOrNull()
                if (card != null) {
                    val dir = File(card, "Pictures")
                    if (usable(dir)) return Target(dir, dir.path, null, img.sdcardPath.trimEnd('/') + "/Pictures")
                }
            }
            ScreenshotDest.MACHINE -> {
                val dir = File(paths.dir, "Pictures")
                if (usable(dir)) return Target(dir, dir.path, null)
            }
            else -> ScreenshotDest.picturesRelative(own)?.let { rel ->
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), rel)
                // no writability test: without all-files access the MediaStore fallback of Screenshot can still create it
                return Target(dir, "/sdcard/Pictures/$rel", "Pictures/$rel")
            }
        }
        return phoneTarget(Kind.SCREENSHOT)
    }

    private fun usable(dir: File): Boolean = runCatching {
        (dir.isDirectory || dir.mkdirs() || dir.isDirectory) && dir.canWrite()
    }.getOrDefault(false)
}
