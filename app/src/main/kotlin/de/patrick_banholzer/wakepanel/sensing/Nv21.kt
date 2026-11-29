// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.sensing

import java.nio.ByteBuffer

/** An NV21 image: full-size Y plane, then interleaved V/U at half resolution. */
class Nv21(val data: ByteArray, val width: Int, val height: Int)

object Nv21Ops {
    /** One YUV_420_888 plane: buffer, row stride, pixel stride. */
    class Plane(val buffer: ByteBuffer, val rowStride: Int, val pixelStride: Int)

    /** NV21 from the three planes of a YUV_420_888 image (even width and height). */
    fun fromYuv420(width: Int, height: Int, y: Plane, u: Plane, v: Plane): Nv21 {
        val out = ByteArray(width * height * 3 / 2)
        val yb = y.buffer
        for (row in 0 until height) {
            val start = row * y.rowStride
            if (y.pixelStride == 1) {
                yb.position(start)
                yb.get(out, row * width, width)
            } else {
                for (col in 0 until width) out[row * width + col] = yb.get(start + col * y.pixelStride)
            }
        }
        var pos = width * height
        for (row in 0 until height / 2) {
            val vRow = row * v.rowStride
            val uRow = row * u.rowStride
            for (col in 0 until width / 2) {
                out[pos++] = v.buffer.get(vRow + col * v.pixelStride)
                out[pos++] = u.buffer.get(uRow + col * u.pixelStride)
            }
        }
        return Nv21(out, width, height)
    }

    /** Rotated clockwise by 0, 90, 180 or 270 degrees. */
    fun rotate(img: Nv21, degrees: Int): Nv21 {
        val w = img.width
        val h = img.height
        val src = img.data
        val turn = ((degrees % 360) + 360) % 360
        if (turn == 0) return img
        require(turn == 90 || turn == 180 || turn == 270) { "rotation $degrees" }
        val dst = ByteArray(src.size)
        val (nw, nh) = if (turn == 180) w to h else h to w
        // Where pixel (x, y) of a w×h plane lands in the rotated plane.
        fun target(x: Int, y: Int, pw: Int, ph: Int): Int = when (turn) {
            90 -> x * ph + (ph - 1 - y)
            180 -> (ph - 1 - y) * pw + (pw - 1 - x)
            else -> (pw - 1 - x) * ph + y
        }
        for (y in 0 until h) for (x in 0 until w) dst[target(x, y, w, h)] = src[y * w + x]
        val cw = w / 2
        val ch = h / 2
        val base = w * h
        for (y in 0 until ch) for (x in 0 until cw) {
            val s = base + (y * cw + x) * 2
            val d = base + target(x, y, cw, ch) * 2
            dst[d] = src[s]
            dst[d + 1] = src[s + 1]
        }
        return Nv21(dst, nw, nh)
    }
}
