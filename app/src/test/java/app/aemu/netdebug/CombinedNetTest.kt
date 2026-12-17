/* Added for AEmulator Plus (2026-12-15): HTTP debugger, SOCKS5 proxy and emulated VPN together. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.netdebug

import app.aemu.socks.*
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/** The debugger on top of the gateway, the gateway through a (fake) SOCKS5 proxy: what the guest does, what the debugger shows, what the proxy is asked. */
class CombinedNetTest {
    private val lo = InetAddress.getByName("127.0.0.1")

    /** an origin web server on loopback: answers every request with "hello" */
    private class Origin : AutoCloseable {
        val srv = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        @Volatile var hostHeader: String? = null
        init {
            Thread {
                while (!srv.isClosed) {
                    val c = try { srv.accept() } catch (e: Exception) { return@Thread }
                    Thread { runCatching {
                        val i = c.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        var line = i.readLine()
                        while (!line.isNullOrEmpty()) { if (line.startsWith("Host:", true)) hostHeader = line.substringAfter(':').trim(); line = i.readLine() }
                        c.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello".toByteArray()); c.getOutputStream().flush()
                    }; runCatching { c.close() } }.apply { isDaemon = true }.start()
                }
            }.apply { isDaemon = true }.start()
        }
        override fun close() { srv.close() }
    }

    /** a SOCKS5 proxy that really connects: every name it is asked for is "origin.test" = the origin server */
    private class RelayProxy(val originPort: Int) : AutoCloseable {
        val srv = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        @Volatile var asked: String? = null
        init {
            Thread {
                while (!srv.isClosed) {
                    val c = try { srv.accept() } catch (e: Exception) { return@Thread }
                    Thread { runCatching {
                        val i = DataInputStream(c.getInputStream()); val o = c.getOutputStream()
                        i.readUnsignedByte(); repeat(i.readUnsignedByte()) { i.readUnsignedByte() }; o.write(byteArrayOf(5, 0))
                        i.readFully(ByteArray(3)); val atyp = i.readUnsignedByte()
                        asked = when (atyp) { 3 -> String(ByteArray(i.readUnsignedByte()).also { i.readFully(it) }); 1 -> ByteArray(4).also { i.readFully(it) }.joinToString(".") { (it.toInt() and 0xff).toString() }; else -> "?" }
                        i.readFully(ByteArray(2))
                        val up = Socket("127.0.0.1", originPort)
                        o.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0)); o.flush()
                        val t = Thread { runCatching { up.getInputStream().copyTo(o) }; runCatching { c.shutdownOutput() } }.apply { isDaemon = true; start() }
                        runCatching { i.copyTo(up.getOutputStream()) }; runCatching { up.shutdownOutput() }
                        t.join(5000)
                    }; runCatching { c.close() } }.apply { isDaemon = true }.start()
                }
            }.apply { isDaemon = true }.start()
        }
        override fun close() { srv.close() }
    }

    private fun tmp(): java.io.File = java.nio.file.Files.createTempDirectory("cnt").toFile()

    private fun query(name: String): ByteArray = DnsWire.buildQuery(name, 1, 0x1111)

    private fun header(ip: ByteArray, port: Int): ByteArray = NetGateway.header(InetAddress.getByAddress(ip), port)

    @Test fun theDebuggerShowsTheRequestAndTheProxyIsAskedForTheName() {
        Origin().use { origin ->
            RelayProxy(origin.srv.localPort).use { proxy ->
                val gw = NetGateway(ProxyConfig("127.0.0.1", proxy.srv.localPort))
                val dbg = NetDebugger(tmp(), tmp())
                dbg.egress = gw
                gw.tap = object : Tap {
                    override fun serve(c: Socket, ip: InetAddress, port: Int) = dbg.serveRouted(c, ip, port)
                    override fun answer(name: String): List<InetAddress>? = dbg.answer(name)
                }
                dbg.start(qemuNames = false, dnsUdp = true, ownDoors = false)
                val ports = gw.start()
                try {
                    // the guest looks the name up: the debugger's answer is the gateway's stand-in (no lookup on the phone)
                    val fake = DatagramSocket().use { d ->
                        d.soTimeout = 5000
                        val q = query("origin.test")
                        d.send(DatagramPacket(q, q.size, lo, ports.dns))
                        val p = DatagramPacket(ByteArray(512), 512); d.receive(p)
                        DnsWire.parseA(p.data.copyOf(p.length))!!.single().address
                    }
                    assertEquals(198, fake[0].toInt() and 0xff)
                    // then connects to it and speaks HTTP
                    Socket("127.0.0.1", ports.header).use { s ->
                        s.soTimeout = 10_000
                        s.getOutputStream().write(header(fake, 80) + "GET /x HTTP/1.1\r\nHost: origin.test\r\nConnection: close\r\n\r\n".toByteArray())
                        val resp = s.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
                        assertTrue(resp, resp.startsWith("HTTP/1.1 200") && resp.endsWith("hello"))
                    }
                    assertEquals("origin.test", proxy.asked)                       // the proxy resolved it
                    assertEquals("origin.test", origin.hostHeader)
                    val http = dbg.log.snapshot().single { it.kind == Kind.HTTP }
                    assertEquals("origin.test", http.host); assertEquals("/x", http.path); assertEquals(200, http.status)
                    assertTrue(dbg.log.snapshot().any { it.kind == Kind.DNS && it.host == "origin.test" })
                } finally { gw.stop(); dbg.stop() }
            }
        }
    }

    @Test fun aDebuggerRuleStillAnswersWithoutTouchingTheProxy() {
        RelayProxy(1).use { proxy ->
            val gw = NetGateway(ProxyConfig("127.0.0.1", proxy.srv.localPort))
            val dbg = NetDebugger(tmp(), tmp())
            dbg.egress = gw
            dbg.setRulesText("""{"rules":[],"dns":[{"host":"blocked.test","answer":"NXDOMAIN"},{"host":"pinned.test","answer":"192.0.2.55"}]}""")
            gw.tap = object : Tap {
                override fun serve(c: Socket, ip: InetAddress, port: Int) = dbg.serveRouted(c, ip, port)
                override fun answer(name: String): List<InetAddress>? = dbg.answer(name)
            }
            dbg.start(false, true, false)
            assertEquals(3, gw.reply(query("blocked.test"))!![3].toInt() and 0x0f)
            val r = gw.reply(query("pinned.test"))!!
            assertArrayEquals(byteArrayOf(192.toByte(), 0, 2, 55), r.copyOfRange(r.size - 4, r.size))
            dbg.stop()
        }
    }
}
