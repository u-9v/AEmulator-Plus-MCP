/* AEmulator Plus addition. GPL-3.0; see LICENSE. */
package app.aemu.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A static recovery carries its own bionic; without a property area its first property read dereferences NULL + 0x80
 * (LG L34C, KitKat: SIGSEGV, PC at `ldr r3,[r6,#16]` with r6 = 0x80, exit 139 right after the UI came up). Static i386 recoveries
 * got the area on 2026-12-13, static ARM ones under the translator on 2026-12-14.
 */
class RecoveryPropertyAreaTest {
    @get:Rule val tmp = TemporaryFolder()

    /** A 84-byte ELF32 little-endian header with one program header of type [phType]. */
    private fun elf(machine: Int, phType: Int): ByteArray {
        val d = ByteArray(84)
        d[0] = 0x7f; d[1] = 'E'.code.toByte(); d[2] = 'L'.code.toByte(); d[3] = 'F'.code.toByte()
        d[4] = 1; d[5] = 1                         // ELF32, little endian
        d[18] = machine.toByte()                   // e_machine
        d[28] = 52                                 // e_phoff
        d[42] = 32                                 // e_phentsize
        d[44] = 1                                  // e_phnum
        d[52] = phType.toByte()                    // p_type
        return d
    }

    private fun bin(bytes: ByteArray): File = tmp.newFile().also { it.writeBytes(bytes) }

    @Test fun staticArmUnderTheTranslatorGetsTheArea() {
        assertTrue(RecoveryImage.needsPropertyArea(bin(elf(40, 1)), GuestArch.ARM, is64 = false, native32 = false))
    }

    @Test fun dynamicArmKeepsItsShims() {
        assertFalse(RecoveryImage.needsPropertyArea(bin(elf(40, 3)), GuestArch.ARM, is64 = false, native32 = false))
    }

    @Test fun staticArmRunNativelyIsLeftAlone() {
        assertFalse(RecoveryImage.needsPropertyArea(bin(elf(40, 1)), GuestArch.ARM, is64 = false, native32 = true))
    }

    @Test fun sixtyFourBitRecoveryIsServedByTheEngine() {
        assertFalse(RecoveryImage.needsPropertyArea(bin(elf(40, 1)), GuestArch.ARM, is64 = true, native32 = false))
        assertFalse(RecoveryImage.needsPropertyArea(bin(elf(3, 1)), GuestArch.X86, is64 = true, native32 = false))
    }

    @Test fun i386StillGetsItWhateverTheBinaryLooksLike() {
        assertTrue(RecoveryImage.needsPropertyArea(bin(elf(3, 1)), GuestArch.X86, is64 = false, native32 = false))
        assertTrue(RecoveryImage.needsPropertyArea(File(tmp.root, "missing"), GuestArch.X86, is64 = false, native32 = false))
    }

    @Test fun unreadableOrNotElfIsNotArmStatic() {
        assertFalse(RecoveryImage.needsPropertyArea(File(tmp.root, "missing"), GuestArch.ARM, is64 = false, native32 = false))
        assertFalse(RecoveryImage.needsPropertyArea(bin(ByteArray(100)), GuestArch.ARM, is64 = false, native32 = false))
    }
}
