/* Added for AEmulator Plus, 2026-12-20. */
package app.aemu.importer

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class PipelinedCopyTest {
    /** A stream-like source that answers with short, uneven reads (a decoder does), then -1. */
    private fun source(data: ByteArray, seed: Long = 1, onFill: () -> Unit = {}): PipelinedCopy.Source {
        val rnd = Random(seed)
        var pos = 0
        return PipelinedCopy.Source { buf ->
            onFill()
            if (pos >= data.size) -1 else {
                val n = minOf(buf.size, data.size - pos, 1 + rnd.nextInt(buf.size))
                System.arraycopy(data, pos, buf, 0, n)
                pos += n
                n
            }
        }
    }

    @Test fun bytesArriveIntactAndInOrder() {
        val rnd = Random(7)
        for (size in intArrayOf(0, 1, 4096, (1 shl 20) - 1, 1 shl 20, 2 shl 20, (2 shl 20) + 1, 9 shl 20, (13 shl 20) + 7)) {
            val data = ByteArray(size).also { rnd.nextBytes(it) }
            val out = ByteArrayOutputStream()
            val copied = PipelinedCopy().copy(source(data, size.toLong()), { b, n -> out.write(b, 0, n) }, { false })
            assertEquals("size $size", size.toLong(), copied)
            assertArrayEquals("size $size", data, out.toByteArray())
        }
    }

    @Test fun oneInstanceServesManyCopies() {
        val pc = PipelinedCopy()
        val rnd = Random(3)
        repeat(5) {
            val data = ByteArray((5 shl 20) + it).also { d -> rnd.nextBytes(d) }
            val out = ByteArrayOutputStream()
            pc.copy(source(data), { b, n -> out.write(b, 0, n) }, { false })
            assertArrayEquals(data, out.toByteArray())
        }
    }

    @Test fun sinkAlwaysRunsOnTheCallersThread() {
        val me = Thread.currentThread()
        val data = ByteArray(8 shl 20)
        var calls = 0
        PipelinedCopy().copy(source(data), { _, _ -> assertSame(me, Thread.currentThread()); calls++ }, { assertSame(me, Thread.currentThread()); false })
        assertTrue(calls > 0)
    }

    @Test fun shortEntriesNeverStartAHelperThread() {
        val me = Thread.currentThread()
        val data = ByteArray(PipelinedCopy.SEQUENTIAL_BYTES.toInt() - 1)
        PipelinedCopy().copy(source(data, onFill = { assertSame(me, Thread.currentThread()) }), { _, _ -> }, { false })
    }

    @Test fun sourceFailureIsRethrownAsTheSameInstanceAfterEarlierBytes() {
        val boom = IOException("decoder broke")
        var served = 0L
        val src = PipelinedCopy.Source { buf ->
            if (served >= (6L shl 20)) throw boom
            served += buf.size; buf.size
        }
        var written = 0L
        val thrown = try { PipelinedCopy().copy(src, { _, n -> written += n }, { false }); null } catch (e: IOException) { e }
        assertSame(boom, thrown)
        assertEquals(6L shl 20, written)
    }

    @Test fun sinkFailureStopsTheReaderBeforeCopyReturns() {
        val fills = AtomicInteger()
        val src = PipelinedCopy.Source { buf -> fills.incrementAndGet(); Thread.sleep(2); buf.size }   // endless
        val boom = IOException("disk full")
        var seen = 0L
        val thrown = try {
            PipelinedCopy().copy(src, { _, n -> seen += n; if (seen >= (5L shl 20)) throw boom }, { false }); null
        } catch (e: IOException) { e }
        assertSame(boom, thrown)
        val atReturn = fills.get()
        Thread.sleep(100)
        assertEquals("the reader touched the source after copy() returned", atReturn.toLong(), fills.get().toLong())
    }

    @Test fun cancelStopsTheCopy() {
        var cancel = false
        val src = PipelinedCopy.Source { buf -> buf.size }
        var seen = 0L
        val thrown = try {
            PipelinedCopy().copy(src, { _, n -> seen += n; if (seen >= (8L shl 20)) cancel = true }, { cancel }); null
        } catch (e: IOException) { e }
        assertEquals("cancelled", thrown?.message)
    }

    /** 40 blocks of 20 ms to read and 20 ms to write: one thread needs 1.6 s, two overlapped ones 0.8 s. */
    @Test fun readAndWriteOverlap() {
        val blocks = 40
        var left = blocks
        val src = PipelinedCopy.Source { buf -> if (left-- <= 0) -1 else { Thread.sleep(20); buf.size } }
        val t0 = System.nanoTime()
        val pc = PipelinedCopy()
        pc.copy(src, { _, _ -> Thread.sleep(20) }, { false })
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("took $ms ms, a sequential loop takes about 1600", ms < 1250)
        assertTrue("read ${pc.readNs / 1_000_000} ms, write ${pc.writeNs / 1_000_000} ms", pc.readNs > 600_000_000L && pc.writeNs > 600_000_000L)
    }
}
