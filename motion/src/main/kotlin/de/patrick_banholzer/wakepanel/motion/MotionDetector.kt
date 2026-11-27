// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.motion

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max

/**
 * Detects real change in a low-rate luma stream: motion in part of the image,
 * or the light in the room being switched on or off.
 *
 * Pipeline per frame:
 * 1. Average the frame into a block grid ([BlockGrid]), which suppresses pixel noise.
 * 2. Estimate one global gain between frame and background (median of per-block
 *    ratios). That gain absorbs auto exposure and light changes, so they do not
 *    look like motion.
 * 3. Residual per block after gain compensation; a block is changed when the
 *    residual exceeds a noise-adaptive threshold. Isolated changed blocks are ignored.
 * 4. A frame is "changed" when enough blocks changed; MOTION needs
 *    [MotionConfig.requiredFrames] changed frames within [MotionConfig.windowNanos].
 * 5. Scene brightness (luma linearised with gamma, divided by exposure when the
 *    camera reports it) is compared with a slow reference; a jump of
 *    [MotionConfig.lightEv] is a light switch. Afterwards the detector settles
 *    while auto exposure readjusts.
 *
 * Not thread-safe; feed it from one thread.
 */
class MotionDetector(config: MotionConfig = MotionConfig()) {

    var config: MotionConfig = config
        set(value) {
            val gridChanged = value.gridCols != field.gridCols || value.gridRows != field.gridRows
            field = value
            if (gridChanged) {
                grid = BlockGrid(value.gridCols, value.gridRows)
                allocate()
            }
            reset()
        }

    private var grid = BlockGrid(config.gridCols, config.gridRows)
    private lateinit var current: FloatArray
    private lateinit var background: FloatArray
    private lateinit var residual: FloatArray
    private lateinit var rawChanged: BooleanArray
    private lateinit var scratch: FloatArray

    private var frames = 0
    private var lastTimestamp = Long.MIN_VALUE
    private var noiseSigma = INITIAL_SIGMA
    private var sceneReference = Double.NaN
    private var referenceMeanLuma = Double.NaN
    private var suppressUntil = Long.MIN_VALUE
    private var settleUntil = Long.MIN_VALUE
    private var relearning = false
    private val changedFrameTimes = ArrayDeque<Long>()

    init {
        allocate()
    }

    private fun allocate() {
        val n = grid.size
        current = FloatArray(n)
        background = FloatArray(n)
        residual = FloatArray(n)
        rawChanged = BooleanArray(n)
        scratch = FloatArray(n)
    }

    /** Forget everything learned; the next frames are warm-up again. */
    fun reset() {
        frames = 0
        lastTimestamp = Long.MIN_VALUE
        noiseSigma = INITIAL_SIGMA
        sceneReference = Double.NaN
        referenceMeanLuma = Double.NaN
        suppressUntil = Long.MIN_VALUE
        settleUntil = Long.MIN_VALUE
        relearning = false
        changedFrameTimes.clear()
    }

    /**
     * Report no events until [untilNanos] (frame clock) and relearn the scene meanwhile.
     * Used after the display switched on or off: the screen's own light changes the image.
     */
    fun suppressUntil(untilNanos: Long) {
        suppressUntil = max(suppressUntil, untilNanos)
        changedFrameTimes.clear()
    }

    fun process(frame: LumaFrame): FrameAnalysis {
        val cfg = config
        val n = grid.size
        val ts = frame.timestampNanos
        val dt = if (lastTimestamp == Long.MIN_VALUE) 0L else (ts - lastTimestamp).coerceAtLeast(0L)
        lastTimestamp = ts
        grid.downsample(frame, current)

        val meanLuma = current.average()
        val scene = sceneBrightness(meanLuma, frame.exposure, cfg.gamma)

        if (frames < cfg.warmupFrames) {
            learnFast(frames == 0)
            sceneReference = scene
            referenceMeanLuma = meanLuma
            frames++
            return analysis(ts, State.WARMUP, null, 0f, 1f, scene, meanLuma)
        }
        frames++

        val gain = estimateGain()
        var changedCount = 0
        val threshold = cfg.noiseK * noiseSigma + cfg.minBlockDelta
        for (i in 0 until n) {
            val r = current[i] - gain * background[i]
            residual[i] = r
            rawChanged[i] = abs(r) > threshold
        }
        val changedMask = BooleanArray(n)
        for (i in 0 until n) {
            if (!rawChanged[i]) continue
            if (!cfg.requireNeighbour || hasChangedNeighbour(i)) {
                changedMask[i] = true
                changedCount++
            }
        }
        val fraction = changedCount.toFloat() / n

        // Suppressed (display just switched) or settling (light just switched): relearn, report nothing.
        if (ts < suppressUntil || ts < settleUntil) {
            relearn(gain, firstFrame = !relearning)
            relearning = true
            sceneReference = scene
            referenceMeanLuma = meanLuma
            changedFrameTimes.clear()
            val state = if (ts < suppressUntil) State.SUPPRESSED else State.SETTLING
            return analysis(ts, state, null, fraction, gain, scene, meanLuma, changedMask)
        }

        // Light switch: whole-scene brightness jump against the slow reference.
        val ev = scene - sceneReference
        val lumaDelta = abs(meanLuma - referenceMeanLuma)
        if (abs(ev) >= cfg.lightEv && lumaDelta >= cfg.minLightLumaDelta) {
            val event = if (ev < 0 && fraction >= cfg.occlusionFraction) {
                // Darker, but not uniformly: something big right in front of the camera.
                DetectionEvent.MOTION
            } else if (ev > 0) {
                DetectionEvent.LIGHT_ON
            } else {
                DetectionEvent.LIGHT_OFF
            }
            settleUntil = ts + cfg.lightSettleNanos
            relearn(gain, firstFrame = true)
            relearning = true
            sceneReference = scene
            referenceMeanLuma = meanLuma
            changedFrameTimes.clear()
            return analysis(ts, State.ACTIVE, event, fraction, gain, scene, meanLuma, changedMask, ev.toFloat())
        }

        relearning = false

        // Motion: M changed frames within the window.
        var event: DetectionEvent? = null
        val frameChanged = fraction >= cfg.triggerFraction
        if (frameChanged) {
            changedFrameTimes.addLast(ts)
        }
        while (changedFrameTimes.isNotEmpty() && ts - changedFrameTimes.first() > cfg.windowNanos) {
            changedFrameTimes.removeFirst()
        }
        if (changedFrameTimes.size >= cfg.requiredFrames) {
            event = DetectionEvent.MOTION
            changedFrameTimes.clear()
        }

        // Adapt background, noise estimate and brightness reference.
        val alpha = alphaFor(dt, cfg.backgroundTauNanos)
        for (i in 0 until n) {
            val a = if (rawChanged[i]) alpha * cfg.changedBlockSlowdown else alpha
            background[i] += a * (current[i] - background[i])
        }
        if (!frameChanged) {
            updateNoise(alpha)
        }
        val refAlpha = alphaFor(dt, cfg.lightReferenceTauNanos)
        sceneReference += refAlpha * (scene - sceneReference)
        referenceMeanLuma += refAlpha * (meanLuma - referenceMeanLuma)

        return analysis(ts, State.ACTIVE, event, fraction, gain, scene, meanLuma, changedMask, ev.toFloat())
    }

    private fun learnFast(first: Boolean) {
        val n = grid.size
        if (first) {
            current.copyInto(background)
            return
        }
        // Noise from frame-to-frame differences while warming up.
        for (i in 0 until n) {
            residual[i] = current[i] - background[i]
            background[i] += 0.5f * (current[i] - background[i])
        }
        val sigma = robustSigma(residual) / SQRT2
        noiseSigma = if (frames <= 1) sigma else 0.5f * noiseSigma + 0.5f * sigma
        noiseSigma = noiseSigma.coerceAtLeast(MIN_SIGMA)
    }

    /**
     * Fast relearning while suppressed or settling. The light level and auto exposure
     * (and with them the noise) may be changing, so the background follows the
     * gain-compensated frame quickly and the noise estimate is relearned from the
     * frame-to-frame residuals. The first frame of a jump is only copied.
     */
    private fun relearn(gain: Float, firstFrame: Boolean) {
        if (firstFrame) {
            current.copyInto(background)
            return
        }
        val sigma = robustSigma(residual) / SQRT2
        noiseSigma = (0.5f * noiseSigma + 0.5f * sigma).coerceAtLeast(MIN_SIGMA)
        for (i in background.indices) {
            val predicted = gain * background[i]
            background[i] = predicted + 0.5f * (current[i] - predicted)
        }
    }

    private fun updateNoise(alpha: Float) {
        val sigma = robustSigma(residual).coerceAtLeast(MIN_SIGMA)
        noiseSigma += alpha * (sigma - noiseSigma)
    }

    /** 1.4826 * median(|x|): a noise estimate that ignores up to half the blocks being outliers. */
    private fun robustSigma(values: FloatArray): Float {
        for (i in values.indices) scratch[i] = abs(values[i])
        scratch.sort()
        return 1.4826f * scratch[scratch.size / 2]
    }

    /** Median of per-block ratios over well-exposed blocks; falls back to the ratio of means. */
    private fun estimateGain(): Float {
        var m = 0
        for (i in current.indices) {
            val b = background[i]
            val c = current[i]
            if (b >= 8f && b <= 247f && c >= 2f && c <= 253f) {
                scratch[m++] = c / b
            }
        }
        if (m < grid.size / 4) {
            val meanB = background.average()
            return if (meanB < 1.0) 1f else (current.average() / meanB).toFloat()
        }
        java.util.Arrays.sort(scratch, 0, m)
        return scratch[m / 2]
    }

    private fun hasChangedNeighbour(i: Int): Boolean {
        val cols = grid.cols
        val x = i % cols
        val y = i / cols
        return (x > 0 && rawChanged[i - 1]) ||
            (x < cols - 1 && rawChanged[i + 1]) ||
            (y > 0 && rawChanged[i - cols]) ||
            (y < grid.rows - 1 && rawChanged[i + cols])
    }

    private fun analysis(
        ts: Long,
        state: State,
        event: DetectionEvent?,
        fraction: Float,
        gain: Float,
        scene: Double,
        meanLuma: Double,
        mask: BooleanArray? = null,
        ev: Float = 0f,
    ) = FrameAnalysis(
        timestampNanos = ts,
        state = state,
        event = event,
        changedFraction = fraction,
        gain = gain,
        sceneBrightness = scene.toFloat(),
        brightnessChangeEv = ev,
        meanLuma = meanLuma.toFloat(),
        noiseSigma = noiseSigma,
        gridCols = grid.cols,
        gridRows = grid.rows,
        changedMask = mask,
        blockMeans = current.copyOf(),
    )

    enum class State { WARMUP, ACTIVE, SUPPRESSED, SETTLING }

    companion object {
        private const val INITIAL_SIGMA = 2f
        private const val MIN_SIGMA = 0.3f
        private const val SQRT2 = 1.4142135f

        /**
         * Scene brightness in EV-like log2 units. Camera luma is gamma encoded, so it is
         * linearised first; dividing by the exposure factor removes auto exposure.
         */
        fun sceneBrightness(meanLuma: Double, exposure: Exposure?, gamma: Float): Double {
            val linear = gamma * log2(max(meanLuma, 0.5) / 255.0)
            val exposureEv = exposure?.factor?.takeIf { it > 0.0 }?.let { log2(it) } ?: 0.0
            return linear - exposureEv
        }

        private fun log2(x: Double) = ln(x) / ln(2.0)

        internal fun alphaFor(dtNanos: Long, tauNanos: Long): Float {
            if (dtNanos <= 0L) return 0f
            return (1.0 - exp(-dtNanos.toDouble() / tauNanos)).toFloat()
        }

        private fun FloatArray.average(): Double {
            var s = 0.0
            for (v in this) s += v
            return s / size
        }
    }
}

/** Everything the detector learned about one frame, for decisions and for the calibration screen. */
data class FrameAnalysis(
    val timestampNanos: Long,
    val state: MotionDetector.State,
    val event: DetectionEvent?,
    /** Fraction of blocks that changed beyond noise (after gain compensation). */
    val changedFraction: Float,
    /** Global gain between this frame and the background (auto exposure / light). */
    val gain: Float,
    /** Scene brightness in log2 units (see [MotionDetector.sceneBrightness]). */
    val sceneBrightness: Float,
    /** Brightness change against the reference, in EV. */
    val brightnessChangeEv: Float,
    val meanLuma: Float,
    val noiseSigma: Float,
    val gridCols: Int,
    val gridRows: Int,
    /** Changed blocks (row-major) or null during warm-up. */
    val changedMask: BooleanArray?,
    /** Block means (0..255, row-major): a tiny preview of what the camera sees. */
    val blockMeans: FloatArray,
)
