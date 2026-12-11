// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.esphome

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/** Who the device is, as Home Assistant shows it. */
data class DeviceIdentity(
    /** Host-name style, stable: Home Assistant checks it on every connection. */
    val name: String,
    val friendlyName: String,
    /** 12 hex digits; Home Assistant's unique id for the device. */
    val mac: String,
    val manufacturer: String,
    val model: String,
    val projectVersion: String,
) {
    val macColons: String get() = mac.uppercase().chunked(2).joinToString(":")
    val macPlain: String get() = mac.lowercase()
}

data class WakeWordOption(val id: String, val phrase: String, val languages: List<String>)

/** The wake word that started a conversation, and the audio from before it (see [ApiServer.startConversation]). */
data class WakeDetection(
    val id: String,
    val phrase: String,
    val probability: Float,
    val cutoff: Float,
    /** Bytes of 16 kHz 16-bit mono audio sent ahead of the live audio; 0 when Home Assistant did not ask for it. */
    val audioBytes: Int,
)

/** Where the device keeps its encryption key (set by Home Assistant). */
interface KeyStore {
    fun load(): ByteArray?

    /** [key] null removes it. */
    fun save(key: ByteArray?)
}

/** What the API server tells the voice satellite. Called on connection threads. */
interface VoiceListener {
    /** A Home Assistant with the key subscribed to the voice assistant, or went away. */
    fun onVoiceClient(present: Boolean, wakeWordAudio: Boolean)

    /** Home Assistant answered a [ApiServer.startConversation]; [error] means it will not run. */
    fun onPipelineStarted(error: Boolean)

    fun onEvent(event: VoiceEvent, data: Map<String, String>)

    /** A chunk of the answer: 16 kHz 16-bit mono, between TTS_STREAM_START and TTS_STREAM_END. */
    fun onAudio(pcm: ByteArray)

    fun onAnnounce(mediaUrl: String, text: String, preannounceUrl: String, startConversation: Boolean)

    fun onActiveWakeWords(ids: List<String>)

    /** The key was set or removed (Home Assistant or [ApiServer.forgetKey]). */
    fun onKeyChanged(hasKey: Boolean)

    fun log(message: String)
}

/**
 * The ESPHome native API as a device: Home Assistant connects (TCP 6053),
 * reads the device info, and uses it as a voice satellite.
 *
 * Encryption: a new device has no key. Home Assistant then connects in
 * plaintext (it can read the device info, nothing else) and sets a key it
 * generates over a Noise connection with the well-known provisioning key, as
 * with ESPHome devices since 2026. From then on only Noise with that key gets
 * in; the voice assistant runs only on such connections. [forgetKey] (or Home
 * Assistant removing the device) makes the device new again.
 */
class ApiServer(
    private val scope: CoroutineScope,
    private val port: Int,
    val identity: DeviceIdentity,
    private val keyStore: KeyStore,
    private val wakeWords: List<WakeWordOption>,
    /** The active wake word ids, kept by the app. */
    private val activeWakeWords: () -> List<String>,
    private val listener: VoiceListener,
    private val featureFlags: Int = DEFAULT_FEATURES,
) {
    private var server: ServerSocket? = null
    private var acceptJob: Job? = null
    private val sessions = CopyOnWriteArrayList<Session>()

    @Volatile
    private var key: ByteArray? = keyStore.load()?.takeIf { it.size == 32 }

    /** The session the voice assistant talks to: the newest authenticated subscriber. */
    @Volatile
    private var voice: Session? = null

    val hasKey: Boolean get() = key != null

    val boundPort: Int get() = server?.localPort ?: port

    fun start() {
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(port))
        }
        server = socket
        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val client = try {
                    socket.accept()
                } catch (e: IOException) {
                    break
                }
                val s = Session(client)
                sessions += s
                launch { s.run() }
            }
        }
    }

    fun stop() {
        runCatching { server?.close() }
        acceptJob?.cancel()
        sessions.forEach { it.close() }
        sessions.clear()
        voice = null
    }

    /** Forgets the key: every connection ends, and Home Assistant must set a new one (add the device again). */
    fun forgetKey() {
        setKey(null)
    }

    /**
     * Asks Home Assistant to run its pipeline from speech-to-text on audio sent
     * with [sendAudio] (right away, without waiting for the answer). [wake] tells
     * which wake word started it; [conversationId] continues a conversation.
     * False when no Home Assistant listens.
     */
    fun startConversation(wake: WakeDetection?, conversationId: String?): Boolean {
        val s = voice ?: return false
        val w = ProtoWriter()
            .bool(VoiceAssistantRequest.START, true)
            .string(VoiceAssistantRequest.CONVERSATION_ID, conversationId)
            .uint32(VoiceAssistantRequest.FLAGS, FLAG_USE_VAD)
            .message(
                VoiceAssistantRequest.AUDIO_SETTINGS,
                ProtoWriter().float(VoiceAssistantAudioSettings.VOLUME_MULTIPLIER, 1f),
            )
            .string(VoiceAssistantRequest.WAKE_WORD_PHRASE, wake?.phrase)
        if (wake != null && s.wakeWordAudio) {
            // Only with the buffered audio: an id tells Home Assistant to expect it.
            w.string(VoiceAssistantRequest.WAKE_WORD_ID, wake.id)
                .uint32(VoiceAssistantRequest.WAKE_WORD_AUDIO_BYTES, wake.audioBytes)
                .float(VoiceAssistantRequest.WAKE_WORD_PROBABILITY, wake.probability)
                .float(VoiceAssistantRequest.WAKE_WORD_PROBABILITY_CUTOFF, wake.cutoff)
        }
        return s.send(VoiceAssistantRequest.ID, w)
    }

    /** Microphone audio for the running pipeline: 16 kHz 16-bit mono. */
    fun sendAudio(pcm: ByteArray): Boolean = voice?.send(VoiceAssistantAudio.ID, ProtoWriter().bytes(VoiceAssistantAudio.DATA, pcm)) ?: false

    /** The speaker stopped (or the time is up): Home Assistant goes on with what it has. */
    fun endAudio() {
        voice?.send(VoiceAssistantAudio.ID, ProtoWriter().bool(VoiceAssistantAudio.END, true))
    }

    /** Ends the running pipeline without an answer. */
    fun abortConversation() {
        voice?.send(VoiceAssistantRequest.ID, ProtoWriter().bool(VoiceAssistantRequest.START, false))
    }

    /** An announcement, or the answer of a conversation, has been played. */
    fun announceFinished(success: Boolean) {
        voice?.send(VoiceAssistantAnnounceFinished.ID, ProtoWriter().bool(VoiceAssistantAnnounceFinished.SUCCESS, success))
    }

    /** Home Assistant asked for the audio from before each wake word (to check it). */
    val wakeWordAudioWanted: Boolean get() = voice?.wakeWordAudio == true

    /** [keep] (the session that set the key) closes itself once its answer is out. */
    private fun setKey(newKey: ByteArray?, keep: Session? = null) {
        synchronized(this) {
            keyStore.save(newKey)
            key = newKey
        }
        // As ESPHome: a new key ends every session that began before it.
        sessions.forEach { if (it !== keep) it.close() }
        listener.onKeyChanged(newKey != null)
    }

    private inner class Session(private val socket: Socket) {
        @Volatile
        private var transport: Transport? = null
        private var writer: Job? = null
        private val peer = socket.inetAddress?.hostAddress ?: "?"

        @Volatile
        var wakeWordAudio = false
            private set

        /** Messages go out in order through one writer, from any thread (the microphone's, the UI's). */
        private val outgoing = Channel<Packet>(Channel.UNLIMITED)

        fun close() {
            runCatching { socket.close() }
            outgoing.close()
        }

        fun send(type: Int, w: ProtoWriter): Boolean {
            if (transport == null) return false
            return outgoing.trySend(Packet(type, w.toByteArray())).isSuccess
        }

        /** Closes the connection after what was queued before. */
        fun sendClose() {
            outgoing.trySend(CLOSE)
        }

        private suspend fun writeLoop(t: Transport) {
            try {
                for (p in outgoing) {
                    if (p === CLOSE) break
                    t.write(p.type, p.data)
                }
            } catch (e: IOException) {
                // the reader notices too
            } finally {
                runCatching { socket.close() }
            }
        }

        suspend fun run() {
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = HANDSHAKE_TIMEOUT_MS
                val input = BufferedInputStream(socket.getInputStream())
                val output = BufferedOutputStream(socket.getOutputStream())
                val t = Transport.accept(input, output, key, identity.name, identity.macPlain)
                transport = t
                writer = scope.launch(Dispatchers.IO) { writeLoop(t) }
                // Home Assistant pings every 20 s or so; a silent peer is gone.
                socket.soTimeout = IDLE_TIMEOUT_MS
                while (true) handle(t, t.read())
            } catch (e: Transport.RequiresEncryption) {
                listener.log("api: plaintext connection from $peer refused (encryption required)")
            } catch (e: Transport.WrongKey) {
                listener.log("api: connection from $peer refused (wrong key)")
            } catch (e: SocketTimeoutException) {
                // handshake never finished, or the peer went silent
            } catch (e: IOException) {
                // closed by the peer, by stop(), or by a new key
            } catch (e: Exception) {
                // A fault in handling one message ends this connection, not the app.
                listener.log("api: connection from $peer failed: $e")
            } finally {
                close()
                writer?.cancel()
                sessions -= this
                if (voice === this) {
                    voice = null
                    listener.onVoiceClient(present = false, wakeWordAudio = false)
                }
            }
        }

        private fun handle(t: Transport, p: Packet) {
            val m = ProtoMessage.parse(p.data)
            when (p.type) {
                HelloRequest.ID -> send(
                    HelloResponse.ID,
                    ProtoWriter()
                        .uint32(HelloResponse.API_VERSION_MAJOR, API_MAJOR)
                        .uint32(HelloResponse.API_VERSION_MINOR, API_MINOR)
                        .string(HelloResponse.SERVER_INFO, "WakePanel ${identity.projectVersion}")
                        .string(HelloResponse.NAME, identity.name),
                ).also { listener.log("api: ${m.string(HelloRequest.CLIENT_INFO)} connected from $peer${if (t.authenticated) " (encrypted)" else ""}") }
                PingRequest.ID -> send(PingResponse.ID, ProtoWriter())
                DisconnectRequest.ID -> {
                    send(DisconnectResponse.ID, ProtoWriter())
                    sendClose()
                }
                DeviceInfoRequest.ID -> send(DeviceInfoResponse.ID, deviceInfo())
                DeviceCapabilitiesRequest.ID -> send(
                    DeviceCapabilitiesResponse.ID,
                    ProtoWriter().message(
                        DeviceCapabilitiesResponse.VOICE_ASSISTANT,
                        ProtoWriter().uint32(VoiceAssistantCapabilities.FEATURE_FLAGS, featureFlags),
                    ),
                )
                ListEntitiesRequest.ID -> send(ListEntitiesDoneResponse.ID, ProtoWriter())
                SubscribeVoiceAssistantRequest.ID -> subscribe(t, m)
                VoiceAssistantConfigurationRequest.ID -> send(VoiceAssistantConfigurationResponse.ID, configuration())
                VoiceAssistantSetConfiguration.ID -> if (t.authenticated) {
                    val ids = m.strings(VoiceAssistantSetConfiguration.ACTIVE_WAKE_WORDS)
                        .filter { id -> wakeWords.any { it.id == id } }.distinct().take(MAX_ACTIVE_WAKE_WORDS)
                    listener.onActiveWakeWords(ids)
                }
                NoiseEncryptionSetKeyRequest.ID -> setKeyRequest(t, m)
                else -> if (voice === this) voiceMessage(p.type, m)
                // Everything else (states, logs, services, time) has nothing to answer.
            }
        }

        private fun voiceMessage(type: Int, m: ProtoMessage) {
            when (type) {
                VoiceAssistantResponse.ID -> listener.onPipelineStarted(m.bool(VoiceAssistantResponse.ERROR))
                VoiceAssistantEventResponse.ID -> {
                    val event = VoiceEvent.of(m.uint32(VoiceAssistantEventResponse.EVENT_TYPE)) ?: return
                    val data = m.messages(VoiceAssistantEventResponse.DATA)
                        .associate { it.string(VoiceAssistantEventData.NAME) to it.string(VoiceAssistantEventData.VALUE) }
                    listener.onEvent(event, data)
                }
                VoiceAssistantAudio.ID -> {
                    val pcm = m.bytes(VoiceAssistantAudio.DATA)
                    if (pcm.isNotEmpty()) listener.onAudio(pcm)
                }
                VoiceAssistantAnnounceRequest.ID -> listener.onAnnounce(
                    m.string(VoiceAssistantAnnounceRequest.MEDIA_ID),
                    m.string(VoiceAssistantAnnounceRequest.TEXT),
                    m.string(VoiceAssistantAnnounceRequest.PREANNOUNCE_MEDIA_ID),
                    m.bool(VoiceAssistantAnnounceRequest.START_CONVERSATION),
                )
            }
        }

        private fun subscribe(t: Transport, m: ProtoMessage) {
            if (!m.bool(SubscribeVoiceAssistantRequest.SUBSCRIBE)) {
                if (voice === this) {
                    voice = null
                    listener.onVoiceClient(present = false, wakeWordAudio = false)
                }
                return
            }
            if (!t.authenticated) {
                // A keyless session: Home Assistant sets the key next and comes back with it.
                listener.log("api: voice assistant waits for Home Assistant to set the encryption key")
                return
            }
            wakeWordAudio = m.uint32(SubscribeVoiceAssistantRequest.FLAGS) and VoiceSubscribeFlag.WAKE_WORD_AUDIO != 0
            val previous = voice
            voice = this
            if (previous != null && previous !== this) previous.close() // a newer Home Assistant connection wins
            listener.onVoiceClient(present = true, wakeWordAudio = wakeWordAudio)
        }

        private fun setKeyRequest(t: Transport, m: ProtoMessage) {
            val raw = m.bytes(NoiseEncryptionSetKeyRequest.KEY)
            // Never over plaintext: the key would cross the network readable.
            val newKey = if (raw.isEmpty()) null else runCatching { Base64.getDecoder().decode(raw) }.getOrNull()
            val ok = t is Transport.Noise && when {
                raw.isEmpty() -> t.authenticated // only Home Assistant with the key may remove it
                newKey == null || newKey.size != 32 || newKey.all { it == 0.toByte() } -> false
                else -> true
            }
            send(NoiseEncryptionSetKeyResponse.ID, ProtoWriter().bool(NoiseEncryptionSetKeyResponse.SUCCESS, ok))
            if (!ok) {
                listener.log("api: refused an encryption key from $peer")
                return
            }
            listener.log(if (newKey == null) "api: Home Assistant removed the encryption key" else "api: Home Assistant set the encryption key")
            setKey(newKey, keep = this)
            sendClose()
        }

        private fun deviceInfo() = ProtoWriter()
            .string(DeviceInfoResponse.NAME, identity.name)
            .string(DeviceInfoResponse.FRIENDLY_NAME, identity.friendlyName)
            .string(DeviceInfoResponse.MAC_ADDRESS, identity.macColons)
            .string(DeviceInfoResponse.ESPHOME_VERSION, ESPHOME_VERSION)
            .string(DeviceInfoResponse.MODEL, identity.model)
            .string(DeviceInfoResponse.MANUFACTURER, identity.manufacturer)
            // "Manufacturer.Model" on the device page; the firmware line shows our version.
            .string(DeviceInfoResponse.PROJECT_NAME, "WakePanel.${identity.model.replace('.', ' ')}")
            .string(DeviceInfoResponse.PROJECT_VERSION, identity.projectVersion)
            .uint32(DeviceInfoResponse.VOICE_ASSISTANT_FEATURE_FLAGS, featureFlags)
            .bool(DeviceInfoResponse.API_ENCRYPTION_SUPPORTED, true)
            .bool(DeviceInfoResponse.API_ENCRYPTION_PROVISIONABLE, key == null)

        private fun configuration(): ProtoWriter {
            val w = ProtoWriter()
            for (ww in wakeWords) {
                w.message(
                    VoiceAssistantConfigurationResponse.AVAILABLE_WAKE_WORDS,
                    ProtoWriter()
                        .string(VoiceAssistantWakeWord.ID_, ww.id)
                        .string(VoiceAssistantWakeWord.WAKE_WORD, ww.phrase)
                        .strings(VoiceAssistantWakeWord.TRAINED_LANGUAGES, ww.languages),
                )
            }
            return w.strings(VoiceAssistantConfigurationResponse.ACTIVE_WAKE_WORDS, activeWakeWords())
                .uint32(VoiceAssistantConfigurationResponse.MAX_ACTIVE_WAKE_WORDS, MAX_ACTIVE_WAKE_WORDS)
        }
    }

    companion object {
        /** In a session's queue: close after what came before. */
        private val CLOSE = Packet(0, ByteArray(0))
        const val DEFAULT_PORT = 6053
        const val API_MAJOR = 1
        const val API_MINOR = 20

        /** The ESPHome release whose API this follows (shown on the device page). */
        const val ESPHOME_VERSION = "2026.11.0"
        const val MAX_ACTIVE_WAKE_WORDS = 2
        private const val FLAG_USE_VAD = 1
        private const val HANDSHAKE_TIMEOUT_MS = 30_000
        private const val IDLE_TIMEOUT_MS = 120_000

        const val DEFAULT_FEATURES = VoiceFeature.VOICE_ASSISTANT or VoiceFeature.SPEAKER or VoiceFeature.API_AUDIO or
            VoiceFeature.ANNOUNCE or VoiceFeature.START_CONVERSATION or VoiceFeature.WAKE_WORD_AUDIO
    }
}
