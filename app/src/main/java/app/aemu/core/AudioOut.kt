package app.aemu.core

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileInputStream

/**
 * Звук гостя. Гостевой HAL (audio.primary.default.so из набора движка) пишет PCM
 * 48 кГц/стерео/16 бит в FIFO /dev/eac, а мы отдаём его в AudioTrack телефона.
 */
class AudioOut(
    private val paths: VmPaths,
    private val log: (String) -> Unit,
    val rate: Int = RATE,
    /** guest PCM channel; MediaTek keeps /dev/eac for its own driver, so ours is /dev/aemu_pcm there */
    private val dev: String = "dev/eac",
) {
    @Volatile private var thread: Thread? = null
    @Volatile private var stop = false
    @Volatile var played = 0L
        private set
    @Volatile var muted = false
    @Volatile var audioCaptureHook: ((ByteArray, Int, Int) -> Unit)? = null

    val fifo: File get() = File(paths.root, dev)

    fun makeFifo() {
        val f = fifo
        val mode = runCatching { Os.stat(f.absolutePath).st_mode and OsConstants.S_IFMT }.getOrDefault(0)
        if (mode == OsConstants.S_IFIFO) return
        f.parentFile?.mkdirs()
        f.delete()
        runCatching { Os.mkfifo(f.absolutePath, "666".toInt(8)) }
            .onFailure { log("audio: channel not created: ${it.message}") }
    }

    @Synchronized
    fun start() {
        if (thread?.isAlive == true) return
        if (!fifo.exists()) { log("audio: no channel"); return }
        stop = false
        thread = Thread({ pump() }, "aemu-audio").apply { isDaemon = true; start() }
    }

    @Synchronized
    fun stop() {
        stop = true
        thread?.interrupt()
        // разбудить read() на FIFO: откроем его на запись и сразу закроем
        runCatching {
            Thread { runCatching { java.io.FileOutputStream(fifo).close() } }.apply { isDaemon = true; start() }
        }
        thread = null
    }

    /**
     * Added for AEmulator Plus (2026-12-09): audio delay fix.
     *
     * The delay was the sum of three queues in series, each of them far bigger than the guest HAL's own period
     * (1024 frames = ~21 ms, see "HAL output buffer size 1024 frames" in the guest log):
     *  1. the FIFO /dev/eac: a Linux pipe holds 64 KiB by default = ~340 ms of 48 kHz stereo before the guest's write() blocks;
     *  2. the AudioTrack: max(4 x min buffer, 64 KiB) = another ~340 ms or more, in the normal (not low-latency) mode;
     *  3. 4096-byte reads, each followed by up to 4 ms sleeps while the track was full.
     * Now the FIFO is cut to [PIPE_BYTES], the track runs in low-latency mode with a small buffer, and that buffer grows
     * by itself (up to [MAX_BUFFER_MS]) only when the phone really underruns, so a slow device trades delay for no crackle.
     */
    private fun pump() {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val frameBytes = 4 // 16 bit stereo
        val min = runCatching { AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT) }.getOrDefault(0)
        val maxFrames = rate * MAX_BUFFER_MS / 1000
        val startFrames = rate * START_BUFFER_MS / 1000
        val buf = ByteArray(2048)
        var track: AudioTrack? = null
        var curFrames = 0
        var underruns = 0
        while (!stop) {
            val ins = runCatching { FileInputStream(fifo) }.getOrNull()
            if (ins == null) { Thread.sleep(500); continue }
            // the pipe exists once both ends are open: shrink it now (F_SETPIPE_SZ = 1031); a failure only costs latency
            runCatching { Os.fcntlInt(ins.fd, 1031, PIPE_BYTES) }
            if (track == null) {
                track = runCatching {
                    AudioTrack.Builder()
                        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                        .setBufferSizeInBytes(maxOf(min, maxFrames * frameBytes))
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build().also {
                            // the allocation stays at the maximum; the part in use starts small and grows on underruns
                            curFrames = maxOf(startFrames, min / frameBytes)
                            runCatching { it.setBufferSizeInFrames(curFrames) }
                            underruns = 0
                            it.play()
                        }
                }.onFailure { log("audio: output failed to open: ${it.message}") }.getOrNull()
            }
            ins.use { s ->
                while (!stop) {
                    val n = try { s.read(buf) } catch (e: Exception) { -1 }
                    if (n < 0) break
                    if (n == 0) continue
                    if (played == 0L) log("audio started")
                    audioCaptureHook?.invoke(buf, 0, n)
                    val t = track
                    if (t != null && !muted) {
                        var off = 0
                        val until = SystemClock.uptimeMillis() + 1000
                        while (off < n && !stop) {
                            val w = t.write(buf, off, n - off, AudioTrack.WRITE_NON_BLOCKING)
                            if (w > 0) off += w
                            else if (w < 0) { runCatching { t.release() }; track = null; break }
                            else if (SystemClock.uptimeMillis() > until) break
                            else Thread.sleep(1)
                        }
                        val u = runCatching { t.underrunCount }.getOrDefault(0)
                        if (u > underruns && curFrames < maxFrames) {
                            underruns = u
                            curFrames = minOf(maxFrames, curFrames + startFrames / 2)
                            runCatching { t.setBufferSizeInFrames(curFrames) }
                            log("audio: underrun, buffer ${curFrames * 1000 / rate} ms")
                        }
                    }
                    played += n
                }
            }
        }
        runCatching { track?.stop(); track?.release() }
    }

    companion object {
        const val RATE = 48000
        /** FIFO capacity: 8 KiB = ~43 ms at 48 kHz stereo (the kernel default is 64 KiB = ~340 ms) */
        const val PIPE_BYTES = 8192
        /** AudioTrack buffer in use at the start, and the most it may grow to after underruns */
        const val START_BUFFER_MS = 60
        const val MAX_BUFFER_MS = 250
    }
}
