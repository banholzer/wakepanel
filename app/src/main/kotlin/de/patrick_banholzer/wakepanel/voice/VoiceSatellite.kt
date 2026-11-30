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
import java.io.BufferedInputStream
import java.io.IOException
import java.io.OutputStream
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
 * No wake word and no local voice detection yet: Home Assistant decides when
 * the speaker stopped (voice-stopped), with a time limit here as a backstop.
 */
class VoiceSatellite(
    private val context: Context,
    private val scope: CoroutineScope,
    private val port: Int,
    private val serviceName: String,
    private val satelliteName: String,
    private val version: String,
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

    @Volatile
    private var micJob: Job? = null
    private val player = PcmPlayer(scope)
    private var nsdListener: NsdManager.RegistrationListener? = null

    /** Messages go out in order through one writer, from any thread (also the button's). */
    private class Connection(val socket: Socket, val out: OutputStream) {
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
                Log.d(TAG, "connection from ${client.inetAddress.hostAddress}")
                launch { serve(c) }
            }
        }
        advertise()
        keepAwakeWhileBusy()
    }

    fun stop() {
        stopMic(sendStop = false)
        player.abort()
        runCatching { connection?.socket?.close() }
        runCatching { server?.close() }
        acceptJob?.cancel()
        nsdListener?.let { runCatching { context.getSystemService(NsdManager::class.java).unregisterService(it) } }
        nsdListener = null
        if (Voice.satellite === this) Voice.satellite = null
        Voice.reset()
    }

    /** The panel's button: start listening, or stop early. */
    fun talk() {
        val c = connection
        when {
            c == null -> Voice.update { VoiceUi(VoicePhase.OFFLINE, error = "offline") }
            paused -> Voice.update { it.copy(error = "paused") }
            micJob != null -> stopMic(sendStop = true)
            !hasMicPermission() -> Voice.update { it.copy(error = "microphone") }
            else -> {
                player.abort()
                send(c, "run-pipeline", mapOf("start_stage" to "asr", "end_stage" to "tts", "restart_on_end" to false))
                Voice.update { VoiceUi(VoicePhase.LISTENING) }
                startMic(c)
            }
        }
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
            "describe" -> send(c, "info", WyomingCodec.info(satelliteName, version))
            "ping" -> send(c, "pong", mapOf("text" to e.data.optString("text", "").ifEmpty { null }))
            "run-satellite" -> Unit // handled below
            else -> if (connection !== c) return // pipeline and audio belong to the satellite connection
        }
        when (e.type) {
            "run-satellite" -> {
                val previous = connection
                if (previous !== c) {
                    // Home Assistant reconnected: the newer satellite connection wins.
                    connection = c
                    previous?.let { stopMic(sendStop = false); runCatching { it.socket.close() } }
                    log("voice: Home Assistant connected from ${c.socket.inetAddress.hostAddress}")
                }
                paused = false
                Voice.update { if (it.phase == VoicePhase.OFFLINE || it.phase == VoicePhase.PAUSED) VoiceUi(VoicePhase.READY) else it }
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

    @SuppressLint("MissingPermission") // checked in talk()
    private fun startMic(c: Connection) {
        micJob = scope.launch(Dispatchers.IO) {
            val minBuffer = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, CHUNK_BYTES * 4),
            )
            var timedOut = false
            try {
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    Voice.update { it.copy(phase = VoicePhase.READY, error = "microphone") }
                    send(c, "audio-stop", mapOf("timestamp" to 0))
                    return@launch
                }
                record.startRecording()
                val started = SystemClock.elapsedRealtime()
                val buf = ByteArray(CHUNK_BYTES)
                var timestampMs = 0L
                while (isActive) {
                    if (SystemClock.elapsedRealtime() - started > MAX_LISTEN_MS) {
                        timedOut = true
                        break
                    }
                    val n = record.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    send(c, "audio-chunk", WyomingCodec.audioFormat(RATE, 2, 1, timestampMs), buf.copyOf(n))
                    timestampMs += n / 2 * 1000L / RATE
                }
            } finally {
                runCatching { record.stop() }
                record.release()
            }
            if (timedOut) {
                send(c, "audio-stop", mapOf("timestamp" to 0))
                micJob = null
                Voice.update { it.copy(phase = VoicePhase.THINKING) }
            }
        }
    }

    private fun stopMic(sendStop: Boolean) {
        val job = micJob ?: return
        micJob = null
        job.cancel()
        if (sendStop) connection?.let { send(it, "audio-stop", mapOf("timestamp" to 0)) }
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
        private const val CHUNK_BYTES = 2048

        /** Home Assistant ends the recording when the speaker stops; this is the backstop. */
        private const val MAX_LISTEN_MS = 15_000L
    }
}
