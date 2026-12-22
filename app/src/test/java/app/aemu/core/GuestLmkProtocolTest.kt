package app.aemu.core

import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GuestLmkProtocolTest {
    private fun lmk() = GuestLmk(File(System.getProperty("java.io.tmpdir")), false, {})

    private fun packet(vararg ints: Int): ByteArray =
        ByteBuffer.allocate(ints.size * 4).also { b -> ints.forEach { b.putInt(it) } }.array()

    private fun handle(l: GuestLmk, p: ByteArray) = l.handlePacket(p.copyOf(256), p.size)

    /**
     * ProcessList.getLmkdKillCount() waits for this reply with no timeout while the AMS lock is held (it runs inside
     * every ANR dump), so a missing reply froze the whole guest.
     */
    @Test fun killCountRequestIsAnswered() {
        val reply = handle(lmk(), packet(GuestLmk.CMD_GETKILLCNT, 0, 1000))
        assertNotNull(reply)
        val bb = ByteBuffer.wrap(reply!!)
        assertEquals(8, reply.size)
        assertEquals(GuestLmk.CMD_GETKILLCNT, bb.int)
        assertEquals(0, bb.int)
    }

    @Test fun killCountReplyIsAnsweredEvenForAShortPacket() {
        assertNotNull(handle(lmk(), packet(GuestLmk.CMD_GETKILLCNT)))
    }

    @Test fun priorityAndRemoveNeedNoReply() {
        val l = lmk()
        assertNull(handle(l, packet(GuestLmk.CMD_PROCPRIO, 1234, 10001, 900)))
        assertNull(handle(l, packet(GuestLmk.CMD_PROCREMOVE, 1234)))
    }

    @Test fun unknownAndTruncatedPacketsAreIgnored() {
        val l = lmk()
        assertNull(handle(l, packet(99, 1, 2, 3)))
        assertNull(handle(l, ByteArray(2)))
        assertNull(handle(l, packet(GuestLmk.CMD_PROCPRIO, 1234)))
    }
}
