/* Added for AEmulator Plus (2026-12-15): HTTP debugger, SOCKS5 proxy and emulated VPN together. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.socks

import java.io.File

/** The emulated VPN hub (native/tund) as the gateway sees it: a tunnel is up while the hub's flag file exists; its doors' ports are in the ports file. */
class TunnelLink(private val flag: File, private val ports: File) {
    fun up(): Boolean = flag.exists()

    /** (TCP door, datagram door) on the phone's loopback, or null while the hub has not written them */
    fun doors(): Pair<Int, Int>? = runCatching {
        ports.readText().trim().split(" ").map { it.toInt() }.takeIf { it.size == 2 && it[0] > 0 && it[1] > 0 }?.let { it[0] to it[1] }
    }.getOrNull()
}
