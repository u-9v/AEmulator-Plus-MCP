/* Added for AEmulator Plus: proxy for VMs (SOCKS5 or HTTP/HTTPS). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.socks

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** The kinds of proxy a VM can use. [id] is what is saved in the VM's settings. */
enum class ProxyType(val id: String, val label: String, val defaultPort: Int) {
    SOCKS5("socks5", "SOCKS5", 1080),
    /** an HTTP proxy that takes CONNECT (what browsers call "HTTP proxy" for HTTPS; it also carries any other TCP) */
    HTTP("http", "HTTP", 8080),
    /** the same, but the connection to the proxy itself is TLS (an "HTTPS proxy") */
    HTTPS("https", "HTTPS", 443);

    companion object { fun of(id: String?): ProxyType = entries.firstOrNull { it.id == id } ?: SOCKS5 }
}

/** Where the VM's connections are sent: a proxy of [type] at [host]:[port], with an optional user name and password. */
data class ProxyConfig(val host: String, val port: Int, val user: String = "", val pass: String = "", val type: ProxyType = ProxyType.SOCKS5) {
    val hasAuth: Boolean get() = user.isNotEmpty()
    val valid: Boolean get() = host.isNotBlank() && port in 1..65535
}

open class ProxyException(message: String, val reply: Int = -1) : IOException(message)
class SocksException(message: String, reply: Int = -1) : ProxyException(message, reply)

/** Opens a TCP connection to a destination through whatever proxy [ProxyConfig.type] says. */
object ProxyClient {
    fun connect(cfg: ProxyConfig, name: String?, ip: InetAddress?, port: Int): Socket = when (cfg.type) {
        ProxyType.SOCKS5 -> Socks5Client.connect(cfg, name, ip, port)
        ProxyType.HTTP, ProxyType.HTTPS -> HttpConnectClient.connect(cfg, name, ip, port)
    }
}

/**
 * The client side of an HTTP proxy's CONNECT method (RFC 9110 §9.3.6), over plain TCP ("HTTP" proxy) or TLS ("HTTPS" proxy), with
 * Basic proxy authentication. The destination is sent as a host name when there is one (the proxy resolves it: no DNS leak).
 * No Android classes in here, so a plain JVM test can run it against a fake proxy.
 */
object HttpConnectClient {
    const val MAX_HEAD = 16 * 1024

    /** [tls]: the factory for the HTTPS proxy's own TLS (default: the system's, with the proxy's host name checked against its certificate) */
    fun connect(cfg: ProxyConfig, name: String?, ip: InetAddress?, port: Int, tls: SSLSocketFactory? = null): Socket {
        val raw = Socket()
        var s: Socket = raw
        try {
            raw.tcpNoDelay = true
            raw.connect(InetSocketAddress(cfg.host, cfg.port), Socks5Client.CONNECT_TIMEOUT_MS)
            raw.soTimeout = Socks5Client.CONNECT_TIMEOUT_MS
            if (cfg.type == ProxyType.HTTPS) {
                val f = tls ?: (SSLSocketFactory.getDefault() as SSLSocketFactory)
                val ssl = f.createSocket(raw, cfg.host, cfg.port, true) as SSLSocket
                ssl.sslParameters = ssl.sslParameters.also { it.endpointIdentificationAlgorithm = "HTTPS" }
                ssl.startHandshake()
                s = ssl
            }
            handshake(s.getInputStream(), s.getOutputStream(), cfg, name, ip, port)
            s.soTimeout = 0
            return s
        } catch (e: Throwable) {
            runCatching { s.close() }; runCatching { raw.close() }
            throw e
        }
    }

    fun authority(name: String?, ip: InetAddress?, port: Int): String {
        require(name != null || ip != null) { "no destination" }
        val h = name ?: if (ip is Inet6Address) "[" + ip.hostAddress!!.substringBefore('%') + "]" else ip!!.hostAddress!!
        return "$h:$port"
    }

    fun handshake(inp: InputStream, out: OutputStream, cfg: ProxyConfig, name: String?, ip: InetAddress?, port: Int) {
        val target = authority(name, ip, port)
        val req = StringBuilder("CONNECT $target HTTP/1.1\r\nHost: $target\r\nProxy-Connection: keep-alive\r\n")
        if (cfg.hasAuth) {
            val cred = java.util.Base64.getEncoder().encodeToString("${cfg.user}:${cfg.pass}".toByteArray(Charsets.UTF_8))
            req.append("Proxy-Authorization: Basic $cred\r\n")
        }
        req.append("\r\n")
        out.write(req.toString().toByteArray(Charsets.ISO_8859_1)); out.flush()
        // the answer's head, byte by byte: whatever follows it belongs to the destination and must stay unread
        val head = java.io.ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = inp.read()
            if (b < 0) throw ProxyException("the proxy closed the connection without answering")
            head.write(b)
            last4 = (last4 shl 8) or b                                   // the last four bytes seen
            if (last4 == 0x0D0A0D0A) break                               // CR LF CR LF: end of the head
            if (head.size() > MAX_HEAD) throw ProxyException("the proxy's answer is too long")
        }
        val status = String(head.toByteArray(), Charsets.ISO_8859_1).lineSequence().first()
        val m = Regex("^HTTP/1\\.[01] (\\d{3})\\b").find(status) ?: throw ProxyException("not an HTTP proxy (it answered: ${status.take(40)})")
        val code = m.groupValues[1].toInt()
        if (code !in 200..299) throw ProxyException(statusText(code, cfg), code)
    }

    fun statusText(code: Int, cfg: ProxyConfig) = when (code) {
        407 -> if (cfg.hasAuth) "the proxy refused the user name or password (407)" else "the proxy wants a user name and password (407)"
        403 -> "the proxy's rules do not allow this connection (403)"
        502, 504 -> "the proxy could not reach the destination ($code)"
        503 -> "the proxy is unavailable (503)"
        400, 405, 501 -> "the proxy does not take CONNECT ($code)"
        else -> "the proxy answered $code"
    }
}
