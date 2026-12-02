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
import de.patrick_banholzer.wakepanel.voice.wake.MicroFrontend
import de.patrick_banholzer.wakepanel.voice.wake.WakeWordDetector
import de.patrick_banholzer.wakepanel.voice.wake.WakeWordSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import java.io.BufferedInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

enum class VoicePhase {
    /** No Home Assistant connection. */
    OFFLINE,

    /** Home Assistant muted the satellite. */
    PAUSED,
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
    /** The wake word the panel listens for right now, if any. */
    val wakeWord: String? = null,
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
 * The panel as an Assist satellite over the Wyoming protocol: Home Assistant
 * finds it on the network (zeroconf `_wyoming._tcp`), connects, and runs its
 * Assist pipeline on what the microphone hears after a tap. Answers and
 * announcements play on the panel's speaker.
 *
 * With the wake word on, the microphone stays open and a microWakeWord model
 * listens on the panel itself; only after the wake word does audio go to Home
 * Assistant. Home Assistant decides when the speaker stopped (voice-stopped),
 * with a time limit here as a backstop.
 */
class VoiceSatellite(
    private val context: Context,
    private val scope: CoroutineScope,
    private val port: Int,
    private val serviceName: String,
    private val satelliteName: String,
    private val version: String,
    /** The Home Assistant host from the settings; empty: pair with the first (see [VoicePeers]). */
    allowedHost: String,
    /** Called with the address paired with, to be written to the settings. */
    private val onPaired: (String) -> Unit,
    /** Keeps the panel awake while a conversation runs. */
    private val onActivity: () -> Unit,
    private val log: (String) -> Unit,
) {
    private var server: ServerSocket? = null
    private var acceptJob: Job? = null

    @Volatile
    private var connection: Connection? = null

    @Volatile
    private var paused = true

    /** The recording loop: runs while streaming to Home Assistant or listening for the wake word. */
    private var micJob: Job? = null

    /** Where microphone audio goes right now (a running pipeline), if anywhere. */
    @Volatile
    private var streamTo: Connection? = null

    @Volatile
    private var streamStarted = 0L

    @Volatile
    private var wakeEnabled = false

    /** Set when the wake word model must forget what it heard (after a conversation). */
    @Volatile
    private var wakeResetPending = false
    private var wakeFailed = false
    private val wakeSpec: WakeWordSpec? by lazy { runCatching { WakeWordSpec.load(context) }.getOrNull() }
    private var detector: WakeWordDetector? = null
    private val frontend = MicroFrontend()
    private val player = PcmPlayer(scope)
    private var nsdListener: NsdManager.RegistrationListener? = null

    /** Who may connect: the settings' value, or the address paired with since. */
    @Volatile
    private var allowedHost = allowedHost.trim()

    /** The settings' value last seen, so a pairing is not undone before it is saved. */
    private var settingsHost = allowedHost.trim()

    /** Logged once per address, not at every attempt. */
    @Volatile
    private var lastRefused: String? = null

    /** Messages go out in order through one writer, from any thread (also the button's). */
    private class Connection(val socket: Socket, val out: OutputStream) {
        val peer: InetAddress = VoicePeers.normalize(socket.inetAddress)

        val outgoing = Channel<ByteArray>(Channel.UNLIMITED)

        fun send(bytes: ByteArray) {
            outgoing.trySend(bytes)
        }

        suspend fun writeLoop() {
            try {
                for (bytes in outgoing) {
                    out.write(bytes)
                    out.flush()
                }
            } catch (e: IOException) {
                runCatching { socket.close() }
            }
        }
    }

    fun start() {
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(port))
        }
        server = socket
        Voice.satellite = this
        Voice.reset()
        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val client = try {
                    socket.accept()
                } catch (e: IOException) {
                    break
                }
                // Home Assistant also opens short connections that only ask for `describe`
                // (discovery, info refresh): every connection is served, and only the one that
                // sends run-satellite becomes the satellite's.
                val c = Connection(client, client.getOutputStream())
                Log.d(TAG, "connection from ${c.peer.hostAddress}")
                launch {
                    if (VoicePeers.allowed(c.peer, allowedHost)) serve(c) else refuse(c)
                }
            }
        }
        advertise()
        keepAwakeWhileBusy()
    }

    fun stop() {
        val loop = micJob
        wakeEnabled = false
        stopMic(sendStop = false)
        player.abort()
        runCatching { connection?.socket?.close() }
        runCatching { server?.close() }
        acceptJob?.cancel()
        nsdListener?.let { runCatching { context.getSystemService(NsdManager::class.java).unregisterService(it) } }
        nsdListener = null
        if (Voice.satellite === this) Voice.satellite = null
        Voice.reset()
        scope.launch(Dispatchers.IO) {
            loop?.join()
            detector?.close()
            detector = null
        }
    }

    /**
     * The Home Assistant host from the settings changed (entered, or cleared to pair
     * anew). A connection from another address is closed.
     */
    fun setAllowedHost(host: String) {
        val h = host.trim()
        synchronized(this) {
            if (h == settingsHost) return
            settingsHost = h
            allowedHost = h
        }
        scope.launch(Dispatchers.IO) {
            val c = connection ?: return@launch
            if (!VoicePeers.allowed(c.peer, h)) runCatching { c.socket.close() }
        }
    }

    /**
     * Whether [c] may become the satellite's connection. Without a host in the
     * settings, the first connection to ask pairs the panel with its address.
     */
    private fun claim(c: Connection): Boolean {
        val address = c.peer.hostAddress ?: return false
        // Pairs only while unpaired; afterwards the pairing (or the settings) decides.
        val pairedNow = synchronized(this) {
            if (allowedHost.isEmpty()) {
                allowedHost = address
                true
            } else {
                false
            }
        }
        // A host name may need a lookup: not while holding the lock the microphone uses.
        if (!pairedNow) return VoicePeers.allowed(c.peer, allowedHost)
        log("voice: paired with Home Assistant at $address; other addresses are refused")
        onPaired(address)
        return true
    }

    private fun refuse(c: Connection) {
        val from = c.peer.hostAddress ?: "?"
        Log.w(TAG, "refused connection from $from")
        if (lastRefused != from) {
            lastRefused = from
            log("voice: refused connection from $from (only $allowedHost may connect)")
        }
        runCatching { c.socket.close() }
    }

    /** Listen for the wake word on the panel (microphone stays open) or not. */
    fun setWakeWord(on: Boolean) {
        if (wakeEnabled == on) return
        wakeEnabled = on
        wakeResetPending = true
        Voice.update { it.copy(wakeWord = null) }
        updateMic()
    }

    /** Answers and announcements with the radio voice, from the next one on. */
    fun setRadioVoice(on: Boolean) {
        player.radioVoice = on
    }

    /** The panel's button: start listening, or stop early. */
    fun talk() {
        val c = connection
        when {
            c == null -> Voice.update { VoiceUi(VoicePhase.OFFLINE, error = "offline") }
            paused -> Voice.update { it.copy(error = "paused") }
            streamTo != null -> stopMic(sendStop = true)
            !hasMicPermission() -> Voice.update { it.copy(error = "microphone") }
            else -> startStream(c, wakeWord = null)
        }
    }

    /** Starts a pipeline on Home Assistant and sends it what the microphone hears. */
    private fun startStream(c: Connection, wakeWord: String?) {
        player.abort()
        if (wakeWord != null) send(c, "detection", mapOf("name" to wakeWord, "timestamp" to 0))
        send(c, "run-pipeline", mapOf("start_stage" to "asr", "end_stage" to "tts", "restart_on_end" to false))
        streamStarted = SystemClock.elapsedRealtime()
        streamTo = c
        onActivity()
        Voice.update { VoiceUi(VoicePhase.LISTENING, wakeWord = it.wakeWord) }
        updateMic()
    }

    private suspend fun serve(c: Connection) = coroutineScope {
        val writer = launch(Dispatchers.IO) { c.writeLoop() }
        try {
            val input = BufferedInputStream(c.socket.getInputStream())
            while (true) handle(c, WyomingCodec.read(input))
        } catch (e: IOException) {
            // closed by Home Assistant, by a newer connection, or by stop()
        } finally {
            if (connection === c) {
                connection = null
                paused = true
                stopMic(sendStop = false)
                player.abort()
                Voice.update { VoiceUi(VoicePhase.OFFLINE) }
                log("voice: Home Assistant disconnected")
            }
            runCatching { c.socket.close() }
            c.outgoing.close()
            writer.cancel()
        }
    }

    private fun handle(c: Connection, e: WyomingEvent) {
        if (e.type != "ping" && e.type != "audio-chunk") Log.d(TAG, "<- $e")
        when (e.type) {
            "describe" -> send(c, "info", WyomingCodec.info(satelliteName, version, wakeSpec?.takeIf { wakeEnabled && !wakeFailed }))
            "ping" -> send(c, "pong", mapOf("text" to e.data.optString("text", "").ifEmpty { null }))
            "run-satellite" -> Unit // handled below
            else -> if (connection !== c) return // pipeline and audio belong to the satellite connection
        }
        when (e.type) {
            "run-satellite" -> {
                // A connection from before the pairing, from another address.
                if (!claim(c)) return refuse(c)
                val previous = connection
                if (previous !== c) {
                    // Home Assistant reconnected: the newer satellite connection wins.
                    connection = c
                    previous?.let { stopMic(sendStop = false); runCatching { it.socket.close() } }
                    log("voice: Home Assistant connected from ${c.socket.inetAddress.hostAddress}")
                }
                paused = false
                Voice.update { if (it.phase == VoicePhase.OFFLINE || it.phase == VoicePhase.PAUSED) VoiceUi(VoicePhase.READY) else it }
                updateMic()
            }
            "pause-satellite" -> {
                paused = true
                stopMic(sendStop = false)
                Voice.update { VoiceUi(VoicePhase.PAUSED) }
            }
            "voice-stopped" -> {
                stopMic(sendStop = true)
                Voice.update { it.copy(phase = VoicePhase.THINKING) }
            }
            "transcript" -> {
                stopMic(sendStop = true)
                Voice.update { it.copy(phase = VoicePhase.THINKING, heard = e.data.optString("text")) }
            }
            "synthesize" -> Voice.update { it.copy(answer = e.data.optString("text")) }
            "audio-start" -> {
                player.begin(e.data.optInt("rate", 22050), e.data.optInt("width", 2), e.data.optInt("channels", 1))
                Voice.update { it.copy(phase = VoicePhase.SPEAKING) }
            }
            "audio-chunk" -> e.payload?.let { player.write(it) }
            "audio-stop" -> player.end {
                send(c, "played")
                Voice.update { it.copy(phase = if (paused) VoicePhase.PAUSED else VoicePhase.READY) }
            }
            "error" -> {
                stopMic(sendStop = false)
                val text = e.data.optString("text").ifEmpty { e.data.optString("code") }
                log("voice: error from Home Assistant: $text")
                Voice.update { it.copy(phase = VoicePhase.READY, error = text) }
            }
            else -> Unit // detect, transcribe, voice-started, timers: nothing to do yet
        }
    }

    private fun send(c: Connection, type: String, data: Map<String, Any?> = emptyMap(), payload: ByteArray? = null) {
        c.send(WyomingCodec.encode(type, data, payload))
    }

    /** Ends the stream to Home Assistant (and, if nothing else needs it, the microphone). */
    private fun stopMic(sendStop: Boolean) {
        val c = streamTo
        streamTo = null
        if (c != null) {
            wakeResetPending = true
            if (sendStop) send(c, "audio-stop", mapOf("timestamp" to 0))
        }
        updateMic()
    }

    private fun wantMic() =
        streamTo != null || (wakeEnabled && !wakeFailed && connection != null && !paused && hasMicPermission())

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
        val listening = wakeEnabled && !wakeFailed && want
        Voice.update { it.copy(wakeWord = if (listening) wakeSpec?.phrase else null) }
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
                Voice.update { it.copy(phase = if (connection == null) VoicePhase.OFFLINE else VoicePhase.READY, error = "microphone") }
                streamTo?.let { send(it, "audio-stop", mapOf("timestamp" to 0)) }
                streamTo = null
                wakeFailed = true
                return
            }
            record.startRecording()
            val samples = ShortArray(CHUNK_SAMPLES)
            var streaming: Connection? = null
            var timestampMs = 0L
            while (coroutineContext.isActive) {
                val n = record.read(samples, 0, samples.size)
                if (n <= 0) continue
                val target = streamTo
                if (target !== streaming) {
                    streaming = target
                    timestampMs = 0
                }
                if (target != null) {
                    if (SystemClock.elapsedRealtime() - streamStarted > MAX_LISTEN_MS) {
                        stopMic(sendStop = true)
                        Voice.update { it.copy(phase = VoicePhase.THINKING) }
                        continue
                    }
                    send(target, "audio-chunk", WyomingCodec.audioFormat(RATE, 2, 1, timestampMs), toBytes(samples, n))
                    timestampMs += n * 1000L / RATE
                } else if (wakeEnabled) {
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
        val d = detector ?: loadDetector() ?: return
        if (Voice.ui.value.phase == VoicePhase.SPEAKING) {
            // The panel's own answer or announcement must not wake it (it may say "Jarvis").
            wakeResetPending = true
            return
        }
        if (wakeResetPending) {
            wakeResetPending = false
            d.reset()
            frontend.reset()
        }
        var heard = false
        var offset = 0
        while (offset < n) {
            offset += frontend.process(samples, offset, n - offset) { features ->
                if (d.feed(features) != null && d.detected) heard = true
            }
        }
        if (!heard) return
        val c = connection
        if (c == null || paused) return
        log("voice: wake word \"${d.spec.phrase}\" (probability ${"%.2f".format(d.lastProbability)})")
        startStream(c, wakeWord = d.spec.id)
    }

    private fun loadDetector(): WakeWordDetector? {
        if (wakeFailed) return null
        val spec = wakeSpec
        val d = try {
            if (spec == null) error("no model")
            WakeWordDetector(context, spec)
        } catch (t: Throwable) { // also a missing native library
            wakeFailed = true
            log("voice: wake word unavailable (${t.message})")
            Voice.update { it.copy(wakeWord = null) }
            return null
        }
        detector = d
        log("voice: listening for \"${d.spec.phrase}\"")
        return d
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

    /** Lets Home Assistant find the panel (Settings → Devices → discovered: Wyoming). */
    private fun advertise() {
        val info = NsdServiceInfo().apply {
            serviceName = this@VoiceSatellite.serviceName
            serviceType = "_wyoming._tcp"
            port = this@VoiceSatellite.port
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = log("voice: announced as ${info.serviceName} on port $port")
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) = log("voice: zeroconf failed ($code)")
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
        }
        runCatching { context.getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onSuccess { nsdListener = listener }
            .onFailure { log("voice: zeroconf unavailable (${it.message})") }
    }

    companion object {
        private const val TAG = "WakePanel/Voice"
        const val RATE = 16_000

        /** 1024 samples of 16-bit mono: 64 ms, the chunk size Home Assistant uses itself. */
        private const val CHUNK_SAMPLES = 1024

        /** Home Assistant ends the recording when the speaker stops; this is the backstop. */
        private const val MAX_LISTEN_MS = 15_000L
    }
}
