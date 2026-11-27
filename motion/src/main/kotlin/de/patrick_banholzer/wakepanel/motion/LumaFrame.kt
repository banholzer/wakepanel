// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.motion

/**
 * A single camera frame reduced to what detection needs: the luma (Y) plane.
 *
 * Mirrors the layout of an Android YUV_420_888 Y plane so frames can be wrapped
 * without copying pixels: [rowStride] and [pixelStride] describe the memory
 * layout, which differs between camera HALs (row padding is common).
 */
class LumaFrame(
    val width: Int,
    val height: Int,
    val data: ByteArray,
    val timestampNanos: Long,
    val rowStride: Int = width,
    val pixelStride: Int = 1,
    val offset: Int = 0,
    /** Exposure metadata from the camera, when the HAL reports it. */
    val exposure: Exposure? = null,
) {
    init {
        require(width > 0 && height > 0) { "empty frame" }
        require(rowStride >= width * pixelStride) { "rowStride too small" }
        require(data.size >= offset + (height - 1) * rowStride + (width - 1) * pixelStride + 1) {
            "buffer too small for ${width}x$height"
        }
    }

    fun luma(x: Int, y: Int): Int = data[offset + y * rowStride + x * pixelStride].toInt() and 0xFF
}

/**
 * Exposure of one frame. The product of exposure time and sensitivity tells how
 * hard the camera had to work: auto exposure raises it when the scene gets darker.
 */
data class Exposure(val exposureTimeNanos: Long, val iso: Int) {
    /** Exposure time in seconds times ISO; proportional to the sensor's total gain. */
    val factor: Double get() = exposureTimeNanos / 1e9 * iso
}
