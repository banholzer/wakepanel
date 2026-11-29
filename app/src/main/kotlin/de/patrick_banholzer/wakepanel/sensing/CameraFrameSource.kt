// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.sensing

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import de.patrick_banholzer.wakepanel.motion.Exposure
import de.patrick_banholzer.wakepanel.motion.FrameThrottler
import de.patrick_banholzer.wakepanel.motion.LumaFrame
import de.patrick_banholzer.wakepanel.settings.CameraFacing
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Low-rate luma frames from a real camera through CameraX.
 *
 * Only an ImageAnalysis use case is bound (no preview), at [resolution]
 * (320x240 for detection alone, larger when [CameraTap] serves pictures),
 * with the lowest auto-exposure frame-rate range the
 * camera offers. Frames above the analysis rate are dropped before any copy.
 * Exposure time and ISO are read from the capture results and matched to
 * frames by sensor timestamp.
 */
class CameraFrameSource(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val facing: CameraFacing,
    private val resolution: Size = DETECTION_SIZE,
) : FrameSource {

    @Volatile
    private var baseInfo: String = "camera (starting)"

    /** Capture results seen, and how many of them carried exposure time and ISO. */
    @Volatile
    private var results = 0
    @Volatile
    private var resultsWithExposure = 0
    @Volatile
    private var framesMatched = 0

    @Volatile
    private var latestExposure: Exposure? = null

    override val info: String
        get() = "$baseInfo meta=$resultsWithExposure/$results matched=$framesMatched"

    private var executor: ExecutorService? = null
    private var provider: ProcessCameraProvider? = null
    private val exposures = ConcurrentHashMap<Long, Exposure>()

    override fun start(fps: Double, onFrame: (LumaFrame) -> Unit) {
        val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "wakepanel-camera") }
        executor = exec
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val p = future.get()
                provider = p
                bind(p, exec, fps, onFrame)
            } catch (e: Exception) {
                baseInfo = "camera unavailable: ${e.message}"
                Log.w(TAG, "camera start failed", e)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    override fun stop() {
        CameraTap.cameraRunning = false
        provider?.unbindAll()
        provider = null
        executor?.shutdown()
        executor = null
        exposures.clear()
        latestExposure = null
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bind(p: ProcessCameraProvider, exec: ExecutorService, fps: Double, onFrame: (LumaFrame) -> Unit) {
        val preferred = if (facing == CameraFacing.FRONT) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val fallback = if (facing == CameraFacing.FRONT) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        val selector = when {
            p.hasCamera(preferred) -> preferred
            p.hasCamera(fallback) -> fallback
            else -> {
                baseInfo = "no camera"
                return
            }
        }
        val cameraInfo: CameraInfo = selector.filter(p.availableCameraInfos).first()
        val c2 = Camera2CameraInfo.from(cameraInfo)
        val fpsRange = lowestFpsRange(c2.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES))

        val builder = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(resolution, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                    )
                    .build(),
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        val interop = Camera2Interop.Extender(builder)
        if (fpsRange != null) interop.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
        interop.setCaptureRequestOption(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
        interop.setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                results++
                val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
                resultsWithExposure++
                exposures[ts] = Exposure(exp, iso)
                latestExposure = Exposure(exp, iso)
                if (exposures.size > 64) exposures.keys.sorted().take(32).forEach { exposures.remove(it) }
            }
        })
        val analysis = builder.build()
        val throttler = FrameThrottler(fps)
        val camId = c2.cameraId
        analysis.setAnalyzer(exec) { image -> handle(image, throttler, onFrame) }
        p.unbindAll()
        p.bindToLifecycle(lifecycleOwner, selector, analysis)
        CameraTap.cameraRunning = true
        val res = analysis.resolutionInfo?.resolution
        baseInfo = "camera $camId ${if (selector == CameraSelector.DEFAULT_FRONT_CAMERA) "front" else "back"} " +
            "${res?.width}x${res?.height} aeFps=$fpsRange analyse=${fps}fps"
        Log.i(TAG, baseInfo)
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun handle(image: ImageProxy, throttler: FrameThrottler, onFrame: (LumaFrame) -> Unit) {
        image.use {
            val ts = image.imageInfo.timestamp
            // Pictures for the stream or a snapshot come from the same frames.
            if (CameraTap.wants(ts)) runCatching { CameraTap.offer(image) }.onFailure { Log.w(TAG, "jpeg failed", it) }
            if (!throttler.accept(ts)) return
            val plane = image.planes[0]
            val src = plane.buffer
            src.rewind()
            // A fresh array per accepted frame (a few per second): the detector runs after the image is closed.
            val data = ByteArray(src.remaining())
            src.get(data)
            // CameraX may rebase image timestamps (e.g. to elapsedRealtime), so an exact
            // match with SENSOR_TIMESTAMP is not guaranteed; fall back to the newest
            // result. Exposure changes slowly, a frame of offset does not matter here.
            val exact = exposures[ts]
            if (exact != null) framesMatched++
            val exposure = exact ?: latestExposure
            val frame = LumaFrame(
                width = image.width,
                height = image.height,
                data = data,
                timestampNanos = ts,
                rowStride = plane.rowStride,
                pixelStride = plane.pixelStride,
                exposure = exposure,
            )
            onFrame(frame)
        }
    }

    private fun lowestFpsRange(ranges: Array<Range<Int>>?): Range<Int>? =
        ranges?.minWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })

    companion object {
        private const val TAG = "WakePanel/Camera"
        val DETECTION_SIZE = Size(320, 240)
        val PICTURE_SIZE = Size(1280, 720)
    }
}
