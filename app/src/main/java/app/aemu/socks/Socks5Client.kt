/* Added for AEmulator Plus: SOCKS5 proxy for VMs. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.socks

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * The client side of SOCKS5 (RFC 1928): CONNECT only, with "no authentication" or user name / password.
 * The destination is sent as a host name when there is one (the proxy resolves it: no DNS leak) and as an address otherwise.
 * No Android classes in here, so a plain JVM test can run it against a fake server.
 */
object Socks5Client {
    const val CONNECT_TIMEOUT_MS = 15_000

    /** Opens a TCP connection to the proxy and asks it for [host]:[port]; on return the socket carries the destination's bytes. */
    fun connect(cfg: ProxyConfig, host: String?, ip: InetAddress?, port: Int): Socket {
        val s = Socket()
        try {
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(cfg.host, cfg.port), CONNECT_TIMEOUT_MS)
            s.soTimeout = CONNECT_TIMEOUT_MS
            handshake(s.getInputStream(), s.getOutputStream(), cfg, host, ip, port)
            s.soTimeout = 0
            return s
        } catch (e: Throwable) {
            runCatching { s.close() }
            throw e
        }
    }

    fun handshake(inp: InputStream, out: OutputStream, cfg: ProxyConfig, host: String?, ip: InetAddress?, port: Int) {
        require(host != null || ip != null) { "no destination" }
        val din = DataInputStream(inp)
        // greeting: version, number of methods, methods (0 = none, 2 = user name / password)
        out.write(if (cfg.hasAuth) byteArrayOf(5, 2, 0, 2) else byteArrayOf(5, 1, 0))
        out.flush()
        val ver = din.readUnsignedByte(); val method = din.readUnsignedByte()
        if (ver != 5) throw SocksException("not a SOCKS5 server (version $ver)")
        when (method) {
            0 -> {}
            2 -> {
                if (!cfg.hasAuth) throw SocksException("the proxy wants a user name and password")
                val u = cfg.user.toByteArray(Charsets.UTF_8); val p = cfg.pass.toByteArray(Charsets.UTF_8)
                if (u.size > 255 || p.size > 255) throw SocksException("user name or password longer than 255 bytes")
                val m = ByteArray(3 + u.size + p.size)
                m[0] = 1; m[1] = u.size.toByte(); u.copyInto(m, 2); m[2 + u.size] = p.size.toByte(); p.copyInto(m, 3 + u.size)
                out.write(m); out.flush()
                din.readUnsignedByte()
                if (din.readUnsignedByte() != 0) throw SocksException("the proxy refused the user name or password")
            }
            0xff -> throw SocksException("the proxy accepts none of our login methods")
            else -> throw SocksException("the proxy chose an unknown login method ($method)")
        }
        // request: version, CONNECT, reserved, address type + address, port
        val req = java.io.ByteArrayOutputStream()
        req.write(byteArrayOf(5, 1, 0))
        if (host != null) {
            val h = host.toByteArray(Charsets.US_ASCII)
            if (h.isEmpty() || h.size > 255) throw SocksException("bad host name")
            req.write(3); req.write(h.size); req.write(h)
        } else when (ip) {
            is Inet4Address -> { req.write(1); req.write(ip.address) }
            is Inet6Address -> { req.write(4); req.write(ip.address) }
            else -> throw SocksException("bad address")
        }
        req.write(port shr 8); req.write(port and 0xff)
        out.write(req.toByteArray()); out.flush()
        // reply: version, status, reserved, address type, bound address, bound port (all of it must be read)
        din.readUnsignedByte()
        val rep = din.readUnsignedByte()
        din.readUnsignedByte()
        when (din.readUnsignedByte()) {
            1 -> skip(din, 4)
            4 -> skip(din, 16)
            3 -> skip(din, din.readUnsignedByte())
            else -> throw SocksException("bad reply from the proxy")
        }
        skip(din, 2)
        if (rep != 0) throw SocksException(replyText(rep), rep)
    }

    private fun skip(d: DataInputStream, n: Int) { if (n > 0) d.readFully(ByteArray(n)) }

    fun replyText(code: Int) = when (code) {
        1 -> "general SOCKS server failure"
        2 -> "connection not allowed by the proxy's rules"
        3 -> "network unreachable"
        4 -> "host unreachable"
        5 -> "connection refused"
        6 -> "TTL expired"
        7 -> "command not supported"
        8 -> "address type not supported"
        else -> "SOCKS error $code"
    }
}
