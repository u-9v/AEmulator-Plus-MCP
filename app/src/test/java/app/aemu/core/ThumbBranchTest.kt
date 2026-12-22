package app.aemu.core

import org.junit.Assert.*
import org.junit.Test

/** Thumb-2 bl encodings of the answer routine written into the Thumb libmtk_drvb.so (MT6580 / Android 6, sec_drv_base_check at 0x1b30). */
class ThumbBranchTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun backwardBl() {
        assertEquals("fff768ff", hex(ElfPatch.thumbBranch(0x1b44, 0x1a18))) // bl mtk_drvb_respond_prepare
        assertEquals("fff789ff", hex(ElfPatch.thumbBranch(0x1b4a, 0x1a60))) // bl mtk_drvb_respond
    }

    @Test fun forwardBl() {
        assertEquals("00f000f8", hex(ElfPatch.thumbBranch(0x1000, 0x1004)))
    }

    @Test(expected = IllegalArgumentException::class) fun oddTargetRejected() {
        ElfPatch.thumbBranch(0x1000, 0x1005)
    }
}
