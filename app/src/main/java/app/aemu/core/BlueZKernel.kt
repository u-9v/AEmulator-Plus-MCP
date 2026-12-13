/* Added for AEmulator Plus, 2026-12-09: the Bluetooth kernel of a BlueZ 4 guest. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import app.aemu.core.BluetoothProtocol as P

/** One guest connection to the kernel: a datagram per read for the packet sockets (HCI, L2CAP), a run of bytes for RFCOMM. */
interface BtConn {
    /** Bytes read, or -1 at the end of the stream. */
    fun read(buf: ByteArray, off: Int = 0, len: Int = buf.size - off): Int
    fun write(data: ByteArray, off: Int = 0, len: Int = data.size - off)
    /** Ends both directions: the reader sees -1 and the guest sees end of file. The owner closes the descriptor. */
    fun shutdown()
}

/** Where the pieces of the BlueZ 4 support meet. */
object BlueZStack {
    const val PACKET_SOCKET = "dev/aemu_btsock_p"
    const val STREAM_SOCKET = "dev/aemu_btsock_s"
    const val CONTROL_SOCKET = "dev/aemu_btctl"

    /**
     * Firmware with the BlueZ 4 stack: Android 2.3 - 4.1 on the ARM engine, with bluetoothd, the D-Bus daemon and the
     * Bluedroid library that powers the chip (4.2 moved to a different stack, which this does not touch).
     *
     * Broadcom's own "BlueDroid" of some 2.3 phones (HTC, some Samsung) has the same file names, but bluetoothd there is an adapter to
     * /system/bin/btld, a user-space stack that drives the chip's serial port and does L2CAP and RFCOMM itself ([Flavor.BRCM]).
     */
    fun applies(engine: Engine, api: Int, arch: GuestArch, root: File): Boolean = flavor(engine, api, arch, root) != Flavor.NONE

    enum class Flavor {
        NONE,
        /** bluetoothd over the kernel's Bluetooth sockets (AOSP BlueZ 4): the controller is raw HCI sockets, the host plays the kernel */
        KERNEL,
        /** Broadcom's btld: the controller is the chip's serial port (/dev/ttyHS0), the host plays the chip and the remote devices */
        BRCM,
    }

    fun flavor(engine: Engine, api: Int, arch: GuestArch, root: File): Flavor {
        if (engine != Engine.KK || arch != GuestArch.ARM || api !in 9..16) return Flavor.NONE
        if (!listOf("system/bin/bluetoothd", "system/bin/dbus-daemon", "system/lib/libbluedroid.so").all { File(root, it).isFile }) return Flavor.NONE
        return if (File(root, "system/bin/btld").isFile) Flavor.BRCM else Flavor.KERNEL
    }

    /**
     * libbluedroid powers the chip through /sys/class/rfkill/rfkillN: it looks for the node whose type is "bluetooth" and
     * writes 0 / 1 to its state. The tree's /sys is the guest's own, so the node is made here.
     */
    fun rfkillNodes(root: File, log: (String) -> Unit) {
        val dir = File(root, "sys/class/rfkill/rfkill0")
        runCatching {
            dir.mkdirs()
            var d: File? = dir
            while (d != null && d != root && d.path.startsWith(root.path)) { d.setReadable(true, false); d.setExecutable(true, false); d = d.parentFile }
            for ((n, v) in listOf("type" to "bluetooth", "name" to "bluetooth", "state" to "0", "hard" to "0", "soft" to "0")) {
                val f = File(dir, n)
                if (!f.isFile || f.readText().trim() != v) f.writeText(v + "\n")
                f.setReadable(true, false); f.setWritable(true, false)
            }
        }.onFailure { log("bluetooth: cannot make the rfkill node: ${it.message}") }
    }
}

/**
 * The part of a kernel's Bluetooth stack that a BlueZ 4 guest talks to, played by the app (the phone refuses AF_BLUETOOTH to an
 * app and the guest has no kernel of its own): an HCI controller (hci0) behind raw HCI sockets, L2CAP, RFCOMM and SCO
 * sockets, the ioctls of both, and an SDP server for remote devices. bluetoothd, the framework's own BluetoothService and its
 * apps run on it as they would on a real phone; only the radio is missing. What the radio would find, reach and pair with comes
 * from [backend] (the emulated adapter or the phone's).
 *
 * The guest side is libaemushim (btsock.h): each emulated socket is a unix socket connected to [serveData], and the calls that
 * carry an address, option or ioctl go over [serveControl]. Everything that changes controller state runs on one thread.
 */
class BlueZKernel(
    private val backend: BtBackend,
    private val log: (String) -> Unit = {},
    /** The guest's own SDP server (bluetoothd's unix socket, a byte stream), or null; tells which service an RFCOMM listener serves. */
    private val guestSdp: () -> BtConn? = { null },
    /** true when [backend] is the phone's own adapter: its Bluetooth profiles are not registered a second time from the guest */
    private val hostMode: Boolean = false,
    private val sdpRetryMs: List<Long> = listOf(300, 1000, 2000, 4000, 8000),
    private val random: java.util.Random = java.security.SecureRandom(),
) : AutoCloseable {

    // ---- numbers ----------------------------------------------------------------------------------------------------

    private companion object {
        const val K_HCI = 1; const val K_L2CAP = 2; const val K_L2RAW = 3; const val K_RFCOMM = 4; const val K_SCO = 5; const val K_BNEP = 6; const val K_UART = 7
        const val HELLO = 40
        const val CTL_HEAD = 52
        const val OP_BIND = 1; const val OP_LISTEN = 2; const val OP_CONNECT = 3; const val OP_SETOPT = 4; const val OP_GETOPT = 5
        const val OP_NAME = 6; const val OP_IOCTL = 7

        const val EPERM = 1; const val ENOENT = 2; const val EIO = 5; const val EACCES = 13; const val EBUSY = 16; const val ENODEV = 19
        const val EINVAL = 22; const val ENOPROTOOPT = 92; const val EPROTONOSUPPORT = 93; const val EOPNOTSUPP = 95; const val EADDRINUSE = 98
        const val ECONNABORTED = 103; const val ECONNRESET = 104; const val EISCONN = 106; const val ENOTCONN = 107; const val ETIMEDOUT = 110
        const val ECONNREFUSED = 111; const val EHOSTDOWN = 112; const val EALREADY = 114; const val ENOTTY = 25

        const val HCI_DEV_NONE = 0xffff
        const val DEV_UP = 1 shl 0; const val DEV_RUNNING = 1 shl 2; const val DEV_PSCAN = 1 shl 3; const val DEV_ISCAN = 1 shl 4
        const val DEV_AUTH = 1 shl 5; const val DEV_ENCRYPT = 1 shl 6; const val DEV_INQUIRY = 1 shl 7

        const val EV_INQUIRY_COMPLETE = 0x01; const val EV_INQUIRY_RESULT = 0x02; const val EV_CONN_COMPLETE = 0x03
        const val EV_DISCONN_COMPLETE = 0x05; const val EV_AUTH_COMPLETE = 0x06; const val EV_REMOTE_NAME = 0x07
        const val EV_ENCRYPT_CHANGE = 0x08; const val EV_REMOTE_FEATURES = 0x0b; const val EV_REMOTE_VERSION = 0x0c
        const val EV_CMD_COMPLETE = 0x0e; const val EV_CMD_STATUS = 0x0f; const val EV_LINK_KEY_REQ = 0x17; const val EV_LINK_KEY_NOTIFY = 0x18
        const val EV_INQUIRY_RSSI = 0x22; const val EV_REMOTE_EXT_FEATURES = 0x23; const val EV_EXT_INQUIRY = 0x2f
        const val EV_IO_CAP_REQ = 0x31; const val EV_IO_CAP_RSP = 0x32; const val EV_USER_CONFIRM_REQ = 0x33; const val EV_SSP_COMPLETE = 0x36
        const val EV_STACK_INTERNAL = 0xfd

        const val SPP_CLASS = 0x1101

        /** profiles that need audio or the phone's own stack: not offered on a phone's real adapter from the guest */
        val NEVER_FORWARD = setOf(0x1108, 0x1112, 0x111e, 0x111f, 0x112d, 0x1131)

        val FEATURES = byteArrayOf(0xff.toByte(), 0xff.toByte(), 0x8f.toByte(), 0xfe.toByte(), 0x9b.toByte(), 0xff.toByte(), 0x59, 0x83.toByte())
        val EMPTY = ByteArray(0)

        fun u16(b: ByteArray, at: Int) = (b[at].toInt() and 255) or ((b[at + 1].toInt() and 255) shl 8)
        fun u32(b: ByteArray, at: Int) = u16(b, at).toLong() or (u16(b, at + 2).toLong() shl 16)
        fun bdaddr(addr: String): ByteArray = addr.split(':').map { it.toInt(16).toByte() }.reversed().toByteArray()
        fun addrAt(b: ByteArray, at: Int): String = (5 downTo 0).joinToString(":") { "%02X".format(b[at + it].toInt() and 255) }
        fun le16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
        fun le32(v: Long) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    }

    private class Reply(val ret: Int, val data: ByteArray = EMPTY)
    private fun err(e: Int) = Reply(-e)
    private val ok = Reply(0)

    // ---- state (the kernel thread's) -------------------------------------------------------------------------------

    private val exec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "bt-kernel").apply { isDaemon = true } }
    private val io = Executors.newCachedThreadPool { r -> Thread(r, "bt-kernel-io").apply { isDaemon = true } }
    @Volatile private var closed = false

    private val adapterAddress = backend.adapterAddress().uppercase().takeIf { P.normalizeAddress(it) != null } ?: "02:00:00:00:00:00"
    private val ownBdaddr = bdaddr(adapterAddress)
    private var up = false
    private var scanEnable = 0
    private var authEnable = 0
    private var encryptEnable = 0
    private var classOfDevice = byteArrayOf(0x0c, 0x02, 0x5a)
    private var localName = backend.adapterName().ifBlank { "Android" }
    private var sspMode = 0
    private var inquiryMode = 0
    private var eir = ByteArray(240)
    private var linkPolicy = 0x000f
    private var inquiring = false
    private var inquiryTicket = 0
    private var periodic: ScheduledFuture<*>? = null
    private var inquiryEnd: ScheduledFuture<*>? = null

    private val socks = ConcurrentHashMap<String, Sock>()
    private val registered = Object()
    private val hci = ArrayList<HciSock>()
    private val acls = LinkedHashMap<String, Acl>()
    private var nextHandle = 1
    private val boundPsm = HashMap<Int, ChanSock>()
    private val boundChannel = HashMap<Int, ChanSock>()
    private val pending = HashMap<Int, Pending>()
    private var nextChild = 1
    private val names = HashMap<String, String>()
    private val classes = HashMap<String, Int>()
    private val bonding = HashMap<String, (Boolean) -> Unit>()
    private val channelUuids = HashMap<String, List<BtService>>()
    private var uart: HciSock? = null           // the chip's serial port, when a user-space stack (Broadcom's btld) has it open

    /** what the backend reports on its own (bonds that finish, the adapter being switched); attach it to the backend */
    val events: BtEvents = object : BtEvents {
        override fun bondChanged(address: String, state: Int, previous: Int) { post { bondEvent(address.uppercase(), state) } }
        override fun adapterChanged(enabled: Boolean) { post { if (!enabled && up) powerOff(); } }
    }

    private fun post(block: () -> Unit) {
        if (closed) return
        try { exec.execute { try { block() } catch (e: Throwable) { log("bluetooth: kernel: $e") } } } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    private fun <T> call(timeoutMs: Long = 15_000, block: () -> T): T {
        val f = CompletableFuture<T>()
        post { try { f.complete(block()) } catch (e: Throwable) { f.completeExceptionally(e) } }
        try { return f.get(timeoutMs, TimeUnit.MILLISECONDS) } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
    }

    override fun close() {
        if (closed) return
        post { powerOff() }
        closed = true
        runCatching { exec.shutdownNow() }
        runCatching { io.shutdownNow() }
        socks.values.toList().forEach { it.kill() }
        socks.clear()
    }

    // ---- sockets ----------------------------------------------------------------------------------------------------

    private abstract inner class Sock(val token: String, val kind: Int, val conn: BtConn) {
        @Volatile var dead = false
        private val queue = LinkedBlockingQueue<ByteArray>(2048)
        private var writer: Thread? = null

        /** queue a packet for the guest; a socket nobody reads loses the newest ones instead of stalling the kernel */
        fun post(b: ByteArray) {
            if (dead) return
            if (!queue.offer(b)) return
            synchronized(this) {
                if (writer == null) writer = Thread({
                    try { while (!dead) { val p = queue.poll(1, TimeUnit.SECONDS) ?: continue; synchronized(conn) { conn.write(p) } } } catch (_: Exception) { kill() }
                }, "bt-sock-out").apply { isDaemon = true; start() }
            }
        }

        /** write now, on the caller's thread (data of a stream or a reply that must keep its order) */
        fun send(b: ByteArray, off: Int = 0, len: Int = b.size - off) {
            if (dead) return
            try { synchronized(conn) { conn.write(b, off, len) } } catch (_: Exception) { kill() }
        }

        fun kill() { if (!dead) { dead = true; runCatching { conn.shutdown() }; post { gone(this) } } }
    }

    private inner class HciSock(token: String, conn: BtConn, kind: Int = K_HCI) : Sock(token, kind, conn) {
        var rxbuf = ByteArray(0)                // (K_UART) bytes of a packet not complete yet
        var dev = -1
        var typeMask = 0L
        var eventMask0 = 0L
        var eventMask1 = 0L
        var opcode = 0
        var dataDir = 0
        var timeStamp = 0
    }

    private inner class ChanSock(token: String, kind: Int, conn: BtConn) : Sock(token, kind, conn) {
        var bound = false
        var port = 0                   // PSM (L2CAP) or channel (RFCOMM)
        var listening = false
        var connected = false
        var connecting = false
        var peer: String? = null
        var peerPort = 0
        var level = 1                  // BT_SECURITY_LOW
        var lm = 0
        var imtu = 672; var omtu = 672; var flushTo = 0xffff; var l2mode = 0; var fcs = 1; var maxTx = 3; var txWin = 63
        var defer = 0
        var acl: Acl? = null
        var link: BtSppLink? = null
        var listenLink: BtListenLink? = null
        var sdp: List<Sdp.Record>? = null
        var sink: ((ByteArray) -> Unit)? = null
        var abortConnect: (() -> Unit)? = null
    }

    private inner class Acl(val addr: String, val handle: Int, val outgoing: Boolean) {
        var remote: RemoteL2cap? = null      // (user-space stacks) the remote device's side of this link's L2CAP
        var authed = false
        var pairing = 0                // 0 idle, 1 link key asked, 2 io capability asked, 3 confirm asked, 4 host bond
        var timeout: ScheduledFuture<*>? = null
        var idle: ScheduledFuture<*>? = null
        val waiters = ArrayList<(Int) -> Unit>()
        val users = HashSet<ChanSock>()
        var localCap = 0x01
        var passkey = 0
    }

    private inner class Pending(val listener: ChanSock, val peer: String, val attach: (ChanSock) -> Unit, val timeout: () -> Unit) {
        var timer: ScheduledFuture<*>? = null
    }

    private fun gone(s: Sock) {
        socks.remove(s.token, s)
        if (s is HciSock) { hci.remove(s); if (uart === s) { uart = null; log("bluetooth: the chip's serial port was closed"); powerOff() } }
        if (s is ChanSock) {
            s.abortConnect?.invoke()
            runCatching { s.link?.close() }
            runCatching { s.listenLink?.close() }
            s.link = null; s.listenLink = null
            if (s.listening || s.bound) {
                if (s.kind == K_RFCOMM) { if (boundChannel[s.port] === s) boundChannel.remove(s.port) }
                else if (boundPsm[s.port] === s) boundPsm.remove(s.port)
            }
            s.acl?.let { releaseAcl(it, s) }
            s.acl = null
            pending.entries.removeAll { (_, p) -> if (p.listener === s) { p.timer?.cancel(false); p.timeout(); true } else false }
        }
    }

    private fun sockFor(token: String): Sock? {
        socks[token]?.let { return it }
        // (a control call can overtake the data connection's hello by a moment)
        val until = System.currentTimeMillis() + 3000
        synchronized(registered) {
            while (socks[token] == null && System.currentTimeMillis() < until && !closed) registered.wait(100)
        }
        return socks[token]
    }

    /** one data connection from the guest; returns when it ends. The hello is the first [HELLO] bytes. */
    fun serveData(conn: BtConn, stream: Boolean) {
        val hello = ByteArray(HELLO)
        var got = 0
        while (got < HELLO) { val n = conn.read(hello, got, HELLO - got); if (n < 0) return; got += n; if (!stream) break }
        if (got < HELLO || hello[0] != 'A'.code.toByte() || hello[1] != 'B'.code.toByte() || hello[2] != 'T'.code.toByte() || hello[3] != '1'.code.toByte()) { conn.shutdown(); return }
        val kind = hello[4].toInt()
        val attach = u32(hello, 8).toInt()
        val token = String(hello, 12, 28, Charsets.US_ASCII).trimEnd('\u0000')
        val sock: Sock = try {
            call {
                val s: Sock = if (kind == K_HCI || kind == K_UART) HciSock(token, conn, kind).also { hci += it; if (kind == K_UART) attachUart(it) } else ChanSock(token, kind, conn)
                socks[token] = s
                if (attach != 0) {
                    val p = pending.remove(attach)
                    if (p == null || s !is ChanSock) { s.kill() } else { p.timer?.cancel(false); s.connected = true; s.peer = p.peer; s.port = p.listener.port; s.peerPort = p.listener.port; p.attach(s) }
                }
                s
            }
        } catch (e: Exception) { conn.shutdown(); return }
        synchronized(registered) { (registered as Object).notifyAll() }
        val buf = ByteArray(if (kind == K_RFCOMM) 16384 else 4096)
        try {
            while (!sock.dead) {
                val n = conn.read(buf)
                if (n < 0) break
                if (n == 0 && stream) continue
                when (sock) {
                    is HciSock -> if (sock.kind == K_UART) uartRx(sock, buf, n) else { val pkt = buf.copyOf(n); post { hciWrite(sock, pkt) } }
                    is ChanSock -> chanWrite(sock, buf, n)
                }
            }
        } catch (_: Exception) {
        } finally {
            sock.dead = true
            post { gone(sock) }
        }
    }

    /** one control call from the guest: a request datagram in, a reply datagram out */
    fun serveControl(conn: BtConn) {
        val buf = ByteArray(CTL_HEAD + 1024)
        val n = conn.read(buf)
        if (n < CTL_HEAD || buf[0] != 'B'.code.toByte() || buf[1] != 'T'.code.toByte() || buf[2] != 'C'.code.toByte() || buf[3] != '1'.code.toByte()) { conn.shutdown(); return }
        val op = u32(buf, 4).toInt()
        val token = String(buf, 8, 32, Charsets.US_ASCII).trimEnd('\u0000')
        val a1 = u32(buf, 40).toInt(); val a2 = u32(buf, 44).toInt(); val len = u32(buf, 48).toInt()
        if (len < 0 || CTL_HEAD + len > n) { conn.shutdown(); return }
        val data = buf.copyOfRange(CTL_HEAD, CTL_HEAD + len)
        val s = sockFor(token)
        val reply: Reply = if (s == null) err(ECONNRESET) else try {
            val f = CompletableFuture<Reply>()
            post { try { control(s, op, a1, a2, data, f) } catch (e: Throwable) { log("bluetooth: control $op: $e"); if (!f.isDone) f.complete(err(EIO)) } }
            f.get(75, TimeUnit.SECONDS)
        } catch (_: TimeoutException) { err(ETIMEDOUT) } catch (e: Exception) { err(EIO) }
        val out = ByteArray(8 + reply.data.size)
        le32(reply.ret.toLong() and 0xffffffffL).copyInto(out, 0)
        le32(reply.data.size.toLong()).copyInto(out, 4)
        reply.data.copyInto(out, 8)
        runCatching { conn.write(out) }
    }

    private fun control(s: Sock, op: Int, a1: Int, a2: Int, data: ByteArray, done: CompletableFuture<Reply>) {
        when (op) {
            OP_BIND -> done.complete(bind(s, data))
            OP_LISTEN -> done.complete(listen(s))
            OP_CONNECT -> connect(s, data, done)
            OP_SETOPT -> done.complete(setOpt(s, a1, a2, data))
            OP_GETOPT -> done.complete(getOpt(s, a1, a2, if (data.size >= 4) u32(data, 0).toInt() else 0))
            OP_NAME -> done.complete(name(s, a1 == 1))
            OP_IOCTL -> done.complete(ioctl(s, a1, a2, data))
            else -> done.complete(err(EINVAL))
        }
    }

    // ---- bind / listen / name / options ----------------------------------------------------------------------------

    private fun bind(s: Sock, a: ByteArray): Reply {
        if (s is HciSock) {
            if (a.size < 4) return err(EINVAL)
            val dev = u16(a, 2)
            if (a.size >= 6 && u16(a, 4) != 0) return err(EINVAL)        // the management channel: bluetoothd falls back to HCI commands
            if (dev != 0 && dev != HCI_DEV_NONE) return err(ENODEV)
            s.dev = dev
            return ok
        }
        s as ChanSock
        if (s.bound) return err(EINVAL)
        when (s.kind) {
            K_RFCOMM -> {
                if (a.size < 9) return err(EINVAL)
                val ch = a[8].toInt() and 255
                if (ch != 0 && boundChannel.containsKey(ch)) return err(EADDRINUSE)
                s.port = ch
                if (ch != 0) boundChannel[ch] = s
            }
            K_L2CAP, K_L2RAW -> {
                if (a.size < 4) return err(EINVAL)
                val psm = u16(a, 2)
                if (s.kind == K_L2CAP && psm != 0 && boundPsm.containsKey(psm)) return err(EADDRINUSE)
                s.port = psm
                if (s.kind == K_L2CAP && psm != 0) boundPsm[psm] = s
            }
            else -> {}
        }
        s.bound = true
        return ok
    }

    private fun listen(s: Sock): Reply {
        if (s !is ChanSock) return err(EOPNOTSUPP)
        if (s.connected || s.connecting || s.listening) return err(EINVAL)
        if (s.kind == K_L2RAW) return err(EOPNOTSUPP)
        if (s.kind == K_RFCOMM && s.port == 0) {
            val free = (1..30).firstOrNull { !boundChannel.containsKey(it) } ?: return err(EADDRINUSE)
            s.port = free; boundChannel[free] = s
        }
        if (s.kind == K_L2CAP && s.port == 0) {
            var psm = 0x1001
            while (boundPsm.containsKey(psm)) psm += 2
            s.port = psm; boundPsm[psm] = s
        }
        s.listening = true; s.bound = true
        if (s.kind == K_RFCOMM) discoverService(s, 0)
        return ok
    }

    private fun sockaddr(s: ChanSock, addr: String?, port: Int): ByteArray {
        val a = addr?.let { bdaddr(it) } ?: ByteArray(6)
        return when (s.kind) {
            K_RFCOMM -> ByteArray(10).also { le16(31).copyInto(it, 0); a.copyInto(it, 2); it[8] = port.toByte() }
            K_SCO -> ByteArray(8).also { le16(31).copyInto(it, 0); a.copyInto(it, 2) }
            else -> ByteArray(14).also { le16(31).copyInto(it, 0); le16(port).copyInto(it, 2); a.copyInto(it, 4) }
        }
    }

    private fun name(s: Sock, peerName: Boolean): Reply {
        if (s is HciSock) return if (peerName) err(ENOTCONN) else Reply(0, ByteArray(6).also { le16(31).copyInto(it, 0); le16(if (s.dev < 0) 0 else s.dev).copyInto(it, 2) })
        s as ChanSock
        if (peerName) return if (s.connected) Reply(0, sockaddr(s, s.peer, s.peerPort)) else err(ENOTCONN)
        return Reply(0, sockaddr(s, if (s.connected) adapterAddress else null, s.port))
    }

    private fun setOpt(s: Sock, level: Int, name: Int, d: ByteArray): Reply {
        if (s is HciSock) {
            if (level != 0) return err(ENOPROTOOPT)
            when (name) {
                1 -> s.dataDir = if (d.size >= 4) u32(d, 0).toInt() else 0
                3 -> s.timeStamp = if (d.size >= 4) u32(d, 0).toInt() else 0
                2 -> {
                    if (d.size < 14) return err(EINVAL)
                    s.typeMask = u32(d, 0); s.eventMask0 = u32(d, 4); s.eventMask1 = u32(d, 8); s.opcode = u16(d, 12)
                    if (s.dev == HCI_DEV_NONE) {}  // (the stack-internal events are told apart by the event code, see emitInternal)
                }
                else -> return err(ENOPROTOOPT)
            }
            return ok
        }
        s as ChanSock
        when (level) {
            274 -> when (name) {
                4 -> { if (d.isEmpty()) return err(EINVAL); val l = d[0].toInt() and 255; if (l !in 0..4) return err(EINVAL); s.level = l }
                7 -> s.defer = if (d.size >= 4) u32(d, 0).toInt() else (d.firstOrNull()?.toInt() ?: 0)
                8, 9 -> {}
                else -> return err(ENOPROTOOPT)
            }
            6 -> when (name) {
                1 -> if (d.size >= 12) {
                    s.omtu = u16(d, 0); s.imtu = u16(d, 2); s.flushTo = u16(d, 4); s.l2mode = d[6].toInt() and 255
                    s.fcs = d[7].toInt() and 255; s.maxTx = d[8].toInt() and 255; s.txWin = u16(d, 10)
                } else return err(EINVAL)
                3 -> s.lm = if (d.size >= 4) u32(d, 0).toInt() else return err(EINVAL)
                else -> return err(ENOPROTOOPT)
            }
            18 -> when (name) { 3 -> s.lm = if (d.size >= 4) u32(d, 0).toInt() else return err(EINVAL); else -> return err(ENOPROTOOPT) }
            17 -> {}
            else -> return err(ENOPROTOOPT)
        }
        return ok
    }

    private fun getOpt(s: Sock, level: Int, name: Int, max: Int): Reply {
        if (s is HciSock) {
            if (level != 0) return err(ENOPROTOOPT)
            return when (name) {
                1 -> Reply(0, le32(s.dataDir.toLong()))
                3 -> Reply(0, le32(s.timeStamp.toLong()))
                2 -> Reply(0, le32(s.typeMask) + le32(s.eventMask0) + le32(s.eventMask1) + le16(s.opcode))
                else -> err(ENOPROTOOPT)
            }
        }
        s as ChanSock
        val handle = s.acl?.handle ?: 0
        val cls = (classes[s.peer ?: ""] ?: 0x1f00)
        val conninfo = le16(handle) + byteArrayOf(cls.toByte(), (cls shr 8).toByte(), (cls shr 16).toByte())
        return when (level) {
            274 -> when (name) {
                4 -> Reply(0, byteArrayOf(s.level.toByte(), 16))
                7 -> Reply(0, le32(s.defer.toLong()))
                8, 9 -> Reply(0, le32(0))
                12 -> Reply(0, le16(s.omtu))
                13 -> Reply(0, le16(s.imtu))
                else -> err(ENOPROTOOPT)
            }
            6 -> when (name) {
                1 -> Reply(0, le16(s.omtu) + le16(s.imtu) + le16(s.flushTo) + byteArrayOf(s.l2mode.toByte(), s.fcs.toByte(), s.maxTx.toByte(), 0) + le16(s.txWin))
                2 -> if (s.connected) Reply(0, conninfo) else err(ENOTCONN)
                3 -> Reply(0, le32(s.lm.toLong()))
                else -> err(ENOPROTOOPT)
            }
            18 -> when (name) { 2 -> if (s.connected) Reply(0, conninfo) else err(ENOTCONN); 3 -> Reply(0, le32(s.lm.toLong())); else -> err(ENOPROTOOPT) }
            17 -> when (name) { 1 -> Reply(0, le16(64)); 2 -> if (s.connected) Reply(0, conninfo) else err(ENOTCONN); else -> err(ENOPROTOOPT) }
            else -> err(ENOPROTOOPT)
        }
    }

    // ---- ioctl ------------------------------------------------------------------------------------------------------

    private fun devFlags(): Int =
        if (!up) 0 else DEV_UP or DEV_RUNNING or (if (scanEnable and 2 != 0) DEV_PSCAN else 0) or (if (scanEnable and 1 != 0) DEV_ISCAN else 0) or
            (if (authEnable != 0) DEV_AUTH else 0) or (if (encryptEnable != 0) DEV_ENCRYPT else 0) or (if (inquiring) DEV_INQUIRY else 0)

    private fun ioctl(s: Sock, req: Int, arg: Int, d: ByteArray): Reply {
        val type = (req ushr 8) and 255
        val nr = req and 255
        if (type == 'B'.code) {
            // BNEP: bluetoothd's network plugin clears old connections at start; there never are any
            return if (nr == 0xd2 && d.size >= 8) Reply(0, d.copyOf().also { it[0] = 0; it[1] = 0; it[2] = 0; it[3] = 0 }) else err(EINVAL)
        }
        if (s !is HciSock) return err(ENOTTY)
        return when (nr) {
            0xc9 -> if (arg != 0) err(ENODEV) else powerOn()
            0xca -> if (arg != 0) err(ENODEV) else { if (up) powerOff(); ok }
            0xcb, 0xcc -> if (arg != 0) err(ENODEV) else ok
            0xd2 -> {
                if (d.size < 4) return err(EINVAL)
                val cap = u16(d, 0)
                val out = d.copyOf()
                if (cap < 1) return err(EINVAL)
                le16(1).copyInto(out, 0)
                if (out.size >= 12) { le16(0).copyInto(out, 4); le32(devFlags().toLong()).copyInto(out, 8) }
                Reply(0, out)
            }
            0xd3 -> {
                if (d.size < 92) return err(EINVAL)
                if (u16(d, 0) != 0) return err(ENODEV)
                val o = ByteArray(92)
                le16(0).copyInto(o, 0); "hci0".toByteArray().copyInto(o, 2); ownBdaddr.copyInto(o, 10)
                le32(devFlags().toLong()).copyInto(o, 16); o[20] = 3; FEATURES.copyInto(o, 21)
                le32(0xcc18).copyInto(o, 32); le32(linkPolicy.toLong()).copyInto(o, 36); le32(1).copyInto(o, 40)
                le16(1021).copyInto(o, 44); le16(8).copyInto(o, 46); le16(64).copyInto(o, 48); le16(8).copyInto(o, 50)
                Reply(0, o)
            }
            0xd4 -> {
                if (d.size < 4) return err(EINVAL)
                if (u16(d, 0) != 0) return err(ENODEV)
                val cap = u16(d, 2)
                val list = acls.values.take(cap)
                val o = d.copyOf()
                le16(list.size).copyInto(o, 2)
                list.forEachIndexed { i, a ->
                    val at = 4 + 16 * i
                    if (at + 16 <= o.size) {
                        le16(a.handle).copyInto(o, at); bdaddr(a.addr).copyInto(o, at + 2); o[at + 8] = 1; o[at + 9] = if (a.outgoing) 1 else 0
                        le16(1).copyInto(o, at + 10); le32(0).copyInto(o, at + 12)
                    }
                }
                Reply(0, o)
            }
            0xd5 -> {
                if (d.size < 24) return err(EINVAL)
                val a = acls[addrAt(d, 0)] ?: return err(ENOENT)
                val o = d.copyOf(); val at = 8
                le16(a.handle).copyInto(o, at); bdaddr(a.addr).copyInto(o, at + 2); o[at + 8] = 1; o[at + 9] = if (a.outgoing) 1 else 0
                le16(1).copyInto(o, at + 10); le32(0).copyInto(o, at + 12)
                Reply(0, o)
            }
            0xd7 -> {
                if (d.size < 7) return err(EINVAL)
                if (acls[addrAt(d, 0)] == null) return err(ENOENT)
                Reply(0, d.copyOf().also { it[6] = 0x05 })
            }
            0xdc, 0xdd, 0xde, 0xdf, 0xe0, 0xe1, 0xe2, 0xe3, 0xe4 -> {
                if (d.size < 8) return err(EINVAL)
                if (u16(d, 0) != 0) return err(ENODEV)
                val v = u32(d, 4).toInt()
                when (nr) { 0xdd -> scanEnable = v and 3; 0xde -> authEnable = v and 1; 0xdf -> encryptEnable = v and 1; 0xe1 -> linkPolicy = v and 0xffff }
                ok
            }
            0xe6, 0xe7 -> ok
            0xf0 -> { if (d.size < 10) err(EINVAL) else Reply(0, d.copyOf().also { it[9] = 0 }) }
            else -> err(EINVAL)
        }
    }

    private fun powerOn(): Reply {
        if (up) return err(EALREADY)
        if (!backend.enabled()) return err(EIO)
        up = true; scanEnable = 0; authEnable = 0; encryptEnable = 0; inquiryMode = 0; sspMode = 0
        localName = backend.adapterName().ifBlank { localName }
        emitInternal(3)
        log("bluetooth: hci0 up ($adapterAddress)")
        return ok
    }

    private fun powerOff() {
        if (!up) return
        stopInquiry(false)
        acls.values.toList().forEach { disconnectAcl(it, 0x16) }
        up = false; scanEnable = 0
        emitInternal(4)
        log("bluetooth: hci0 down")
    }

    // ---- HCI: events out, commands in ------------------------------------------------------------------------------

    private fun pass(s: HciSock, pkt: ByteArray): Boolean {
        if (s.dev < 0) return false
        val type = pkt[0].toInt() and 255
        if (s.typeMask and (1L shl (type and 31)) == 0L) return false
        if (type != 4) return true
        val code = pkt[1].toInt() and 255
        val bit = code and 63
        val mask = if (bit < 32) s.eventMask0 else s.eventMask1
        if (mask and (1L shl (bit and 31)) == 0L) return false
        if (s.opcode != 0) {
            if (code == EV_CMD_COMPLETE && pkt.size >= 7 && s.opcode != u16(pkt, 4)) return false
            if (code == EV_CMD_STATUS && pkt.size >= 7 && s.opcode != u16(pkt, 5)) return false
        }
        return true
    }

    private fun emit(code: Int, params: ByteArray) {
        val pkt = ByteArray(3 + params.size)
        pkt[0] = 4; pkt[1] = code.toByte(); pkt[2] = params.size.toByte(); params.copyInto(pkt, 3)
        for (s in hci.toList()) if (s.dev == 0 && pass(s, pkt)) s.post(pkt)
    }

    /** stack-internal device events (1 registered, 3 up, 4 down) go to sockets bound to no device in particular */
    private fun emitInternal(event: Int) {
        val params = le16(1) + le16(event) + le16(0)
        val pkt = ByteArray(3 + params.size)
        pkt[0] = 4; pkt[1] = EV_STACK_INTERNAL.toByte(); pkt[2] = params.size.toByte(); params.copyInto(pkt, 3)
        for (s in hci.toList()) if (s.dev == HCI_DEV_NONE && pass(s, pkt)) s.post(pkt)
    }

    private fun cc(op: Int, vararg data: ByteArray) { emit(EV_CMD_COMPLETE, byteArrayOf(1) + le16(op) + data.fold(EMPTY) { a, b -> a + b }) }
    private fun ccStatus(op: Int, status: Int = 0) = cc(op, byteArrayOf(status.toByte()))
    private fun cs(op: Int, status: Int = 0) { emit(EV_CMD_STATUS, byteArrayOf(status.toByte(), 1) + le16(op)) }

    private var traced = 0

    private fun hciWrite(s: HciSock, pkt: ByteArray) {
        if (pkt.size < 4 || pkt[0].toInt() != 1 || s.dev != 0 || !up) return
        val op = u16(pkt, 1)
        // (what a user-space stack asks of the chip is the first thing to look at when one misbehaves)
        if (s.kind == K_UART && traced < 400) { traced++; log("bluetooth: hci command 0x%04x (%d bytes)".format(op, pkt.size - 4)) }
        val plen = pkt[3].toInt() and 255
        if (pkt.size < 4 + plen) return
        command(op, pkt.copyOfRange(4, 4 + plen))
    }

    private fun opcode(ogf: Int, ocf: Int) = (ogf shl 10) or ocf

    private fun command(op: Int, p: ByteArray) {
        val ogf = op shr 10; val ocf = op and 0x3ff
        when (ogf) {
            1 -> linkControl(op, ocf, p)
            2 -> when (ocf) {
                0x0d -> cc(op, byteArrayOf(0), p.copyOf(2))                   // write link policy settings (handle)
                0x0f -> { if (p.size >= 2) linkPolicy = u16(p, 0); ccStatus(op) }
                0x09 -> cc(op, byteArrayOf(0), p.copyOf(2), byteArrayOf(0))
                else -> ccStatus(op)
            }
            3 -> hostControl(op, ocf, p)
            4 -> info(op, ocf, p)
            5 -> when (ocf) {
                0x05 -> cc(op, byteArrayOf(0), p.copyOf(2), byteArrayOf((-50).toByte()))
                0x01, 0x03 -> cc(op, byteArrayOf(0), p.copyOf(2), byteArrayOf(0))
                else -> ccStatus(op)
            }
            else -> ccStatus(op, if (ogf == 0x3f) 0 else 1)
        }
    }

    private fun info(op: Int, ocf: Int, p: ByteArray) {
        when (ocf) {
            0x01 -> cc(op, byteArrayOf(0, 4), le16(0x0100), byteArrayOf(4), le16(0x000f), le16(0x0100))      // HCI 2.1, LMP 2.1, Broadcom
            0x02 -> cc(op, byteArrayOf(0), ByteArray(64) { if (it < 25) 0xff.toByte() else 0 })
            0x03 -> cc(op, byteArrayOf(0), FEATURES)
            0x04 -> {
                val page = if (p.isNotEmpty()) p[0].toInt() and 255 else 0
                val f = when (page) { 0 -> FEATURES; 1 -> byteArrayOf(0x01, 0, 0, 0, 0, 0, 0, 0); else -> ByteArray(8) }
                cc(op, byteArrayOf(0, page.toByte(), 1), f)
            }
            0x05 -> cc(op, byteArrayOf(0), le16(1021), byteArrayOf(64), le16(8), le16(8))
            0x09 -> cc(op, byteArrayOf(0), ownBdaddr)
            else -> ccStatus(op, 1)
        }
    }

    private fun hostControl(op: Int, ocf: Int, p: ByteArray) {
        when (ocf) {
            0x01, 0x05, 0x16, 0x18, 0x1c, 0x1e, 0x26, 0x3a, 0x63, 0x6d, 0x2a, 0x47 -> ccStatus(op)
            0x03 -> { scanEnable = 0; inquiryMode = 0; ccStatus(op) }
            0x0d -> cc(op, byteArrayOf(0), le16(16), le16(0))
            0x12 -> { if (p.size >= 7 && p[6].toInt() == 0) removeKey(addrAt(p, 0)); cc(op, byteArrayOf(0), le16(1)) }
            0x13 -> { if (p.isNotEmpty()) localName = String(p, 0, p.indexOf(0).let { if (it < 0) p.size else it }, Charsets.UTF_8); ccStatus(op) }
            0x14 -> cc(op, byteArrayOf(0), ByteArray(248).also { localName.toByteArray().copyInto(it, 0, 0, minOf(247, localName.toByteArray().size)) })
            0x19 -> cc(op, byteArrayOf(0, scanEnable.toByte()))
            0x1a -> { if (p.isNotEmpty()) scanEnable = p[0].toInt() and 3; ccStatus(op) }
            0x1f -> cc(op, byteArrayOf(0, authEnable.toByte()))
            0x20 -> { if (p.isNotEmpty()) authEnable = p[0].toInt() and 1; ccStatus(op) }
            0x21 -> cc(op, byteArrayOf(0, encryptEnable.toByte()))
            0x22 -> { if (p.isNotEmpty()) encryptEnable = p[0].toInt() and 3; ccStatus(op) }
            0x23 -> cc(op, byteArrayOf(0), classOfDevice)
            0x24 -> { if (p.size >= 3) classOfDevice = p.copyOf(3); ccStatus(op) }
            0x25 -> cc(op, byteArrayOf(0), le16(0x0060))
            0x38 -> cc(op, byteArrayOf(0, 1))
            0x39 -> cc(op, byteArrayOf(0, 1, 0x33, 0x8b.toByte(), 0x9e.toByte()))
            0x44 -> cc(op, byteArrayOf(0, inquiryMode.toByte()))
            0x45 -> { if (p.isNotEmpty()) inquiryMode = p[0].toInt() and 3; ccStatus(op) }
            0x51 -> cc(op, byteArrayOf(0, 0), eir)
            0x52 -> { if (p.size >= 241) eir = p.copyOfRange(1, 241); ccStatus(op) }
            0x55 -> cc(op, byteArrayOf(0, sspMode.toByte()))
            0x56 -> { if (p.isNotEmpty()) sspMode = p[0].toInt() and 1; ccStatus(op) }
            0x57 -> cc(op, byteArrayOf(0), ByteArray(32))
            0x58 -> cc(op, byteArrayOf(0, 0))
            else -> ccStatus(op, 0)         // (a setting nobody here models: taken)
        }
    }

    private fun linkControl(op: Int, ocf: Int, p: ByteArray) {
        when (ocf) {
            0x01 -> startInquiry(op, p)
            0x02 -> { stopInquiry(false); ccStatus(op) }
            0x03 -> startPeriodic(op, p)
            0x04 -> { periodic?.cancel(false); periodic = null; stopInquiry(false); ccStatus(op) }
            0x05 -> {
                if (p.size < 6) return cs(op, 0x12)
                val addr = addrAt(p, 0)
                cs(op, 0)
                if (acls.containsKey(addr)) emit(EV_CONN_COMPLETE, byteArrayOf(0x0b) + le16(0) + p.copyOf(6) + byteArrayOf(1, 0))   // connection already exists
                else openAcl(addr, true) { }       // (an unreachable device is reported by openAcl itself)
            }
            0x06 -> {
                if (p.size < 3) return cs(op, 0x12)
                val a = acls.values.firstOrNull { it.handle == u16(p, 0) }
                if (a == null) { cs(op, 0x02); return }
                cs(op, 0)
                disconnectAcl(a, 0x16)
            }
            0x09 -> cs(op, 0)
            0x0a -> cs(op, 0)
            0x0b -> {            // link key request reply (addr, key)
                if (p.size < 22) return ccStatus(op, 0x12)
                val a = acls[addrAt(p, 0)]
                cc(op, byteArrayOf(0), p.copyOf(6))
                if (a != null && a.pairing == 1) finishAuth(a, 0)
            }
            0x0c -> {            // link key request negative reply
                if (p.size < 6) return ccStatus(op, 0x12)
                val a = acls[addrAt(p, 0)]
                cc(op, byteArrayOf(0), p.copyOf(6))
                if (a != null && a.pairing == 1) { a.pairing = 2; emit(EV_IO_CAP_REQ, p.copyOf(6)) }
            }
            0x0d -> {            // PIN code reply: pairing by PIN, the controller makes the key
                if (p.size < 6) return ccStatus(op, 0x12)
                val a = acls[addrAt(p, 0)]
                cc(op, byteArrayOf(0), p.copyOf(6))
                if (a != null && a.pairing != 0) hostBond(a.addr) { good ->
                    if (good) { emit(EV_LINK_KEY_NOTIFY, p.copyOf(6) + randomKey() + byteArrayOf(0)); finishAuth(a, 0) } else finishAuth(a, 0x06)
                }
            }
            0x0e -> { if (p.size < 6) return ccStatus(op, 0x12); val a = acls[addrAt(p, 0)]; cc(op, byteArrayOf(0), p.copyOf(6)); if (a != null && a.pairing != 0) finishAuth(a, 0x06) }
            0x11 -> {
                if (p.size < 2) return cs(op, 0x12)
                val a = acls.values.firstOrNull { it.handle == u16(p, 0) }
                if (a == null) { cs(op, 0x02); return }
                cs(op, 0)
                startAuth(a) { }
            }
            0x13 -> {
                if (p.size < 3) return cs(op, 0x12)
                val a = acls.values.firstOrNull { it.handle == u16(p, 0) }
                if (a == null) { cs(op, 0x02); return }
                cs(op, 0)
                emit(EV_ENCRYPT_CHANGE, byteArrayOf(0) + le16(a.handle) + byteArrayOf(p[2]))
            }
            0x19 -> {            // remote name request
                if (p.size < 6) return cs(op, 0x12)
                val addr = addrAt(p, 0)
                cs(op, 0)
                val n = names[addr]
                if (n.isNullOrEmpty() || !backend.visible(addr)) emit(EV_REMOTE_NAME, byteArrayOf(0x04) + p.copyOf(6) + ByteArray(248))
                else emit(EV_REMOTE_NAME, byteArrayOf(0) + p.copyOf(6) + ByteArray(248).also { n.toByteArray().copyInto(it, 0, 0, minOf(247, n.toByteArray().size)) })
            }
            0x1a -> cc(op, byteArrayOf(0), p.copyOf(6))
            0x1b -> { if (p.size < 2) return cs(op, 0x12); cs(op, 0); emit(EV_REMOTE_FEATURES, byteArrayOf(0) + p.copyOf(2) + FEATURES) }
            0x1c -> {
                if (p.size < 3) return cs(op, 0x12)
                cs(op, 0)
                val page = p[2].toInt() and 255
                emit(EV_REMOTE_EXT_FEATURES, byteArrayOf(0) + p.copyOf(2) + byteArrayOf(page.toByte(), 1) + if (page == 1) byteArrayOf(0x01, 0, 0, 0, 0, 0, 0, 0) else if (page == 0) FEATURES else ByteArray(8))
            }
            0x1d -> { if (p.size < 2) return cs(op, 0x12); cs(op, 0); emit(EV_REMOTE_VERSION, byteArrayOf(0) + p.copyOf(2) + byteArrayOf(4) + le16(0x000f) + le16(0x0100)) }
            0x2b -> {            // IO capability reply (addr, capability, oob, authentication)
                if (p.size < 9) return ccStatus(op, 0x12)
                val a = acls[addrAt(p, 0)]
                cc(op, byteArrayOf(0), p.copyOf(6))
                if (a != null && a.pairing == 2) {
                    a.localCap = p[6].toInt() and 255
                    a.pairing = 3
                    // the remote shows a number and asks yes / no, as most phones and watches do
                    emit(EV_IO_CAP_RSP, p.copyOf(6) + byteArrayOf(0x01, 0, 0x03))
                    a.passkey = random.nextInt(1_000_000)
                    emit(EV_USER_CONFIRM_REQ, p.copyOf(6) + le32(a.passkey.toLong()))
                }
            }
            0x2c -> {            // user confirmation reply
                if (p.size < 6) return ccStatus(op, 0x12)
                val a = acls[addrAt(p, 0)]
                cc(op, byteArrayOf(0), p.copyOf(6))
                if (a != null && a.pairing == 3) {
                    a.pairing = 4
                    hostBond(a.addr) { good ->
                        if (good) {
                            emit(EV_SSP_COMPLETE, byteArrayOf(0) + p.copyOf(6))
                            emit(EV_LINK_KEY_NOTIFY, p.copyOf(6) + randomKey() + byteArrayOf(if (a.localCap == 0x03) 0x04 else 0x05))
                            finishAuth(a, 0)
                        } else { emit(EV_SSP_COMPLETE, byteArrayOf(0x05) + p.copyOf(6)); finishAuth(a, 0x05) }
                    }
                }
            }
            0x2d, 0x2f -> {
                if (p.size < 6) return ccStatus(op, 0x12)
                val a = acls[addrAt(p, 0)]
                cc(op, byteArrayOf(0), p.copyOf(6))
                if (a != null && a.pairing != 0) { emit(EV_SSP_COMPLETE, byteArrayOf(0x05) + p.copyOf(6)); finishAuth(a, 0x05) }
            }
            0x2e -> { if (p.size < 10) return ccStatus(op, 0x12); cc(op, byteArrayOf(0), p.copyOf(6)) }
            0x34 -> {
                if (p.size < 7) return ccStatus(op, 0x12)
                val a = acls[addrAt(p, 0)]
                cc(op, byteArrayOf(0), p.copyOf(6))
                if (a != null && a.pairing != 0) { emit(EV_SSP_COMPLETE, byteArrayOf(0x18) + p.copyOf(6)); finishAuth(a, 0x18) }
            }
            0x33 -> cc(op, byteArrayOf(0), p.copyOf(6))
            else -> ccStatus(op, 1)
        }
    }

    private fun randomKey() = ByteArray(16).also { random.nextBytes(it) }

    private fun removeKey(addr: String) {
        val r = runCatching { backend.removeBond(addr) }.getOrDefault(P.ENODEV)
        if (r == P.OK) log("bluetooth: guest forgot $addr, the pairing is removed from the adapter")
    }

    // ---- the chip's serial port (Broadcom's btld) -------------------------------------------------------------------

    private fun attachUart(s: HciSock) {
        uart?.let { old -> if (old !== s) old.kill() }
        uart = s
        s.dev = 0; s.typeMask = 0xffffffffL; s.eventMask0 = 0xffffffffL; s.eventMask1 = 0xffffffffL; s.opcode = 0
        acls.values.toList().forEach { disconnectAcl(it, 0x16) }
        up = true; scanEnable = 0; authEnable = 0; encryptEnable = 0; inquiryMode = 0; sspMode = 0
        localName = backend.adapterName().ifBlank { localName }
        log("bluetooth: the chip's serial port is open ($adapterAddress)")
    }

    /** bytes of the UART (H4: a type byte, then a header and a payload); runs on the connection's reader thread */
    private fun uartRx(s: HciSock, buf: ByteArray, n: Int) {
        var b = s.rxbuf + buf.copyOf(n)
        while (b.isNotEmpty()) {
            val need = when (b[0].toInt()) {
                1 -> if (b.size >= 4) 4 + (b[3].toInt() and 255) else -1
                2 -> if (b.size >= 5) 5 + u16(b, 3) else -1
                3 -> if (b.size >= 4) 4 + (b[3].toInt() and 255) else -1
                else -> { b = b.copyOfRange(1, b.size); continue }          // not a packet start: resynchronise
            }
            if (need < 0 || b.size < need) break
            val pkt = b.copyOf(need)
            b = b.copyOfRange(need, b.size)
            post { if (uart === s) { if (pkt[0].toInt() == 1) hciWrite(s, pkt) else if (pkt[0].toInt() == 2) aclFromHost(pkt) } }
        }
        s.rxbuf = b
    }

    private fun aclFromHost(pkt: ByteArray) {
        if (pkt.size < 5) return
        val hf = u16(pkt, 1)
        val handle = hf and 0xfff
        emit(0x13, byteArrayOf(1) + le16(handle) + le16(1))                      // number of completed packets: the buffer is free again
        acls.values.firstOrNull { it.handle == handle }?.remote?.rx((hf shr 12) and 3, pkt.copyOfRange(5, pkt.size))
    }

    /** a complete L2CAP PDU for the host, cut into ACL packets of at most the buffer size reported in Read Buffer Size */
    private fun aclToHost(a: Acl, pdu: ByteArray) {
        val u = uart ?: return
        var off = 0
        while (off < pdu.size) {
            val n = minOf(1021, pdu.size - off)
            val flags = if (off == 0) 2 else 1
            u.post(byteArrayOf(2) + le16(a.handle or (flags shl 12)) + le16(n) + pdu.copyOfRange(off, off + n))
            off += n
        }
    }

    // ---- inquiry ----------------------------------------------------------------------------------------------------

    private fun startInquiry(op: Int, p: ByteArray) {
        if (p.size < 5) return cs(op, 0x12)
        if (inquiring) return cs(op, 0x0c)
        cs(op, 0)
        runInquiry((p[3].toInt() and 255).coerceIn(1, 12) * 1280L)
    }

    private fun startPeriodic(op: Int, p: ByteArray) {
        if (p.size < 9) return ccStatus(op, 0x12)
        ccStatus(op)
        val len = (p[7].toInt() and 255).coerceIn(1, 12) * 1280L
        val every = maxOf(u16(p, 2) * 1280L, len + 1000)
        periodic?.cancel(false)
        runInquiry(len)
        periodic = exec.scheduleWithFixedDelay({ try { if (!inquiring && up) runInquiry(len) } catch (e: Throwable) { log("bluetooth: periodic inquiry: $e") } }, every, every, TimeUnit.MILLISECONDS)
    }

    private fun runInquiry(ms: Long) {
        inquiring = true
        val ticket = ++inquiryTicket
        val seen = HashSet<String>()
        val status = if (!backend.classicSupported) P.ENODEV else runCatching {
            backend.startScan(true, false, object : BtScanListener {
                override fun onResult(device: BtDevice, rssi: Int, record: ByteArray) {
                    post { if (inquiring && ticket == inquiryTicket && device.kind and P.KIND_CLASSIC != 0 && seen.add(device.address.uppercase())) inquiryResult(device, rssi) }
                }
                override fun onDone() { post { if (inquiring && ticket == inquiryTicket) stopInquiry(true) } }
            })
        }.getOrDefault(P.EIO)
        if (status != P.OK) { post { if (ticket == inquiryTicket) stopInquiry(true) }; return }
        inquiryEnd?.cancel(false)
        inquiryEnd = exec.schedule({ try { if (inquiring && ticket == inquiryTicket) stopInquiry(true) } catch (e: Throwable) { log("bluetooth: inquiry: $e") } }, ms, TimeUnit.MILLISECONDS)
    }

    private fun stopInquiry(complete: Boolean) {
        val was = inquiring
        inquiring = false
        inquiryEnd?.cancel(false); inquiryEnd = null
        if (was) { runCatching { backend.stopScan() }; if (complete) emit(EV_INQUIRY_COMPLETE, byteArrayOf(0)) }
    }

    private fun inquiryResult(d: BtDevice, rssi: Int) {
        val addr = d.address.uppercase()
        if (d.name.isNotEmpty()) names[addr] = d.name
        val cod = if (d.deviceClass != 0) d.deviceClass else 0x1f00
        classes[addr] = cod
        val a = bdaddr(addr)
        val c = byteArrayOf(cod.toByte(), (cod shr 8).toByte(), (cod shr 16).toByte())
        val dbm = rssi.coerceIn(-127, 20).toByte()
        when (inquiryMode) {
            0 -> emit(EV_INQUIRY_RESULT, byteArrayOf(1) + a + byteArrayOf(1, 0, 0) + c + le16(0))
            1 -> emit(EV_INQUIRY_RSSI, byteArrayOf(1) + a + byteArrayOf(1, 0) + c + le16(0) + byteArrayOf(dbm))
            else -> {
                val e = ByteArray(240)
                val n = d.name.toByteArray(Charsets.UTF_8).let { if (it.size > 60) it.copyOf(60) else it }
                var at = 0
                if (n.isNotEmpty()) { e[0] = (n.size + 1).toByte(); e[1] = 0x09; n.copyInto(e, 2); at = 2 + n.size }
                emit(EV_EXT_INQUIRY, byteArrayOf(1) + a + byteArrayOf(1, 0) + c + le16(0) + byteArrayOf(dbm) + e)
            }
        }
    }

    // ---- links and pairing ------------------------------------------------------------------------------------------

    /** the ACL link to [addr]: made if there is none (the controller says "connection complete"), null when the device cannot be reached */
    private fun openAcl(addr: String, outgoing: Boolean, done: (Acl?) -> Unit) {
        acls[addr]?.let { it.idle?.cancel(false); it.idle = null; done(it); return }
        if (!up || !runCatching { backend.visible(addr) }.getOrDefault(false)) {
            emit(EV_CONN_COMPLETE, byteArrayOf(0x04) + le16(0) + bdaddr(addr) + byteArrayOf(1, 0))
            done(null); return
        }
        val a = Acl(addr, nextHandle++, outgoing)
        acls[addr] = a
        channelUuids.remove(addr)
        if (uart != null) a.remote = RemoteL2cap(addr, { servicesOf(addr) }, { pdu -> aclToHost(a, pdu) }, { svc, l, done ->
            backend.openSpp(addr, svc.uuid, false, l) { st, link -> done(st, link) }
        }, { r -> post(r) }, { ms, r -> if (!closed) exec.schedule({ try { r() } catch (e: Throwable) { log("bluetooth: $e") } }, ms, TimeUnit.MILLISECONDS) }, log)
        emit(EV_CONN_COMPLETE, byteArrayOf(0) + le16(a.handle) + bdaddr(addr) + byteArrayOf(1, 0))
        done(a)
    }

    private fun releaseAcl(a: Acl, user: ChanSock) {
        a.users.remove(user)
        if (a.users.isEmpty() && a.pairing == 0 && acls[a.addr] === a) {
            a.idle?.cancel(false)
            a.idle = exec.schedule({ try { if (a.users.isEmpty() && a.pairing == 0 && acls[a.addr] === a) disconnectAcl(a, 0x13) } catch (e: Throwable) { log("bluetooth: $e") } }, 3, TimeUnit.SECONDS)
        }
    }

    private fun disconnectAcl(a: Acl, reason: Int) {
        if (acls[a.addr] !== a) return
        acls.remove(a.addr)
        a.idle?.cancel(false); a.timeout?.cancel(false)
        a.remote?.close(); a.remote = null
        a.users.toList().forEach { it.kill() }
        a.users.clear()
        val w = a.waiters.toList(); a.waiters.clear(); a.pairing = 0
        emit(EV_DISCONN_COMPLETE, byteArrayOf(0) + le16(a.handle) + byteArrayOf(reason.toByte()))
        w.forEach { it(0x16) }
    }

    /** Authenticate the link (the guest's security level asks for it): a link key from bluetoothd, or pairing. [done] gets an HCI status. */
    private fun startAuth(a: Acl, done: (Int) -> Unit) {
        if (a.authed) { done(0); return }
        a.waiters += done
        if (a.pairing != 0) return
        a.pairing = 1
        a.timeout?.cancel(false)
        a.timeout = exec.schedule({ try { if (a.pairing != 0) { emit(EV_SSP_COMPLETE, byteArrayOf(0x22) + bdaddr(a.addr)); finishAuth(a, 0x22) } } catch (e: Throwable) { log("bluetooth: $e") } }, 60, TimeUnit.SECONDS)
        emit(EV_LINK_KEY_REQ, bdaddr(a.addr))
    }

    private fun finishAuth(a: Acl, status: Int) {
        a.timeout?.cancel(false); a.timeout = null
        a.pairing = 0
        emit(EV_AUTH_COMPLETE, byteArrayOf(status.toByte()) + le16(a.handle))
        if (status == 0) { a.authed = true; emit(EV_ENCRYPT_CHANGE, byteArrayOf(0) + le16(a.handle) + byteArrayOf(1)) }
        val w = a.waiters.toList(); a.waiters.clear()
        w.forEach { it(status) }
        if (uart == null && a.users.isEmpty() && acls[a.addr] === a) {
            a.idle?.cancel(false)
            a.idle = exec.schedule({ try { if (a.users.isEmpty() && a.pairing == 0 && acls[a.addr] === a) disconnectAcl(a, if (status == 0) 0x13 else 0x05) } catch (e: Throwable) { log("bluetooth: $e") } }, 2, TimeUnit.SECONDS)
        }
    }

    /** the adapter's side of a pairing the guest has agreed to: the pairing in the emulated adapter, or the phone's own dialog */
    private fun hostBond(addr: String, done: (Boolean) -> Unit) {
        val already = runCatching { backend.bonded().any { it.address.equals(addr, true) } }.getOrDefault(false)
        if (already) { done(true); return }
        bonding[addr] = done
        val r = runCatching { backend.createBond(addr) }.getOrDefault(P.EIO)
        if (r == P.EBUSY) {
            if (runCatching { backend.bonded().any { it.address.equals(addr, true) } }.getOrDefault(false)) { bonding.remove(addr); done(true) }
        } else if (r != P.OK) { bonding.remove(addr); done(false); return }
        exec.schedule({ try { bonding.remove(addr)?.invoke(false) } catch (e: Throwable) { log("bluetooth: $e") } }, 60, TimeUnit.SECONDS)
    }

    private fun bondEvent(addr: String, state: Int) {
        if (state == 12) bonding.remove(addr)?.invoke(true)
        else if (state == 10) bonding.remove(addr)?.invoke(false)
    }

    // ---- connect ----------------------------------------------------------------------------------------------------

    private fun needsAuth(s: ChanSock) = s.level >= 2 || s.lm and (0x02 or 0x04 or 0x20) != 0

    private fun fin(f: CompletableFuture<Reply>, r: Reply) { f.complete(r) }

    private fun connect(sock: Sock, a: ByteArray, done: CompletableFuture<Reply>) {
        if (sock !is ChanSock) return fin(done, err(EOPNOTSUPP))
        if (sock.connected) return fin(done, err(EISCONN))
        if (sock.connecting || sock.listening) return fin(done, err(EINVAL))
        val addr: String; val port: Int
        when (sock.kind) {
            K_RFCOMM -> { if (a.size < 9) return fin(done, err(EINVAL)); addr = addrAt(a, 2); port = a[8].toInt() and 255 }
            K_SCO -> { if (a.size < 8) return fin(done, err(EINVAL)); addr = addrAt(a, 2); port = 0 }
            K_L2CAP, K_L2RAW -> { if (a.size < 10) return fin(done, err(EINVAL)); addr = addrAt(a, 4); port = u16(a, 2) }
            else -> return fin(done, err(EOPNOTSUPP))
        }
        if (sock.kind == K_SCO) return fin(done, err(ECONNREFUSED))
        if (sock.kind == K_L2CAP && port != 1 && port != 0) return fin(done, err(ECONNREFUSED))   // only SDP is answered on L2CAP
        if (sock.kind == K_RFCOMM && port !in 1..30) return fin(done, err(ECONNREFUSED))
        sock.connecting = true
        var aborted = false
        sock.abortConnect = { aborted = true; if (!done.isDone) done.complete(err(ECONNABORTED)) }
        fun fail(e: Int) { sock.connecting = false; sock.abortConnect = null; if (!done.isDone) done.complete(err(e)) }
        openAcl(addr, true) { acl ->
            if (acl == null) return@openAcl fail(EHOSTDOWN)
            if (aborted || sock.dead) return@openAcl fail(ECONNABORTED)
            sock.acl = acl; acl.users += sock
            val proceed: (Int) -> Unit = { status: Int ->
                if (aborted || sock.dead) fail(ECONNABORTED)
                else if (status != 0) fail(if (status == 0x05 || status == 0x06 || status == 0x18) ECONNREFUSED else EHOSTDOWN)
                else when (sock.kind) {
                    K_L2RAW -> { sock.peer = addr; sock.connected = true; sock.connecting = false; sock.abortConnect = null; done.complete(ok) }
                    K_L2CAP -> {
                        sock.sdp = sdpRecords(addr)
                        sock.peer = addr; sock.peerPort = 1; sock.connected = true; sock.connecting = false; sock.abortConnect = null
                        done.complete(ok)
                    }
                    else -> connectRfcomm(sock, addr, port, done)
                }
            }
            if (sock.kind != K_L2CAP && needsAuth(sock)) startAuth(acl, proceed) else proceed(0)
        }
    }

    private fun servicesOf(addr: String): List<BtService> =
        channelUuids.getOrPut(addr) { runCatching { backend.services(addr) }.getOrDefault(emptyList()).take(30) }

    private fun sdpRecords(addr: String): List<Sdp.Record> =
        servicesOf(addr).mapIndexed { i, s -> Sdp.serialRecord(0x10000 + i, s.uuid, i + 1, s.name) }

    private fun connectRfcomm(sock: ChanSock, addr: String, channel: Int, done: CompletableFuture<Reply>) {
        val svc = servicesOf(addr).getOrNull(channel - 1)
        if (svc == null) { sock.connecting = false; sock.abortConnect = null; releaseAcl(sock.acl!!, sock); sock.acl = null; return fin(done, err(ECONNREFUSED)) }
        val secure = needsAuth(sock)
        val listener = object : BtSppListener {
            override fun onData(data: ByteArray) { sock.send(data) }
            override fun onClosed(reason: Int) { sock.kill() }
        }
        runCatching {
            backend.openSpp(addr, svc.uuid, secure, listener) { status, link ->
                post {
                    sock.connecting = false; sock.abortConnect = null
                    if (status == P.OK && link != null && !sock.dead) {
                        sock.link = link; sock.peer = addr; sock.peerPort = channel; sock.connected = true
                        done.complete(ok)
                    } else {
                        runCatching { link?.close() }
                        sock.acl?.let { releaseAcl(it, sock) }; sock.acl = null
                        done.complete(err(when (status) { P.ETIMEDOUT -> ETIMEDOUT; P.ENODEV -> EHOSTDOWN; P.EBUSY -> EBUSY; else -> ECONNREFUSED }))
                    }
                }
            }
        }.onFailure { sock.connecting = false; sock.abortConnect = null; done.complete(err(EIO)) }
    }

    // ---- data from the guest on a socket ---------------------------------------------------------------------------

    private fun chanWrite(s: ChanSock, buf: ByteArray, n: Int) {
        val sink = s.sink
        if (sink != null) { sink(buf.copyOf(n)); return }
        when (s.kind) {
            K_RFCOMM -> {
                val link = s.link ?: return
                var off = 0
                while (off < n && !s.dead) {
                    val len = minOf(n - off, P.MAX_SPP_WRITE)
                    var r = link.write(buf.copyOfRange(off, off + len))
                    var tries = 0
                    while (r == P.EAGAIN && !s.dead && tries++ < 3000) { Thread.sleep(10); r = link.write(buf.copyOfRange(off, off + len)) }
                    if (r != P.OK) { s.kill(); return }
                    off += len
                }
            }
            K_L2CAP -> {
                val records = s.sdp ?: return
                val rsp = Sdp.serve(buf.copyOf(n), records, minOf(s.imtu, s.omtu).coerceAtLeast(48))
                s.send(rsp)
            }
            else -> {}
        }
    }

    // ---- incoming connections: the guest's listening sockets -------------------------------------------------------

    /** Offer a connection to [listener]: the guest's accept() takes it with a new data connection that says [id]. */
    private fun offer(listener: ChanSock, peer: String, attach: (ChanSock) -> Unit, timeout: () -> Unit): Boolean {
        if (!listener.listening || listener.dead) return false
        val id = nextChild++
        val p = Pending(listener, peer, attach, timeout)
        pending[id] = p
        p.timer = exec.schedule({ try { pending.remove(id)?.timeout?.invoke() } catch (e: Throwable) { log("bluetooth: $e") } }, 20, TimeUnit.SECONDS)
        val sa = sockaddr(listener, peer, listener.port)
        listener.post(le32(id.toLong()) + le16(sa.size) + le16(0) + sa.copyOf(16))
        return true
    }

    /** the service an RFCOMM listener serves is what the guest's own SDP database says about its channel; the phone side listens for that UUID */
    private fun discoverService(l: ChanSock, attempt: Int) {
        if (attempt >= sdpRetryMs.size) { log("bluetooth: no service record for RFCOMM channel ${l.port}; nothing is offered to the host for it"); return }
        exec.schedule({ io.execute { try { discoverNow(l, attempt) } catch (e: Throwable) { log("bluetooth: service lookup: $e") } } }, sdpRetryMs[attempt], TimeUnit.MILLISECONDS)
    }

    private fun discoverNow(l: ChanSock, attempt: Int) {
        if (l.dead || closed) return
        val found = guestServices()?.firstOrNull { it.channel == l.port }
        if (found == null) { post { if (!l.dead) discoverService(l, attempt + 1) }; return }
        post {
            if (l.dead || l.listenLink != null) return@post
            val uuid = found.uuids.firstOrNull { u -> val v = (u.mostSignificantBits ushr 32).toInt(); !(hostMode && v != SPP_CLASS && (u.mostSignificantBits and 0xffffffffL) == 0x1000L && u.leastSignificantBits == -0x7fffff7fa064cb05L) && v !in NEVER_FORWARD }
            if (uuid == null) { log("bluetooth: RFCOMM channel ${l.port} (${found.name}) is a profile the host side does not take"); return@post }
            val link = runCatching {
                backend.listenSpp(found.name.ifEmpty { "Serial" }, uuid, false, object : BtAcceptListener {
                    override fun onAccepted(address: String, conn: BtAcceptedSpp) { post { incoming(l, address.uppercase(), conn) } }
                })
            }.getOrNull()
            if (link == null) { log("bluetooth: the adapter would not listen for ${found.name} ($uuid)"); return@post }
            l.listenLink = link
            log("bluetooth: guest RFCOMM channel ${l.port} serves ${found.name.ifEmpty { uuid.toString() }}")
        }
    }

    private fun incoming(l: ChanSock, address: String, conn: BtAcceptedSpp) {
        if (l.dead || !l.listening) { conn.reject(); return }
        openAcl(address, false) { acl ->
            if (acl == null) { conn.reject(); return@openAcl }
            val ok = offer(l, address, { child ->
                child.acl = acl; acl.users += child
                val link = conn.link(object : BtSppListener {
                    override fun onData(data: ByteArray) { child.send(data) }
                    override fun onClosed(reason: Int) { child.kill() }
                })
                child.link = link
                conn.begin()
            }, { conn.reject(); releaseAclIfIdle(acl) })
            if (!ok) { conn.reject(); releaseAclIfIdle(acl) }
        }
    }

    private fun releaseAclIfIdle(a: Acl) {
        if (a.users.isEmpty() && a.pairing == 0 && acls[a.addr] === a) {
            a.idle?.cancel(false)
            a.idle = exec.schedule({ try { if (a.users.isEmpty() && a.pairing == 0 && acls[a.addr] === a) disconnectAcl(a, 0x13) } catch (e: Throwable) { log("bluetooth: $e") } }, 3, TimeUnit.SECONDS)
        }
    }

    /** the guest's RFCOMM services, from bluetoothd's own SDP socket or, failing that, an L2CAP connection to its SDP listener; runs off the kernel thread */
    private fun guestServices(): List<Sdp.GuestService>? {
        guestSdp()?.let { c ->
            try {
                return Sdp.readRfcommServices { req ->
                    c.write(req)
                    val head = ByteArray(5)
                    if (!readFully(c, head, 5)) return@readRfcommServices null
                    val plen = ((head[3].toInt() and 255) shl 8) or (head[4].toInt() and 255)
                    val body = ByteArray(5 + plen)
                    head.copyInto(body)
                    if (!readFully(c, body, plen, 5)) null else body
                }
            } catch (_: Exception) { } finally { runCatching { c.shutdown() } }
        }
        // loopback through the guest's SDP listener (PSM 1)
        val inbox = LinkedBlockingQueue<ByteArray>()
        val ready = CompletableFuture<ChanSock?>()
        post {
            val l = boundPsm[1]
            if (l == null || !l.listening) ready.complete(null)
            else if (!offer(l, adapterAddress, { child -> child.sink = { b -> inbox.offer(b) }; ready.complete(child) }, { ready.complete(null) })) ready.complete(null)
        }
        val child = try { ready.get(10, TimeUnit.SECONDS) } catch (_: Exception) { null } ?: return null
        try {
            return Sdp.readRfcommServices { req -> child.send(req); inbox.poll(5, TimeUnit.SECONDS) }
        } finally { child.kill() }
    }

    private fun readFully(c: BtConn, b: ByteArray, n: Int, off: Int = 0): Boolean {
        var got = 0
        while (got < n) { val r = c.read(b, off + got, n - got); if (r < 0) return false; got += r }
        return true
    }
}
