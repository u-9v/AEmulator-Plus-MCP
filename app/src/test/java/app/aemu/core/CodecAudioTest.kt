package app.aemu.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test
import app.aemu.core.CodecProtocol as C

class CodecAudioTest {
    @Test fun formatLimits() {
        assertTrue(CodecAudio.validFormat(44100, 2))
        assertTrue(CodecAudio.validFormat(8000, 1))
        assertTrue(CodecAudio.validFormat(192000, 16))
        assertFalse(CodecAudio.validFormat(3999, 2))
        assertFalse(CodecAudio.validFormat(192001, 2))
        assertFalse(CodecAudio.validFormat(44100, 0))
        assertFalse(CodecAudio.validFormat(44100, 17))
        assertTrue(CodecAudio.isAudio("audio/opus"))
        assertFalse(CodecAudio.isAudio("video/av01"))
    }

    @Test fun piecesAreWholeSampleFramesThatFitTheGuestBuffer() {
        assertEquals(32768, CodecAudio.pieceSize(32768, 2))
        assertEquals("6 channels: 12-byte frames", 32760, CodecAudio.pieceSize(32768, 6))
        assertEquals("no limit sent: a default", 32768, CodecAudio.pieceSize(0, 2))
        assertEquals("never less than one frame", 4, CodecAudio.pieceSize(3, 2))
        for (ch in 1..8) for (limit in intArrayOf(1000, 4096, 32768)) {
            val total = 100_000 / CodecAudio.frameSize(ch) * CodecAudio.frameSize(ch)
            val pieces = CodecAudio.pieces(total, limit, ch)
            assertEquals("covers everything, $ch ch, limit $limit", total, pieces.sumOf { it.second })
            var at = 0
            for ((off, len) in pieces) { assertEquals("contiguous", at, off); assertEquals("whole frames", 0, len % CodecAudio.frameSize(ch)); assertTrue("fits", len <= maxOf(limit, CodecAudio.frameSize(ch))); at += len }
        }
        assertEquals(emptyList<Pair<Int, Int>>(), CodecAudio.pieces(0, 4096, 2))
        assertEquals(listOf(0 to 4096, 4096 to 4096, 8192 to 1808), CodecAudio.pieces(10000, 4096, 2))
    }

    @Test fun ptsAdvancesByWhatCameBefore() {
        assertEquals(1_000_000L, CodecAudio.ptsAt(1_000_000L, 0, 48000, 2))
        assertEquals("48000 stereo frames per second = 192000 bytes", 2_000_000L, CodecAudio.ptsAt(1_000_000L, 192000, 48000, 2))
        assertEquals("1024 frames at 44100 Hz", 23219L, CodecAudio.ptsAt(0L, 1024 * 4, 44100, 2))
        assertEquals("mono", 500_000L, CodecAudio.ptsAt(0L, 16000, 16000, 1))
    }

    @Test fun pcm16PassesThrough() {
        val src = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 5, 6)); src.position(2)
        val dst = ByteArray(8)
        assertEquals(4, CodecAudio.toPcm16(src, CodecAudio.ENC_PCM_16, dst))
        assertArrayEquals(byteArrayOf(3, 4, 5, 6), dst.copyOf(4))
        assertEquals("the source is not consumed", 2, src.position())
    }

    @Test fun floatIsScaledAndClipped() {
        val f = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        f.putFloat(0f).putFloat(0.5f).putFloat(-1f).putFloat(2f).flip()
        val dst = ByteArray(8)
        assertEquals(8, CodecAudio.toPcm16(f, CodecAudio.ENC_PCM_FLOAT, dst))
        val s = ByteBuffer.wrap(dst).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        assertEquals(0, s.get(0).toInt())
        assertEquals(16384, s.get(1).toInt())
        assertEquals(-32768, s.get(2).toInt())
        assertEquals("clipped", 32767, s.get(3).toInt())
        assertEquals(8, CodecAudio.pcm16Size(16, CodecAudio.ENC_PCM_FLOAT))
    }

    @Test fun eightBitIsWidened() {
        val src = ByteBuffer.wrap(byteArrayOf(128.toByte(), 0, 255.toByte()))
        val dst = ByteArray(6)
        assertEquals(6, CodecAudio.toPcm16(src, CodecAudio.ENC_PCM_8, dst))
        val s = ByteBuffer.wrap(dst).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        assertEquals(0, s.get(0).toInt()); assertEquals(-32768, s.get(1).toInt()); assertEquals(127 shl 8, s.get(2).toInt())
        assertEquals(6, CodecAudio.pcm16Size(3, CodecAudio.ENC_PCM_8))
    }

    @Test fun formatEventLayoutIsWhatThePluginReads() {
        val b = CodecAudio.formatPayload(48000, 6)
        assertEquals(17, b.size)
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(48000, bb.int); assertEquals(6, bb.int); assertEquals(16, bb.int)
    }
}
