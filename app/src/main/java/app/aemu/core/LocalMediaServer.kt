/* Added for AEmulator Plus (2026-12-15): serves files of the phone to the CastOS VM's receiver. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * A minimal HTTP/1.1 file server on 127.0.0.1 (the VM's sockets are the phone's, so its receiver can reach it, and nothing else
 * can): GET and HEAD, byte ranges (a player seeks with them), CORS open. One thread per connection.
 */
class LocalMediaServer : Closeable {
    interface Source {
        val name: String
        val mime: String
        val length: Long
        /** The bytes from [offset] on. */
        fun open(offset: Long): InputStream
    }

    private val sources = ConcurrentHashMap<Int, Source>()
    private val ids = AtomicInteger(1)
    private var server: ServerSocket? = null
    @Volatile private var closed = false

    val port: Int get() = server?.localPort ?: 0

    @Synchronized fun start() {
        if (server != null) return
        val s = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        server = s
        Thread({
            while (!closed) {
                val c = try { s.accept() } catch (_: Exception) { break }
                Thread({ serve(c) }, "cast-media").apply { isDaemon = true; start() }
            }
        }, "cast-media-accept").apply { isDaemon = true; start() }
    }

    /** The URL the receiver is to load for [source]. */
    fun add(source: Source): String {
        start()
        val id = ids.getAndIncrement()
        sources[id] = source
        return "http://127.0.0.1:$port/m/$id/" + URLEncoder.encode(source.name, "UTF-8").replace("+", "%20")
    }

    private fun serve(c: Socket) {
        c.use {
            try {
                c.soTimeout = 60000
                val input = c.getInputStream().buffered()
                val out = c.getOutputStream().buffered()
                fun line(): String? {
                    val b = StringBuilder()
                    while (true) { val x = input.read(); if (x < 0) return if (b.isEmpty()) null else b.toString(); if (x == '\n'.code) return b.toString().trimEnd('\r'); b.append(x.toChar()); if (b.length > 8192) return null }
                }
                while (true) {
                    val request = line() ?: return
                    val headers = HashMap<String, String>()
                    while (true) { val h = line() ?: return; if (h.isEmpty()) break; val k = h.indexOf(':'); if (k > 0) headers[h.substring(0, k).trim().lowercase()] = h.substring(k + 1).trim() }
                    val parts = request.split(' ')
                    val method = parts.getOrNull(0) ?: return
                    val src = Regex("^/m/(\\d+)/").find(parts.getOrNull(1) ?: "")?.groupValues?.get(1)?.toIntOrNull()?.let { sources[it] }
                    val cors = "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: Range\r\nAccess-Control-Expose-Headers: Content-Length, Content-Range\r\n"
                    if (method == "OPTIONS") { out.write("HTTP/1.1 204 No Content\r\n${cors}Content-Length: 0\r\n\r\n".toByteArray()); out.flush(); continue }
                    if (src == null || (method != "GET" && method != "HEAD")) {
                        out.write("HTTP/1.1 404 Not Found\r\n${cors}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); out.flush(); return
                    }
                    var start = 0L; var end = src.length - 1; var partial = false
                    Regex("^bytes=(\\d*)-(\\d*)$").find(headers["range"] ?: "")?.let { m ->
                        val a = m.groupValues[1]; val b = m.groupValues[2]
                        if (a.isEmpty() && b.isNotEmpty()) { start = maxOf(0L, src.length - b.toLong()) }
                        else if (a.isNotEmpty()) { start = a.toLong(); if (b.isNotEmpty()) end = minOf(end, b.toLong()) }
                        partial = true
                    }
                    if (start > end || start >= src.length) {
                        out.write("HTTP/1.1 416 Range Not Satisfiable\r\n${cors}Content-Range: bytes */${src.length}\r\nContent-Length: 0\r\n\r\n".toByteArray()); out.flush(); continue
                    }
                    val n = end - start + 1
                    val head = StringBuilder(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                    head.append(cors).append("Content-Type: ${src.mime}\r\nAccept-Ranges: bytes\r\nContent-Length: $n\r\n")
                    if (partial) head.append("Content-Range: bytes $start-$end/${src.length}\r\n")
                    head.append("\r\n")
                    out.write(head.toString().toByteArray())
                    if (method == "GET") {
                        src.open(start).use { f ->
                            val buf = ByteArray(64 * 1024); var left = n
                            while (left > 0) { val r = f.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (r < 0) break; out.write(buf, 0, r); left -= r }
                        }
                    }
                    out.flush()
                    if (headers["connection"]?.equals("close", true) == true) return
                }
            } catch (_: Exception) { /* the receiver closed it (a player does, when it seeks) */ }
        }
    }

    override fun close() { closed = true; runCatching { server?.close() }; server = null; sources.clear() }
}
