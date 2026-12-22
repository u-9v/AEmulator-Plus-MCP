/* Added for AEmulator Plus X (2026-12-17): where the screenshots of a machine are saved. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

/**
 * Where a screenshot of a running machine is written.
 *
 * The setting belongs to the machine ([app.aemu.core.VmSettings.screenshotDir]) and is one of:
 *  - [DEFAULT] (""): whatever the app settings say (see [CaptureLocation]);
 *  - [CARD] ("card"): the machine's own card folder, "AEmulator/<ROM folder>/Pictures" in the phone's
 *    storage. The guest sees that folder as its own "Pictures", and it is the place issue #217 asks
 *    for ("AEmulator > [ROM Dir] > Pictures");
 *  - [OFF] ("none"): nothing is saved;
 *  - [MACHINE] ("machine"): the machine's own folder inside the app's data directory, which needs no
 *    permission and is removed with the machine;
 *  - [PUBLIC] ("public"): the phone's public "Pictures/AEmulator", where the screenshots went before;
 *  - anything else: a folder of the person's own choosing under the phone's public "Pictures",
 *    e.g. "AEmulator/Galaxy S3".
 *
 * Only a relative path is accepted for the last case: the setting may not point outside the folder it
 * belongs to, so "..", an absolute path and a Windows drive are refused and fall back to [DEFAULT].
 * The names that Android and FAT do not allow in a file name are dropped as well.
 */
object ScreenshotDest {
    /** the default: the app-wide choice of [CaptureLocation] */
    const val DEFAULT = ""
    /** the machine's own card folder, "AEmulator/<ROM folder>/Pictures" */
    const val CARD = "card"
    /** nothing is saved */
    const val OFF = "none"
    /** the machine's own folder inside the app's data directory */
    const val MACHINE = "machine"
    /** the phone's public "Pictures/AEmulator", where the screenshots went before */
    const val PUBLIC = "public"
    /** the folder under the phone's Pictures the public destination lives in */
    const val DEFAULT_FOLDER = "AEmulator"
    /** the longest path that is kept */
    const val MAX_LENGTH = 120

    /** the characters Android and FAT do not allow in a file name */
    private const val FORBIDDEN = "<>:\"|?*"

    /**
     * The name of the card folder of a machine ("<name> (<id>)"), the folder the screenshots go into
     * by default (issue #217). The name of the machine is cleaned the way the card folder is, so that
     * the folder of the screenshots is the folder of the card.
     */
    fun romFolderName(name: String, id: String): String {
        val safe = name.replace(Regex("[^\\p{L}\\p{N} ._-]"), "_").take(40).ifBlank { id }
        return "$safe ($id)"
    }

    /**
     * The canonical form of a stored value: [DEFAULT], [OFF], [MACHINE], [PUBLIC] or a cleaned relative
     * path. Never null, so it can be written to the settings as it is.
     */
    fun normalize(value: String?): String {
        val v = value?.trim().orEmpty()
        if (v.isEmpty()) return DEFAULT
        if (v.equals(CARD, ignoreCase = true)) return CARD
        if (v.equals(OFF, ignoreCase = true)) return OFF
        if (v.equals(MACHINE, ignoreCase = true)) return MACHINE
        if (v.equals(PUBLIC, ignoreCase = true)) return PUBLIC
        val clean = cleanPath(v)
        return if (clean.isEmpty()) DEFAULT else clean.take(MAX_LENGTH)
    }

    /**
     * The path of the destination under the phone's public Pictures folder
     * ("Pictures/AEmulator" and the like), or null when the screenshots do not go there.
     */
    fun picturesPath(value: String?): String? {
        val v = normalize(value)
        if (v == OFF || v == MACHINE || v == CARD || v == DEFAULT) return null
        val rel = if (v == PUBLIC) DEFAULT_FOLDER else v
        return "Pictures/$rel"
    }

    /** the same path without the leading "Pictures/", for a plain file on the phone */
    fun picturesRelative(value: String?): String? = picturesPath(value)?.removePrefix("Pictures/")

    /** true when nothing is saved */
    fun isOff(value: String?) = normalize(value) == OFF

    /** true when the screenshots go into the machine's own folder inside the app */
    fun isMachine(value: String?) = normalize(value) == MACHINE

    /** true when the screenshots go into the phone's public "Pictures/AEmulator" */
    fun isPublic(value: String?) = normalize(value) == PUBLIC

    /** true when the screenshots go into the machine's own card folder */
    fun isCard(value: String?) = normalize(value) == CARD

    /**
     * The path as it is shown to the person: the card folder of the machine, the folder under
     * "Pictures", or what the special values mean. [romDir] is the card folder name of the machine
     * ("<name> (<id>)"), when it is known.
     */
    fun describe(value: String?, romDir: String? = null): String = when (normalize(value)) {
        OFF -> "not saved"
        MACHINE -> "the machine's folder"
        DEFAULT -> "as in the app settings"
        CARD -> if (romDir.isNullOrEmpty()) "the machine's card folder" else "AEmulator/$romDir/Pictures"
        PUBLIC -> DEFAULT_FOLDER
        else -> normalize(value)
    }

    /**
     * A relative path of clean folder names, or "" when the value cannot be one: a path that
     * is absolute, that climbs out of the folder with "..", or that holds a name Android or
     * FAT would not take.
     */
    private fun cleanPath(v: String): String {
        if (v.startsWith('/') || v.startsWith('\\')) return ""
        // a Windows drive letter ("C:\") or a UNC path
        if (v.length >= 2 && v[1] == ':') return ""
        val parts = ArrayList<String>()
        for (raw in v.replace('\\', '/').split('/')) {
            val seg = raw.trim()
            if (seg.isEmpty() || seg == ".") continue
            if (seg == "..") return ""
            if (seg.any { it < ' ' || it in FORBIDDEN }) return ""
            parts.add(seg)
        }
        return parts.joinToString("/")
    }
}
