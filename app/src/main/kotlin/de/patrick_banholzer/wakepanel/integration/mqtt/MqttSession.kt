// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.integration.mqtt

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

class MqttOptions(
    val host: String,
    val port: Int,
    val tls: Boolean,
    val username: String?,
    val password: String?,
    val clientId: String,
    val will: MqttMessage?,
    val keepAliveSec: Int = 30,
)

class MqttException(message: String) : IOException(message)

/**
 * One connection to a broker. [open] connects and waits for the broker's
 * answer; [run] then reads until the connection ends, and always ends by
 * throwing (or by being cancelled). A new connection is a new session.
 */
class MqttSession private constructor(
    private val socket: Socket,
    private val input: InputStream,
    private val output: OutputStream,
    private val keepAliveSec: Int,
) {
    private val writeLock = Mutex()
    private var packetId = 0

    @Volatile
    private var lastReceivedMs = System.currentTimeMillis()

    suspend fun publish(message: MqttMessage) = send(MqttCodec.publish(message))

    suspend fun subscribe(topics: List<String>) {
        packetId = packetId % 0xFFFF + 1
        send(MqttCodec.subscribe(packetId, topics))
    }

    /** Polite goodbye: the broker then does not send the last will. */
    suspend fun disconnect() {
        runCatching { send(MqttCodec.disconnect) }
        close()
    }

    fun close() {
        runCatching { socket.close() }
    }

    /** Reads messages until the connection fails; [onMessage] runs on the reading thread. */
    suspend fun run(onMessage: suspend (MqttMessage) -> Unit): Unit = coroutineScope {
        val reader = launch(Dispatchers.IO) {
            while (true) {
                val p = MqttCodec.read(input)
                lastReceivedMs = System.currentTimeMillis()
                if (p.type == MqttCodec.PUBLISH) {
                    val (message, ackId) = MqttCodec.parsePublish(p)
                    if (ackId != null) send(MqttCodec.puback(ackId))
                    onMessage(message)
                }
            }
        }
        val pinger = launch {
            while (true) {
                delay(keepAliveSec * 500L)
                if (System.currentTimeMillis() - lastReceivedMs > keepAliveSec * 1500L) {
                    throw MqttException("no answer from the broker")
                }
                send(MqttCodec.pingreq)
            }
        }
        try {
            reader.join()
        } finally {
            // A blocked read only ends when the socket closes.
            close()
            pinger.cancel()
        }
    }

    private suspend fun send(bytes: ByteArray) = writeLock.withLock {
        withContext(Dispatchers.IO) {
            output.write(bytes)
            output.flush()
        }
    }

    companion object {
        private const val TIMEOUT_MS = 10_000

        suspend fun open(o: MqttOptions): MqttSession = withContext(Dispatchers.IO) {
            val plain = Socket()
            try {
                plain.connect(InetSocketAddress(o.host, o.port), TIMEOUT_MS)
                plain.tcpNoDelay = true
                val socket = if (o.tls) secure(plain, o.host, o.port) else plain
                socket.soTimeout = TIMEOUT_MS
                val input = BufferedInputStream(socket.getInputStream())
                val output = socket.getOutputStream()
                output.write(MqttCodec.connect(o.clientId, o.keepAliveSec, o.username, o.password, o.will))
                output.flush()
                val answer = MqttCodec.read(input)
                if (answer.type != MqttCodec.CONNACK) throw MqttException("unexpected answer from the broker")
                val code = MqttCodec.connackCode(answer)
                if (code != 0) throw MqttException(MqttCodec.connackReason(code))
                socket.soTimeout = 0
                MqttSession(socket, input, output, o.keepAliveSec)
            } catch (e: Exception) {
                runCatching { plain.close() }
                throw e
            }
        }

        private fun secure(plain: Socket, host: String, port: Int): Socket {
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, host, port, true) as SSLSocket
            ssl.startHandshake()
            // SSLSocket checks the certificate chain but not the name in it.
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
                ssl.close()
                throw MqttException("certificate does not match $host")
            }
            return ssl
        }
    }
}
