package app.aemu.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExynosGuiPatchTest {
    private val code = "0a6048601fa90f98002804bf6069d0f8".chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun theTwoStoresBecomeNopsOnce() {
        val data = ByteArray(8) + code + ByteArray(8)
        assertTrue(ExynosGuiPatch.skipHandleWrite(data))
        assertArrayEquals(byteArrayOf(0, 0xbf.toByte(), 0, 0xbf.toByte()), data.copyOfRange(8, 12))
        assertArrayEquals(code.copyOfRange(4, code.size), data.copyOfRange(12, 8 + code.size))
        assertFalse(ExynosGuiPatch.skipHandleWrite(data))
    }

    @Test fun otherOrAmbiguousCodeIsLeftAlone() {
        assertFalse(ExynosGuiPatch.skipHandleWrite(ByteArray(4)))
        val twice = code + code
        assertFalse(ExynosGuiPatch.skipHandleWrite(twice))
        assertArrayEquals(code + code, twice)
    }
}
