package app.aemu.core

import org.junit.Assert.*
import org.junit.Test
import app.aemu.core.CodecProtocol as C

class CodecProtocolTest {
    private val open = C.Open(C.KIND_ENCODER, "video/avc", 64, 48, 30, 800000, C.FMT_I420, 30, 8, 0x800, 2, C.OPEN_PREPEND_HEADERS)

    @Test fun openRoundTrips() {
        assertEquals(open, C.Open.decode(open.encode()))
        val dec = C.Open(C.KIND_DECODER, "video/x-vnd.on2.vp9", 1920, 1080, 60, 0, C.FMT_NV12, 0, 0, 0, 0, 0)
        assertEquals(dec, C.Open.decode(dec.encode()))
    }

    /** the bytes native/codechal/omx_plugin.c's session_open writes for the same request (tests/plugin_test.c parses exactly these offsets) */
    @Test fun openLayoutIsWhatTheGuestWrites() {
        val e = open.encode()
        val hex = e.joinToString("") { "%02x".format(it) }
        val mime = "video/avc".toByteArray().joinToString("") { "%02x".format(it) }
        assertEquals("01" + "0900" + mime + "40000000" + "30000000" + "1e000000" + "00350c00" + "00" + "1e000000" + "08000000" + "00080000" + "02" + "01000000", hex)
    }

    @Test fun badOpenIsRefused() {
        assertNull(C.Open.decode(ByteArray(0)))
        assertNull(C.Open.decode(open.encode().copyOf(open.encode().size - 1)))
        val e = open.encode(); e[0] = 7
        assertNull("unknown kind", C.Open.decode(e))
        assertNull("unknown pixel format", C.Open.decode(open.copy(fmt = 9).encode()))
        val lie = open.encode(); lie[1] = 0x7f   // a string longer than the frame
        assertNull(C.Open.decode(lie))
    }

    @Test fun capsRoundTrip() {
        val caps = listOf(C.Cap(C.KIND_DECODER, "video/avc", 4096, 2160, 0, 60), C.Cap(C.KIND_ENCODER, "video/hevc", 3840, 2160, 40_000_000, 30))
        assertEquals(caps, C.decodeCaps(C.encodeCaps(caps)))
        assertEquals(emptyList<C.Cap>(), C.decodeCaps(C.encodeCaps(emptyList())))
        assertNull(C.decodeCaps(C.encodeCaps(caps).copyOf(10)))
    }

    @Test fun framing() {
        val h = C.header(C.EV_FRAME, 0, 100)
        assertEquals(9, h.size)
        val b = C.le(h)
        assertEquals(105, b.int); assertEquals(C.EV_FRAME, h[4].toInt() and 0xFF)
        val r = C.resp(7, C.ST_BUSY, byteArrayOf(1, 2))
        val rb = C.le(r)
        assertEquals(5 + 4 + 2, rb.int); assertEquals(C.OP_RESP, r[4].toInt()); assertEquals(7, rb.getInt(5)); assertEquals(C.ST_BUSY, rb.getInt(9))
        assertEquals(9 + 4 + 2, r.size)
    }

    @Test fun layoutMatchesTheGuest() {
        assertEquals(4608, C.frameBytes(64, 48))
        assertEquals(1920 * 1088 * 3 / 2, C.frameBytes(1920, 1080))   // 16 aligned rows, as cd_frame_bytes
        assertEquals(80, C.stride(70)); assertEquals(48, C.sliceHeight(41))
        assertEquals(C.stride(64), 64)
    }

    @Test fun iFrameInterval() {
        assertEquals(1, C.iFrameIntervalSeconds(0, 30))
        assertEquals(1, C.iFrameIntervalSeconds(30, 30))
        assertEquals(2, C.iFrameIntervalSeconds(31, 30))
        assertEquals(60, C.iFrameIntervalSeconds(100000, 30))
        assertEquals(1, C.iFrameIntervalSeconds(10, 0))
    }

    @Test fun errorPayloadIsBounded() {
        val p = C.errorPayload("x".repeat(5000))
        val b = C.le(p)
        assertEquals(C.ST_FAILED, b.int)
        assertEquals(1000, b.short.toInt() and 0xFFFF)
        assertEquals(4 + 2 + 1000, p.size)
    }

    @Test fun audioOpenCarriesTheOutputBufferSize() {
        val aac = C.Open(C.KIND_DECODER, "audio/mp4a-latm", 44100, 2, 0, 128000, C.FMT_I420, 0, 2, 0, 0, 0, maxOutput = 32768)
        assertTrue(aac.audio)
        val back = C.Open.decode(aac.encode())
        assertEquals(aac, back)
        assertEquals(32768, back!!.maxOutput)
        val video = C.Open(C.KIND_DECODER, "video/av01", 1920, 1080, 30, 0, C.FMT_NV12, 0, 0, 0, 0, 0)
        assertFalse(video.audio)
        assertEquals("a video OPEN is the same bytes as before: the size is appended for audio only", aac.encode().size - 4, aac.copy(mime = "video/mp4a-latm").encode().size)
        assertEquals(47, video.encode().size)
    }

    @Test fun audioOpenWithoutTheSizeStillDecodes() {
        // a plugin from before the size existed
        val old = C.Open(C.KIND_DECODER, "audio/opus", 48000, 2, 0, 0, C.FMT_I420, 0, 0, 0, 0, 0)
        val bytes = old.encode().copyOf(old.encode().size - 4)
        val back = C.Open.decode(bytes)
        assertNotNull(back)
        assertEquals(0, back!!.maxOutput)
        assertEquals(48000, back.width)
    }
}
