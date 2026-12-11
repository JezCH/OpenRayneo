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

/** Explicitly owned stock recorder session. No automatic start or replay.
 * Raw live ranges are durable; a live completion signal without an exact
 * length does not create a completed ConversationRecord. */
internal class NativeLiveRecorder(
    context: Context, private val main: Handler, private val requests: GlassesRequests,
    private val changed: (NativeLiveRecorderView) -> Unit
) {
    private val staging = File(context.noBackupFilesDir, "native-recording-staging").apply { mkdirs() }
    private val receipts = context.getSharedPreferences("native-live-recorder", Context.MODE_PRIVATE)
    private val worker = Executors.newSingleThreadExecutor()
    private class Session(val device: String, val uuid: String, val sid: String, val mode: Int) {
        lateinit var coverage: NativeRecordingCoverage
        @Volatile var accepting = false
        @Volatile var closing = false
        @Volatile var failed = false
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
    val busy get() = session != null
    private fun publish(s: Session?, message: String) {
        if (closed) return
        changed(if (s == null) NativeLiveRecorderView(notice = message)
            else NativeLiveRecorderView(true, s.prepared, s.controlBusy || s.closing,
                s.confirmed, s.reportedMode, s.coveredBytes.toLong(), s.failed, s.completionSeen, message,
                markerCount = s.markerCount, markerBusy = s.markerPending > 0, markerNotice = s.markerNotice))
    }
    private fun stored(device: String): Session? {
        val raw = receipts.getString(device, null) ?: return null
        val json = JSONObject(raw)
        val uuid = json.getString("uuid")
        val sid = json.getString("sid")
        val mode = json.getInt("mode")
        require(uuid.matches(Regex("[a-f0-9]{32}")) && sid.matches(Regex("[0-9]{1,20}")) && mode in 1..2)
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
        prepare(s, false, allowed)
    }
    private fun prepare(s: Session, start: Boolean, allowed: () -> Boolean) {
        session = s
        publish(s, "녹음 저장 세션 준비 중")
        worker.execute {
            val result = runCatching {
                check(staging.usableSpace > NativeOfflineImport.MAX_BYTES.toLong() + 16 * 1024 * 1024)
                val id = NativeOfflineImport.recordingId(s.device, s.uuid)
                val identity = NativeOfflineImport.liveIdentity(id)
                val directory = File(staging, identity)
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
                    if (result.isFailure) finish(s, false, "녹음 저장 준비 실패 · 안경 명령 미전송")
                    else {
                        s.prepared = true
                        s.coveredBytes = result.getOrThrow().first
                        s.markerCount = result.getOrThrow().second
                        // Recovered UUID is already durably owned. Accept its
                        // in-flight ranges while the fresh readback settles.
                        if (!start) s.accepting = true
                        execute(s, if (start) 1 else 5, s.mode, allowed)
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
                    if (report.state.occupied) s.accepting = true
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
        check(s.prepared && !s.controlBusy && !s.closing && allowed() && type in setOf(4, 5, 8, 9, 10))
        require(mode in 1..2)
        execute(s, type, mode, allowed)
    }
    /** Retire only after a correlated idle read. Remaining raw data is
     * retained; user explicitly queries the offline list for exact length. */
    fun release(allowed: () -> Boolean) {
        val s = checkNotNull(session)
        check(s.prepared && !s.controlBusy && !s.closing && allowed())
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
        if (s.closing || !s.prepared) return
        if (report != null && !s.controlBusy) {
            if (report.state.occupied && report.uuid != s.uuid) {
                s.confirmed = NativeRecorderState.UNKNOWN
                s.accepting = false
                publish(s, "다른 녹음 세션 · 제어하지 않음")
            } else {
                s.confirmed = report.state; s.reportedMode = report.mode
                if (report.state.occupied && report.uuid == s.uuid) s.accepting = true
                publish(s, report.state.label)
            }
        }
    }
    /** Code 1 means durable local storage, never merely a wire write. */
    fun mark(allowed: () -> Boolean) {
        val s = checkNotNull(session)
        check(s.prepared && s.accepting && !s.closing && !s.controlBusy && s.markerPending == 0 && allowed())
        check(observed?.let { it.uuid == s.uuid && it.state.occupied } == true) { "녹음 상태를 다시 확인하세요" }
        queueMarker(s, "phone", allowed)
    }

    private fun queueMarker(s: Session, source: String, allowed: () -> Boolean) {
        if (s.markerPending >= 8 || s.closing || !s.prepared || !allowed()) return
        val report = observed?.takeIf { it.uuid == s.uuid && it.state.occupied }
        val elapsed = SystemClock.elapsedRealtime() - observedAt
        val created = System.currentTimeMillis()
        val inherited = requests.permission()
        val permitted = { inherited() && !closed && session === s && !s.closing && allowed() }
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

    fun receive(frame: ProtocolCodec.Frame, allowed: () -> Boolean) {
        val s = session ?: return
        if (!s.accepting || s.closing || frame.protocol != 0x0e || frame.acknowledgement) return
        val m = frame.decodedMessage
        if (m.version != 1 || m.type !in setOf(3, 6, 11)) return
        val body = runCatching { JSONObject(m.json ?: "") }.getOrNull() ?: return
        if (m.type == 11) {
            val supplied = (body.opt("uuid") as? String)?.takeIf { it.isNotBlank() }
            if (body.opt("action") == 1 && (supplied == s.uuid ||
                    supplied == null && observed?.let { it.uuid == s.uuid && it.state.occupied } == true))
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
                if (!s.failed) { s.coverage.add(offset, data); s.coverage.checkpointIfDue() }
                s.coverage.count
            }
            if (result.isFailure) s.failed = true
            main.post {
                s.pending--; s.pendingBytes -= data.size
                if (session === s && !s.closing && !closed) {
                    if (result.isFailure) publish(s, "녹음 저장 오류 · 정지 후 목록으로 복구")
                    else {
                        s.coveredBytes = result.getOrThrow()
                        val now = SystemClock.elapsedRealtime()
                        if (now - s.lastUi >= 1000) { s.lastUi = now; publish(s, s.confirmed.label) }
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
        session?.let { finish(it, false, "연결 끊김 · 받은 데이터 보존, 녹음 상태 복구 필요") }
    }
    private fun finish(s: Session, retire: Boolean, notice: String) {
        if (s.closing) return
        s.closing = true; s.accepting = false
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
                }
            }
        }
    }
    fun close() {
        closed = true
        session?.let { finish(it, false, "서비스 종료") }
        worker.shutdown()
    }
}

internal data class NativeLiveRecorderView(
    val attached: Boolean = false, val prepared: Boolean = false, val busy: Boolean = false,
    val confirmed: NativeRecorderState = NativeRecorderState.UNKNOWN, val mode: Int? = null,
    val receivedBytes: Long = 0, val storageFailed: Boolean = false,
    val completionSeen: Boolean = false, val notice: String = "",
    val markerCount: Int = 0, val markerBusy: Boolean = false, val markerNotice: String = ""
)
