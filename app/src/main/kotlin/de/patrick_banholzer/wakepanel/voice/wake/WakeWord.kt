// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.voice.wake

import android.content.Context
import org.json.JSONObject
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** A microWakeWord model as shipped in assets/wake (model + manifest). */
data class WakeWordSpec(
    val id: String,
    val phrase: String,
    val languages: List<String>,
    val author: String,
    val website: String,
    val cutoff: Float,
    val slidingWindow: Int,
    val modelAsset: String,
) {
    companion object {
        const val DEFAULT = "hey_jarvis"

        fun load(context: Context, id: String = DEFAULT): WakeWordSpec {
            val json = JSONObject(context.assets.open("wake/$id.json").bufferedReader().use { it.readText() })
            val micro = json.getJSONObject("micro")
            val langs = json.optJSONArray("trained_languages")
            return WakeWordSpec(
                id = id,
                phrase = json.getString("wake_word"),
                languages = List(langs?.length() ?: 0) { langs!!.getString(it) },
                author = json.optString("author"),
                website = json.optString("website"),
                cutoff = micro.getDouble("probability_cutoff").toFloat(),
                slidingWindow = micro.getInt("sliding_window_size"),
                modelAsset = "wake/" + json.getString("model"),
            )
        }
    }
}

/**
 * The decision on top of the model's probabilities, as in ESPHome's micro_wake_word: the
 * mean of the last [window] probabilities must exceed [cutoff], and after a start or a
 * detection the first [cooldown] inferences below the cutoff must pass first, so one
 * utterance gives one detection and the model has warmed up.
 */
class WakeDecision(private val cutoff: Float, private val window: Int, private val cooldown: Int = COOLDOWN) {
    private val recent = FloatArray(window)
    private var next = 0
    private var filled = 0
    private var ignore = -cooldown

    /** Adds one probability; true when the wake word was said. */
    fun add(probability: Float): Boolean {
        recent[next] = probability
        next = (next + 1) % window
        if (filled < window) filled++
        if (probability < cutoff) ignore = minOf(ignore + 1, 0)
        if (ignore < 0 || filled < window) return false
        if (recent.average() > cutoff) {
            reset()
            return true
        }
        return false
    }

    fun reset() {
        recent.fill(0f)
        next = 0
        filled = 0
        ignore = -cooldown
    }

    companion object {
        /** 100 inferences of 30 ms: 3 s. */
        const val COOLDOWN = 100
    }
}

/**
 * Runs a streaming microWakeWord model with LiteRT: 40 features every 10 ms in, a
 * probability every `stride` steps (30 ms) out. The model keeps its own state between
 * calls, so it must see every step.
 */
class WakeWordDetector(private val context: Context, val spec: WakeWordSpec) : Closeable {
    private val modelBuffer: ByteBuffer = context.assets.open(spec.modelAsset).use { s ->
        val bytes = s.readBytes()
        ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).also { it.rewind() }
    }
    private var interpreter = newInterpreter()
    private val stride: Int
    private val inScale: Float
    private val inZero: Int
    private val outScale: Float
    private val outZero: Int
    private val input: ByteBuffer
    private val output: ByteBuffer
    private var step = 0
    private val decision = WakeDecision(spec.cutoff, spec.slidingWindow)

    /** The last probability, for the live view. */
    @Volatile
    var lastProbability = 0f
        private set

    init {
        val inT = interpreter.getInputTensor(0)
        val outT = interpreter.getOutputTensor(0)
        require(inT.dataType() == DataType.INT8 && inT.shape().size == 3 && inT.shape()[2] == MicroFrontend.CHANNELS) {
            "unexpected model input ${inT.dataType()} ${inT.shape().contentToString()}"
        }
        require(outT.dataType() == DataType.UINT8) { "unexpected model output ${outT.dataType()}" }
        stride = inT.shape()[1]
        inScale = inT.quantizationParams().scale
        inZero = inT.quantizationParams().zeroPoint
        outScale = outT.quantizationParams().scale
        outZero = outT.quantizationParams().zeroPoint
        input = ByteBuffer.allocateDirect(stride * MicroFrontend.CHANNELS).order(ByteOrder.nativeOrder())
        output = ByteBuffer.allocateDirect(outT.numBytes()).order(ByteOrder.nativeOrder())
    }

    // Without XNNPACK the int8 kernels are the reference ones the models are tested with.
    private fun newInterpreter() = Interpreter(modelBuffer, Interpreter.Options().setNumThreads(1).setUseXNNPACK(false))

    /**
     * One step of raw frontend features (0..~670). Returns the model's probability when it
     * ran (every [stride] steps), else null; [detected] tells whether that was the wake word.
     */
    fun feed(features: IntArray): Float? {
        for (v in features) input.put(quantize(v))
        if (++step < stride) return null
        step = 0
        input.rewind()
        output.rewind()
        interpreter.run(input, output)
        input.rewind()
        val p = ((output.get(0).toInt() and 0xFF) - outZero) * outScale
        lastProbability = p
        detected = decision.add(p)
        return p
    }

    /** Whether the last [feed] that ran the model heard the wake word. */
    var detected = false
        private set

    /** Forgets everything heard so far (after a conversation, or a pause). */
    fun reset() {
        interpreter.close()
        interpreter = newInterpreter()
        input.rewind()
        step = 0
        detected = false
        decision.reset()
    }

    private fun quantize(raw: Int): Byte {
        // as pymicro-wakeword: features in training units (raw / 25.6), then the input quantisation
        val q = (raw * FEATURE_SCALE / inScale + inZero).roundToInt()
        return q.coerceIn(-128, 127).toByte()
    }

    override fun close() = interpreter.close()

    companion object {
        /** Frontend output to the float features the models were trained on. */
        const val FEATURE_SCALE = 0.0390625f
    }
}
