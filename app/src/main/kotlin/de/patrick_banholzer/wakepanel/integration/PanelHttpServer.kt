// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.integration

import android.util.Log
import de.patrick_banholzer.wakepanel.sensing.CameraTap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64

/** The start of an HTTP request: method, path, and headers with lower-case names. */
class HttpHead(val method: String, val path: String, val headers: Map<String, String>) {
    companion object {
        private const val MAX_HEAD = 8 * 1024

        /** Reads up to the blank line; null for something that is not HTTP. */
        fun read(input: InputStream): HttpHead? {
            val lines = mutableListOf<String>()
            val line = StringBuilder()
            var total = 0
            while (true) {
                val b = input.read()
                if (b < 0) return null
                if (++total > MAX_HEAD) return null
                if (b == '\n'.code) {
                    val l = line.toString().trimEnd('\r')
                    line.clear()
                    if (l.isEmpty()) break
                    lines += l
                } else {
                    line.append(b.toChar())
                }
            }
            return parse(lines)
        }

        fun parse(lines: List<String>): HttpHead? {
            val parts = lines.firstOrNull()?.split(' ') ?: return null
            if (parts.size != 3 || !parts[2].startsWith("HTTP/")) return null
            val headers = lines.drop(1).mapNotNull { l ->
                val i = l.indexOf(':')
                if (i <= 0) null else l.substring(0, i).trim().lowercase() to l.substring(i + 1).trim()
            }.toMap()
            return HttpHead(parts[0], parts[1].substringBefore('?'), headers)
        }
    }
}

object BasicAuth {
    /** Whether an Authorization header carries exactly [user] and [password]. */
    fun matches(header: String?, user: String, password: String): Boolean {
        if (header == null || !header.startsWith("Basic ", ignoreCase = true)) return false
        val given = runCatching { Base64.getDecoder().decode(header.substring(6).trim()) }.getOrNull() ?: return false
        // Constant time: no hint from timing how much of the password was right.
        return MessageDigest.isEqual(given, "$user:$password".toByteArray(Charsets.UTF_8))
    }
}

/**
 * Camera pictures over HTTP on the local network: `/snapshot.jpg` and
 * `/stream.mjpeg` (multipart MJPEG), both behind basic auth. For Home
 * Assistant's MJPEG camera. A few connections at a time; a wrong password
 * costs half a second.
 */
class PanelHttpServer(
    private val port: Int,
    private val user: String,
    private val password: () -> String?,
    private val scope: CoroutineScope,
    private val onEvent: (String) -> Unit,
) {
    private var server: ServerSocket? = null
    private var job: Job? = null
    private val slots = Semaphore(MAX_CLIENTS)

    fun start() {
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(port))
        }
        server = socket
        job = scope.launch(Dispatchers.IO) {
            while (true) {
                val client = try {
                    socket.accept()
                } catch (e: IOException) {
                    break // closed by stop()
                }
                if (!slots.tryAcquire()) {
                    runCatching { client.use { respond(it.getOutputStream(), 503, "Busy") } }
                    continue
                }
                launch {
                    try {
                        client.use { serve(it) }
                    } catch (e: IOException) {
                        // The viewer went away.
                    } finally {
                        slots.release()
                    }
                }
            }
        }
        Log.i(TAG, "listening on $port")
    }

    fun stop() {
        runCatching { server?.close() }
        job?.cancel()
        server = null
    }

    private suspend fun serve(client: Socket) {
        client.soTimeout = READ_TIMEOUT_MS
        val input = BufferedInputStream(client.getInputStream())
        val out = client.getOutputStream()
        val head = HttpHead.read(input) ?: return
        val pw = password()
        if (pw == null || !BasicAuth.matches(head.headers["authorization"], user, pw)) {
            delay(WRONG_PASSWORD_DELAY_MS)
            respond(out, 401, "Login required", "WWW-Authenticate: Basic realm=\"WakePanel\"\r\n")
            return
        }
        if (head.method != "GET" && head.method != "HEAD") return respond(out, 405, "GET only")
        when (head.path) {
            "/snapshot.jpg" -> {
                val jpeg = CameraTap.snapshot() ?: return respond(out, 503, "No camera picture")
                out.write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpeg.bytes.size}\r\n" +
                        "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray(),
                )
                if (head.method == "GET") out.write(jpeg.bytes)
                out.flush()
            }
            "/stream.mjpeg" -> stream(out, client.inetAddress.hostAddress ?: "?")
            "/" -> respond(out, 200, "WakePanel camera: /stream.mjpeg, /snapshot.jpg")
            else -> respond(out, 404, "Not found")
        }
    }

    private suspend fun stream(out: OutputStream, from: String) {
        if (!CameraTap.cameraRunning) return respond(out, 503, "Camera off")
        out.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=$BOUNDARY\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray(),
        )
        out.flush()
        CameraTap.addViewer()
        onEvent("stream: viewer $from")
        try {
            CameraTap.latest.filterNotNull().distinctUntilChangedBy { it.elapsedMs }.collect { jpeg ->
                out.write("--$BOUNDARY\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpeg.bytes.size}\r\n\r\n".toByteArray())
                out.write(jpeg.bytes)
                out.write("\r\n".toByteArray())
                out.flush()
            }
        } finally {
            CameraTap.removeViewer()
            onEvent("stream: viewer $from left")
        }
    }

    private fun respond(out: OutputStream, code: Int, text: String, extraHeaders: String = "") {
        val reason = when (code) {
            200 -> "OK"
            401 -> "Unauthorized"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            else -> "Service Unavailable"
        }
        val body = "$text\n".toByteArray()
        out.write(
            ("HTTP/1.1 $code $reason\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\n" +
                extraHeaders + "Connection: close\r\n\r\n").toByteArray(),
        )
        out.write(body)
        out.flush()
    }

    companion object {
        private const val TAG = "WakePanel/Http"
        private const val MAX_CLIENTS = 4
        private const val READ_TIMEOUT_MS = 10_000
        private const val WRONG_PASSWORD_DELAY_MS = 500L
        private const val BOUNDARY = "wakepanelframe"
    }
}
