/* Added for AEmulator Plus: SOCKS5 proxy for VMs. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.socks

import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/** A minimal SOCKS5 server: records what it was asked, answers with [replyCode], then echoes. */
private class FakeProxy(val requireAuth: Boolean = false, val user: String = "u", val pass: String = "p", val replyCode: Int = 0) : AutoCloseable {
    val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val port get() = server.localPort
    @Volatile var atyp = -1
    @Volatile var host: String? = null
    @Volatile var addr: ByteArray? = null
    @Volatile var destPort = -1
    @Volatile var authSeen: String? = null
    @Volatile var offered: List<Int> = emptyList()

    init {
        Thread {
            while (!server.isClosed) {
                val c = try { server.accept() } catch (e: Exception) { return@Thread }
                Thread { runCatching { serve(c) }; runCatching { c.close() } }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    private fun serve(c: Socket) {
        val i = DataInputStream(c.getInputStream()); val o = c.getOutputStream()
        assertEquals(5, i.readUnsignedByte())
        val n = i.readUnsignedByte()
        offered = List(n) { i.readUnsignedByte() }
        if (requireAuth) {
            if (2 !in offered) { o.write(byteArrayOf(5, 0xff.toByte())); return }
            o.write(byteArrayOf(5, 2))
            i.readUnsignedByte()
            val u = ByteArray(i.readUnsignedByte()).also { i.readFully(it) }
            val p = ByteArray(i.readUnsignedByte()).also { i.readFully(it) }
            authSeen = String(u) + ":" + String(p)
            val ok = String(u) == user && String(p) == pass
            o.write(byteArrayOf(1, if (ok) 0 else 1)); if (!ok) return
        } else o.write(byteArrayOf(5, 0))
        i.readUnsignedByte(); i.readUnsignedByte(); i.readUnsignedByte()
        atyp = i.readUnsignedByte()
        when (atyp) {
            1 -> addr = ByteArray(4).also { i.readFully(it) }
            4 -> addr = ByteArray(16).also { i.readFully(it) }
            3 -> host = String(ByteArray(i.readUnsignedByte()).also { i.readFully(it) })
        }
        destPort = (i.readUnsignedByte() shl 8) or i.readUnsignedByte()
        o.write(byteArrayOf(5, replyCode.toByte(), 0, 1, 0, 0, 0, 0, 0, 0)); o.flush()
        if (replyCode != 0) return
        val buf = ByteArray(4096)
        while (true) { val r = i.read(buf); if (r < 0) return; o.write(buf, 0, r); o.flush() }
    }

    override fun close() { server.close() }
}

class Socks5Test {
    private fun cfg(p: FakeProxy, user: String = "", pass: String = "") = ProxyConfig("127.0.0.1", p.port, user, pass)

    @Test fun sendsAHostNameAsADomainAndCarriesData() {
        FakeProxy().use { p ->
            Socks5Client.connect(cfg(p), "example.org", null, 443).use { s ->
                s.getOutputStream().write("hello".toByteArray())
                val b = ByteArray(5); DataInputStream(s.getInputStream()).readFully(b)
                assertEquals("hello", String(b))
            }
            assertEquals(3, p.atyp); assertEquals("example.org", p.host); assertEquals(443, p.destPort)
            assertEquals(listOf(0), p.offered)
        }
    }

    @Test fun sendsAnIpv4AddressAsAnAddress() {
        FakeProxy().use { p ->
            Socks5Client.connect(cfg(p), null, InetAddress.getByName("93.184.216.34"), 8080).close()
            Thread.sleep(100)
            assertEquals(1, p.atyp); assertArrayEquals(byteArrayOf(93, 184.toByte(), 216.toByte(), 34), p.addr); assertEquals(8080, p.destPort)
        }
    }

    @Test fun sendsAnIpv6AddressAsAnAddress() {
        FakeProxy().use { p ->
            Socks5Client.connect(cfg(p), null, InetAddress.getByName("2001:db8::1"), 80).close()
            Thread.sleep(100)
            assertEquals(4, p.atyp); assertEquals(16, p.addr!!.size)
        }
    }

    @Test fun logsInWithUserAndPassword() {
        FakeProxy(requireAuth = true).use { p ->
            Socks5Client.connect(cfg(p, "u", "p"), "a.example", null, 80).close()
            assertEquals("u:p", p.authSeen)
            assertEquals(listOf(0, 2), p.offered)
        }
    }

    @Test fun wrongPasswordIsReportedAsSuch() {
        FakeProxy(requireAuth = true).use { p ->
            val e = runCatching { Socks5Client.connect(cfg(p, "u", "nope"), "a.example", null, 80) }.exceptionOrNull()
            assertTrue(e is SocksException)
            assertTrue(e!!.message!!.contains("password"))
        }
    }

    @Test fun aProxyThatWantsALoginWhenNoneIsSet() {
        FakeProxy(requireAuth = true).use { p ->
            val e = runCatching { Socks5Client.connect(cfg(p), "a.example", null, 80) }.exceptionOrNull()
            assertTrue(e is SocksException)
        }
    }

    @Test fun aRefusedConnectionCarriesTheReplyCode() {
        FakeProxy(replyCode = 5).use { p ->
            val e = runCatching { Socks5Client.connect(cfg(p), "a.example", null, 80) }.exceptionOrNull() as SocksException
            assertEquals(5, e.reply)
            assertEquals("connection refused", e.message)
        }
    }

    @Test fun configValidity() {
        assertTrue(ProxyConfig("h", 1080).valid)
        assertFalse(ProxyConfig("", 1080).valid)
        assertFalse(ProxyConfig("h", 0).valid)
        assertFalse(ProxyConfig("h", 70000).valid)
        assertTrue(ProxyConfig("h", 1, "u").hasAuth)
        assertFalse(ProxyConfig("h", 1).hasAuth)
    }

    // ---------------------------------------------------------------------------------------------- the gateway

    private fun query(name: String, qtype: Int): ByteArray {
        val o = java.io.ByteArrayOutputStream()
        o.write(byteArrayOf(0x12, 0x34, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        for (l in name.split('.')) { o.write(l.length); o.write(l.toByteArray()) }
        o.write(0); o.write(0); o.write(qtype); o.write(0); o.write(1)
        return o.toByteArray()
    }

    @Test fun anAQueryGetsAStandInAddressThatMapsBackToTheName() {
        val g = NetGateway(ProxyConfig("127.0.0.1", 1))
        val r = g.reply(query("Example.ORG", 1))!!
        assertEquals(0x12, r[0].toInt()); assertEquals(0x34, r[1].toInt())
        assertEquals(1, r[7].toInt())                                    // one answer
        val ip = r.copyOfRange(r.size - 4, r.size)
        assertEquals(198, ip[0].toInt() and 0xff); assertTrue((ip[1].toInt() and 0xfe) == 18)
        assertEquals("example.org", g.nameOf(ip))
        // the same name keeps its address, another name gets another one
        val again = g.reply(query("example.org", 1))!!
        assertArrayEquals(ip, again.copyOfRange(again.size - 4, again.size))
        val other = g.reply(query("other.test", 1))!!
        assertFalse(ip.contentEquals(other.copyOfRange(other.size - 4, other.size)))
    }

    @Test fun anAaaaQueryGetsNoAnswerAndNoStandIn() {
        val g = NetGateway(ProxyConfig("127.0.0.1", 1))
        val r = g.reply(query("example.org", 28))!!
        assertEquals(0, r[7].toInt())
        assertEquals(0, r[3].toInt() and 0x0f)                           // NOERROR
        assertNull(g.nameOf(byteArrayOf(198.toByte(), 18, 0, 1)))
    }

    @Test fun addressesOutsideThePoolAreNotNames() {
        val g = NetGateway(ProxyConfig("127.0.0.1", 1))
        assertNull(g.nameOf(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
        assertNull(g.nameOf(byteArrayOf(198.toByte(), 20, 0, 1)))
    }

    @Test fun garbageIsIgnored() {
        val g = NetGateway(ProxyConfig("127.0.0.1", 1))
        assertNull(g.reply(ByteArray(5)))
        assertNull(g.reply(query("example.org", 1).also { it[2] = 0x81.toByte() }))       // already a response
    }

    private fun header(ip: ByteArray, port: Int): ByteArray {
        val h = ByteArray(28)
        h[0] = 'A'.code.toByte(); h[1] = 'E'.code.toByte(); h[2] = 'H'.code.toByte(); h[3] = 'D'.code.toByte(); h[4] = 1; h[5] = 4
        h[6] = (port shr 8).toByte(); h[7] = port.toByte(); ip.copyInto(h, 8)
        return h
    }

    @Test fun aGuestConnectionToAStandInReachesTheProxyByName() {
        FakeProxy().use { p ->
            val g = NetGateway(cfg(p))
            val ports = g.start()
            try {
                val dns = g.reply(query("site.example", 1))!!
                val fake = dns.copyOfRange(dns.size - 4, dns.size)
                Socket("127.0.0.1", ports.header).use { s ->
                    s.soTimeout = 5000
                    s.getOutputStream().write(header(fake, 443) + "ping".toByteArray())
                    val b = ByteArray(4); DataInputStream(s.getInputStream()).readFully(b)
                    assertEquals("ping", String(b))
                }
                assertEquals(3, p.atyp); assertEquals("site.example", p.host); assertEquals(443, p.destPort)
            } finally { g.stop() }
        }
    }

    @Test fun aGuestConnectionToARealAddressReachesTheProxyByAddress() {
        FakeProxy().use { p ->
            val g = NetGateway(cfg(p))
            val ports = g.start()
            try {
                Socket("127.0.0.1", ports.header).use { s ->
                    s.soTimeout = 5000
                    s.getOutputStream().write(header(byteArrayOf(8, 8, 8, 8), 53) + "x".toByteArray())
                    assertEquals('x'.code, s.getInputStream().read())
                }
                assertEquals(1, p.atyp); assertArrayEquals(byteArrayOf(8, 8, 8, 8), p.addr); assertEquals(53, p.destPort)
            } finally { g.stop() }
        }
    }

    @Test fun aProxyThatRefusesClosesTheGuestConnection() {
        FakeProxy(replyCode = 5).use { p ->
            val g = NetGateway(cfg(p))
            val ports = g.start()
            try {
                Socket("127.0.0.1", ports.header).use { s ->
                    s.soTimeout = 5000
                    s.getOutputStream().write(header(byteArrayOf(8, 8, 8, 8), 53))
                    assertEquals(-1, runCatching { s.getInputStream().read() }.getOrDefault(-1))
                }
            } finally { g.stop() }
        }
    }

    // ---------------------------------------------------------------------------------------------- with the VPN hub and the debugger

    /** a stand-in for native/tund: a TCP door that expects the 28 byte header and then echoes, and a datagram door that answers DNS and echoes AEHU datagrams */
    private class FakeHub(val dir: java.io.File) : AutoCloseable {
        val tcp = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val udp = java.net.DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val flag = java.io.File(dir, "flag"); val ports = java.io.File(dir, "ports")
        @Volatile var header: ByteArray? = null
        @Volatile var queried: String? = null
        init {
            ports.writeText("${tcp.localPort} ${udp.localPort}")
            Thread {
                while (!tcp.isClosed) {
                    val c = try { tcp.accept() } catch (e: Exception) { return@Thread }
                    Thread { runCatching {
                        val i = DataInputStream(c.getInputStream()); val o = c.getOutputStream()
                        header = ByteArray(28).also { i.readFully(it) }
                        val buf = ByteArray(4096)
                        while (true) { val r = i.read(buf); if (r < 0) break; o.write(buf, 0, r); o.flush() }
                    }; runCatching { c.close() } }.apply { isDaemon = true }.start()
                }
            }.apply { isDaemon = true }.start()
            Thread {
                val buf = ByteArray(2048)
                while (!udp.isClosed) {
                    val p = DatagramPacket(buf, buf.size)
                    try { udp.receive(p) } catch (e: Exception) { return@Thread }
                    val d = buf.copyOf(p.length)
                    val reply: ByteArray = if (d[0] == 'A'.code.toByte() && d[1] == 'E'.code.toByte() && d[2] == 'H'.code.toByte() && d[3] == 'U'.code.toByte()) d
                    else {
                        val qn = DnsWire.parseQuestion(d)!!
                        queried = qn.name
                        DnsWire.reply(d, qn, 0, listOf(InetAddress.getByName("203.0.113.7") as java.net.Inet4Address))
                    }
                    udp.send(DatagramPacket(reply, reply.size, p.socketAddress))
                }
            }.apply { isDaemon = true }.start()
        }
        fun up() { flag.writeText("") }
        fun down() { flag.delete() }
        val link get() = TunnelLink(flag, ports)
        override fun close() { tcp.close(); udp.close() }
    }

    private fun tmp(): java.io.File = java.nio.file.Files.createTempDirectory("gwtest").toFile()

    @Test fun dnsWireRoundTrip() {
        val q = DnsWire.buildQuery("a.b.example", 1, 0x4242)
        val qn = DnsWire.parseQuestion(q)!!
        assertEquals("a.b.example", qn.name); assertEquals(1, qn.qtype); assertEquals(0x4242, qn.id)
        val r = DnsWire.reply(q, qn, 0, listOf(InetAddress.getByName("1.2.3.4") as java.net.Inet4Address, InetAddress.getByName("5.6.7.8") as java.net.Inet4Address))
        assertEquals(listOf("1.2.3.4", "5.6.7.8"), DnsWire.parseA(r)!!.map { it.hostAddress })
        assertNull(DnsWire.parseA(DnsWire.reply(q, qn, 3, emptyList())))              // NXDOMAIN
        assertNull(DnsWire.parseA(ByteArray(4)))
    }

    @Test fun whileATunnelIsUpAConnectionGoesIntoTheHubAndNotToTheProxy() {
        FakeHub(tmp()).use { hub ->
            FakeProxy().use { p ->
                val g = NetGateway(cfg(p), hub.link)
                val ports = g.start()
                try {
                    hub.up()
                    Socket("127.0.0.1", ports.header).use { s ->
                        s.soTimeout = 5000
                        s.getOutputStream().write(header(byteArrayOf(8, 8, 8, 8), 53) + "x".toByteArray())
                        assertEquals('x'.code, s.getInputStream().read())
                    }
                    val h = hub.header!!
                    assertEquals("AEHD", String(h, 0, 4)); assertEquals(4, h[5].toInt()); assertEquals(53, ((h[6].toInt() and 0xff) shl 8) or (h[7].toInt() and 0xff))
                    assertArrayEquals(byteArrayOf(8, 8, 8, 8), h.copyOfRange(8, 12))
                    assertEquals(-1, p.atyp)                                       // the proxy was not asked
                    // the tunnel goes down: the proxy again
                    hub.down()
                    Socket("127.0.0.1", ports.header).use { s ->
                        s.soTimeout = 5000
                        s.getOutputStream().write(header(byteArrayOf(8, 8, 4, 4), 53) + "y".toByteArray())
                        assertEquals('y'.code, s.getInputStream().read())
                    }
                    assertEquals(1, p.atyp)
                } finally { g.stop() }
            }
        }
    }

    @Test fun aNameIsResolvedThroughTheTunnelWhileItIsUp() {
        FakeHub(tmp()).use { hub ->
            val g = NetGateway(null, hub.link)
            hub.up()
            val a = g.resolve("Site.Example")
            assertEquals(listOf("203.0.113.7"), a.map { it.hostAddress })
            assertEquals("site.example", hub.queried)
            val r = g.reply(query("site.example", 1))!!
            assertArrayEquals(byteArrayOf(203.toByte(), 0, 113, 7), r.copyOfRange(r.size - 4, r.size))
        }
    }

    @Test fun aStandInHandedOutBeforeTheTunnelCameUpIsResolvedThroughTheTunnelAfterwards() {
        FakeHub(tmp()).use { hub ->
            FakeProxy().use { p ->
                val g = NetGateway(cfg(p), hub.link)
                val ports = g.start()
                try {
                    val dns = g.reply(query("late.example", 1))!!
                    val fake = dns.copyOfRange(dns.size - 4, dns.size)
                    assertEquals(198, fake[0].toInt() and 0xff)
                    hub.up()
                    Socket("127.0.0.1", ports.header).use { s ->
                        s.soTimeout = 5000
                        s.getOutputStream().write(header(fake, 443) + "z".toByteArray())
                        assertEquals('z'.code, s.getInputStream().read())
                    }
                    assertArrayEquals(byteArrayOf(203.toByte(), 0, 113, 7), hub.header!!.copyOfRange(8, 12))
                    assertEquals("late.example", hub.queried)
                } finally { g.stop() }
            }
        }
    }

    @Test fun hubDatagramsAndOtherQueryTypesAreRelayedWhileATunnelIsUp() {
        FakeHub(tmp()).use { hub ->
            val g = NetGateway(null, hub.link)
            val ports = g.start()
            try {
                hub.up()
                java.net.DatagramSocket().use { c ->
                    c.soTimeout = 5000
                    val d = ByteArray(32); d[0] = 'A'.code.toByte(); d[1] = 'E'.code.toByte(); d[2] = 'H'.code.toByte(); d[3] = 'U'.code.toByte(); d[28] = 9
                    c.send(DatagramPacket(d, d.size, InetAddress.getByName("127.0.0.1"), ports.dns))
                    val rp = DatagramPacket(ByteArray(2048), 2048); c.receive(rp)
                    assertEquals(32, rp.length); assertEquals(9, rp.data[28].toInt())
                    // an AAAA query goes to the hub too (its answer here is the fake's A record, relayed untouched)
                    val q = query("v6.example", 28)
                    c.send(DatagramPacket(q, q.size, InetAddress.getByName("127.0.0.1"), ports.dns))
                    c.receive(rp)
                    assertEquals("v6.example", hub.queried)
                }
                // tunnel down: a datagram for the hub is dropped, an AAAA query gets the empty answer
                hub.down()
                java.net.DatagramSocket().use { c ->
                    c.soTimeout = 1500
                    val q = query("v6.example", 28)
                    c.send(DatagramPacket(q, q.size, InetAddress.getByName("127.0.0.1"), ports.dns))
                    val rp = DatagramPacket(ByteArray(2048), 2048); c.receive(rp)
                    assertEquals(0, rp.data[7].toInt())
                }
            } finally { g.stop() }
        }
    }

    @Test fun theDebuggerGetsTheConnectionAndTheNames() {
        FakeProxy().use { p ->
            val g = NetGateway(cfg(p))
            var served: Pair<String, Int>? = null
            g.tap = object : Tap {
                override fun serve(c: Socket, ip: InetAddress, port: Int) {
                    served = (g.nameOf(ip) ?: ip.hostAddress!!) to port
                    c.getOutputStream().write("tapped".toByteArray())
                }
                override fun answer(name: String): List<InetAddress>? = if (name == "gone.example") null else listOf(InetAddress.getByName("192.0.2.9"))
            }
            val ports = g.start()
            try {
                val ok = g.reply(query("any.example", 1))!!
                assertArrayEquals(byteArrayOf(192.toByte(), 0, 2, 9), ok.copyOfRange(ok.size - 4, ok.size))      // the tap decided, not the proxy's stand-in
                assertEquals(3, g.reply(query("gone.example", 1))!![3].toInt() and 0x0f)                           // NXDOMAIN from the tap
                Socket("127.0.0.1", ports.header).use { s ->
                    s.soTimeout = 5000
                    s.getOutputStream().write(header(byteArrayOf(192.toByte(), 0, 2, 9), 80))
                    val b = ByteArray(6); DataInputStream(s.getInputStream()).readFully(b)
                    assertEquals("tapped", String(b))
                }
                assertEquals("192.0.2.9" to 80, served)
                assertEquals(-1, p.atyp)                                          // the tap dials by itself
            } finally { g.stop() }
        }
    }

    @Test fun theTapDialsThroughTheGatewayIntoTheProxyByName() {
        FakeProxy().use { p ->
            val g = NetGateway(cfg(p))
            val dns = g.reply(query("via.example", 1))!!
            val fake = InetAddress.getByAddress(dns.copyOfRange(dns.size - 4, dns.size))
            g.dial(null, fake, 443).use { s ->
                s.getOutputStream().write("q".toByteArray())
                assertEquals('q'.code, s.getInputStream().read())
            }
            assertEquals(3, p.atyp); assertEquals("via.example", p.host)
            assertTrue(runCatching { g.dial(null, InetAddress.getByAddress(byteArrayOf(198.toByte(), 19, 9, 9)), 1) }.isFailure)    // a stand-in nobody handed out
        }
    }

    @Test fun withNeitherTunnelNorProxyItDialsDirectly() {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { srv ->
            val g = NetGateway(null)
            g.dial(null, InetAddress.getByName("127.0.0.1"), srv.localPort).use { s -> assertTrue(s.isConnected) }
        }
    }
}
