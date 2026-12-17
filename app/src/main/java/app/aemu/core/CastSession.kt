/* Added for AEmulator Plus (2026-12-15): what the Cast menu of a CastOS VM talks to. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/**
 * One cast session per VM: the connection to the VM's receiver ([CastSender]) and the little file server ([LocalMediaServer]) that
 * lets the receiver play a file of the phone. Everything that can wait (the receiver starting its app, a file loading) runs on one
 * worker thread; the dialog only reads the state and calls listeners.
 */
class CastSession(private val ctx: Context, private val log: (String) -> Unit) {
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "cast-session").apply { isDaemon = true } }
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val server = LocalMediaServer()
    @Volatile private var sender: CastSender? = null
    @Volatile private var stopped = false

    /** What the worker is doing ("Starting the receiver..."), or null. */
    @Volatile var busy: String? = null; private set
    /** The last failure, in words (cleared by the next action). */
    @Volatile var message: String? = null; private set
    /** While waiting for the receiver to start listening: what the last attempt said ("Connection refused"). */
    @Volatile var waiting: String? = null; private set

    val connected: Boolean get() = sender?.connected == true
    /** The receiver's state; null before the first cast. */
    val receiver: CastSender? get() = sender?.takeIf { it.connected }

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    private fun changed() { for (l in listeners) runCatching { l() } }

    private fun ensure(): CastSender {
        sender?.takeIf { it.connected }?.let { return it }
        sender?.close()
        return CastSender(log = { log("cast: $it") }).also { it.onChange = ::changed; it.connect(); sender = it }
    }

    /**
     * Connects, and keeps trying: after the VM starts, cast_shell needs a minute or more before port 8009 is open ("Connection
     * refused" until then). Written to the VM log, so that a failed cast shows what happened.
     */
    private fun connectWithRetry(timeoutMs: Long = 150_000): CastSender {
        sender?.takeIf { it.connected }?.let { return it }
        val until = System.currentTimeMillis() + timeoutMs
        var attempt = 0
        var last: Exception? = null
        try {
            while (!stopped && System.currentTimeMillis() < until) {
                attempt++
                try {
                    val s = ensure()
                    log("cast: connected to the receiver (attempt $attempt)")
                    return s
                } catch (e: IOException) {
                    last = e
                    waiting = e.message ?: e.javaClass.simpleName
                    if (attempt == 1 || attempt % 10 == 0) log("cast: receiver not reachable yet on 127.0.0.1:8009 ($waiting), attempt $attempt")
                    changed()
                    Thread.sleep(2000)
                }
            }
        } finally { waiting = null }
        throw IOException("the receiver did not accept a connection on 127.0.0.1:8009 in ${timeoutMs / 1000} s (${last?.message ?: "no answer"})")
    }

    /** Connects to the receiver now (the dialog does it when it opens) so that its state shows; waits for it to start. */
    fun connect() {
        if (connected) return
        run("connect") { connectWithRetry() }
    }

    private fun run(what: String, block: () -> Unit) {
        if (stopped) return
        worker.execute {
            busy = what; message = null; changed()
            try { block() }
            catch (e: Throwable) { message = e.message ?: e.toString(); log("cast: failed: ${e.javaClass.simpleName}: $message") }
            finally { busy = null; changed() }
        }
    }

    /** Casts a web address (the VM loads it itself). */
    fun castUrl(url: String, label: String) = run(label) {
        log("cast: casting $url")
        val s = connectWithRetry(); s.launch()
        s.load(url, mimeFor(url), url.substringBefore('?').substringAfterLast('/').ifEmpty { null })
        log("cast: the receiver is playing it")
    }

    /** Casts a file of the phone, served to the receiver on 127.0.0.1. */
    fun castFile(uri: Uri, label: String) = run(label) {
        val source = FileSource(ctx, uri)
        val url = server.add(source)
        log("cast: casting ${source.name} (${source.mime}, ${source.length} bytes) as $url")
        val s = connectWithRetry(); s.launch()
        s.load(url, source.mime, source.name)
        log("cast: the receiver is playing it")
    }

    fun playPause() = run("") { val s = ensure(); if (s.playerState == "PLAYING" || s.playerState == "BUFFERING") s.pause() else s.play() }
    fun stopMedia() = run("") { ensure().stopMedia() }
    fun stopCasting() = run("") { ensure().stopApp() }
    fun seek(seconds: Double) = run("") { ensure().seek(seconds) }
    fun setVolume(level: Double) = run("") { ensure().setVolume(level) }

    /** Called from the dialog about once a second while it is open and something plays: the receiver does not report the position. */
    fun poll() {
        val s = receiver ?: return
        if (busy != null || s.mediaSessionId == 0) return
        worker.execute { runCatching { s.refreshMedia() } }
    }

    fun stop() {
        stopped = true
        runCatching { sender?.close() }
        runCatching { server.close() }
        worker.shutdownNow()
    }

    private fun mimeFor(url: String): String {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".m3u8") -> "application/x-mpegURL"
            path.endsWith(".mpd") -> "application/dash+xml"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(MimeTypeMap.getFileExtensionFromUrl(path)) ?: "video/mp4"
        }
    }

    private class FileSource(private val ctx: Context, private val uri: Uri) : LocalMediaServer.Source {
        override val name: String
        override val mime: String
        override val length: Long

        init {
            var n: String? = null; var size = -1L
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { n = c.getString(it) }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
                }
            }
            name = n ?: uri.lastPathSegment ?: "file"
            mime = ctx.contentResolver.getType(uri)?.takeIf { it != "application/octet-stream" }
                ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "video/mp4"
            if (size < 0) throw IOException("the size of $name is unknown, it cannot be served in ranges")
            length = size
        }

        override fun open(offset: Long): InputStream {
            val pfd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("cannot open $name")
            val input = FileInputStream(pfd.fileDescriptor)
            try { if (offset > 0) input.channel.position(offset) } catch (e: Exception) { runCatching { pfd.close() }; throw e }
            return object : InputStream() {
                override fun read(): Int = input.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int = input.read(b, off, len)
                override fun close() { runCatching { input.close() }; runCatching { pfd.close() } }
            }
        }
    }
}
