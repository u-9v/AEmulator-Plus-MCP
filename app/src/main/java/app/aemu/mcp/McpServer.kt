/* Added for AEmulator-Plus-MCP, 2026-12-07. GPL-3.0; see LICENSE and NOTICE.md.
 *
 * A Model Context Protocol server for the app: JSON-RPC 2.0 over the "Streamable HTTP" transport
 * (POST /mcp, one JSON response or one SSE event per request). No third-party dependencies: the app ships
 * org.json, and a plain ServerSocket is enough for the handful of clients an emulator ever has.
 *
 * The tool table itself lives in McpTools.kt; this file knows nothing about emulators.
 */
package app.aemu.mcp

import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import kotlin.concurrent.thread

object McpProtocol {
    /** The revision this server speaks. Clients that ask for an older one get theirs echoed back. */
    const val VERSION = "2025-06-18"
    val SUPPORTED = listOf("2024-11-05", "2025-03-26", "2025-06-18")
}

/** A tool failure that is reported to the model as text, not as a protocol error. */
class McpError(message: String) : Exception(message)

/** What a tool answers: text for the model, optional structure, optional PNG. */
class McpOut(
    val text: String,
    val json: JSONObject? = null,
    val png: ByteArray? = null,
    val isError: Boolean = false,
)

class McpTool(
    val name: String,
    val title: String,
    val description: String,
    val inputSchema: JSONObject,
    val invoke: (JSONObject) -> McpOut,
)

/**
 * One HTTP endpoint. [loopbackOnly] keeps it off the network (reachable through `adb forward` only).
 * [token], when not empty, must be sent as `Authorization: Bearer <token>` or `X-AEmulator-Token`.
 */
class McpServer(
    private val preferredPort: Int,
    private val loopbackOnly: Boolean,
    private val token: String,
    private val serverName: String,
    private val serverVersion: String,
    private val instructions: String,
    private val tools: () -> List<McpTool>,
    private val health: () -> JSONObject,
) {
    @Volatile private var socket: ServerSocket? = null
    @Volatile var port: Int = 0
        private set
    val running: Boolean get() = socket != null

    fun start(): Boolean {
        if (socket != null) return true
        val address = if (loopbackOnly) InetAddress.getByName("127.0.0.1") else null
        for (i in 0 until 12) {
            val candidate = if (preferredPort > 0) preferredPort + i else 0
            val s = runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(address, candidate), 16)
                }
            }.getOrNull() ?: continue
            socket = s
            port = s.localPort
            Log.i(TAG, "mcp: listening on ${if (loopbackOnly) "127.0.0.1" else "all interfaces"}:$port")
            thread(name = "mcp-accept", isDaemon = true) { acceptLoop(s) }
            return true
        }
        Log.w(TAG, "mcp: no free port around $preferredPort")
        return false
    }

    fun stop() {
        val s = socket ?: return
        socket = null
        runCatching { s.close() }
    }

    private fun acceptLoop(s: ServerSocket) {
        while (socket === s) {
            val c = runCatching { s.accept() }.getOrNull() ?: break
            thread(name = "mcp-conn", isDaemon = true) {
                runCatching { handle(c) }.onFailure { if (socket != null) Log.w(TAG, "mcp: ${it.message}") }
                runCatching { c.close() }
            }
        }
    }

    // ------------------------------------------------------------------ HTTP

    private fun handle(c: Socket) {
        c.soTimeout = 60_000
        val input = c.getInputStream().buffered(16 * 1024)
        val out = c.getOutputStream()
        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) return
        val method = parts[0].uppercase()
        val path = parts[1].substringBefore('?')
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }

        if (path == "/health") {
            val body = health().put("protocolVersion", McpProtocol.VERSION).put("tools", tools().size)
            reply(out, 200, "application/json; charset=utf-8", body.toString().toByteArray()); return
        }
        if (method == "GET" && (path == "/" || path == "/index.json")) {
            val body = JSONObject()
                .put("server", serverName).put("version", serverVersion)
                .put("protocolVersion", McpProtocol.VERSION)
                .put("endpoint", "/mcp")
                .put("transport", "streamable-http")
                .put("tools", tools().map { it.name })
            reply(out, 200, "application/json; charset=utf-8", body.toString().toByteArray()); return
        }
        if (method == "GET") {
            // No server-initiated messages: the spec lets a server answer 405 here so clients stop opening the stream.
            reply(out, 405, "application/json; charset=utf-8", "{\"error\":\"no server-initiated stream\"}".toByteArray()); return
        }
        if (method == "DELETE") {
            reply(out, 200, "application/json; charset=utf-8", "{}".toByteArray()); return
        }
        if (method != "POST") {
            reply(out, 405, "text/plain", "method not allowed".toByteArray()); return
        }

        if (!authorized(headers)) {
            reply(out, 401, "application/json; charset=utf-8",
                "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32001,\"message\":\"unauthorized\"},\"id\":null}".toByteArray())
            return
        }

        val body = readBody(input, headers)
        if (body.isEmpty()) {
            reply(out, 400, "application/json; charset=utf-8", "{\"error\":\"empty body\"}".toByteArray()); return
        }
        val text = String(body, Charsets.UTF_8)
        val parsed = runCatching { JSONObject(text) }.getOrNull()
            ?: runCatching { JSONArray(text) }.getOrNull()
            ?: run {
                reply(out, 400, "application/json; charset=utf-8",
                    "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32700,\"message\":\"parse error\"},\"id\":null}".toByteArray())
                return
            }

        val answers = JSONArray()
        var sessionId: String? = null
        if (parsed is JSONArray) {
            for (i in 0 until parsed.length()) parsed.optJSONObject(i)?.let { m ->
                val a = dispatch(m)
                if (a != null) answers.put(a)
                if (m.optString("method") == "initialize") sessionId = UUID.randomUUID().toString()
            }
        } else {
            val m = parsed as JSONObject
            dispatch(m)?.let { answers.put(it) }
            if (m.optString("method") == "initialize") sessionId = UUID.randomUUID().toString()
        }

        val extra = HashMap<String, String>()
        sessionId?.let { extra["Mcp-Session-Id"] = it }
        if (answers.length() == 0) {
            // only notifications: 202 with no body, as the transport specification asks
            reply(out, 202, null, ByteArray(0), extra); return
        }
        val payload = if (parsed is JSONArray) answers.toString() else answers.getJSONObject(0).toString()
        val wantsSse = (headers["accept"] ?: "").contains("text/event-stream") &&
            !(headers["accept"] ?: "").contains("application/json")
        if (wantsSse) {
            val sse = "event: message\ndata: $payload\n\n"
            reply(out, 200, "text/event-stream", sse.toByteArray(), extra)
        } else {
            reply(out, 200, "application/json; charset=utf-8", payload.toByteArray(), extra)
        }
    }

    private fun authorized(headers: Map<String, String>): Boolean {
        if (token.isEmpty()) return true
        val auth = headers["authorization"] ?: ""
        if (auth.equals("Bearer $token", ignoreCase = true)) return true
        val direct = headers["x-aemulator-token"] ?: headers["x-aemu-token"] ?: ""
        return direct == token
    }

    private fun reply(out: OutputStream, code: Int, contentType: String?, body: ByteArray, extra: Map<String, String> = emptyMap()) {
        val head = StringBuilder()
        head.append("HTTP/1.1 ").append(code).append(' ').append(statusText(code)).append("\r\n")
        if (contentType != null) head.append("Content-Type: ").append(contentType).append("\r\n")
        head.append("Content-Length: ").append(body.size).append("\r\n")
        head.append("Connection: close\r\n")
        head.append("Cache-Control: no-store\r\n")
        for ((k, v) in extra) head.append(k).append(": ").append(v).append("\r\n")
        head.append("\r\n")
        out.write(head.toString().toByteArray())
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun statusText(code: Int) = when (code) {
        200 -> "OK"; 202 -> "Accepted"; 400 -> "Bad Request"; 401 -> "Unauthorized"
        404 -> "Not Found"; 405 -> "Method Not Allowed"; 413 -> "Payload Too Large"; else -> "OK"
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 16384) return null
        }
    }

    private fun readBody(input: InputStream, headers: Map<String, String>): ByteArray {
        if ((headers["transfer-encoding"] ?: "").contains("chunked", true)) {
            val out = java.io.ByteArrayOutputStream()
            while (true) {
                val sizeLine = readLine(input) ?: break
                val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
                if (size == 0) { readLine(input); break }
                val chunk = ByteArray(size)
                readFully(input, chunk)
                out.write(chunk)
                readLine(input)
                if (out.size() > 16 * 1024 * 1024) break
            }
            return out.toByteArray()
        }
        val len = headers["content-length"]?.toIntOrNull() ?: return ByteArray(0)
        if (len <= 0 || len > 16 * 1024 * 1024) return ByteArray(0)
        val body = ByteArray(len)
        readFully(input, body)
        return body
    }

    private fun readFully(input: InputStream, into: ByteArray) {
        var off = 0
        while (off < into.size) {
            val n = input.read(into, off, into.size - off)
            if (n <= 0) break
            off += n
        }
    }

    // ------------------------------------------------------------------ JSON-RPC

    private fun dispatch(msg: JSONObject): JSONObject? {
        val method = msg.optString("method", "")
        if (method.isEmpty()) return null                     // a response from the client: nothing to answer
        if (!msg.has("id")) return null                       // notification (initialized, cancelled...)
        val id = msg.opt("id")
        return when (method) {
            "initialize" -> ok(id, initializeResult(msg.optJSONObject("params")))
            "ping" -> ok(id, JSONObject())
            "tools/list" -> ok(id, JSONObject().put("tools", JSONArray(tools().map { toolJson(it) })))
            "tools/call" -> callTool(id, msg.optJSONObject("params") ?: JSONObject())
            "resources/list" -> ok(id, JSONObject().put("resources", JSONArray()))
            "resources/templates/list" -> ok(id, JSONObject().put("resourceTemplates", JSONArray()))
            "prompts/list" -> ok(id, JSONObject().put("prompts", JSONArray()))
            "logging/setLevel" -> ok(id, JSONObject())
            else -> error(id, -32601, "Method not found: $method")
        }
    }

    private fun initializeResult(params: JSONObject?): JSONObject {
        val asked = params?.optString("protocolVersion").orEmpty()
        val version = if (asked in McpProtocol.SUPPORTED) asked else McpProtocol.VERSION
        return JSONObject()
            .put("protocolVersion", version)
            .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
            .put("serverInfo", JSONObject().put("name", serverName).put("version", serverVersion))
            .put("instructions", instructions)
    }

    private fun toolJson(tool: McpTool): JSONObject = JSONObject()
        .put("name", tool.name)
        .put("title", tool.title)
        .put("description", tool.description)
        .put("inputSchema", tool.inputSchema)

    private fun callTool(id: Any?, params: JSONObject): JSONObject {
        val name = params.optString("name")
        val args = params.optJSONObject("arguments") ?: JSONObject()
        val tool = tools().firstOrNull { it.name == name }
            ?: return error(id, -32602, "Unknown tool: $name")
        val out = try {
            tool.invoke(args)
        } catch (e: McpError) {
            McpOut(e.message ?: "tool failed", isError = true)
        } catch (t: Throwable) {
            Log.w(TAG, "tool $name failed", t)
            McpOut("${t.javaClass.simpleName}: ${t.message ?: "failed"}", isError = true)
        }
        val content = JSONArray()
        out.png?.let {
            content.put(JSONObject().put("type", "image").put("mimeType", "image/png")
                .put("data", Base64.encodeToString(it, Base64.NO_WRAP)))
        }
        content.put(JSONObject().put("type", "text").put("text", out.text))
        val result = JSONObject().put("content", content).put("isError", out.isError)
        out.json?.let { result.put("structuredContent", it) }
        return ok(id, result)
    }

    private fun ok(id: Any?, result: JSONObject): JSONObject =
        JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL).put("result", result)

    private fun error(id: Any?, code: Int, message: String): JSONObject =
        JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL)
            .put("error", JSONObject().put("code", code).put("message", message))

    companion object {
        const val TAG = "AEmulatorMCP"
    }
}
