package app.aemu.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Test

/** A libc whose __system_property_read reads the record itself (no _compat callee), as in Android-x86 2.3. */
class LibcPropLayoutInlineReaderTest {
    /** Minimal ELF32 x86: one .dynsym entry for __system_property_read, loading [edi+serial] and lea [edi+serial+4]. */
    private fun libc(serial: Int): ByteArray {
        val b = ByteBuffer.allocate(0x200).order(ByteOrder.LITTLE_ENDIAN)
        b.put(byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 1, 1))
        b.putShort(18, 3)                       // EM_386
        b.putInt(32, 0x40); b.putShort(46, 40); b.putShort(48, 4)
        fun section(i: Int, type: Int, addr: Int, off: Int, size: Int, link: Int) {
            val o = 0x40 + i * 40
            b.putInt(o + 4, type); b.putInt(o + 12, addr); b.putInt(o + 16, off); b.putInt(o + 20, size); b.putInt(o + 24, link)
        }
        section(1, 1, 0x100, 0x100, 0x40, 0)    // .text
        section(2, 11, 0, 0x140, 0x10, 3)       // .dynsym
        section(3, 3, 0, 0x160, 0x40, 0)        // .dynstr
        b.position(0x100)
        b.put(0x8b.toByte()); b.put(0x87.toByte()); b.putInt(serial)        // mov eax,[edi+serial]
        b.put(0x8d.toByte()); b.put(0x87.toByte()); b.putInt(serial + 4)    // lea eax,[edi+serial+4]
        b.putInt(0x140, 1); b.putInt(0x144, 0x100); b.putInt(0x148, 0x20); b.putShort(0x14e, 1)
        b.position(0x161); b.put("__system_property_read".toByteArray())
        return b.array()
    }

    @Test fun longNameLayoutIsDetected() = assertEquals(0x80, LibcPropLayout.serialOffset(libc(0x80)))

    @Test fun classicLayoutStaysClassic() = assertEquals(LibcPropLayout.CLASSIC_NAME_MAX, LibcPropLayout.serialOffset(libc(0x20)))
}
