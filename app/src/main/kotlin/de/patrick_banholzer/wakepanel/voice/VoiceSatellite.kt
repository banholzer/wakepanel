// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import de.patrick_banholzer.wakepanel.esphome.ApiServer
import de.patrick_banholzer.wakepanel.esphome.DeviceIdentity
import de.patrick_banholzer.wakepanel.esphome.KeyStore
import de.patrick_banholzer.wakepanel.esphome.VoiceEvent
import de.patrick_banholzer.wakepanel.esphome.VoiceListener
import de.patrick_banholzer.wakepanel.esphome.WakeDetection
import de.patrick_banholzer.wakepanel.esphome.WakeWordOption
import de.patrick_banholzer.wakepanel.voice.wake.MicroFrontend
import de.patrick_banholzer.wakepanel.voice.wake.WakeWordDetector
import de.patrick_banholzer.wakepanel.voice.wake.WakeWordSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

enum class VoicePhase {
    /** No Home Assistant connection (or not paired yet). */
    OFFLINE,
    READY,
    LISTENING,
    THINKING,
    SPEAKING,
}

/** What the panel shows about the voice assistant. */
data class VoiceUi(
    val phase: VoicePhase = VoicePhase.OFFLINE,
    val heard: String? = null,
    val answer: String? = null,
    val error: String? = null,
    /** The wake words the panel listens for right now (phrases). */
    val wakeWords: List<String> = emptyList(),
    /** Home Assistant set the encryption key: only it may use the satellite. */
    val paired: Boolean = false,
)

/** The running satellite, if voice is on; the panel's button talks to it. */
object Voice {
    private val _ui = MutableStateFlow(VoiceUi())
    val ui: StateFlow<VoiceUi> = _ui.asStateFlow()

    @Volatile
    var satellite: VoiceSatellite? = null
        internal set

    internal fun update(f: (VoiceUi) -> VoiceUi) = _ui.update(f)
    internal fun reset() {
        _ui.value = VoiceUi()
    }
}

/**
 * The panel as an Assist satellite over the ESPHome native API: Home Assistant
 * finds it on the network (zeroconf `_esphomelib._tcp`), adds it as an ESPHome
 * device, sets an encryption key, and runs its Assist pipeline on what the
 * microphone hears after a tap or a wake word. Answers stream back as PCM;
 * announcements arrive as URLs the panel downloads. Both play on the panel's
 * speaker.
 *
 * With the wake word on, the microphone stays open and microWakeWord models
 * listen on the panel itself (the ones Home Assistant chose, up to two). The
 * last 1.5 s are kept: when Home Assistant asks for it, they go along, so it
 * can check the wake word once more (next-generation voice) before it
 * listens. Otherwise only audio after the wake word leaves the panel.
 */
class VoiceSatellite(
    private val context: Context,
    private val scope: CoroutineScope,
    port: Int,
    identity: DeviceIdentity,
    private val keyStore: KeyStore,
    /** The wake words Home Assistant chose; saved in the settings. */
    activeWakeWords: List<String>,
    private val saveActiveWakeWords: (List<String>) -> Unit,
    /** Keeps the panel awake while a conversation runs. */
    private val onActivity: () -> Unit,
    private val logger: (String) -> Unit,
) : VoiceListener {
    private val specs: List<WakeWordSpec> = WAKE_WORDS.mapNotNull { id ->
        runCatching { WakeWordSpec.load(context, id) }.onFailure { log("voice: wake word $id unavailable (${it.message})") }.getOrNull()
    }

    @Volatile
    private var active: List<String> = activeWakeWords.filter { id -> specs.any { it.id == id } }

    private val serviceName = identity.name
    private val server = ApiServer(
        scope = scope,
        port = port,
        identity = identity,
        keyStore = keyStore,
        wakeWords = specs.map { WakeWordOption(it.id, it.phrase, it.languages) },
        activeWakeWords = { active },
        listener = this,
    )

    @Volatile
    private var client = false

    @Volatile
    private var wakeWordAudio = false

    /** The recording loop: runs while streaming to Home Assistant or listening for the wake word. */
    private var micJob: Job? = null

    /** Microphone audio goes to Home Assistant right now. */
    @Volatile
    private var streaming = false

    @Volatile
    private var streamStarted = 0L

    @Volatile
    private var wakeEnabled = false

    /** The page has the microphone (two-way audio with a camera): do not listen for wake words. */
    @Volatile
    private var wakePaused = false

    /** Set when the wake word models must forget what they heard (after a conversation). */
    @Volatile
    private var wakeResetPending = false
    private var wakeFailed = false
    private val detectors = HashMap<String, WakeWordDetector>()
    private val frontend = MicroFrontend()
    private val preroll = PrerollBuffer(PREROLL_SAMPLES)
    private val player = PcmPlayer(scope)
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var advertisedPort = port

    /** The conversation this one continues (Home Assistant asked a question), and whether to listen again. */
    @Volatile
    private var conversationId: String? = null

    @Volatile
    private var continueConversation = false

    /** The pipeline ended / the answer finished playing: both, then the conversation is over. */
    @Volatile
    private var runEnded = true

    @Volatile
    private var answerPlaying = false

    private var announceJob: Job? = null

    fun start() {
        server.start()
        advertisedPort = server.boundPort
        Voice.satellite = this
        Voice.reset()
        Voice.update { it.copy(paired = server.hasKey) }
        if (!server.hasKey) log("voice: not paired yet; add the panel in Home Assistant (ESPHome)")
        advertise()
        keepAwakeWhileBusy()
    }

    fun stop() {
        val loop = micJob
        wakeEnabled = false
        streaming = false
        announceJob?.cancel()
        player.abort()
        server.stop()
        unadvertise()
        if (Voice.satellite === this) Voice.satellite = null
        Voice.reset()
        scope.launch(Dispatchers.IO) {
            loop?.join()
            synchronized(detectors) {
                detectors.values.forEach { it.close() }
                detectors.clear()
            }
        }
    }

    /** The settings' "forget the pairing": Home Assistant must add the panel again. */
    fun forgetKey() {
        server.forgetKey()
    }

    /** Listen for the wake words on the panel (microphone stays open) or not. */
    fun setWakeWord(on: Boolean) {
        if (wakeEnabled == on) return
        wakeEnabled = on
        wakeResetPending = true
        updateMic()
    }

    /** Stops listening for wake words while someone talks through the page, and starts again after it. */
    fun pauseWakeWord(paused: Boolean) {
        if (wakePaused == paused) return
        wakePaused = paused
        wakeResetPending = true
        updateMic()
    }

    /** The wake words from the settings (Home Assistant's choice, saved there; or set for a test). */
    fun setActiveWakeWords(ids: List<String>) {
        val valid = ids.filter { id -> specs.any { it.id == id } }
        if (valid == active) return
        active = valid
        wakeResetPending = true
        updateMic()
    }

    /** Answers and announcements with the radio voice, from the next one on. */
    fun setRadioVoice(on: Boolean) {
        player.radioVoice = on
    }

    /** The panel's button: start listening, or stop early. */
    fun talk() {
        when {
            !client -> Voice.update { it.copy(phase = VoicePhase.OFFLINE, error = "offline") }
            streaming -> {
                stopStreaming(sendEnd = true)
                Voice.update { it.copy(phase = VoicePhase.THINKING) }
            }
            !hasMicPermission() -> Voice.update { it.copy(error = "microphone") }
            else -> startConversation(wake = null, pcm = null)
        }
    }

    /**
     * Starts a pipeline on Home Assistant and sends it what the microphone hears:
     * after a wake word [pcm] holds the audio from before it, when Home Assistant wants it.
     */
    private fun startConversation(wake: WakeDetection?, pcm: ByteArray?) {
        player.abort()
        announceJob?.cancel()
        runEnded = false
        answerPlaying = false
        continueConversation = false
        if (!server.startConversation(wake, conversationId)) {
            Voice.update { it.copy(phase = VoicePhase.OFFLINE, error = "offline") }
            return
        }
        // Without waiting for the answer, as ESPHome: the microphone runs on meanwhile.
        pcm?.let { bytes ->
            var i = 0
            while (i < bytes.size) {
                val n = minOf(CHUNK_SAMPLES * 2, bytes.size - i)
                server.sendAudio(bytes.copyOfRange(i, i + n))
                i += n
            }
        }
        streamStarted = SystemClock.elapsedRealtime()
        streaming = true
        onActivity()
        Voice.update { it.copy(phase = VoicePhase.LISTENING, heard = null, answer = null, error = null) }
        updateMic()
    }

    /** Ends the stream to Home Assistant (and, if nothing else needs it, the microphone). */
    private fun stopStreaming(sendEnd: Boolean) {
        if (!streaming) return
        streaming = false
        wakeResetPending = true
        if (sendEnd) server.endAudio()
        updateMic()
    }

    // --- from Home Assistant (connection threads) ---

    override fun onVoiceClient(present: Boolean, wakeWordAudio: Boolean) {
        client = present
        this.wakeWordAudio = wakeWordAudio
        if (present) {
            log("voice: Home Assistant connected" + if (wakeWordAudio) " (checks the wake word)" else "")
            Voice.update { if (it.phase == VoicePhase.OFFLINE) it.copy(phase = VoicePhase.READY, error = null) else it }
        } else {
            log("voice: Home Assistant disconnected")
            stopStreaming(sendEnd = false)
            player.abort()
            announceJob?.cancel()
            conversationId = null
            Voice.update { it.copy(phase = VoicePhase.OFFLINE, heard = null, answer = null) }
        }
        updateMic()
    }

    override fun onPipelineStarted(error: Boolean) {
        if (!error) return
        stopStreaming(sendEnd = false)
        log("voice: Home Assistant could not start the pipeline")
        Voice.update { it.copy(phase = VoicePhase.READY, error = "pipeline") }
    }

    override fun onEvent(event: VoiceEvent, data: Map<String, String>) {
        Log.d(TAG, "<- $event $data")
        when (event) {
            VoiceEvent.STT_VAD_END -> {
                stopStreaming(sendEnd = true)
                Voice.update { it.copy(phase = VoicePhase.THINKING) }
            }
            VoiceEvent.STT_END -> {
                stopStreaming(sendEnd = true)
                Voice.update { it.copy(phase = VoicePhase.THINKING, heard = data["text"]) }
            }
            VoiceEvent.INTENT_END -> {
                conversationId = data["conversation_id"]?.ifEmpty { null }
                continueConversation = data["continue_conversation"] == "1"
                data["speech"]?.takeIf { it.isNotBlank() }?.let { s -> Voice.update { it.copy(answer = s) } }
            }
            VoiceEvent.TTS_START -> data["text"]?.takeIf { it.isNotBlank() }?.let { s -> Voice.update { it.copy(answer = s) } }
            VoiceEvent.TTS_STREAM_START -> {
                answerPlaying = true
                player.begin(RATE, 2, 1) // Home Assistant streams 16 kHz 16-bit mono
                Voice.update { it.copy(phase = VoicePhase.SPEAKING) }
            }
            VoiceEvent.TTS_STREAM_END -> player.end {
                server.announceFinished(true)
                answerPlaying = false
                conversationOver()
            }
            VoiceEvent.RUN_END -> {
                stopStreaming(sendEnd = false)
                runEnded = true
                conversationOver()
            }
            VoiceEvent.WAKE_WORD_REJECTED -> {
                // Home Assistant's second opinion: it was not the wake word.
                stopStreaming(sendEnd = false)
                log("voice: Home Assistant did not confirm the wake word")
                Voice.update { it.copy(phase = VoicePhase.READY, error = null) }
            }
            VoiceEvent.ERROR -> {
                stopStreaming(sendEnd = false)
                continueConversation = false
                val text = data["message"]?.ifEmpty { null } ?: data["code"] ?: "?"
                log("voice: error from Home Assistant: ${data["code"]}: $text")
                Voice.update { it.copy(phase = VoicePhase.READY, error = text) }
            }
            else -> Unit // run start, STT/intent/TTS start, VAD start, TTS URL (the answer comes as a stream)
        }
    }

    /** After the pipeline and its spoken answer: listen again if Home Assistant asked a question. */
    private fun conversationOver() {
        if (!runEnded || answerPlaying) return
        if (continueConversation && client && hasMicPermission()) {
            continueConversation = false
            startConversation(wake = null, pcm = null)
            return
        }
        conversationId = null
        Voice.update { if (it.phase == VoicePhase.OFFLINE) it else it.copy(phase = VoicePhase.READY) }
    }

    override fun onAudio(pcm: ByteArray) = player.write(pcm)

    override fun onAnnounce(mediaUrl: String, text: String, preannounceUrl: String, startConversation: Boolean) {
        stopStreaming(sendEnd = false)
        player.abort()
        announceJob?.cancel()
        onActivity()
        Voice.update { it.copy(phase = VoicePhase.SPEAKING, heard = null, answer = text.ifBlank { null }, error = null) }
        announceJob = scope.launch(Dispatchers.IO) {
            val ok = try {
                if (preannounceUrl.isNotEmpty()) play(preannounceUrl)
                play(mediaUrl)
                true
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                log("voice: announcement failed (${e.message})")
                false
            }
            server.announceFinished(ok)
            if (startConversation && ok && client) {
                startConversation(wake = null, pcm = null)
            } else {
                Voice.update { if (it.phase == VoicePhase.SPEAKING) it.copy(phase = VoicePhase.READY) else it }
            }
        }
    }

    /** Downloads, decodes and plays [url]; returns once the last sample was heard. */
    private suspend fun play(url: String) {
        MediaDecoder.decode(url, begin = { rate, channels -> player.begin(rate, 2, channels) }, write = player::write)
        suspendCancellableCoroutine { cont ->
            player.end { if (cont.isActive) cont.resume(Unit) }
            cont.invokeOnCancellation { player.abort() }
        }
    }

    override fun onActiveWakeWords(ids: List<String>) {
        active = ids
        wakeResetPending = true
        log("voice: wake words from Home Assistant: ${ids.ifEmpty { listOf("none") }.joinToString()}")
        saveActiveWakeWords(ids)
        updateMic()
    }

    override fun onKeyChanged(hasKey: Boolean) {
        Voice.update { it.copy(paired = hasKey) }
        // Home Assistant reads "api_encryption" from the announcement.
        scope.launch(Dispatchers.Main) {
            unadvertise()
            advertise()
        }
    }

    override fun log(message: String) = logger(message)

    // --- microphone ---

    private fun listening() = wakeEnabled && !wakePaused && !wakeFailed && client && active.isNotEmpty() && hasMicPermission()

    private fun wantMic() = streaming || listening()

    /** Starts or ends the recording loop to match what is wanted. */
    private fun updateMic() = synchronized(this) {
        val want = wantMic()
        val running = micJob?.isActive == true
        if (want && !running) {
            micJob = scope.launch(Dispatchers.IO) { micLoop() }
        } else if (!want && running) {
            micJob?.cancel()
            micJob = null
        }
        val phrases = if (listening()) specs.filter { it.id in active }.map { it.phrase } else emptyList()
        Voice.update { it.copy(wakeWords = phrases) }
    }

    @SuppressLint("MissingPermission") // wantMic() checks it
    private suspend fun micLoop() {
        val self = coroutineContext[Job]
        val minBuffer = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, CHUNK_SAMPLES * 2 * 4),
        )
        try {
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                log("voice: microphone unavailable")
                if (streaming) server.endAudio()
                streaming = false
                wakeFailed = true
                Voice.update { it.copy(phase = if (client) VoicePhase.READY else VoicePhase.OFFLINE, error = "microphone") }
                return
            }
            record.startRecording()
            val samples = ShortArray(CHUNK_SAMPLES)
            while (coroutineContext.isActive) {
                val n = record.read(samples, 0, samples.size)
                if (n <= 0) continue
                if (streaming) {
                    if (SystemClock.elapsedRealtime() - streamStarted > MAX_LISTEN_MS) {
                        stopStreaming(sendEnd = true)
                        Voice.update { it.copy(phase = VoicePhase.THINKING) }
                        continue
                    }
                    server.sendAudio(toBytes(samples, n))
                } else if (listening()) {
                    preroll.add(samples, n)
                    listenForWakeWord(samples, n)
                }
                if (!wantMic()) break
            }
        } finally {
            runCatching { record.stop() }
            record.release()
            synchronized(this) { if (micJob === self) micJob = null }
            // Something may have wanted the microphone again while this loop was ending.
            if (coroutineContext.isActive && wantMic()) updateMic()
        }
    }

    private fun listenForWakeWord(samples: ShortArray, n: Int) {
        val phase = Voice.ui.value.phase
        if (phase == VoicePhase.SPEAKING || phase == VoicePhase.THINKING) {
            // The panel's own answer or announcement must not wake it (it may say "Jarvis").
            wakeResetPending = true
            return
        }
        val models = detectorsFor(active)
        if (models.isEmpty()) return
        if (wakeResetPending) {
            wakeResetPending = false
            models.forEach { it.reset() }
            frontend.reset()
            preroll.clear()
        }
        var heard: WakeWordDetector? = null
        var offset = 0
        while (offset < n) {
            offset += frontend.process(samples, offset, n - offset) { features ->
                for (d in models) if (d.feed(features) != null && d.detected && heard == null) heard = d
            }
        }
        val d = heard ?: return
        if (!client) return
        val audio = if (wakeWordAudio) preroll.bytes() else null
        log("voice: wake word \"${d.spec.phrase}\" (probability ${"%.2f".format(d.lastProbability)})")
        wakeResetPending = true
        startConversation(
            WakeDetection(d.spec.id, d.spec.phrase, d.lastProbability, d.spec.cutoff, audio?.size ?: 0),
            audio,
        )
    }

    /**
     * For adb tests (debug builds): acts as if the first active wake word had just been
     * heard, with the audio before it as for a real one. False when the panel is not
     * listening for wake words.
     */
    fun simulateWakeWord(): Boolean {
        if (!listening() || streaming) return false
        val spec = specs.firstOrNull { it.id in active } ?: return false
        val audio = if (wakeWordAudio) preroll.bytes() else null
        log("voice: wake word \"${spec.phrase}\" (simulated)")
        wakeResetPending = true
        startConversation(WakeDetection(spec.id, spec.phrase, 1f, spec.cutoff, audio?.size ?: 0), audio)
        return true
    }

    /** The models for [ids], loaded on first use; a model that fails is left out. */
    private fun detectorsFor(ids: List<String>): List<WakeWordDetector> = synchronized(detectors) {
        ids.mapNotNull { id ->
            detectors[id] ?: run {
                val spec = specs.firstOrNull { it.id == id } ?: return@mapNotNull null
                try {
                    WakeWordDetector(context, spec).also {
                        detectors[id] = it
                        log("voice: listening for \"${spec.phrase}\"")
                    }
                } catch (t: Throwable) { // also a missing native library
                    wakeFailed = true
                    log("voice: wake word unavailable (${t.message})")
                    null
                }
            }
        }
    }

    private fun toBytes(samples: ShortArray, n: Int): ByteArray {
        val out = ByteArray(n * 2)
        for (i in 0 until n) {
            val v = samples[i].toInt()
            out[2 * i] = v.toByte()
            out[2 * i + 1] = (v shr 8).toByte()
        }
        return out
    }

    private fun hasMicPermission() =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun keepAwakeWhileBusy() {
        scope.launch {
            while (isActive) {
                val p = Voice.ui.value.phase
                if (p == VoicePhase.LISTENING || p == VoicePhase.THINKING || p == VoicePhase.SPEAKING) onActivity()
                delay(1_000)
            }
        }
    }

    /** Lets Home Assistant find the panel (Settings → Devices → discovered: ESPHome). */
    private fun advertise() {
        val info = NsdServiceInfo().apply {
            serviceName = this@VoiceSatellite.serviceName
            serviceType = "_esphomelib._tcp"
            port = advertisedPort
            // What Home Assistant reads from an ESPHome announcement.
            setAttribute("mac", server.identity.macPlain)
            setAttribute("friendly_name", server.identity.friendlyName)
            setAttribute("version", ApiServer.ESPHOME_VERSION)
            setAttribute("platform", "Android")
            setAttribute("network", "wifi")
            setAttribute("project_name", "WakePanel.WakePanel")
            setAttribute("project_version", server.identity.projectVersion)
            if (server.hasKey) setAttribute("api_encryption", NOISE) else setAttribute("api_encryption_supported", NOISE)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = log("voice: announced as ${info.serviceName} on port $advertisedPort")
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) = log("voice: zeroconf failed ($code)")
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
        }
        runCatching { context.getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onSuccess { nsdListener = listener }
            .onFailure { log("voice: zeroconf unavailable (${it.message})") }
    }

    private fun unadvertise() {
        nsdListener?.let { runCatching { context.getSystemService(NsdManager::class.java).unregisterService(it) } }
        nsdListener = null
    }

    companion object {
        private const val TAG = "WakePanel/Voice"
        const val RATE = 16_000

        /** The wake word models in assets/wake, offered to Home Assistant. */
        val WAKE_WORDS = listOf("hey_jarvis", "okay_nabu", "hey_mycroft")

        /** 1024 samples of 16-bit mono: 64 ms. */
        private const val CHUNK_SAMPLES = 1024

        /** Audio from before a wake word, for Home Assistant's check (as ESPHome: 1.5 s). */
        private const val PREROLL_SAMPLES = RATE * 3 / 2

        /** Home Assistant ends the recording when the speaker stops; this is the backstop. */
        private const val MAX_LISTEN_MS = 15_000L
        private const val NOISE = "Noise_NNpsk0_25519_ChaChaPoly_SHA256"
    }
}

/** The last [capacity] samples heard, as 16-bit little-endian PCM on demand. */
class PrerollBuffer(private val capacity: Int) {
    private val ring = ShortArray(capacity)
    private var next = 0
    private var filled = 0

    fun add(samples: ShortArray, n: Int) {
        for (i in 0 until n) {
            ring[next] = samples[i]
            next = (next + 1) % capacity
        }
        filled = minOf(capacity, filled + n)
    }

    fun clear() {
        next = 0
        filled = 0
    }

    /** Oldest first. */
    fun bytes(): ByteArray {
        val out = ByteArray(filled * 2)
        var j = (next - filled + capacity) % capacity
        for (i in 0 until filled) {
            val v = ring[j].toInt()
            out[2 * i] = v.toByte()
            out[2 * i + 1] = (v shr 8).toByte()
            j = (j + 1) % capacity
        }
        return out
    }
}
