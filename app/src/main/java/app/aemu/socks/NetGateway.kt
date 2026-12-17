/* Added for AEmulator Plus: SOCKS5 proxy for VMs; extended 2026-12-15 to sit between the HTTP debugger, the emulated VPN and the proxy. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.socks

import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/** The ports the guest's runner is pointed at (AEMU64_NETDBG = [header], AEMU64_NETDNS = [dns]). */
class SocksPorts(val header: Int, val dns: Int)

/**
 * The host side of the native engine's connection redirect when more than one of "SOCKS5 proxy", "HTTP debugger" and "VPN apps" is on
 * (or the proxy alone). The runner sends the guest's connections here; per connection the gateway picks where it leaves:
 *
 *     guest ──► [HTTP debugger: [tap]] ──► tunnel of the emulated VPN, while one is up ──► else proxy ──► else direct
 *
 *  - TCP door: the runner connects here for every outgoing TCP connection and first sends 28 bytes ("AEHD", 1, family, port,
 *    address; native/common/aemu_nethook.h). The same door protocol the VPN hub speaks, so handing a connection to the hub is the
 *    same header again.
 *  - DNS door (UDP): the guest's DNS (port 53) is answered here. With a proxy, an A query gets a stand-in address from 198.18.0.0/15
 *    and the proxy is later asked for the *name* (no lookup on the phone); with a tunnel up the name is resolved through the tunnel.
 *    Other query types go to the hub while a tunnel is up (IPv6 through the tunnel), else get an empty answer. The hub's own
 *    datagram protocol ("AEHU": UDP of the guest through the tunnel) is relayed to the hub unchanged.
 *  - IPv6 and non-DNS UDP: carried only through a tunnel; SOCKS5 CONNECT is TCP only, so with just a proxy they go out directly.
 */
class NetGateway(
    private val proxy: ProxyConfig?,
    private val tunnel: TunnelLink? = null,
    private val say: (String) -> Unit = {},
) : Egress {
    @Volatile var tap: Tap? = null
    private var door: ServerSocket? = null
    @Volatile private var dnsSock: DatagramSocket? = null
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "gw-conn").also { it.isDaemon = true } }
    private val slots = Semaphore(256)
    @Volatile private var stopped = false
    @Volatile var connections = 0L; private set
    @Volatile var failures = 0L; private set
    private val loop = InetAddress.getByName("127.0.0.1")

    // ---- stand-in addresses: name <-> 198.18.0.0/15
    private val nameToFake = ConcurrentHashMap<String, Int>()
    private val fakeToName = ConcurrentHashMap<Int, String>()
    private var next = 1

    @Synchronized private fun fakeFor(name: String): Int = nameToFake[name] ?: run {
        val n = next; next = if (next >= FAKE_COUNT - 1) 1 else next + 1
        fakeToName.remove(n)?.let { nameToFake.remove(it) }                 // the pool wrapped: the oldest stand-in is reused
        nameToFake[name] = n; fakeToName[n] = name
        n
    }

    fun standIn(name: String): InetAddress {
        val n = fakeFor(name.lowercase().trimEnd('.'))
        val v = 0xC6120000.toInt() + n                                       // 198.18.0.0 + n
        return InetAddress.getByAddress(byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()))
    }

    fun nameOf(ip: ByteArray): String? {
        if (ip.size != 4 || (ip[0].toInt() and 0xff) != 198 || (ip[1].toInt() and 0xfe) != 18) return null
        val n = ((ip[1].toInt() and 1) shl 16) or ((ip[2].toInt() and 0xff) shl 8) or (ip[3].toInt() and 0xff)
        return fakeToName[n]
    }

    override fun nameOf(ip: InetAddress): String? = nameOf(ip.address)

    // ---------------------------------------------------------------------------------------------- egress

    private val tunnelNames = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()

    override fun resolve(name: String): List<InetAddress> {
        val n = name.lowercase().trimEnd('.')
        if (tunnel?.up() == true) return tunnelResolve(n)
        if (proxy != null) return listOf(standIn(n))
        return InetAddress.getAllByName(n).toList().let { l -> l.filterIsInstance<Inet4Address>().ifEmpty { l } }
    }

    /** an A lookup through the hub's datagram door (it asks its resolver through the tunnel) */
    internal fun tunnelResolve(name: String): List<InetAddress> {
        tunnelNames[name]?.let { (t, a) -> if (System.currentTimeMillis() - t < 30_000) return a }
        val dns = tunnel?.doors()?.second ?: throw java.io.IOException("the VPN hub is not ready")
        val id = (System.nanoTime() and 0xffff).toInt()
        val q = DnsWire.buildQuery(name, 1, id)
        var last: Exception? = null
        repeat(2) {
            try {
                DatagramSocket(0, loop).use { s ->
                    s.connect(loop, dns); s.soTimeout = 4000
                    s.send(DatagramPacket(q, q.size))
                    val buf = ByteArray(1500)
                    while (true) {
                        val p = DatagramPacket(buf, buf.size); s.receive(p)
                        val r = buf.copyOf(p.length)
                        if (r.size < 2 || (((r[0].toInt() and 0xff) shl 8) or (r[1].toInt() and 0xff)) != id) continue
                        val a = DnsWire.parseA(r) ?: throw UnknownHostException(name)
                        if (a.isEmpty()) throw UnknownHostException(name)
                        tunnelNames[name] = System.currentTimeMillis() to a
                        return a
                    }
                }
            } catch (e: UnknownHostException) { throw e } catch (e: Exception) { last = e }
        }
        throw last ?: UnknownHostException(name)
    }

    override fun dial(name: String?, ip: InetAddress?, port: Int): Socket {
        // a stand-in address means "the name it was handed out for"; a real address is used as it is, the name only when there is none
        val target = ip?.let { nameOf(it) } ?: if (ip == null) name else null
        if (ip != null && target == null && isStandInRange(ip)) throw java.io.IOException("unknown stand-in address ${ip.hostAddress}")
        val link = tunnel
        if (link != null && link.up()) {
            val doors = link.doors() ?: throw java.io.IOException("the VPN hub is not ready")
            val real = if (target != null) tunnelResolve(target).first() else ip!!
            return viaHub(doors.first, real, port)
        }
        if (proxy != null) return ProxyClient.connect(proxy, target, if (target == null) ip else null, port)
        val real = ip ?: resolve(target ?: throw java.io.IOException("no destination")).first()
        val s = Socket()
        try { s.tcpNoDelay = true; s.connect(InetSocketAddress(real, port), Socks5Client.CONNECT_TIMEOUT_MS); return s }
        catch (e: Throwable) { runCatching { s.close() }; throw e }
    }

    private fun isStandInRange(ip: InetAddress): Boolean = ip.address.let { it.size == 4 && (it[0].toInt() and 0xff) == 198 && (it[1].toInt() and 0xfe) == 18 }

    /** a connection into the hub's TCP door: the same 28 byte header the runner sends, then the guest's bytes */
    private fun viaHub(doorPort: Int, ip: InetAddress, port: Int): Socket {
        val s = Socket()
        try {
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(loop, doorPort), 5000)
            s.getOutputStream().write(header(ip, port)); s.getOutputStream().flush()
            return s
        } catch (e: Throwable) { runCatching { s.close() }; throw e }
    }

    // ---------------------------------------------------------------------------------------------- run

    @Synchronized
    fun start(): SocksPorts {
        stop(); stopped = false
        val s = ServerSocket(0, 128, loop); door = s
        Thread({ acceptLoop(s) }, "gw-accept").also { it.isDaemon = true }.start()
        val d = DatagramSocket(0, loop); dnsSock = d
        Thread({ dnsLoop(d) }, "gw-dns").also { it.isDaemon = true }.start()
        say("gateway: ${describe()}; door ${s.localPort}, dns ${d.localPort}")
        return SocksPorts(s.localPort, d.localPort)
    }

    fun describe(): String = buildString {
        append("guest connections leave ")
        if (tunnel != null) append("through the VPN tunnel while one is up, otherwise ")
        append(if (proxy != null) "through the ${proxy.type.label} proxy ${proxy.host}:${proxy.port}${if (proxy.hasAuth) " (with login)" else ""}" else "directly")
        if (tap != null) append("; the HTTP debugger sees them first")
    }

    @Synchronized
    fun stop() {
        stopped = true
        runCatching { door?.close() }; door = null
        runCatching { dnsSock?.close() }; dnsSock = null
        for (r in relays.values) runCatching { r.sock.close() }
        relays.clear(); tunnelNames.clear()
        nameToFake.clear(); fakeToName.clear(); next = 1
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!stopped) {
            val c = try { s.accept() } catch (e: Exception) { return }
            if (!c.inetAddress.isLoopbackAddress || !slots.tryAcquire()) { runCatching { c.close() }; continue }
            pool.execute { try { handle(c) } catch (e: Throwable) { /* one connection's trouble */ } finally { runCatching { c.close() }; slots.release() } }
        }
    }

    private fun handle(c: Socket) {
        c.tcpNoDelay = true
        c.soTimeout = 30_000
        val inp = c.getInputStream()
        val h = ByteArray(28)
        var off = 0
        while (off < 28) { val r = inp.read(h, off, 28 - off); if (r < 0) return; off += r }
        if (h[0] != 'A'.code.toByte() || h[1] != 'E'.code.toByte() || h[2] != 'H'.code.toByte() || h[3] != 'D'.code.toByte()) return
        val port = ((h[6].toInt() and 0xff) shl 8) or (h[7].toInt() and 0xff)
        val ip = InetAddress.getByAddress(if (h[5].toInt() == 6) h.copyOfRange(8, 24) else h.copyOfRange(8, 12))
        connections++
        tap?.let { it.serve(c, ip, port); return }
        val up = try { dial(null, ip, port) }
        catch (e: Exception) {
            if (failures++ < 20) say("gateway: ${nameOf(ip) ?: ip.hostAddress}:$port failed: ${e.message ?: e}")
            return
        }
        c.soTimeout = 0
        try { pipe(c, up) } finally { runCatching { up.close() } }
    }

    private fun pipe(a: Socket, b: Socket) {
        val t = Thread({
            try { copy(b.getInputStream(), a.getOutputStream()) } catch (e: Exception) { }
            runCatching { a.shutdownOutput() }
        }, "gw-down").also { it.isDaemon = true }
        t.start()
        try { copy(a.getInputStream(), b.getOutputStream()) } catch (e: Exception) { }
        runCatching { b.shutdownOutput() }
        t.join(300_000)
    }

    private fun copy(i: InputStream, o: OutputStream) {
        val buf = ByteArray(16384)
        while (true) { val n = i.read(buf); if (n < 0) return; o.write(buf, 0, n); o.flush() }
    }

    // ---------------------------------------------------------------------------------------------- DNS door

    private val dnsPool = Executors.newCachedThreadPool { r -> Thread(r, "gw-dnsq").also { it.isDaemon = true } }

    private fun dnsLoop(s: DatagramSocket) {
        val buf = ByteArray(2048)
        while (!s.isClosed) {
            val p = DatagramPacket(buf, buf.size)
            try { s.receive(p) } catch (e: Exception) { return }
            val data = buf.copyOf(p.length); val from = p.socketAddress
            dnsPool.execute { runCatching { onDatagram(s, from, data) } }
        }
    }

    private fun onDatagram(s: DatagramSocket, from: SocketAddress, d: ByteArray) {
        if (d.size >= 28 && d[0] == 'A'.code.toByte() && d[1] == 'E'.code.toByte() && d[2] == 'H'.code.toByte() && d[3] == 'U'.code.toByte()) {
            forwardToHub(from, d)                                           // the guest's UDP through the tunnel: not ours to read
            return
        }
        val qn = DnsWire.parseQuestion(d) ?: return
        if (qn.qtype != 1 && qn.qtype != 255 && forwardToHub(from, d)) return
        val r = reply(d) ?: return
        runCatching { s.send(DatagramPacket(r, r.size, from)) }
    }

    /**
     * One DNS query answered here: an A query by the tap (the debugger's rules and log) or [resolve]; any other type with an empty
     * answer (no AAAA, so no IPv6 around the proxy). null = not a query.
     */
    internal fun reply(q: ByteArray): ByteArray? {
        val qn = DnsWire.parseQuestion(q) ?: return null
        if ((qn.qtype != 1 && qn.qtype != 255) || qn.name.isEmpty()) return DnsWire.reply(q, qn, 0, emptyList())
        val t = tap
        val addrs: List<InetAddress>? = try { if (t != null) t.answer(qn.name) else resolve(qn.name) } catch (e: Exception) { null }
        return if (addrs == null) DnsWire.reply(q, qn, 3, emptyList())
        else DnsWire.reply(q, qn, 0, addrs.filterIsInstance<Inet4Address>())
    }

    // ---- datagrams for the hub: one connected socket per guest socket, replies go back through the door's own socket

    private class Relay(val sock: DatagramSocket) { @Volatile var last = System.currentTimeMillis() }
    private val relays = ConcurrentHashMap<SocketAddress, Relay>()

    private fun forwardToHub(from: SocketAddress, data: ByteArray): Boolean {
        val link = tunnel ?: return false
        if (!link.up()) return false
        val dnsPort = link.doors()?.second ?: return false
        val r = relays.getOrPut(from) {
            val sock = DatagramSocket(0, loop); sock.connect(loop, dnsPort); sock.soTimeout = 30_000
            val rl = Relay(sock)
            Thread({
                val buf = ByteArray(2048)
                try {
                    while (!stopped && !sock.isClosed) {
                        val p = DatagramPacket(buf, buf.size)
                        try { sock.receive(p) } catch (e: java.net.SocketTimeoutException) { if (System.currentTimeMillis() - rl.last > 120_000) break else continue }
                        rl.last = System.currentTimeMillis()
                        dnsSock?.send(DatagramPacket(buf.copyOf(p.length), p.length, from))
                    }
                } catch (e: Exception) { } finally { runCatching { sock.close() }; relays.remove(from, rl) }
            }, "gw-relay").also { it.isDaemon = true }.start()
            rl
        }
        r.last = System.currentTimeMillis()
        return try { r.sock.send(DatagramPacket(data, data.size)); true } catch (e: Exception) { false }
    }

    companion object {
        const val FAKE_COUNT = 1 shl 17

        /** the runner's 28 byte connection header (native/common/aemu_nethook.h) */
        fun header(ip: InetAddress, port: Int): ByteArray {
            val h = ByteArray(28)
            h[0] = 'A'.code.toByte(); h[1] = 'E'.code.toByte(); h[2] = 'H'.code.toByte(); h[3] = 'D'.code.toByte(); h[4] = 1
            val a = ip.address
            h[5] = if (a.size == 16) 6 else 4
            h[6] = (port shr 8).toByte(); h[7] = port.toByte()
            a.copyInto(h, 8)
            return h
        }
    }
}
