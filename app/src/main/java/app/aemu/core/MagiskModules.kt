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
                    runCatching { android.system.Os.chmod(out.path, if (executable(name)) 0x1ed else 0x1a4) }
                    if (name == "customize.sh" || name == "install.sh") script = name
                }
            }
            File(dest, "module.prop").writeText(propText)
            runCatching { android.system.Os.chmod(File(dest, "module.prop").path, 0x1a4) }
            // The two things customize.sh does that a plain extraction cannot: drop the per-ABI folders where the
            // module's own scripts expect the binaries (LSPosed/Vector keep bin/<abi>/dex2oat and liboat_hook.so), and
            // make the daemons executable. Without either the module installs, looks complete and never starts.
            flattenAbiBins(dest, ImageStore.get(ctx, vmId)?.abi.orEmpty())
            placeZygisk(dest)
            markExecutable(dest)
            // the ownership table is keyed by inode: the guest has to see the new files as root
            runCatching { TreeFixer(ctx, paths, ImageStore.get(ctx, vmId) ?: error("VM no longer exists"), { _ -> }).seedOwners() }
            ImageStore.get(ctx, vmId)?.let { img ->
                ImageStore.save(ctx, img.copy(sizeBytes = ImageStore.du(paths.dir)))
            }
            Entry(id, prop.name, prop.version, files, script)
        }
    }

    /**
     * A Zygisk module's companion library is `zygisk/<abi>.so`. Vector ships the same file as
     * `lib/<abi>/libzygisk.so` and its customize.sh moves it into place — without this Magisk has nothing to load into
     * the processes, the framework never activates, and the manager only says "Not activated".
     */
    private fun placeZygisk(dest: File) {
        val zygisk = File(dest, "zygisk")
        if (zygisk.isDirectory && zygisk.listFiles()?.any { it.isFile && it.name.endsWith(".so") } == true) return
        val lib = File(dest, "lib")
        if (!lib.isDirectory) return
        val dirs = lib.listFiles()?.filter { it.isDirectory } ?: return
        if (dirs.isEmpty()) return
        zygisk.mkdirs()
        for (d in dirs) {
            val sos = d.listFiles()?.filter { it.isFile && it.name.endsWith(".so") } ?: continue
            if (sos.size != 1) continue          // one library per ABI is the shape this rule knows
            val target = File(zygisk, "${d.name}.so")
            sos[0].inputStream().use { i -> target.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
            runCatching { android.system.Os.chmod(target.path, 0x1a4) }
        }
    }

    /** `daemon`, `cli`, the binaries under bin/ and every script run; everything else is data. */
    private fun executable(name: String): Boolean =
        name == "daemon" || name == "cli" || name.startsWith("bin/") || name.endsWith(".sh")

    private fun markExecutable(dest: File) {
        dest.walkTopDown().filter { it.isFile }.forEach { f ->
            val rel = f.relativeTo(dest).path.replace('\\', '/')
            runCatching { android.system.Os.chmod(f.path, if (executable(rel)) 0x1ed else 0x1a4) }
        }
    }

    /**
     * LSPosed and Vector ship bin/<abi>/dex2oat and bin/<abi>/liboat_hook.so and their customize.sh moves them to
     * bin/dex2oat32|64 and bin/liboat_hook32|64.so for the ABI of the device. Done here for the machine's own ABI.
     */
    private fun flattenAbiBins(dest: File, abi: String) {
        val bin = File(dest, "bin")
        if (!bin.isDirectory) return
        val dirs = bin.listFiles()?.filter { it.isDirectory } ?: return
        if (dirs.isEmpty()) return
        val is64 = abi.contains("64") || abi.contains("x86_64")
        fun pick(want64: Boolean): File? = dirs.firstOrNull { d ->
            val n = d.name.lowercase()
            if (want64) n == abi.lowercase() || n.contains("64") || n == "arm64-v8a"
            else n == abi.lowercase() || n == "armeabi-v7a" || n == "x86" || (!n.contains("64") && n != "x86_64")
        }
        fun move(dir: File?, from: String, to: String) {
            val src = dir?.let { File(it, from) } ?: return
            if (!src.isFile) return
            val target = File(bin, to)
            src.inputStream().use { i -> target.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
            runCatching { android.system.Os.chmod(target.path, 0x1ed) }
            runCatching { src.delete() }
        }
        // the 32-bit side is always part of the layout; the 64-bit one only when the guest has one
        val arm32 = dirs.firstOrNull { it.name == "armeabi-v7a" } ?: dirs.firstOrNull { !it.name.contains("64") }
        move(arm32, "dex2oat", "dex2oat32")
        move(arm32, "liboat_hook.so", "liboat_hook32.so")
        if (is64) {
            val d64 = pick(true)
            move(d64, "dex2oat", "dex2oat64")
            move(d64, "liboat_hook.so", "liboat_hook64.so")
        }
        // the per-ABI folders are only the source of the two files: Magisk's own install never creates them
        for (d in dirs) {
            if (d.listFiles()?.all { f -> !f.isFile || f.name.endsWith(".sha256") } == true) ImageStore.wipe(d)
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
