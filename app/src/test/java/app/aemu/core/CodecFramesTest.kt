package app.aemu.core

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test
import app.aemu.core.CodecFrames.Plane
import app.aemu.core.CodecProtocol as C

class CodecFramesTest {
    /** a picture of [w] x [h] whose Y is (x + 3 * y), U is 100 + x, V is 200 + y (x, y in chroma samples), as planes with padding */
    private class Pic(val w: Int, val h: Int, val semi: Boolean, val rowPad: Int, val cropX: Int = 0, val cropY: Int = 0) {
        val cw = w / 2; val ch = h / 2
        val yStride = w + rowPad + cropX
        val y: ByteBuffer; val u: ByteBuffer; val v: ByteBuffer
        val uPl: Plane; val vPl: Plane; val yPl: Plane
        init {
            val fullH = h + cropY
            y = ByteBuffer.allocate(yStride * fullH)
            for (r in 0 until h) for (c in 0 until w) y.put((cropY + r) * yStride + cropX + c, (c + 3 * r).toByte())
            if (semi) {
                val cs = yStride   // interleaved UV: one row as wide as the luma row
                u = ByteBuffer.allocate(cs * (fullH / 2) + 1); v = u
                for (r in 0 until ch) for (c in 0 until cw) {
                    u.put((cropY / 2 + r) * cs + (cropX / 2 + c) * 2, (100 + c).toByte())
                    u.put((cropY / 2 + r) * cs + (cropX / 2 + c) * 2 + 1, (200 + r).toByte())
                }
                uPl = Plane(u, cs, 2, 0); vPl = Plane(u, cs, 2, 1)
            } else {
                val cs = yStride / 2 + 2
                u = ByteBuffer.allocate(cs * (fullH / 2)); v = ByteBuffer.allocate(cs * (fullH / 2))
                for (r in 0 until ch) for (c in 0 until cw) {
                    u.put((cropY / 2 + r) * cs + cropX / 2 + c, (100 + c).toByte())
                    v.put((cropY / 2 + r) * cs + cropX / 2 + c, (200 + r).toByte())
                }
                uPl = Plane(u, cs, 1, 0); vPl = Plane(v, cs, 1, 0)
            }
            yPl = Plane(y, yStride, 1, 0)
        }
    }

    private fun check(out: ByteArray, w: Int, h: Int, fmt: Int) {
        val st = C.stride(w); val sl = C.sliceHeight(h)
        for (r in 0 until h) for (c in 0 until w) assertEquals("Y $c,$r", (c + 3 * r).toByte(), out[r * st + c])
        val base = st * sl
        for (r in 0 until h / 2) for (c in 0 until w / 2) {
            if (fmt == C.FMT_NV12) {
                assertEquals("U $c,$r", (100 + c).toByte(), out[base + r * st + 2 * c])
                assertEquals("V $c,$r", (200 + r).toByte(), out[base + r * st + 2 * c + 1])
            } else {
                val cs = st / 2
                assertEquals("U $c,$r", (100 + c).toByte(), out[base + r * cs + c])
                assertEquals("V $c,$r", (200 + r).toByte(), out[base + cs * (sl / 2) + r * cs + c])
            }
        }
    }

    @Test fun packsEveryCombinationOfPlaneShapeAndOutputFormat() {
        for (semiIn in listOf(false, true)) for (fmt in listOf(C.FMT_I420, C.FMT_NV12)) for (w in listOf(64, 50)) {
            val p = Pic(w, 38, semiIn, rowPad = 8)
            val out = ByteArray(C.frameBytes(w, 38))
            CodecFrames.pack(w, 38, fmt, p.yPl, p.uPl, p.vPl, 0, 0, out)
            check(out, w, 38, fmt)
        }
    }

    @Test fun cropMovesTheWindow() {
        for (semiIn in listOf(false, true)) {
            val p = Pic(60, 40, semiIn, rowPad = 4, cropX = 8, cropY = 4)
            val out = ByteArray(C.frameBytes(60, 40))
            CodecFrames.pack(60, 40, C.FMT_I420, p.yPl, p.uPl, p.vPl, 8, 4, out)
            check(out, 60, 40, C.FMT_I420)
        }
    }

    @Test fun unpackIsThePackInverse() {
        for (semi in listOf(false, true)) for (fmt in listOf(C.FMT_I420, C.FMT_NV12)) {
            val src = Pic(64, 48, false, 0)
            val packed = ByteArray(C.frameBytes(64, 48))
            CodecFrames.pack(64, 48, fmt, src.yPl, src.uPl, src.vPl, 0, 0, packed)
            val dst = Pic(64, 48, semi, rowPad = 16)   // an encoder's planes: other strides, maybe interleaved
            java.util.Arrays.fill(dst.y.array(), 0); java.util.Arrays.fill(dst.u.array(), 0); java.util.Arrays.fill(dst.v.array(), 0)
            CodecFrames.unpack(64, 48, fmt, packed, 0, dst.yPl, dst.uPl, dst.vPl)
            val again = ByteArray(C.frameBytes(64, 48))
            CodecFrames.pack(64, 48, fmt, dst.yPl, dst.uPl, dst.vPl, 0, 0, again)
            check(again, 64, 48, fmt)
        }
    }

    @Test fun unpackHonoursAnOffsetIntoTheInput() {
        val src = Pic(32, 32, false, 0)
        val packed = ByteArray(C.frameBytes(32, 32))
        CodecFrames.pack(32, 32, C.FMT_I420, src.yPl, src.uPl, src.vPl, 0, 0, packed)
        val shifted = ByteArray(16) + packed
        val dst = Pic(32, 32, false, 0)
        CodecFrames.unpack(32, 32, C.FMT_I420, shifted, 16, dst.yPl, dst.uPl, dst.vPl)
        val again = ByteArray(C.frameBytes(32, 32))
        CodecFrames.pack(32, 32, C.FMT_I420, dst.yPl, dst.uPl, dst.vPl, 0, 0, again)
        check(again, 32, 32, C.FMT_I420)
    }

    @Test(expected = IllegalArgumentException::class) fun tooSmallOutputIsRefused() {
        val p = Pic(64, 48, false, 0)
        CodecFrames.pack(64, 48, C.FMT_I420, p.yPl, p.uPl, p.vPl, 0, 0, ByteArray(100))
    }
}
