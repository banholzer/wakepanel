// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.esphome

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/**
 * A device for checks with the real client (tools/esphome-check): the API
 * server with two wake words that answers a conversation by itself. Started
 * with `./gradlew :esphome:runTestDevice [-Pport=6053] [-PkeyFile=…]`.
 * The key is kept in the file (default: a temporary one, so every start is a
 * new device).
 */
fun main(args: Array<String>) {
    val port = args.getOrNull(0)?.toInt() ?: ApiServer.DEFAULT_PORT
    val keyFile = File(args.getOrNull(1) ?: File.createTempFile("wakepanel-key", ".bin").apply { delete() }.path)
    val store = object : KeyStore {
        override fun load() = keyFile.takeIf { it.exists() }?.readBytes()

        override fun save(key: ByteArray?) {
            if (key == null) keyFile.delete() else keyFile.writeBytes(key)
        }
    }
    var active = listOf("hey_jarvis")
    lateinit var server: ApiServer
    server = ApiServer(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        port = port,
        identity = DeviceIdentity("wakepanel-test", "WakePanel test", "02deadbeef01", "WakePanel", "Test", "0.0.0"),
        keyStore = store,
        wakeWords = listOf(
            WakeWordOption("hey_jarvis", "Hey Jarvis", listOf("en")),
            WakeWordOption("okay_nabu", "Okay Nabu", listOf("en")),
        ),
        activeWakeWords = { active },
        listener = object : VoiceListener {
            override fun onVoiceClient(present: Boolean, wakeWordAudio: Boolean) {
                println("EVENT client present=$present wake_word_audio=$wakeWordAudio")
                if (present) {
                    // Talk right away: the wake word, 0.5 s of audio before it, 1 s after.
                    Thread {
                        Thread.sleep(300)
                        val before = if (wakeWordAudio) 16000 else 0
                        server.startConversation(WakeDetection("okay_nabu", "Okay Nabu", 0.99f, 0.97f, before), null)
                        repeat((before + 32000) / 2048) { server.sendAudio(ByteArray(2048)) }
                        server.endAudio()
                    }.start()
                }
            }

            override fun onPipelineStarted(error: Boolean) = println("EVENT started error=$error")

            override fun onEvent(event: VoiceEvent, data: Map<String, String>) {
                println("EVENT event $event ${data.toSortedMap()}")
                // The answer "played" (as the panel reports after its last sample).
                if (event == VoiceEvent.TTS_STREAM_END) server.announceFinished(true)
            }

            override fun onAudio(pcm: ByteArray) = println("EVENT audio ${pcm.size}")

            override fun onAnnounce(mediaUrl: String, text: String, preannounceUrl: String, startConversation: Boolean) {
                println("EVENT announce $mediaUrl text=$text start_conversation=$startConversation")
                server.announceFinished(true)
            }

            override fun onActiveWakeWords(ids: List<String>) {
                active = ids
                println("EVENT wake_words $ids")
            }

            override fun onKeyChanged(hasKey: Boolean) = println("EVENT key $hasKey")

            override fun log(message: String) = println("LOG $message")
        },
    )
    server.start()
    println("READY ${server.boundPort}")
    Thread.currentThread().join()
}
