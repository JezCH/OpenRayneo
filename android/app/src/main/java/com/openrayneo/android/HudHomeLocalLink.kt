// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom

/** Explicit, temporary, read-only developer link. No LAN, commands, general API,
 * cross-app preferences, logs or persistent credentials. */
internal class HudHomeLocalLink(port: Int = PORT, private val snapshot: () -> String?) : Closeable {
    companion object { const val PORT = 28766; private const val MAX_HEADER = 2048 }
    val token = ByteArray(16).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private val server = ServerSocket(port, 2, InetAddress.getByName("127.0.0.1"))
    val boundPort: Int get() = server.localPort
    @Volatile private var closed = false
    @Volatile private var client: Socket? = null
    private val worker = Thread({
        while (!closed) {
            val accepted = runCatching { server.accept() }.getOrNull() ?: break
            client = accepted
            try { accepted.use { if (!closed) handle(it) } } catch (_: Exception) {
                // No data or token in diagnostics.
            } finally { client = null }
        }
    }, "edith-hud-home-local").apply { isDaemon = true; start() }
    private fun handle(socket: Socket) {
        socket.soTimeout = 800
        val input = socket.getInputStream()
        val raw = StringBuilder()
        val deadline = System.nanoTime() + 1_200_000_000L
        while (raw.length < MAX_HEADER && System.nanoTime() < deadline && !raw.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0 || b > 127) return
            raw.append(b.toChar())
        }
        if (!raw.endsWith("\r\n\r\n") || closed) return
        val lines = raw.toString().split("\r\n")
        if (lines.firstOrNull() != "GET /v1/hud/home HTTP/1.1") { reply(socket, 404, "{}"); return }
        val auth = lines.filter { it.startsWith("Authorization:", ignoreCase = true) }
        val expected = "Bearer $token".toByteArray(StandardCharsets.US_ASCII)
        val supplied = auth.singleOrNull()?.substringAfter(':')?.trim()?.toByteArray(StandardCharsets.US_ASCII)
        if (supplied == null || !MessageDigest.isEqual(expected, supplied)) { reply(socket, 401, "{}"); return }
        val body = snapshot()
        if (closed) return
        if (body == null || body.length > 4096) reply(socket, 503, "{}")
        else reply(socket, 200, body)
    }
    private fun reply(socket: Socket, status: Int, body: String) {
        // ASCII-only JSON so the SDK need not depend on a platform TextDecoder.
        val ascii = buildString {
            body.forEach { ch -> if (ch.code > 127) append("\\u").append(ch.code.toString(16).padStart(4,'0')) else append(ch) }
        }.toByteArray(StandardCharsets.US_ASCII)
        if (ascii.size > 8192 || closed) return
        val output = socket.getOutputStream()
        output.write(("HTTP/1.1 $status Response\r\nContent-Type: application/json\r\nContent-Length: ${ascii.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray(StandardCharsets.US_ASCII))
        output.write(ascii); output.flush()
    }
    override fun close() {
        closed = true
        runCatching { server.close() }
        runCatching { client?.close() }
        worker.interrupt()
    }
}
