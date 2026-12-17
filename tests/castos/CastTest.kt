/* Added for AEmulator Plus (2026-12-15): protocol and file-server test for the Cast menu (JVM only, no Android).
 *
 *   keytool -genkeypair -alias r -keyalg RSA -keysize 2048 -dname CN=fake-chromecast -validity 30 -storetype PKCS12 -keystore ks.p12 -storepass changeit
 *   kotlinc app/src/main/java/app/aemu/core/CastSender.kt app/src/main/java/app/aemu/core/LocalMediaServer.kt tests/castos/CastTest.kt -d out
 *   java -cp out:kotlin-stdlib.jar app.aemu.core.CastTestKt      (run where ks.p12 is)
 *
 * A fake TLS receiver and a fake plain receiver stand in for the VM; the media server is checked for ranges, HEAD, CORS, 404 and 416. */
package app.aemu.core

import java.io.*
import java.net.*
import java.security.KeyStore
import javax.net.ssl.*

fun check(c: Boolean, what: String) { if (!c) { System.err.println("FAIL: $what"); System.exit(1) } else println("ok: $what") }

fun main() {
    // ---- a fake receiver ----
    val ks = KeyStore.getInstance("PKCS12").apply { load(FileInputStream("ks.p12"), "changeit".toCharArray()) }
    val kmf = KeyManagerFactory.getInstance("SunX509").apply { init(ks, "changeit".toCharArray()) }
    val ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
    val server = ctx.serverSocketFactory.createServerSocket(0, 5, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
    val seen = java.util.Collections.synchronizedList(ArrayList<String>())
    Thread {
        val c = server.accept() as SSLSocket
        val inp = DataInputStream(c.inputStream.buffered()); val out = DataOutputStream(c.outputStream.buffered())
        var app: String? = null; var media = 0
        fun reply(src: String, dst: String, ns: String, m: Map<String, Any?>) {
            val b = CastSender.encode(src, dst, ns, MiniJson.write(m)); synchronized(out) { out.writeInt(b.size); out.write(b); out.flush() }
        }
        fun rstatus(id: Any?) = reply("receiver-0", "sender-aemu", CastSender.NS_RECEIVER, mapOf("type" to "RECEIVER_STATUS", "requestId" to id,
            "status" to mapOf("applications" to (if (app == null) emptyList<Any>() else listOf(mapOf("appId" to app, "displayName" to "Default Media Receiver", "sessionId" to "sess-1", "transportId" to "web-5"))),
                "volume" to mapOf("level" to 1.0, "muted" to false))))
        fun mstatus(id: Any?, state: String, t: Double = 0.0) = reply("web-5", "sender-aemu", CastSender.NS_MEDIA, mapOf("type" to "MEDIA_STATUS", "requestId" to id,
            "status" to listOf(mapOf("mediaSessionId" to media, "playerState" to state, "currentTime" to t, "media" to mapOf("duration" to 123.5, "metadata" to mapOf("title" to "Clip \"one\" é"))))))
        try { while (true) {
            val n = inp.readInt(); val b = ByteArray(n); inp.readFully(b)
            val m = CastSender.decode(b); val j = MiniJson.parse(m.payload) as Map<*, *>; val type = j["type"] as String; val id = j["requestId"]
            seen.add("${m.ns.substringAfterLast('.')}/${m.dest}:$type")
            when (m.ns) {
                CastSender.NS_HEARTBEAT -> if (type == "PING") reply("receiver-0", "sender-aemu", m.ns, mapOf("type" to "PONG"))
                CastSender.NS_RECEIVER -> when (type) {
                    "GET_STATUS" -> rstatus(id)
                    "LAUNCH" -> { app = j["appId"] as String; rstatus(id) }
                    "SET_VOLUME" -> rstatus(id)
                    "STOP" -> { app = null; rstatus(id) }
                }
                CastSender.NS_MEDIA -> when (type) {
                    "LOAD" -> { media = 7; mstatus(id, "PLAYING"); seen.add("loadurl=" + ((j["media"] as Map<*, *>)["contentId"])) }
                    "PAUSE" -> { check(((j["mediaSessionId"] as Double).toInt()) == 7, "mediaSessionId carried"); mstatus(id, "PAUSED", 5.0) }
                    "PLAY" -> mstatus(id, "PLAYING", 5.0)
                    "SEEK" -> mstatus(id, "PLAYING", j["currentTime"] as Double)
                    "STOP" -> mstatus(id, "IDLE")
                }
            }
        } } catch (_: Exception) {}
    }.apply { isDaemon = true; start() }

    // ---- the sender against it ----
    val s = CastSender("127.0.0.1", server.localPort) { println("  log: $it") }
    s.connect()
    check(s.connected, "connected over TLS")
    s.launch()
    check(s.appId == "CC1AD845" && s.transportId == "web-5" && s.appName == "Default Media Receiver", "app launched, transport known")
    s.load("http://127.0.0.1:1234/m/1/clip.mp4", "video/mp4", "Clip \"one\" é")
    check(s.playerState == "PLAYING" && s.mediaSessionId == 7 && s.duration == 123.5 && s.title == "Clip \"one\" é", "load answered, status parsed (title with quote and accent)")
    s.pause(); check(s.playerState == "PAUSED" && s.position == 5.0, "pause")
    s.play(); check(s.playerState == "PLAYING", "play")
    s.seek(42.5); check(s.position == 42.5, "seek")
    s.setVolume(0.25); s.setMuted(false)
    s.stopMedia(); check(s.playerState == "IDLE", "stop media")
    s.stopApp(); Thread.sleep(200); check(s.appId == null && s.transportId == null, "app stopped, state cleared")
    Thread.sleep(100)
    println("receiver saw: $seen")
    check(seen.contains("connection/receiver-0:CONNECT") && seen.contains("connection/web-5:CONNECT"), "CONNECT to receiver and to the app transport")
    check(seen.contains("loadurl=http://127.0.0.1:1234/m/1/clip.mp4"), "url delivered intact")
    s.close()

    // ---- a receiver without TLS (what the CastOS VM's receiver does without its device certificate) ----
    val plainServer = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    Thread {
        for (round in 0 until 2) {
            val c = plainServer.accept()
            if (round == 0) { c.getInputStream().read(ByteArray(300)); c.close(); continue }   // (the TLS attempt: it reads the hello and hangs up)
            val inp = DataInputStream(c.getInputStream()); val out = DataOutputStream(c.getOutputStream())
            try { while (true) {
                val n = inp.readInt(); val b = ByteArray(n); inp.readFully(b); val m = CastSender.decode(b)
                val j = MiniJson.parse(m.payload) as Map<*, *>
                if (j["type"] == "GET_STATUS") { val r = CastSender.encode("receiver-0", "sender-aemu", m.ns, MiniJson.write(mapOf("type" to "RECEIVER_STATUS", "requestId" to j["requestId"], "status" to mapOf("volume" to mapOf("level" to 0.5, "muted" to false))))); out.writeInt(r.size); out.write(r); out.flush() }
            } } catch (_: Exception) {}
        }
    }.apply { isDaemon = true; start() }
    val p = CastSender("127.0.0.1", plainServer.localPort) { println("  log: $it") }
    p.connect(); p.refreshStatus()
    check(p.plain && p.connected && p.volume == 0.5, "TLS refused -> plain TCP fallback, status read")
    p.close(); plainServer.close()

    // ---- wire bytes, for an independent decoder ----
    File("frame.hex").writeText(CastSender.encode("sender-aemu", "receiver-0", CastSender.NS_CONNECTION, "{\"type\":\"CONNECT\"}").joinToString("") { "%02x".format(it) })

    // ---- the media server ----
    val data = ByteArray(1000) { (it % 251).toByte() }
    val ms = LocalMediaServer()
    val url = ms.add(object : LocalMediaServer.Source {
        override val name = "a b.mp4"; override val mime = "video/mp4"; override val length = data.size.toLong()
        override fun open(offset: Long): InputStream = ByteArrayInputStream(data, offset.toInt(), data.size - offset.toInt())
    })
    check(url.endsWith("/a%20b.mp4"), "url encoded: $url")
    fun get(u: String, m: String = "GET", range: String? = null): Triple<Int, ByteArray, Map<String, List<String>>> {
        val c = URL(u).openConnection() as HttpURLConnection; c.requestMethod = m; range?.let { c.setRequestProperty("Range", it) }
        val code = c.responseCode; val body = (if (code < 400) c.inputStream else c.errorStream)?.readBytes() ?: ByteArray(0); return Triple(code, body, c.headerFields)
    }
    var r = get(url); check(r.first == 200 && r.second.contentEquals(data), "full GET")
    check(r.third["Content-Type"]?.first() == "video/mp4" && r.third["Access-Control-Allow-Origin"]?.first() == "*", "content type and CORS")
    r = get(url, range = "bytes=100-199"); check(r.first == 206 && r.second.contentEquals(data.copyOfRange(100, 200)) && r.third["Content-Range"]?.first() == "bytes 100-199/1000", "range 100-199")
    r = get(url, range = "bytes=990-"); check(r.first == 206 && r.second.contentEquals(data.copyOfRange(990, 1000)), "open-ended range")
    r = get(url, range = "bytes=-10"); check(r.first == 206 && r.second.contentEquals(data.copyOfRange(990, 1000)), "suffix range")
    r = get(url, "HEAD"); check(r.first == 200 && r.second.isEmpty() && r.third["Content-Length"]?.first() == "1000", "HEAD")
    r = get(url, range = "bytes=5000-"); check(r.first == 416, "unsatisfiable range -> 416")
    r = get(url.replace("/m/1/", "/m/9/")); check(r.first == 404, "unknown id -> 404")
    ms.close()
    println("ALL OK")
}
