package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

class GuestLmkTest {
    private fun packet(vararg ints: Int): ByteArray {
        val bb = ByteBuffer.allocate(ints.size * 4)
        for (v in ints) bb.putInt(v)
        return bb.array()
    }

    private fun newLmk() = GuestLmk(File("."), lowRam = false, log = {})

    @Test fun getKillCountRepliesWithCommandAndCount() {
        val lmk = newLmk()
        val req = packet(GuestLmk.CMD_GETKILLCNT, 0, 999)
        val reply = lmk.handlePacket(req, req.size)
        assertNotNull(reply)
        assertEquals(8, reply!!.size)
        val bb = ByteBuffer.wrap(reply)
        assertEquals(GuestLmk.CMD_GETKILLCNT, bb.int)
        assertEquals(0, bb.int)
    }

    @Test fun procPrioAndRemoveReturnNoReply() {
        val lmk = newLmk()
        val prio = packet(GuestLmk.CMD_PROCPRIO, 1234, 1000, 900)
        assertNull(lmk.handlePacket(prio, prio.size))
        val remove = packet(GuestLmk.CMD_PROCREMOVE, 1234)
        assertNull(lmk.handlePacket(remove, remove.size))
    }

    @Test fun truncatedPacketsAreHandled() {
        val lmk = newLmk()
        assertNull(lmk.handlePacket(ByteArray(3), 3))
        val shortProcPrio = packet(GuestLmk.CMD_PROCPRIO, 1234)
        assertNull(lmk.handlePacket(shortProcPrio, shortProcPrio.size))
        val shortGetKillCnt = packet(GuestLmk.CMD_GETKILLCNT, 0)
        assertNotNull(lmk.handlePacket(shortGetKillCnt, shortGetKillCnt.size))
    }
}
