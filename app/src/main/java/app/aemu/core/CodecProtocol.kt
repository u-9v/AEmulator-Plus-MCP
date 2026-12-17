/* Added for AEmulator Plus (2026-12-13): host codec passthrough. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The wire protocol of the host codec bridge (/dev/aemu_codec, docs/emulated-codec.md); the guest half is native/codechal/codec_core.h.
 * Framing as in the Bluetooth and GPS bridges: u32le length (= 5 + payload), u8 op, u32le id, payload, little endian; a string is u16 length
 * and UTF-8. Every request with an answer gets one [OP_RESP] with the same id (i32 status, then data); events from the host (op >= 0x90)
 * come at any time with id 0. One connection is one codec instance.
 */
object CodecProtocol {
    const val VERSION = 1
    /** the largest frame either side sends: a 4K raw frame is 12 MB */
    const val MAX_FRAME = 48 shl 20
    /** the largest control frame (everything but frame data) */
    const val MAX_CTL = 4096

    // guest -> host
    const val OP_HELLO = 0x01
    const val OP_CAPS = 0x02
    const val OP_OPEN = 0x10
    const val OP_INPUT = 0x11
    const val OP_FLUSH = 0x12
    const val OP_CONFIG = 0x13
    const val OP_CLOSE = 0x14
    const val OP_RESP = 0x7F
    // host -> guest
    const val EV_FORMAT = 0x90
    const val EV_FRAME = 0x91
    const val EV_AU = 0x92
    const val EV_EOS = 0x93
    const val EV_ERROR = 0x94

    const val F_KEY = 1
    const val F_CONFIG = 2
    const val F_EOS = 4

    const val KIND_DECODER = 0
    const val KIND_ENCODER = 1
    const val FMT_I420 = 0
    const val FMT_NV12 = 1

    const val CFG_BITRATE = 1
    const val CFG_SYNC = 2
    const val CFG_FRAMERATE = 3

    const val OPEN_PREPEND_HEADERS = 1

    const val ST_OK = 0
    const val ST_BUSY = -1
    const val ST_BAD = -2
    const val ST_UNSUPPORTED = -3
    const val ST_FAILED = -4

    // the frame layout both sides compute from the picture size: rows 16 apart, 16 rows per slice
    fun align16(v: Int) = (v + 15) and 15.inv()
    fun stride(width: Int) = align16(width)
    fun sliceHeight(height: Int) = align16(height)
    fun frameBytes(width: Int, height: Int) = stride(width) * sliceHeight(height) * 3 / 2

    fun le(n: Int): ByteBuffer = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    fun le(b: ByteArray, off: Int = 0, len: Int = b.size - off): ByteBuffer = ByteBuffer.wrap(b, off, len).order(ByteOrder.LITTLE_ENDIAN)

    /** a frame header: length (5 + [payload]), op, id */
    fun header(op: Int, id: Int, payload: Int): ByteArray {
        val b = le(9)
        b.putInt(5 + payload).put(op.toByte()).putInt(id)
        return b.array()
    }

    /** the answer to a request: i32 status then [extra] */
    fun resp(id: Int, status: Int, extra: ByteArray = ByteArray(0)): ByteArray {
        val b = le(9 + 4 + extra.size)
        b.putInt(5 + 4 + extra.size).put(OP_RESP.toByte()).putInt(id).putInt(status).put(extra)
        return b.array()
    }

    fun putString(b: ByteBuffer, s: String) {
        val raw = s.toByteArray(Charsets.UTF_8)
        b.putShort(raw.size.toShort()).put(raw)
    }

    fun getString(b: ByteBuffer): String? {
        if (b.remaining() < 2) return null
        val n = b.short.toInt() and 0xFFFF
        if (n > b.remaining()) return null
        val raw = ByteArray(n)
        b.get(raw)
        return String(raw, Charsets.UTF_8)
    }

    /** what a decoder or encoder the guest asks for looks like (OP_OPEN) */
    data class Open(
        val kind: Int, val mime: String, val width: Int, val height: Int, val fps: Int, val bitrate: Int, val fmt: Int,
        val gopFrames: Int, val profile: Int, val level: Int, val bitrateMode: Int, val flags: Int,
        /** audio only: the size of one output buffer of the guest's component (a decoder's PCM is cut to it); 0 = not sent */
        val maxOutput: Int = 0,
    ) {
        val encoder get() = kind == KIND_ENCODER
        /** audio: [width] is the sample rate and [height] the channel count (see [CodecAudio]) */
        val audio get() = CodecAudio.isAudio(mime)

        fun encode(): ByteArray {
            val m = mime.toByteArray(Charsets.UTF_8)
            val b = le(1 + 2 + m.size + 4 * 4 + 1 + 4 * 3 + 1 + 4 + (if (audio) 4 else 0))
            b.put(kind.toByte()); putString(b, mime)
            b.putInt(width).putInt(height).putInt(fps).putInt(bitrate).put(fmt.toByte())
            b.putInt(gopFrames).putInt(profile).putInt(level).put(bitrateMode.toByte()).putInt(flags)
            if (audio) b.putInt(maxOutput)
            return b.array()
        }

        companion object {
            fun decode(p: ByteArray): Open? {
                val b = le(p)
                if (b.remaining() < 1) return null
                val kind = b.get().toInt()
                val mime = getString(b) ?: return null
                if (b.remaining() < 4 * 4 + 1 + 4 * 3 + 1 + 4) return null
                val w = b.int; val h = b.int; val fps = b.int; val br = b.int; val fmt = b.get().toInt()
                val gop = b.int; val profile = b.int; val level = b.int; val mode = b.get().toInt(); val flags = b.int
                if (kind != KIND_DECODER && kind != KIND_ENCODER) return null
                if (fmt != FMT_I420 && fmt != FMT_NV12) return null
                val maxOut = if (CodecAudio.isAudio(mime) && b.remaining() >= 4) b.int else 0
                return Open(kind, mime, w, h, fps, br, fmt, gop, profile, level, mode, flags, maxOut)
            }
        }
    }

    /** one codec the host can run (OP_CAPS answer) */
    data class Cap(val kind: Int, val mime: String, val maxWidth: Int, val maxHeight: Int, val maxBitrate: Int, val maxFps: Int)

    fun encodeCaps(caps: List<Cap>): ByteArray {
        val b = le(2 + caps.sumOf { 1 + 2 + it.mime.toByteArray(Charsets.UTF_8).size + 16 })
        b.putShort(caps.size.toShort())
        for (c in caps) { b.put(c.kind.toByte()); putString(b, c.mime); b.putInt(c.maxWidth).putInt(c.maxHeight).putInt(c.maxBitrate).putInt(c.maxFps) }
        return b.array()
    }

    fun decodeCaps(p: ByteArray): List<Cap>? {
        val b = le(p)
        if (b.remaining() < 2) return null
        val n = b.short.toInt() and 0xFFFF
        val out = ArrayList<Cap>()
        repeat(n) {
            if (b.remaining() < 1) return null
            val kind = b.get().toInt()
            val mime = getString(b) ?: return null
            if (b.remaining() < 16) return null
            out += Cap(kind, mime, b.int, b.int, b.int, b.int)
        }
        return out
    }

    /** the payload of an [EV_ERROR]: i32 code, then the message */
    fun errorPayload(message: String): ByteArray {
        val m = message.toByteArray(Charsets.UTF_8).let { if (it.size > 1000) it.copyOf(1000) else it }
        val b = le(4 + 2 + m.size)
        b.putInt(ST_FAILED).putShort(m.size.toShort()).put(m)
        return b.array()
    }

    /** an I-frame interval in whole seconds from a count of frames (the guest's nPFrames + 1) at [fps]; 0 frames = the codec's default of one second */
    fun iFrameIntervalSeconds(gopFrames: Int, fps: Int): Int {
        if (gopFrames <= 0 || fps <= 0) return 1
        return ((gopFrames + fps - 1) / fps).coerceIn(1, 60)
    }
}
