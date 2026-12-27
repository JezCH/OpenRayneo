// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.os.Handler
import android.os.SystemClock
import android.util.Base64
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.URLDecoder
import java.security.SecureRandom

/**
 * Encounter transport adapter. Device tools remain exclusively on the loopback Agent API.
 *
 * A08: the listener carries conversations and original audio over plain HTTP, so it binds loopback
 * by default and only opens the plaintext LAN listener for a session the user explicitly allows.
 * A saved "enabled" value restores the loopback listener, never a LAN one.
 */
internal class RecordSyncServer(private val settings: AppSettings, private val repository: ConversationRepository,
    private val audio: MeetingAudioStore, private val main: Handler, private val changed: () -> Unit) {
    private val connections = RecordSyncConnections()
    private val lanGrant = RecordSyncLanGrant()
    @Volatile private var socket: ServerSocket? = null
    @Volatile private var exposure = RecordSyncExposure.LOOPBACK
    @Volatile private var lanExpiresAt: String? = null
    @Volatile private var token = ""
    @Volatile var state = AgentServerState(notice = "근거리 동기화가 꺼져 있음"); private set
    private val closeLanAt = Runnable { if (exposure == RecordSyncExposure.LAN) dropLan("LAN 노출 시간이 끝나 자동으로 닫힘") }

    fun tokenForUser() = token
    val lanExposed: Boolean get() = exposure == RecordSyncExposure.LAN && socket != null
    fun addresses(): List<String> = when {
        socket == null -> emptyList()
        exposure == RecordSyncExposure.LOOPBACK -> listOf("http://${RecordSyncExposurePolicy.LOOPBACK_HOST}:${state.port}")
        else -> NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .filter { !it.isLoopbackAddress && it is java.net.Inet4Address }.map { "http://${it.hostAddress}:${state.port}" }
    }

    /** Starts the listener. Only loopback is restored from settings; LAN needs [allowLan] in this session. */
    fun start(exposure: RecordSyncExposure = RecordSyncExposurePolicy.restoredExposure()) {
        if (socket != null) return
        require(exposure != RecordSyncExposure.LAN || lanGrant.active(now())) { "LAN 노출은 앱에서 직접 허용해야 합니다" }
        val config = settings.read()
        token = config.optString("recordSyncToken").ifBlank { newToken() }
        val server = try { open(exposure, config.optInt("recordSyncPort", 8767)) } catch (error: Exception) {
            token = ""
            state = AgentServerState(notice = "기록 동기화 포트 사용 불가", failure = EndpointFailure.BIND_FAILED)
            changed()
            throw error
        }
        try {
            settings.editStored { current ->
                check(current.optInt("recordSyncPort", 8767) == config.optInt("recordSyncPort", 8767) &&
                    current.optString("recordSyncToken") == config.optString("recordSyncToken")) {
                    "동기화 설정이 변경되었습니다 · 다시 연결하세요"
                }
                current.put("recordSyncToken", token).put("recordSyncEnabled", true)
            }
        } catch (error: Exception) {
            closeListener()
            token = ""
            lanGrant.revoke(); lanExpiresAt = null
            state = AgentServerState(notice = "기록 동기화 설정 저장 실패", failure = EndpointFailure.SETTINGS_FAILED)
            changed()
            throw error
        }
        if (exposure == RecordSyncExposure.LAN) armLease()
        publish(server.localPort, RecordSyncExposurePolicy.notice(exposure, server.localPort, lanExpiresAt))
    }

    /** Opens the plaintext LAN listener for this app session only. It ends with the lease or with the service. */
    fun allowLan() {
        check(socket != null) { "기록 동기화를 먼저 켜세요" }
        if (exposure == RecordSyncExposure.LAN) return
        val port = state.port
        closeListener()
        lanGrant.grant(now())
        // A08 후속: the credential the computer already holds (USB) is retired *before* the wildcard
        // listener can accept a connection, so it is never valid on the LAN even for a moment.
        val usbToken = token
        installCredential(newToken())
        try { open(RecordSyncExposure.LAN, port) } catch (error: Exception) {
            // The bind failed, so nothing was exposed on the LAN: keep the token the computer has.
            installCredential(usbToken)
            lanGrant.revoke()
            try { open(RecordSyncExposure.LOOPBACK, port) } catch (fallback: Exception) {
                state = AgentServerState(notice = "동기화가 닫힘: ${fallback.message}", failure = EndpointFailure.LOOPBACK_RESTORE_FAILED); changed(); return
            }
            publish(port, "LAN으로 열지 못했습니다: ${error.message} · USB·로컬 전용으로 유지", EndpointFailure.LAN_BIND_FAILED)
            return
        }
        armLease()
        publish(port, RecordSyncExposurePolicy.notice(RecordSyncExposure.LAN, port, lanExpiresAt) + " · 토큰이 새로 발급되어 컴퓨터에 다시 입력해야 함")
    }

    /** Closes the LAN listener, keeps syncing on USB/loopback, and retires the credential used during the window. */
    fun dropLan(reason: String = "LAN 노출을 껐습니다") {
        main.removeCallbacks(closeLanAt); lanGrant.revoke(); lanExpiresAt = null
        if (socket == null) { state = AgentServerState(notice = "근거리 동기화가 꺼져 있음"); changed(); return }
        if (exposure != RecordSyncExposure.LAN) return
        val port = state.port
        closeListener()
        // Same rule as opening: the credential used during the window is retired before the next
        // listener binds, so it is not accepted on loopback after the window ends either.
        rotateCredential()
        try { open(RecordSyncExposure.LOOPBACK, port) } catch (error: Exception) {
            state = AgentServerState(notice = "동기화가 닫힘: ${error.message}", failure = EndpointFailure.LOOPBACK_RESTORE_FAILED); changed(); return
        }
        publish(port, "$reason · USB·로컬 전용으로 돌아감 · 토큰이 새로 발급되어 컴퓨터에 다시 입력해야 함")
    }

    fun stop() {
        val wasLan = exposure == RecordSyncExposure.LAN
        main.removeCallbacks(closeLanAt); lanGrant.revoke(); lanExpiresAt = null
        closeSocket()
        exposure = RecordSyncExposure.LOOPBACK
        settings.editStored { current ->
            current.put("recordSyncEnabled", false)
            if (wasLan) current.put("recordSyncToken", newToken())
        }
        state = AgentServerState(notice = "근거리 동기화가 꺼져 있음"); changed()
    }

    /** Reissues the credential. An open LAN window keeps its original deadline; an expired one goes back to loopback. */
    fun rotate() {
        val previous = exposure
        val remaining = if (previous == RecordSyncExposure.LAN) lanGrant.remainingMs(now()) else 0L
        stop()
        settings.editStored { it.remove("recordSyncToken") }
        if (RecordSyncExposurePolicy.exposureAfterRotation(previous, remaining) == RecordSyncExposure.LAN) {
            lanGrant.grantRemaining(now(), remaining)
            start(RecordSyncExposure.LAN)
        } else start()
    }

    private fun open(exposure: RecordSyncExposure, port: Int): ServerSocket {
        // Capture the original elapsedRealtime deadline for this listener. A delayed main
        // Handler callback (including device sleep) must not extend network authorization.
        val deadline = if (exposure == RecordSyncExposure.LAN) {
            checkNotNull(lanGrant.expiresAt(now())).also { check(now() < it) }
        } else null
        val server = RecordSyncListener.open(RecordSyncExposurePolicy.bindHost(exposure), port)
        socket = server; this.exposure = exposure
        connections.start(server, ::handle, authorized = { deadline == null || now() < deadline }) { error ->
            main.post {
                if (socket === server) {
                    closeListener()
                    main.removeCallbacks(closeLanAt); lanGrant.revoke(); lanExpiresAt = null
                    state = AgentServerState(notice = "동기화 엔드포인트 중단: ${error.message}", failure = EndpointFailure.LISTENER_FAILED)
                    changed()
                }
            }
        }
        return server
    }

    private fun publish(port: Int, notice: String, failure: EndpointFailure? = null) {
        state = AgentServerState(true, port, notice, lanExposed = exposure == RecordSyncExposure.LAN, failure = failure); changed()
    }

    private fun armLease() {
        val remaining = lanGrant.remainingMs(now())
        lanExpiresAt = java.time.LocalTime.now().plusSeconds(remaining / 1000)
            .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
        main.removeCallbacks(closeLanAt); main.postDelayed(closeLanAt, remaining)
    }

    private fun rotateCredential() { installCredential(newToken()) }

    private fun installCredential(value: String) {
        settings.editStored { it.put("recordSyncToken", value) }
        token = value
    }

    private fun newToken() = Base64.encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) }, Base64.NO_WRAP or Base64.URL_SAFE)

    private fun now() = SystemClock.elapsedRealtime()

    private fun closeListener() { socket = null; connections.stop() }

    private fun closeSocket() { closeListener(); token = "" }

    fun close() { main.removeCallbacks(closeLanAt); lanGrant.revoke(); closeListener(); connections.close() }

    private fun handle(lease: RecordSyncConnections.Lease) {
        val client = lease.socket
        val owner = socket
        var operation: String? = null
        var responseStarted = false
        // Only current, authorized work may update its own outcome. Normal
        // authentication denials, retired listeners and missing audio are not server faults.
        fun noteTransfer(exchange: Boolean, failed: Boolean) {
            if (!lease.listenerCurrent()) return
            main.post {
                if (owner == null || socket !== owner || !lease.listenerCurrent()) return@post
                val next = if (exchange) state.copy(exchangeFailed = failed) else state.copy(audioTransferFailed = failed)
                if (next != state) { state = next; changed() }
            }
        }
        // A listener switch closes clients the previous listener accepted, so a handler can start on
        // an already closed socket; that is a replaced request, not a listener failure.
        val output = try { client.soTimeout = 10_000; lease.output() } catch (error: Exception) { runCatching { client.close() }; return }
        fun json(code: Int, data: JSONObject) {
            val bytes = data.toString().toByteArray()
            responseStarted = true
            output.write("HTTP/1.1 $code Result\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
            output.write(bytes); output.flush()
        }
        try {
            val input = BufferedInputStream(client.getInputStream())
            fun line(): String {
                val bytes = java.io.ByteArrayOutputStream()
                while (true) { val value = input.read(); require(value >= 0); if (value == 10) break; bytes.write(value); require(bytes.size() <= 8192) }
                return bytes.toString("US-ASCII").trimEnd('\r')
            }
            val request = line().split(' '); require(request.size == 3)
            val headers = mutableMapOf<String, String>(); var total = 0
            while (true) { val row = line(); if (row.isEmpty()) break; total += row.length; require(total <= 16384)
                headers[row.substringBefore(':').lowercase()] = row.substringAfter(':').trim() }
            if (token.isEmpty() || headers["authorization"] != "Bearer $token") { json(401, JSONObject().put("error", "동기화 토큰이 유효하지 않음")); return }
            if (headers.containsKey("origin")) { json(403, JSONObject().put("error", "웹 페이지의 교차 출처 호출은 허용하지 않음")); return }
            val path = request[1].substringBefore('?')
            if (request[0] == "POST" && path == "/v1/sync/exchange") {
                require(!headers.containsKey("transfer-encoding"))
                val length = headers["content-length"]?.toInt() ?: 0; require(length in 1..2097152)
                val bytes = input.readNBytes(length); require(bytes.size == length)
                lease.requestRead()
                val body = JSONObject(bytes.toString(Charsets.UTF_8)); require(body.getInt("protocolVersion") == 1)
                val incoming = body.optJSONArray("derived")?.let { a -> List(a.length()) { RecordDerived.parse(a.getJSONObject(it)) } } ?: emptyList()
                check(lease.isCurrent()) { "동기화 연결이 변경됨" }
                operation = "exchange"
                // Recheck after waiting for the repository monitor, immediately before mutation.
                val result = synchronized(repository) {
                    check(lease.isCurrent()) { "동기화 연결이 변경됨" }
                    repository.exchange(body.optLong("cursor"), body.optInt("limit", 100), incoming)
                }
                json(200, result)
                noteTransfer(exchange = true, failed = false)
                // Capture the current listener before the worker closes the completed socket.
                val completedOn = socket
                if (lease.isCurrent()) main.post {
                    if (socket === completedOn && completedOn != null) {
                        state = state.copy(notice = "마지막 동기화 ${java.time.LocalTime.now().withNano(0)} · 원본 기록은 휴대폰에 저장됨"); changed()
                    }
                }
            } else if (request[0] == "GET" && path == "/v1/sync/audio") {
                lease.requestRead()
                val args = request[1].substringAfter('?', "").split('&').associate { row -> row.substringBefore('=') to URLDecoder.decode(row.substringAfter('=', ""), "UTF-8") }
                val record = repository.records.firstOrNull { it.id == args["recordId"] }
                if (record == null) { json(404, JSONObject().put("error", "사용 가능한 오디오 없음")); return }
                if (record.audioPending) { json(409, JSONObject().put("error", "오디오 기록 중")); return }
                if (record.transcriptOnly || record.audioSamples == 0L) { json(404, JSONObject().put("error", "사용 가능한 오디오 없음")); return }
                // The declared length comes from the record, but the body comes from the stored file.
                // Refuse before the response starts when the two cannot match, so a client never gets a
                // 200 whose body is shorter or longer than the length it was promised.
                val storedId = record.audioId ?: record.id
                val storedChannels = runCatching { audio.channelCount(storedId) }.getOrNull()
                if (storedChannels == null || storedChannels != record.audioChannels ||
                    record.audioSamples !in 0..((Int.MAX_VALUE - 45L) / (2L * storedChannels))) {
                    json(404, JSONObject().put("error", "사용 가능한 오디오 없음")); return
                }
                operation = "audio"
                responseStarted = true
                output.write("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nContent-Length: ${44 + record.audioSamples * 2 * record.audioChannels}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
                audio.exportWav(storedId, record.audioSamples, output); output.flush()
                noteTransfer(exchange = false, failed = false)
            } else json(404, JSONObject().put("error", "해당 동기화 엔드포인트가 없음"))
        } catch (error: Exception) {
            operation?.let { noteTransfer(exchange = it == "exchange", failed = true) }
            // A failed write may have sent part of the response. Let the
            // connection close instead of writing JSON into an existing body.
            if (!responseStarted && !client.isClosed) runCatching { json(400, JSONObject().put("error", error.message ?: "동기화가 완료되지 않음")) }
        }
    }
}
