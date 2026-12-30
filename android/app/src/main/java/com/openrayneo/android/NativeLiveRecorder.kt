// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/** Explicitly owned stock recorder session. Consented normal peer starts
 * can be received, but never issue an unattended host start or replay.
 * Raw live ranges are durable; a live completion signal without an exact
 * length does not create a completed ConversationRecord. */
internal class NativeLiveRecorder(
    context: Context, private val main: Handler, private val requests: GlassesRequests,
    private val archiveContains: (String) -> Boolean, private val changed: (NativeLiveRecorderView) -> Unit,
    private val automaticFinished: (String, String, () -> Boolean) -> Unit = { _, _, _ -> }
) {
    private val staging = File(context.noBackupFilesDir, "native-recording-staging").apply { mkdirs() }
    private val receipts = context.getSharedPreferences("native-live-recorder", Context.MODE_PRIVATE)
    private val worker = Executors.newSingleThreadExecutor()
    // Fixed event vocabulary; never include UUID, SID, audio or exception text.
    var peerStartDiagnostic: (String) -> Unit = {}
    private class Session(val device: String, val uuid: String, val sid: String, val mode: Int,
                          peerStart: Boolean = false, val automaticPermission: (() -> Boolean)? = null) {
        // A transport claim is not a successful business response. Only an
        // explicitly armed peer start may hold bounded in-flight frames.
        val peerStartReceipt = if (peerStart) NativePeerRecorderControl.StartReceipt<ProtocolCodec.Frame>() else null
        // A matching stop can withdraw admission until successful write
        // settlement, even when a physical write has already been claimed.
        val peerStartPending get() = peerStartReceipt?.acknowledged == false
        val peerStartAcknowledged get() = peerStartReceipt?.acknowledged != false
        lateinit var coverage: NativeRecordingCoverage
        @Volatile var accepting = false
        @Volatile var closing = false
        @Volatile var failed = false
        // Input rejection closes admission, not the already accepted write queue.
        // Only a writer/checkpoint failure stops draining accepted ranges.
        var writerFailed = false // worker-owned
        @Volatile var foreign = false
        var peerBusy = false
        var peerType: Int? = null
        var pendingPeerStop: Pair<NativePeerRecorderControl.Request, () -> Boolean>? = null
        var automaticStopConfirmed = false
        var pending = 0
        var pendingBytes = 0
        var coveredBytes = 0
        var completionSeen = false
        var markers = emptyList<NativeRecordingMarker>() // worker-owned
        var markerCount = 0
        var markerPending = 0
        var markerNotice = ""
        var lastUi = 0L
        var prepared = false
        var controlBusy = true
        var confirmed = NativeRecorderState.UNKNOWN
        var reportedMode: Int? = null
        fun checkpoint() { if (::coverage.isInitialized) coverage.flush() }
        fun close() { if (::coverage.isInitialized) try { coverage.flush() } finally { coverage.close() } }
    }
    private class Arm(val device: String, val deadline: Long, val allowed: () -> Boolean) {
        var ready = false
    }
    @Volatile private var armed: Arm? = null
    @Volatile private var session: Session? = null
    @Volatile private var closed = false
    @Volatile private var wireRevision = 0L
    @Volatile private var observed: Report? = null
    private var observedAt = 0L
    private data class Report(val state: NativeRecorderState, val uuid: String?, val mode: Int?,
                              val seconds: Double?)
    private fun parseReport(type: Int, body: JSONObject): Report? {
        val state = NativeRecorderState.fromReport(type, body.opt("action"), body.opt("state"))
        if (!state.confirmed) return null
        val uuid = (body.opt("uuid") as? String)?.takeIf { it.isNotBlank() }
        val mode = (body.opt("mode") as? Int)?.takeIf { it in 1..2 }
        val seconds = (body.opt("time") as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 }
        return Report(state, uuid, mode, seconds)
    }
    init {
        // An unattributed type5 snapshot is not a foreign UUID or a stop.
        // Fence unsubmitted controls/markers, preserving accepted audio and
        // the current durable session until a real report/control arrives.
        requests.ambiguousRecorderControl = ::activityHint
    }
    val busy get() = session != null || armed != null
    private fun publish(s: Session?, message: String) {
        if (closed) return
        changed(if (s == null) NativeLiveRecorderView(notice = message, armed = armed != null,
                busy = armed?.ready == false)
            else NativeLiveRecorderView(true, s.prepared, s.controlBusy || s.peerBusy || s.closing,
                s.confirmed, s.reportedMode, s.coveredBytes.toLong(), s.failed, s.completionSeen, message,
                markerCount = s.markerCount, markerBusy = s.markerPending > 0, markerNotice = s.markerNotice))
    }
    private fun stored(device: String): Session? {
        val raw = receipts.getString(device, null) ?: return null
        val json = JSONObject(raw)
        val uuid = json.getString("uuid")
        val sid = json.getString("sid")
        val mode = json.getInt("mode")
        require(NativePeerRecorderControl.validUuid(uuid) &&
            (sid.isEmpty() || NativePeerRecorderControl.validSid(sid)) && mode in 1..2)
        return Session(device, uuid, sid, mode)
    }
    fun start(device: String, mode: Int, allowed: () -> Boolean) {
        check(!closed && !busy && allowed() && mode in 1..2)
        check(stored(device) == null) { "이전 녹음 상태를 먼저 복구·확인하세요" }
        val s = Session(device, UUID.randomUUID().toString().replace("-", ""), (System.currentTimeMillis() / 1000).toString(), mode)
        prepare(s, true, allowed)
    }
    fun recover(device: String, allowed: () -> Boolean) {
        check(!closed && !busy && allowed())
        val s = checkNotNull(stored(device)) { "복구할 EDITH 시작 녹음이 없습니다" }
        // An offline import can complete after link loss, while the live receipt
        // survives. Never recreate an accepting writer for an archived UUID.
        val id = NativeOfflineImport.recordingId(s.device, s.uuid)
        if (archiveContains(id)) {
            session = s
            publish(s, "저장된 녹음의 이전 수신 상태 확인 중")
            val inherited = requests.permission()
            val permitted = { inherited() && !closed && session === s && !s.closing && allowed() }
            requests.withPermission(permitted) { requests.perform({ query() }) { result ->
                if (session === s && !s.closing && !closed) {
                    val report = result.getOrNull()
                    // Keep the receipt on uncertainty or an occupied recorder.
                    // Only a fresh idle report and the existing archive authorize
                    // retiring it; no archive/staging/eye-glasses data is deleted.
                    val retire = permitted() && report?.state == NativeRecorderState.IDLE &&
                        observed == report && archiveContains(id)
                    finish(s, retire, if (retire) "저장 완료 녹음 · 이전 수신 상태 정리됨"
                        else "저장된 녹음 · 안경 대기 상태 미확인 또는 다른 녹음 진행 중 · 복구 정보 유지")
                }
            } }
        } else prepare(s, false, allowed)
    }
    /** Explicit one-shot permission to accept the next glasses-originated
     * recording. Does not send a microphone start command. */
    fun arm(device: String, allowed: () -> Boolean) {
        check(!closed && !busy && allowed())
        check(stored(device) == null) { "이전 녹음 상태를 먼저 복구·확인하세요" }
        val inherited = requests.permission()
        val a = Arm(device, SystemClock.elapsedRealtime() + 60_000L, { inherited() && allowed() })
        armed = a
        publish(null, "안경 녹음 대기 상태 확인 중")
        val permitted = { !closed && armed === a && a.allowed() && SystemClock.elapsedRealtime() < a.deadline }
        requests.withPermission(permitted) { requests.perform({ query() }) { result ->
            if (armed === a && !closed) {
                val report = result.getOrNull()
                if (permitted() && report?.state == NativeRecorderState.IDLE && observed == report) {
                    a.ready = true
                    publish(null, "안경에서 녹음을 시작하세요 · 60초 이내")
                } else cancelArm("안경 대기 상태 미확인 · 수신 대기 해제")
            }
        } }
    }

    fun cancelArm(notice: String = "안경 녹음 수신 대기 해제") {
        if (armed == null) return
        armed = null
        publish(null, notice)
    }
    fun poll() {
        armed?.let { a ->
            if (!a.allowed() || SystemClock.elapsedRealtime() >= a.deadline)
                cancelArm("안경 녹음 수신 대기 종료")
        }
        val s = session ?: return
        val permission = s.automaticPermission ?: return
        if (s.closing) return
        if (!permission()) {
            finish(s, false, "자동 수신 동의 또는 연결 변경 · 받은 데이터 보존")
        } else if (s.prepared && s.peerStartAcknowledged && !s.foreign &&
            !s.controlBusy && !s.peerBusy && (s.completionSeen || s.automaticStopConfirmed) &&
            s.confirmed == NativeRecorderState.IDLE && observed?.state == NativeRecorderState.IDLE) {
            // Live completed:true is not a complete audio proof. Close and
            // checkpoint the same UUID, then select it from fresh inventory.
            finish(s, false, "실시간 수신 보존 · 전체 녹음 확인 중", completeAutomatic = true)
        }
    }

    fun revokeAutomatic(device: String) {
        session?.takeIf { it.device == device && it.automaticPermission != null }?.let {
            finish(it, false, "자동 수신 동의 철회 · 받은 데이터 보존")
        }
    }

    private fun prepare(s: Session, start: Boolean, allowed: () -> Boolean,
                        peerStart: NativePeerRecorderControl.Request? = null) {
        session = s
        publish(s, "녹음 저장 세션 준비 중")
        worker.execute {
            val result = runCatching {
                check(staging.usableSpace > NativeOfflineImport.MAX_BYTES.toLong() + 16 * 1024 * 1024)
                val id = NativeOfflineImport.recordingId(s.device, s.uuid)
                val identity = NativeOfflineImport.liveIdentity(id)
                val directory = File(staging, identity)
                // A peer can supply a reused UUID. New starts must never
                // append to an old capture or resurrect a committed archive.
                if (peerStart != null) check(!archiveContains(id) && !directory.exists()) {
                    "이전 녹음과 동일한 식별자 · 새 녹음을 시작하지 않음"
                }
                val key = NativeOfflineImport.stagingKey(staging)
                s.coverage = NativeRecordingCoverage(NativeOfflineImport.MAX_BYTES, directory, identity, key)
                s.markers = s.coverage.loadMarkerPayload()?.let {
                    NativeRecordingMarker.parseList(JSONArray(it.toString(Charsets.UTF_8)))
                } ?: emptyList()
                // Durable identity and a prepared writer precede any start.
                if (start) check(receipts.edit().putString(s.device, JSONObject().put("uuid", s.uuid)
                    .put("sid", s.sid).put("mode", s.mode).toString()).commit())
                s.coverage.count to s.markers.size
            }
            main.post {
                if (session === s && !s.closing && !closed) {
                    if (result.isFailure) {
                        if (peerStart != null) peerStartDiagnostic("stage=durable-prepare result=failed")
                        finish(s, false, "녹음 저장 준비 실패 · 안경 명령 미전송")
                    } else {
                        if (peerStart != null) peerStartDiagnostic("stage=durable-prepare result=success")
                        s.prepared = true
                        s.coveredBytes = result.getOrThrow().first
                        s.markerCount = result.getOrThrow().second
                        // Recovered UUID is already durably owned. Accept its
                        // in-flight ranges while the fresh readback settles.
                        if (!start) s.accepting = true
                        if (peerStart != null) {
                            s.controlBusy = false
                            peerReply(s, peerStart, allowed)
                        } else execute(s, if (start) 1 else 5, s.mode, allowed)
                    }
                }
            }
        }
    }
    /** Fresh status before every mutation; match UUID for occupied states.
     * A late control hint before actual submission invalidates the mutation.
     * Status after dispatch is evidence, not a transport-write result. */
    private fun execute(s: Session, type: Int, mode: Int, allowed: () -> Boolean) {
        s.controlBusy = true
        publish(s, "안경 녹음 상태 확인 중")
        val guard = object { @Volatile var revision: Long? = null; @Volatile var submitted = false }
        val inherited = requests.permission()
        val permitted = {
            inherited() && !closed && session === s && !s.closing && allowed() &&
                (guard.submitted || guard.revision == null || guard.revision == wireRevision)
        }
        requests.withPermission(permitted) { requests.perform({
            val before = query()
            if (type == 5) return@perform before
            val rev = wireRevision
            check(observed == before) { "녹음 상태 변경 · 다시 조회하세요" }
            guard.revision = rev
            check(type == 1 && before.state == NativeRecorderState.IDLE ||
                type != 1 && before.uuid == s.uuid && before.state.occupied) { "다른 녹음 또는 상태 미확인" }
            check(type != 8 || before.state == NativeRecorderState.RECORDING)
            check(type != 9 || before.state == NativeRecorderState.PAUSED)
            check(type !in setOf(1, 9) || !s.failed) { "수신 저장 상태 확인 필요" }
            val body = JSONObject().put("uuid", s.uuid).put("action", 1)
            when (type) {
                1 -> body.put("sid", s.sid).put("type", 1).put("mode", mode)
                4 -> body.put("code", 2)
                8 -> body.put("code", 1)
                9 -> Unit
                10 -> body.put("mode", mode)
                else -> error("unsupported native control")
            }
            requests.requestWithDispatch(0x0e, type, body, wait = false, onDispatched = {
                guard.submitted = true
                if (type == 1) s.accepting = true
            })
            query()
        }) { result ->
            if (session === s && !s.closing && !closed) {
                s.controlBusy = false
                val report = result.getOrNull()
                if (report == null || observed != report) {
                    s.confirmed = NativeRecorderState.UNKNOWN
                    publish(s, "녹음 명령 결과 미확인 · 상태 다시 조회")
                } else if (report.state.occupied && report.uuid != s.uuid) {
                    s.confirmed = NativeRecorderState.UNKNOWN
                    s.accepting = false
                    publish(s, "다른 녹음 세션 · 제어하지 않음")
                } else {
                    s.confirmed = report.state
                    s.reportedMode = report.mode
                    if (report.state.occupied && s.peerStartAcknowledged) s.accepting = true
                    val expected = when (type) {
                        1, 9 -> NativeRecorderState.RECORDING
                        4 -> NativeRecorderState.IDLE
                        8 -> NativeRecorderState.PAUSED
                        else -> report.state
                    }
                    val confirmed = report.state == expected && (type != 10 || report.mode == mode)
                    publish(s, if (confirmed) report.state.label else "요청 적용 미확인 · 현재 ${report.state.label}")
                }
            }
        } }
    }
    private fun query(): Report {
        val response = requests.request(0x0e, 5, JSONObject().put("uuid", "").put("action", 1)) { type, body ->
            parseReport(type, body) != null
        }
        return checkNotNull(response?.let { parseReport(5, it) })
    }
    fun control(type: Int, mode: Int = 1, allowed: () -> Boolean) {
        val s = checkNotNull(session)
        check(s.prepared && !s.controlBusy && !s.peerBusy && !s.closing && allowed() && type in setOf(4, 5, 8, 9, 10))
        require(mode in 1..2)
        execute(s, type, mode, allowed)
    }
    /** Retire only after a correlated idle read. Remaining raw data is
     * retained; user explicitly queries the offline list for exact length. */
    fun release(allowed: () -> Boolean) {
        val s = checkNotNull(session)
        check(s.prepared && !s.controlBusy && !s.peerBusy && !s.closing && allowed())
        s.controlBusy = true
        publish(s, "녹음 종료 상태 확인 중")
        val inherited = requests.permission()
        val permitted = { inherited() && !closed && session === s && !s.closing && allowed() }
        requests.withPermission(permitted) { requests.perform({ query() }) { result ->
            if (session === s && !s.closing && !closed) {
                val report = result.getOrNull()
                if (report?.state == NativeRecorderState.IDLE && observed == report)
                    finish(s, true, "수신 데이터 보존 · 오프라인 목록에서 녹음 가져오기")
                else { s.controlBusy = false; publish(s, "안경 대기 상태 미확인 · 수신 세션 유지") }
            }
        } }
    }
    fun observe(type: Int, body: JSONObject) {
        val report = parseReport(type, body)
        if (report != null) {
            observed = report
            observedAt = SystemClock.elapsedRealtime()
            wireRevision++
        } else if (NativeRecorderState.controlHint(type, body.opt("action")) || type == 10) {
            observed = null
            wireRevision++
        }
        val s = session ?: return
        if (s.closing) return
        if (report?.state?.occupied == true && report.uuid != s.uuid) {
            // Even a read received during a host/peer operation must block
            // a queued success response for a different recorder UUID.
            s.foreign = true
            s.accepting = false
            s.peerStartReceipt?.settle(false)
        } else if (report?.state?.occupied == true && report.uuid == s.uuid) {
            s.foreign = false
        }
        if (!s.prepared) return
        if (report != null && !s.controlBusy && !s.peerBusy) {
            if (report.state.occupied && report.uuid != s.uuid) {
                s.confirmed = NativeRecorderState.UNKNOWN
                s.accepting = false
                publish(s, "다른 녹음 세션 · 제어하지 않음")
            } else {
                s.confirmed = report.state; s.reportedMode = report.mode
                if (report.state.occupied && report.uuid == s.uuid && s.peerStartAcknowledged) s.accepting = true
                publish(s, report.state.label)
            }
        }
    }
    /** Code 1 means durable local storage, never merely a wire write. */
    fun mark(allowed: () -> Boolean) {
        val s = checkNotNull(session)
        check(s.prepared && s.accepting && !s.closing && !s.controlBusy && !s.peerBusy && s.markerPending == 0 && allowed())
        check(observed?.let { it.uuid == s.uuid && it.state.occupied } == true) { "녹음 상태를 다시 확인하세요" }
        queueMarker(s, "phone", allowed)
    }

    private fun queueMarker(s: Session, source: String, allowed: () -> Boolean) {
        if (s.markerPending >= 8 || s.closing || s.foreign || !s.prepared || !allowed()) return
        val report = observed?.takeIf { it.uuid == s.uuid && it.state.occupied }
        val elapsed = SystemClock.elapsedRealtime() - observedAt
        val created = System.currentTimeMillis()
        val inherited = requests.permission()
        val permitted = { inherited() && !closed && session === s && !s.closing && !s.foreign && allowed() }
        s.markerPending++
        s.markerNotice = "마커 저장 중"
        publish(s, s.confirmed.label)
        worker.execute {
            val result = runCatching {
                val position = report?.let {
                    NativeMarkerPolicy.position(it.seconds, elapsed, it.state == NativeRecorderState.RECORDING,
                        s.coverage.contiguousBytes)
                }
                if (position == null) 3 else {
                    val code = NativeMarkerPolicy.admission(s.markers.lastOrNull()?.positionSeconds, position.seconds)
                    if (code == 1) {
                        val next = s.markers + NativeRecordingMarker(positionSeconds = position.seconds,
                            source = source, timeBasis = position.basis, createdAt = created)
                        s.coverage.saveMarkerPayload(JSONArray(next.map { it.json() }).toString().toByteArray(Charsets.UTF_8))
                        s.markers = next
                    }
                    code
                }
            }
            val code = result.getOrDefault(3)
            val count = s.markers.size
            main.post {
                s.markerPending--
                if (session === s && !s.closing && !closed) {
                    s.markerCount = count
                    val notice = when (code) {
                        1 -> "마커 저장됨"
                        2 -> "마커 간격 5초 미만 또는 이전 위치"
                        else -> "마커 저장 실패 · 녹음 상태 확인"
                    }
                    s.markerNotice = notice
                    publish(s, s.confirmed.label)
                    if (permitted()) requests.withPermission(permitted) { requests.perform({
                        requests.request(0x0e, 11, JSONObject().put("uuid", s.uuid)
                            .put("code", code).put("action", 2), wait = false)
                    }) { sent ->
                        if (session === s && !s.closing && !closed && sent.isFailure) {
                            s.markerNotice = notice + " · 안경 결과 전송 미확인"
                            publish(s, s.confirmed.label)
                        }
                    } }
                }
            }
        }
    }

    /** Reply to an owned peer control after the writer is prepared.
     * Stop/pause must remain possible even if storage has failed. The
     * response is not a statement that the full audio is saved. */
    private fun peerReply(s: Session, request: NativePeerRecorderControl.Request, allowed: () -> Boolean) {
        if (s.closing) return
        if (s.peerBusy) {
            // A successful start ACK is separate from readback. A matching
            // stop may arrive during readback; retain only that pending stop.
            if (request.type == 4 && s.peerType != 4 && s.peerStartAcknowledged &&
                s.accepting && !s.foreign && request.owns(s.uuid, s.confirmed.occupied))
                s.pendingPeerStop = request to allowed
            return
        }
        if (s.foreign || !s.prepared || !allowed() ||
            (request.type in setOf(1, 9, 10) && s.failed)) {
            publish(s, "안경 요청 응답 미전송 · 녹음 상태 확인 필요")
            return
        }
        s.peerBusy = true
        s.peerType = request.type
        val inherited = requests.permission()
        val permitted = {
            inherited() && !closed && session === s && !s.closing && !s.foreign && allowed() &&
                s.automaticPermission?.invoke() != false && (request.type in setOf(4, 8) || !s.failed)
        }
        val startReceipt = s.peerStartReceipt?.takeIf { request.type == 1 && !it.acknowledged }
        var responseWritten = false // main-owned; independent of subsequent readback
        publish(s, "안경 녹음 요청 처리 중")
        worker.execute {
            val checkpoint = runCatching { s.checkpoint() }
            if (checkpoint.isFailure) { s.writerFailed = true; s.failed = true }
            main.post {
                if (session === s && !s.closing && !closed) {
                    if (!permitted()) {
                        startReceipt?.settle(false)
                        s.peerBusy = false
                        s.peerType = null
                        publish(s, "안경 요청 응답 미전송 · 녹음 상태 확인 필요")
                        drainPeerStop(s)
                    } else requests.withPermission(permitted) { requests.perform({
                        requests.requestWithDispatch(0x0e, request.type, JSONObject(request.response(s.uuid)),
                            wait = false, onDispatched = { startReceipt?.claim() })
                        // The send-only request returns after a successful write
                        // and generation/permission checks. Post admission before
                        // independent readback. Ingress may already be queued.
                        check(main.post {
                            if (session === s && !s.closing && !closed) {
                                responseWritten = true
                                if (startReceipt != null) {
                                    val early = startReceipt.settle(permitted())
                                    peerStartDiagnostic("stage=response-write result=success admission=${startReceipt.acknowledged}")
                                    if (startReceipt.acknowledged && permitted()) {
                                        s.accepting = true
                                        early.forEach { receive(it, allowed, allowed) }
                                    }
                                }
                            }
                        }) { "녹음 전송 결과 처리 불가" }
                        query()
                    }) { result ->
                        if (session === s && !s.closing && !closed) {
                            s.peerBusy = false
                            s.peerType = null
                            if (!responseWritten) {
                                startReceipt?.settle(false)
                                if (startReceipt != null) peerStartDiagnostic("stage=response-write result=unconfirmed")
                            }
                            val report = result.getOrNull()
                            if (startReceipt != null) peerStartDiagnostic("stage=readback confirmed=${report != null && observed == report} occupied=${report?.state?.occupied == true} matching=${report?.uuid == s.uuid}")
                            if (report == null || observed != report ||
                                (report.state.occupied && report.uuid != s.uuid)) {
                                s.confirmed = NativeRecorderState.UNKNOWN
                                publish(s, if (responseWritten) "안경 응답 전송됨 · 녹음 상태 재조회 미확인"
                                    else "안경 응답 전송 미확인 · 녹음 상태 다시 조회")
                            } else {
                                s.confirmed = report.state
                                s.reportedMode = report.mode
                                if (report.state.occupied && report.uuid == s.uuid && s.peerStartAcknowledged) s.accepting = true
                                val expected = when (request.type) {
                                    1, 9 -> NativeRecorderState.RECORDING
                                    4 -> NativeRecorderState.IDLE
                                    8 -> NativeRecorderState.PAUSED
                                    else -> report.state
                                }
                                val confirmed = expected == report.state &&
                                    (request.type != 10 || request.mode == report.mode)
                                if (s.automaticPermission != null && request.type == 4 &&
                                    responseWritten && report.state == NativeRecorderState.IDLE)
                                    s.automaticStopConfirmed = true
                                publish(s, if (confirmed) report.state.label
                                    else "안경 요청 적용 미확인 · 현재 ${report.state.label}")
                            }
                            drainPeerStop(s)
                        }
                    } }
                }
            }
        }
    }

    private fun drainPeerStop(s: Session) {
        val stop = s.pendingPeerStop ?: return
        s.pendingPeerStop = null
        if (session === s && !s.closing && !s.foreign && s.accepting && stop.second())
            peerReply(s, stop.first, stop.second)
    }

    fun receive(frame: ProtocolCodec.Frame, allowed: () -> Boolean, resumeAllowed: () -> Boolean,
                automatic: (() -> Pair<String, () -> Boolean>?)? = null) {
        if (frame.protocol != 0x0e || frame.acknowledgement) return
        val m = frame.decodedMessage
        if (m.version != 1 || m.type !in setOf(1, 3, 4, 6, 8, 9, 10, 11)) return
        val body = runCatching { JSONObject(m.json ?: "") }.getOrNull() ?: return
        if (m.type in setOf(1, 4, 8, 9, 10)) {
            val request = NativePeerRecorderControl.parse(m.type, body.opt("action"), body.opt("uuid"),
                body.opt("sid"), body.opt("mode"), body.opt("code"), body.opt("type")) ?: run {
                if (m.type == 1) peerStartDiagnostic("stage=parse result=rejected")
                return
            }
            val active = session
            if (active == null) {
                if (request.type != 1) return
                val a = armed
                if (a == null) {
                    val target = if (request.normalAutomaticStart) automatic?.invoke() else null
                    if (target == null || !target.second() || !resumeAllowed() || stored(target.first) != null) {
                        peerStartDiagnostic("stage=admission result=rejected reason=automatic-gate")
                        publish(null, "안경 녹음 요청 수신 · 자동 수신 조건 미충족 · 기존 수신 대기 또는 복구 확인")
                        return
                    }
                    val (device, permission) = target
                    peerStartDiagnostic("stage=admission result=accepted source=consented-normal")
                    // Same writer, archive/staging duplicate check and
                    // transport receipt as the explicitly armed path.
                    prepare(Session(device, checkNotNull(request.uuid), request.sid.orEmpty(),
                        checkNotNull(request.mode), peerStart = true, automaticPermission = permission),
                        true, { permission() && resumeAllowed() }, request)
                    return
                }
                val blocked = when {
                    !a.ready -> "arm-readback-pending"
                    !a.allowed() -> "permission-or-conflict"
                    SystemClock.elapsedRealtime() >= a.deadline -> "arm-expired"
                    stored(a.device) != null -> "recovery-required"
                    else -> null
                }
                if (blocked != null) {
                    peerStartDiagnostic("stage=admission result=rejected reason=$blocked")
                    return
                }
                peerStartDiagnostic("stage=admission result=accepted source=one-shot-arm")
                val uuid = checkNotNull(request.uuid)
                val mode = checkNotNull(request.mode)
                // One explicit arm admits one new UUID. Persist receipt
                // and writer before any code1 response or audio admission.
                armed = null
                prepare(Session(a.device, uuid, request.sid.orEmpty(), mode, peerStart = true), true, a.allowed, request)
            } else if (!active.closing && request.withdrawsPendingStart(active.uuid, active.peerStartPending)) {
                // The claim/write callback window is also cancellable locally.
                // A claimed physical write may still succeed; finish fences its
                // late callback and discards only unapproved buffered ingress.
                // Preserve the durable receipt; never assert remote IDLE or
                // invent a stop ACK when the start outcome is still unknown.
                finish(active, false, "안경 시작 중 중지 요청 · 수신 정리됨 · 실제 녹음 상태 복구 확인 필요")
            } else if (active.accepting && !active.foreign &&
                request.owns(active.uuid, active.confirmed.occupied) &&
                (request.type != 1 || (request.sid.orEmpty() == active.sid && request.mode == active.mode &&
                    (active.automaticPermission == null || request.normalAutomaticStart)))) {
                peerReply(active, request, if (request.type in setOf(4, 8)) allowed else resumeAllowed)
            }
            return
        }
        val s = session ?: return
        if (s.closing || s.foreign || s.automaticPermission?.invoke() == false) return
        if (!s.accepting) {
            // Only the explicitly armed UUID can bridge the reader/write
            // callback race. Nothing reaches storage before write success.
            val receipt = s.peerStartReceipt ?: return
            if (s.failed || !s.peerBusy || !receipt.awaiting || !resumeAllowed() ||
                body.opt("uuid") != s.uuid || m.type !in setOf(3, 6)) return
            if (!receipt.offer(frame, frame.payload.size)) {
                receipt.settle(false)
                s.failed = true
                publish(s, "녹음 초기 수신 한도 오류 · 정지 후 목록으로 복구")
            }
            return
        }
        if (m.type == 11) {
            val knownOccupied = observed?.let { it.uuid == s.uuid && it.state.occupied } == true
            if (NativeMarkerPolicy.ownsRequest(body.opt("action"), body.opt("uuid"), s.uuid, knownOccupied))
                queueMarker(s, "glasses", allowed)
            return
        }
        if (body.opt("uuid") != s.uuid) return
        if (m.type == 6) {
            if (body.opt("completed") == true) {
                s.completionSeen = true
                publish(s, "안경 완료 신호 수신 · 전체 길이는 목록에서 확인")
            }
            return
        }
        if (s.failed) return
        val data = m.audio
        val offset = when (val n = body.opt("offset")) {
            is Int -> n
            is Long -> n.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()
            else -> null
        }
        if (data == null || data.isEmpty() || offset == null || offset < 0 ||
            offset > NativeOfflineImport.MAX_BYTES - data.size ||
            s.pending >= 512 || data.size > 2 * 1024 * 1024 - s.pendingBytes) {
            s.failed = true
            publish(s, "녹음 수신 범위 또는 대기 한도 오류 · 정지 후 목록으로 복구")
            return
        }
        s.pending++; s.pendingBytes += data.size
        worker.execute {
            val result = runCatching {
                if (!s.writerFailed) { s.coverage.add(offset, data); s.coverage.checkpointIfDue() }
                s.coverage.count
            }
            if (result.isFailure) { s.writerFailed = true; s.failed = true }
            main.post {
                s.pending--; s.pendingBytes -= data.size
                if (session === s && !s.closing && !closed) {
                    if (result.isFailure) publish(s, "녹음 저장 오류 · 정지 후 목록으로 복구")
                    else {
                        s.coveredBytes = result.getOrThrow()
                        val now = SystemClock.elapsedRealtime()
                        if (now - s.lastUi >= 1000) {
                            s.lastUi = now
                            publish(s, if (s.failed) "녹음 수신 오류 · 정지 후 목록으로 복구" else s.confirmed.label)
                        }
                    }
                }
            }
        }
    }
    fun activityHint() {
        observed = null
        wireRevision++
    }
    fun linkLost() {
        observed = null; wireRevision++
        cancelArm("연결 끊김 · 안경 녹음 수신 대기 해제")
        session?.let { finish(it, false, "연결 끊김 · 받은 데이터 보존, 녹음 상태 복구 필요") }
    }
    private fun finish(s: Session, retire: Boolean, notice: String, completeAutomatic: Boolean = false) {
        if (s.closing) return
        s.closing = true; s.accepting = false
        s.peerStartReceipt?.settle(false)
        publish(s, "녹음 수신 데이터 저장 중")
        worker.execute {
            val result = runCatching {
                s.close()
                if (retire) check(receipts.edit().remove(s.device).commit())
            }
            main.post {
                if (session === s) {
                    session = null
                    publish(null, if (result.isSuccess) notice else "녹음 복구 저장 실패 · 기존 파일 유지")
                    val permission = s.automaticPermission
                    if (completeAutomatic && result.isSuccess && !closed && permission != null && permission())
                        automaticFinished(s.device, s.uuid, permission)
                }
            }
        }
    }
    fun close() {
        closed = true
        armed = null
        session?.let { finish(it, false, "서비스 종료") }
        worker.shutdown()
    }
}

internal data class NativeLiveRecorderView(
    val attached: Boolean = false, val prepared: Boolean = false, val busy: Boolean = false,
    val confirmed: NativeRecorderState = NativeRecorderState.UNKNOWN, val mode: Int? = null,
    val receivedBytes: Long = 0, val storageFailed: Boolean = false,
    val completionSeen: Boolean = false, val notice: String = "",
    val markerCount: Int = 0, val markerBusy: Boolean = false, val markerNotice: String = "",
    val armed: Boolean = false
)
