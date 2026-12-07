/* Added for AEmulator-Plus-MCP, 2026-12-07: where the server keeps its settings, its token and the state of every
 * machine it can drive. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.mcp

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

object McpConfig {
    const val DEFAULT_PORT = 8642

    class Settings(
        val enabled: Boolean = true,
        val port: Int = DEFAULT_PORT,
        /** listen on every interface (a client on another machine) instead of 127.0.0.1 only */
        val lan: Boolean = false,
        /** start the server with the app; the token is always required */
        val autostart: Boolean = true,
        /** true when the token has to be presented (always, unless someone edited the file to trust the device) */
        val auth: Boolean = true,
        val token: String = "",
    )

    fun dir(ctx: Context): File = File(ctx.filesDir, "mcp").apply { mkdirs() }

    private fun file(ctx: Context): File = File(dir(ctx), "config.json")

    @Synchronized
    fun load(ctx: Context): Settings {
        val f = file(ctx)
        val json = if (f.isFile) runCatching { JSONObject(f.readText()) }.getOrNull() else null
        val token = json?.optString("token")?.takeIf { it.length >= 16 } ?: newToken().also { t ->
            val base = json ?: JSONObject().put("enabled", true).put("port", DEFAULT_PORT)
                .put("lan", false).put("autostart", true).put("auth", true)
            runCatching { f.writeText(base.put("token", t).toString(2)) }
        }
        return Settings(
            enabled = json?.optBoolean("enabled", true) ?: true,
            port = json?.optInt("port", DEFAULT_PORT)?.takeIf { it in 1024..65535 } ?: DEFAULT_PORT,
            lan = json?.optBoolean("lan", false) ?: false,
            autostart = json?.optBoolean("autostart", true) ?: true,
            auth = json?.optBoolean("auth", true) ?: true,
            token = token,
        )
    }

    @Synchronized
    fun save(ctx: Context, s: Settings) {
        val json = JSONObject()
            .put("enabled", s.enabled).put("port", s.port).put("lan", s.lan)
            .put("autostart", s.autostart).put("auth", s.auth)
            .put("token", s.token.ifEmpty { newToken() })
        file(ctx).writeText(json.toString(2))
    }

    fun newToken(): String {
        val abc = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val r = SecureRandom()
        return (1..32).map { abc[r.nextInt(abc.length)] }.joinToString("")
    }

    /** The token the VM-side bridge checks; the same file both processes read. */
    fun token(ctx: Context): String = load(ctx).token

    // ------------------------------------------------------------------ per-machine state

    fun vmStateFile(ctx: Context, id: String): File = File(dir(ctx), "vm-$id.json")

    /** Written by the machine's own process: its state, and the port of its control bridge while it runs. */
    fun writeVmState(ctx: Context, id: String, state: String, port: Int) {
        runCatching {
            JSONObject().put("id", id).put("state", state).put("port", port)
                .put("updatedAt", System.currentTimeMillis())
                .also { vmStateFile(ctx, id).writeText(it.toString()) }
        }
    }

    fun readVmState(ctx: Context, id: String): JSONObject? =
        runCatching { JSONObject(vmStateFile(ctx, id).readText()) }.getOrNull()

    fun clearVmState(ctx: Context, id: String) {
        runCatching { vmStateFile(ctx, id).delete() }
    }

    /** id -> state for every machine that has ever run on this install. */
    fun states(ctx: Context): Map<String, String> {
        val out = HashMap<String, String>()
        dir(ctx).listFiles()?.forEach { f ->
            val name = f.name
            if (!name.startsWith("vm-") || !name.endsWith(".json")) return@forEach
            val id = name.removePrefix("vm-").removeSuffix(".json")
            val j = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return@forEach
            out[id] = j.optString("state", "STOPPED")
        }
        return out
    }

    fun bridgePort(ctx: Context, id: String): Int = readVmState(ctx, id)?.optInt("port", 0) ?: 0
}
