// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.voice

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteOrder

/**
 * Announcements arrive as a URL (Home Assistant's text-to-speech or a media
 * file: MP3, FLAC, WAV, …). The panel downloads it and decodes it to 16-bit
 * PCM itself, so it plays through [PcmPlayer] like the answers (radio voice
 * included).
 */
object MediaDecoder {
    private const val MAX_BYTES = 32 * 1024 * 1024
    private const val TIMEOUT_US = 10_000L

    /** Blocking. Calls [begin] once with the format, then [write] with the samples. */
    fun decode(url: String, begin: (rate: Int, channels: Int) -> Unit, write: (ByteArray) -> Unit) {
        val bytes = download(url)
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(BytesSource(bytes))
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException("no audio in $url")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                readRaw(extractor, format, begin, write)
            } else {
                runCodec(extractor, format, mime, begin, write)
            }
        } finally {
            extractor.release()
        }
    }

    private fun download(url: String): ByteArray {
        val u = URL(url)
        if (u.protocol != "http" && u.protocol != "https") throw IOException("unsupported URL $url")
        val c = u.openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 30_000
        try {
            if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode} for $url")
            val out = ByteArrayOutputStream()
            c.inputStream.use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BYTES) throw IOException("media too large")
                }
            }
            return out.toByteArray()
        } finally {
            c.disconnect()
        }
    }

    /** WAV: already PCM. */
    private fun readRaw(extractor: MediaExtractor, format: MediaFormat, begin: (Int, Int) -> Unit, write: (ByteArray) -> Unit) {
        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
        begin(format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
        val buf = java.nio.ByteBuffer.allocate(64 * 1024)
        while (true) {
            buf.clear()
            val n = extractor.readSampleData(buf, 0)
            if (n < 0) break
            val chunk = ByteArray(n).also { buf.get(it, 0, n) }
            write(toPcm16(chunk, encoding))
            extractor.advance()
        }
    }

    private fun runCodec(extractor: MediaExtractor, format: MediaFormat, mime: String, begin: (Int, Int) -> Unit, write: (ByteArray) -> Unit) {
        val codec = MediaCodec.createDecoderByType(mime)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var started = false
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            while (true) {
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (i >= 0) {
                        val n = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) encoding = f.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        if (!started) {
                            begin(f.getInteger(MediaFormat.KEY_SAMPLE_RATE), f.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                            started = true
                        }
                    }
                    o >= 0 -> {
                        if (!started) {
                            begin(format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                            started = true
                        }
                        if (info.size > 0) {
                            val out = codec.getOutputBuffer(o)!!
                            out.position(info.offset)
                            out.limit(info.offset + info.size)
                            val chunk = ByteArray(info.size).also { out.get(it) }
                            write(toPcm16(chunk, encoding))
                        }
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
            codec.stop()
        } finally {
            codec.release()
        }
    }

    /** 16-bit little-endian PCM from what a decoder gives (16-bit, float or 8-bit). */
    internal fun toPcm16(chunk: ByteArray, encoding: Int): ByteArray = when (encoding) {
        AudioFormat.ENCODING_PCM_FLOAT -> {
            val fb = java.nio.ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val out = ByteArray(fb.remaining() * 2)
            var i = 0
            while (fb.hasRemaining()) {
                val v = (fb.get().coerceIn(-1f, 1f) * 32767f).toInt()
                out[i++] = v.toByte()
                out[i++] = (v shr 8).toByte()
            }
            out
        }
        AudioFormat.ENCODING_PCM_8BIT -> {
            val out = ByteArray(chunk.size * 2)
            for (j in chunk.indices) {
                val v = ((chunk[j].toInt() and 0xFF) - 128) shl 8
                out[2 * j] = v.toByte()
                out[2 * j + 1] = (v shr 8).toByte()
            }
            out
        }
        else -> chunk
    }

    private class BytesSource(private val data: ByteArray) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= data.size) return -1
            val n = minOf(size.toLong(), data.size - position).toInt()
            System.arraycopy(data, position.toInt(), buffer, offset, n)
            return n
        }

        override fun getSize(): Long = data.size.toLong()

        override fun close() = Unit
    }
}
