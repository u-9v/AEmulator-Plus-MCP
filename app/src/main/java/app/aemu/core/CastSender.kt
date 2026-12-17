/* Added for AEmulator Plus (2026-12-15): a CASTV2 sender for the CastOS VM's receiver. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * What a phone's Cast button does, to the receiver of a CastOS VM: TLS to port 8009, length-prefixed protobuf CastMessages with
 * JSON inside, namespaces connection / heartbeat / receiver / media. The VM's sockets are the phone's own, so the receiver is at
 * 127.0.0.1. The device's certificate is Google's, not checked here (and no device-authentication challenge is sent: the receiver
 * does not require one from a sender that does not ask for it).
 *
 * Default Media Receiver (CC1AD845) is launched and given a URL. The receiver fetches the app itself from Google, so the VM needs
 * its internet. No Cast SDK, no mDNS: pure JVM, so it is testable without Android.
 */
class CastSender(
    private val host: String = "127.0.0.1",
    private val port: Int = 8009,
    private val log: (String) -> Unit = {},
) : Closeable {
    companion object {
        const val DEFAULT_MEDIA_RECEIVER = "CC1AD845"
        const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
        const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
        const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
        const val NS_MEDIA = "urn:x-cast:com.google.cast.media"
        private const val SOURCE = "sender-aemu"
        private const val RECEIVER = "receiver-0"
        private const val MAX_MESSAGE = 1 shl 20

        /** CastMessage { protocol_version=0 (CASTV2_1_0), source_id, destination_id, namespace, payload_type=STRING, payload_utf8 }. */
        internal fun encode(source: String, dest: String, ns: String, payload: String): ByteArray {
            val o = java.io.ByteArrayOutputStream()
            fun varint(v: Int) { var x = v; while (x >= 0x80) { o.write((x and 0x7f) or 0x80); x = x ushr 7 }; o.write(x) }
            fun string(tag: Int, s: String) { val b = s.toByteArray(Charsets.UTF_8); o.write(tag); varint(b.size); o.write(b) }
            o.write(0x08); varint(0)
            string(0x12, source); string(0x1a, dest); string(0x22, ns)
            o.write(0x28); varint(0)
            string(0x32, payload)
            return o.toByteArray()
        }

        internal class Message(val source: String, val dest: String, val ns: String, val payload: String)

        internal fun decode(b: ByteArray): Message {
            var i = 0
            fun varint(): Long { var r = 0L; var s = 0; while (true) { val c = b[i++].toInt() and 0xff; r = r or ((c and 0x7f).toLong() shl s); if (c < 0x80) return r; s += 7 } }
            var source = ""; var dest = ""; var ns = ""; var text = ""
            while (i < b.size) {
                val key = varint().toInt()
                when (key and 7) {
                    0 -> varint()
                    2 -> {
                        val n = varint().toInt()
                        if (n < 0 || i + n > b.size) throw IOException("bad CastMessage")
                        val s = String(b, i, n, Charsets.UTF_8); i += n
                        when (key ushr 3) { 2 -> source = s; 3 -> dest = s; 4 -> ns = s; 6 -> text = s }
                    }
                    1 -> i += 8
                    5 -> i += 4
                    else -> throw IOException("bad CastMessage")
                }
            }
            return Message(source, dest, ns, text)
        }
    }

    private var socket: java.net.Socket? = null
    private var out: DataOutputStream? = null
    private val requestIds = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableFuture<Map<String, Any?>>>()
    private val writeLock = Any()
    @Volatile private var closed = false

    // what the receiver last said
    @Volatile var connected = false; private set
    @Volatile var appId: String? = null; private set
    @Volatile var appName: String? = null; private set
    @Volatile var sessionId: String? = null; private set
    @Volatile var transportId: String? = null; private set
    @Volatile var mediaSessionId: Int = 0; private set
    @Volatile var playerState: String? = null; private set
    @Volatile var idleReason: String? = null; private set
    @Volatile var title: String? = null; private set
    @Volatile var position: Double = 0.0; private set
    @Volatile var duration: Double = 0.0; private set
    @Volatile var volume: Double = -1.0; private set
    @Volatile var muted: Boolean = false; private set
    @Volatile var lastError: String? = null; private set
    /** Called (from a reader thread) whenever the status above changed. */
    @Volatile var onChange: (() -> Unit)? = null

    /** True when the receiver spoke plain TCP (see [connect]). */
    @Volatile var plain = false; private set

    /**
     * TLS first, as a real receiver wants. A CastOS VM's receiver often has no device certificate (the firmware cannot load it
     * without the device's keys: "Failed to load client certificate module") and then accepts *unencrypted* connections - it
     * logged "Got too long message: len=369296129" (0x16030301, a TLS hello) for the first attempts - so a refused TLS attempt
     * is followed by a plain one.
     */
    fun connect(timeoutMs: Int = 8000) {
        val s: java.net.Socket = try { openTls(timeoutMs) } catch (e: IOException) {
            val p = openPlain(timeoutMs)      // (nothing listening: this throws, and only that is reported)
            log("TLS did not work (${e.message}), using plain TCP")
            plain = true
            p
        }
        start(s)
    }

    private fun openTls(timeoutMs: Int): java.net.Socket {
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        val ctx = SSLContext.getInstance("TLS").apply { init(null, trustAll, SecureRandom()) }
        val s = ctx.socketFactory.createSocket() as SSLSocket
        // TLS 1.2 as Cast senders speak it: the firmware's TLS stack is from 2015
        s.enabledProtocols = s.supportedProtocols.filter { it == "TLSv1.2" }.toTypedArray().ifEmpty { s.enabledProtocols }
        try {
            s.connect(InetSocketAddress(host, port), timeoutMs)
            s.soTimeout = timeoutMs
            s.startHandshake()
            s.soTimeout = 0
        } catch (e: IOException) { runCatching { s.close() }; throw e }
        return s
    }

    private fun openPlain(timeoutMs: Int): java.net.Socket {
        val s = java.net.Socket()
        try { s.connect(InetSocketAddress(host, port), timeoutMs); s.tcpNoDelay = true }
        catch (e: IOException) { runCatching { s.close() }; throw e }
        return s
    }

    private fun start(s: java.net.Socket) {
        socket = s
        out = DataOutputStream(s.outputStream.buffered())
        connected = true
        val input = DataInputStream(s.inputStream.buffered())
        Thread({ readLoop(input) }, "cast-reader").apply { isDaemon = true; start() }
        Thread({
            while (!closed && connected) {
                try { Thread.sleep(5000) } catch (_: InterruptedException) { return@Thread }
                runCatching { send(NS_HEARTBEAT, RECEIVER, mapOf("type" to "PING")) }
            }
        }, "cast-heartbeat").apply { isDaemon = true; start() }
        send(NS_CONNECTION, RECEIVER, mapOf("type" to "CONNECT"))
        log("connected to $host:$port${if (plain) " (plain)" else ""}")
    }

    private fun readLoop(input: DataInputStream) {
        try {
            while (!closed) {
                val n = input.readInt()
                if (n <= 0 || n > MAX_MESSAGE) throw IOException("bad frame length $n")
                val buf = ByteArray(n); input.readFully(buf)
                val m = decode(buf)
                val json = runCatching { MiniJson.parse(m.payload) as? Map<*, *> }.getOrNull() ?: continue
                @Suppress("UNCHECKED_CAST") handle(m, json as Map<String, Any?>)
            }
        } catch (e: Exception) {
            if (!closed) { lastError = e.message ?: e.javaClass.simpleName; log("receiver connection lost: $lastError") }
        } finally {
            connected = false
            pending.values.forEach { it.completeExceptionally(IOException("connection closed")) }
            pending.clear()
            onChange?.invoke()
        }
    }

    private fun handle(m: Message, j: Map<String, Any?>) {
        val type = j["type"] as? String
        when (m.ns) {
            NS_HEARTBEAT -> if (type == "PING") runCatching { send(NS_HEARTBEAT, RECEIVER, mapOf("type" to "PONG")) }
            NS_CONNECTION -> if (type == "CLOSE" && m.source == transportId) { clearApp(); onChange?.invoke() }
            NS_RECEIVER -> if (type == "RECEIVER_STATUS") {
                val st = j["status"] as? Map<*, *>
                val app = (st?.get("applications") as? List<*>)?.firstOrNull() as? Map<*, *>
                if (app == null) clearApp() else {
                    appId = app["appId"] as? String; appName = app["displayName"] as? String
                    sessionId = app["sessionId"] as? String; transportId = app["transportId"] as? String
                }
                (st?.get("volume") as? Map<*, *>)?.let { v ->
                    (v["level"] as? Double)?.let { volume = it }; (v["muted"] as? Boolean)?.let { muted = it }
                }
                onChange?.invoke()
            }
            NS_MEDIA -> if (type == "MEDIA_STATUS") {
                val s = (j["status"] as? List<*>)?.firstOrNull() as? Map<*, *>
                if (s != null) {
                    (s["mediaSessionId"] as? Double)?.let { mediaSessionId = it.toInt() }
                    playerState = s["playerState"] as? String; idleReason = s["idleReason"] as? String
                    (s["currentTime"] as? Double)?.let { position = it }
                    val media = s["media"] as? Map<*, *>
                    (media?.get("duration") as? Double)?.let { duration = it }
                    ((media?.get("metadata") as? Map<*, *>)?.get("title") as? String)?.let { title = it }
                }
                onChange?.invoke()
            } else if (type == "LOAD_FAILED" || type == "LOAD_CANCELLED" || type == "INVALID_REQUEST" || type == "INVALID_PLAYER_STATE") {
                lastError = type; playerState = "IDLE"; onChange?.invoke()
            }
        }
        (j["requestId"] as? Double)?.toInt()?.takeIf { it != 0 }?.let { pending.remove(it)?.complete(j) }
    }

    private fun clearApp() {
        appId = null; appName = null; sessionId = null; transportId = null; mediaSessionId = 0
        playerState = null; idleReason = null; title = null; position = 0.0; duration = 0.0
    }

    private fun send(ns: String, dest: String, payload: Map<String, Any?>) {
        val body = encode(SOURCE, dest, ns, MiniJson.write(payload))
        synchronized(writeLock) {
            val o = out ?: throw IOException("not connected")
            o.writeInt(body.size); o.write(body); o.flush()
        }
    }

    /** Sends [payload] with a request id and waits for the answer carrying the same id. */
    private fun request(ns: String, dest: String, payload: Map<String, Any?>, timeoutMs: Long = 15000): Map<String, Any?> {
        val id = requestIds.getAndIncrement()
        val f = CompletableFuture<Map<String, Any?>>()
        pending[id] = f
        try {
            send(ns, dest, payload + ("requestId" to id))
            return f.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            throw IOException("no answer from the receiver to ${payload["type"]} in ${timeoutMs / 1000} s")
        } catch (e: java.util.concurrent.ExecutionException) {
            throw IOException(e.cause?.message ?: "connection closed")
        } finally { pending.remove(id) }
    }

    /** Asks for the player's state again (the receiver only volunteers it when it changes, so the position needs asking). */
    fun refreshMedia() {
        val t = transportId ?: return
        if (mediaSessionId == 0) return
        request(NS_MEDIA, t, mapOf("type" to "GET_STATUS", "mediaSessionId" to mediaSessionId), 5000)
    }

    fun refreshStatus() { request(NS_RECEIVER, RECEIVER, mapOf("type" to "GET_STATUS"), 8000) }

    /** Launches [id] (the Default Media Receiver unless another one is wanted) and opens its transport. */
    fun launch(id: String = DEFAULT_MEDIA_RECEIVER, timeoutMs: Long = 60000) {
        refreshStatus()
        if (appId != id || transportId == null) {
            val r = request(NS_RECEIVER, RECEIVER, mapOf("type" to "LAUNCH", "appId" to id), timeoutMs)
            if (r["type"] == "LAUNCH_ERROR") {
                val why = r["reason"] as? String
                throw IOException("the receiver could not start $id: ${why ?: "unknown reason"}" +
                    if (why == "NOT_FOUND") " (it has no such app in its list: the list is fetched once the network is up, see the VM log lines 'cast: the receiver asked for')" else "")
            }
            val until = System.currentTimeMillis() + timeoutMs
            while (appId != id || transportId == null) {
                if (System.currentTimeMillis() > until) throw IOException("$id did not start in ${timeoutMs / 1000} s")
                Thread.sleep(500); refreshStatus()
            }
        }
        send(NS_CONNECTION, transportId!!, mapOf("type" to "CONNECT"))
        log("receiver app $appName ($appId) running, transport $transportId")
    }

    /** Casts [url]. The receiver loads it itself: it must reach the address from inside the VM. */
    fun load(url: String, mime: String, name: String? = null, timeoutMs: Long = 90000) {
        val transport = transportId ?: throw IOException("no receiver app running")
        lastError = null
        val media = mutableMapOf<String, Any?>("contentId" to url, "contentType" to mime, "streamType" to "BUFFERED")
        if (name != null) media["metadata"] = mapOf("metadataType" to 0, "title" to name)
        val r = request(NS_MEDIA, transport,
            mapOf("type" to "LOAD", "autoplay" to true, "currentTime" to 0, "media" to media), timeoutMs)
        val type = r["type"] as? String
        if (type != "MEDIA_STATUS") throw IOException("the receiver refused it: $type${(r["reason"] as? String)?.let { " ($it)" } ?: ""}")
    }

    private fun mediaCommand(type: String, extra: Map<String, Any?> = emptyMap()) {
        val transport = transportId ?: throw IOException("no receiver app running")
        if (mediaSessionId == 0) throw IOException("nothing is playing")
        request(NS_MEDIA, transport, mapOf("type" to type, "mediaSessionId" to mediaSessionId) + extra, 8000)
    }
    fun play() = mediaCommand("PLAY")
    fun pause() = mediaCommand("PAUSE")
    fun stopMedia() = mediaCommand("STOP")
    fun seek(seconds: Double) = mediaCommand("SEEK", mapOf("currentTime" to seconds))

    fun setVolume(level: Double) { request(NS_RECEIVER, RECEIVER, mapOf("type" to "SET_VOLUME", "volume" to mapOf("level" to level.coerceIn(0.0, 1.0))), 8000) }
    fun setMuted(mute: Boolean) { request(NS_RECEIVER, RECEIVER, mapOf("type" to "SET_VOLUME", "volume" to mapOf("muted" to mute)), 8000) }

    /** Ends the receiver app (the idle screen comes back). */
    fun stopApp() {
        val s = sessionId ?: return
        request(NS_RECEIVER, RECEIVER, mapOf("type" to "STOP", "sessionId" to s), 10000)
    }

    override fun close() {
        closed = true; connected = false
        runCatching { socket?.close() }
    }
}

/** The little JSON this needs (Cast payloads are small objects): parse to Map / List / String / Double / Boolean / null. */
internal object MiniJson {
    fun parse(s: String): Any? { val p = Parser(s); val v = p.value(); p.ws(); if (p.i != s.length) throw IllegalArgumentException("trailing text"); return v }

    private class Parser(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(): Any? {
            ws()
            if (i >= s.length) throw IllegalArgumentException("unexpected end")
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> string()
                't' -> { lit("true"); true }
                'f' -> { lit("false"); false }
                'n' -> { lit("null"); null }
                else -> if (c == '-' || c.isDigit()) number() else throw IllegalArgumentException("unexpected '$c' at $i")
            }
        }
        fun obj(): Map<String, Any?> {
            expect('{'); val m = LinkedHashMap<String, Any?>(); ws()
            if (s[i] == '}') { i++; return m }
            while (true) {
                ws(); val k = string(); ws(); expect(':'); m[k] = value(); ws()
                if (s[i] == ',') { i++; continue }
                expect('}'); return m
            }
        }
        fun arr(): List<Any?> {
            expect('['); val l = ArrayList<Any?>(); ws()
            if (s[i] == ']') { i++; return l }
            while (true) {
                l.add(value()); ws()
                if (s[i] == ',') { i++; continue }
                expect(']'); return l
            }
        }
        fun expect(c: Char) { if (i >= s.length || s[i] != c) throw IllegalArgumentException("expected '$c' at $i"); i++ }
        fun lit(w: String) { if (!s.startsWith(w, i)) throw IllegalArgumentException("bad literal at $i"); i += w.length }
        fun number(): Double { val st = i; while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++; return s.substring(st, i).toDouble() }
        fun string(): String {
            expect('"'); val b = StringBuilder()
            while (true) {
                val c = s[i++]
                when (c) {
                    '"' -> return b.toString()
                    '\\' -> when (val e = s[i++]) {
                        'n' -> b.append('\n'); 't' -> b.append('\t'); 'r' -> b.append('\r'); 'b' -> b.append('\b'); 'f' -> b.append('\u000c')
                        'u' -> { b.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                        else -> b.append(e)
                    }
                    else -> b.append(c)
                }
            }
        }
    }

    fun write(v: Any?): String = StringBuilder().also { put(it, v) }.toString()

    private fun put(b: StringBuilder, v: Any?) {
        when (v) {
            null -> b.append("null")
            is String -> { b.append('"'); for (c in v) when {
                c == '"' -> b.append("\\\""); c == '\\' -> b.append("\\\\"); c == '\n' -> b.append("\\n"); c == '\r' -> b.append("\\r")
                c == '\t' -> b.append("\\t"); c < ' ' -> b.append(String.format("\\u%04x", c.code)); else -> b.append(c) }; b.append('"') }
            is Boolean -> b.append(v)
            is Int, is Long -> b.append(v)
            is Number -> { val d = v.toDouble(); if (d == Math.floor(d) && Math.abs(d) < 1e15) b.append(d.toLong()) else b.append(d) }
            is Map<*, *> -> { b.append('{'); var first = true
                for ((k, x) in v) { if (!first) b.append(','); first = false; put(b, k.toString()); b.append(':'); put(b, x) }; b.append('}') }
            is List<*> -> { b.append('['); v.forEachIndexed { n, x -> if (n > 0) b.append(','); put(b, x) }; b.append(']') }
            else -> put(b, v.toString())
        }
    }
}
