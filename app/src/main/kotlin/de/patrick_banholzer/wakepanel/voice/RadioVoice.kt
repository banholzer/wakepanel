// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.voice

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

/**
 * The "radio voice" for answers and announcements: a slightly narrowed band (150–7000 Hz),
 * a presence peak and a light metallic resonance; no saturation, only a limiter
 * near full scale so peaks the filters raise do not clip.
 * Works on interleaved 16-bit little-endian PCM at any rate, chunk by chunk
 * (a sample split across chunks is carried over).
 */
class RadioVoice(rate: Int, private val channels: Int) {
    private val chains = Array(channels) { Chain(rate) }
    private var channel = 0
    private var pending = -1

    /** Processes one chunk; the result may be one byte shorter or longer than the input. */
    fun process(input: ByteArray): ByteArray {
        val total = input.size + if (pending >= 0) 1 else 0
        val out = ByteArray(total and 1.inv())
        var o = 0
        var i = 0
        fun sample(lo: Int, hi: Int) {
            val x = ((hi shl 8) or (lo and 0xFF)).toShort() / 32768.0
            val y = (chains[channel].next(x) * 32767).roundToInt().coerceIn(-32768, 32767)
            channel = (channel + 1) % channels
            out[o++] = y.toByte()
            out[o++] = (y shr 8).toByte()
        }
        if (pending >= 0 && input.isNotEmpty()) {
            sample(pending, input[0].toInt())
            pending = -1
            i = 1
        }
        while (i + 1 < input.size) {
            sample(input[i].toInt(), input[i + 1].toInt())
            i += 2
        }
        if (i < input.size) pending = input[i].toInt() and 0xFF
        return out
    }

    private class Chain(rate: Int) {
        private val top = minOf(BAND_HIGH, rate * 0.45)
        private val filters = listOf(
            Biquad.highPass(rate, BAND_LOW), Biquad.highPass(rate, BAND_LOW),
            Biquad.lowPass(rate, top), Biquad.lowPass(rate, top),
            Biquad.peak(rate, PRESENCE_HZ, PRESENCE_Q, PRESENCE_DB),
        )
        private val delay = DoubleArray((rate * COMB_MS / 1000).roundToInt().coerceAtLeast(1))
        private var pos = 0

        fun next(x: Double): Double {
            var v = x
            for (f in filters) v = f.next(v)
            // feedback comb: the "tin can" ring
            val d = delay[pos]
            delay[pos] = v + COMB_FEEDBACK * d
            pos = (pos + 1) % delay.size
            return limit((v + COMB_MIX * d) * GAIN)
        }

        /** Linear below [KNEE], then bends smoothly towards full scale. */
        private fun limit(v: Double): Double {
            val a = abs(v)
            if (a <= KNEE) return v
            return sign(v) * (KNEE + (1 - KNEE) * tanh((a - KNEE) / (1 - KNEE)))
        }
    }

    /** RBJ audio EQ cookbook biquad, transposed direct form II. */
    private class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
        private var z1 = 0.0
        private var z2 = 0.0

        fun next(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }

        companion object {
            private const val Q = 0.7071

            private fun make(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) =
                Biquad(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)

            fun lowPass(rate: Int, f: Double): Biquad {
                val w = 2 * PI * f / rate
                val c = cos(w)
                val a = sin(w) / (2 * Q)
                return make((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + a, -2 * c, 1 - a)
            }

            fun highPass(rate: Int, f: Double): Biquad {
                val w = 2 * PI * f / rate
                val c = cos(w)
                val a = sin(w) / (2 * Q)
                return make((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + a, -2 * c, 1 - a)
            }

            fun peak(rate: Int, f: Double, q: Double, db: Double): Biquad {
                val w = 2 * PI * f / rate
                val c = cos(w)
                val a = sin(w) / (2 * q)
                val g = 10.0.pow(db / 40)
                return make(1 + a * g, -2 * c, 1 - a * g, 1 + a / g, -2 * c, 1 - a / g)
            }
        }
    }

    companion object {
        const val BAND_LOW = 150.0
        const val BAND_HIGH = 7000.0
        private const val PRESENCE_HZ = 2000.0
        private const val PRESENCE_Q = 1.0
        private const val PRESENCE_DB = 3.0
        private const val COMB_MS = 3.0
        private const val COMB_FEEDBACK = 0.15
        private const val COMB_MIX = 0.12
        private const val GAIN = 1.2
        private const val KNEE = 0.8
    }
}
