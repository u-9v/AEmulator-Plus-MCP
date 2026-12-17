/* Added for AEmulator Plus (2026-12-15): HTTP debugger, SOCKS5 proxy and emulated VPN together. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.socks

import java.net.InetAddress
import java.net.Socket

/**
 * Where a guest connection leaves the phone, chosen per connection by the [NetGateway]: into the emulated VPN's tunnel while one is up,
 * else through the SOCKS5 proxy, else directly. The HTTP debugger dials its upstream connections through it, so what it shows is
 * what then goes into the tunnel / proxy.
 */
interface Egress {
    /**
     * A connected socket to the destination. [ip] is the address the guest asked for (it may be a stand-in for a name, see
     * [nameOf]); [name] the host name the caller knows for it (used when there is no real address).
     */
    fun dial(name: String?, ip: InetAddress?, port: Int): Socket

    /** the addresses to give the guest for [name]: through the tunnel while one is up, a stand-in while a proxy resolves, else the phone's own answer */
    fun resolve(name: String): List<InetAddress>

    /** the name a stand-in address was handed out for, or null when [ip] is not one */
    fun nameOf(ip: InetAddress): String?
}

/** What sits on top of the gateway's doors: the HTTP debugger. It gets each connection (after the header) and each name lookup. */
interface Tap {
    /** takes over [c] (the guest's side of a connection to [ip]:[port]); returns when it is finished with it */
    fun serve(c: Socket, ip: InetAddress, port: Int)

    /** the addresses to answer for [name] (rules, logging); null = the name does not exist */
    fun answer(name: String): List<InetAddress>?
}
