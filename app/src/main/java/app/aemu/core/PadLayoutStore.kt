/* Added for AEmulator Plus, 2026-12-16: editable on-screen controls (profile library, per-game choice). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The person's profiles and which one each game uses. The built-in default is always first and is not stored. A profile is
 * shared by every game that picked it; a game that needs its own layout makes a copy ([duplicate]) and picks that.
 * One JSON file, written through a temporary file so a crash never leaves half of it.
 */
class PadLayoutStore(private val file: File) {
    /** one instance for the life of the store: the editor asks for the list on every redraw, and the default's element ids stay put */
    private val builtIn = PadProfile.default()
    private val saved = ArrayList<PadProfile>()
    private val perGame = LinkedHashMap<String, String>()
    private var loaded = false

    @Synchronized
    private fun ensure() {
        if (loaded) return
        loaded = true
        runCatching {
            if (!file.exists()) return
            val o = JSONObject(file.readText())
            val arr = o.optJSONArray("profiles") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i)?.let { PadJson.readProfile(it) } ?: continue
                if (p.id != PadProfile.DEFAULT_ID && saved.none { it.id == p.id }) saved.add(p)
            }
            val g = o.optJSONObject("games")
            g?.keys()?.forEach { k -> g.optString(k).takeIf { it.isNotEmpty() }?.let { perGame[k] = it } }
        }
    }

    /** The built-in default followed by the person's profiles. */
    @Synchronized
    fun all(): List<PadProfile> { ensure(); return listOf(builtIn) + saved.toList() }

    @Synchronized
    fun find(id: String?): PadProfile? = all().firstOrNull { it.id == id }

    /** The profile [vmId] uses; the default when it never picked one or the one it picked is gone. */
    @Synchronized
    fun active(vmId: String): PadProfile { ensure(); return find(perGame[vmId]) ?: builtIn }

    @Synchronized
    fun setActive(vmId: String, profileId: String) {
        ensure()
        if (find(profileId) == null) return
        perGame[vmId] = profileId
        write()
    }

    /** How many games use [profileId]. */
    @Synchronized
    fun usedBy(profileId: String): Int { ensure(); return perGame.values.count { it == profileId } }

    /** Stores [p] (a new one is added, an existing one replaced). The built-in default cannot be stored: nothing happens and false is returned. */
    @Synchronized
    fun save(p: PadProfile): Boolean {
        ensure()
        if (p.id == PadProfile.DEFAULT_ID || p.builtIn) return false
        val clean = p.sanitized()
        val i = saved.indexOfFirst { it.id == clean.id }
        if (i >= 0) saved[i] = clean else saved.add(clean)
        write()
        return true
    }

    /** A name not used by another profile: [base], else "[base] 2", "[base] 3" ... ([except] is the profile that is being renamed). */
    @Synchronized
    fun uniqueName(base: String, except: String? = null): String {
        val names = all().filter { it.id != except }.map { it.name.lowercase() }.toSet()
        val b = base.trim().take(PadProfile.MAX_NAME - 4).ifEmpty { "Profile" }
        if (b.lowercase() !in names) return b
        var n = 2
        while ("$b $n".lowercase() in names) n++
        return "$b $n"
    }

    /** A copy of [p] under a new name, stored; the caller picks it. */
    @Synchronized
    fun duplicate(p: PadProfile): PadProfile {
        ensure()
        val c = p.copyAs(uniqueName("${p.name} copy")).sanitized()
        saved.add(c); write()
        return c
    }

    /** A new profile with nothing on the screen. */
    @Synchronized
    fun create(name: String): PadProfile {
        ensure()
        val c = PadProfile(PadProfile.newId(), uniqueName(name), emptyList(), 0.6f)
        saved.add(c); write()
        return c
    }

    @Synchronized
    fun rename(id: String, name: String): Boolean {
        ensure()
        val i = saved.indexOfFirst { it.id == id }
        if (i < 0) return false
        saved[i] = saved[i].copy(name = uniqueName(name, id)).sanitized()
        write()
        return true
    }

    /** Deletes a profile; every game that used it goes back to the default. The built-in default cannot be deleted. */
    @Synchronized
    fun delete(id: String): Boolean {
        ensure()
        if (!saved.removeAll { it.id == id }) return false
        perGame.entries.removeAll { it.value == id }
        write()
        return true
    }

    /** Adds the profiles of an exported file under fresh ids and names; the result is what was added (empty when [text] is not a profile file). */
    @Synchronized
    fun import(text: String): List<PadProfile> {
        ensure()
        val added = PadJson.import(text).map { p ->
            p.copy(id = PadProfile.newId(), name = uniqueName(p.name), builtIn = false)
        }
        if (added.isNotEmpty()) { saved.addAll(added); write() }
        return added
    }

    fun export(p: PadProfile): String = PadJson.export(p)

    private fun write() {
        runCatching {
            val o = JSONObject()
            o.put("profiles", JSONArray().also { a -> saved.forEach { a.put(PadJson.profile(it)) } })
            o.put("games", JSONObject().also { g -> perGame.forEach { (k, v) -> g.put(k, v) } })
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(o.toString())
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        }
    }

    companion object {
        fun fileFor(filesDir: File) = File(filesDir, "pad_profiles.json")
    }
}
