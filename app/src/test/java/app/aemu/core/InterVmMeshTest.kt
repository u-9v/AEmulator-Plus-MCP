/* Added for AEmulator Plus (2026-12-09): Tests for Inter-VM communication mesh. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class InterVmMeshTest {

    private class MemTransport : MeshTransport {
        private class Chan { val q = LinkedBlockingQueue<Int>() }
        private class Stream(private val inbound: Chan, private val outbound: Chan) : MeshStream {
            @Volatile private var closed = false
            override val input = object : InputStream() {
                override fun read(): Int { val v = inbound.q.take(); if (v < 0) inbound.q.put(-1); return v }
            }
            override val output = object : OutputStream() {
                override fun write(b: Int) { if (closed) throw java.io.IOException("closed"); outbound.q.put(b and 255) }
            }
            override fun close() { closed = true; outbound.q.put(-1); inbound.q.put(-1) }
        }
        private class Server(val queue: LinkedBlockingQueue<MeshStream>) : MeshServer {
            override fun accept(): MeshStream? = try { queue.take().takeIf { it !== POISON } } catch (_: InterruptedException) { null }
            override fun close() { queue.put(POISON) }
        }
        private val servers = ConcurrentHashMap<String, LinkedBlockingQueue<MeshStream>>()
        override fun listen(name: String): MeshServer = Server(LinkedBlockingQueue<MeshStream>().also { servers[name] = it })
        override fun connect(name: String): MeshStream? {
            val q = servers[name] ?: return null
            val a = Chan(); val b = Chan()
            q.put(Stream(a, b))
            return Stream(b, a)
        }
        companion object { val POISON: MeshStream = object : MeshStream { override val input get() = throw UnsupportedOperationException(); override val output get() = throw UnsupportedOperationException(); override fun close() {} } }
    }

    private fun waitFor(what: String, ms: Long = 5000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(20) }
        fail("timed out waiting for $what")
    }

    private class TestHandler : InterVmHandler {
        val calls = mutableListOf<Pair<Int, String>>()
        val smsList = mutableListOf<Triple<Int, String, String>>()
        val nfcTags = mutableListOf<Triple<Int, String, String>>()
        val nfcBeams = mutableListOf<Pair<Int, String>>()
        val wfdPeers = ConcurrentHashMap<Int, InterVmPeer>()

        override fun onCall(srcSlot: Int, callerNum: String): Boolean {
            synchronized(calls) { calls.add(srcSlot to callerNum) }
            return true
        }

        override fun onSms(srcSlot: Int, fromNum: String, body: String): Boolean {
            synchronized(smsList) { smsList.add(Triple(srcSlot, fromNum, body)) }
            return true
        }

        override fun onNfcTag(srcSlot: Int, uid: ByteArray, ndef: ByteArray) {
            synchronized(nfcTags) { nfcTags.add(Triple(srcSlot, uid.joinToString("") { "%02x".format(it) }, String(ndef))) }
        }

        override fun onNfcBeam(srcSlot: Int, ndef: ByteArray) {
            synchronized(nfcBeams) { nfcBeams.add(srcSlot to String(ndef)) }
        }

        override fun onWfdPeerAnnounce(srcSlot: Int, peer: InterVmPeer) {
            wfdPeers[srcSlot] = peer
        }
    }

    @Test
    fun testInterVmCallSmsNfcAndWfd() {
        val transport = MemTransport()
        val h0 = TestHandler()
        val h1 = TestHandler()

        val vm0 = InterVmMesh(0, "vm0", "Pixel 8", "+10000000000", true, transport, { "mesh-$it" }, h0, retryMs = 50)
        val vm1 = InterVmMesh(1, "vm1", "Nexus 5", "+10000000001", true, transport, { "mesh-$it" }, h1, retryMs = 50)

        vm0.start()
        vm1.start()

        try {
            waitFor("VM1 connects to VM0") { vm0.peers().size == 1 && vm1.peers().size == 1 }

            assertEquals(1, vm0.peers().size)
            assertEquals("Nexus 5", vm0.peers()[0].label)
            assertEquals(1, vm0.peers()[0].slot)

            // Test Call from VM0 to VM1
            val callOk = vm0.sendCall(1, "+15550123")
            assertTrue(callOk)
            waitFor("VM1 receives call") { synchronized(h1.calls) { h1.calls.isNotEmpty() } }
            assertEquals(0, h1.calls[0].first)
            assertEquals("+15550123", h1.calls[0].second)

            // Test SMS from VM1 to VM0
            val smsOk = vm1.sendSms(0, "+15559999", "Hello from VM1")
            assertTrue(smsOk)
            waitFor("VM0 receives SMS") { synchronized(h0.smsList) { h0.smsList.isNotEmpty() } }
            assertEquals(1, h0.smsList[0].first)
            assertEquals("+15559999", h0.smsList[0].second)
            assertEquals("Hello from VM1", h0.smsList[0].third)

            // Test NFC Tag from VM0 to VM1
            val nfcOk = vm0.sendNfcTag(1, byteArrayOf(1, 2, 3, 4), "NDEF payload".toByteArray())
            assertTrue(nfcOk)
            waitFor("VM1 receives NFC tag") { synchronized(h1.nfcTags) { h1.nfcTags.isNotEmpty() } }
            assertEquals(0, h1.nfcTags[0].first)
            assertEquals("01020304", h1.nfcTags[0].second)
            assertEquals("NDEF payload", h1.nfcTags[0].third)

            // Test NFC Beam from VM1 to VM0
            val beamOk = vm1.sendNfcBeam(0, "Beam NDEF".toByteArray())
            assertTrue(beamOk)
            waitFor("VM0 receives NFC Beam") { synchronized(h0.nfcBeams) { h0.nfcBeams.isNotEmpty() } }
            assertEquals(1, h0.nfcBeams[0].first)
            assertEquals("Beam NDEF", h0.nfcBeams[0].second)

            // Test Wi-Fi Direct peer announcement
            vm0.announceWfd()
            waitFor("VM1 receives Wi-Fi Direct peer info") { h1.wfdPeers.containsKey(0) }
            val peer0In1 = h1.wfdPeers[0]!!
            assertEquals("AEmulator-VM-0", peer0In1.p2pName)
            assertEquals("02:15:5d:ae:00:01", peer0In1.p2pAddress)
        } finally {
            vm0.stop()
            vm1.stop()
        }
    }

    @Test
    fun testAutoRoutingByPhoneNumber() {
        val transport = MemTransport()
        val h0 = TestHandler()
        val h1 = TestHandler()

        val vm0 = InterVmMesh(0, "vm0", "Pixel 8", "+15550001", true, transport, { "mesh-$it" }, h0, retryMs = 50)
        val vm1 = InterVmMesh(1, "vm1", "Nexus 5", "+15550002", true, transport, { "mesh-$it" }, h1, retryMs = 50)

        vm0.start()
        vm1.start()

        try {
            waitFor("VM1 connects to VM0") { vm0.peers().size == 1 && vm1.peers().size == 1 }

            // Auto-route call from VM0 to VM1 by phone number (+15550002)
            val callRouted = vm0.routeOutgoingCall("+15550002")
            assertTrue(callRouted)
            waitFor("VM1 receives routed call") { synchronized(h1.calls) { h1.calls.isNotEmpty() } }
            assertEquals(0, h1.calls[0].first)
            assertEquals("+15550001", h1.calls[0].second)

            // Auto-route SMS from VM1 to VM0 by phone number (+15550001)
            val smsRouted = vm1.routeOutgoingSms("+15550001", "Auto-routed SMS")
            assertTrue(smsRouted)
            waitFor("VM0 receives routed SMS") { synchronized(h0.smsList) { h0.smsList.isNotEmpty() } }
            assertEquals(1, h0.smsList[0].first)
            assertEquals("+15550002", h0.smsList[0].second)
            assertEquals("Auto-routed SMS", h0.smsList[0].third)
        } finally {
            vm0.stop()
            vm1.stop()
        }
    }
}
