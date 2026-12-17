/* Added for AEmulator Plus (2026-12-15): host codec passthrough, audio. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The audio half of the codec passthrough, the parts that are plain arithmetic on bytes (so they run in unit tests):
 * a decoder's output is interleaved 16-bit little-endian PCM, cut into pieces that each fit one output buffer of the guest's OMX
 * component (a whole number of sample frames, the pts of every piece advanced by what came before it), and an encoder's input is the
 * same PCM, which may be larger than the host codec's input buffer and is then fed in pieces the same way.
 *
 * On the wire an audio session reuses the video message fields (docs/emulated-codec.md): OPEN's "width" is the sample rate, its "height"
 * the channel count, its "profile" the AAC object type, its "GOP" the FLAC compression level, with the size of one guest output buffer
 * appended; EV_FORMAT's width / height / stride are sample rate, channels, bits per sample.
 */
object CodecAudio {
    const val BITS = 16
    const val BYTES_PER_SAMPLE = 2
    const val MIN_RATE = 4000
    const val MAX_RATE = 192000
    const val MAX_CHANNELS = 16

    /** the sizes of the AudioFormat.ENCODING_* values the host codecs report in KEY_PCM_ENCODING */
    const val ENC_PCM_16 = 2
    const val ENC_PCM_8 = 3
    const val ENC_PCM_FLOAT = 4

    fun isAudio(mime: String) = mime.startsWith("audio/", ignoreCase = true)

    fun validFormat(sampleRate: Int, channels: Int) = sampleRate in MIN_RATE..MAX_RATE && channels in 1..MAX_CHANNELS

    /** bytes of one sample frame (all channels) */
    fun frameSize(channels: Int) = channels * BYTES_PER_SAMPLE

    /**
     * The most PCM one piece may hold: [limit] (the guest's output buffer, 0 = unknown) rounded down to whole sample frames, never less
     * than one frame, and never more than the protocol carries.
     */
    fun pieceSize(limit: Int, channels: Int): Int {
        val fs = frameSize(channels.coerceAtLeast(1))
        val cap = if (limit > 0) limit else 32768
        return (cap / fs * fs).coerceAtLeast(fs)
    }

    /** presentation time of the byte [offset] of a block that starts at [ptsUs] */
    fun ptsAt(ptsUs: Long, offset: Int, sampleRate: Int, channels: Int): Long =
        ptsUs + offset.toLong() / frameSize(channels) * 1_000_000L / sampleRate.coerceAtLeast(1)

    /** (offset, length) of every piece of a [total] byte block */
    fun pieces(total: Int, limit: Int, channels: Int): List<Pair<Int, Int>> {
        val step = pieceSize(limit, channels)
        val fs = frameSize(channels.coerceAtLeast(1))
        val out = ArrayList<Pair<Int, Int>>()
        var at = 0
        while (at < total) {
            var n = minOf(step, total - at)
            if (n < fs && at + n < total) n = fs
            out += at to n
            at += n
        }
        return out
    }

    /**
     * [src] (the bytes between its position and limit) as 16-bit little-endian PCM in [dst]; the host codec's [encoding] decides how.
     * Returns the bytes written. 16-bit passes through, float is scaled and clipped, 8-bit (unsigned) is widened.
     */
    fun toPcm16(src: ByteBuffer, encoding: Int, dst: ByteArray): Int {
        val s = src.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        when (encoding) {
            ENC_PCM_FLOAT -> {
                val n = s.remaining() / 4
                require(dst.size >= n * 2) { "destination too small" }
                for (i in 0 until n) {
                    val v = (s.float * 32768f).toInt().coerceIn(-32768, 32767)
                    dst[i * 2] = v.toByte(); dst[i * 2 + 1] = (v shr 8).toByte()
                }
                return n * 2
            }
            ENC_PCM_8 -> {
                val n = s.remaining()
                require(dst.size >= n * 2) { "destination too small" }
                for (i in 0 until n) {
                    val v = ((s.get().toInt() and 0xFF) - 128) shl 8
                    dst[i * 2] = v.toByte(); dst[i * 2 + 1] = (v shr 8).toByte()
                }
                return n * 2
            }
            else -> {
                val n = s.remaining()
                require(dst.size >= n) { "destination too small" }
                s.get(dst, 0, n)
                return n
            }
        }
    }

    /** bytes of a decoder's output of [bytes] in [encoding] once it is 16-bit */
    fun pcm16Size(bytes: Int, encoding: Int) = when (encoding) { ENC_PCM_FLOAT -> bytes / 2; ENC_PCM_8 -> bytes * 2; else -> bytes }

    /** EV_FORMAT's payload for audio: sample rate, channels, bits per sample, 0, 0 (the video fields' places) */
    fun formatPayload(sampleRate: Int, channels: Int): ByteArray =
        CodecProtocol.le(17).putInt(sampleRate).putInt(channels).putInt(BITS).putInt(0).put(0).array()
}
