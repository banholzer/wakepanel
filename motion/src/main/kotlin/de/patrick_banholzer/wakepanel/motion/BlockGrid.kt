// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.motion

/**
 * Averages a frame into a coarse grid of blocks.
 *
 * Averaging over many pixels is the first line of defence against sensor
 * noise: per-pixel noise of sigma s shrinks to roughly s / sqrt(pixels per block).
 * Large frames are sampled sparsely so the cost stays bounded (about
 * [MAX_SAMPLES_PER_BLOCK] pixels per block).
 */
class BlockGrid(val cols: Int, val rows: Int) {
    val size: Int = cols * rows

    init {
        require(cols > 0 && rows > 0) { "grid must not be empty" }
    }

    /** Writes block means (0..255) into [out], row-major, and returns it. */
    fun downsample(frame: LumaFrame, out: FloatArray = FloatArray(size)): FloatArray {
        require(out.size == size) { "out has wrong size" }
        require(frame.width >= cols && frame.height >= rows) { "frame smaller than grid" }
        for (by in 0 until rows) {
            val y0 = by * frame.height / rows
            val y1 = (by + 1) * frame.height / rows
            val stepY = maxOf(1, (y1 - y0) / SAMPLES_PER_AXIS)
            for (bx in 0 until cols) {
                val x0 = bx * frame.width / cols
                val x1 = (bx + 1) * frame.width / cols
                val stepX = maxOf(1, (x1 - x0) / SAMPLES_PER_AXIS)
                var sum = 0L
                var count = 0
                var y = y0
                while (y < y1) {
                    var idx = frame.offset + y * frame.rowStride + x0 * frame.pixelStride
                    val idxStep = stepX * frame.pixelStride
                    var x = x0
                    while (x < x1) {
                        sum += frame.data[idx].toInt() and 0xFF
                        count++
                        idx += idxStep
                        x += stepX
                    }
                    y += stepY
                }
                out[by * cols + bx] = sum.toFloat() / count
            }
        }
        return out
    }

    companion object {
        private const val SAMPLES_PER_AXIS = 12
        const val MAX_SAMPLES_PER_BLOCK = SAMPLES_PER_AXIS * SAMPLES_PER_AXIS
    }
}
