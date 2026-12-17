/* Added for AEmulator Plus (2026-12-15): HTTP debugger, SOCKS5 proxy and emulated VPN together. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.socks

import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress

/** The little of the DNS wire format the gateway needs: one question in, A records in or out. */
object DnsWire {
    class Question(val id: Int, val name: String, val qtype: Int, /** offset just after the question */ val end: Int)

    private fun u16(b: ByteArray, p: Int) = ((b[p].toInt() and 0xff) shl 8) or (b[p + 1].toInt() and 0xff)

    /** the single question of a query, or null for anything else (a response, several questions, garbage) */
    fun parseQuestion(q: ByteArray): Question? {
        if (q.size < 12 || (q[2].toInt() and 0x80) != 0 || u16(q, 4) != 1) return null
        var p = 12
        val labels = ArrayList<String>()
        while (p < q.size && q[p].toInt() != 0) {
            val l = q[p].toInt() and 0xff
            if (l > 63 || p + 1 + l > q.size) return null
            labels += String(q, p + 1, l, Charsets.US_ASCII); p += 1 + l
        }
        p += 1
        if (p + 4 > q.size) return null
        return Question(u16(q, 0), labels.joinToString("."), u16(q, p), p + 4)
    }

    fun buildQuery(name: String, qtype: Int, id: Int): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(id shr 8); o.write(id and 0xff); o.write(1); o.write(0)          // recursion desired
        o.write(0); o.write(1); o.write(0); o.write(0); o.write(0); o.write(0); o.write(0); o.write(0)
        for (l in name.trimEnd('.').split('.')) { val b = l.toByteArray(Charsets.US_ASCII); require(b.size in 1..63); o.write(b.size); o.write(b) }
        o.write(0); o.write(qtype shr 8); o.write(qtype and 0xff); o.write(0); o.write(1)
        return o.toByteArray()
    }

    /** the answer to [q] (whose question is [qn]): [rcode] and the A records [answers] */
    fun reply(q: ByteArray, qn: Question, rcode: Int, answers: List<Inet4Address>, ttl: Int = 60): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(q, 0, 2)
        o.write(0x81); o.write(0x80 or rcode)
        o.write(0); o.write(1); o.write(answers.size shr 8); o.write(answers.size and 0xff); o.write(0); o.write(0); o.write(0); o.write(0)
        o.write(q, 12, qn.end - 12)
        for (a in answers) {
            o.write(0xC0); o.write(0x0C); o.write(0); o.write(1); o.write(0); o.write(1)
            o.write(ttl ushr 24); o.write(ttl ushr 16); o.write(ttl ushr 8); o.write(ttl and 0xff); o.write(0); o.write(4); o.write(a.address)
        }
        return o.toByteArray()
    }

    private fun skipName(b: ByteArray, start: Int): Int {
        var p = start
        while (p < b.size) {
            val l = b[p].toInt() and 0xff
            if (l == 0) return p + 1
            if (l >= 0xC0) return p + 2
            p += 1 + l
        }
        return -1
    }

    /** the A records of a response; null when it is not a good answer (malformed, or an error code such as "no such name") */
    fun parseA(r: ByteArray): List<Inet4Address>? {
        if (r.size < 12 || (r[2].toInt() and 0x80) == 0 || (r[3].toInt() and 0x0f) != 0) return null
        var p = 12
        repeat(u16(r, 4)) { p = skipName(r, p); if (p < 0) return null; p += 4 }
        val out = ArrayList<Inet4Address>()
        repeat(u16(r, 6)) {
            p = skipName(r, p); if (p < 0 || p + 10 > r.size) return null
            val type = u16(r, p); val len = u16(r, p + 8); p += 10
            if (p + len > r.size) return null
            if (type == 1 && len == 4) (InetAddress.getByAddress(r.copyOfRange(p, p + 4)) as? Inet4Address)?.let { out += it }
            p += len
        }
        return out
    }
}
