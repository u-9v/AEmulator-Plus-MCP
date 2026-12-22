/* Added for AEmulator Plus, 2026-12-20: decode and write overlap. A big extraction used to alternate "read (decode) one block, then write one block" on one thread, so the CPU idled during every flash write and the flash idled during every decode (time ~ decode + write). PipelinedCopy keeps the caller's thread for the writes and moves the reads to a helper thread that runs ahead through a small ring of blocks (time ~ max(decode, write)). */
package app.aemu.importer

import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Copies a source into a sink with the reads running one or two blocks ahead of the writes.
 *
 * Contract (what keeps this a drop-in for a plain `read, write` loop):
 *  - [Sink.accept] and [cancelled] are only ever called on the thread that called [copy]. Whatever the sink touches
 *    (byte counters, progress, free-space checks, the output stream) needs no locking.
 *  - [Source.fill] is called by one thread at a time, in order, and never after [copy] has returned: [copy] waits for the
 *    helper thread to leave the source before it returns or throws, so the caller may close or advance the stream next.
 *  - Whatever the source or the sink throws reaches the caller as the same exception instance (a source failure is thrown
 *    when the writer reaches it, after the blocks read before it were written, as in the sequential loop).
 *  - The first [SEQUENTIAL_BYTES] go through the caller's thread alone: a firmware tree is tens of thousands of small
 *    files, and a hand-off per file would cost more than it saves. Only a long entry starts the helper.
 *
 * One instance serves one copy at a time (its blocks are reused between copies); it is not re-entrant.
 */
internal class PipelinedCopy(private val blockSize: Int = 1 shl 20) {

    /** Fills [buf] from the start and returns the count (> 0), or -1 at the end of the data. Blocks as long as it needs. */
    fun interface Source { fun fill(buf: ByteArray): Int }

    /** Consumes [n] bytes of [buf]. [buf] is reused as soon as this returns. */
    fun interface Sink { fun accept(buf: ByteArray, n: Int) }

    /** Time spent inside the source, inside the sink, and by the writer waiting for the reader: set by the last [copy]. */
    var readNs = 0L; private set
    var writeNs = 0L; private set
    var waitNs = 0L; private set

    private val ring = arrayOfNulls<ByteArray>(RING)
    private fun block(i: Int): ByteArray = ring[i] ?: ByteArray(blockSize).also { ring[i] = it }

    private class Chunk(val buf: ByteArray?, val n: Int, val err: Throwable?)

    /** Copies until the source ends; returns the bytes delivered to [sink]. [cancelled] is polled before every block. */
    fun copy(source: Source, sink: Sink, cancelled: () -> Boolean): Long {
        readNs = 0; writeNs = 0; waitNs = 0
        var total = 0L
        val first = block(0)
        // phase 1: the caller's thread alone, until the entry has proven to be long
        while (total < SEQUENTIAL_BYTES) {
            if (cancelled()) throw IOException("cancelled")
            val r0 = System.nanoTime()
            val n = source.fill(first)
            readNs += System.nanoTime() - r0
            if (n < 0) return total
            val w0 = System.nanoTime()
            sink.accept(first, n)
            writeNs += System.nanoTime() - w0
            total += n
        }
        // phase 2: the helper reads ahead
        val free = ArrayBlockingQueue<ByteArray>(RING)
        val full = ArrayBlockingQueue<Chunk>(RING + 1)   // every block plus a terminal chunk: the helper never blocks on put
        for (i in 0 until RING) free.put(block(i))
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        var helperReadNs = 0L       // written by the helper only; read after join
        val job = POOL.submit {
            try {
                while (!stop.get()) {
                    val b = free.poll(20, TimeUnit.MILLISECONDS) ?: continue
                    val r0 = System.nanoTime()
                    val n = source.fill(b)
                    helperReadNs += System.nanoTime() - r0
                    full.put(Chunk(b, n, null))
                    if (n < 0) return@submit
                }
            } catch (t: Throwable) {
                full.offer(Chunk(null, -1, t))
            }
        }
        try {
            while (true) {
                if (cancelled()) throw IOException("cancelled")
                val t0 = System.nanoTime()
                val c = full.take()
                waitNs += System.nanoTime() - t0
                c.err?.let { throw it }
                if (c.n < 0) break
                val w0 = System.nanoTime()
                sink.accept(c.buf!!, c.n)
                writeNs += System.nanoTime() - w0
                total += c.n
                free.put(c.buf)
            }
        } finally {
            stop.set(true)
            join(job)
            readNs += helperReadNs
        }
        return total
    }

    /** Waits for the helper to leave the source; a failure of the helper was already delivered through its chunk. */
    private fun join(job: java.util.concurrent.Future<*>) {
        var interrupted = false
        while (true) {
            try { job.get(); break }
            catch (e: InterruptedException) { interrupted = true }
            catch (e: ExecutionException) { break }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    companion object {
        /** Blocks in flight: one being written, one being read, one of slack for a decoder that stalls now and then. */
        private const val RING = 3
        /** An entry shorter than this never leaves the caller's thread. */
        const val SEQUENTIAL_BYTES = 2L shl 20

        /** Idle helpers go after 10 s; daemon so a stuck source can never keep the process alive. */
        private val POOL = ThreadPoolExecutor(0, Int.MAX_VALUE, 10, TimeUnit.SECONDS, SynchronousQueue(), ThreadFactory { r ->
            Thread(r, "aemu-readahead").apply { isDaemon = true }
        })
    }
}
