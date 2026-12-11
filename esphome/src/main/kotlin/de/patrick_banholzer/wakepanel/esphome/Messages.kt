// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.esphome

/*
 * The messages of the ESPHome native API (aioesphomeapi's api.proto) that a
 * voice satellite uses. Each object holds the message id (ID) and the field
 * numbers, named as in api.proto in upper case; ProtoSchemaTest compares
 * them with the file in src/test/resources.
 */

internal object HelloRequest {
    const val ID = 1
    const val CLIENT_INFO = 1
    const val API_VERSION_MAJOR = 2
    const val API_VERSION_MINOR = 3
}

internal object HelloResponse {
    const val ID = 2
    const val API_VERSION_MAJOR = 1
    const val API_VERSION_MINOR = 2
    const val SERVER_INFO = 3
    const val NAME = 4
}

internal object DisconnectRequest {
    const val ID = 5
    const val REASON = 1
}

internal object DisconnectResponse {
    const val ID = 6
}

internal object PingRequest {
    const val ID = 7
}

internal object PingResponse {
    const val ID = 8
}

internal object DeviceInfoRequest {
    const val ID = 9
}

internal object DeviceInfoResponse {
    const val ID = 10
    const val NAME = 2
    const val MAC_ADDRESS = 3
    const val ESPHOME_VERSION = 4
    const val COMPILATION_TIME = 5
    const val MODEL = 6
    const val PROJECT_NAME = 8
    const val PROJECT_VERSION = 9
    const val MANUFACTURER = 12
    const val FRIENDLY_NAME = 13
    const val VOICE_ASSISTANT_FEATURE_FLAGS = 17
    const val SUGGESTED_AREA = 16
    const val API_ENCRYPTION_SUPPORTED = 19
    const val API_ENCRYPTION_PROVISIONABLE = 26
}

/** API 1.15+: clients read the feature flags here and ignore those in DeviceInfoResponse. */
internal object DeviceCapabilitiesRequest {
    const val ID = 149
}

internal object DeviceCapabilitiesResponse {
    const val ID = 150
    const val VOICE_ASSISTANT = 2
}

internal object VoiceAssistantCapabilities {
    const val FEATURE_FLAGS = 1
}

internal object ListEntitiesRequest {
    const val ID = 11
}

internal object ListEntitiesDoneResponse {
    const val ID = 19
}

internal object SubscribeVoiceAssistantRequest {
    const val ID = 89
    const val SUBSCRIBE = 1
    const val FLAGS = 2
}

internal object VoiceAssistantAudioSettings {
    const val NOISE_SUPPRESSION_LEVEL = 1
    const val AUTO_GAIN = 2
    const val VOLUME_MULTIPLIER = 3
}

internal object VoiceAssistantRequest {
    const val ID = 90
    const val START = 1
    const val CONVERSATION_ID = 2
    const val FLAGS = 3
    const val AUDIO_SETTINGS = 4
    const val WAKE_WORD_PHRASE = 5
    const val WAKE_WORD_ID = 6
    const val WAKE_WORD_AUDIO_BYTES = 7
    const val WAKE_WORD_PROBABILITY = 8
    const val WAKE_WORD_PROBABILITY_CUTOFF = 9
}

internal object VoiceAssistantResponse {
    const val ID = 91
    const val PORT = 1
    const val ERROR = 2
}

internal object VoiceAssistantEventData {
    const val NAME = 1
    const val VALUE = 2
}

internal object VoiceAssistantEventResponse {
    const val ID = 92
    const val EVENT_TYPE = 1
    const val DATA = 2
}

internal object VoiceAssistantAudio {
    const val ID = 106
    const val DATA = 1
    const val END = 2
}

internal object VoiceAssistantAnnounceRequest {
    const val ID = 119
    const val MEDIA_ID = 1
    const val TEXT = 2
    const val PREANNOUNCE_MEDIA_ID = 3
    const val START_CONVERSATION = 4
}

internal object VoiceAssistantAnnounceFinished {
    const val ID = 120
    const val SUCCESS = 1
}

internal object VoiceAssistantWakeWord {
    const val ID_ = 1 // the field called "id" (ID is the message id elsewhere)
    const val WAKE_WORD = 2
    const val TRAINED_LANGUAGES = 3
}

internal object VoiceAssistantConfigurationRequest {
    const val ID = 121
}

internal object VoiceAssistantConfigurationResponse {
    const val ID = 122
    const val AVAILABLE_WAKE_WORDS = 1
    const val ACTIVE_WAKE_WORDS = 2
    const val MAX_ACTIVE_WAKE_WORDS = 3
}

internal object VoiceAssistantSetConfiguration {
    const val ID = 123
    const val ACTIVE_WAKE_WORDS = 1
}

internal object NoiseEncryptionSetKeyRequest {
    const val ID = 124
    const val KEY = 1
}

internal object NoiseEncryptionSetKeyResponse {
    const val ID = 125
    const val SUCCESS = 1
}

/** The messages above, for ProtoSchemaTest. */
internal val SCHEMA: List<Any> = listOf(
    HelloRequest, HelloResponse, DisconnectRequest, DisconnectResponse, PingRequest, PingResponse,
    DeviceInfoRequest, DeviceInfoResponse, DeviceCapabilitiesRequest, DeviceCapabilitiesResponse,
    VoiceAssistantCapabilities, ListEntitiesRequest, ListEntitiesDoneResponse,
    SubscribeVoiceAssistantRequest, VoiceAssistantAudioSettings, VoiceAssistantRequest, VoiceAssistantResponse,
    VoiceAssistantEventData, VoiceAssistantEventResponse, VoiceAssistantAudio, VoiceAssistantAnnounceRequest,
    VoiceAssistantAnnounceFinished, VoiceAssistantWakeWord, VoiceAssistantConfigurationRequest,
    VoiceAssistantConfigurationResponse, VoiceAssistantSetConfiguration, NoiseEncryptionSetKeyRequest,
    NoiseEncryptionSetKeyResponse,
)

/** api.proto `VoiceAssistantEvent`: what Home Assistant's pipeline is doing. */
enum class VoiceEvent(val code: Int) {
    ERROR(0),
    RUN_START(1),
    RUN_END(2),
    STT_START(3),
    STT_END(4),
    INTENT_START(5),
    INTENT_END(6),
    TTS_START(7),
    TTS_END(8),
    WAKE_WORD_START(9),
    WAKE_WORD_END(10),
    STT_VAD_START(11),
    STT_VAD_END(12),
    WAKE_WORD_REJECTED(13),
    TTS_STREAM_START(98),
    TTS_STREAM_END(99),
    INTENT_PROGRESS(100),
    ;

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code }
    }
}

/** api.proto `VoiceAssistantFeature` (DeviceInfoResponse.voice_assistant_feature_flags). */
object VoiceFeature {
    const val VOICE_ASSISTANT = 1 shl 0
    const val SPEAKER = 1 shl 1
    const val API_AUDIO = 1 shl 2
    const val TIMERS = 1 shl 3
    const val ANNOUNCE = 1 shl 4
    const val START_CONVERSATION = 1 shl 5
    const val MULTI_CHANNEL_AUDIO = 1 shl 6
    const val WAKE_WORD_AUDIO = 1 shl 7
}

/** api.proto `VoiceAssistantSubscribeFlag`. */
object VoiceSubscribeFlag {
    const val WAKE_WORD_AUDIO = 8
}
