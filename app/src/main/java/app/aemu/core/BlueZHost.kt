/* Added for AEmulator Plus, 2026-12-09: the sockets of the BlueZ 4 guest's virtual Bluetooth kernel. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.File

/**
 * The sockets the guest's libaemushim connects to (btsock.h) and the kernel behind them. Started with the Bluetooth bridge
 * for firmware that has the BlueZ 4 stack ([BlueZStack.applies]).
 */
internal class BlueZHost(
    private val root: File,
    private val backend: () -> BtBackend?,
    private val hostMode: () -> Boolean,
    private val log: (String) -> Unit,
) {
    private var kernel: BlueZKernel? = null
    private var packet: UnixServer? = null
    private var stream: UnixServer? = null
    private var control: UnixServer? = null

    val events: BtEvents? get() = kernel?.events

    private class SockConn(private val s: android.net.LocalSocket) : BtConn {
        private val fd = s.fileDescriptor
        override fun read(buf: ByteArray, off: Int, len: Int): Int =
            try { val n = android.system.Os.read(fd, buf, off, len); if (n == 0 && len > 0) -1 else n } catch (_: Exception) { -1 }
        override fun write(data: ByteArray, off: Int, len: Int) {
            var done = 0
            while (done < len) done += android.system.Os.write(fd, data, off + done, len - done)
        }
        override fun shutdown() { runCatching { android.system.Os.shutdown(fd, android.system.OsConstants.SHUT_RDWR) } }
    }

    fun start(): Boolean {
        val b = backend() ?: return false
        stop()
        val k = BlueZKernel(b, log, guestSdp = {
            runCatching {
                val f = File(root, "dev/socket/bluetooth")
                if (!f.exists()) null else {
                    val ls = android.net.LocalSocket()
                    ls.connect(android.net.LocalSocketAddress(f.absolutePath, android.net.LocalSocketAddress.Namespace.FILESYSTEM))
                    SockConn(ls)
                }
            }.getOrNull()
        }, hostMode = hostMode())
        kernel = k
        packet = UnixServer(File(root, BlueZStack.PACKET_SOCKET), "bluez-packet", android.net.LocalSocket.SOCKET_SEQPACKET) { k.serveData(SockConn(it), false) }
        stream = UnixServer(File(root, BlueZStack.STREAM_SOCKET), "bluez-stream", android.net.LocalSocket.SOCKET_STREAM) { k.serveData(SockConn(it), true) }
        control = UnixServer(File(root, BlueZStack.CONTROL_SOCKET), "bluez-control", android.net.LocalSocket.SOCKET_SEQPACKET) { k.serveControl(SockConn(it)) }
        val ok = packet!!.start(log) && stream!!.start(log) && control!!.start(log)
        if (!ok) stop()
        else log("bluetooth: BlueZ kernel ready (${if (hostMode()) "phone adapter" else "emulated adapter"})")
        return ok
    }

    fun stop() {
        packet?.stop(); stream?.stop(); control?.stop()
        packet = null; stream = null; control = null
        kernel?.close(); kernel = null
    }
}
