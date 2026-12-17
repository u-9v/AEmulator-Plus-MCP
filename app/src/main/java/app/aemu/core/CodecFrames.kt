/* Added for AEmulator Plus (2026-12-13): host codec passthrough. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.nio.ByteBuffer
import app.aemu.core.CodecProtocol as C

/**
 * Moves pictures between a MediaCodec's planes (an android.media.Image: three planes, each with a row stride and a pixel stride) and the
 * packed frame of the codec bridge: Y at [C.stride] x [C.sliceHeight], then U and V planes (I420) or interleaved UV (NV12), each chroma
 * row half as wide as a luma row (stride / 2) resp. stride. No Android classes here, so the unit tests run on the JVM; [CodecBridge] makes
 * the [Plane]s from an Image.
 */
object CodecFrames {
    /** one plane of a picture: [buf] holds it starting at [offset] (the buffer's position when the plane was taken) */
    class Plane(val buf: ByteBuffer, val rowStride: Int, val pixelStride: Int, val offset: Int = buf.position())

    /**
     * Writes the [width] x [height] picture whose top-left corner is at ([cropLeft], [cropTop]) of the planes into [out] (the bridge layout,
     * [C.frameBytes] long), in [fmt]. Only the picture is written: the padding columns and rows of the layout keep what [out] held
     * (the guest side never reads them).
     */
    fun pack(width: Int, height: Int, fmt: Int, y: Plane, u: Plane, v: Plane, cropLeft: Int, cropTop: Int, out: ByteArray) {
        val st = C.stride(width); val sl = C.sliceHeight(height)
        require(out.size >= C.frameBytes(width, height)) { "frame buffer too small" }
        for (row in 0 until height) copyRow(y, cropTop + row, cropLeft, width, out, row * st)
        val cw = (width + 1) / 2; val ch = (height + 1) / 2
        val cbase = st * sl
        if (fmt == C.FMT_NV12) {
            for (row in 0 until ch) {
                val o = cbase + row * st
                for (x in 0 until cw) {
                    out[o + 2 * x] = sample(u, row + cropTop / 2, x + cropLeft / 2)
                    out[o + 2 * x + 1] = sample(v, row + cropTop / 2, x + cropLeft / 2)
                }
            }
        } else {
            val cs = st / 2; val vbase = cbase + cs * (sl / 2)
            for (row in 0 until ch) {
                copyRow(u, row + cropTop / 2, cropLeft / 2, cw, out, cbase + row * cs)
                copyRow(v, row + cropTop / 2, cropLeft / 2, cw, out, vbase + row * cs)
            }
        }
    }

    private fun sample(p: Plane, row: Int, col: Int): Byte = p.buf.get(p.offset + row * p.rowStride + col * p.pixelStride)

    private fun copyRow(p: Plane, row: Int, col: Int, n: Int, out: ByteArray, dst: Int) {
        val start = p.offset + row * p.rowStride + col * p.pixelStride
        if (p.pixelStride == 1) {
            val d = p.buf.duplicate()
            d.position(start)
            d.get(out, dst, n)
        } else for (x in 0 until n) out[dst + x] = p.buf.get(start + x * p.pixelStride)
    }

    /**
     * The other way, for an encoder: the packed frame [src] ([C.frameBytes] long, in [fmt]) goes into the planes the codec handed out.
     * Only the [width] x [height] picture is copied.
     */
    fun unpack(width: Int, height: Int, fmt: Int, src: ByteArray, srcOff: Int, y: Plane, u: Plane, v: Plane) {
        val st = C.stride(width); val sl = C.sliceHeight(height)
        for (row in 0 until height) putRow(y, row, src, srcOff + row * st, width)
        val cw = (width + 1) / 2; val ch = (height + 1) / 2
        val cbase = srcOff + st * sl
        if (fmt == C.FMT_NV12) {
            for (row in 0 until ch) {
                val o = cbase + row * st
                for (x in 0 until cw) {
                    u.buf.put(u.offset + row * u.rowStride + x * u.pixelStride, src[o + 2 * x])
                    v.buf.put(v.offset + row * v.rowStride + x * v.pixelStride, src[o + 2 * x + 1])
                }
            }
        } else {
            val cs = st / 2; val vbase = cbase + cs * (sl / 2)
            for (row in 0 until ch) {
                putRow(u, row, src, cbase + row * cs, cw)
                putRow(v, row, src, vbase + row * cs, cw)
            }
        }
    }

    private fun putRow(p: Plane, row: Int, src: ByteArray, from: Int, n: Int) {
        val start = p.offset + row * p.rowStride
        if (p.pixelStride == 1) {
            val d = p.buf.duplicate()
            d.position(start)
            d.put(src, from, n)
        } else for (x in 0 until n) p.buf.put(start + x * p.pixelStride, src[from + x])
    }
}
