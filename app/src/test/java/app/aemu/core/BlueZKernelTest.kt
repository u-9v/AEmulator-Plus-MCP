/* Added for AEmulator Plus, 2026-12-09: the guest-side Bluetooth stacks (BlueZ 4 sockets, Broadcom btld serial port) against a guest played by the test. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.util.UUID
import java.util.concurrent.*
import app.aemu.core.BluetoothProtocol as P

private class BzPipe : BtConn {
    // kernel side of one connection: reads what the guest wrote, writes what the guest will read
    val toKernel = LinkedBlockingQueue<ByteArray>()
    val toGuest = LinkedBlockingQueue<ByteArray>()
    @Volatile var closed = false
    val END = ByteArray(0)
    var pending: ByteArray? = null
    override fun read(buf: ByteArray, off: Int, len: Int): Int {
        val p = pending ?: toKernel.take().also { if (it === END) return -1 }
        val n = minOf(len, p.size)
        p.copyInto(buf, off, 0, n)
        pending = if (n < p.size) p.copyOfRange(n, p.size) else null
        return n
    }
    override fun write(data: ByteArray, off: Int, len: Int) { toGuest.put(data.copyOfRange(off, off + len)) }
    override fun shutdown() { closed = true; toKernel.put(END); toGuest.put(END) }
    // guest side
    fun gwrite(b: ByteArray) { toKernel.put(b) }
    fun gread(ms: Long = 3000): ByteArray? = toGuest.poll(ms, TimeUnit.MILLISECONDS)
    fun gclose() { toKernel.put(END) }
}

private class BzFakeBackend : BtBackend {
    override val classicSupported = true
    override val leSupported = false
    override fun enabled() = true
    override fun adapterName() = "Test phone"
    override fun adapterAddress() = "02:AE:4D:00:00:01"
    val bondedSet = HashSet<String>()
    override fun bonded() = bondedSet.map { BtDevice(it, "x", 1, 0) }
    var scanListener: BtScanListener? = null
    override fun startScan(classic: Boolean, le: Boolean, listener: BtScanListener): Int {
        scanListener = listener
        listener.onResult(BtDevice("AA:BB:CC:DD:EE:01", "Speaker", 1, 0x240404), -50, ByteArray(0))
        listener.onResult(BtDevice("AA:BB:CC:DD:EE:02", "LE thing", 2, 0), -60, ByteArray(0))
        return P.OK
    }
    override fun stopScan() {}
    class Link(val sent: LinkedBlockingQueue<ByteArray>) : BtSppLink { override fun write(data: ByteArray): Int { sent.put(data); return P.OK }; override fun close() {} }
    val sent = LinkedBlockingQueue<ByteArray>()
    var lastOpen: Triple<String, UUID, Boolean>? = null
    var sppListener: BtSppListener? = null
    override fun openSpp(address: String, uuid: UUID, secure: Boolean, listener: BtSppListener, done: (Int, BtSppLink?) -> Unit) {
        lastOpen = Triple(address, uuid, secure); sppListener = listener; done(P.OK, Link(sent))
    }
    override fun openGatt(address: String, listener: BtGattListener): BtGattLink? = null
    var bondAsked = 0
    var events: BtEvents? = null
    override fun createBond(address: String): Int { bondAsked++; Thread { Thread.sleep(100); bondedSet += address; events?.bondChanged(address, 12, 11) }.start(); return P.OK }
    override fun attachEvents(sink: BtEvents?) { events = sink }
    override fun visible(address: String) = address.startsWith("AA:BB")
    var listenUuid: UUID? = null
    var acceptor: BtAcceptListener? = null
    override fun listenSpp(name: String, uuid: UUID, secure: Boolean, listener: BtAcceptListener): BtListenLink? { listenUuid = uuid; acceptor = listener; return object : BtListenLink { override fun close() {} } }
    override fun services(address: String) = listOf(BtService(UUID.fromString(BtUuid.SPP), "Serial Port"), BtService(UUID.fromString("fa87c0d0-afac-11de-8a39-0800200c9a66"), "Chat"))
}

private fun bzLe16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
private fun bzLe32(v: Long) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
private fun bzBd(a: String) = a.split(':').map { it.toInt(16).toByte() }.reversed().toByteArray()
private var fails = 0
private fun check(name: String, cond: Boolean) { println((if (cond) "ok   " else "FAIL ") + name); if (!cond) fails++ }

private class BzGuest(val k: BlueZKernel, val kind: Int) {
    val pipe = BzPipe()
    val token = "aemubt$kind-0000${seq++}-00000000"
    init {
        val hello = ByteArray(40); "ABT1".toByteArray().copyInto(hello); hello[4] = kind.toByte(); token.toByteArray().copyInto(hello, 12)
        pipe.gwrite(hello)
        Thread { k.serveData(pipe, kind == 4 || kind == 7) }.apply { isDaemon = true; start() }
    }
    fun ctl(op: Int, a1: Int = 0, a2: Int = 0, data: ByteArray = ByteArray(0)): Pair<Int, ByteArray> {
        val c = BzPipe()
        val req = ByteArray(52 + data.size); "BTC1".toByteArray().copyInto(req); bzLe32(op.toLong()).copyInto(req, 4); token.toByteArray().copyInto(req, 8)
        bzLe32(a1.toLong() and 0xffffffffL).copyInto(req, 40); bzLe32(a2.toLong()).copyInto(req, 44); bzLe32(data.size.toLong()).copyInto(req, 48); data.copyInto(req, 52)
        c.gwrite(req)
        val t = Thread { k.serveControl(c) }.apply { isDaemon = true; start() }
        val r = c.gread(90000)!!
        val ret = (r[0].toInt() and 255) or ((r[1].toInt() and 255) shl 8) or ((r[2].toInt() and 255) shl 16) or (r[3].toInt() shl 24)
        val n = (r[4].toInt() and 255) or ((r[5].toInt() and 255) shl 8)
        return ret to r.copyOfRange(8, 8 + n)
    }
    companion object { var seq = 0 }
    fun filterAll() = ctl(4, 0, 2, bzLe32(0xffffffff) + bzLe32(0xffffffff) + bzLe32(0xffffffff) + bzLe16(0))
    fun hciBind(dev: Int) = ctl(1, 0, 0, bzLe16(31) + bzLe16(dev) + bzLe16(0))
    fun cmd(op: Int, params: ByteArray = ByteArray(0)) = pipe.gwrite(byteArrayOf(1) + bzLe16(op) + byteArrayOf(params.size.toByte()) + params)
    fun events(until: (ByteArray) -> Boolean, ms: Long = 4000): List<ByteArray> {
        val out = ArrayList<ByteArray>(); val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { val p = pipe.gread(200) ?: continue; out += p; if (until(p)) break }
        return out
    }
    fun ev(code: Int, ms: Long = 4000) = events({ it.size > 1 && (it[1].toInt() and 255) == code }, ms).lastOrNull()?.takeIf { it.size > 1 && (it[1].toInt() and 255) == code }
}

private fun scenario(): Int {
    val be = BzFakeBackend()
    // the guest's own SDP: channel 3 serves a custom UUID
    val U = UUID.fromString("0000abcd-0000-1000-8000-00805f9b34fb")
    val guestRecords = listOf(Sdp.serialRecord(0x10001, U, 3, "MyService"), Sdp.serialRecord(0x10002, BtUuid.short(0x111f), 10, "HFAG"))
    val k = BlueZKernel(be, { println("  [log] $it") }, guestSdp = {
        val c = BzPipe()
        Thread {
            val buf = ByteArray(2000)
            while (true) { val n = runCatching { c.toKernel.take() }.getOrNull() ?: break; if (n.isEmpty()) break; c.toGuest.put(Sdp.serve(n, guestRecords)) }
        }.apply { isDaemon = true; start() }
        object : BtConn {
            var pend: ByteArray? = null
            override fun read(buf: ByteArray, off: Int, len: Int): Int {
                val p = pend ?: c.toGuest.take()
                val n = minOf(len, p.size); p.copyInto(buf, off, 0, n); pend = if (n < p.size) p.copyOfRange(n, p.size) else null; return n }
            override fun write(data: ByteArray, off: Int, len: Int) { c.toKernel.put(data.copyOfRange(off, off + len)) }
            override fun shutdown() { c.toKernel.put(ByteArray(0)) }
        }
    }, sdpRetryMs = listOf(50, 100))
    be.attachEvents(k.events)

    // --- bluedroid: HCIDEVUP through an unbound raw socket
    val bd0 = BzGuest(k, 1)
    check("bluedroid devlist", bd0.ctl(7, 0x800448d2.toInt(), 0, bzLe16(4) + ByteArray(34)).second.let { (it[0].toInt() == 1) })
    val info0 = bd0.ctl(7, 0x800448d3.toInt(), 0, bzLe16(0) + ByteArray(90)).second
    check("devinfo down: name hci0, flags 0", String(info0, 2, 4) == "hci0" && info0[16].toInt() == 0)
    // bluetoothd's stack-internal socket
    val si = BzGuest(k, 1); si.hciBind(0xffff); si.ctl(4, 0, 2, bzLe32(0xffffffff) + bzLe32(0xffffffff) + bzLe32(0xffffffff) + bzLe16(0))
    check("devup", bd0.ctl(7, 0x400448c9, 0).first == 0)
    check("devup again EALREADY", bd0.ctl(7, 0x400448c9, 0).first == -114)
    val sip = si.pipe.gread(1000)
    check("stack internal dev up event", sip != null && (sip[1].toInt() and 255) == 0xfd && sip[5].toInt() == 3)
    val info1 = bd0.ctl(7, 0x800448d3.toInt(), 0, bzLe16(0) + ByteArray(90)).second
    check("devinfo up flags", (info1[16].toInt() and 5) == 5)
    check("bdaddr in devinfo", info1[10].toInt() and 255 == 0x01 && info1[15].toInt() == 0x02)

    // --- bluetoothd on hci0
    val h = BzGuest(k, 1)
    check("bind dev0", h.hciBind(0).first == 0)
    check("bind mgmt channel refused", BzGuest(k, 1).ctl(1, 0, 0, bzLe16(31) + bzLe16(0xffff) + bzLe16(1)).first == -22)
    h.filterAll()
    h.cmd(0x1003)  // read local features
    val f = h.ev(0x0e)!!
    check("cc read local features", f[4].toInt() == 0x03 && f[5].toInt() == 0x10 && f[6].toInt() == 0 && (f[13].toInt() and 255) == 0x59)
    h.cmd(0x1009); val ba = h.ev(0x0e)!!
    check("read bdaddr", (ba[7].toInt() and 255) == 0x01 && ba[12].toInt() == 0x02)
    h.cmd(0x0c56, byteArrayOf(1)); check("write ssp ok", h.ev(0x0e)!![6].toInt() == 0)
    h.cmd(0x0c45, byteArrayOf(2)); h.ev(0x0e)
    h.cmd(0x0c1a, byteArrayOf(3)); h.ev(0x0e)
    val info2 = bd0.ctl(7, 0x800448d3.toInt(), 0, bzLe16(0) + ByteArray(90)).second
    check("scan flags PSCAN|ISCAN", (info2[16].toInt() and 0x18) == 0x18)
    h.cmd(0x0c14); val nm = h.ev(0x0e)!!; check("read local name", String(nm, 7, 10) == "Test phone")
    h.cmd(0x1c35 and 0 or 0x1f2f); h.ev(0x0e)  // unknown OGF 7: no crash

    // --- inquiry, extended result mode
    h.cmd(0x0401, byteArrayOf(0x33, 0x8b.toByte(), 0x9e.toByte(), 1, 0))
    val evs = h.events({ (it[1].toInt() and 255) == 0x01 }, 4000)
    check("inquiry status first", (evs[0][1].toInt() and 255) == 0x0f && evs[0][3].toInt() == 0)
    val ext = evs.filter { (it[1].toInt() and 255) == 0x2f }
    check("one classic result (LE skipped)", ext.size == 1)
    check("EIR carries the name", ext[0].let { String(it, 3 + 1 + 6 + 2 + 3 + 2 + 1 + 2, 7) } == "Speaker")
    check("inquiry complete", evs.last()[1].toInt() and 255 == 0x01)

    // --- remote name request
    h.cmd(0x0419, bzBd("AA:BB:CC:DD:EE:01") + byteArrayOf(1, 0, 0, 0))
    val rn = h.ev(0x07)!!; check("remote name", rn[3].toInt() == 0 && String(rn, 10, 7) == "Speaker")

    // --- bonding through a raw L2CAP socket (security high)
    val l2raw = BzGuest(k, 3)
    check("set BT_SECURITY high", l2raw.ctl(4, 274, 4, byteArrayOf(3, 0)).first == 0)
    val addrL2 = bzLe16(31) + bzLe16(0) + bzBd("AA:BB:CC:DD:EE:01") + bzLe16(0)
    val cf = CompletableFuture<Pair<Int, ByteArray>>()
    Thread { cf.complete(l2raw.ctl(3, 0, 0, addrL2)) }.start()
    check("conn complete", h.ev(0x03)!![3].toInt() == 0)
    val lkr = h.ev(0x17); check("link key request", lkr != null)
    h.cmd(0x040c, bzBd("AA:BB:CC:DD:EE:01"))      // link key negative reply
    check("io capability request", h.ev(0x31) != null)
    h.cmd(0x042b, bzBd("AA:BB:CC:DD:EE:01") + byteArrayOf(1, 0, 3))
    check("io capability response", h.ev(0x32) != null)
    val uc = h.ev(0x33); check("user confirmation request", uc != null)
    h.cmd(0x042c, bzBd("AA:BB:CC:DD:EE:01"))      // confirm
    check("ssp complete ok", h.ev(0x36)!![3].toInt() == 0)
    check("link key notify", h.ev(0x18) != null)
    check("auth complete ok", h.ev(0x06)!![3].toInt() == 0)
    check("connect returns 0", cf.get(5, TimeUnit.SECONDS).first == 0)
    check("backend asked to bond", be.bondAsked == 1)

    // --- SDP browse over L2CAP PSM 1
    val sdpS = BzGuest(k, 2)
    val c2 = sdpS.ctl(3, 0, 0, bzLe16(31) + bzLe16(1) + bzBd("AA:BB:CC:DD:EE:01") + bzLe16(0))
    check("sdp connect", c2.first == 0)
    val body = Sdp.encode(Sdp.DSeq(listOf(Sdp.DUuid(Sdp.PUBLIC_BROWSE)))) + byteArrayOf(0xff.toByte(), 0xff.toByte()) + Sdp.encode(Sdp.DSeq(listOf(Sdp.DUint(0xffffL, 4)))) + byteArrayOf(0)
    sdpS.pipe.gwrite(byteArrayOf(6, 0, 1, (body.size shr 8).toByte(), body.size.toByte()) + body)
    val rsp = sdpS.pipe.gread()!!
    check("sdp response id", rsp[0].toInt() == 7)
    val svcs = Sdp.readRfcommServices { req -> Sdp.serve(req, (0..1).map { i -> val s = be.services("x")[i]; Sdp.serialRecord(0x10000 + i, s.uuid, i + 1, s.name) }) }!!
    check("two serial services, channels 1 and 2", svcs.size == 2 && svcs[0].channel == 1 && svcs[1].channel == 2 && svcs[1].name == "Chat")

    // --- RFCOMM client: channel 2 is the chat UUID
    val rf = BzGuest(k, 4)
    rf.ctl(4, 18, 3, bzLe32(0x02))
    val rc = rf.ctl(3, 0, 0, bzLe16(31) + bzBd("AA:BB:CC:DD:EE:01") + byteArrayOf(2, 0))
    check("rfcomm connect ok", rc.first == 0)
    check("openSpp got the chat uuid, secure", be.lastOpen?.second == UUID.fromString("fa87c0d0-afac-11de-8a39-0800200c9a66") && be.lastOpen?.third == true)
    rf.pipe.gwrite("hello".toByteArray())
    check("guest bytes reach the link", String(be.sent.poll(2, TimeUnit.SECONDS) ?: ByteArray(0)) == "hello")
    be.sppListener!!.onData("pong".toByteArray())
    check("link bytes reach the guest", String(rf.pipe.gread() ?: ByteArray(0)) == "pong")
    val peer = rf.ctl(6, 1)
    check("getpeername = rfcomm sockaddr", peer.second.size == 10 && peer.second[8].toInt() == 2)
    check("rfcomm to a missing channel refused", BzGuest(k, 4).ctl(3, 0, 0, bzLe16(31) + bzBd("AA:BB:CC:DD:EE:01") + byteArrayOf(9, 0)).first == -111)
    check("unreachable device: EHOSTDOWN", BzGuest(k, 4).ctl(3, 0, 0, bzLe16(31) + bzBd("11:22:33:44:55:66") + byteArrayOf(1, 0)).first == -112)
    be.sppListener!!.onClosed(0)
    check("remote close ends the guest socket", generateSequence { rf.pipe.gread(500) }.take(3).any { it.isEmpty() })

    // --- RFCOMM server on channel 3: the service comes from the guest's SDP
    val ls = BzGuest(k, 4)
    check("bind ch3", ls.ctl(1, 0, 0, bzLe16(31) + ByteArray(6) + byteArrayOf(3, 0)).first == 0)
    check("bind ch3 again: EADDRINUSE", BzGuest(k, 4).ctl(1, 0, 0, bzLe16(31) + ByteArray(6) + byteArrayOf(3, 0)).first == -98)
    check("listen", ls.ctl(2).first == 0)
    Thread.sleep(800)
    check("phone side listens for the guest's UUID", be.listenUuid == U)
    be.acceptor!!.onAccepted("AA:BB:CC:DD:EE:01", object : BtAcceptedSpp {
        override fun link(listener: BtSppListener): BtSppLink { be.sppListener = listener; return BzFakeBackend.Link(be.sent) }
        override fun begin() { be.sppListener!!.onData("hi guest".toByteArray()) }
        override fun reject() { println("  rejected!") }
    })
    val tok = ls.pipe.gread()!!
    check("accept record, 10-byte rfcomm address", tok.size >= 8 + 10 && tok[4].toInt() == 10 && tok[8 + 8].toInt() == 3)
    val id = (tok[0].toInt() and 255)
    val child = BzPipe()
    val hello = ByteArray(40); "ABT1".toByteArray().copyInto(hello); hello[4] = 4; hello[8] = id.toByte(); "aemubt4-child".toByteArray().copyInto(hello, 12)
    child.gwrite(hello)
    Thread { k.serveData(child, true) }.apply { isDaemon = true; start() }
    check("incoming data reaches the accepted socket", String(child.gread() ?: ByteArray(0)) == "hi guest")
    child.gwrite("reply".toByteArray())
    check("accepted socket writes reach the link", String(be.sent.poll(2, TimeUnit.SECONDS) ?: ByteArray(0)) == "reply")

    // --- HCI down
    check("devdown", bd0.ctl(7, 0x400448ca, 0).first == 0)
    val down = generateSequence { si.pipe.gread(500) }.take(5).firstOrNull { it.size > 5 && it[5].toInt() == 4 }
    check("stack internal dev down event", down != null)
    k.close()


    // ================= Broadcom btld: the chip's serial port =================
    val be2 = BzFakeBackend()
    val k2 = BlueZKernel(be2, { println("  [log] $it") }, sdpRetryMs = listOf(50))
    be2.attachEvents(k2.events)
    fun h4(op: Int, p: ByteArray = ByteArray(0)) = byteArrayOf(1) + bzLe16(op) + byteArrayOf(p.size.toByte()) + p
    fun aclp(h: Int, pdu: ByteArray) = byteArrayOf(2) + bzLe16(h or (2 shl 12)) + bzLe16(pdu.size) + pdu
    fun l2(cid: Int, payload: ByteArray) = bzLe16(payload.size) + bzLe16(cid) + payload
    val u = BzGuest(k2, 7)
    val seen = ArrayList<ByteArray>()
    fun next(ms: Long = 3000, pred: (ByteArray) -> Boolean): ByteArray? {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { val p = u.pipe.gread(200) ?: continue; seen += p; if (pred(p)) return p }
        return null
    }
    fun evt(code: Int) = next { it[0].toInt() == 4 && (it[1].toInt() and 255) == code }
    Thread.sleep(200)
    val info3 = BzGuest(k2, 1).ctl(7, 0x800448d3.toInt(), 0, bzLe16(0) + ByteArray(90)).second
    check("uart: hci0 is up once the port is open", (info3[16].toInt() and 1) == 1)
    u.pipe.gwrite(h4(0x0c03)); val rs = evt(0x0e)
    check("uart: reset answered as an H4 event", rs != null && rs[0].toInt() == 4 && rs[4].toInt() == 3 && rs[5].toInt() == 0x0c)
    u.pipe.gwrite(h4(0xfc4c, ByteArray(8)) + h4(0x1001)); evt(0x0e); val ver = evt(0x0e)
    check("uart: vendor command acknowledged, two commands in one write both answered", ver != null && ver[4].toInt() == 1 && ver[5].toInt() == 0x10)
    u.pipe.gwrite(h4(0x0c45, byteArrayOf(2))); evt(0x0e)
    u.pipe.gwrite(h4(0x0401, byteArrayOf(0x33, 0x8b.toByte(), 0x9e.toByte(), 1, 0)))
    check("uart: inquiry result arrives", evt(0x2f) != null)
    evt(0x01)
    val dev = bzBd("AA:BB:CC:DD:EE:01")
    u.pipe.gwrite(h4(0x0405, dev + byteArrayOf(0x18, 0xcc.toByte(), 1, 0, 0, 1)))
    val cc = evt(0x03)!!
    val handle = (cc[4].toInt() and 255) or ((cc[5].toInt() and 255) shl 8)
    check("uart: connection complete with a handle", cc[3].toInt() == 0 && handle > 0)
    fun sig(code: Int, id: Int, d: ByteArray) = u.pipe.gwrite(aclp(handle, l2(1, byteArrayOf(code.toByte(), id.toByte()) + bzLe16(d.size) + d)))
    fun aclPayload(p: ByteArray, cid: Int) = if (p[0].toInt() == 2 && p.size > 9 && ((p[7].toInt() and 255) or ((p[8].toInt() and 255) shl 8)) == cid) p.copyOfRange(9, p.size) else null
    sig(0x0a, 1, bzLe16(3))
    val ir = next { aclPayload(it, 1)?.get(0)?.toInt() == 0x0b }
    check("l2cap: info request answered (fixed channels)", ir != null)
    sig(0x02, 2, bzLe16(1) + bzLe16(0x41))
    val cr = next { aclPayload(it, 1)?.get(0)?.toInt() == 0x03 }!!
    val dcidSdp = (cr[13].toInt() and 255) or ((cr[14].toInt() and 255) shl 8)
    check("l2cap: SDP channel accepted", dcidSdp == 0x40 && cr[17].toInt() == 0)
    val cfgReq = next { aclPayload(it, 1)?.get(0)?.toInt() == 0x04 }!!
    sig(0x05, cfgReq[10].toInt() and 255, bzLe16(0x41) + bzLe16(0) + bzLe16(0))      // accept ours
    sig(0x04, 3, bzLe16(dcidSdp) + bzLe16(0))                                      // their (empty) configuration
    check("l2cap: configuration answered", next { aclPayload(it, 1)?.get(0)?.toInt() == 0x05 } != null)
    val sdpServices = Sdp.readRfcommServices { req ->
        u.pipe.gwrite(aclp(handle, l2(dcidSdp, req)))
        next { aclPayload(it, 0x41) != null }?.let { aclPayload(it, 0x41) }
    }
    check("sdp over ACL: both services", sdpServices != null && sdpServices.size == 2 && sdpServices[1].name == "Chat")
    check("number of completed packets events flow back", seen.any { it[0].toInt() == 4 && (it[1].toInt() and 255) == 0x13 })

    sig(0x02, 4, bzLe16(3) + bzLe16(0x42))
    val cr3 = next { aclPayload(it, 1)?.get(0)?.toInt() == 0x03 && (it[13].toInt() and 255) != 0x40 }!!
    val dcidRf = (cr3[13].toInt() and 255) or ((cr3[14].toInt() and 255) shl 8)
    next { aclPayload(it, 1)?.get(0)?.toInt() == 0x04 }
    sig(0x04, 5, bzLe16(dcidRf) + bzLe16(0))
    fun rf(frame: ByteArray) = u.pipe.gwrite(aclp(handle, l2(dcidRf, frame)))
    fun rfIn(pred: (ByteArray) -> Boolean): ByteArray? = next { val d = aclPayload(it, 0x42); d != null && pred(d) }?.let { aclPayload(it, 0x42) }
    rf(RemoteRfcomm.frame(0, RemoteRfcomm.SABM or 0x10, 1, ByteArray(0)))
    val ua0 = rfIn { true }
    check("rfcomm: multiplexer UA", ua0 != null && (ua0[1].toInt() and 0xef) == RemoteRfcomm.UA)
    val pnv = byteArrayOf(4, 0xf0.toByte(), 0, 0, 0x4a, 0x01, 0, 5)
    rf(RemoteRfcomm.frame(0, RemoteRfcomm.UIH, 1, byteArrayOf(0x83.toByte(), 0x11) + pnv))
    val pnr = rfIn { true }!!
    check("rfcomm: PN answered with credit-based flow, 7 credits", pnr[3].toInt() and 255 == 0x81 && (pnr[6].toInt() and 255) == 0xe0 && (pnr[12].toInt() and 255) == 7)
    rf(RemoteRfcomm.frame(4, RemoteRfcomm.SABM or 0x10, 1, ByteArray(0)))
    val ua4 = rfIn { true }
    check("rfcomm: DLCI 4 (channel 2) opens, UA", ua4 != null && (ua4[0].toInt() and 255) shr 2 == 4 && (ua4[1].toInt() and 0xef) == RemoteRfcomm.UA)
    val msc = rfIn { true }
    check("rfcomm: we send our modem status", msc != null && (msc[3].toInt() and 255) == 0xe3)
    check("rfcomm: the chat service's UUID was opened", be2.lastOpen?.second == UUID.fromString("fa87c0d0-afac-11de-8a39-0800200c9a66"))
    rf(RemoteRfcomm.frame(0, RemoteRfcomm.UIH, 1, byteArrayOf(0xe1.toByte(), 5, 0x11, 0x8d.toByte())))
    rf(RemoteRfcomm.frame(4, RemoteRfcomm.UIH or 0x10, 1, "hello".toByteArray(), 3))
    check("rfcomm: data reaches the link", String(be2.sent.poll(2, TimeUnit.SECONDS) ?: ByteArray(0)) == "hello")
    val credit = rfIn { true }
    check("rfcomm: the credit is given back", credit != null && (credit[1].toInt() and 0x10) != 0)
    be2.sppListener!!.onData("pong".toByteArray())
    val dat = rfIn { true }
    check("rfcomm: link data reaches the stack as UIH", dat != null && String(dat, dat.size - 5, 4) == "pong")
    rf(RemoteRfcomm.frame(4, RemoteRfcomm.DISC or 0x10, 1, ByteArray(0)))
    check("rfcomm: DISC answered", rfIn { true } != null)
    sig(0x06, 6, bzLe16(dcidRf) + bzLe16(0x42))
    u.pipe.gwrite(h4(0x0406, bzLe16(handle) + byteArrayOf(0x13)))
    check("uart: disconnect completes", evt(0x05) != null)
    u.pipe.gclose()
    Thread.sleep(300)
    val info4 = BzGuest(k2, 1).ctl(7, 0x800448d3.toInt(), 0, bzLe16(0) + ByteArray(90)).second
    check("uart: hci0 is down when the port closes", (info4[16].toInt() and 1) == 0)
    k2.close()

    // --- SDP continuation
    val many = (1..40).map { Sdp.serialRecord(0x10000 + it, UUID.randomUUID(), it, "Service number $it with a long name") }
    val got = Sdp.readRfcommServices { req -> Sdp.serve(req, many, 200) }!!
    check("SDP continuation returns 40 services", got.size == 40 && got[39].channel == 40)
    return fails
}

class BlueZKernelTest {
    @org.junit.Test fun guestStackScenario() { fails = 0; org.junit.Assert.assertEquals("failed checks (see the output)", 0, scenario()) }
}
