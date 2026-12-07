/* Added for AEmulator-Plus-MCP, 2026-12-07: a hot patch layer for the engine, so a fix ships without reinstalling the
 * APK. A zip with assets/… and lib/… lands in files/hotpatch; EngineAssets and VmPaths prefer it over what the APK
 * carries from the next boot on. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.mcp

import android.system.Os
import app.aemu.core.EngineAssets
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

object McpHot {
    fun dir(ctx: android.content.Context): File = File(ctx.filesDir, "hotpatch")

    private fun assetsDir(ctx: android.content.Context) = File(dir(ctx), "assets")
    private fun libsDir(ctx: android.content.Context) = File(dir(ctx), "lib")
    private fun manifest(ctx: android.content.Context) = File(dir(ctx), "manifest.json")

    fun status(): McpOut {
        val ctx = McpHost.ctx
        val d = dir(ctx)
        if (!d.isDirectory) {
            return McpOut("no hot patch: the APK's own files are used", JSONObject()
                .put("active", false).put("dir", d.path).put("files", JSONArray()))
        }
        val rows = JSONArray()
        var total = 0L
        for (root in listOf(assetsDir(ctx), libsDir(ctx))) {
            val base = root.parentFile?.let { root.name } ?: root.name
            root.walkTopDown().filter { it.isFile }.forEach { f ->
                total += f.length()
                rows.put(JSONObject().put("path", "$base/" + f.relativeTo(root).path.replace('\\', '/'))
                    .put("bytes", f.length()))
            }
        }
        val meta = runCatching { JSONObject(manifest(ctx).readText()) }.getOrNull()
        val text = "hot patch active: ${rows.length()} file(s), ${total / 1024} KB" +
            (meta?.optString("appliedAt")?.let { ", applied $it" } ?: "")
        return McpOut(text, JSONObject()
            .put("active", rows.length() > 0).put("dir", d.path).put("files", rows)
            .put("manifest", meta ?: JSONObject.NULL))
    }

    fun apply(zip: File, clearFirst: Boolean): McpOut {
        val ctx = McpHost.ctx
        if (!zip.isFile) throw McpError("no such file: ${zip.path}")
        if (clearFirst) clear()
        val d = dir(ctx)
        val assets = assetsDir(ctx).apply { mkdirs() }
        val libs = libsDir(ctx).apply { mkdirs() }
        var count = 0
        var bytes = 0L
        val written = JSONArray()
        ZipFile(zip).use { z ->
            for (e in z.entries()) {
                if (e.isDirectory) continue
                val name = e.name.replace('\\', '/').trimStart('/')
                val dest = when {
                    name.startsWith("assets/") -> File(d, name)
                    name.startsWith("engines/") -> File(assets, name)
                    name.startsWith("lib/") -> File(libs, name.removePrefix("lib/"))
                    name.endsWith(".so") && !name.contains('/') -> File(libs, name)
                    name == "manifest.json" -> continue
                    else -> continue
                }
                val root = d.canonicalFile
                if (!dest.canonicalFile.path.startsWith(root.path)) continue
                dest.parentFile?.mkdirs()
                z.getInputStream(e).use { i -> dest.outputStream().use { o -> i.copyTo(o, 65536) } }
                if (dest.parentFile == libs) runCatching { Os.chmod(dest.path, 0x1ed) }   // 0755: it is executed
                count++
                bytes += dest.length()
                written.put(dest.relativeTo(d).path.replace('\\', '/'))
            }
        }
        if (count == 0) throw McpError("nothing to apply: the zip has no assets/… or lib/… entries")
        val at = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date())
        manifest(ctx).writeText(JSONObject()
            .put("source", zip.name).put("appliedAt", at).put("files", written).toString(2))
        EngineAssets.setOverlay(File(d, "assets"))
        return McpOut("applied $count file(s), ${bytes / 1024} KB from ${zip.name} — they are used at the next boot",
            JSONObject().put("files", count).put("bytes", bytes).put("appliedAt", at))
    }

    fun clear(): McpOut {
        val ctx = McpHost.ctx
        val d = dir(ctx)
        val had = d.isDirectory
        if (had) d.deleteRecursively()
        EngineAssets.setOverlay(null)
        return McpOut(if (had) "hot patch removed: back to the APK's own files" else "there was no hot patch",
            JSONObject().put("cleared", had))
    }
}
