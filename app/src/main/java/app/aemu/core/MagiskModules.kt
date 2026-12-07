/* Added for AEmulator-Plus-MCP, 2026-12-07. GPL-3.0; see LICENSE and NOTICE.md.
 *
 * Magisk module installation done by the app instead of by the guest's `magisk --install-module`.
 *
 * Why: that command runs assorted shell code inside the emulated Android with busybox, grep, awk and unzip, and several of
 * those helpers abort under the translator ("aemu64: fatal signal 6 in /system/bin/grep", "fdsan: double-close of file
 * descriptor 0"). The installer then prints its "Powered by Magisk" banner, exits 0 — and leaves nothing behind, which is
 * the "shows complete but is not installed" report from the AEmulator forum. A missing /data/adb/modules_update makes it
 * worse, and the directory is gone after every boot because the daemon merges it into modules.
 *
 * A module is, for the overwhelming majority of them, a folder of files with a module.prop: extract it into
 * /data/adb/modules/<id> and MagiskCore.Overlay copies its system/ tree into the guest at the next boot, exactly as the
 * daemon's magic mount would. Modules that ship customize.sh/install.sh keep them; the app runs them when the machine is
 * up, and says so when it cannot.
 */
package app.aemu.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

internal object MagiskModules {

    class Entry(val id: String, val name: String, val version: String, val files: Int, val script: String?)

    private val SAFE = Regex("^[A-Za-z0-9._-]{1,64}$")

    private class Prop(val values: Map<String, String>) {
        val id get() = values["id"].orEmpty()
        val name get() = values["name"].orEmpty()
        val version get() = values["version"].orEmpty()
    }

    private fun parseProp(text: String): Prop {
        val m = HashMap<String, String>()
        for (line in text.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) continue
            val i = t.indexOf('=')
            if (i <= 0) continue
            m[t.substring(0, i).trim()] = t.substring(i + 1).trim()
        }
        return Prop(m)
    }

    /** What a machine has: the folders of /data/adb/modules, with their module.prop. */
    fun list(ctx: Context, vmId: String): JSONArray {
        val root = VmPaths(ctx, vmId).root
        val arr = JSONArray()
        val dirs = File(root, "data/adb/modules").listFiles()?.filter { it.isDirectory }?.sortedBy { it.name } ?: emptyList()
        for (d in dirs) {
            val prop = File(d, "module.prop").takeIf { it.isFile }
                ?.let { runCatching { parseProp(it.readText()) }.getOrNull() }
            arr.put(JSONObject()
                .put("id", prop?.id?.ifEmpty { d.name } ?: d.name)
                .put("name", prop?.name.orEmpty())
                .put("version", prop?.version.orEmpty())
                .put("disabled", File(d, "disable").exists())
                .put("remove", File(d, "remove").exists())
                .put("files", d.walkTopDown().count { it.isFile }))
        }
        return arr
    }

    /**
     * Extracts [zip] into /data/adb/modules/<id> of a stopped machine. The next boot copies its system/ files into the
     * guest (MagiskCore.Overlay) and runs service.sh / post-fs-data.sh through the daemon as usual.
     */
    fun install(ctx: Context, vmId: String, zip: File): Entry {
        require(zip.isFile) { "no such module: ${zip.path}" }
        return VmStorageLease(ctx.filesDir).use { lease ->
            lease.acquire()
            GuestStorageWriters.requireIdle(ctx)
            val paths = VmPaths(ctx, vmId)
            val modulesDir = File(paths.root, "data/adb/modules").apply { mkdirs() }
            MagiskCore.ensureModuleDirs(paths.root)

            val propText = ZipFile(zip).use { z ->
                val e = z.getEntry("module.prop") ?: error("this zip has no module.prop: not a Magisk module")
                z.getInputStream(e).use { it.readBytes().toString(Charsets.UTF_8) }
            }
            val prop = parseProp(propText)
            val id = prop.id
            if (!SAFE.matches(id)) error("module.prop has no usable id (\"$id\")")

            val dest = File(modulesDir, id)
            if (dest.exists()) ImageStore.wipe(dest)
            dest.mkdirs()
            var files = 0
            var script: String? = null
            ZipFile(zip).use { z ->
                for (e in z.entries()) {
                    if (e.isDirectory) continue
                    val name = e.name.replace('\\', '/').trimStart('/')
                    if (name.startsWith("META-INF/") || name == "module.prop") continue
                    // no traversal, no absolute paths, nothing outside the module folder
                    if (name.split('/').any { it.isEmpty() || it == "." || it == ".." }) continue
                    if (name.length > 240) continue
                    val out = File(dest, name)
                    if (!out.canonicalFile.path.startsWith(dest.canonicalFile.path)) continue
                    out.parentFile?.mkdirs()
                    z.getInputStream(e).use { i -> out.outputStream().use { o -> i.copyTo(o, 65536) } }
                    files++
                    val exec = name.endsWith(".sh") || name.startsWith("system/bin/") || name.startsWith("system/xbin/")
                    runCatching { android.system.Os.chmod(out.path, if (exec) 0x1ed else 0x1a4) }
                    if (name == "customize.sh" || name == "install.sh") script = name
                }
            }
            File(dest, "module.prop").writeText(propText)
            runCatching { android.system.Os.chmod(File(dest, "module.prop").path, 0x1a4) }
            // the ownership table is keyed by inode: the guest has to see the new files as root
            runCatching { TreeFixer(ctx, paths, ImageStore.get(ctx, vmId) ?: error("VM no longer exists"), { _ -> }).seedOwners() }
            ImageStore.get(ctx, vmId)?.let { img ->
                ImageStore.save(ctx, img.copy(sizeBytes = ImageStore.du(paths.dir)))
            }
            Entry(id, prop.name, prop.version, files, script)
        }
    }

    fun remove(ctx: Context, vmId: String, moduleId: String): Boolean {
        if (!SAFE.matches(moduleId)) error("bad module id: $moduleId")
        return VmStorageLease(ctx.filesDir).use { lease ->
            lease.acquire()
            GuestStorageWriters.requireIdle(ctx)
            val paths = VmPaths(ctx, vmId)
            val dir = File(paths.root, "data/adb/modules/$moduleId")
            val existed = dir.exists()
            ImageStore.wipe(dir)
            ImageStore.wipe(File(paths.root, "data/adb/modules_update/$moduleId"))
            ImageStore.get(ctx, vmId)?.let { ImageStore.save(ctx, it.copy(sizeBytes = ImageStore.du(paths.dir))) }
            existed
        }
    }

    /** The installer script a module ships, for the caller to run inside a booted machine. */
    fun scriptOf(ctx: Context, vmId: String, moduleId: String): String? {
        for (name in listOf("customize.sh", "install.sh")) {
            if (File(VmPaths(ctx, vmId).root, "data/adb/modules/$moduleId/$name").isFile) return name
        }
        return null
    }
}
