/* Added for AEmulator Plus, 2026-12-16: tests of the Firefox OS radio (GeckoModem). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

private fun le(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
private fun ints(vararg v: Int): ByteArray = le(v.size) + v.fold(ByteArray(0)) { a, x -> a + le(x) }
private fun strs(vararg v: String?): ByteArray = le(v.size) + v.fold(ByteArray(0)) { a, x -> a + GeckoModem.str(x) }

/**
 * The modem is driven the way Gecko's RIL worker drives it: frames of a big-endian length and a little-endian parcel over a stream.
 * (The same code was also run against the RIL workers of the ZTE Open, Nexus S and Spice Mi-FX1 firmwares: radio, SIM, calls,
 * messages, PIN/PUK, network; see docs/firefox-os.md.)
 */
class GeckoModemTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun identity() = GeckoModem.Identity("358240051111110", "3582400511111101", "AEMU-1.0", "310260012345678",
        "89000000000000000041", "310", "260", "AEmulator", "+15551234567")

    private class Frame(val unsolicited: Boolean, val code: Int, val error: Int, val body: ByteBuffer) {
        fun int(): Int = body.getInt()
        fun ints(): List<Int> = List(int()) { int() }
        fun str(): String? {
            val n = int()
            if (n < 0) return null
            val s = StringBuilder()
            repeat(n) { s.append(body.getChar()) }
            body.getChar()
            if (n % 2 == 0) body.getChar()
            return s.toString()
        }
        fun strs(): List<String?> = List(int()) { str() }
    }

    private class Rig(val modem: GeckoModem) {
        private val toModem = PipedOutputStream()
        private val modemIn = PipedInputStream(toModem, 1 shl 16)
        private val modemOut = PipedOutputStream()
        private val fromModem = DataInputStream(PipedInputStream(modemOut, 1 shl 16))
        private val worker = Thread { modem.serve(modemIn, modemOut) }.apply { isDaemon = true; start() }
        private var serial = 0
        val unsolicited = ArrayList<Frame>()

        fun frame(): Frame {
            val len = fromModem.readInt()
            val b = ByteArray(len)
            fromModem.readFully(b)
            val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            val type = bb.getInt()
            return if (type == 1) Frame(true, bb.getInt(), 0, bb)
            else { val s = bb.getInt(); val e = bb.getInt(); Frame(false, s, e, bb) }
        }

        /** the next unsolicited frame (one that came before is taken from the list) */
        fun unsol(code: Int): Frame {
            unsolicited.firstOrNull { it.code == code }?.let { unsolicited.remove(it); return it }
            while (true) { val f = frame(); if (f.unsolicited && f.code == code) return f; if (f.unsolicited) unsolicited += f }
        }

        fun request(code: Int, data: ByteArray = ByteArray(0)): Frame {
            val s = ++serial
            val payload = le(code) + le(s) + data
            toModem.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(payload.size).array())
            toModem.write(payload)
            toModem.flush()
            while (true) {
                val f = frame()
                if (f.unsolicited) { unsolicited += f; continue }
                assertEquals(s, f.code)
                return f
            }
        }

        fun close() { toModem.close(); worker.join(3000); modem.shutdown() }
    }

    private fun rig(quirks: GeckoQuirks = GeckoQuirks(), sim: GeckoModem.SimState = GeckoModem.SimState.READY): Rig =
        Rig(GeckoModem(identity(), quirks, initialSim = sim)).also {
            // the announcement every connection starts with: the RIL version, then the radio (off)
            assertEquals(listOf(6), it.unsol(1034).ints())
            assertEquals(0, it.unsol(1000).int())
        }

    @Test(timeout = 10_000)
    fun announcesTheRilVersionThenTheRadioOff() {
        val r = Rig(GeckoModem(identity()))
        val connected = r.frame()
        assertTrue(connected.unsolicited); assertEquals(1034, connected.code)
        assertEquals(listOf(6), connected.ints())
        val state = r.frame()
        assertEquals(1000, state.code); assertEquals(0, state.int())      // radio off until Gecko turns it on
        r.close()
    }

    @Test(timeout = 10_000)
    fun radioPowerOnAndOffAreReported() {
        val r = rig()
        assertEquals(0, r.request(23, ints(1)).error)
        assertEquals(10, r.unsol(1000).int())
        assertTrue(r.modem.radioPowered)
        r.request(23, ints(0))
        assertEquals(0, r.unsol(1000).int())
        assertFalse(r.modem.radioPowered)
        r.close()
    }

    @Test(timeout = 10_000)
    fun simStatusOfAReadyCardAndTheQuirkFields() {
        for ((quirks, extra) in listOf(GeckoQuirks() to 0, GeckoQuirks(simAppStateExtraFields = true) to 4)) {
            val r = rig(quirks)
            val f = r.request(1)
            val all = f.body.remaining() / 4
            assertEquals("ints of the card status", 14 + extra, all)
            val v = List(all) { f.int() }
            assertEquals(1, v[0])                    // card present
            assertEquals(0, v[2])                    // GSM/UMTS application: the first
            assertEquals(-1, v[3]); assertEquals(-1, v[4])
            assertEquals(1, v[5])                    // one application
            assertEquals(2, v[6])                    // USIM
            assertEquals(5, v[7])                    // ready
            r.close()
        }
    }

    @Test(timeout = 10_000)
    fun simStatusOfAbsentAndLockedCards() {
        var r = rig(sim = GeckoModem.SimState.ABSENT)
        var f = r.request(1)
        assertEquals(0, f.int()); f.int(); f.int(); f.int(); f.int()
        assertEquals(0, f.int())                     // no applications
        r.close()

        r = rig(sim = GeckoModem.SimState.PIN_REQUIRED)
        f = r.request(1)
        val v = List(f.body.remaining() / 4) { f.int() }
        assertEquals(2, v[7])                        // application waits for the PIN
        r.close()

        r = rig(sim = GeckoModem.SimState.PUK_REQUIRED)
        f = r.request(1)
        assertEquals(3, List(f.body.remaining() / 4) { f.int() }[7])
        r.close()
    }

    @Test(timeout = 10_000)
    fun theSimCanBeSwappedWhileRunning() {
        val r = rig()
        r.modem.setSimState(GeckoModem.SimState.ABSENT)
        r.unsol(1019)                                // SIM status changed: Gecko asks again
        assertEquals(0, r.request(1).int())
        r.modem.setSimState(GeckoModem.SimState.READY)
        r.unsol(1019)
        assertEquals(1, r.request(1).int())
        r.close()
    }

    @Test(timeout = 10_000)
    fun wrongPinsCountDownToPukAndTheRightOneUnlocks() {
        val r = rig(sim = GeckoModem.SimState.PIN_REQUIRED)
        val wrong = r.request(2, strs("0000", null))
        assertEquals(3, wrong.error); assertEquals(listOf(2), wrong.ints())
        assertEquals(listOf(1), r.request(2, strs("1111", null)).ints())
        assertEquals(GeckoModem.SimState.PIN_REQUIRED, r.modem.simState)
        assertEquals(3, r.request(2, strs("2222", null)).error)
        assertEquals(GeckoModem.SimState.PUK_REQUIRED, r.modem.simState)
        assertEquals(listOf(10), r.request(150, strs("puk")).ints())
        // the PUK sets a new PIN and unlocks
        assertEquals(3, r.request(3, strs("00000000", "4321", null)).error)
        assertEquals(0, r.request(3, strs("12345678", "4321", null)).error)
        assertEquals(GeckoModem.SimState.READY, r.modem.simState)
        r.close()

        val ok = rig(sim = GeckoModem.SimState.PIN_REQUIRED)
        assertEquals(0, ok.request(2, strs("1234", null)).error)
        assertEquals(GeckoModem.SimState.READY, ok.modem.simState)
        ok.unsol(1019)
        ok.close()
    }

    @Test(timeout = 10_000)
    fun theUnlockRetryCountsAreAnswered() {
        val r = rig(sim = GeckoModem.SimState.PIN_REQUIRED)
        r.request(2, strs("0000", null))
        assertEquals(listOf(2), r.request(150, strs("pin")).ints())
        assertEquals(listOf(10), r.request(150, strs("puk")).ints())
        r.close()
    }

    @Test(timeout = 10_000)
    fun theRegistrationFollowsRadioAndCard() {
        val r = rig()
        assertEquals("0", r.request(20).strs()[0])   // radio off: not registered
        r.request(23, ints(1))
        val voice = r.request(20).strs()
        assertEquals("1", voice[0]); assertEquals("2", voice[3])   // home network, EDGE
        assertEquals("1", r.request(21).strs()[0])
        assertEquals(listOf("AEmulator", "AEmulato", "310260"), r.request(22).strs())
        r.modem.setSimState(GeckoModem.SimState.ABSENT)
        assertEquals("10", r.request(20).strs()[0])  // emergency calls only
        r.close()
    }

    @Test(timeout = 10_000)
    fun theSignalIsPlainIntsWithoutACount() {
        val r = rig()
        r.request(23, ints(1))
        val f = r.request(19)
        assertEquals(12 * 4, f.body.remaining())
        assertEquals(20, f.int())
        r.modem.setSignal(7)
        assertEquals(7, r.unsol(1009).int())
        r.close()
    }

    @Test(timeout = 10_000)
    fun anIncomingCallRingsAnswersAndEnds() {
        val r = rig()
        assertFalse("radio is off", r.modem.ring("+34600111222"))
        r.request(23, ints(1))
        assertTrue(r.modem.ring("+34 600-111-222"))
        r.unsol(1001); r.unsol(1018)
        var list = r.request(9)
        assertEquals(1, list.int())
        assertEquals(4, list.int()); assertEquals(1, list.int())              // incoming, index 1
        assertEquals(145, list.int())                                         // international
        list.int(); assertEquals(1, list.int())                               // not a conference call, mobile terminated
        list.int(); list.int(); list.int()                                    // line, voice, privacy
        assertEquals("+34600111222", list.str())
        assertEquals(0, r.request(40).error)                                  // answer
        r.unsol(1001)
        list = r.request(9); list.int(); assertEquals(0, list.int())          // active
        assertTrue(r.modem.remoteHangUp())
        r.unsol(1001)
        assertEquals(0, r.request(9).int())
        assertFalse(r.modem.remoteHangUp())
        r.close()
    }

    @Test(timeout = 10_000)
    fun aSecondCallWaitsAndTheCallListFollowsTheQuirks() {
        val r = rig(GeckoQuirks(callstateExtraInt = true, extraIntSecondCall = true))
        r.request(23, ints(1))
        r.modem.ring("111"); r.unsol(1001)
        r.request(40)
        r.modem.ring("222"); r.unsol(1001)
        val f = r.request(9)
        // (state, index, toa, mpty, mt, als, voice, privacy, extra, number 3+pad, presentation, no name, name presentation, uus) = 15 ints, "111" takes 3
        val calls = f.int()
        assertEquals(2, calls)
        val first = List(8) { f.int() }
        assertEquals(0, first[0])
        f.int()                                                               // the callstate extra int
        assertEquals("111", f.str()); f.int(); f.str(); f.int(); f.int()
        f.int()                                                               // the extra int in front of the second call
        assertEquals(5, f.int())                                              // waiting
        assertFalse("not more than one ringing call", r.modem.ring("333"))
        r.close()
    }

    @Test(timeout = 10_000)
    fun callsToTheOutsideGoThroughToConnected() {
        val r = rig()
        r.request(23, ints(1))
        // what Gecko sends: the number, the CLIR mode, no user-to-user info
        assertEquals(0, r.request(10, GeckoModem.str("600123456") + le(0) + le(0)).error)
        r.unsol(1001)
        assertEquals(2, r.request(9).let { it.int(); it.int() })               // dialing
        r.request(12, ints(1, 1))
        r.unsol(1001)
        assertEquals(0, r.request(9).int())
        r.close()
    }

    @Test(timeout = 10_000)
    fun noCallAndNoMessageWithoutACard() {
        val r = rig(sim = GeckoModem.SimState.ABSENT)
        r.request(23, ints(1))
        assertFalse(r.modem.ring("123"))
        assertFalse(r.modem.deliverSms("123", "x"))
        r.close()
    }

    @Test(timeout = 10_000)
    fun aMessageArrivesAsAPdu() {
        val r = rig()
        assertFalse("radio is off", r.modem.deliverSms("+34600999888", "Hi there", 0))
        r.request(23, ints(1))
        assertTrue(r.modem.deliverSms("+34600999888", "Hi there", 0))
        assertEquals("0004" + "0B91" + "4306909988F8" + "0000" + "07101000000000" + "08" + "C834888E2ECBCB", r.unsol(1003).str())
        assertEquals(0, r.request(37, ints(1, 0)).error)                        // the acknowledgement Gecko sends
        r.close()
    }

    @Test(timeout = 10_000)
    fun theMessageTheGuestSendsIsDecoded() {
        val r = rig()
        r.request(23, ints(1))
        var got: Pair<String, String>? = null
        r.modem.onSmsSent = { to, text -> got = to to text }
        val reply = r.request(25, strs("", "01000B914306909988F8000008C834888E2ECBCB"))
        assertEquals(0, reply.error)
        assertEquals("+34600999888" to "Hi there", got)
        r.close()
    }

    @Test(timeout = 10_000)
    fun theNetworkTypePreferenceLimitsTheTechnology() {
        val r = rig()
        r.modem.setTechnology(GeckoModem.TECH_HSDPA)
        r.request(23, ints(1))
        assertEquals("9", r.request(20).strs()[3])
        r.request(73, ints(1, 1))                                               // GSM only
        assertEquals("2", r.request(20).strs()[3])
        assertEquals(listOf(1), r.request(74).ints())
        r.close()
    }

    @Test(timeout = 10_000)
    fun unknownRequestsAreRefusedNotAnswered() {
        val r = rig()
        assertEquals(6, r.request(9999).error)
        r.close()
    }

    @Test fun quirksComeFromTheBuildProps() {
        val q = GeckoQuirks.fromProps(mapOf(
            "ro.moz.ril.simstate_extra_field" to "true", "ro.moz.ril.callstate_extra_int" to "true",
            "ro.moz.ril.numclients" to "2"))
        assertTrue(q.simAppStateExtraFields); assertTrue(q.callstateExtraInt); assertFalse(q.extraIntSecondCall)
        assertEquals(2, q.numClients)
        assertEquals(1, GeckoQuirks.fromProps(emptyMap()).numClients)

        val root = tmp.newFolder()
        java.io.File(root, "system").mkdirs()
        java.io.File(root, "system/build.prop").writeText("ro.moz.ril.simstate_extra_field=true\nro.moz.ril.emergency_by_default=true\nro.moz.ril.numclients=2\nro.build.version.sdk=15\n")
        val fromTree = GeckoQuirks.fromTree(root)
        assertTrue(fromTree.simAppStateExtraFields)
        assertEquals(2, fromTree.numClients)
        assertFalse(GeckoQuirks.fromTree(tmp.newFolder()).simAppStateExtraFields)
    }

    // ---------------------------------------------------------------------------------------------------- SmsPdu

    @Test fun aShortTextIsOneGsm7Part() {
        val parts = SmsPdu.deliver("+34600111222", "Hello", 0, 1)!!
        assertEquals(1, parts.size)
        // service centre none, SMS-DELIVER, address, PID, 7-bit DCS, time stamp, 5 septets: "Hello"
        assertEquals("0004" + "0B91" + "4306101122F2" + "0000" + "07101000000000" + "05" + "C8329BFD06", parts[0])
    }

    @Test fun aLongTextIsConcatenatedWithAUserDataHeader() {
        val parts = SmsPdu.deliver("+34600111222", "L".repeat(400), 0, 7)!!
        assertEquals(3, parts.size)                                              // 153 + 153 + 94
        parts.forEachIndexed { i, p ->
            assertTrue("user data header flag", p.startsWith("0044"))
            assertTrue("reference 7, 3 parts, part ${i + 1}", p.contains("050003" + "07" + "03" + "0${i + 1}"))
        }
        val ucs = SmsPdu.deliver("+34600111222", "日本".repeat(80), 0, 7)!!
        assertEquals(3, ucs.size)                                                // 67 + 67 + 26 characters
        ucs.forEachIndexed { i, p -> assertTrue(p.startsWith("0044") && p.contains("0008") && p.contains("050003" + "07" + "03" + "0${i + 1}")) }
    }

    @Test fun unicodeAndSenderNames() {
        val ucs = SmsPdu.deliver("+34600111222", "✓ ok", 0, 1)!!
        assertEquals(1, ucs.size)
        assertTrue("UCS-2 data coding", ucs[0].contains("0B91" + "4306101122F2" + "0008"))
        val named = SmsPdu.deliver("Bank", "hi", 0, 1)!!
        assertTrue("alphanumeric address", named[0].startsWith("0004" + "07D0"))
        assertNull(SmsPdu.deliver("", "x", 0, 1))
    }

    @Test fun submitPdusAreReadBack() {
        assertEquals("+34600999888" to "Hi there", SmsPdu.parseSubmit("01000B914306909988F8000008C834888E2ECBCB"))
        assertNull(SmsPdu.parseSubmit("zz"))
        assertNull(SmsPdu.parseSubmit(""))
    }
}
