/* Added for AEmulator Plus: HTTP/HTTPS proxy type for VMs. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.socks

import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.TrustManagerFactory

/** A minimal HTTP proxy for CONNECT, plain or TLS: records the request head, answers [status], then echoes. */
private class FakeHttpProxy(val tls: Boolean = false, val status: String = "200 Connection established", val early: String = "", val garbage: Boolean = false) : AutoCloseable {
    val server: ServerSocket = if (tls) {
        (ctx().serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) as SSLServerSocket)
    } else ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val port get() = server.localPort
    @Volatile var requestLine: String? = null
    @Volatile var headers: Map<String, String> = emptyMap()

    init {
        Thread {
            while (!server.isClosed) {
                val c = try { server.accept() } catch (e: Exception) { return@Thread }
                Thread { runCatching { serve(c) }; runCatching { c.close() } }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    private fun serve(c: Socket) {
        val i = c.getInputStream(); val o = c.getOutputStream()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) { val b = i.read(); if (b < 0) return; head.append(b.toChar()) }
        val lines = head.toString().trimEnd().split("\r\n")
        requestLine = lines[0]
        headers = lines.drop(1).associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        if (garbage) { o.write("SSH-2.0-nope\r\n\r\n".toByteArray()); o.flush(); return }
        o.write(("HTTP/1.1 $status\r\n\r\n$early").toByteArray()); o.flush()
        if (!status.startsWith("2")) return
        val buf = ByteArray(4096)
        while (true) { val r = i.read(buf); if (r < 0) return; o.write(buf, 0, r); o.flush() }
    }

    override fun close() { server.close() }

    companion object {
        // a test-only key pair and self-signed certificate for CN=localhost, SAN localhost + 127.0.0.1 (PKCS12, password "changeit")
        const val P12 =
        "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" +
        ""

        fun keystore(): KeyStore = KeyStore.getInstance("PKCS12").also { it.load(java.io.ByteArrayInputStream(java.util.Base64.getDecoder().decode(P12)), "changeit".toCharArray()) }
        fun ctx(): SSLContext {
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).also { it.init(keystore(), "changeit".toCharArray()) }
            return SSLContext.getInstance("TLS").also { it.init(kmf.keyManagers, null, null) }
        }
        fun trusting(): javax.net.ssl.SSLSocketFactory {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).also { it.init(keystore()) }
            return SSLContext.getInstance("TLS").also { it.init(null, tmf.trustManagers, null) }.socketFactory
        }
    }
}

class HttpProxyTest {
    private fun cfg(p: FakeHttpProxy, type: ProxyType = ProxyType.HTTP, user: String = "", pass: String = "") = ProxyConfig("127.0.0.1", p.port, user, pass, type)

    @Test fun connectsByNameAndCarriesData() {
        FakeHttpProxy().use { p ->
            HttpConnectClient.connect(cfg(p), "example.org", null, 443).use { s ->
                s.getOutputStream().write("hello".toByteArray())
                val b = ByteArray(5); DataInputStream(s.getInputStream()).readFully(b)
                assertEquals("hello", String(b))
            }
            assertEquals("CONNECT example.org:443 HTTP/1.1", p.requestLine)
            assertEquals("example.org:443", p.headers["host"])
            assertNull(p.headers["proxy-authorization"])
        }
    }

    @Test fun anAddressIsSentAsHostAndPortAndAnIpv6OneInBrackets() {
        FakeHttpProxy().use { p ->
            HttpConnectClient.connect(cfg(p), null, InetAddress.getByName("93.184.216.34"), 8080).close()
            Thread.sleep(100)
            assertEquals("CONNECT 93.184.216.34:8080 HTTP/1.1", p.requestLine)
        }
        FakeHttpProxy().use { p ->
            HttpConnectClient.connect(cfg(p), null, InetAddress.getByName("2001:db8::1"), 80).close()
            Thread.sleep(100)
            assertEquals("CONNECT [2001:db8:0:0:0:0:0:1]:80 HTTP/1.1", p.requestLine)
        }
    }

    @Test fun sendsBasicProxyAuthentication() {
        FakeHttpProxy().use { p ->
            HttpConnectClient.connect(cfg(p, user = "u", pass = "p:w"), "a.example", null, 80).close()
            assertEquals("Basic " + java.util.Base64.getEncoder().encodeToString("u:p:w".toByteArray()), p.headers["proxy-authorization"])
        }
    }

    @Test fun refusalsCarryTheStatusCodeAndAReadableReason() {
        FakeHttpProxy(status = "407 Proxy Authentication Required").use { p ->
            val e = runCatching { HttpConnectClient.connect(cfg(p), "a.example", null, 80) }.exceptionOrNull() as ProxyException
            assertEquals(407, e.reply); assertTrue(e.message!!.contains("user name and password"))
            val e2 = runCatching { HttpConnectClient.connect(cfg(p, user = "u", pass = "x"), "a.example", null, 80) }.exceptionOrNull() as ProxyException
            assertTrue(e2.message!!.contains("refused"))
        }
        FakeHttpProxy(status = "403 Forbidden").use { p ->
            val e = runCatching { HttpConnectClient.connect(cfg(p), "a.example", null, 80) }.exceptionOrNull() as ProxyException
            assertEquals(403, e.reply)
        }
        FakeHttpProxy(status = "502 Bad Gateway").use { p ->
            assertEquals(502, (runCatching { HttpConnectClient.connect(cfg(p), "a.example", null, 80) }.exceptionOrNull() as ProxyException).reply)
        }
    }

    @Test fun somethingThatIsNotAnHttpProxyIsReportedAsSuch() {
        FakeHttpProxy(garbage = true).use { p ->
            val e = runCatching { HttpConnectClient.connect(cfg(p), "a.example", null, 80) }.exceptionOrNull() as ProxyException
            assertTrue(e.message!!, e.message!!.contains("not an HTTP proxy"))
        }
    }

    @Test fun bytesAfterTheAnswerHeadBelongToTheDestinationAndStayUnread() {
        FakeHttpProxy(early = "EARLY").use { p ->
            HttpConnectClient.connect(cfg(p), "a.example", null, 80).use { s ->
                val b = ByteArray(5); DataInputStream(s.getInputStream()).readFully(b)
                assertEquals("EARLY", String(b))
            }
        }
    }

    @Test fun anHttpsProxyIsReachedOverTlsAndItsCertificateIsChecked() {
        FakeHttpProxy(tls = true).use { p ->
            HttpConnectClient.connect(cfg(p, ProxyType.HTTPS), "secure.example", null, 443, FakeHttpProxy.trusting()).use { s ->
                s.getOutputStream().write("x".toByteArray())
                assertEquals('x'.code, s.getInputStream().read())
            }
            assertEquals("CONNECT secure.example:443 HTTP/1.1", p.requestLine)
        }
        // with the system's trust a self-signed proxy certificate is refused (and nothing is sent to it)
        FakeHttpProxy(tls = true).use { p ->
            val e = runCatching { HttpConnectClient.connect(cfg(p, ProxyType.HTTPS), "secure.example", null, 443) }.exceptionOrNull()
            assertTrue(e is javax.net.ssl.SSLException)
            assertNull(p.requestLine)
        }
        // a name that is not in the certificate is refused too
        FakeHttpProxy(tls = true).use { p ->
            val c = ProxyConfig("localhost", p.port, type = ProxyType.HTTPS)
            HttpConnectClient.connect(c, "secure.example", null, 443, FakeHttpProxy.trusting()).close()          // localhost is in it
            val wrong = ProxyConfig("127.0.0.2", p.port, type = ProxyType.HTTPS)
            assertTrue(runCatching { HttpConnectClient.connect(wrong, "secure.example", null, 443, FakeHttpProxy.trusting()) }.isFailure)
        }
    }

    @Test fun theDispatcherPicksTheClientByType() {
        FakeHttpProxy().use { p ->
            ProxyClient.connect(cfg(p, ProxyType.HTTP), "d.example", null, 80).close()
            assertEquals("CONNECT d.example:80 HTTP/1.1", p.requestLine)
        }
        assertEquals(ProxyType.SOCKS5, ProxyType.of(null)); assertEquals(ProxyType.SOCKS5, ProxyType.of("nonsense"))
        assertEquals(ProxyType.HTTPS, ProxyType.of("https")); assertEquals(ProxyType.HTTP, ProxyType.of("http"))
        assertEquals(listOf(1080, 8080, 443), ProxyType.entries.map { it.defaultPort })
    }

    @Test fun aGuestConnectionThroughTheGatewayReachesAnHttpProxyByName() {
        FakeHttpProxy().use { p ->
            val g = NetGateway(cfg(p))
            val ports = g.start()
            try {
                val q = DnsWire.buildQuery("site.example", 1, 7)
                val fake = DnsWire.parseA(g.reply(q)!!)!!.single()
                Socket("127.0.0.1", ports.header).use { s ->
                    s.soTimeout = 5000
                    s.getOutputStream().write(NetGateway.header(fake, 443) + "ping".toByteArray())
                    val b = ByteArray(4); DataInputStream(s.getInputStream()).readFully(b)
                    assertEquals("ping", String(b))
                }
                assertEquals("CONNECT site.example:443 HTTP/1.1", p.requestLine)
                assertTrue(g.describe().contains("HTTP proxy"))
            } finally { g.stop() }
        }
    }
}
