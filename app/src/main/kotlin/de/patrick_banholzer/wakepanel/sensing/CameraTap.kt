// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.sensing

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

/** A JPEG from the camera, upright. [elapsedMs] is elapsed realtime. */
class Jpeg(val bytes: ByteArray, val width: Int, val height: Int, val elapsedMs: Long)

/**
 * Colour pictures for the stream and snapshots, taken from the frames the
 * detector already gets. Nothing is encoded unless someone asks: a stream
 * viewer (at most [streamFps]) or a snapshot request. Pictures stay in memory.
 */
object CameraTap {
    private val viewers = AtomicInteger(0)

    @Volatile
    private var snapshotWanted = false

    @Volatile
    private var lastEncodedNanos = 0L

    @Volatile
    var streamFps = 5

    /** True while a real camera delivers frames. */
    @Volatile
    var cameraRunning = false

    private val _latest = MutableStateFlow<Jpeg?>(null)
    val latest: StateFlow<Jpeg?> = _latest.asStateFlow()

    val viewerCount: Int get() = viewers.get()

    fun addViewer() = viewers.incrementAndGet()

    fun removeViewer() = viewers.decrementAndGet()

    /** Called by the camera for each frame, before it is dropped or analysed. */
    fun wants(timestampNanos: Long): Boolean =
        snapshotWanted || (viewers.get() > 0 && timestampNanos - lastEncodedNanos >= 1_000_000_000L / streamFps.coerceIn(1, 15))

    /** Encodes [image]; on the camera thread, inside the image's use block. */
    fun offer(image: ImageProxy) {
        lastEncodedNanos = image.imageInfo.timestamp
        val p = image.planes
        val nv21 = Nv21Ops.rotate(
            Nv21Ops.fromYuv420(
                image.width and 1.inv(),
                image.height and 1.inv(),
                Nv21Ops.Plane(p[0].buffer, p[0].rowStride, p[0].pixelStride),
                Nv21Ops.Plane(p[1].buffer, p[1].rowStride, p[1].pixelStride),
                Nv21Ops.Plane(p[2].buffer, p[2].rowStride, p[2].pixelStride),
            ),
            image.imageInfo.rotationDegrees,
        )
        val out = ByteArrayOutputStream(64 * 1024)
        YuvImage(nv21.data, ImageFormat.NV21, nv21.width, nv21.height, null)
            .compressToJpeg(Rect(0, 0, nv21.width, nv21.height), QUALITY, out)
        snapshotWanted = false
        _latest.value = Jpeg(out.toByteArray(), nv21.width, nv21.height, SystemClock.elapsedRealtime())
    }

    /** A picture newer than now, or null when the camera does not deliver one in time. */
    suspend fun snapshot(timeoutMs: Long = 3_000): Jpeg? {
        if (!cameraRunning) return null
        val since = SystemClock.elapsedRealtime()
        snapshotWanted = true
        return withTimeoutOrNull(timeoutMs) { latest.first { it != null && it.elapsedMs >= since } }
    }

    private const val QUALITY = 75
}
