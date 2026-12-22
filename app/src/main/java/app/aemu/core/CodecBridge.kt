/* Added for AEmulator Plus (2026-12-13): host codec passthrough. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.LocalSocket
import android.os.Build
import android.os.Bundle
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import app.aemu.core.CodecEmu.HostCodec
import app.aemu.core.CodecProtocol as C

/**
 * The host half of hardware codec passthrough (docs/emulated-codec.md). The guest's media codec service loads native/codechal's OMX
 * plugin, which connects to /dev/aemu_codec once per codec instance. A connection is one session: the guest says what it wants
 * ([C.OP_OPEN]), then streams compressed data in and gets raw frames back (decoder), or raw frames in and compressed data back
 * (encoder). Every session is one [MediaCodec] on the phone's hardware codec, driven in its synchronous mode by two threads: the
 * connection's own reads the guest's input, the session's pump writes what the codec produces.
 */
class CodecBridge(
    paths: VmPaths,
    private val enabled: () -> Boolean,
    private val log: (String) -> Unit,
) {
    private val server = UnixServer(File(paths.root, CodecEmu.SOCKET_PATH), "codec") { socket -> serveClient(socket) }
    private val live = ConcurrentHashMap.newKeySet<Conn>()
    private val connections = AtomicInteger(0)

    /** what the guest is offered (empty until [serve]) */
    @Volatile var codecs: List<HostCodec> = emptyList()
        private set
    /** codec sessions running now */
    val sessions: Int get() = live.count { it.session != null }
    @Volatile var lastError: String = ""
        private set

    /** Asks the host which hardware codecs it can offer the guest (none while the setting is off); what [TreeFixer.prepareCodec] declares and [serve] offers. */
    fun probeNow(): List<HostCodec> {
        codecs = if (enabled()) CodecEmu.select(probe()) else emptyList()
        return codecs
    }

    /** Opens the socket; false when the setting is off or the host has no hardware codec to offer. */
    fun serve(): Boolean {
        if (!enabled()) return false
        val found = codecs.ifEmpty { probeNow() }
        if (found.isEmpty()) { log("codec: the host has no hardware video codec to offer, the guest keeps its software codecs"); return false }
        log("codec: ${found.joinToString { "${it.name} (${CodecEmu.omxName(it.kind, it.mime)})" }}")
        return server.start(log)
    }

    fun stop() {
        server.stop()
        for (c in live.toList()) c.shutdown()
        live.clear()
        connections.set(0)
    }

    // ---- one connection ----------------------------------------------------------------------------------------------------------

    /** Frames out to the guest. [lock] also orders a flush's answer against the frames the pump sends (see [Session.flush]). */
    private class Out(private val os: OutputStream) {
        val lock = ReentrantLock()
        @Volatile var broken = false
        /** header and data go out together; false when the guest is gone */
        fun send(head: ByteArray, data: ByteArray? = null, off: Int = 0, len: Int = 0): Boolean = lock.withLock {
            if (broken) return false
            try {
                os.write(head)
                if (data != null && len > 0) os.write(data, off, len)
                os.flush()
                true
            } catch (e: Exception) { broken = true; false }
        }
    }

    private inner class Conn(val socket: LocalSocket, val out: Out) {
        @Volatile var session: Session? = null
        fun shutdown() { runCatching { socket.close() }; session?.close() }
    }

    private fun readFully(i: InputStream, b: ByteArray, off: Int = 0, len: Int = b.size): Boolean {
        var n = 0
        while (n < len) {
            val r = try { i.read(b, off + n, len - n) } catch (e: Exception) { -1 }
            if (r <= 0) return false
            n += r
        }
        return true
    }

    private fun serveClient(socket: LocalSocket) {
        val input = socket.inputStream
        val out = Out(socket.outputStream)
        val conn = Conn(socket, out)
        live += conn
        var counted = false
        try {
            val head = ByteArray(9)
            while (true) {
                if (!readFully(input, head)) break
                val h = C.le(head)
                val len = h.int; val op = head[4].toInt() and 0xFF; val id = h.getInt(5)
                if (len < 5 || len > C.MAX_FRAME) break
                val n = len - 5
                if (op != C.OP_INPUT && n > C.MAX_CTL) break
                val p = ByteArray(n)
                if (n > 0 && !readFully(input, p)) break
                when (op) {
                    C.OP_HELLO -> {
                        val ok = n >= 6 && p[0] == 'C'.code.toByte() && p[1] == 'D'.code.toByte() && p[2] == 'C'.code.toByte() && p[3] == '1'.code.toByte() && p[4].toInt() == C.VERSION
                        val used = connections.get()
                        val extra = C.le(8).putInt(used).putInt(CodecEmu.MAX_SESSIONS).array()
                        if (!ok) { out.send(C.resp(id, C.ST_BAD, extra)); break }
                        if (connections.incrementAndGet() > CodecEmu.MAX_SESSIONS) { connections.decrementAndGet(); out.send(C.resp(id, C.ST_BUSY, extra)); break }
                        counted = true
                        out.send(C.resp(id, C.ST_OK, extra))
                    }
                    C.OP_CAPS -> out.send(C.resp(id, C.ST_OK, C.encodeCaps(CodecEmu.caps(codecs))))
                    C.OP_OPEN -> {
                        if (!counted || conn.session != null) { out.send(C.resp(id, C.ST_BAD)); break }
                        val st = open(conn, p)
                        out.send(C.resp(id, st))
                        if (st != C.ST_OK) break
                    }
                    C.OP_INPUT -> {
                        val s = conn.session ?: break
                        if (n < 16) break
                        val b = C.le(p)
                        val pts = b.long; val flags = b.int; val dl = b.int
                        if (dl < 0 || dl != n - 16) break
                        if (!s.input(pts, flags, p, 16, dl)) break
                    }
                    C.OP_FLUSH -> { val s = conn.session ?: break; s.flush(id) }
                    C.OP_CONFIG -> { if (n >= 8) { val b = C.le(p); conn.session?.config(b.int, b.int) } }
                    C.OP_CLOSE -> break
                    else -> {}
                }
            }
        } catch (e: Throwable) {
            lastError = e.toString()
            log("codec: connection failed: $e")
        } finally {
            conn.session?.close()
            conn.session = null
            if (counted) connections.decrementAndGet()
            live -= conn
        }
    }

    private fun open(conn: Conn, payload: ByteArray): Int {
        val o = C.Open.decode(payload) ?: return C.ST_BAD
        val hc = codecs.firstOrNull { it.kind == o.kind && it.mime == o.mime } ?: return C.ST_UNSUPPORTED
        if (o.audio) {   // width = sample rate, height = channels
            if (!CodecAudio.validFormat(o.width, o.height) || o.width > hc.maxWidth || o.height > hc.maxHeight) {
                log("codec: ${hc.name}: ${o.width} Hz, ${o.height} channel(s) is outside ${hc.maxWidth} Hz, ${hc.maxHeight} channel(s)")
                return C.ST_UNSUPPORTED
            }
        } else if (o.width < 16 || o.height < 16 || o.width > hc.maxWidth || o.height > hc.maxHeight || o.width > 8192 || o.height > 8192) {
            log("codec: ${hc.name}: ${o.width}x${o.height} is outside ${hc.maxWidth}x${hc.maxHeight}")
            return C.ST_UNSUPPORTED
        }
        val sameKind = live.count { c -> c.session?.hc?.name == hc.name }
        if (hc.maxInstances in 1..sameKind) { log("codec: ${hc.name}: ${hc.maxInstances} instance(s) already run"); return C.ST_BUSY }
        return try {
            val s = Session(o, hc, conn.out)
            conn.session = s
            s.start()
            val what = if (o.audio) "${o.width} Hz, ${o.height} channel(s)" else "${o.width}x${o.height}"
            log("codec: ${hc.name} opened for $what (${if (o.encoder) "encode" else "decode"})")
            C.ST_OK
        } catch (e: Throwable) {
            conn.session?.close(); conn.session = null
            lastError = e.toString()
            log("codec: ${hc.name} would not start: $e")
            C.ST_FAILED
        }
    }

    // ---- one codec -----------------------------------------------------------------------------------------------------------------

    private inner class Session(val o: C.Open, val hc: HostCodec, val out: Out) {
        private lateinit var codec: MediaCodec
        @Volatile private var closed = false
        /** bumped by every flush: output that was taken from the codec before it belongs to the past and is dropped */
        @Volatile private var epoch = 0
        /**
         * Orders [flush] against the pump's dequeueOutputBuffer: a flush that lands while a dequeue is in progress cancels it and the
         * call throws IllegalStateException, which used to be reported as a codec error and ended the session on every pause, stop and
         * seek. The dequeue holds the (fair) lock for at most its 10 ms timeout, the flush takes it for the whole flush.
         */
        private val codecLock = java.util.concurrent.locks.ReentrantLock(true)
        /** true from the start of a flush until its answer has gone out: what the pump sees fail in that time belongs to the flush */
        @Volatile private var flushing = false
        private val csd = ArrayList<ByteArray>()
        private var pump: Thread? = null
        private var sentW = 0
        private var sentH = 0
        private var frame = ByteArray(0)
        private var au = ByteArray(0)
        // audio decoder output: what the host codec reports (the pump thread owns these), and what the guest was told last
        private var pcm = ByteArray(0)
        private var outRate = o.width
        private var outChannels = o.height
        private var outEncoding = CodecAudio.ENC_PCM_16
        private var sentRate = 0
        private var sentChannels = 0

        fun start() {
            codec = MediaCodec.createByCodecName(hc.name)
            try {
                configure(withProfile = true)
            } catch (e: Exception) {
                if (!o.encoder || (o.profile == 0 && o.level == 0 && !o.audio)) throw e
                runCatching { codec.release() }
                codec = MediaCodec.createByCodecName(hc.name)
                configure(withProfile = false)   // the host codec does not take the guest's profile / level: its own default
            }
            codec.start()
            pump = Thread({ pumpLoop() }, "codec-pump").apply { isDaemon = true; start() }
        }

        /** An audio codec: sample rate and channels from OPEN; an encoder gets its bit rate and AAC object type (FLAC its compression level). */
        private fun configureAudio(withProfile: Boolean) {
            val f = MediaFormat.createAudioFormat(o.mime, o.width, o.height)
            if (o.encoder) {
                if (o.bitrate > 0) f.setInteger(MediaFormat.KEY_BIT_RATE, minOf(o.bitrate, hc.maxBitrate.takeIf { it > 0 } ?: Int.MAX_VALUE))
                if (withProfile && o.mime == "audio/mp4a-latm" && o.profile != 0) f.setInteger(MediaFormat.KEY_AAC_PROFILE, o.profile)   // OMX and MediaCodec number the AAC object types alike
                if (o.mime == "audio/flac") f.setInteger(MediaFormat.KEY_FLAC_COMPRESSION_LEVEL, o.gopFrames.coerceIn(0, 8))
                codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } else {
                f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 shl 18)
                codec.configure(f, null, null, 0)
            }
        }

        private fun configure(withProfile: Boolean) {
            if (o.audio) { configureAudio(withProfile); return }
            val f = MediaFormat.createVideoFormat(o.mime, o.width, o.height)
            val fps = if (o.fps in 1..240) o.fps else 30
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            f.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            if (o.encoder) {
                f.setInteger(MediaFormat.KEY_BIT_RATE, if (o.bitrate > 0) minOf(o.bitrate, hc.maxBitrate.takeIf { it > 0 } ?: Int.MAX_VALUE) else 1_000_000)
                f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, C.iFrameIntervalSeconds(o.gopFrames, fps))
                if (o.bitrateMode in 0..2) f.setInteger(MediaFormat.KEY_BITRATE_MODE, o.bitrateMode)
                if (withProfile && o.profile != 0) f.setInteger(MediaFormat.KEY_PROFILE, o.profile)
                if (withProfile && o.level != 0) f.setInteger(MediaFormat.KEY_LEVEL, o.level)
                if (o.flags and C.OPEN_PREPEND_HEADERS != 0) f.setInteger("prepend-sps-pps-to-idr-frames", 1)
                codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } else {
                f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(1 shl 20, o.width * o.height * 3 / 4))
                codec.configure(f, null, null, 0)
            }
        }

        fun close() {
            if (closed) return
            closed = true
            pump?.let { t -> if (t !== Thread.currentThread()) runCatching { t.join(1000) } }
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }

        // ---- guest -> codec

        /** one input buffer from the guest; false when the session is over */
        fun input(pts: Long, flags: Int, p: ByteArray, off: Int, len: Int): Boolean {
            if (closed) return false
            val eos = flags and C.F_EOS != 0
            val config = flags and C.F_CONFIG != 0
            if (config && !o.encoder && csd.size < 4) csd += p.copyOfRange(off, off + len)
            return queue(pts, if (config) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0, eos, p, off, len)
        }

        /** the next free input buffer; -1 when the session is over (or the codec failed: the guest has been told) */
        private fun nextInput(): Int {
            while (true) {
                if (closed) return -1
                val idx = try { codec.dequeueInputBuffer(20_000) } catch (e: Exception) { fail("input: $e"); return -1 }
                if (idx >= 0) return idx   // else the codec is full: the guest's socket backs up, which is the flow control
            }
        }

        /** An audio encoder's PCM: the codec's input buffer may be smaller than the guest's, so it goes in pieces, each with its own pts. */
        private fun queuePcm(pts: Long, eos: Boolean, p: ByteArray, off: Int, len: Int): Boolean {
            val eosFlag = if (eos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
            if (len == 0) {
                val idx = nextInput(); if (idx < 0) return false
                return try { codec.queueInputBuffer(idx, 0, 0, pts, eosFlag); true } catch (e: Exception) { fail("input: $e") }
            }
            val fs = CodecAudio.frameSize(o.height)
            var done = 0
            while (done < len) {
                val idx = nextInput(); if (idx < 0) return false
                try {
                    val buf = codec.getInputBuffer(idx)
                    if (buf == null || buf.capacity() < fs) { codec.queueInputBuffer(idx, 0, 0, pts, 0); return fail("input: the codec's input buffer is smaller than a sample frame") }
                    buf.clear()
                    var n = minOf(len - done, buf.capacity())
                    if (n < len - done) n = n / fs * fs   // whole sample frames, except the last piece
                    buf.put(p, off + done, n)
                    val last = done + n >= len
                    codec.queueInputBuffer(idx, 0, n, CodecAudio.ptsAt(pts, done, o.width, o.height), if (last) eosFlag else 0)
                    done += n
                } catch (e: Exception) { return fail("input: $e") }
            }
            return true
        }

        private fun queue(pts: Long, codecFlags: Int, eos: Boolean, p: ByteArray, off: Int, len: Int): Boolean {
            if (o.audio && o.encoder) return queuePcm(pts, eos, p, off, len)
            val idx = nextInput()
            if (idx < 0) return false
            val fl = codecFlags or (if (eos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
            return try {
                if (o.encoder) {
                    if (len == 0) { codec.queueInputBuffer(idx, 0, 0, pts, fl); return true }
                    if (len < C.frameBytes(o.width, o.height)) { codec.queueInputBuffer(idx, 0, 0, pts, 0); return fail("input: a ${len} byte frame, ${C.frameBytes(o.width, o.height)} expected") }
                    putFrame(idx, p, off)
                    codec.queueInputBuffer(idx, 0, o.width * o.height * 3 / 2, pts, fl)
                } else {
                    val buf = codec.getInputBuffer(idx)
                    if (buf == null || buf.capacity() < len) {
                        codec.queueInputBuffer(idx, 0, 0, pts, 0)
                        return fail("input: a $len byte access unit does not fit the codec's ${buf?.capacity()} byte buffer")
                    }
                    buf.clear(); buf.put(p, off, len)
                    codec.queueInputBuffer(idx, 0, len, pts, fl)
                }
                true
            } catch (e: Exception) { fail("input: $e") }
        }

        private fun putFrame(idx: Int, p: ByteArray, off: Int) {
            val img: Image? = codec.getInputImage(idx)
            if (img != null) {
                val pl = img.planes
                CodecFrames.unpack(o.width, o.height, o.fmt, p, off, plane(pl[0]), plane(pl[1]), plane(pl[2]))
                return
            }
            // no Image (old codec): the buffer has the colour format the codec reports, rows as wide as the picture
            val buf = codec.getInputBuffer(idx) ?: throw IllegalStateException("no input buffer")
            val semi = codec.inputFormat.getInteger(MediaFormat.KEY_COLOR_FORMAT) == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
            val w = o.width; val h = o.height
            buf.clear()
            val y = CodecFrames.Plane(buf, w, 1, 0)
            if (semi) CodecFrames.unpack(w, h, o.fmt, p, off, y, CodecFrames.Plane(buf, w, 2, w * h), CodecFrames.Plane(buf, w, 2, w * h + 1))
            else CodecFrames.unpack(w, h, o.fmt, p, off, y, CodecFrames.Plane(buf, w / 2, 1, w * h), CodecFrames.Plane(buf, w / 2, 1, w * h + w / 2 * (h / 2)))
        }

        private fun plane(p: Image.Plane) = CodecFrames.Plane(p.buffer, p.rowStride, p.pixelStride)

        /**
         * Drops what the codec holds and answers (the guest drops frames until the answer, then trusts them). The answer goes out under the
         * output lock after the epoch moved on, so no frame of the old stream can follow it. A decoder gets its codec-specific data again:
         * flush() discards what was queued as a config buffer.
         */
        fun flush(id: Int) {
            flushing = true
            try {
                try {
                    codecLock.withLock {
                        codec.flush()
                        if (!o.encoder) for (d in csd) {
                            val idx = codec.dequeueInputBuffer(100_000)
                            if (idx < 0) break
                            val b = codec.getInputBuffer(idx) ?: break
                            b.clear(); b.put(d)
                            codec.queueInputBuffer(idx, 0, d.size, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                        }
                    }
                } catch (e: Exception) { log("codec: ${hc.name}: flush: $e") }
                out.lock.withLock { epoch++; out.send(C.resp(id, C.ST_OK)) }
            } finally { flushing = false }
        }

        fun config(key: Int, value: Int) {
            if (closed) return
            try {
                when (key) {
                    C.CFG_BITRATE -> if (o.encoder && !o.audio && value > 0) codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, value) })
                    C.CFG_SYNC -> if (o.encoder && !o.audio) codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                    else -> {}   // frame rate: the encoder takes the one it was configured with
                }
            } catch (e: Exception) { log("codec: ${hc.name}: config $key: $e") }
        }

        private fun fail(why: String): Boolean {
            lastError = "${hc.name}: $why"
            log("codec: ${hc.name}: $why")
            val m = C.errorPayload(why)
            out.send(C.header(C.EV_ERROR, 0, m.size), m, 0, m.size)
            return false
        }

        // ---- codec -> guest

        private fun pumpLoop() {
            val info = MediaCodec.BufferInfo()
            while (!closed && !out.broken) {
                val seen = epoch
                val idx = try { codecLock.withLock { codec.dequeueOutputBuffer(info, 10_000) } } catch (e: Exception) {
                    if (closed) return
                    if (flushing || seen != epoch) continue   // a flush's doing, not the codec's
                    fail("output: $e"); return
                }
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER || idx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> continue
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { if (o.audio && !o.encoder) readAudioFormat(); continue }   // a picture's size comes from each frame's Image
                    idx >= 0 -> {
                        val ok = try { deliver(idx, info, seen); true } catch (e: Exception) {
                            when {
                                closed -> false
                                flushing || seen != epoch -> { log("codec: ${hc.name}: output dropped by a flush: $e"); true }   // its buffer index went stale
                                else -> { fail("output: $e"); false }
                            }
                        }
                        try { codec.releaseOutputBuffer(idx, false) } catch (_: Exception) {}
                        if (!ok) return   // the guest has been told; the session ends with its connection
                    }
                }
            }
        }

        private fun deliver(idx: Int, info: MediaCodec.BufferInfo, seen: Int) {
            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            if (info.size > 0) {   // an encoder's codec config is data for the guest as well (flagged); a decoder has none
                if (o.encoder) deliverAu(idx, info, seen)
                else if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) { if (o.audio) deliverPcm(idx, info, seen) else deliverFrame(idx, info, seen) }
            }
            if (eos) out.lock.withLock { if (seen == epoch) out.send(C.header(C.EV_EOS, 0, 0)) }
        }

        private fun deliverAu(idx: Int, info: MediaCodec.BufferInfo, seen: Int) {
            val buf = codec.getOutputBuffer(idx) ?: return
            if (au.size < info.size) au = ByteArray(info.size)
            buf.position(info.offset); buf.limit(info.offset + info.size)
            buf.get(au, 0, info.size)
            val fl = (if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) C.F_KEY else 0) or
                (if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) C.F_CONFIG else 0)
            out.lock.withLock {
                if (seen != epoch) return
                val h = C.le(9 + 16).putInt(5 + 16 + info.size).put(C.EV_AU.toByte()).putInt(0).putLong(info.presentationTimeUs).putInt(fl).putInt(info.size)
                out.send(h.array(), au, 0, info.size)
            }
        }

        /** what the decoder says its output is: sample rate, channels, sample type (a decoder may change them mid-stream, e.g. HE-AAC) */
        private fun readAudioFormat() {
            val f = try { codec.outputFormat } catch (e: Exception) { return }
            if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) outRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) outChannels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            outEncoding = if (f.containsKey("pcm-encoding")) f.getInteger("pcm-encoding") else CodecAudio.ENC_PCM_16
        }

        /** Decoded PCM, as 16-bit, cut into pieces that fit one buffer of the guest's component; the format first when it is new. */
        private fun deliverPcm(idx: Int, info: MediaCodec.BufferInfo, seen: Int) {
            val buf = codec.getOutputBuffer(idx) ?: return
            if (!CodecAudio.validFormat(outRate, outChannels)) { fail("output: $outRate Hz, $outChannels channel(s)"); throw IllegalStateException("unusable audio format") }
            buf.position(info.offset); buf.limit(info.offset + info.size)
            val need = CodecAudio.pcm16Size(info.size, outEncoding)
            if (pcm.size < need) pcm = ByteArray(need)
            val n = CodecAudio.toPcm16(buf, outEncoding, pcm)
            val fs = CodecAudio.frameSize(outChannels)
            val total = n / fs * fs
            out.lock.withLock {
                if (seen != epoch) return
                if (outRate != sentRate || outChannels != sentChannels) {
                    if (!out.send(C.header(C.EV_FORMAT, 0, 17), CodecAudio.formatPayload(outRate, outChannels), 0, 17)) return
                    sentRate = outRate; sentChannels = outChannels
                }
                for ((at, len) in CodecAudio.pieces(total, o.maxOutput, outChannels)) {
                    val hd = C.le(9 + 16).putInt(5 + 16 + len).put(C.EV_FRAME.toByte()).putInt(0)
                        .putLong(CodecAudio.ptsAt(info.presentationTimeUs, at, outRate, outChannels)).putInt(0).putInt(len)
                    if (!out.send(hd.array(), pcm, at, len)) return
                }
            }
        }

        private fun deliverFrame(idx: Int, info: MediaCodec.BufferInfo, seen: Int) {
            val img = codec.getOutputImage(idx) ?: throw IllegalStateException("the codec gives no Image for its output")
            try {
                val crop = img.cropRect
                val w = crop.width(); val h = crop.height()   // the visible picture, as the codec reports it
                if (w <= 0 || h <= 0) return
                val n = C.frameBytes(w, h)
                if (frame.size < n) frame = ByteArray(n)
                val pl = img.planes
                CodecFrames.pack(w, h, o.fmt, plane(pl[0]), plane(pl[1]), plane(pl[2]), crop.left, crop.top, frame)
                out.lock.withLock {
                    if (seen != epoch) return
                    if (w != sentW || h != sentH) {
                        val f = C.le(17).putInt(w).putInt(h).putInt(C.stride(w)).putInt(C.sliceHeight(h)).put(o.fmt.toByte())
                        if (!out.send(C.header(C.EV_FORMAT, 0, 17), f.array(), 0, 17)) return
                        sentW = w; sentH = h
                    }
                    val hd = C.le(9 + 16).putInt(5 + 16 + n).put(C.EV_FRAME.toByte()).putInt(0).putLong(info.presentationTimeUs)
                        .putInt(if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) C.F_KEY else 0).putInt(n)
                    out.send(hd.array(), frame, 0, n)
                }
            } finally { img.close() }
        }
    }

    companion object {
        /** the host's codecs for the formats the plugin knows, as MediaCodecList lists them (before [CodecEmu.select]) */
        fun probe(): List<HostCodec> {
            val out = ArrayList<HostCodec>()
            val infos = try { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos } catch (e: Exception) { return out }
            for (info in infos) {
                for (f in CodecEmu.FORMATS) {
                    if (info.supportedTypes.none { it.equals(f.mime, true) }) continue
                    try {
                        val caps = info.getCapabilitiesForType(f.mime)
                        val hw = if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated && !info.isSoftwareOnly else true
                        if (f.audio) {
                            val ac = caps.audioCapabilities ?: continue
                            val rates = ac.supportedSampleRateRanges   // null for a codec that takes any rate: then what a guest can ask for
                            out += HostCodec(
                                info.name, if (info.isEncoder) C.KIND_ENCODER else C.KIND_DECODER, f.mime, hw,
                                rates?.minOfOrNull { it.lower } ?: CodecAudio.MIN_RATE, 1,
                                rates?.maxOfOrNull { it.upper } ?: 48000, ac.maxInputChannelCount,
                                ac.bitrateRange.upper, 0,
                                if (Build.VERSION.SDK_INT >= 23) caps.maxSupportedInstances else 0,
                            )
                            continue
                        }
                        val vc = caps.videoCapabilities ?: continue
                        out += HostCodec(
                            info.name, if (info.isEncoder) C.KIND_ENCODER else C.KIND_DECODER, f.mime, hw,
                            vc.supportedWidths.lower, vc.supportedHeights.lower, vc.supportedWidths.upper, vc.supportedHeights.upper,
                            vc.bitrateRange.upper, vc.supportedFrameRates.upper.toInt(),
                            if (Build.VERSION.SDK_INT >= 23) caps.maxSupportedInstances else 0,
                        )
                    } catch (_: Exception) {}   // a type the codec lists but cannot describe
                }
            }
            return out
        }
    }
}
