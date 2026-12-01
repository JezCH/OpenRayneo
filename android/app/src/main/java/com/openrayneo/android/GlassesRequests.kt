// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One device-operation queue for both UI and Agent calls; wire callbacks remain on the main thread. */
internal class GlassesRequests(private val main: Handler, private val write: (ByteArray, (Result<Unit>) -> Unit) -> Unit,
    private val writeBle: (ByteArray, (Result<Unit>) -> Unit) -> Unit = write) {
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var generation = 0
    private var operationGeneration = 0
    private var schedulingAllowed: () -> Boolean = { true }
    private var operationAllowed: () -> Boolean = { true }
    fun permission(): () -> Boolean = schedulingAllowed
    fun <T> withPermission(allowed: () -> Boolean, action: () -> T): T {
        val old = schedulingAllowed; schedulingAllowed = allowed
        return try { action() } finally { schedulingAllowed = old }
    }
    private var sequence = 0x6200
    private var diagnosticSequence = 0L
    var diagnostic: (String) -> Unit = {}
    private data class Pending(val protocol: Int, val type: Int, val route: String, val id: Long, val generation: Int,
        val matches: (Int, JSONObject) -> Boolean, val latch: CountDownLatch, val weatherCommand: String?,
        var result: JSONObject? = null, var error: Throwable? = null)
    private fun trace(op: Pending, event: String, detail: String = "") {
        runCatching { diagnostic("op=${op.id} requestGeneration=${op.generation} protocol=${op.protocol} type=${op.type} txRoute=${op.route} event=$event " + (op.weatherCommand?.let { "weatherCmd=$it " } ?: "") + detail) }
    }
    private var pending: Pending? = null
    var observe: (Int, Int, JSONObject) -> Unit = { _, _, _ -> }
    fun <T> perform(work: () -> T, completion: (Result<T>) -> Unit) {
        val token = generation; val allowed = schedulingAllowed
        worker.execute {
            operationGeneration = token; operationAllowed = allowed
            val result = runCatching { check(token == generation && allowed()) { "기기 작업이 취소됨" }; work() }
            main.post { completion(result) }
        }
    }
    fun request(protocol: Int, type: Int, body: JSONObject?, wait: Boolean = true, overBle: Boolean = false,
                matches: (Int, JSONObject) -> Boolean = { reply, _ -> reply == type }): JSONObject? {
        check(Looper.myLooper() != Looper.getMainLooper()) { "기기 요청이 UI를 막아서는 안 됨" }
        val token = operationGeneration; val allowed = operationAllowed
        val weatherCommand = if (protocol == 15 && type == 18) body?.optString("cmd")?.takeIf {
            it in setOf("dashboard_config", "current_weather_update", "weather_update")
        } else null
        val operation = Pending(protocol, type, if (overBle) "BLE" else "SPP", ++diagnosticSequence, token, matches, CountDownLatch(1), weatherCommand)
        main.post {
            if (token != generation || !allowed()) { trace(operation, "cancel-before-send"); operation.error = IllegalStateException("기기 연결이 전환되어 이전 작업이 취소됨"); operation.latch.countDown(); return@post }
            trace(operation, "send", "wait=$wait")
            if (wait) pending = operation
            val sender = if (overBle) writeBle else write
            try { sender(ProtocolCodec.display(protocol, sequence++ and 65535, type, body?.toString().orEmpty(),
                if (protocol == 0x0e || protocol == 0x09) byteArrayOf() else null)) { result ->
                trace(operation, "write-result", "success=${result.isSuccess}")
                if (result.isFailure) { operation.error = result.exceptionOrNull(); operation.latch.countDown() }
                else if (!wait) operation.latch.countDown()
            } } catch (error: Exception) { trace(operation, "write-exception", "error=${error.javaClass.simpleName}"); operation.error = error; operation.latch.countDown() }
        }
        val replied = operation.latch.await(6, TimeUnit.SECONDS)
        main.post {
            if (!replied) trace(operation, "timeout")
            if (pending === operation) pending = null
        }
        operation.error?.let { throw it }
        if (!replied) throw IllegalStateException("기기가 제때 응답하지 않았습니다. 변경 결과는 재조회 확인 대기")
        return operation.result
    }
    fun sendRaw(frame: ByteArray) {
        check(Looper.myLooper() != Looper.getMainLooper())
        val token = operationGeneration; val allowed = operationAllowed
        val latch = CountDownLatch(1); var error: Throwable? = null
        main.post {
            if (token != generation || !allowed()) { error = IllegalStateException("연결이 전환되어 전송 취소됨"); latch.countDown(); return@post }
            try { write(frame) { result -> error = result.exceptionOrNull(); latch.countDown() } }
            catch (failure: Exception) { error = failure; latch.countDown() }
        }
        check(latch.await(6, TimeUnit.SECONDS)) { "데이터 전송 시간 초과" }
        error?.let { throw it }
    }
    fun receive(frame: ProtocolCodec.Frame, source: String = "unknown") {
        if (frame.protocol !in setOf(0x0f, 0x16, 0x14, 0x0e, 0x09)) return
        val message = ProtocolCodec.message(frame.payload)
        val body = message.json?.let(::JSONObject) ?: return
        // Observe exact weather commands without assuming the direction/type of requests.
        // Do not log location, coordinates, city IDs or raw payload.
        if (frame.protocol == 0x0f && body.optString("cmd") in setOf(
                "dashboard_config", "current_weather_update", "weather_update", "current_weather_request", "weather_request")) {
            val value = body.optJSONObject("payload")?.opt("value") as? Number
            runCatching { diagnostic("weather-rx route=$source type=${message.type} cmd=${body.optString("cmd")} value=${value ?: "missing"}") }
        }
        observe(frame.protocol, message.type, body)
        val current = pending ?: return
        if (current.protocol == frame.protocol) {
            if (current.matches(message.type, body)) {
                trace(current, "reply-match", "rxRoute=$source replyType=${message.type} correlation=existing-matcher-only")
                current.result = body; pending = null; current.latch.countDown()
            } else trace(current, "reply-mismatch", "rxRoute=$source replyType=${message.type}")
        }
    }
    fun disconnected() { generation++; pending?.let { trace(it, "link-cancel"); it.error = IllegalStateException("안경 연결이 끊김"); it.latch.countDown() }; pending = null }
    fun close() { disconnected(); worker.shutdownNow() }
}
