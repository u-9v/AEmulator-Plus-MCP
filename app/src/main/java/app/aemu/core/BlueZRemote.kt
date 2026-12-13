/* Added for AEmulator Plus, 2026-12-09: the remote device's side of ACL data for a user-space Bluetooth stack. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.ByteArrayOutputStream
import app.aemu.core.BluetoothProtocol as P

/**
 * What a remote device does with the L2CAP packets of a stack that runs in user space and sends its own ACL data (Broadcom's btld): the
 * signalling channel, an SDP server that lists [services], and an RFCOMM acceptor whose channels are those services, backed by
 * [openSpp]. It only answers; connections are never started from here. All calls and callbacks are on the kernel thread
 * ([post] puts a callback from another thread there; [later] runs something on it after a delay).
 */
internal class RemoteL2cap(
    private val addr: String,
    private val services: () -> List<BtService>,
    /** a complete L2CAP PDU (length, channel, payload) for the host; the caller fragments it into ACL packets */
    private val sendPdu: (ByteArray) -> Unit,
    private val openSpp: (BtService, BtSppListener, (Int, BtSppLink?) -> Unit) -> Unit,
    private val post: (() -> Unit) -> Unit,
    private val later: (Long, () -> Unit) -> Unit,
    private val log: (String) -> Unit = {},
) {
    private class Chan(val ours: Int, val theirs: Int, val psm: Int) { var rfcomm: RemoteRfcomm? = null }

    private val chans = HashMap<Int, Chan>()
    private var nextCid = 0x40
    private var sigId = 1
    private var acc: ByteArrayOutputStream? = null
    private var need = 0
    private val mtu = 672

    private fun le16(b: ByteArray, at: Int) = (b[at].toInt() and 255) or ((b[at + 1].toInt() and 255) shl 8)
    private fun w16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())

    /** one ACL packet's payload from the host; [pb] is the packet boundary flag (1 = continuation) */
    fun rx(pb: Int, data: ByteArray) {
        if (pb == 1) {
            val a = acc ?: return
            a.write(data)
            if (a.size() >= need) { val full = a.toByteArray(); acc = null; pdu(full.copyOf(need)) }
            return
        }
        acc = null
        if (data.size < 4) return
        need = le16(data, 0) + 4
        if (data.size >= need) pdu(data.copyOf(need)) else acc = ByteArrayOutputStream().also { it.write(data) }
    }

    fun close() { chans.values.forEach { it.rfcomm?.close() }; chans.clear() }

    private fun send(cid: Int, payload: ByteArray) = sendPdu(w16(payload.size) + w16(cid) + payload)

    private fun signal(code: Int, id: Int, data: ByteArray) = send(1, byteArrayOf(code.toByte(), id.toByte()) + w16(data.size) + data)

    private fun pdu(b: ByteArray) {
        val cid = le16(b, 2)
        val payload = b.copyOfRange(4, b.size)
        if (cid == 1) signaling(payload)
        else if (cid >= 0x40) chans[cid]?.let { c -> data(c, payload) }
    }

    private fun signaling(p: ByteArray) {
        var at = 0
        while (at + 4 <= p.size) {
            val code = p[at].toInt() and 255
            val id = p[at + 1].toInt() and 255
            val len = le16(p, at + 2)
            if (at + 4 + len > p.size) return
            val d = p.copyOfRange(at + 4, at + 4 + len)
            at += 4 + len
            when (code) {
                0x02 -> if (d.size >= 4) connectReq(id, le16(d, 0), le16(d, 2))
                0x04 -> if (d.size >= 4) configReq(id, le16(d, 0), d)
                0x05 -> {}                                                 // their answer to our configuration
                0x06 -> if (d.size >= 4) disconnectReq(id, le16(d, 0), le16(d, 2))
                0x08 -> signal(0x09, id, d)
                0x0a -> if (d.size >= 2) infoReq(id, le16(d, 0))
                0x01, 0x03, 0x07, 0x09, 0x0b -> {}
                else -> signal(0x01, id, w16(0))                           // command not understood
            }
        }
    }

    private fun connectReq(id: Int, psm: Int, scid: Int) {
        if (psm != 1 && psm != 3) { log("bluetooth: l2cap: PSM $psm refused for $addr"); signal(0x03, id, w16(0) + w16(scid) + w16(2) + w16(0)); return }   // PSM not supported
        val c = Chan(nextCid++, scid, psm)
        chans[c.ours] = c
        if (psm == 3) c.rfcomm = RemoteRfcomm(services, { sdu -> send(c.theirs, sdu) }, openSpp, post, later, log)
        signal(0x03, id, w16(c.ours) + w16(scid) + w16(0) + w16(0))
        signal(0x04, sigId++ and 255, w16(c.theirs) + w16(0) + byteArrayOf(1, 2) + w16(mtu))      // our configuration: MTU
    }

    private fun configReq(id: Int, dcid: Int, d: ByteArray) {
        val c = chans[dcid]
        if (c == null) { signal(0x01, id, w16(2) + w16(dcid) + w16(0)); return }
        signal(0x05, id, w16(c.theirs) + w16(0) + w16(0))                   // success, everything they asked for taken as it is
    }

    private fun disconnectReq(id: Int, dcid: Int, scid: Int) {
        val c = chans.remove(dcid)
        signal(0x07, id, w16(dcid) + w16(scid))
        c?.rfcomm?.close()
    }

    private fun infoReq(id: Int, type: Int) {
        when (type) {
            2 -> signal(0x0b, id, w16(2) + w16(0) + ByteArray(4))                                 // extended features: none
            3 -> signal(0x0b, id, w16(3) + w16(0) + byteArrayOf(0x02, 0, 0, 0, 0, 0, 0, 0))       // fixed channels: signalling
            else -> signal(0x0b, id, w16(type) + w16(1))                                          // not supported
        }
    }

    private fun data(c: Chan, payload: ByteArray) {
        when (c.psm) {
            1 -> {
                val records = services().take(30).mapIndexed { i, s -> Sdp.serialRecord(0x10000 + i, s.uuid, i + 1, s.name) }
                send(c.theirs, Sdp.serve(payload, records, mtu))
            }
            3 -> c.rfcomm?.rx(payload)
        }
    }
}

/** The acceptor side of an RFCOMM multiplexer: DLCI 0 control, one data link per serial service (channel n = the n-th service). */
internal class RemoteRfcomm(
    private val services: () -> List<BtService>,
    private val sendSdu: (ByteArray) -> Unit,
    private val openSpp: (BtService, BtSppListener, (Int, BtSppLink?) -> Unit) -> Unit,
    private val post: (() -> Unit) -> Unit,
    private val later: (Long, () -> Unit) -> Unit,
    private val log: (String) -> Unit,
) {
    private class Dlc(val dlci: Int) {
        var cfc = false
        var mtu = 127
        var txCredits = 0
        var link: BtSppLink? = null
        var opening = false
        var open = false
        val toGuest = ArrayDeque<ByteArray>()      // service -> stack, waiting for credits
        val toLink = ArrayDeque<ByteArray>()       // stack -> service, waiting for the link to take it
        var draining = false
    }

    private val dlcs = HashMap<Int, Dlc>()
    private var muxUp = false
    private var closed = false

    companion object {
        const val SABM = 0x2f; const val UA = 0x63; const val DM = 0x0f; const val DISC = 0x43; const val UIH = 0xef
        const val INITIAL_CREDITS = 7

        private val crcTable = IntArray(256).also { t ->
            for (i in 0 until 256) { var c = i; repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0xe0 else c ushr 1 }; t[i] = c }
        }

        fun fcs(b: ByteArray, from: Int, to: Int): Int {
            var f = 0xff
            for (i in from until to) f = crcTable[f xor (b[i].toInt() and 255)]
            return 0xff - f
        }

        /** a frame: [cr] is the command/response bit of the address, [credit] -1 for none */
        fun frame(dlci: Int, ctrl: Int, cr: Int, info: ByteArray, credit: Int = -1): ByteArray {
            val out = ByteArrayOutputStream()
            out.write((dlci shl 2) or (cr shl 1) or 1)
            out.write(ctrl)
            if (info.size < 128) out.write((info.size shl 1) or 1) else { out.write((info.size and 0x7f) shl 1); out.write(info.size shr 7) }
            val headLen = out.size()
            if (credit >= 0) out.write(credit)
            out.write(info)
            val head = out.toByteArray()
            val uih = (ctrl and 0xef) == UIH
            out.write(fcs(head, 0, if (uih) 2 else headLen))
            return out.toByteArray()
        }
    }

    fun close() {
        closed = true
        dlcs.values.forEach { runCatching { it.link?.close() }; it.link = null }
        dlcs.clear()
    }

    fun rx(b: ByteArray) {
        if (closed || b.size < 4) return
        val dlci = (b[0].toInt() and 255) shr 2
        val ctrl = b[1].toInt() and 255
        val pf = ctrl and 0x10 != 0
        val type = ctrl and 0xef
        val l0 = b[2].toInt() and 255
        val hdr: Int
        val len: Int
        if (l0 and 1 != 0) { hdr = 3; len = l0 shr 1 } else { if (b.size < 5) return; hdr = 4; len = (l0 shr 1) or ((b[3].toInt() and 255) shl 7) }
        if (b.size < hdr + 1) return
        val end = b.size - 1                       // the FCS is last
        when (type) {
            SABM -> sabm(dlci, pf)
            DISC -> disc(dlci, pf)
            UA, DM -> {}
            UIH -> {
                var at = hdr
                val d = dlcs[dlci]
                var credits = -1
                if (dlci != 0 && pf && d != null && d.cfc && at < end) { credits = b[at].toInt() and 255; at++ }
                val info = b.copyOfRange(at, maxOf(at, minOf(end, at + len)))
                if (dlci == 0) mcc(info) else if (d != null) uih(d, info, credits)
            }
        }
    }

    private fun resp(dlci: Int, ctrl: Int, pf: Boolean) = sendSdu(frame(dlci, ctrl or (if (pf) 0x10 else 0), 1, ByteArray(0)))

    private fun sabm(dlci: Int, pf: Boolean) {
        if (dlci == 0) { muxUp = true; resp(0, UA, pf); return }
        if (!muxUp) { resp(dlci, DM, pf); return }
        val d = dlcs[dlci]
        if (d != null && d.open) { resp(dlci, UA, pf); return }
        if (d != null && d.opening) return
        val svc = services().getOrNull((dlci shr 1) - 1)
        if (svc == null) { resp(dlci, DM, pf); return }
        val dlc = d ?: Dlc(dlci).also { dlcs[dlci] = it }
        dlc.opening = true
        openSpp(svc, object : BtSppListener {
            override fun onData(data: ByteArray) { post { toGuest(dlc, data) } }
            override fun onClosed(reason: Int) { post { if (dlcs[dlci] === dlc && dlc.open) { dlc.link = null; dlc.open = false; dlcs.remove(dlci); sendSdu(frame(dlci, DISC or 0x10, 0, ByteArray(0))) } } }
        }) { status, link ->
            post {
                dlc.opening = false
                if (closed || dlcs[dlci] !== dlc) { runCatching { link?.close() }; return@post }
                if (status == P.OK && link != null) {
                    dlc.link = link; dlc.open = true
                    resp(dlci, UA, pf)
                    sendMsc(dlci)
                    flushToGuest(dlc)
                } else { dlcs.remove(dlci); resp(dlci, DM, pf) }
            }
        }
    }

    private fun disc(dlci: Int, pf: Boolean) {
        resp(dlci, UA, pf)
        if (dlci == 0) { dlcs.values.forEach { runCatching { it.link?.close() } }; dlcs.clear(); muxUp = false; return }
        dlcs.remove(dlci)?.let { runCatching { it.link?.close() }; it.link = null }
    }

    private fun sendMcc(type: Int, cr: Int, value: ByteArray) {
        val info = byteArrayOf(((type shl 2) or (cr shl 1) or 1).toByte(), ((value.size shl 1) or 1).toByte()) + value
        sendSdu(frame(0, UIH, 0, info))
    }

    private fun sendMsc(dlci: Int) = sendMcc(0x38, 1, byteArrayOf(((dlci shl 2) or 3).toByte(), 0x8d.toByte()))

    private fun mcc(info: ByteArray) {
        var at = 0
        while (at + 2 <= info.size) {
            val t = info[at].toInt() and 255
            val l0 = info[at + 1].toInt() and 255
            var vlen = l0 shr 1
            var h = 2
            if (l0 and 1 == 0) { if (at + 3 > info.size) return; vlen = vlen or ((info[at + 2].toInt() and 255) shl 7); h = 3 }
            if (at + h + vlen > info.size) return
            val v = info.copyOfRange(at + h, at + h + vlen)
            at += h + vlen
            val type = t shr 2
            val isCommand = t and 2 != 0
            if (!isCommand) continue
            when (type) {
                0x20 -> pn(v)
                0x38 -> sendMcc(0x38, 0, v)                                 // modem status: acknowledged as it is
                0x24 -> sendMcc(0x24, 0, if (v.size == 1) v + byteArrayOf(0x03, 0x03, 0, 0x11, 0x13, 0, 0) else v)   // port settings: 9600 8N1, or as asked
                0x08 -> sendMcc(0x08, 0, v)                                 // test: echoed
                0x28, 0x18 -> {}                                            // aggregate flow control: ignored
                else -> sendMcc(0x04, 0, byteArrayOf(t.toByte()))           // not supported
            }
        }
    }

    private fun pn(v: ByteArray) {
        if (v.size < 8) return
        val dlci = v[0].toInt() and 0x3f
        val cl = (v[1].toInt() and 255) shr 4
        val mtu = (v[4].toInt() and 255) or ((v[5].toInt() and 255) shl 8)
        val d = dlcs.getOrPut(dlci) { Dlc(dlci) }
        d.mtu = mtu.coerceIn(23, 1000)
        d.cfc = cl == 0xf
        if (d.cfc) d.txCredits = v[7].toInt() and 255
        val out = v.copyOf()
        out[1] = (if (d.cfc) 0xe0 else 0).toByte()
        out[4] = d.mtu.toByte(); out[5] = (d.mtu shr 8).toByte()
        out[7] = (if (d.cfc) INITIAL_CREDITS else 0).toByte()
        sendMcc(0x20, 0, out)
    }

    private fun uih(d: Dlc, data: ByteArray, credits: Int) {
        if (credits > 0) { d.txCredits += credits; flushToGuest(d) }
        if (data.isEmpty()) return
        d.toLink += data
        drainToLink(d)
        if (d.cfc) sendSdu(frame(d.dlci, UIH or 0x10, 0, ByteArray(0), 1))           // give the credit back
    }

    private fun drainToLink(d: Dlc) {
        if (d.draining) return
        d.draining = true
        while (true) {
            val chunk = d.toLink.firstOrNull() ?: break
            val link = d.link ?: break
            val r = link.write(chunk)
            if (r == P.EAGAIN) { d.draining = false; later(10) { drainToLink(d) }; return }
            d.toLink.removeFirst()
            if (r != P.OK) { link.close(); d.link = null; break }
        }
        d.draining = false
    }

    private fun toGuest(d: Dlc, data: ByteArray) {
        var off = 0
        while (off < data.size) { val n = minOf(d.mtu, data.size - off); d.toGuest += data.copyOfRange(off, off + n); off += n }
        flushToGuest(d)
    }

    private fun flushToGuest(d: Dlc) {
        if (!d.open) return
        while (d.toGuest.isNotEmpty() && (!d.cfc || d.txCredits > 0)) {
            sendSdu(frame(d.dlci, UIH, 0, d.toGuest.removeFirst()))
            if (d.cfc) d.txCredits--
        }
    }
}
