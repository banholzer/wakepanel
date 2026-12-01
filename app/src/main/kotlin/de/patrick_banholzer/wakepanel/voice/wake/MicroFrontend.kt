// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer
//
// A port of the TensorFlow Lite Micro audio frontend
// (tensorflow/lite/experimental/microfrontend/lib in tflite-micro, the
// single-precision variant that pymicro-features and ESPHome build; Copyright
// The TensorFlow Authors, Apache License 2.0) and of the fixed-point real FFT of KISS FFT
// (Copyright (c) 2003-2010 Mark Borgerding, BSD-3-Clause), integer for integer,
// so that the features match what microWakeWord models were trained on.

package de.patrick_banholzer.wakepanel.voice.wake

import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln1p
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Turns 16 kHz mono 16-bit audio into 40 log-mel features every 10 ms (30 ms
 * windows), with the settings microWakeWord uses: filterbank 125–7500 Hz,
 * noise reduction, PCAN gain control, log scale.
 */
class MicroFrontend(sampleRate: Int = 16_000) {
    private val window = Window(WINDOW_MS * sampleRate / 1000, STEP_MS * sampleRate / 1000)
    private val fft = RealFft(fftSizeFor(window.size))
    private val filterbank = Filterbank(CHANNELS, LOWER_HZ, UPPER_HZ, sampleRate, fft.size / 2 + 1)
    private val noise = NoiseReduction(CHANNELS)
    private val pcan = PcanGainControl(noise.estimate, inputCorrectionBits = msb(fft.size) - 1 - FILTERBANK_BITS / 2)
    private val correctionBits = msb(fft.size) - 1 - FILTERBANK_BITS / 2
    // Padded channels read a few bins past the spectrum, with weight 0.
    private val energy = IntArray(fft.size / 2 + 1 + 8)

    /** Samples a window step needs (160 at 16 kHz). */
    val stepSamples: Int get() = window.step

    /**
     * Feeds samples from [offset]; returns how many were used, and calls [onFeatures]
     * with the 40 raw features (0..~670) whenever a window is complete.
     */
    fun process(samples: ShortArray, offset: Int, count: Int, onFeatures: (IntArray) -> Unit): Int {
        val used = window.add(samples, offset, count)
        if (!window.ready()) return used
        window.compute()
        val inputShift = 15 - msb(window.maxAbs.toInt() and 0xFFFF)
        val spectrum = fft.compute(window.output, inputShift)
        filterbank.toEnergy(spectrum, energy)
        filterbank.accumulate(energy)
        val signal = filterbank.sqrt(inputShift)
        noise.apply(signal)
        pcan.apply(signal)
        onFeatures(logScale(signal, correctionBits))
        return used
    }

    fun reset() {
        window.reset()
        filterbank.reset()
        noise.reset()
    }

    // --- window ---------------------------------------------------------------------------------

    private class Window(val size: Int, val step: Int) {
        val coefficients = ShortArray(size) { i ->
            // single precision throughout, as in TFLite Micro (cosf, floorf)
            val arg = Math.PI.toFloat() * 2.0f / size.toFloat()
            val v = 0.5f - 0.5f * cosf(arg * (i + 0.5f))
            floorf(v * (1 shl WINDOW_BITS) + 0.5f).toInt().toShort()
        }
        val input = ShortArray(size)
        val output = ShortArray(size)
        var used = 0
        var maxAbs: Short = 0

        fun add(samples: ShortArray, offset: Int, count: Int): Int {
            val n = minOf(size - used, count)
            System.arraycopy(samples, offset, input, used, n)
            used += n
            return n
        }

        fun ready() = used >= size

        fun compute() {
            var max = 0
            for (i in 0 until size) {
                val v = ((input[i].toInt() * coefficients[i].toInt()) shr WINDOW_BITS).toShort()
                output[i] = v
                var a = v.toInt()
                if (a < 0) a = (-a).toShort().toInt()
                if (a > max) max = a
            }
            System.arraycopy(input, step, input, 0, size - step)
            used -= step
            maxAbs = max.toShort()
        }

        fun reset() {
            input.fill(0); output.fill(0); used = 0; maxAbs = 0
        }
    }

    // --- filterbank -----------------------------------------------------------------------------

    private class Filterbank(val channels: Int, lower: Float, upper: Float, sampleRate: Int, spectrumSize: Int) {
        val startIndex: Int
        var endIndex = 0
        val freqStarts = IntArray(channels + 1)
        val weightStarts = IntArray(channels + 1)
        val widths = IntArray(channels + 1)
        val weights: ShortArray
        val unweights: ShortArray
        val work = LongArray(channels + 1) // uint64 in C; values stay below 2^63
        private val out = LongArray(channels)

        init {
            val n1 = channels + 1
            val indexAlignment = 4 / 2
            val centerMel = FloatArray(n1)
            val melLow = freqToMel(lower)
            val melHi = freqToMel(upper)
            val melSpacing = (melHi - melLow) / n1.toFloat()
            for (i in 0 until n1) centerMel[i] = melLow + melSpacing * (i + 1)
            val hzPerSbin = 0.5f * sampleRate / (spectrumSize.toFloat() - 1)
            startIndex = (1.5f + lower / hzPerSbin).toInt()
            val actualStarts = IntArray(n1)
            val actualWidths = IntArray(n1)
            var chanStart = startIndex
            var weightIndex = 0
            var needsZeros = false
            for (chan in 0 until n1) {
                var f = chanStart
                while (freqToMel(f * hzPerSbin) <= centerMel[chan]) f++
                val width = f - chanStart
                actualStarts[chan] = chanStart
                actualWidths[chan] = width
                if (width == 0) {
                    freqStarts[chan] = 0
                    weightStarts[chan] = 0
                    widths[chan] = BLOCK
                    if (!needsZeros) {
                        needsZeros = true
                        for (j in 0 until chan) weightStarts[j] += BLOCK
                        weightIndex += BLOCK
                    }
                } else {
                    val alignedStart = chanStart / indexAlignment * indexAlignment
                    val alignedWidth = chanStart - alignedStart + width
                    val padded = ((alignedWidth - 1) / BLOCK + 1) * BLOCK
                    freqStarts[chan] = alignedStart
                    weightStarts[chan] = weightIndex
                    widths[chan] = padded
                    weightIndex += padded
                }
                chanStart = f
            }
            weights = ShortArray(weightIndex)
            unweights = ShortArray(weightIndex)
            for (chan in 0 until n1) {
                var frequency = actualStarts[chan]
                val offset = frequency - freqStarts[chan]
                val denom = if (chan == 0) melLow else centerMel[chan - 1]
                for (j in 0 until actualWidths[chan]) {
                    val w = (centerMel[chan] - freqToMel(frequency * hzPerSbin)) / (centerMel[chan] - denom)
                    val idx = weightStarts[chan] + offset + j
                    weights[idx] = floorf(w * (1 shl FILTERBANK_BITS) + 0.5f).toInt().toShort()
                    unweights[idx] = floorf((1.0f - w) * (1 shl FILTERBANK_BITS) + 0.5f).toInt().toShort()
                    frequency++
                }
                if (frequency > endIndex) endIndex = frequency
            }
            require(endIndex < spectrumSize) { "filterbank does not fit the spectrum" }
        }

        fun toEnergy(spectrum: ShortArray, energy: IntArray) {
            for (i in startIndex until endIndex) {
                val re = spectrum[2 * i].toInt()
                val im = spectrum[2 * i + 1].toInt()
                energy[i] = re * re + im * im // uint32 in C, stored as int32
            }
        }

        fun accumulate(energy: IntArray) {
            var weightAcc = 0L
            var unweightAcc = 0L
            for (i in 0..channels) {
                val m0 = freqStarts[i]
                val w0 = weightStarts[i]
                for (j in 0 until widths[i]) {
                    // C: int16 weight * (uint64) int32 magnitude, i.e. the magnitude sign-extended
                    val mag = energy[m0 + j].toLong()
                    weightAcc += weights[w0 + j] * mag
                    unweightAcc += unweights[w0 + j] * mag
                }
                work[i] = weightAcc
                weightAcc = unweightAcc
                unweightAcc = 0
            }
        }

        /** Square root of each channel's energy, as uint32 values in a LongArray. */
        fun sqrt(scaleDownShift: Int): LongArray {
            for (i in 0 until channels) out[i] = (sqrt64(work[i + 1]) ushr scaleDownShift) and 0xFFFFFFFFL
            return out
        }

        fun reset() = work.fill(0)
    }

    // --- noise reduction ------------------------------------------------------------------------

    private class NoiseReduction(val channels: Int) {
        val even = (EVEN_SMOOTHING * (1 shl NOISE_BITS)).toInt()
        val odd = (ODD_SMOOTHING * (1 shl NOISE_BITS)).toInt()
        val minRemaining = (MIN_SIGNAL_REMAINING * (1 shl NOISE_BITS)).toInt()
        val estimate = LongArray(channels) // uint32

        fun apply(signal: LongArray) {
            for (i in 0 until channels) {
                val smoothing = (if (i and 1 == 0) even else odd).toLong()
                val oneMinus = (1L shl NOISE_BITS) - smoothing
                val scaledUp = (signal[i] shl SMOOTHING_BITS) and 0xFFFFFFFFL
                var est = ((scaledUp * smoothing + estimate[i] * oneMinus) ushr NOISE_BITS) and 0xFFFFFFFFL
                estimate[i] = est
                if (est > scaledUp) est = scaledUp
                val floor = ((signal[i] * minRemaining) ushr NOISE_BITS) and 0xFFFFFFFFL
                val subtracted = (scaledUp - est) ushr SMOOTHING_BITS
                signal[i] = if (subtracted > floor) subtracted else floor
            }
        }

        fun reset() = estimate.fill(0)
    }

    // --- PCAN gain control ----------------------------------------------------------------------

    private class PcanGainControl(val noiseEstimate: LongArray, inputCorrectionBits: Int) {
        private val snrShift = GAIN_BITS - inputCorrectionBits - PCAN_SNR_BITS
        private val lut = ShortArray(4 * WDF_BITS - 3)

        init {
            val inputBits = SMOOTHING_BITS - inputCorrectionBits
            lut[0] = gainLookup(inputBits, 0)
            lut[1] = gainLookup(inputBits, 1)
            // C shifts the table pointer by -6, so entry 4 * interval lands at index 4 * interval - 6.
            for (interval in 2..WDF_BITS) {
                val x0 = 1L shl (interval - 1)
                val x1 = x0 + (x0 shr 1)
                val x2 = if (interval == WDF_BITS) x0 + (x0 - 1) else 2 * x0
                val y0 = gainLookup(inputBits, x0)
                val y1 = gainLookup(inputBits, x1)
                val y2 = gainLookup(inputBits, x2)
                val diff1 = y1 - y0
                val diff2 = y2 - y0
                val a1 = 4 * diff1 - diff2
                val a2 = diff2 - a1
                lut[4 * interval - 6] = y0
                lut[4 * interval - 5] = a1.toShort()
                lut[4 * interval - 4] = a2.toShort()
            }
        }

        private fun gainLookup(inputBits: Int, x: Long): Short {
            val xf = x.toFloat() / (1L shl inputBits).toFloat()
            val gain = (1L shl GAIN_BITS).toFloat() * (xf + PCAN_OFFSET).pow(-PCAN_STRENGTH)
            if (gain > Short.MAX_VALUE) return Short.MAX_VALUE
            return (gain + 0.5f).toInt().toShort()
        }

        private fun wideDynamic(x: Long): Int {
            if (x <= 2) return lut[x.toInt()].toInt()
            val interval = msb64(x)
            val base = 4 * interval - 6
            val frac = (if (interval < 11) (x shl (11 - interval)) else (x ushr (interval - 11))).toInt() and 0x3FF
            var result = (lut[base + 2] * frac) shr 5
            result += lut[base + 1].toInt() shl 5 // (uint32_t) of an int16: sign-extended, wraps
            result *= frac
            result = (result + (1 shl 14)) shr 15
            result += lut[base]
            return result.toShort().toInt()
        }

        private fun shrink(x: Long): Long =
            if (x < (2L shl PCAN_SNR_BITS)) {
                ((x * x) and 0xFFFFFFFFL) ushr (2 + 2 * PCAN_SNR_BITS - PCAN_OUTPUT_BITS)
            } else {
                ((x ushr (PCAN_SNR_BITS - PCAN_OUTPUT_BITS)) - (1L shl PCAN_OUTPUT_BITS)) and 0xFFFFFFFFL
            }

        fun apply(signal: LongArray) {
            for (i in signal.indices) {
                val gain = wideDynamic(noiseEstimate[i]).toLong() and 0xFFFFFFFFL // int16 -> uint32
                val snr = ((signal[i] * gain) ushr snrShift) and 0xFFFFFFFFL
                signal[i] = shrink(snr)
            }
        }
    }

    // --- log scale ------------------------------------------------------------------------------

    private val logged = IntArray(CHANNELS)

    private fun logScale(signal: LongArray, correctionBits: Int): IntArray {
        for (i in 0 until CHANNELS) {
            var v = signal[i]
            v = if (correctionBits < 0) v ushr -correctionBits else (v shl correctionBits) and 0xFFFFFFFFL
            v = if (v > 1) log(v, LOG_SCALE_SHIFT) else 0
            logged[i] = if (v < 0xFFFF) v.toInt() else 0xFFFF
        }
        return logged
    }

    private fun log(x: Long, scaleShift: Int): Long {
        val integer = msb64(x) - 1
        val fraction = log2Fraction(x, integer)
        val log2 = ((integer.toLong() shl LOG_SCALE_LOG2) + fraction) and 0xFFFFFFFFL
        val round = (LOG_SCALE / 2).toLong()
        val loge = ((LOG_COEFF * log2 + round) ushr LOG_SCALE_LOG2) and 0xFFFFFFFFL
        return (((loge shl scaleShift) and 0xFFFFFFFFL) + round) and 0xFFFFFFFFL ushr LOG_SCALE_LOG2
    }

    private fun log2Fraction(x: Long, log2x: Int): Long {
        var frac = (x - (1L shl log2x)).toInt()
        frac = if (log2x < LOG_SCALE_LOG2) frac shl (LOG_SCALE_LOG2 - log2x) else frac shr (log2x - LOG_SCALE_LOG2)
        val baseSeg = (frac.toLong() and 0xFFFFFFFFL) ushr (LOG_SCALE_LOG2 - LOG_SEGMENTS_LOG2)
        val segUnit = (1 shl LOG_SCALE_LOG2) shr LOG_SEGMENTS_LOG2
        val c0 = LOG_LUT[baseSeg.toInt()]
        val c1 = LOG_LUT[baseSeg.toInt() + 1]
        val segBase = segUnit * baseSeg.toInt()
        val relPos = ((c1 - c0) * (frac - segBase)) shr LOG_SCALE_LOG2
        return (frac + c0 + relPos).toLong() and 0xFFFFFFFFL
    }

    companion object {
        const val CHANNELS = 40
        const val WINDOW_MS = 30
        const val STEP_MS = 10
        private const val LOWER_HZ = 125f
        private const val UPPER_HZ = 7500f
        private const val WINDOW_BITS = 12
        private const val FILTERBANK_BITS = 12
        private const val BLOCK = 4
        private const val NOISE_BITS = 14
        private const val SMOOTHING_BITS = 10
        private const val EVEN_SMOOTHING = 0.025f
        private const val ODD_SMOOTHING = 0.06f
        private const val MIN_SIGNAL_REMAINING = 0.05f
        private const val PCAN_STRENGTH = 0.95f
        private const val PCAN_OFFSET = 80f
        private const val GAIN_BITS = 21
        private const val PCAN_SNR_BITS = 12
        private const val PCAN_OUTPUT_BITS = 6
        private const val WDF_BITS = 32
        private const val LOG_SCALE_SHIFT = 6
        private const val LOG_SCALE = 65536
        private const val LOG_SCALE_LOG2 = 16
        private const val LOG_SEGMENTS_LOG2 = 7
        private const val LOG_COEFF = 45426L

        private val LOG_LUT = intArrayOf(
            0, 224, 442, 654, 861, 1063, 1259, 1450, 1636, 1817, 1992, 2163,
            2329, 2490, 2646, 2797, 2944, 3087, 3224, 3358, 3487, 3611, 3732, 3848,
            3960, 4068, 4172, 4272, 4368, 4460, 4549, 4633, 4714, 4791, 4864, 4934,
            5001, 5063, 5123, 5178, 5231, 5280, 5326, 5368, 5408, 5444, 5477, 5507,
            5533, 5557, 5578, 5595, 5610, 5622, 5631, 5637, 5640, 5641, 5638, 5633,
            5626, 5615, 5602, 5586, 5568, 5547, 5524, 5498, 5470, 5439, 5406, 5370,
            5332, 5291, 5249, 5203, 5156, 5106, 5054, 5000, 4944, 4885, 4825, 4762,
            4697, 4630, 4561, 4490, 4416, 4341, 4264, 4184, 4103, 4020, 3935, 3848,
            3759, 3668, 3575, 3481, 3384, 3286, 3186, 3084, 2981, 2875, 2768, 2659,
            2549, 2437, 2323, 2207, 2090, 1971, 1851, 1729, 1605, 1480, 1353, 1224,
            1094, 963, 830, 695, 559, 421, 282, 142, 0, 0,
        )

        private fun fftSizeFor(n: Int): Int {
            var s = 1
            while (s < n) s = s shl 1
            return s
        }

        private fun freqToMel(freq: Float): Float = 1127.0f * log1pf(freq / 700.0f)

        // The C library's single-precision functions, as correctly rounded results of the double ones.
        private fun cosf(x: Float): Float = cos(x.toDouble()).toFloat()
        private fun log1pf(x: Float): Float = ln1p(x.toDouble()).toFloat()
        private fun floorf(x: Float): Float = floor(x.toDouble()).toFloat()

        /** Bits needed for [n] (as uint32), 0 for 0. */
        internal fun msb(n: Int): Int = 32 - Integer.numberOfLeadingZeros(n)
        internal fun msb64(n: Long): Int = 64 - java.lang.Long.numberOfLeadingZeros(n)

        private fun sqrt32(n: Long): Long {
            var num = n
            if (num == 0L) return 0
            var res = 0L
            var maxBit = 32 - msb64(num)
            maxBit = maxBit or 1
            var bit = 1L shl (31 - maxBit)
            var iterations = (31 - maxBit) / 2 + 1
            while (iterations-- > 0) {
                if (num >= res + bit) {
                    num -= res + bit
                    res = (res ushr 1) + bit
                } else {
                    res = res ushr 1
                }
                bit = bit ushr 2
            }
            if (num > res && res != 0xFFFFL) res++
            return res and 0xFFFF // returned as uint16 in C
        }

        /** Integer square root of an unsigned 64-bit value (the work values stay below 2^63). */
        private fun sqrt64(n: Long): Long {
            if (n ushr 32 == 0L) return sqrt32(n)
            var num = n
            var res = 0L
            var maxBit = 64 - msb64(num)
            maxBit = maxBit or 1
            var bit = 1L shl (63 - maxBit)
            var iterations = (63 - maxBit) / 2 + 1
            while (iterations-- > 0) {
                if (java.lang.Long.compareUnsigned(num, res + bit) >= 0) {
                    num -= res + bit
                    res = (res ushr 1) + bit
                } else {
                    res = res ushr 1
                }
                bit = bit ushr 2
            }
            if (java.lang.Long.compareUnsigned(num, res) > 0 && res != 0xFFFFFFFFL) res++
            return res and 0xFFFFFFFFL // returned as uint32 in C
        }
    }
}

/**
 * KISS FFT's fixed-point (int16) real FFT, for power-of-two sizes: a complex FFT of
 * half the size on the packed input, then the split into the real spectrum.
 */
internal class RealFft(val size: Int) {
    private val half = size / 2
    private val twiddles = ShortArray(2 * half)
    private val superTwiddles = ShortArray(2 * (half / 2))
    private val factors = IntArray(64)
    private val input = ShortArray(size)
    private val tmp = ShortArray(2 * half)
    private val out = ShortArray(2 * (half + 1))

    init {
        require(size >= 4 && size and (size - 1) == 0) { "FFT size must be a power of two" }
        for (i in 0 until half) {
            val phase = -2 * Math.PI * i / half
            twiddles[2 * i] = floor(0.5 + SAMP_MAX * cos(phase)).toInt().toShort()
            twiddles[2 * i + 1] = floor(0.5 + SAMP_MAX * sin(phase)).toInt().toShort()
        }
        for (i in 0 until half / 2) {
            val phase = -Math.PI * ((i + 1).toDouble() / half + 0.5)
            superTwiddles[2 * i] = floor(0.5 + SAMP_MAX * cos(phase)).toInt().toShort()
            superTwiddles[2 * i + 1] = floor(0.5 + SAMP_MAX * sin(phase)).toInt().toShort()
        }
        // kf_factor: powers of 4 first, then 2
        var n = half
        var p = 4
        var k = 0
        while (n > 1) {
            while (n % p != 0) p = 2
            n /= p
            factors[k++] = p
            factors[k++] = n
        }
    }

    /** The spectrum as interleaved re/im int16 pairs, [size] / 2 + 1 of them. */
    fun compute(samples: ShortArray, inputShift: Int): ShortArray {
        val n = minOf(samples.size, size)
        for (i in 0 until n) input[i] = ((samples[i].toInt() and 0xFFFF) shl inputShift).toShort()
        for (i in n until size) input[i] = 0
        work(0, input, 0, 1, 0)
        var dcR = tmp[0].toInt()
        var dcI = tmp[1].toInt()
        dcR = fixDiv(dcR, 2); dcI = fixDiv(dcI, 2)
        out[0] = (dcR + dcI).toShort()
        out[2 * half] = (dcR - dcI).toShort()
        out[1] = 0
        out[2 * half + 1] = 0
        for (k in 1..half / 2) {
            var fpkR = tmp[2 * k].toInt()
            var fpkI = tmp[2 * k + 1].toInt()
            var fpnkR = tmp[2 * (half - k)].toInt()
            var fpnkI = (-tmp[2 * (half - k) + 1]).toShort().toInt()
            fpkR = fixDiv(fpkR, 2); fpkI = fixDiv(fpkI, 2)
            fpnkR = fixDiv(fpnkR, 2); fpnkI = fixDiv(fpnkI, 2)
            val f1kR = (fpkR + fpnkR).toShort().toInt()
            val f1kI = (fpkI + fpnkI).toShort().toInt()
            val f2kR = (fpkR - fpnkR).toShort().toInt()
            val f2kI = (fpkI - fpnkI).toShort().toInt()
            val twR = superTwiddles[2 * (k - 1)].toInt()
            val twI = superTwiddles[2 * (k - 1) + 1].toInt()
            val tR = sround(f2kR * twR - f2kI * twI)
            val tI = sround(f2kR * twI + f2kI * twR)
            out[2 * k] = ((f1kR + tR) shr 1).toShort()
            out[2 * k + 1] = ((f1kI + tI) shr 1).toShort()
            out[2 * (half - k)] = ((f1kR - tR) shr 1).toShort()
            out[2 * (half - k) + 1] = ((tI - f1kI) shr 1).toShort()
        }
        return out
    }

    /**
     * kf_work: [f] holds complex values as re/im pairs (the real input read as pairs);
     * [fIndex] and the result index [outIndex] count complex elements.
     */
    private fun work(outIndex: Int, f: ShortArray, fIndex: Int, fstride: Int, factorIndex: Int) {
        val p = factors[factorIndex]
        val m = factors[factorIndex + 1]
        if (m == 1) {
            var fi = fIndex
            for (j in 0 until p) {
                tmp[2 * (outIndex + j)] = f[2 * fi]
                tmp[2 * (outIndex + j) + 1] = f[2 * fi + 1]
                fi += fstride
            }
        } else {
            var fi = fIndex
            for (j in 0 until p) {
                work(outIndex + j * m, f, fi, fstride * p, factorIndex + 2)
                fi += fstride
            }
        }
        when (p) {
            4 -> bfly4(outIndex, fstride, m)
            2 -> bfly2(outIndex, fstride, m)
            else -> error("radix $p")
        }
    }

    private fun bfly2(at: Int, fstride: Int, m: Int) {
        var tw = 0
        for (k in 0 until m) {
            val a = at + k
            val b = a + m
            var aR = fixDiv(tmp[2 * a].toInt(), 2); var aI = fixDiv(tmp[2 * a + 1].toInt(), 2)
            val bR = fixDiv(tmp[2 * b].toInt(), 2); val bI = fixDiv(tmp[2 * b + 1].toInt(), 2)
            val tR = sround(bR * twiddles[2 * tw] - bI * twiddles[2 * tw + 1])
            val tI = sround(bR * twiddles[2 * tw + 1] + bI * twiddles[2 * tw])
            tmp[2 * b] = (aR - tR).toShort(); tmp[2 * b + 1] = (aI - tI).toShort()
            aR += tR; aI += tI
            tmp[2 * a] = aR.toShort(); tmp[2 * a + 1] = aI.toShort()
            tw += fstride
        }
    }

    private fun bfly4(at: Int, fstride: Int, m: Int) {
        var tw1 = 0
        var tw2 = 0
        var tw3 = 0
        for (k in 0 until m) {
            val i0 = at + k
            val i1 = i0 + m
            val i2 = i0 + 2 * m
            val i3 = i0 + 3 * m
            val f0R = fixDiv(tmp[2 * i0].toInt(), 4); val f0I = fixDiv(tmp[2 * i0 + 1].toInt(), 4)
            val f1R = fixDiv(tmp[2 * i1].toInt(), 4); val f1I = fixDiv(tmp[2 * i1 + 1].toInt(), 4)
            val f2R = fixDiv(tmp[2 * i2].toInt(), 4); val f2I = fixDiv(tmp[2 * i2 + 1].toInt(), 4)
            val f3R = fixDiv(tmp[2 * i3].toInt(), 4); val f3I = fixDiv(tmp[2 * i3 + 1].toInt(), 4)

            val s0R = sround(f1R * twiddles[2 * tw1] - f1I * twiddles[2 * tw1 + 1])
            val s0I = sround(f1R * twiddles[2 * tw1 + 1] + f1I * twiddles[2 * tw1])
            val s1R = sround(f2R * twiddles[2 * tw2] - f2I * twiddles[2 * tw2 + 1])
            val s1I = sround(f2R * twiddles[2 * tw2 + 1] + f2I * twiddles[2 * tw2])
            val s2R = sround(f3R * twiddles[2 * tw3] - f3I * twiddles[2 * tw3 + 1])
            val s2I = sround(f3R * twiddles[2 * tw3 + 1] + f3I * twiddles[2 * tw3])

            val s5R = (f0R - s1R).toShort().toInt(); val s5I = (f0I - s1I).toShort().toInt()
            var o0R = (f0R + s1R).toShort().toInt(); var o0I = (f0I + s1I).toShort().toInt()
            val s3R = (s0R + s2R).toShort().toInt(); val s3I = (s0I + s2I).toShort().toInt()
            val s4R = (s0R - s2R).toShort().toInt(); val s4I = (s0I - s2I).toShort().toInt()
            tmp[2 * i2] = (o0R - s3R).toShort(); tmp[2 * i2 + 1] = (o0I - s3I).toShort()
            tw1 += fstride; tw2 += 2 * fstride; tw3 += 3 * fstride
            o0R += s3R; o0I += s3I
            tmp[2 * i0] = o0R.toShort(); tmp[2 * i0 + 1] = o0I.toShort()
            tmp[2 * i1] = (s5R + s4I).toShort(); tmp[2 * i1 + 1] = (s5I - s4R).toShort()
            tmp[2 * i3] = (s5R - s4I).toShort(); tmp[2 * i3 + 1] = (s5I + s4R).toShort()
        }
    }

    private companion object {
        const val SAMP_MAX = 32767
        const val FRACBITS = 15

        /** sround: Q15 rounding, then the cast to int16. */
        fun sround(x: Int): Int = ((x + (1 shl (FRACBITS - 1))) shr FRACBITS).toShort().toInt()

        /** C_FIXDIV for one component. */
        fun fixDiv(x: Int, div: Int): Int = sround(x * (SAMP_MAX / div))
    }
}
