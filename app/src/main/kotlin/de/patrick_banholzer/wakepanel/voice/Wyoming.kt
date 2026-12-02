// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.voice

import de.patrick_banholzer.wakepanel.integration.Json
import de.patrick_banholzer.wakepanel.voice.wake.WakeWordSpec
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/** One Wyoming message: a type, JSON data, and optional binary payload (audio). */
class WyomingEvent(val type: String, val data: JSONObject = JSONObject(), val payload: ByteArray? = null) {
    override fun toString() = "$type ${data.toString().take(120)}${payload?.let { " +${it.size}B" } ?: ""}"
}

/**
 * The Wyoming protocol's framing (as in the `wyoming` Python package, which
 * Home Assistant uses): a JSON header line with type, version, data_length
 * and payload_length, then the data as JSON, then the payload.
 */
object WyomingCodec {
    const val VERSION = "1.8.0"
    private const val MAX_LINE = 64 * 1024
    private const val MAX_DATA = 1024 * 1024
    private const val MAX_PAYLOAD = 4 * 1024 * 1024

    fun encode(type: String, data: Map<String, Any?> = emptyMap(), payload: ByteArray? = null): ByteArray {
        val dataBytes = if (data.isEmpty()) null else Json.write(data).toByteArray(Charsets.UTF_8)
        val header = linkedMapOf<String, Any?>("type" to type, "version" to VERSION)
        if (dataBytes != null) header["data_length"] = dataBytes.size
        if (payload != null && payload.isNotEmpty()) header["payload_length"] = payload.size
        val out = ByteArrayOutputStream()
        out.write(Json.write(header).toByteArray(Charsets.UTF_8))
        out.write('\n'.code)
        if (dataBytes != null) out.write(dataBytes)
        if (payload != null && payload.isNotEmpty()) out.write(payload)
        return out.toByteArray()
    }

    /** Reads one event; throws [EOFException] when the peer closed the connection. */
    fun read(input: InputStream): WyomingEvent {
        val header = JSONObject(readLine(input))
        val data = header.optJSONObject("data") ?: JSONObject()
        val dataLength = header.optInt("data_length", 0)
        // Checked before reading: the buffer is allocated up front, a huge length would end the process.
        if (dataLength > MAX_DATA) throw IOException("data of $dataLength bytes refused")
        if (dataLength > 0) {
            val extra = JSONObject(String(readExactly(input, dataLength), Charsets.UTF_8))
            extra.keys().forEach { data.put(it, extra.get(it)) }
        }
        val payloadLength = header.optInt("payload_length", 0)
        if (payloadLength > MAX_PAYLOAD) throw IOException("payload of $payloadLength bytes refused")
        val payload = if (payloadLength > 0) readExactly(input, payloadLength) else null
        return WyomingEvent(header.getString("type"), data, payload)
    }

    private fun readLine(input: InputStream): String {
        val buf = ByteArrayOutputStream(256)
        while (true) {
            val b = input.read()
            if (b < 0) throw EOFException("connection closed")
            if (b == '\n'.code) break
            buf.write(b)
            if (buf.size() > MAX_LINE) throw IOException("header line too long")
        }
        return buf.toString("UTF-8")
    }

    private fun readExactly(input: InputStream, n: Int): ByteArray {
        val bytes = ByteArray(n)
        var read = 0
        while (read < n) {
            val r = input.read(bytes, read, n - read)
            if (r < 0) throw EOFException("connection closed")
            read += r
        }
        return bytes
    }

    /** The answer to `describe`: a satellite without local wake word or VAD (tap to talk). */
    fun info(name: String, version: String, wakeWord: WakeWordSpec? = null): Map<String, Any?> = linkedMapOf(
        "asr" to emptyList<Any>(),
        "tts" to emptyList<Any>(),
        "handle" to emptyList<Any>(),
        "intent" to emptyList<Any>(),
        // A wake word detected on the panel: Home Assistant resolves the detection's name to the phrase.
        "wake" to if (wakeWord == null) {
            emptyList<Any>()
        } else {
            listOf(
                linkedMapOf(
                    "name" to "microWakeWord",
                    "attribution" to linkedMapOf("name" to "Kevin Ahrendt", "url" to "https://github.com/kahrendt/microWakeWord"),
                    "installed" to true,
                    "description" to "On-device wake word",
                    "version" to version,
                    "models" to listOf(
                        linkedMapOf(
                            "name" to wakeWord.id,
                            "attribution" to linkedMapOf("name" to wakeWord.author, "url" to wakeWord.website),
                            "installed" to true,
                            "description" to wakeWord.phrase,
                            "version" to version,
                            "languages" to wakeWord.languages,
                            "phrase" to wakeWord.phrase,
                        ),
                    ),
                ),
            )
        },
        "mic" to emptyList<Any>(),
        "snd" to emptyList<Any>(),
        "satellite" to linkedMapOf(
            "name" to name,
            "attribution" to linkedMapOf("name" to "WakePanel", "url" to ""),
            "installed" to true,
            "description" to "WakePanel wall panel",
            "version" to version,
            "area" to null,
            "has_vad" to false,
            "active_wake_words" to listOfNotNull(wakeWord?.id),
            "max_active_wake_words" to if (wakeWord == null) 0 else 1,
            "supports_trigger" to false,
        ),
    )

    /** Audio format fields of audio-start and audio-chunk. */
    fun audioFormat(rate: Int, width: Int, channels: Int, timestampMs: Long): Map<String, Any?> =
        linkedMapOf("rate" to rate, "width" to width, "channels" to channels, "timestamp" to timestampMs)
}
