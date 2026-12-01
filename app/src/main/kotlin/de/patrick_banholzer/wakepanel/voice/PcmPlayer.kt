// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Plays raw PCM as it arrives (answers, announcements). Runs on its own
 * worker, so the connection keeps reading (and answering pings) while a long
 * answer plays. [end] calls back once the last sample has been played.
 */
class PcmPlayer(scope: CoroutineScope) {
    private sealed interface Cmd {
        data class Begin(val rate: Int, val width: Int, val channels: Int) : Cmd
        class Data(val bytes: ByteArray) : Cmd
        class End(val onDone: () -> Unit) : Cmd
        data object Abort : Cmd
    }

    private val queue = Channel<Cmd>(Channel.UNLIMITED)

    /** Set by [abort]: stop now, without waiting in the queue behind the rest of the answer. */
    @Volatile
    private var aborted = false

    /** The radio voice ([RadioVoice]) for what starts playing next. */
    @Volatile
    var radioVoice = false

    init {
        scope.launch(Dispatchers.IO) {
            var track: AudioTrack? = null
            var frames = 0L
            var rate = 22050
            var frameBytes = 2
            var effect: RadioVoice? = null
            fun release() {
                track?.let { runCatching { it.stop() }; it.release() }
                track = null
            }
            try {
                for (cmd in queue) {
                    when (cmd) {
                        is Cmd.Begin -> {
                            aborted = false
                            release()
                            rate = cmd.rate
                            frameBytes = cmd.width * cmd.channels
                            frames = 0
                            effect = if (radioVoice && cmd.width == 2) RadioVoice(cmd.rate, cmd.channels) else null
                            track = newTrack(cmd.rate, cmd.width, cmd.channels).also { it.play() }
                        }
                        is Cmd.Data -> if (aborted) release() else track?.let {
                            val bytes = effect?.process(cmd.bytes) ?: cmd.bytes
                            it.write(bytes, 0, bytes.size)
                            frames += bytes.size / frameBytes
                        }
                        is Cmd.End -> {
                            track?.let { t ->
                                // Wait until everything written has been heard.
                                val deadline = SystemClock.elapsedRealtime() + frames * 1000 / rate + 1500
                                while (!aborted && t.playbackHeadPosition < frames && SystemClock.elapsedRealtime() < deadline) delay(40)
                            }
                            release()
                            cmd.onDone()
                        }
                        Cmd.Abort -> release()
                    }
                }
            } finally {
                release()
            }
        }
    }

    fun begin(rate: Int, width: Int, channels: Int) {
        queue.trySend(Cmd.Begin(rate, width, channels))
    }

    fun write(bytes: ByteArray) {
        queue.trySend(Cmd.Data(bytes))
    }

    fun end(onDone: () -> Unit) {
        queue.trySend(Cmd.End(onDone))
    }

    fun abort() {
        aborted = true
        queue.trySend(Cmd.Abort)
    }

    private fun newTrack(rate: Int, width: Int, channels: Int): AudioTrack {
        val channelMask = if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val encoding = if (width == 1) AudioFormat.ENCODING_PCM_8BIT else AudioFormat.ENCODING_PCM_16BIT
        val min = AudioTrack.getMinBufferSize(rate, channelMask, encoding)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    // Media volume: the panel's volume entity in Home Assistant sets it.
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(channelMask).setEncoding(encoding).build())
            .setBufferSizeInBytes(maxOf(min, rate * width * channels / 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }
}
