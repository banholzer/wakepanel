// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.motion.sim

import de.patrick_banholzer.wakepanel.motion.Exposure
import de.patrick_banholzer.wakepanel.motion.LumaFrame
import java.util.Random
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A simulated front camera looking into a room, for tests and the emulator.
 *
 * Models what makes real detection hard: a textured static room, light that
 * scales the whole image, auto exposure that pulls brightness back to mid grey
 * (and raises gain, hence noise, in the dark), gamma-encoded luma, clipping,
 * spatially correlated sensor noise, rolling flicker bands, single-frame glitches,
 * and the tablet's own screen lighting the room.
 *
 * Coordinates are in units of the frame (0..1); time is in seconds of the
 * scene clock (timestamps passed to [render]).
 */
class SyntheticScene(
    val width: Int = 160,
    val height: Int = 120,
    seed: Long = 1L,
) {
    private val random = Random(seed)
    private val reflectance = FloatArray(width * height)
    private val noiseW = (width + 1) / 2
    private val noiseH = (height + 1) / 2
    private val noise = FloatArray(noiseW * noiseH)
    private val signal = FloatArray(width * height)

    /** Illuminance from the room's lamps (1.0 = a normally lit living room). */
    @Volatile
    var roomLight = 1.0

    /** Illuminance the tablet's own screen adds while it is on. */
    @Volatile
    var displayGlow = 0.0

    /** Multiplier for sensor noise (1.0 = typical cheap front camera). */
    @Volatile
    var noiseScale = 1.0

    /** Amplitude of rolling flicker bands as a fraction of brightness (0 = none). */
    @Volatile
    var bandingAmplitude = 0.0

    /** Whether frames carry exposure metadata, as most Camera2 HALs report. */
    @Volatile
    var reportExposure = true

    @Volatile
    var autoExposure = true

    /** Current exposure gain (exposure time x ISO, relative). Exposed for diagnostics. */
    var gain = 1.0
        private set

    private val objects = java.util.concurrent.CopyOnWriteArrayList<SceneObject>()
    @Volatile
    private var glitchPending = false
    private var lastRenderSec = Double.NaN

    init {
        paintRoom()
    }

    /** A person crossing the frame from [fromX] to [toX] starting at [startSec]. */
    fun walk(
        startSec: Double,
        durationSec: Double = 2.5,
        fromX: Double = -0.25,
        toX: Double = 1.25,
        reflectance: Float = 0.12f,
        widthFraction: Double = 0.2,
        heightFraction: Double = 0.85,
        stay: Boolean = false,
    ) {
        objects += SceneObject(reflectance, widthFraction, heightFraction) { t ->
            val u = (t - startSec) / durationSec
            when {
                u < 0.0 -> null
                u > 1.0 -> if (stay) toX else null
                else -> fromX + (toX - fromX) * u
            }
        }
    }

    /** Small object (an insect, a curtain corner) wobbling at [x] from [startSec]. */
    fun smallObject(startSec: Double, x: Double, sizeFraction: Double = 0.03, reflectance: Float = 0.05f) {
        objects += SceneObject(reflectance, sizeFraction, sizeFraction, yCentre = 0.3) { t ->
            if (t < startSec) null else x + 0.02 * sin(t * 6.0)
        }
    }

    fun clearObjects() {
        objects.clear()
    }

    /** The next frame is corrupted (a transmission or ISP glitch), the one after is clean again. */
    fun glitchNextFrame() {
        glitchPending = true
    }

    fun render(timestampNanos: Long): LumaFrame {
        val t = timestampNanos / 1e9
        val dt = if (lastRenderSec.isNaN()) 0.0 else max(0.0, t - lastRenderSec)
        lastRenderSec = t
        val illuminance = roomLight + displayGlow

        // Linear signal with objects drawn over the room.
        for (i in reflectance.indices) signal[i] = reflectance[i]
        for (o in objects) o.draw(t)
        val bandPhase = t * 0.7
        var sum = 0.0
        for (y in 0 until height) {
            val band = if (bandingAmplitude > 0.0) {
                1.0 + bandingAmplitude * sin(2.0 * PI * (y.toDouble() / height * 3.0 + bandPhase))
            } else {
                1.0
            }
            val rowFactor = (illuminance * gain * band).toFloat()
            for (x in 0 until width) {
                val i = y * width + x
                val v = signal[i] * rowFactor
                signal[i] = v
                sum += min(v, 1f)
            }
        }

        // Correlated sensor noise: generated at half resolution, grows with gain.
        val sigma = noiseScale * (1.2 + 0.9 * sqrt(gain))
        for (i in noise.indices) noise[i] = (random.nextGaussian() * sigma).toFloat()

        val out = ByteArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                val lin = signal[i].coerceIn(0f, 1f)
                val encoded = 255.0 * lin.toDouble().pow(1.0 / GAMMA)
                val n = noise[(y / 2) * noiseW + x / 2] + 0.5f * (random.nextGaussian() * sigma).toFloat()
                out[i] = (encoded + n).toInt().coerceIn(0, 255).toByte()
            }
        }
        if (glitchPending) {
            glitchPending = false
            corrupt(out)
        }

        val exposure = if (reportExposure) exposureFor(gain) else null

        // Auto exposure: pull mean linear signal toward mid grey for the next frame.
        if (autoExposure && dt > 0.0) {
            val mean = max(sum / signal.size, 1e-4)
            val k = 1.0 - exp(-dt / AE_TAU_SEC)
            gain = (gain * (AE_TARGET / mean).pow(k)).coerceIn(MIN_GAIN, MAX_GAIN)
        }
        return LumaFrame(width, height, out, timestampNanos, exposure = exposure)
    }

    /** Let auto exposure converge for the current light without advancing scene time much. */
    fun settleExposure(iterations: Int = 40) {
        repeat(iterations) {
            val mean = meanSignalAtCurrentGain()
            gain = (gain * (AE_TARGET / max(mean, 1e-4))).coerceIn(MIN_GAIN, MAX_GAIN)
        }
    }

    private fun meanSignalAtCurrentGain(): Double {
        val f = (roomLight + displayGlow) * gain
        var s = 0.0
        for (r in reflectance) s += min(r * f, 1.0)
        return s / reflectance.size
    }

    private fun corrupt(out: ByteArray) {
        // A band of rows shifted to garbage, like a torn frame.
        val y0 = random.nextInt(height / 2)
        val y1 = min(height, y0 + height / 3)
        for (y in y0 until y1) {
            for (x in 0 until width) out[y * width + x] = random.nextInt(256).toByte()
        }
    }

    private fun paintRoom() {
        // Wall with a soft gradient (lamp on the left), a dark sofa, a door frame,
        // a picture, a bright window-ish rectangle, plus fine texture.
        for (y in 0 until height) {
            for (x in 0 until width) {
                val u = x.toDouble() / width
                val v = y.toDouble() / height
                var r = 0.55 - 0.2 * u + 0.05 * sin(u * 23.0) * sin(v * 17.0)
                if (v > 0.65 && u > 0.1 && u < 0.6) r = 0.12 + 0.03 * sin(u * 80.0)
                if (u > 0.72 && u < 0.92 && v > 0.15) r = if (u < 0.74 || u > 0.9) 0.8 else 0.35
                if (u > 0.25 && u < 0.45 && v > 0.15 && v < 0.4) r = 0.2 + 0.5 * ((x / 3 + y / 3) % 2)
                if (u > 0.5 && u < 0.65 && v > 0.1 && v < 0.35) r = 0.9
                r += (random.nextFloat() - 0.5) * 0.04
                reflectance[y * width + x] = r.coerceIn(0.02, 0.95).toFloat()
            }
        }
    }

    private inner class SceneObject(
        val reflectance: Float,
        val widthFraction: Double,
        val heightFraction: Double,
        val yCentre: Double = 1.0 - heightFraction / 2,
        val xAt: (Double) -> Double?,
    ) {
        fun draw(t: Double) {
            val cx = xAt(t) ?: return
            val w = widthFraction * width
            val h = heightFraction * height
            val y0 = ((yCentre * height) - h / 2).toInt()
            val headH = (h * 0.18).toInt()
            for (y in max(0, y0) until min(height, y0 + h.toInt())) {
                val inHead = y - y0 < headH
                val half = if (inHead) w * 0.3 else w / 2
                val cxPix = cx * width
                for (x in max(0, (cxPix - half).toInt()) until min(width, (cxPix + half).toInt())) {
                    // Faint clothing texture so the object is not a flat patch.
                    val tex = if (inHead) 2.5f else 1f + 0.3f * (((y - y0) / 4) % 2)
                    signal[y * width + x] = reflectance * tex
                }
            }
        }
    }

    companion object {
        const val GAMMA = 2.2
        private const val AE_TARGET = 0.18
        private const val AE_TAU_SEC = 0.35
        private const val MIN_GAIN = 0.02
        private const val MAX_GAIN = 64.0

        /** Map relative gain to a plausible exposure time and ISO (1/30 s cap, ISO 100 base). */
        fun exposureFor(gain: Double): Exposure {
            val baseNanos = 33_333_333L
            return if (gain <= 1.0) {
                Exposure((baseNanos * gain).toLong().coerceAtLeast(1L), 100)
            } else {
                Exposure(baseNanos, (100 * gain).toInt())
            }
        }
    }
}
