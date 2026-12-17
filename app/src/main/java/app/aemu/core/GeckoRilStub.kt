/* Added for AEmulator Plus, 2026-12-16: the socket of the Firefox OS radio, see GeckoModem. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

/**
 * `/dev/socket/rilproxy` of a Firefox OS guest: the socket Gecko's RIL worker connects to (on a phone rild listens behind it, reached
 * through the rilproxy daemon or, on the ZTE Open, through a symlink init.rc makes). The VM serves it from the host with a [GeckoModem]
 * instead of starting rild, which needs the phone's real modem.
 */
class GeckoRilStub(paths: VmPaths, private val log: (String) -> Unit, val modem: GeckoModem) {
    private val server = UnixServer(paths.socket(SOCKET), "gecko-ril") { c ->
        try { modem.serve(c.inputStream, c.outputStream) } finally { runCatching { c.close() } }
    }

    fun serve(): Boolean = server.start(log)

    fun stop() {
        server.stop()
        modem.shutdown()
    }

    companion object {
        const val SOCKET = "rilproxy"
    }
}
