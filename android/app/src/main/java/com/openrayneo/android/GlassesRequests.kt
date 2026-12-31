// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import org.json.JSONArray
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal fun a05LauncherCorrelationCommand(protocol: Int, type: Int, body: JSONObject?): String? =
    if (protocol == 15)
        (body?.opt("cmd") as? String)?.takeIf { cmd ->
            cmd.isNotBlank() && (type == 18 || type == 5 && cmd in setOf(
                "display_config", "auto_lock_time", "wakeup_config", "head_gestures",
                "crown_config", "language_change", "privacy_config", "system_unints_config"))
        } else null

// JSON object key order is not business data. Keep full nested values,
// array order, nulls and primitive types; only normalize object ordering.
internal fun a05CanonicalReplyValue(value: Any?): String = when (value) {
    null, JSONObject.NULL -> "null"
    is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") {
        JSONObject.quote(it) + ":" + a05CanonicalReplyValue(value.get(it))
    }
    is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") {
        a05CanonicalReplyValue(value.get(it))
    }
    is String -> JSONObject.quote(value)
    is Number -> JSONObject.numberToString(value)
    is Boolean -> value.toString()
    else -> error("지원하지 않는 JSON 응답 값")
}

/** Snapshot types that may open an admission gate or settle device status.
 * Keep A05 attribution separate from ordinary unsolicited events. */
internal enum class A05ReadbackKind(val key: RequestCorrelation.Key) {
    SETTINGS(RequestCorrelation.Key(0x0f, 4)),
    RECORDER(RequestCorrelation.Key(0x0e, 5)),
    STATUS(RequestCorrelation.Key(0x0f, 1));

    private fun action(uncertain: Boolean): A05ReadbackAction = when {
        !uncertain -> A05ReadbackAction.OBSERVE
        this == SETTINGS -> A05ReadbackAction.INVALIDATE_MIC
        this == RECORDER -> A05ReadbackAction.INVALIDATE_RECORDER
        // A late initial BLE probe must not settle current status or overwrite
        // a newer battery/brightness snapshot. Preserve existing verified values.
        else -> A05ReadbackAction.IGNORE_STATUS
    }
    fun unmatched(priorDebt: Boolean): A05ReadbackAction = action(priorDebt)
    fun outsideWindow(priorDebt: Boolean, dispatchedKey: RequestCorrelation.Key?): A05ReadbackAction =
        action(priorDebt || key == dispatchedKey)
    fun matched(decision: RequestCorrelation.Decision): A05ReadbackAction = action(
        decision == RequestCorrelation.Decision.HELD || decision == RequestCorrelation.Decision.CONFLICTED)
}

internal enum class A05ReadbackAction { OBSERVE, INVALIDATE_MIC, INVALIDATE_RECORDER, IGNORE_STATUS }

internal fun a05ReadbackKind(protocol: Int, type: Int, body: JSONObject): A05ReadbackKind? = when {
    protocol == 0x0f && type == 1 && body.optJSONObject("generalStatus") != null -> A05ReadbackKind.STATUS
    protocol == 0x0f && type == 4 && body.optJSONObject("generalSettings") != null -> A05ReadbackKind.SETTINGS
    protocol == 0x0e && NativeRecorderState.fromReport(type, body.opt("action"), body.opt("state")).confirmed ->
        A05ReadbackKind.RECORDER
    else -> null
}

internal fun a05DeliverReadback(action: A05ReadbackAction?,
                               observe: () -> Unit, invalidateMic: () -> Unit,
                               invalidateRecorderControl: () -> Unit, invalidateRecorderState: () -> Unit) {
    when (action) {
        A05ReadbackAction.OBSERVE -> observe()
        A05ReadbackAction.INVALIDATE_MIC -> invalidateMic()
        A05ReadbackAction.INVALIDATE_RECORDER -> {
            // Invalidate the native control snapshot before notifying the
            // admission/readiness owner. Do not synthesize a recorder event.
            invalidateRecorderControl()
            invalidateRecorderState()
        }
        A05ReadbackAction.IGNORE_STATUS, null -> Unit
    }
}

/** A complete BLE control frame can be explicitly rejected as BUSY before
 * submission. Keep the ordinary callable admission contract, but allow the
 * transport to retract only that attempt's bookkeeping on this exact outcome. */
internal class BleTransportClaim(private val claim: () -> Boolean,
                                 val onBusyNotSubmitted: () -> Unit) : () -> Boolean {
    override fun invoke(): Boolean = claim()
}

/** One device-operation queue for both UI and Agent calls; wire callbacks remain on the main thread. */
internal class GlassesRequests(private val main: Handler,
    private val write: (ByteArray, () -> Boolean, (Result<Unit>) -> Unit) -> Unit,
    private val writeBle: (ByteArray, () -> Boolean, (Result<Unit>) -> Unit) -> Unit = write) {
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
    // A05: replies carry no request id, so an attempt that timed out after its frame was
    // dispatched may still answer while the next attempt waits. Held on the main thread.
    private val correlation = RequestCorrelation()
    var diagnostic: (String) -> Unit = {}
    // The worker's wait and main-thread send share one monotonic deadline.
    private class RequestWindow(val generation: Int, val allowed: () -> Boolean) {
        private val deadline = SystemClock.elapsedRealtime() + 6_000L
        @Volatile private var closed = false
        @Volatile var dispatched = false; private set
        // A terminal transport failure belongs to this exact still-open attempt
        // even if its permission was revoked. It can end the wait, never admit
        // a successful write or a reply after revocation.
        fun acceptsFailure(currentGeneration: Int): Boolean = !closed && generation == currentGeneration
        fun valid(currentGeneration: Int): Boolean =
            acceptsFailure(currentGeneration) && SystemClock.elapsedRealtime() < deadline && allowed()
        // Claim the actual transport submission, not just the main-thread enqueue.
        // If the claim wins the race with timeout, a physical write may already
        // be in flight: never promise that it was cancelled or replay it.
        @Synchronized fun claimTransport(currentGeneration: Int): Boolean {
            if (!valid(currentGeneration)) return false
            dispatched = true
            return true
        }
        // Called only on the main-thread BLE submission boundary for a
        // single complete frame when Android explicitly says NOT submitted.
        // Even if the worker has closed its wait, main-thread retirement has
        // not yet run; clear this rejected attempt before computing debt.
        @Synchronized fun busyNotSubmitted() { dispatched = false }
        @Synchronized fun closeAndWasDispatched(): Boolean {
            closed = true
            return dispatched
        }
        fun await(latch: CountDownLatch): Boolean = try {
            latch.await((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        } finally {
            closeAndWasDispatched()
        }
    }
    private data class Pending(val protocol: Int, val type: Int, val route: String, val id: Long, val generation: Int,
        val matches: (Int, JSONObject) -> Boolean, val latch: CountDownLatch, val window: RequestWindow, val weatherCommand: String?,
        val correlationKey: RequestCorrelation.Key,
        var result: JSONObject? = null, var error: Throwable? = null, var sawReply: Boolean = false)
    private fun trace(op: Pending, event: String, detail: String = "") {
        runCatching { diagnostic("op=${op.id} requestGeneration=${op.generation} protocol=${op.protocol} type=${op.type} txRoute=${op.route} event=$event " + (op.weatherCommand?.let { "weatherCmd=$it " } ?: "") + detail) }
    }
    private var pending: Pending? = null
    // Send-only operations also wait on the same serial worker. Keep their
    // cancellation separate from reply attribution/debt (main-thread owned).
    private data class PendingWrite(val window: RequestWindow, val latch: CountDownLatch,
        val reject: (Throwable) -> Unit)
    private var pendingWrite: PendingWrite? = null
    private fun trackWrite(window: RequestWindow, latch: CountDownLatch, reject: (Throwable) -> Unit) {
        check(pending == null && pendingWrite == null) { "이전 기기 요청이 아직 진행 중입니다" }
        pendingWrite = PendingWrite(window, latch, reject)
    }
    private fun retireWrite(window: RequestWindow) {
        if (pendingWrite?.window === window) pendingWrite = null
    }

    /** One main-thread retirement owner, even if timeout, write failure and
     * SPP loss race. Only requests that actually attempted transport owe a reply. */
    private fun retirePending(operation: Pending, preserveReplyDebt: Boolean) {
        val dispatched = operation.window.closeAndWasDispatched()
        if (pending !== operation) return
        pending = null
        if (preserveReplyDebt && dispatched)
            correlation.unanswered(operation.correlationKey, SystemClock.elapsedRealtime(), operation.sawReply)
    }
    var observe: (Int, Int, JSONObject) -> Unit = { _, _, _ -> }
    // Full Launcher settings replies can enter the admission cache only when
    // their attribution is known. An ambiguous mic value invalidates old consent.
    var ambiguousSettings: (JSONObject) -> Unit = {}
    // Recorder type 5/action 2 is a snapshot, not a control event. A late
    // snapshot may not open the idle gate or replace the live recorder readback.
    var ambiguousRecorderState: () -> Unit = {}
    var ambiguousRecorderControl: () -> Unit = {}
    fun <T> perform(work: () -> T, completion: (Result<T>) -> Unit) {
        val token = generation; val allowed = schedulingAllowed
        worker.execute {
            operationGeneration = token; operationAllowed = allowed
            val result = runCatching { check(token == generation && allowed()) { "기기 작업이 취소됨" }; work() }
            main.post {
                if (result.isSuccess && (token != generation || !allowed()))
                    completion(Result.failure(IllegalStateException("기기 연결 또는 작업 권한이 변경됨. 이전 작업 결과 재확인 필요")))
                else completion(result)
            }
        }
    }
    fun request(protocol: Int, type: Int, body: JSONObject?, wait: Boolean = true, overBle: Boolean = false,
                matches: (Int, JSONObject) -> Boolean = { reply, _ -> reply == type }): JSONObject? =
        requestWithDispatch(protocol, type, body, wait, overBle, {}, matches)

    /** Dispatch receipt is only permission to accept correlated ingress, not peer acknowledgement. */
    fun requestWithDispatch(protocol: Int, type: Int, body: JSONObject?, wait: Boolean = true, overBle: Boolean = false,
                onDispatched: () -> Unit,
                matches: (Int, JSONObject) -> Boolean = { reply, _ -> reply == type }): JSONObject? {
        check(Looper.myLooper() != Looper.getMainLooper()) { "기기 요청이 UI를 막아서는 안 됨" }
        val token = operationGeneration; val allowed = operationAllowed
        val window = RequestWindow(token, allowed)
        // Launcher type 18 and the documented type 5 changes below have exact
        // echoed-command matchers. A timeout for one must not hold the unrelated
        // command's sole reply. Type 16 stays grouped: sync_ai_settings can
        // acknowledge different commands. Unknown commands stay grouped too.
        // Keep the weather-only binary encoding and diagnostic classification separate.
        val launcherCommand = a05LauncherCorrelationCommand(protocol, type, body)
        val weatherCommand = launcherCommand?.takeIf {
            it in setOf("dashboard_config", "current_weather_update", "weather_update")
        }
        val operation = Pending(protocol, type, if (overBle) "BLE" else "SPP", ++diagnosticSequence, token, matches, CountDownLatch(1), window, weatherCommand,
            RequestCorrelation.Key(protocol, type, launcherCommand))
        check(main.post {
            if (!window.valid(generation)) {
                trace(operation, "cancel-before-send", "reason=expired-or-link-or-permission")
                operation.error = IllegalStateException("기기 요청이 만료되거나 연결·권한이 변경되어 전송되지 않음")
                operation.latch.countDown()
                return@post
            }
            val sender = if (overBle) writeBle else write
            try {
                val frame = ProtocolCodec.display(protocol, sequence++ and 65535, type, body?.toString().orEmpty(),
                    // Official Launcher captures include protobuf field 4 as
                    // an explicit empty binary value for these weather commands.
                    if (protocol == 0x0e || protocol == 0x09 || weatherCommand != null) byteArrayOf() else null)
                if (!window.valid(generation)) {
                    trace(operation, "cancel-before-send", "reason=expired-or-link-or-permission")
                    operation.error = IllegalStateException("기기 요청이 만료되거나 연결·권한이 변경되어 전송되지 않음")
                    operation.latch.countDown()
                    return@post
                }
                if (wait) {
                    // One device operation queue serves every caller: a waiting attempt is never
                    // overlapped. Refuse instead of silently orphaning the earlier request.
                    if (pending != null || pendingWrite != null) {
                        trace(operation, "cancel-overlap", "reason=previous-attempt-waiting")
                        operation.error = IllegalStateException("이전 기기 요청의 응답을 아직 기다리는 중입니다. 재조회로 확인한 뒤 다시 시도하세요")
                        operation.latch.countDown()
                        return@post
                    }
                    pending = operation
                    correlation.begin(operation.correlationKey)
                } else trackWrite(window, operation.latch) { operation.error = it }
                trace(operation, "transport-enqueue", "wait=$wait")
                val claim = { window.claimTransport(generation).also { if (it) onDispatched() } }
                sender(frame, if (overBle) BleTransportClaim(claim, window::busyNotSubmitted) else claim) { result ->
                    trace(operation, "write-result", "success=${result.isSuccess}")
                    if (operation.latch.count > 0L &&
                        (if (result.isFailure) window.acceptsFailure(generation) else window.valid(generation))) {
                        if (result.isFailure) { operation.error = result.exceptionOrNull(); operation.latch.countDown() }
                        else if (!wait) operation.latch.countDown()
                    }
                }
            } catch (error: Exception) {
                trace(operation, "write-exception", "error=${error.javaClass.simpleName}")
                operation.error = error; operation.latch.countDown()
            }
        }) { "기기 전송 대기열을 사용할 수 없음" }
        val replied = try { window.await(operation.latch) } finally {
            main.post {
                if (wait) retirePending(operation, preserveReplyDebt = operation.generation == generation)
                else retireWrite(window)
            }
        }
        if (!replied) {
            main.post { trace(operation, "timeout", "dispatchAttempted=${window.dispatched}") }
            throw IllegalStateException(if (window.dispatched) "기기가 제때 응답하지 않았습니다. 변경 결과는 재조회 확인 대기"
                else "기기 요청 대기 시간이 초과되었습니다. 전송이 시작되지 않았습니다")
        }
        operation.error?.let { throw it }
        check(token == generation && allowed()) { "기기 연결 또는 작업 권한이 변경됨. 이전 작업 결과 재확인 필요" }
        return operation.result
    }
    fun sendRaw(frame: ByteArray) {
        check(Looper.myLooper() != Looper.getMainLooper())
        val token = operationGeneration; val allowed = operationAllowed
        val window = RequestWindow(token, allowed)
        val latch = CountDownLatch(1); var error: Throwable? = null
        check(main.post {
            if (!window.valid(generation)) {
                error = IllegalStateException("요청 만료 또는 연결·권한 변경으로 전송 취소됨"); latch.countDown(); return@post
            }
            try {
                trackWrite(window, latch) { error = it }
                write(frame, { window.claimTransport(generation) }) { result ->
                    if (latch.count > 0L &&
                        (if (result.isFailure) window.acceptsFailure(generation) else window.valid(generation))) {
                        error = result.exceptionOrNull(); latch.countDown()
                    }
                }
            } catch (failure: Exception) { error = failure; latch.countDown() }
        }) { "기기 전송 대기열을 사용할 수 없음" }
        val sent = try { window.await(latch) } finally {
            main.post { retireWrite(window) }
        }
        check(sent) {
            if (window.dispatched) "데이터 전송 시간 초과. 기기 수신 여부는 확인되지 않음"
            else "데이터 전송 대기 시간 초과"
        }
        error?.let { throw it }
        check(token == generation && allowed()) { "기기 연결 또는 작업 권한이 변경됨. 이전 전송 결과 재확인 필요" }
    }
    fun receive(frame: ProtocolCodec.Frame, source: String = "unknown") {
        if (frame.protocol !in setOf(0x0f, 0x16, 0x14, 0x0e, 0x09)) return
        val message = frame.decodedMessage
        // TELEPROMPTER type 9 is audio, not a device-request reply.
        // Its optional metadata may be explicitly empty; leave ownership
        // and external page activity to the existing prompter/display path.
        if (frame.protocol == 0x14 && message.type == 9) return
        val body = message.json?.let(::JSONObject) ?: return
        // Observe exact weather commands without assuming the direction/type of requests.
        // Do not log location, coordinates, city IDs or raw payload.
        if (frame.protocol == 0x0f && body.optString("cmd") in setOf(
                "dashboard_config", "current_weather_update", "weather_update", "current_weather_request", "weather_request")) {
            val value = body.optJSONObject("payload")?.opt("value") as? Number
            runCatching { diagnostic("weather-rx route=$source type=${message.type} cmd=${body.optString("cmd")} value=${value ?: "missing"}") }
        }
        val readback = a05ReadbackKind(frame.protocol, message.type, body)
        fun observeReadback(action: A05ReadbackAction?) {
            if (action == null) return
            a05DeliverReadback(action, { observe(frame.protocol, message.type, body) }, { ambiguousSettings(body) },
                ambiguousRecorderControl, ambiguousRecorderState)
        }
        if (readback == null) observe(frame.protocol, message.type, body)
        val current = pending
        val priorReadbackDebt = readback?.key?.let {
            correlation.unansweredCount(it, SystemClock.elapsedRealtime()) > 0
        } == true
        if (current == null) {
            observeReadback(readback?.unmatched(priorReadbackDebt))
            return
        }
        if (!current.window.valid(generation) || current.latch.count == 0L) {
            observeReadback(readback?.outsideWindow(priorReadbackDebt, current.correlationKey.takeIf { current.window.dispatched }))
            trace(current, "reply-outside-window", "rxRoute=$source replyType=${message.type}")
            // Retirement belongs to the waiter or link-cancel path. Clearing
            // here would discard a dispatched request's late-reply uncertainty.
            return
        }
        if (!current.window.dispatched) {
            observeReadback(readback?.unmatched(priorReadbackDebt))
            trace(current, "reply-before-transport", "rxRoute=$source replyType=${message.type}")
            return
        }
        if (current.protocol == frame.protocol) {
            if (current.matches(message.type, body)) {
                // The matcher alone cannot say which attempt a reply belongs to; the
                // correlation decides whether this value can be attributed (A05).
                val decision = correlation.onReply(current.correlationKey, SystemClock.elapsedRealtime(), a05CanonicalReplyValue(body))
                observeReadback(readback?.matched(decision))
                when (decision) {
                    RequestCorrelation.Decision.CURRENT -> {
                        trace(current, "reply-match", "rxRoute=$source replyType=${message.type} correlation=current-attempt")
                        correlation.accepted(current.correlationKey)
                        current.result = body; pending = null; current.latch.countDown()
                    }
                    RequestCorrelation.Decision.HELD -> {
                        current.sawReply = true
                        trace(current, "reply-held-unattributed",
                            "rxRoute=$source replyType=${message.type} reason=earlier-attempt-unanswered")
                    }
                    RequestCorrelation.Decision.CONFIRMED -> {
                        trace(current, "reply-match", "rxRoute=$source replyType=${message.type} correlation=repeated-value")
                        correlation.accepted(current.correlationKey)
                        current.result = body; pending = null; current.latch.countDown()
                    }
                    RequestCorrelation.Decision.CONFLICTED -> {
                        trace(current, "reply-conflict", "rxRoute=$source replyType=${message.type} reason=late-and-current-values-differ")
                        correlation.accepted(current.correlationKey)
                        current.error = IllegalStateException("이전 요청의 늦은 응답과 현재 응답이 달라 기기 값을 확정할 수 없습니다. 재조회가 필요합니다")
                        pending = null; current.latch.countDown()
                    }
                }
            } else {
                observeReadback(readback?.unmatched(priorReadbackDebt))
                trace(current, "reply-mismatch", "rxRoute=$source replyType=${message.type}")
            }
        } else observeReadback(readback?.unmatched(priorReadbackDebt))
    }
    /** The earlier BLE probe may answer after FULL over either route.
     * Called before the normal request worker is given this link's initial reads. */
    fun prepareAuthenticatedLink(bleGeneration: Int?, expiresAt: Long?) {
        correlation.enterScope(bleGeneration)
        if (bleGeneration != null && expiresAt != null)
            correlation.importPrior(RequestCorrelation.Key(0x0f, 1), SystemClock.elapsedRealtime(), expiresAt)
    }

    fun disconnected(bleGeneration: Int? = null) {
        val preserve = correlation.enterScope(bleGeneration)
        // Close the window before changing the operation generation, so an
        // IO-thread transport claim racing cancellation is accounted for once.
        val reply = pending
        reply?.let {
            retirePending(it, preserveReplyDebt = preserve)
            trace(it, "link-cancel")
            it.error = IllegalStateException("안경 연결이 끊김")
        }
        val write = pendingWrite
        pendingWrite = null
        val attempted = write?.window?.closeAndWasDispatched() == true
        // Invalidate the old generation before releasing either worker wait.
        // A late write callback cannot finish the new link's operation.
        generation++
        reply?.latch?.countDown()
        if (write != null && write.latch.count > 0L) {
            write.reject(IllegalStateException(if (attempted) "안경 연결이 끊김 · 전송 결과 미확인, 재조회 필요"
                else "안경 연결이 끊겨 전송 취소됨"))
            write.latch.countDown()
        }
    }
    fun close() { disconnected(); worker.shutdownNow() }
}
