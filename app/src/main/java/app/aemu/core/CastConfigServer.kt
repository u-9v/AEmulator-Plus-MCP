/* Added for AEmulator Plus (2026-12-15): the app whitelist of the CastOS VM's receiver. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * EurekaROM does not ask Google which apps the receiver may run: it asks http://localhost/google-why-are-you-being-so-evilzz-whitelist,
 * where a lighttpd on port 80 runs a CGI that answers from /system/usr/share/eureka-apps/configs/apps.conf (the Default Media
 * Receiver CC1AD845 is in it). Without that the receiver has no apps at all and every launch is NOT_FOUND; here the VM's
 * port 80 does not exist (an app cannot bind it), so this answers on a loopback port that cast_shell is given with
 * --config-download-server-url. Every request is written to the VM log, so a log shows whether the firmware came.
 */
class CastConfigServer(private val root: File, private val log: (String) -> Unit) : Closeable {
    private var server: ServerSocket? = null
    @Volatile private var closed = false
    val port: Int get() = server?.localPort ?: 0

    /** The file the CGI would serve: the one the ROM's updater downloaded (/data/eureka/apps.conf), else the one it ships. */
    fun appsFile(): File? = listOf("data/eureka/apps.conf", "system/usr/share/eureka-apps/configs/apps.conf")
        .map { File(root, it) }.firstOrNull { it.isFile && it.length() > 0 }

    /** Starts listening; false when there is no whitelist in the image. */
    @Synchronized fun start(): Boolean {
        if (server != null) return true
        val file = appsFile() ?: run { log("cast: no apps.conf in the image, the receiver will have no apps"); return false }
        val s = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        server = s
        log("cast: serving ${file.path.removePrefix(root.path)} (${file.length()} bytes) to the receiver on 127.0.0.1:${s.localPort}")
        Thread({
            while (!closed) {
                val c = try { s.accept() } catch (_: Exception) { break }
                Thread({ serve(c) }, "cast-config").apply { isDaemon = true; start() }
            }
        }, "cast-config-accept").apply { isDaemon = true; start() }
        return true
    }

    private fun serve(c: Socket) {
        c.use {
            try {
                c.soTimeout = 15000
                val input = c.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val request = input.readLine() ?: return
                while (true) { val h = input.readLine() ?: break; if (h.isEmpty()) break }   // (headers are of no interest)
                val target = request.split(' ').getOrNull(1) ?: "/"
                log("cast: the receiver asked for ${target.take(160)}")
                val body = normalize(appsFile()?.readBytes() ?: ByteArray(0))
                val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nCache-Control: no-cache, no-store, max-age=0, must-revalidate\r\n" +
                    "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                c.getOutputStream().apply { write(head.toByteArray(Charsets.ISO_8859_1)); if (!request.startsWith("HEAD")) write(body); flush() }
            } catch (_: Exception) { /* the receiver went away */ }
        }
    }

    companion object {
        /**
         * The firmware strips the JSON guard ")]}'" + LINE FEED and takes the rest as JSON ("Got Json config response: {...}"); the ROM's
         * apps.conf has a space after the guard, which leaves it in place: "Invalid config response data" and no app list at all
         * (reproduced with the real cast_shell). Google's own answer, and the file's content, are the same JSON once that is fixed.
         */
        fun normalize(raw: ByteArray): ByteArray {
            val guard = ")]}'".toByteArray()
            var body = raw
            if (body.size > guard.size && body.copyOfRange(0, guard.size).contentEquals(guard) && body[guard.size] != '\n'.code.toByte()) {
                val rest = if (body[guard.size] == ' '.code.toByte() || body[guard.size] == '\t'.code.toByte() || body[guard.size] == '\r'.code.toByte())
                    body.copyOfRange(guard.size + 1, body.size) else body.copyOfRange(guard.size, body.size)
                body = guard + byteArrayOf('\n'.code.toByte()) + rest
            }
            if (body.isNotEmpty() && body.last() != '\n'.code.toByte()) body += byteArrayOf('\n'.code.toByte())
            return body
        }
    }

    override fun close() { closed = true; runCatching { server?.close() }; server = null }
}
