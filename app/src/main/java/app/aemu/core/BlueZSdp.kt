/* Added for AEmulator Plus, 2026-12-09: SDP for the BlueZ 4 guest's virtual Bluetooth kernel. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * Service Discovery Protocol: data elements, a server that answers searches for the service records of a remote device (what
 * bluetoothd's "browse" and a framework's getRemoteServiceChannel read), and the client side used to read the guest's own
 * records (which service its RFCOMM listener serves). All SDP numbers are big-endian.
 */
internal object Sdp {
    sealed class De
    class DUint(val v: Long, val bytes: Int) : De()
    class DInt(val v: Long, val bytes: Int) : De()
    class DUuid(val u: UUID) : De()
    class DText(val b: ByteArray, val type: Int = 4) : De()
    class DBool(val v: Boolean) : De()
    class DSeq(val items: List<De>, val alt: Boolean = false) : De()
    object DNil : De()

    const val PDU_ERROR = 1
    const val PDU_SS_REQ = 2
    const val PDU_SS_RSP = 3
    const val PDU_SA_REQ = 4
    const val PDU_SA_RSP = 5
    const val PDU_SSA_REQ = 6
    const val PDU_SSA_RSP = 7

    const val ATTR_HANDLE = 0x0000
    const val ATTR_CLASS_IDS = 0x0001
    const val ATTR_PROTOCOLS = 0x0004
    const val ATTR_BROWSE = 0x0005
    const val ATTR_NAME = 0x0100

    val L2CAP: UUID = BtUuid.short(0x0100)
    val RFCOMM: UUID = BtUuid.short(0x0003)
    val PUBLIC_BROWSE: UUID = BtUuid.short(0x1002)

    fun u16(v: Int) = DUint(v.toLong(), 2)
    fun uuid16(v: Int) = DUuid(BtUuid.short(v))

    // ---- data elements ----------------------------------------------------------------------------------------------

    fun encode(de: De, out: ByteArrayOutputStream = ByteArrayOutputStream()): ByteArray {
        fun head(type: Int, size: Int, fixedIdx: Int) {
            // fixedIdx: size index for a fixed-width element, or -1 for one with a length prefix
            if (fixedIdx >= 0) { out.write(type shl 3 or fixedIdx); return }
            when {
                size < 256 -> { out.write(type shl 3 or 5); out.write(size) }
                size < 65536 -> { out.write(type shl 3 or 6); out.write(size shr 8); out.write(size) }
                else -> { out.write(type shl 3 or 7); for (i in 3 downTo 0) out.write(size shr (8 * i)) }
            }
        }
        fun num(type: Int, v: Long, bytes: Int) {
            head(type, bytes, when (bytes) { 1 -> 0; 2 -> 1; 4 -> 2; 8 -> 3; else -> 4 })
            for (i in bytes - 1 downTo 0) out.write(((v shr (8 * minOf(i, 7))) and 255).toInt())
        }
        when (de) {
            is DNil -> out.write(0)
            is DUint -> num(1, de.v, de.bytes)
            is DInt -> num(2, de.v, de.bytes)
            is DUuid -> {
                val s = de.u.toString()
                val base = s.endsWith("-0000-1000-8000-00805f9b34fb")
                if (base && s.startsWith("0000")) {
                    head(3, 2, 1); val v = (de.u.mostSignificantBits ushr 32).toInt(); out.write(v shr 8); out.write(v)
                } else if (base) {
                    head(3, 4, 2); val v = (de.u.mostSignificantBits ushr 32).toInt(); for (i in 3 downTo 0) out.write(v shr (8 * i))
                } else {
                    head(3, 16, 4)
                    for (i in 7 downTo 0) out.write(((de.u.mostSignificantBits ushr (8 * i)) and 255).toInt())
                    for (i in 7 downTo 0) out.write(((de.u.leastSignificantBits ushr (8 * i)) and 255).toInt())
                }
            }
            is DText -> { head(de.type, de.b.size, -1); out.write(de.b) }
            is DBool -> { out.write(5 shl 3); out.write(if (de.v) 1 else 0) }
            is DSeq -> {
                val body = ByteArrayOutputStream()
                de.items.forEach { encode(it, body) }
                head(if (de.alt) 7 else 6, body.size(), -1); out.write(body.toByteArray())
            }
        }
        return out.toByteArray()
    }

    /** The element at [at] and the offset after it; null for anything malformed. */
    fun parse(b: ByteArray, at: Int, depth: Int = 0): Pair<De, Int>? {
        if (at >= b.size || depth > 8) return null
        val type = (b[at].toInt() and 255) shr 3
        val si = b[at].toInt() and 7
        var p = at + 1
        val size: Int
        when (si) {
            0 -> size = if (type == 0) 0 else 1
            1 -> size = 2
            2 -> size = 4
            3 -> size = 8
            4 -> size = 16
            5 -> { if (p + 1 > b.size) return null; size = b[p].toInt() and 255; p += 1 }
            6 -> { if (p + 2 > b.size) return null; size = ((b[p].toInt() and 255) shl 8) or (b[p + 1].toInt() and 255); p += 2 }
            else -> { if (p + 4 > b.size) return null; size = ((b[p].toInt() and 255) shl 24) or ((b[p + 1].toInt() and 255) shl 16) or ((b[p + 2].toInt() and 255) shl 8) or (b[p + 3].toInt() and 255); p += 4 }
        }
        if (size < 0 || p + size > b.size) return null
        val end = p + size
        fun long(n: Int): Long { var v = 0L; for (i in 0 until minOf(n, 8)) v = (v shl 8) or (b[p + i].toLong() and 255); return v }
        val de: De = when (type) {
            0 -> DNil
            1 -> DUint(long(size), size)
            2 -> DInt(long(size), size)
            3 -> when (size) {
                2 -> DUuid(BtUuid.short(long(2).toInt()))
                4 -> DUuid(BtUuid.short(long(4).toInt()))
                16 -> { var m = 0L; var l = 0L; for (i in 0 until 8) m = (m shl 8) or (b[p + i].toLong() and 255); for (i in 8 until 16) l = (l shl 8) or (b[p + i].toLong() and 255); DUuid(UUID(m, l)) }
                else -> return null
            }
            4, 8 -> DText(b.copyOfRange(p, end), type)
            5 -> DBool(size > 0 && b[p].toInt() != 0)
            6, 7 -> {
                val items = ArrayList<De>()
                var q = p
                while (q < end) { val (d, n) = parse(b.copyOfRange(0, end), q, depth + 1) ?: return null; items += d; q = n }
                DSeq(items, type == 7)
            }
            else -> return null
        }
        return de to end
    }

    // ---- records ----------------------------------------------------------------------------------------------------

    class Record(val handle: Int, val attrs: Map<Int, De>) {
        /** every UUID the record names; a search pattern matches when all of its UUIDs are in here */
        val uuids: Set<UUID> by lazy {
            val s = HashSet<UUID>()
            fun walk(d: De) { when (d) { is DUuid -> s += d.u; is DSeq -> d.items.forEach(::walk); else -> {} } }
            attrs.values.forEach(::walk)
            s
        }
    }

    /** The record of a serial (RFCOMM) service on [channel], as a remote device would publish it. */
    fun serialRecord(handle: Int, uuid: UUID, channel: Int, name: String): Record = Record(handle, sortedMapOf(
        ATTR_HANDLE to DUint(handle.toLong() and 0xffffffffL, 4),
        ATTR_CLASS_IDS to DSeq(listOf(DUuid(uuid))),
        ATTR_PROTOCOLS to DSeq(listOf(DSeq(listOf(DUuid(L2CAP))), DSeq(listOf(DUuid(RFCOMM), DUint(channel.toLong(), 1))))),
        ATTR_BROWSE to DSeq(listOf(DUuid(PUBLIC_BROWSE))),
        ATTR_NAME to DText(name.toByteArray(Charsets.UTF_8)),
    ))

    // ---- server -----------------------------------------------------------------------------------------------------

    private fun pdu(id: Int, tid: Int, body: ByteArray): ByteArray {
        val out = ByteArray(5 + body.size)
        out[0] = id.toByte(); out[1] = (tid shr 8).toByte(); out[2] = tid.toByte(); out[3] = (body.size shr 8).toByte(); out[4] = body.size.toByte()
        body.copyInto(out, 5)
        return out
    }

    private fun error(tid: Int, code: Int) = pdu(PDU_ERROR, tid, byteArrayOf((code shr 8).toByte(), code.toByte()))

    private fun be16(b: ByteArray, at: Int) = ((b[at].toInt() and 255) shl 8) or (b[at + 1].toInt() and 255)

    /** the attribute ids an AttributeIDList asks for: (low, high) ranges */
    private fun attrRanges(list: DSeq): List<IntRange> = list.items.mapNotNull { d ->
        if (d is DUint && d.bytes == 2) d.v.toInt()..d.v.toInt()
        else if (d is DUint && d.bytes == 4) ((d.v shr 16).toInt() and 0xffff)..(d.v.toInt() and 0xffff)
        else null
    }

    private fun attrList(r: Record, ranges: List<IntRange>): De {
        val items = ArrayList<De>()
        for ((id, v) in r.attrs.toSortedMap()) if (ranges.any { id in it }) { items += u16(id); items += v }
        return DSeq(items)
    }

    /**
     * Answers one request PDU against [records]; [mtu] is the size of the L2CAP payload the answer has to fit (continuation
     * state, two bytes of offset, splits the rest). Malformed input gets an error PDU.
     */
    fun serve(req: ByteArray, records: List<Record>, mtu: Int = 672): ByteArray {
        if (req.size < 5) return error(0, 3)
        val id = req[0].toInt() and 255
        val tid = be16(req, 1)
        val plen = be16(req, 3)
        if (5 + plen > req.size) return error(tid, 4)
        val body = req.copyOfRange(5, 5 + plen)
        try {
            when (id) {
                PDU_SS_REQ -> {
                    val (pat, p) = parse(body, 0) ?: return error(tid, 3)
                    if (pat !is DSeq || p + 2 > body.size) return error(tid, 3)
                    val want = pat.items.filterIsInstance<DUuid>().map { it.u }
                    val max = be16(body, p)
                    val hits = records.filter { r -> want.all { it in r.uuids } }.take(max)
                    val out = ByteArrayOutputStream()
                    out.write(hits.size shr 8); out.write(hits.size); out.write(hits.size shr 8); out.write(hits.size)
                    hits.forEach { r -> for (i in 3 downTo 0) out.write(r.handle shr (8 * i)) }
                    out.write(0)
                    return pdu(PDU_SS_RSP, tid, out.toByteArray())
                }
                PDU_SA_REQ, PDU_SSA_REQ -> {
                    var p = 0
                    val matches: List<Record>
                    val maxBytes: Int
                    if (id == PDU_SA_REQ) {
                        if (body.size < 6) return error(tid, 3)
                        val handle = ((body[0].toInt() and 255) shl 24) or ((body[1].toInt() and 255) shl 16) or ((body[2].toInt() and 255) shl 8) or (body[3].toInt() and 255)
                        matches = records.filter { it.handle == handle }
                        if (matches.isEmpty()) return error(tid, 2)
                        maxBytes = be16(body, 4); p = 6
                    } else {
                        val (pat, q) = parse(body, 0) ?: return error(tid, 3)
                        if (pat !is DSeq || q + 2 > body.size) return error(tid, 3)
                        val want = pat.items.filterIsInstance<DUuid>().map { it.u }
                        matches = records.filter { r -> want.all { it in r.uuids } }
                        maxBytes = be16(body, q); p = q + 2
                    }
                    val (ids, q) = parse(body, p) ?: return error(tid, 3)
                    if (ids !is DSeq) return error(tid, 3)
                    val ranges = attrRanges(ids)
                    var offset = 0
                    if (q < body.size) {
                        val cl = body[q].toInt() and 255
                        if (cl != 0) { if (cl != 2 || q + 3 > body.size) return error(tid, 5); offset = be16(body, q + 1) }
                    }
                    val full = encode(if (id == PDU_SA_REQ) attrList(matches[0], ranges) else DSeq(matches.map { attrList(it, ranges) }))
                    if (offset > full.size) return error(tid, 5)
                    val room = minOf(maxBytes, mtu - 5 - 2 - 3).coerceAtLeast(16)
                    val n = minOf(room, full.size - offset)
                    val out = ByteArrayOutputStream()
                    out.write(n shr 8); out.write(n)
                    out.write(full, offset, n)
                    if (offset + n < full.size) { out.write(2); val next = offset + n; out.write(next shr 8); out.write(next) } else out.write(0)
                    return pdu(if (id == PDU_SA_REQ) PDU_SA_RSP else PDU_SSA_RSP, tid, out.toByteArray())
                }
                else -> return error(tid, 1)
            }
        } catch (_: RuntimeException) {
            return error(tid, 3)
        }
    }

    // ---- client -----------------------------------------------------------------------------------------------------

    /** A service of the guest's own database that an RFCOMM listener might serve. */
    class GuestService(val channel: Int, val uuids: List<UUID>, val name: String)

    /**
     * Reads every record of a database through [exchange] (one request PDU in, one response PDU out, null on failure) and
     * returns the RFCOMM services in it. A search for the L2CAP UUID matches every record that has a protocol stack.
     */
    fun readRfcommServices(exchange: (ByteArray) -> ByteArray?): List<GuestService>? {
        val acc = ByteArrayOutputStream()
        var cont = ByteArray(0)
        var tid = 1
        repeat(32) {
            val body = ByteArrayOutputStream()
            body.write(encode(DSeq(listOf(DUuid(L2CAP)))))
            body.write(0xff); body.write(0xff)
            body.write(encode(DSeq(listOf(DUint(0x0000ffffL, 4)))))
            body.write(cont.size); body.write(cont)
            val rsp = exchange(pdu(PDU_SSA_REQ, tid++, body.toByteArray())) ?: return null
            if (rsp.size < 5 || (rsp[0].toInt() and 255) != PDU_SSA_RSP) return null
            val plen = be16(rsp, 3)
            if (rsp.size < 5 + plen || plen < 3) return null
            val count = be16(rsp, 5)
            if (7 + count + 1 > 5 + plen) return null
            acc.write(rsp, 7, count)
            val cl = rsp[7 + count].toInt() and 255
            if (cl == 0) return parseServices(acc.toByteArray())
            cont = rsp.copyOfRange(8 + count, 8 + count + cl)
        }
        return null
    }

    private fun parseServices(all: ByteArray): List<GuestService>? {
        val (top, _) = parse(all, 0) ?: return null
        if (top !is DSeq) return null
        val out = ArrayList<GuestService>()
        for (rec in top.items) {
            if (rec !is DSeq) continue
            val attrs = HashMap<Int, De>()
            var i = 0
            while (i + 1 < rec.items.size) { (rec.items[i] as? DUint)?.let { attrs[it.v.toInt()] = rec.items[i + 1] }; i += 2 }
            val protocols = attrs[ATTR_PROTOCOLS] as? DSeq ?: continue
            var channel = -1
            for (layer in protocols.items) {
                if (layer is DSeq && (layer.items.firstOrNull() as? DUuid)?.u == RFCOMM) channel = ((layer.items.getOrNull(1) as? DUint)?.v ?: -1L).toInt()
            }
            if (channel < 1) continue
            val classes = (attrs[ATTR_CLASS_IDS] as? DSeq)?.items?.filterIsInstance<DUuid>()?.map { it.u }.orEmpty()
            val name = (attrs[ATTR_NAME] as? DText)?.b?.toString(Charsets.UTF_8).orEmpty()
            out += GuestService(channel, classes, name)
        }
        return out
    }
}
