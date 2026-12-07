/* Added for AEmulator-Plus-MCP, 2026-12-07. GPL-3.0; see LICENSE and NOTICE.md.
 *
 * The control channel of one running machine. A machine lives in its own process (VmSlots): its touch, its frames and
 * its guest commands only exist there, so the MCP server (which runs in the app's main process, where the library and
 * the file pickers are) drives it over a loopback TCP socket with one JSON object per line:
 *
 *     -> {"token":"...","cmd":"tap","args":{"x":100,"y":200}}\n
 *     <- {"ok":true,"result":{...}}\n
 *
 * Loopback only, and the token from McpConfig is required: any app on the phone can reach 127.0.0.1, but not this.
 */
package app.aemu.core

import android.graphics.Bitmap
import android.os.SystemClock
import android.system.Os
import app.aemu.mcp.McpConfig
import app.aemu.mcp.McpError
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal class McpBridge(private val vm: GuestVm) {
    @Volatile private var server: ServerSocket? = null
    @Volatile var port: Int = 0
        private set
    val running: Boolean get() = server != null

    fun start(): Boolean {
        if (server != null) return true
        return runCatching {
            val s = ServerSocket()
            s.reuseAddress = true
            s.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8)
            server = s
            port = s.localPort
            McpConfig.writeVmState(vm.ctx, vm.img.id, vm.state.name, port)
            thread(name = "mcp-bridge", isDaemon = true) {
                while (server === s) {
                    val c = runCatching { s.accept() }.getOrNull() ?: break
                    thread(name = "mcp-bridge-conn", isDaemon = true) {
                        runCatching { serve(c) }.onFailure { vm.log("mcp: ${it.message}") }
                        runCatching { c.close() }
                    }
                }
            }
            vm.log("mcp: control bridge on 127.0.0.1:$port")
        }.isSuccess
    }

    fun stop() {
        val s = server ?: return
        server = null
        port = 0
        runCatching { s.close() }
        McpConfig.writeVmState(vm.ctx, vm.img.id, "STOPPED", 0)
    }

    /** Called from every state change: the app process reads the state and the port from this file. */
    fun publish(state: String) {
        McpConfig.writeVmState(vm.ctx, vm.img.id, state, port)
    }

    private fun serve(c: Socket) {
        c.soTimeout = 0
        val input = c.getInputStream().buffered(32768)
        val out = c.getOutputStream()
        while (true) {
            val line = readLine(input) ?: return
            if (line.isBlank()) continue
            val reply = runCatching {
                val req = JSONObject(line)
                val token = McpConfig.token(vm.ctx)
                if (McpConfig.load(vm.ctx).auth && req.optString("token") != token)
                    throw McpError("unauthorized: the token in files/mcp/config.json is required")
                val cmd = req.optString("cmd")
                val args = req.optJSONObject("args") ?: JSONObject()
                JSONObject().put("ok", true).put("result", handle(cmd, args))
            }.getOrElse { t ->
                JSONObject().put("ok", false).put("error", "${t.message ?: t.javaClass.simpleName}")
            }
            out.write((reply.toString() + "\n").toByteArray())
            out.flush()
        }
    }

    private fun readLine(input: java.io.InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) return buf.toString("UTF-8")
            buf.write(b)
            if (buf.size() > 12 * 1024 * 1024) return null
        }
    }

    // ------------------------------------------------------------------ the commands

    private fun handle(cmd: String, a: JSONObject): JSONObject {
        val state = vm.state
        fun requireRunning() {
            if (state != GuestVm.State.RUNNING && state != GuestVm.State.BOOTING)
                throw McpError("the machine is ${state.name.lowercase()}, not running")
        }
        fun pt(): Pair<Int, Int> {
            val g = geometry()
            val w = g.first.coerceAtLeast(1)
            val h = g.second.coerceAtLeast(1)
            return w to h
        }
        return when (cmd) {
            "state" -> JSONObject()
                .put("id", vm.img.id).put("name", vm.img.name)
                .put("state", state.name).put("api", vm.img.api)
                .put("model", vm.img.model).put("brand", vm.img.brand).put("skin", vm.img.skin)
                .put("arch", vm.img.arch.id).put("engine", vm.img.engine.name)
                .put("width", vm.settings.width).put("height", vm.settings.height).put("density", vm.settings.density)
                .put("display", JSONObject().put("width", pt().first).put("height", pt().second))
                .put("slot", vm.slot).put("adbPort", vm.adb.port)
                .put("booted", state == GuestVm.State.RUNNING)
                .put("bridgePort", port)

            "tap" -> {
                requireRunning()
                val x = a.getInt("x"); val y = a.getInt("y")
                vm.input.tap(x, y)
                ok(x, y)
            }
            "longpress" -> {
                requireRunning()
                val x = a.getInt("x"); val y = a.getInt("y"); val ms = a.optLong("ms", 600L)
                vm.input.touch(listOf(InputService.P(1, x, y)), true)
                Thread.sleep(ms.coerceIn(80L, 10_000L))
                vm.input.touch(emptyList(), true)
                ok(x, y)
            }
            "swipe" -> {
                requireRunning()
                val x1 = a.getInt("x1"); val y1 = a.getInt("y1")
                val x2 = a.getInt("x2"); val y2 = a.getInt("y2")
                val ms = a.optInt("ms", 300)
                vm.input.swipe(x1, y1, x2, y2, ms.coerceIn(20, 10_000))
                JSONObject().put("done", true)
            }
            "touch" -> {
                requireRunning()
                // a whole gesture in one call: [[x,y], ...] plus a final release, for multi-finger drags
                val points = a.optJSONArray("points") ?: JSONArray()
                val ms = a.optInt("ms", 300)
                val steps = a.optInt("steps", 12).coerceIn(1, 200)
                gesture(points, ms, steps)
            }
            "key" -> {
                requireRunning()
                val action = a.optString("action", "press")
                val code = a.getInt("code")
                if (action == "down") vm.input.key(code, true)
                else if (action == "up") vm.input.key(code, false)
                else vm.input.press(code, a.optLong("ms", 80L))
                JSONObject().put("code", code).put("action", action)
            }
            "home" -> { requireRunning(); vm.input.home(true); Thread.sleep(120); vm.input.home(false); JSONObject().put("done", true) }
            "recents" -> { requireRunning(); vm.input.recents(vm.img.api, vm.img.skin); JSONObject().put("done", true) }
            "text" -> {
                requireRunning()
                val text = a.getString("text")
                val typed = typeText(text)
                JSONObject().put("typed", typed).put("length", text.length)
            }
            "screenshot" -> {
                requireRunning()
                val png = screenshot() ?: throw McpError("the guest screen is not readable yet (still booting?)")
                JSONObject().put("png", android.util.Base64.encodeToString(png, android.util.Base64.NO_WRAP))
                    .put("bytes", png.size).put("width", pt().first).put("height", pt().second)
            }
            "ui" -> {
                requireRunning()
                JSONObject().put("xml", uiDump())
            }
            "shell" -> {
                requireRunning()
                val command = a.getString("cmd")
                val timeout = a.optLong("timeoutMs", 60_000L).coerceIn(1_000L, 900_000L)
                val started = SystemClock.elapsedRealtime()
                val out = runCatching { vm.guestShell("($command) 2>&1; echo \"__exit__:\$?\"", timeout) }
                    .getOrElse { "error: ${it.message}" }
                val code = Regex("__exit__:(-?\\d+)").findAll(out).lastOrNull()?.groupValues?.get(1)?.toIntOrNull() ?: -1
                val clean = out.replace(Regex("\\n?__exit__:-?\\d+\\s*$"), "")
                JSONObject().put("output", clean).put("exitCode", code)
                    .put("ms", SystemClock.elapsedRealtime() - started)
            }
            "ls" -> {
                val dir = hostPath(a.getString("path"))
                if (!dir.isDirectory) throw McpError("not a directory: ${a.getString("path")}")
                val arr = JSONArray()
                dir.listFiles()?.sortedBy { it.name }?.forEach { f ->
                    arr.put(JSONObject().put("name", f.name).put("dir", f.isDirectory)
                        .put("size", if (f.isFile) f.length() else 0L)
                        .put("modified", f.lastModified()))
                }
                JSONObject().put("path", a.getString("path")).put("entries", arr)
            }
            "stat" -> {
                val f = hostPath(a.getString("path"))
                JSONObject().put("exists", f.exists()).put("dir", f.isDirectory)
                    .put("size", if (f.isFile) f.length() else 0L).put("modified", f.lastModified())
            }
            "read" -> {
                val f = hostPath(a.getString("path"))
                if (!f.isFile) throw McpError("no such file: ${a.getString("path")}")
                val max = a.optInt("maxBytes", 262_144).coerceIn(1, 8 * 1024 * 1024)
                val len = minOf(f.length(), max.toLong()).toInt()
                val bytes = ByteArray(len)
                f.inputStream().use { it.read(bytes) }
                JSONObject().put("bytes", len).put("truncated", f.length() > len)
                    .put("base64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
            }
            "write" -> {
                val f = hostPath(a.getString("path"))
                f.parentFile?.mkdirs()
                val data = android.util.Base64.decode(a.getString("base64"), android.util.Base64.NO_WRAP)
                val append = a.optBoolean("append", false)
                java.io.FileOutputStream(f, append).use { it.write(data) }
                runCatching { Os.chmod(f.path, 0x1a4) }    // 0644: the guest reads what we put there
                JSONObject().put("bytes", data.size).put("path", f.path)
            }
            "mkdir" -> {
                val f = hostPath(a.getString("path"))
                JSONObject().put("created", f.mkdirs() || f.isDirectory)
            }
            "rm" -> {
                val f = hostPath(a.getString("path"))
                ImageStore.wipe(f)
                JSONObject().put("removed", !f.exists())
            }
            "install" -> install(a.getString("path"))
            "log" -> {
                val n = a.optInt("lines", 120).coerceIn(1, 2000)
                JSONObject().put("lines", JSONArray(vm.lines().takeLast(n)))
            }
            "props" -> {
                val keys = a.optJSONArray("keys")
                val out = JSONObject()
                if (keys != null) {
                    for (i in 0 until keys.length()) {
                        val k = keys.optString(i)
                        out.put(k, vm.props.get(k) ?: "")
                    }
                } else {
                    for (name in listOf("system/build.prop", "default.prop", "system/etc/prop.default")) {
                        val f = File(vm.paths.root, name)
                        if (!f.isFile) continue
                        PropArea.parseProps(runCatching { f.readText() }.getOrDefault("")).forEach { (k, v) ->
                            if (!out.has(k)) out.put(k, v)
                        }
                    }
                }
                JSONObject().put("props", out)
            }
            "battery" -> {
                if (a.has("reset")) vm.resetBattery()
                else vm.setManualBattery(a.optInt("percent", 80), a.optBoolean("charging", true))
                JSONObject().put("percent", vm.hostBatteryLevel).put("charging", vm.hostBatteryCharging)
            }
            "logcat" -> {
                requireRunning()
                val n = a.optInt("lines", 200).coerceIn(1, 5000)
                val filter = a.optString("filter")
                val cmd = if (filter.isBlank()) "logcat -d -t $n" else "logcat -d -t $n | grep -i " + shellQuote(filter)
                JSONObject().put("output", vm.guestShell(cmd, 60_000))
            }
            else -> throw McpError("unknown command: $cmd")
        }
    }

    private fun ok(x: Int, y: Int) = JSONObject().put("x", x).put("y", y)

    private fun geometry(): Pair<Int, Int> {
        val g = runCatching { File(vm.paths.root, "dhd.fbgeom").readText().trim().split(Regex("\\s+")).map { it.toInt() } }.getOrNull()
        if (g != null && g.size >= 2 && g[0] > 0 && g[1] > 0) return g[0] to g[1]
        return vm.settings.width to vm.settings.height
    }

    /** A multi-point gesture: each entry is [[id,x,y], ...]; the last point of each id is where the finger lifts. */
    private fun gesture(points: JSONArray, ms: Int, steps: Int): JSONObject {
        if (points.length() == 0) throw McpError("no points")
        val frames = points.length()
        for (i in 0 until frames) {
            val frame = points.optJSONArray(i) ?: continue
            val list = ArrayList<InputService.P>(frame.length())
            for (j in 0 until frame.length()) {
                val p = frame.optJSONArray(j) ?: continue
                list.add(InputService.P(p.optInt(0, 1), p.optInt(1), p.optInt(2)))
            }
            vm.input.touch(list, true)
            if (frames > 1) Thread.sleep((ms / (frames - 1)).coerceAtLeast(8).toLong())
        }
        vm.input.touch(emptyList(), true)
        return JSONObject().put("frames", frames).put("steps", steps)
    }

    /** Printable ASCII as key events (instant, no guest tool involved); anything else through the guest's `input text`. */
    private fun typeText(text: String): Int {
        var typed = 0
        val ascii = text.all { it.code in 32..126 }
        if (ascii) {
            for (ch in text) {
                val (code, shift) = keyFor(ch) ?: continue
                if (shift) vm.input.typeKey(KEY_SHIFT_LEFT, true)
                vm.input.typeKey(code, true)
                Thread.sleep(12)
                vm.input.typeKey(code, false)
                if (shift) vm.input.typeKey(KEY_SHIFT_LEFT, false)
                typed++
                Thread.sleep(6)
            }
            return typed
        }
        val escaped = text.replace("\\", "\\\\").replace("'", "'\\''").replace(" ", "%s")
        vm.guestShell("input text '$escaped'", 60_000)
        return text.length
    }

    private fun keyFor(ch: Char): Pair<Int, Boolean>? {
        val lower = ch.lowercaseChar()
        return when {
            ch in 'a'..'z' -> (29 + (ch - 'a')) to false
            ch in 'A'..'Z' -> (29 + (lower - 'a')) to true
            ch in '0'..'9' -> (if (ch == '0') 7 else 8 + (ch - '1')) to false
            else -> when (ch) {
                ' ' -> 62 to false
                '\n' -> 66 to false
                '\t' -> 61 to false
                ',' -> 55 to false
                '.' -> 56 to false
                '-' -> 69 to false
                '=' -> 70 to false
                '/' -> 76 to false
                ';' -> 74 to false
                '\'' -> 75 to false
                '[' -> 71 to false
                ']' -> 72 to false
                '\\' -> 73 to false
                '`' -> 68 to false
                else -> when (ch) {
                    '!' -> 8 to true
                    '@' -> 9 to true
                    '#' -> 10 to true
                    '$' -> 11 to true
                    '%' -> 12 to true
                    '^' -> 13 to true
                    '&' -> 14 to true
                    '*' -> 15 to true
                    '(' -> 16 to true
                    ')' -> 17 to true
                    '_' -> 69 to true
                    '+' -> 70 to true
                    '{' -> 71 to true
                    '}' -> 72 to true
                    '|' -> 73 to true
                    ':' -> 74 to true
                    '"' -> 75 to true
                    '<' -> 55 to true
                    '>' -> 56 to true
                    '?' -> 76 to true
                    '~' -> 68 to true
                    else -> null
                }
            }
        }
    }

    private fun shellQuote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /** The guest's own screencap; the framebuffer is the fallback for a system whose screencap is missing. */
    private fun screenshot(): ByteArray? {
        val tmp = File(vm.paths.root, "data/local/tmp/.aemu-mcp.png")
        runCatching { tmp.parentFile?.mkdirs(); tmp.delete() }
        runCatching { vm.guestShell("screencap -p /data/local/tmp/.aemu-mcp.png", 30_000) }
        val png = runCatching { tmp.takeIf { it.isFile && it.length() > 0 }?.readBytes() }.getOrNull()
        runCatching { tmp.delete() }
        if (png != null && png.size > 8) return png
        return framebufferPng()
    }

    private fun framebufferPng(): ByteArray? {
        val (w, h) = geometry()
        if (w <= 0 || h <= 0) return null
        for (fmt in intArrayOf(2, 1, 0)) {
            val px = IntArray(w * h)
            val ok = runCatching { Screenshot.readFrame(vm.paths.fb, w, h, fmt, 1, 0, px) }.getOrDefault(false)
            if (!ok) continue
            if (px.all { it == px[0] }) continue
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.setPixels(px, 0, w, 0, 0, w, h)
            val bos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
            bmp.recycle()
            return bos.toByteArray()
        }
        return null
    }

    private fun uiDump(): String {
        val f = File(vm.paths.root, "data/local/tmp/.aemu-mcp.xml")
        runCatching { f.parentFile?.mkdirs(); f.delete() }
        val out = vm.guestShell("uiautomator dump /data/local/tmp/.aemu-mcp.xml 2>&1", 45_000)
        val xml = runCatching { f.takeIf { it.isFile && it.length() > 0 }?.readText() }.getOrNull()
        runCatching { f.delete() }
        return xml ?: throw McpError("uiautomator dump failed: ${out.trim().take(300)}")
    }

    private fun install(path: String): JSONObject {
        val src = File(path)
        if (!src.isFile) throw McpError("no such APK: $path")
        val dst = File(vm.paths.root, "data/local/tmp/.aemu-mcp-install.apk")
        dst.parentFile?.mkdirs()
        src.inputStream().use { i -> dst.outputStream().use { o -> i.copyTo(o, 65536) } }
        runCatching { Os.chmod(dst.path, 0x1a4) }
        runCatching { TreeFixer(vm.ctx, vm.paths, vm.img, vm::log).seedOwners() }
        val out = runCatching { vm.guestShell("pm install ${vm.pmInstallFlags} /data/local/tmp/.aemu-mcp-install.apk", 900_000) }
            .getOrElse { "error: ${it.message}" }
        runCatching { dst.delete() }
        val success = out.lines().any { it.trim().startsWith("Success") }
        return JSONObject().put("success", success).put("output", out.trim().takeLast(2000))
    }

    /** A guest path to the host file that holds it: the tree itself, or the shared card. */
    private fun hostPath(path: String): File {
        val p = path.trim().ifEmpty { "/" }
        val card = Sdcard.hostDir(vm.paths)
        if (card != null) {
            for (root in listOf("/sdcard", "/storage/emulated/0", "/storage/self/primary", vm.img.sdcardPath)) {
                if (p == root) return card
                if (p.startsWith("$root/")) return File(card, p.removePrefix("$root/"))
            }
        }
        val f = File(vm.paths.root, p.trimStart('/'))
        val root = vm.paths.root.canonicalFile
        if (!f.canonicalFile.path.startsWith(root.path)) throw McpError("path escapes the machine: $path")
        return f
    }

    companion object {
        private const val KEY_SHIFT_LEFT = 59
    }
}

/** The app side of [McpBridge]: one command, one answer. */
object McpBridgeClient {
    fun call(ctx: android.content.Context, id: String, cmd: String, args: JSONObject = JSONObject(), timeoutMs: Int = 60_000): JSONObject {
        val port = McpConfig.bridgePort(ctx, id)
        if (port <= 0) throw McpError("machine $id is not running")
        val request = JSONObject().put("token", McpConfig.token(ctx)).put("cmd", cmd).put("args", args)
        Socket().use { s ->
            s.soTimeout = timeoutMs
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 5_000)
            s.getOutputStream().apply { write((request.toString() + "\n").toByteArray()); flush() }
            val line = readLine(s.getInputStream().buffered(32768))
                ?: throw McpError("the machine did not answer (command: $cmd)")
            val reply = runCatching { JSONObject(line) }.getOrElse { throw McpError("bad answer from the machine: ${line.take(200)}") }
            if (!reply.optBoolean("ok")) throw McpError(reply.optString("error", "command failed"))
            return reply.optJSONObject("result") ?: JSONObject()
        }
    }

    private fun readLine(input: java.io.InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) return buf.toString("UTF-8")
            buf.write(b)
        }
    }
}
