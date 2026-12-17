/* Added for AEmulator Plus (2026-12-09): Inter-VM communication mesh (WiFi Direct, NFC, Call, SMS). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import app.aemu.core.BluetoothProtocol as P

/** Peer info exchanged between running VMs. */
data class InterVmPeer(
    val slot: Int,
    val vmId: String,
    val label: String,
    val phoneNum: String,
    val p2pAddress: String,
    val p2pName: String,
    val autoRouteEnabled: Boolean = true,
)

interface InterVmHandler {
    fun onCall(srcSlot: Int, callerNum: String): Boolean
    fun onSms(srcSlot: Int, fromNum: String, body: String): Boolean
    fun onNfcTag(srcSlot: Int, uid: ByteArray, ndef: ByteArray)
    fun onNfcBeam(srcSlot: Int, ndef: ByteArray)
    fun onWfdPeerAnnounce(srcSlot: Int, peer: InterVmPeer)
}

object InterVmOp {
    const val HELLO = 1
    const val CATALOG = 2
    const val CALL = 3
    const val SMS = 4
    const val NFC_TAG = 5
    const val NFC_BEAM = 6
    const val WFD_ANNOUNCE = 7
    const val WFD_CONNECT = 8
    const val WFD_DATA = 9
    const val RESP = 0x7F
}

/**
 * Inter-VM communication mesh connecting VMs that run at the same time.
 * Over abstract local sockets, VMs exchange catalog info and route Call, SMS, NFC, and Wi-Fi Direct interactions.
 */
class InterVmMesh internal constructor(
    val slot: Int,
    val vmId: String,
    val label: String,
    val phoneNum: String = "+1000000000$slot",
    val autoRouteEnabled: Boolean = true,
    internal val transport: MeshTransport = AndroidMeshTransport(),
    private val meshNames: (Int) -> String = { "aemu.intervm.$it" },
    private val handler: InterVmHandler,
    private val log: (String) -> Unit = {},
    private val retryMs: Long = 2000,
    private val slots: Int = VmSlots.COUNT,
) {
    val p2pAddress: String = "02:15:5d:ae:00:0${slot + 1}"
    val p2pName: String = "AEmulator-VM-$slot"

    private val peers = ConcurrentHashMap<Int, PeerConn>()
    @Volatile private var running = false
    private var server: MeshServer? = null
    private var timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "intervm-mesh").apply { isDaemon = true } }
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "intervm-mesh-io").apply { isDaemon = true } }

    @Synchronized fun start() {
        if (running) return
        running = true
        if (timer.isShutdown) timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "intervm-mesh").apply { isDaemon = true } }
        val s = transport.listen(meshNames(slot))
        server = s
        if (s == null) log("intervm: mesh socket for slot $slot unavailable")
        else pool.execute {
            while (running) {
                val stream = s.accept() ?: break
                pool.execute { PeerConn(stream, initiator = false, slot = -1).run() }
            }
        }
        timer.scheduleWithFixedDelay({ try { connectLower() } catch (_: Exception) {} }, 0, retryMs, TimeUnit.MILLISECONDS)
    }

    @Synchronized fun stop() {
        if (!running) return
        running = false
        server?.close(); server = null
        timer.shutdownNow()
        peers.values.toList().forEach { it.close() }
        peers.clear()
    }

    fun peers(): List<InterVmPeer> = peers.values.mapNotNull { it.peerInfo }.sortedBy { it.slot }

    fun findPeerByNumber(targetNumber: String): InterVmPeer? {
        val targetDigits = targetNumber.filter(Char::isDigit)
        if (targetDigits.isEmpty()) return null
        return peers().firstOrNull { peer ->
            if (!peer.autoRouteEnabled) return@firstOrNull false
            val peerDigits = peer.phoneNum.filter(Char::isDigit)
            peerDigits.isNotEmpty() && (peerDigits == targetDigits || peerDigits.endsWith(targetDigits) || targetDigits.endsWith(peerDigits))
        }
    }

    fun routeOutgoingCall(dialNumber: String): Boolean {
        if (!autoRouteEnabled) return false
        val peer = findPeerByNumber(dialNumber) ?: return false
        return sendCall(peer.slot, phoneNum.ifBlank { "+1000000000$slot" })
    }

    fun routeOutgoingSms(destNumber: String, body: String): Boolean {
        if (!autoRouteEnabled) return false
        val peer = findPeerByNumber(destNumber) ?: return false
        return sendSms(peer.slot, phoneNum.ifBlank { "+1000000000$slot" }, body)
    }

    fun sendCall(targetSlot: Int, callerNum: String): Boolean {
        val conn = peers[targetSlot] ?: return false
        val latch = java.util.concurrent.CountDownLatch(1)
        var ok = false
        conn.request(InterVmOp.CALL, BtWriter().string(callerNum).build()) { status, _ ->
            ok = (status == P.OK)
            latch.countDown()
        }
        runCatching { latch.await(5000, TimeUnit.MILLISECONDS) }
        return ok
    }

    fun sendSms(targetSlot: Int, fromNum: String, bodyText: String): Boolean {
        val conn = peers[targetSlot] ?: return false
        val latch = java.util.concurrent.CountDownLatch(1)
        var ok = false
        conn.request(InterVmOp.SMS, BtWriter().string(fromNum).string(bodyText).build()) { status, _ ->
            ok = (status == P.OK)
            latch.countDown()
        }
        runCatching { latch.await(5000, TimeUnit.MILLISECONDS) }
        return ok
    }

    fun sendNfcTag(targetSlot: Int, uid: ByteArray, ndef: ByteArray): Boolean {
        val targetConns = if (targetSlot >= 0) listOfNotNull(peers[targetSlot]) else peers.values.toList()
        if (targetConns.isEmpty()) return false
        var anySent = false
        for (c in targetConns) {
            if (c.send(InterVmOp.NFC_TAG, 0, BtWriter().blob8(uid).blob32(ndef).build())) {
                anySent = true
            }
        }
        return anySent
    }

    fun sendNfcBeam(targetSlot: Int, ndef: ByteArray): Boolean {
        val targetConns = if (targetSlot >= 0) listOfNotNull(peers[targetSlot]) else peers.values.toList()
        if (targetConns.isEmpty()) return false
        var anySent = false
        for (c in targetConns) {
            if (c.send(InterVmOp.NFC_BEAM, 0, BtWriter().blob32(ndef).build())) {
                anySent = true
            }
        }
        return anySent
    }

    fun announceWfd() {
        val payload = encodePeer(myPeerInfo())
        peers.values.forEach { it.send(InterVmOp.WFD_ANNOUNCE, 0, payload) }
    }

    private fun myPeerInfo() = InterVmPeer(slot, vmId, label, phoneNum, p2pAddress, p2pName, autoRouteEnabled)

    private fun connectLower() {
        for (s in 0 until minOf(slot, slots)) {
            if (!running) return
            if (peers.containsKey(s)) continue
            val stream = transport.connect(meshNames(s)) ?: continue
            pool.execute { PeerConn(stream, initiator = true, slot = s).run() }
        }
    }

    private inner class PeerConn(private val stream: MeshStream, private val initiator: Boolean, @Volatile var slot: Int) {
        @Volatile var peerInfo: InterVmPeer? = null
        @Volatile private var closed = false
        private val ids = AtomicInteger(if (initiator) -1 else 0)
        private val reqs = AtomicInteger(1)
        private val pending = ConcurrentHashMap<Int, (Int, BtReader) -> Unit>()

        fun newId(): Int = ids.addAndGet(2)

        fun send(op: Int, id: Int, payload: ByteArray): Boolean {
            if (closed) return false
            return try {
                val frame = P.encode(P.Frame(op, id, payload))
                synchronized(stream.output) { stream.output.write(frame); stream.output.flush() }
                true
            } catch (_: Exception) {
                close()
                false
            }
        }

        fun request(op: Int, payload: ByteArray, then: (Int, BtReader) -> Unit) {
            val id = reqs.getAndIncrement() and 0x7fffffff
            pending[id] = then
            if (!send(op, id, payload)) {
                pending.remove(id)?.invoke(P.ENOTCONN, BtReader(ByteArray(0)))
                return
            }
            try {
                timer.schedule({ pending.remove(id)?.invoke(P.ETIMEDOUT, BtReader(ByteArray(0))) }, 10_000L, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {}
        }

        private fun reply(id: Int, status: Int) {
            send(InterVmOp.RESP, id, BtWriter().i32(status).build())
        }

        fun run() {
            try {
                send(InterVmOp.HELLO, 0, encodePeer(myPeerInfo()))
                val input: InputStream = stream.input
                while (running && !closed) {
                    val f = P.read(input) ?: break
                    val r = BtReader(f.payload)
                    when (f.op) {
                        InterVmOp.HELLO -> {
                            val peer = decodePeer(r)
                            slot = peer.slot
                            peerInfo = peer
                            peers[slot] = this
                            log("intervm: VM slot ${peer.slot} (${peer.label}) connected")
                            handler.onWfdPeerAnnounce(peer.slot, peer)
                        }
                        InterVmOp.CALL -> {
                            val caller = r.string()
                            val ok = handler.onCall(slot, caller)
                            if (f.id != 0) reply(f.id, if (ok) P.OK else P.EIO)
                        }
                        InterVmOp.SMS -> {
                            val from = r.string()
                            val body = r.string()
                            val ok = handler.onSms(slot, from, body)
                            if (f.id != 0) reply(f.id, if (ok) P.OK else P.EIO)
                        }
                        InterVmOp.NFC_TAG -> {
                            val uid = r.blob8()
                            val ndef = r.blob32() ?: ByteArray(0)
                            handler.onNfcTag(slot, uid, ndef)
                            if (f.id != 0) reply(f.id, P.OK)
                        }
                        InterVmOp.NFC_BEAM -> {
                            val ndef = r.blob32() ?: ByteArray(0)
                            handler.onNfcBeam(slot, ndef)
                            if (f.id != 0) reply(f.id, P.OK)
                        }
                        InterVmOp.WFD_ANNOUNCE -> {
                            val peer = decodePeer(r)
                            handler.onWfdPeerAnnounce(peer.slot, peer)
                            if (f.id != 0) reply(f.id, P.OK)
                        }
                        InterVmOp.RESP -> {
                            val st = r.i32()
                            pending.remove(f.id)?.invoke(st, r)
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                close()
            }
        }

        fun close() {
            if (closed) return
            closed = true
            if (slot >= 0 && peers[slot] === this) {
                peers.remove(slot)
                log("intervm: VM slot $slot disconnected")
            }
            runCatching { stream.close() }
        }
    }

    private fun encodePeer(p: InterVmPeer): ByteArray =
        BtWriter()
            .u8(p.slot)
            .string(p.vmId)
            .string(p.label)
            .string(p.phoneNum)
            .string(p.p2pAddress)
            .string(p.p2pName)
            .u8(if (p.autoRouteEnabled) 1 else 0)
            .build()

    private fun decodePeer(r: BtReader): InterVmPeer =
        InterVmPeer(
            slot = r.u8(),
            vmId = r.string(),
            label = r.string(),
            phoneNum = r.string(),
            p2pAddress = r.string(),
            p2pName = r.string(),
            autoRouteEnabled = if (r.remaining > 0) r.u8() != 0 else true,
        )
}
