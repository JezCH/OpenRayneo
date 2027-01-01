// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

// Preserve the terminal GATT callback with its real status/state, not every
// successful connection/MTU callback. Both existing evidence views use the
// exact producer vocabulary, including an optional local scope prefix.
private val gattStateEvent = Regex("""(?:^| )event=state status=(-?\d+) newState=(-?\d+)(?: |$)""")
private fun terminalGattState(detail: String): Boolean {
    val match = gattStateEvent.find(detail) ?: return false
    val status = match.groupValues[1].toIntOrNull() ?: return false
    val state = match.groupValues[2].toIntOrNull() ?: return false
    return status != 0 || state == 0
}

/** Bounded, content-free chronological evidence. No raw protocol bytes, text,
 * GPS coordinates, credentials, device IDs, recording data or request IDs.
 * A bound that drops events must say so: a missing row is not proof that
 * nothing happened, so every drop is counted and exported with the rows. */
internal class DiagnosticTimeline(initial: List<String> = emptyList(), private val limit: Int = 400,
                                  private val categoryLimit: Int = 40, dropped: Map<String, Int> = emptyMap()) {
    private val rows = ArrayDeque(initial.takeLast(limit))
    private val last = mutableMapOf<String, String>()
    private val lost = linkedMapOf<String, Int>()
    init { dropped.forEach { (category, count) -> if (count > 0) lost[category] = count } }
    fun add(at: Long, category: String, detail: String, snapshot: Boolean = false): Boolean {
        val value = detail.replace('\n', ' ').replace('\r', ' ').take(600)
        if (snapshot && last[category] == value) return false
        if (snapshot) last[category] = value
        rows.addLast("$at | $category | $value")
        // Continuous caption/answer writes must not evict all navigation or
        // LifeLog evidence. Retain recent events independently per category.
        val matching = rows.indices.filter { categoryOf(rows[it]) == category }
        val excess = matching.size - categoryLimit
        if (excess > 0) {
            // Apply the same evidence priority inside each category. A flood of
            // route progress or answer writes must not erase its own terminal boundary.
            matching.sortedWith(compareBy<Int> { importance(rows[it]) }.thenBy { it })
                .take(excess).sortedDescending().forEach { rows.removeAt(it) }
            lost[category] = (lost[category] ?: 0) + excess
        }
        // The total bound keeps the most informative rows rather than only the
        // newest: many chatty categories (caption frames, READY writes, state
        // snapshots) otherwise push a quiet navigation or link boundary out.
        while (rows.size > limit) {
            // The Nexus projection cannot show current lane transitions if every
            // retained row is an older wire/lifecycle event. Reserve at most two
            // newest samples per existing state lane, within the same total cap.
            // Tiny custom journals keep their original eviction behavior.
            val protected = newestStateSamples()
            var victim = 0
            var victimRank = Int.MAX_VALUE
            for (index in rows.indices) {
                if (index in protected) continue
                val rank = importance(rows[index])
                // Strict '<' keeps the oldest row of the least important class.
                if (rank < victimRank) { victimRank = rank; victim = index }
            }
            val category = categoryOf(rows[victim])
            rows.removeAt(victim)
            lost[category] = (lost[category] ?: 0) + 1
        }
        return true
    }
    private fun newestStateSamples(): Set<Int> {
        val perLane = minOf(2, categoryLimit.coerceAtLeast(0))
        if (perLane == 0 || limit < STATE_LANES.size * 4) return emptySet()
        val counts = mutableMapOf<String, Int>()
        val retained = mutableSetOf<Int>()
        for (index in rows.lastIndex downTo 0) {
            val category = categoryOf(rows[index])
            if (category !in STATE_LANES) continue
            val count = counts[category] ?: 0
            if (count >= perLane) continue
            counts[category] = count + 1
            retained.add(index)
        }
        return retained
    }
    fun entries() = rows.toList()
    fun droppedTotal(): Int = lost.values.sum()
    fun droppedByCategory(): Map<String, Int> = lost.entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .associate { it.key to it.value }
    fun droppedJson(): JSONObject = JSONObject().also { value -> lost.forEach { (category, count) -> value.put(category, count) } }
    /** One fixed-vocabulary line for the report header and the persisted read.
     * `dropped=0` is the only state in which a missing event means "not emitted". */
    fun windowSummary(): String {
        val oldest = rows.firstOrNull()?.substringBefore(" | ") ?: "none"
        val byCategory = droppedByCategory().entries.take(5).joinToString(", ") { "${it.key}=${it.value}" }
        return "[Diagnostic window] limit=$limit perCategory=$categoryLimit retained=${rows.size} oldest=$oldest" +
            " dropped=${droppedTotal()}" + (if (byCategory.isEmpty()) "" else " ($byCategory)") +
            "; a missing event may have been dropped by this bound, not never emitted"
    }
    fun clear() { rows.clear(); last.clear(); lost.clear() }
    companion object {
        private fun categoryOf(row: String) = row.substringAfter(" | ").substringBefore(" | ")
        /** 5 user-labelled observation, 4 known navigation/voice lifecycle boundary,
         * 3 structural evidence, 2 progress, 1 recurring state snapshot. */
        private fun importance(row: String): Int {
            val category = categoryOf(row)
            val detail = row.substringAfter(" | $category | ")
            return when {
                category == "link-user-observation" -> 5
                // Actual producer vocabulary; these are observations, not proof
                // that a received frame correlated to the current session.
                // 0x03 is END_REQUEST; 0x32 is first HUD frame evidence.
                category == "wire-0x20" && listOf(1, 2, 3, 4, 50).any { " type=$it " in detail } -> 4
                category == "voice-wire" && detail.startsWith("rx 0x0d type=8 ") -> 4
                category == "navigation-start-wire" -> 4
                // Native capture is also a lifecycle boundary. Older navigation
                // and link traffic must not starve a newer subtitle/hint start.
                category in setOf("native-menu-13", "native-menu-17", "native-recorder-start", "caption-session") -> 4
                category in setOf("wire-0x13", "wire-0x17") && (1..4).any { " type=$it " in detail } -> 4
                category == "display-wire" && (detail.startsWith("first matching audio packet ") ||
                    detail.startsWith("subtitle-close ") ||
                    (detail.startsWith("write 0x13 ") || detail.startsWith("write 0x17 ")) &&
                    (1..4).any { " type=$it " in detail }) -> 4
                category == "navigation-action" && (detail.startsWith("close pending;") ||
                    detail.startsWith("retired navigation peer END") || detail.startsWith("late correlated native END") ||
                    detail.startsWith("competing preset END correlated")) -> 4
                category == "native-gate" && detail.startsWith("wake=") &&
                    (" state=closed " in detail || " state=deferred " in detail || " state=capturing " in detail) -> 4
                category == "link-gatt" && terminalGattState(detail) -> 3
                category in STRUCTURAL -> 3
                category == "link-spp" && ("event=failure" in detail || "event=connect-success" in detail) -> 3
                category == "link-decoder" && "event=issue" in detail -> 3
                category.startsWith("wire-") && " type=1 " in detail -> 3
                category.startsWith("navigation") || category.startsWith("native-menu-") ||
                    category.startsWith("wire-") || category in PROGRESS -> 2
                else -> 1
            }
        }
        // A reconnect presence window is a link boundary, not a repeating snapshot: its
        // accept/reject counts are the only evidence that separates "no advertisement"
        // from "scan never registered", so the window bound must not delete it first.
        private val STRUCTURAL = setOf("link-lifecycle", "link-ingress", "link-peer", "link-phase", "link-presence",
            "native-gate", "hint-result", "voice-delivery", "recording-failure", "route-provider", "navigation-result", "navigation-handoff",
            "navigation-wire", "navigation-reply", "navigation-schema")
        private val PROGRESS = setOf("caption-latency", "media-asr-timing", "caption-session")
        private val STATE_LANES = NexusTimeline.Lane.entries
            .filter { it != NexusTimeline.Lane.MEDIA_END }.map { it.category }.toSet()
    }
}

/** Separate bounded evidence for a user-labelled A/B/C/D trial. Keep the initial
 * handshake and recent failure even if a later feature streams events.
 * Labels and scope are local diagnostic metadata, not claims about peer state. */
internal class LinkTrialJournal(saved: JSONArray = JSONArray()) {
    private data class Trial(val condition: String, val started: Long, val context: String,
        val rows: MutableList<String> = mutableListOf(), var omitted: Int = 0,
        var ended: Long? = null, var endBoundary: String? = null,
        val last: MutableMap<String, String> = mutableMapOf())
    private val trials = mutableListOf<Trial>()
    init {
        for (i in maxOf(0, saved.length() - 4) until saved.length()) {
            val item = saved.optJSONObject(i) ?: continue
            val rows = item.optJSONArray("rows") ?: JSONArray()
            val values = (0 until minOf(rows.length(), 180)).map { rows.optString(it) }.toMutableList()
            trials.add(Trial(item.optString("condition"), item.optLong("started"),
                item.optString("context"), values, item.optInt("omitted"),
                item.optLong("ended").takeIf { it > 0 }, item.optString("endBoundary").takeIf { it.isNotBlank() }))
        }
    }
    fun begin(condition: String, at: Long, context: String) {
        if (activeCondition == condition) return
        check(activeCondition == null) { "End the active comparison first" }
        // Keep the newest comparison of each condition. Repeated starts must
        // never evict a different baseline or rewrite an active observation.
        trials.removeAll { it.condition == condition }
        trials.add(Trial(condition, at, context))
        while (trials.size > 4) trials.removeAt(0)
    }
    fun end(at: Long) { trials.lastOrNull()?.let { if (it.ended == null) it.ended = at } }
    /** A restored journal is historical evidence, not a new consent/condition.
     * Do not silently label a new service instance with an old active trial.
     * The last retained timestamp is an evidence boundary, not a user stop time. */
    fun closeRestoredActive(): Boolean {
        val trial = trials.lastOrNull()?.takeIf { it.ended == null } ?: return false
        trial.ended = maxOf(trial.started, trial.rows.lastOrNull()?.substringBefore(" | ")?.toLongOrNull() ?: trial.started)
        trial.endBoundary = "service-recreated-last-retained-event"
        return true
    }
    val activeCondition: String? get() = trials.lastOrNull()?.takeIf { it.ended == null }?.condition
    fun add(at: Long, category: String, detail: String, scope: String, snapshot: Boolean): Boolean {
        val trial = trials.lastOrNull()?.takeIf { it.ended == null } ?: return false
        if (!relevant(category)) return false
        // New feature windows must not deduplicate observations against a previous test.
        if (category == "link-user-observation" && detail.startsWith("event=test-")) trial.last.clear()
        val value = ("$scope $detail").replace('\n', ' ').replace('\r', ' ').take(500)
        if (snapshot && trial.last[category] == value) return false
        // READY caption writes repeatedly toggle written=true/false. Preserve the
        // first positive write and real state transitions, not every pending tick.
        // Feature markers clear this cache so an explicit new test gets evidence.
        if (snapshot && category == "display" && "phase=READY" in value && "written=false" in value &&
            trial.last[category] == value.replace("written=false", "written=true")) return false
        if (snapshot) trial.last[category] = value
        if (trial.rows.size >= 180) {
            val candidates = 60 until trial.rows.size
            val remove = candidates.minByOrNull { rowPriority(trial.rows[it]) } ?: 60
            val incoming = "$at | $category | $value"
            if (rowPriority(incoming) < rowPriority(trial.rows[remove])) { trial.omitted++; return true }
            trial.rows.removeAt(remove); trial.omitted++
        }
        trial.rows.add("$at | $category | $value")
        return true
    }
    fun json(): JSONArray = JSONArray().also { array -> trials.forEach { trial ->
        array.put(JSONObject().put("condition", trial.condition).put("started", trial.started)
            .put("context", trial.context).put("ended", trial.ended ?: 0L)
            .put("omitted", trial.omitted).put("endBoundary", trial.endBoundary ?: "").put("rows", JSONArray(trial.rows)))
    } }
    fun export(): String = if (trials.isEmpty()) "No labelled trial. Select a condition before connecting." else
        trials.joinToString("\n\n") { trial ->
            "condition=${trial.condition} userReported=true started=${trial.started} ended=${trial.ended ?: "active"} omitted=${trial.omitted} ${trial.context}" +
                (trial.endBoundary?.let { " endBoundary=$it" } ?: "") + "\n" +
                summarize(trial) + "\n" + trial.rows.joinToString("\n")
        }
    /** Classify only the observed boundary within explicitly marked windows.
     * A missing event is never proof of a firmware state or packet non-emission. */
    private fun summarize(trial: Trial): String {
        fun marker(row: String): String? = if (" | link-user-observation | " in row)
            row.substringAfter("event=").substringBefore(' ') else null
        val featureProtocol = mapOf("test-caption" to "13", "test-hint" to "17", "test-wake" to "d", "test-nav" to "20")
        val results = setOf("official-app-required-on-hud", "native-feature-worked-on-hud", "native-feature-no-result")
        val scopePattern = Regex("serviceEpoch=([0-9]+) g=([0-9]+) spp=([0-9]+)")
        val summaries = mutableListOf<String>()
        var start = -1
        for ((index, row) in trial.rows.withIndex()) {
            val mark = marker(row) ?: continue
            if (mark in featureProtocol) {
                if (start >= 0) summaries.add("feature=${marker(trial.rows[start])} result=missing")
                start = index
            } else if (mark in results && start >= 0) {
                val first = trial.rows[start]
                val feature = marker(first).orEmpty()
                val protocol = featureProtocol[feature] ?: ""
                val window = trial.rows.subList(start + 1, index)
                val scope = scopePattern.find(first)?.value
                val changed = scope == null || scope != scopePattern.find(row)?.value ||
                    window.any { (" | link-phase | " in it && "to=FULL" !in it) ||
                        scopePattern.find(it)?.value?.let { observed -> observed != scope } == true }
                val ingress = window.any { " | wire-0x$protocol | " in it && " type=1 " in it }
                val gate = window.lastOrNull { " | native-gate | " in it && "protocol=0x$protocol " in it }
                    ?.substringAfter("blockedAt=")?.substringBefore(' ')
                val decoderIssue = window.any { " | link-decoder | " in it && "event=issue" in it }
                val malformedEnvelope = window.any { " | wire-parse | " in it && "protocol=0x$protocol " in it }
                val preauthDrop = window.any { " | link-ingress | " in it && "event=preauth-drop" in it &&
                    "protocol=${protocol.toIntOrNull(16)} " in it }
                val boundary = when {
                    trial.condition == "official-only" -> "reference-HUD-only"
                    mark == "native-feature-worked-on-hud" -> "HUD-worked-user-reported"
                    changed || "phase=FULL" !in first -> "link-not-full-or-changed"
                    gate != null -> "host-gate-$gate"
                    ingress -> "start-reached-host; inspect reply/write/audio evidence"
                    preauthDrop -> "host-dropped-preauth-business-frame; feature-correlation-unknown"
                    malformedEnvelope -> "malformed-business-envelope-observed; feature-correlation-unknown"
                    decoderIssue -> "decode-issue-observed; feature-correlation-unknown"
                    trial.omitted > 0 -> "incomplete-retained-window"
                    else -> "no-start-observed; peer-gate-vs-transport-unknown"
                }
                summaries.add("feature=$feature result=$mark boundary=$boundary")
                start = -1
            }
        }
        if (start >= 0) summaries.add("feature=${marker(trial.rows[start])} result=missing")
        return "[Observed boundaries, not root-cause verdicts]\n" + summaries.takeLast(20).joinToString("\n").ifEmpty { "No completed feature observation." }
    }
    fun clear() { trials.clear() }
    companion object {
        private fun rowPriority(row: String): Int {
            val category = row.substringAfter(" | ").substringBefore(" | ")
            return when {
                category == "link-user-observation" -> 4
                // Retain the actual START/END and wake lifecycle observations in
                // labelled trials, too. Scope prefixes precede producer details.
                category == "navigation-start-wire" ||
                    category == "navigation-action" && (" close pending;" in row ||
                        " retired navigation peer END" in row || " late correlated native END" in row ||
                        " competing preset END correlated" in row) ||
                    category == "wire-0x20" && listOf(1, 2, 3, 4, 50).any { " type=$it " in "$row " } ||
                    category == "voice-wire" && " rx 0x0d type=8 " in "$row " -> 3
                category in setOf("link-lifecycle", "link-ingress", "link-peer", "link-phase", "native-gate",
                    "hint-result", "voice-delivery") ||
                    category == "link-gatt" && terminalGattState(row.substringAfter(" | $category | ")) ||
                    category == "link-spp" && ("event=failure" in row || "event=connect-success" in row) ||
                    category == "link-decoder" && "event=issue" in row ||
                    category.startsWith("wire-0x") && " type=1 " in row -> 2
                category.startsWith("native-menu-") || category in setOf("caption-latency", "navigation-reply", "wire-parse") -> 1
                else -> 0
            }
        }
        fun relevant(category: String): Boolean = category.startsWith("link-") ||
            category.startsWith("native-menu-") || category.startsWith("wire-") ||
            category in setOf("service", "firmware", "connection", "host-capability", "display-wire",
                "voice-wire", "request-wire", "native-gate", "audio", "caption", "caption-latency", "voice-delivery", "hint-result", "display",
                "navigation-reply", "navigation-schema", "navigation-wire", "navigation", "navigation-setup", "navigation-handoff",
                "navigation-start-wire", "navigation-action")
    }
}

/** Bounded by a closed vocabulary, independent of raw timeline eviction.
 * Counts are emitted observations, not unique incidents or proven root causes.
 * Never retain free-form details, payloads or exception messages here. */
internal enum class DiagnosticIncidentKind(val node: String, val label: String, val stateEntry: Boolean = false, val appOwned: Boolean = false) {
    SPP_FAILURE("link", "SPP 연결 실패"),
    LINK_FAILURE("link", "연결 실패 경계"),
    DECODER_ISSUE("link", "통신 디코더 이상"),
    PREAUTH_DROP("link", "인증 전 프레임 차단"),
    PAIR_WRITE_FAILED("link", "페어링 쓰기 실패"),
    PAIR_CHECK_FAILED("link", "페어링 검증 불일치"),
    PRESENCE_ARM_FAILED("link", "재연결 감시 시작 실패"),
    HUD_WRITE_FAILED("hud", "HUD 쓰기 실패"),
    CAPABILITY_WRITE_FAILED("link", "기능 협상 쓰기 실패"),
    MALFORMED_ENVELOPE("link", "통신 프레임 형식 불일치"),
    CAPTION_GATE("caption", "자막 시작 차단"),
    HINT_GATE("realtime-hint", "힌트 시작 차단"),
    OTHER_NATIVE_GATE("link", "순정 기능 시작 차단"),
    NAV_PROVIDER_FAILED("navigation", "경로 공급 실패·취소"),
    NAV_DEADLINE("navigation", "경로 요청 시간 초과"),
    NAV_START_TIMEOUT("navigation", "길 안내 시작 시간 초과"),
    NAV_WRITE_FAILED("navigation", "길 안내 쓰기 실패"),
    NAV_REPLY_REJECTED("navigation", "길 안내 응답 불일치"),
    NAV_LOCATION_EXCEPTION("navigation", "위치 서비스 예외"),
    NAV_PREPARE_EXCEPTION("navigation", "경로 준비 예외"),
    NAV_CALCULATE_EXCEPTION("navigation", "경로 계산 예외"),
    CAPTURE_START_TIMEOUT("caption", "재생음 시작 시간 초과"),
    CAPTURE_STALLED("caption", "재생음 공급 중단"),
    CAPTURE_STOP_TIMEOUT("caption", "재생음 종료 시간 초과"),
    CAPTURE_SYSTEM_REVOKED("caption", "시스템 캡처 권한 회수"),
    CAPTURE_LINK_CHANGED("caption", "연결 변경으로 캡처 종료"),
    CAPTURE_SERVICE_END("caption", "서비스 종료로 캡처 종료"),
    CAPTURE_PEER_INTERRUPTED("caption", "안경에서 캡처 중단·원인 미확인"),
    CAPTURE_ERROR("caption", "재생음 캡처 오류"),
    NATIVE_CAPTION_EXCEPTION("caption", "순정 자막 시작 예외"),
    NATIVE_HINT_EXCEPTION("realtime-hint", "순정 힌트 시작 예외"),
    AI_CALLBACK_FAILED("ai-task", "안경 AI 응답 실패"),
    AI_HINT_FAILED("realtime-hint", "AI 힌트 실패"),
    AI_TOOL_FAILED("ai-work", "AI 도구 호출 실패"),
    AI_TOOL_EXCEPTION("ai-work", "AI 도구 호출 예외"),
    VOICE_NOTIFICATION_FAILED("hud", "음성 결과 알림 제출 실패"),
    UI_EXCEPTION("app-ui", "앱 작업 예외"),
    PCM_STALL_STATE("glasses-audio", "PCM 공급 지연 상태", true),
    AUDIO_FAILED_STATE("glasses-audio", "오디오 디코더 실패 상태", true),
    AUDIO_DROP_STATE("glasses-audio", "오디오 유실 관측 상태", true),
    CAPTION_RETRY_STATE("caption", "자막 인식 재시도 상태", true),
    RECORD_ERROR_STATE("recording", "기록 오류 정보 관측 상태", true),
    RECORD_ASR_FAILURE("recording", "기록 ASR 처리 실패"),
    RECORD_LIVE_UNAVAILABLE("recording", "실시간 인식 준비 실패"),
    RECORD_CAPTURE_START_FAILURE("recording", "기록 음성 수신 시작 실패"),
    RECORD_BACKLOG_FAILURE("recording", "기록 처리 대기 한도 초과"),
    RECORD_PROCESSING_FAILURE("recording", "기록 입력 처리 실패"),
    RECORD_INPUT_LOSS("recording", "기록 음성 입력 유실"),
    RECORD_TRANSPORT_FAILURE("recording", "기록 음성 제어 실패"),
    RECORD_METADATA_FAILURE("recording", "기록 정보 저장 실패"),
    RECORD_RAW_WRITE_FAILURE("recording", "원본 음성 저장 실패"),
    RECORD_REPLAY_FAILURE("recording", "기록 보충 처리 실패"),
    RECORD_REPORTED_ERROR("recording", "기타 기록 오류 보고"),
    HUD_ERROR_STATE("hud", "HUD 오류 정보 관측 상태", true),
    READBACK_FAILED_STATE("link", "기기 재조회 실패 상태", true),
    AI_REQUEST_FAILED("ai-task", "AI 요청 실패 상태 보고"),
    AI_OUTCOME_UNKNOWN("ai-work", "AI 작업 결과 미확인 보고"),
    AI_RATE_LIMIT("ai-provider", "AI 사용량 한도 관측"),
    AI_AUTH_FAILURE("ai-provider", "AI 인증·접근 실패 관측"),
    AI_TRANSPORT_FAILURE("ai-provider", "AI 통신 실패 관측"),
    AI_PROVIDER_FAILURE("ai-provider", "AI 공급자 실패 관측"),
    AI_INCOMPLETE_RESPONSE("ai-task", "AI 응답 미완료 관측"),
    AI_OUTBOX_SAVE_FAILED("outbox", "AI 작업 대기열 저장 실패"),
    AI_TOOL_OBSERVER_FAILED("ai-work", "도구 결과 관측 실패"),
    SYNC_BIND_FAILED_STATE("record-sync", "기록 동기화 포트 연결 실패", true),
    SYNC_SETTINGS_FAILED_STATE("record-sync", "기록 동기화 설정 저장 실패", true),
    SYNC_LISTENER_FAILED_STATE("record-sync", "기록 동기화 리스너 중단", true),
    SYNC_LAN_BIND_FAILED_STATE("record-sync", "LAN 동기화 열기 실패", true),
    SYNC_LOOPBACK_RESTORE_FAILED_STATE("record-sync", "로컬 동기화 복귀 실패", true),
    SYNC_EXCHANGE_FAILED_STATE("record-sync", "기록 동기화 처리·응답 실패", true),
    SYNC_AUDIO_FAILED_STATE("record-sync", "기록 오디오 전송 실패", true),
    AGENT_BIND_FAILED_STATE("ai-provider", "외부 Agent 포트 연결 실패", true),
    AGENT_SETTINGS_FAILED_STATE("ai-provider", "외부 Agent 설정 저장 실패", true),
    AGENT_LISTENER_FAILED_STATE("ai-provider", "외부 Agent 리스너 중단", true),
    MIGRATION_PREVIEW_FAILED_STATE("migration", "기록 이전 목록 조회 실패", true),
    MIGRATION_TRANSFER_FAILED_STATE("migration", "기록 이전 항목 처리 실패", true),
    UPDATE_CHECK_FAILURE("update", "업데이트 확인 실패", appOwned = true),
    UPDATE_DOWNLOAD_FAILURE("update", "APK 다운로드·검증 실패", appOwned = true),
    UPDATE_SESSION_CREATE_FAILURE("update", "Android 설치 세션 생성 실패", appOwned = true),
    UPDATE_SESSION_SAVE_FAILURE("update", "설치 세션 정보 저장 실패", appOwned = true),
    UPDATE_VERIFY_STAGE_FAILURE("update", "설치 파일 검증·복사 실패", appOwned = true),
    UPDATE_SUBMIT_FAILURE("update", "Android 설치 요청 제출 실패", appOwned = true),
    UPDATE_INSTALL_UNSUCCESSFUL("update", "Android 설치 콜백 미성공", appOwned = true),
    UPDATE_INSTALL_RESULT_FAILURE("update", "Android 설치 실패 결과", appOwned = true),
    UPDATE_INSTALL_ABORTED("update", "Android 설치 중단 결과", appOwned = true),
    UPDATE_INSTALL_INTERRUPTED("update", "이전 설치 결과 미확인", appOwned = true),
    UPDATE_CONFIRMATION_MISSING("update", "Android 설치 확인 정보 누락", appOwned = true),
    UPDATE_CONFIRMATION_LAUNCH_FAILURE("update", "Android 설치 확인 화면 열기 실패", appOwned = true),
    UPDATE_CANCEL_FAILURE("update", "설치 취소 요청 실패", appOwned = true),
    UPDATE_SYSTEM_HANDOFF_FAILURE("update", "시스템 설치 화면 전달 실패", appOwned = true);

    val countMode get() = if (stateEntry) "state-entry" else "event"

    companion object {
        /** A changing counter or another field in the same snapshot must not
         * create a new failure observation for an unchanged abnormal state.
         * Missing/malformed fields do not establish that a condition cleared. */
        fun stateKinds(category: String, detail: String): Set<DiagnosticIncidentKind>? {
            fun token(key: String) = detail.split(' ').firstOrNull { it.startsWith("$key=") }?.substringAfter('=')
            fun boolean(key: String) = token(key)?.takeIf { it == "true" || it == "false" }?.toBoolean()
            return when (category) {
                "audio" -> {
                    val phase = token("phase")?.takeIf { it in setOf("STOPPED", "WAITING_PACKET", "WAITING_PCM", "STALLED", "FAILED", "RECEIVING") } ?: return null
                    val dropped = boolean("dropped") ?: return null
                    buildSet {
                        if (phase == "STALLED") add(PCM_STALL_STATE)
                        if (phase == "FAILED") add(AUDIO_FAILED_STATE)
                        if (phase != "STOPPED" && dropped) add(AUDIO_DROP_STATE)
                    }
                }
                "caption" -> {
                    val active = boolean("active") ?: return null
                    val retries = token("retries")?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
                    if (active && retries > 0) setOf(CAPTION_RETRY_STATE) else emptySet()
                }
                "record-sync" -> {
                    val endpoint = when (token("failure")) {
                        "NONE" -> null
                        "BIND_FAILED" -> SYNC_BIND_FAILED_STATE
                        "SETTINGS_FAILED" -> SYNC_SETTINGS_FAILED_STATE
                        "LISTENER_FAILED" -> SYNC_LISTENER_FAILED_STATE
                        "LAN_BIND_FAILED" -> SYNC_LAN_BIND_FAILED_STATE
                        "LOOPBACK_RESTORE_FAILED" -> SYNC_LOOPBACK_RESTORE_FAILED_STATE
                        else -> return null
                    }
                    val exchange = boolean("exchangeFailed") ?: return null
                    val audio = boolean("audioFailed") ?: return null
                    buildSet { endpoint?.let { add(it) }; if (exchange) add(SYNC_EXCHANGE_FAILED_STATE); if (audio) add(SYNC_AUDIO_FAILED_STATE) }
                }
                "agent-endpoint" -> when (token("failure")) {
                    "NONE" -> emptySet()
                    "BIND_FAILED" -> setOf(AGENT_BIND_FAILED_STATE)
                    "SETTINGS_FAILED" -> setOf(AGENT_SETTINGS_FAILED_STATE)
                    "LISTENER_FAILED" -> setOf(AGENT_LISTENER_FAILED_STATE)
                    else -> null
                }
                "record-migration" -> {
                    val preview = boolean("previewFailed") ?: return null
                    val transfer = boolean("transferFailed") ?: return null
                    buildSet { if (preview) add(MIGRATION_PREVIEW_FAILED_STATE); if (transfer) add(MIGRATION_TRANSFER_FAILED_STATE) }
                }
                "recording" -> boolean("error")?.let { if (it) setOf(RECORD_ERROR_STATE) else emptySet() }
                "display" -> boolean("error")?.let { if (it) setOf(HUD_ERROR_STATE) else emptySet() }
                "connection" -> when (token("readback")) {
                    "FAILED" -> setOf(READBACK_FAILED_STATE)
                    "NONE", "PENDING", "STATUS_ONLY", "SETTINGS_ONLY", "VERIFIED" -> emptySet()
                    else -> null
                }
                else -> null
            }
        }
        fun classify(category: String, detail: String): DiagnosticIncidentKind? {
            fun token(key: String) = detail.split(' ').firstOrNull { it.startsWith("$key=") }?.substringAfter('=')
            fun field(key: String, value: String) = token(key) == value
            return when (category) {
                "link-spp" -> SPP_FAILURE.takeIf { field("event", "failure") }
                "link-lifecycle" -> LINK_FAILURE.takeIf { field("event", "fail") }
                "link-decoder" -> DECODER_ISSUE.takeIf { field("event", "issue") }
                "link-ingress" -> PREAUTH_DROP.takeIf { field("event", "preauth-drop") }
                "link-peer" -> when {
                    field("event", "pair-tx-result") && field("success", "false") -> PAIR_WRITE_FAILED
                    field("event", "cmd25-check") && field("matched", "false") -> PAIR_CHECK_FAILED
                    else -> null
                }
                "link-presence" -> PRESENCE_ARM_FAILED.takeIf { field("event", "watch-arm-failed") }
                "display-wire" -> HUD_WRITE_FAILED.takeIf {
                    detail.startsWith("write 0x") && (detail.endsWith(" success=false") || detail.endsWith(" failed"))
                }
                "wire-capability-tx-result" -> CAPABILITY_WRITE_FAILED.takeIf { field("success", "false") }
                "wire-parse" -> MALFORMED_ENVELOPE.takeIf { field("result", "malformed-envelope") }
                "recording-failure" -> when (token("stage")) {
                    "ASR" -> RECORD_ASR_FAILURE
                    "LIVE_UNAVAILABLE" -> RECORD_LIVE_UNAVAILABLE
                    "CAPTURE_START" -> RECORD_CAPTURE_START_FAILURE
                    "BACKLOG" -> RECORD_BACKLOG_FAILURE
                    "PROCESSING" -> RECORD_PROCESSING_FAILURE
                    "INPUT_LOSS" -> RECORD_INPUT_LOSS
                    "TRANSPORT" -> RECORD_TRANSPORT_FAILURE
                    "METADATA" -> RECORD_METADATA_FAILURE
                    "RAW_WRITE" -> RECORD_RAW_WRITE_FAILURE
                    "REPLAY" -> RECORD_REPLAY_FAILURE
                    "REPORTED" -> RECORD_REPORTED_ERROR
                    else -> null
                }
                "native-gate" -> if (token("blockedAt") == null) null else when (token("protocol")) {
                    "0x13" -> CAPTION_GATE
                    "0x17" -> HINT_GATE
                    else -> OTHER_NATIVE_GATE
                }
                "route-provider" -> when {
                    detail.startsWith("failure=") -> NAV_PROVIDER_FAILED
                    detail.startsWith("request-deadline ") -> NAV_DEADLINE
                    else -> null
                }
                "navigation-start-wait" -> NAV_START_TIMEOUT.takeIf { detail.startsWith("timeout · ") }
                "navigation-start-wire" -> when {
                    detail.startsWith("timeout=") -> NAV_START_TIMEOUT
                    detail == "write success=false" -> NAV_WRITE_FAILED
                    else -> null
                }
                "navigation-wire" -> NAV_WRITE_FAILED.takeIf { detail == "0x30 query write success=false" }
                "navigation-reply" -> NAV_REPLY_REJECTED.takeIf {
                    detail == "rejected: request correlation" || detail == "rejected: envelope or request ID"
                }
                "navigation-location-service" -> NAV_LOCATION_EXCEPTION.takeIf { detail.startsWith("failure=") }
                "navigation-prepare" -> NAV_PREPARE_EXCEPTION.takeIf { detail.startsWith("failure=") }
                "navigation-calculate" -> NAV_CALCULATE_EXCEPTION.takeIf { detail.startsWith("failure=") }
                "caption-session" -> when (token("end")) {
                    "start-timeout" -> CAPTURE_START_TIMEOUT
                    "supply-stalled" -> CAPTURE_STALLED
                    "teardown-timeout" -> CAPTURE_STOP_TIMEOUT
                    "system-revoke" -> CAPTURE_SYSTEM_REVOKED
                    "link-changed", "link-service-end" -> CAPTURE_LINK_CHANGED
                    "service-end" -> CAPTURE_SERVICE_END
                    "peer-interrupted" -> CAPTURE_PEER_INTERRUPTED
                    "error", "automatic-source-unavailable", "automatic-unsupported" -> CAPTURE_ERROR
                    else -> null
                }
                "native-caption-start" -> NATIVE_CAPTION_EXCEPTION.takeIf { detail.startsWith("failure=") }
                "native-hint-start" -> NATIVE_HINT_EXCEPTION.takeIf { detail.startsWith("failure=") }
                "ai-routing" -> AI_CALLBACK_FAILED.takeIf { detail == "native callback current success=false" }
                "hint-result" -> AI_HINT_FAILED.takeIf { detail.startsWith("success=") && field("success", "false") }
                "ai-tool" -> when {
                    detail.startsWith("result=") && field("success", "false") -> AI_TOOL_FAILED
                    detail.startsWith("failure=") -> AI_TOOL_EXCEPTION
                    else -> null
                }
                "voice-delivery" -> VOICE_NOTIFICATION_FAILED.takeIf {
                    detail == "task notification submission failed" || detail == "notification submission failed"
                }
                "agent-request" -> when {
                    detail.startsWith("createdAt=") && token("direct-failure") != null -> when (token("direct-failure")) {
                        "http-429", "subscription-limit" -> AI_RATE_LIMIT
                        "http-401", "http-403" -> AI_AUTH_FAILURE
                        "timeout", "transport" -> AI_TRANSPORT_FAILURE
                        "incomplete-response" -> AI_INCOMPLETE_RESPONSE
                        // Cancellation/expiry does not establish a provider failure.
                        "expired-or-cancelled" -> null
                        else -> AI_PROVIDER_FAILURE
                    }
                    detail.startsWith("createdAt=") && field("state", "failed") -> AI_REQUEST_FAILED
                    detail.startsWith("createdAt=") && field("state", "unknown") -> AI_OUTCOME_UNKNOWN
                    detail in setOf("outbox-delivery-save-failed", "outbox-expiry-save-failed", "outbox-handoff-refusal-save-failed") -> AI_OUTBOX_SAVE_FAILED
                    detail == "selected-tool-observer-failed" -> AI_TOOL_OBSERVER_FAILED
                    else -> null
                }
                "UI" -> UI_EXCEPTION.takeIf { detail.startsWith("failure=") }
                else -> null
            }
        }
    }
}
internal data class DiagnosticIncidentCount(val kind: DiagnosticIncidentKind, val first: Long, val last: Long,
                                            val count: Long, val firstBuild: Int, val lastBuild: Int)
internal class DiagnosticIncidentJournal(saved: String? = null, private val appOwned: Boolean = false) {
    private val counts = linkedMapOf<DiagnosticIncidentKind, DiagnosticIncidentCount>()
    // Service-local observation baseline. A new service may re-observe a state;
    // this is not evidence of a new independent incident or successful recovery.
    private val stateBaseline = mutableMapOf<String, Set<DiagnosticIncidentKind>>()
    private var since = 0L
    private var priorLoss = false
    private var origin = "new-or-upgraded"
    init {
        if (saved != null) {
            val restored = runCatching {
                val root = JSONObject(saved)
                require(root.getInt("schema") == 1)
                since = root.getLong("since")
                require(since >= 0)
                priorLoss = root.getBoolean("priorLoss")
                val array = root.getJSONArray("counts")
                require(array.length() <= DiagnosticIncidentKind.entries.size)
                for (i in 0 until array.length()) {
                    val row = array.getJSONObject(i)
                    val kind = DiagnosticIncidentKind.valueOf(row.getString("kind"))
                    val first = row.getLong("first"); val last = row.getLong("last"); val count = row.getLong("count")
                    require(first > 0 && last > 0 && count > 0 && kind !in counts && kind.appOwned == appOwned)
                    counts[kind] = DiagnosticIncidentCount(kind, first, last, count, row.getInt("firstBuild"), row.getInt("lastBuild"))
                }
                origin = "restored"
            }
            if (restored.isFailure) {
                counts.clear(); since = 0L; priorLoss = true; origin = "restore-invalid"
            }
        }
    }
    fun observe(at: Long, category: String, detail: String, build: Int, snapshot: Boolean = false) {
        check(!appOwned)
        if (since == 0L) since = at
        val states = if (snapshot) DiagnosticIncidentKind.stateKinds(category, detail) else null
        if (states != null) {
            val previous = stateBaseline.put(category, states).orEmpty()
            (states - previous).forEach { count(it, at, build) }
            return
        }
        val kind = DiagnosticIncidentKind.classify(category, detail) ?: return
        count(kind, at, build)
    }
    /** App-level producers record terminal boundaries, not service snapshots. */
    fun recordApp(at: Long, kind: DiagnosticIncidentKind, build: Int) {
        require(appOwned && kind.appOwned)
        if (since == 0L) since = at
        count(kind, at, build)
    }
    fun noteLoss() { priorLoss = true }
    private fun count(kind: DiagnosticIncidentKind, at: Long, build: Int) {
        val previous = counts[kind]
        counts[kind] = if (previous == null) DiagnosticIncidentCount(kind, at, at, 1L, build, build)
            else previous.copy(last = at, count = if (previous.count == Long.MAX_VALUE) Long.MAX_VALUE else previous.count + 1L, lastBuild = build)
    }
    fun clear() { counts.clear(); stateBaseline.clear(); since = 0L; priorLoss = false; origin = "cleared" }
    fun json(): String = JSONObject().put("schema", 1).put("since", since).put("priorLoss", priorLoss)
        .put("counts", JSONArray().also { array -> counts.values.forEach { r ->
            array.put(JSONObject().put("kind", r.kind.name).put("first", r.first).put("last", r.last)
                .put("count", r.count).put("firstBuild", r.firstBuild).put("lastBuild", r.lastBuild))
        } }).toString()
    // Distinct owners persist disjoint kinds. Export one bounded index, with
    // separate coverage starts rather than pretending the service observed
    // app-only operations (including updates while the service is absent).
    fun export(appHistory: DiagnosticIncidentJournal? = null): String = buildString {
        require(!appOwned && (appHistory == null || appHistory.appOwned))
        val combined = counts.values + (appHistory?.counts?.values ?: emptyList())
        appendLine(START)
        val appScope = appHistory?.let { " appSince=${it.since} appOrigin=${it.origin} appPriorLoss=${it.priorLoss}" }.orEmpty()
        appendLine("coverage=allowlisted-event-observations origin=$origin since=$since priorLoss=$priorLoss types=${combined.size} supportedTypes=${DiagnosticIncidentKind.entries.size} recovery=unknown$appScope")
        combined.sortedByDescending { it.last }.forEach { r ->
            appendLine("incident=${r.kind.name} node=${r.kind.node} first=${r.first} last=${r.last} count=${r.count} firstBuild=${r.firstBuild} lastBuild=${r.lastBuild} countMode=${r.kind.countMode}")
        }
        appendLine(END)
    }
    data class View(val block: String, val since: Long, val priorLoss: Boolean, val rows: List<DiagnosticIncidentCount>,
                    val appSince: Long? = null, val appPriorLoss: Boolean = false)
    companion object {
        const val START = "[Nexus retained problem observations v1]"
        const val END = "[Nexus retained problem observations end]"
        private val meta = Regex("""coverage=allowlisted-event-observations origin=(?:restored|new-or-upgraded|restore-invalid|cleared) since=(\d+) priorLoss=(true|false) types=(\d+) supportedTypes=(\d+) recovery=unknown(?: appSince=(\d+) appOrigin=(?:restored|new-or-upgraded|restore-invalid|cleared) appPriorLoss=(true|false))?""")
        private val row = Regex("""incident=([A-Z_]+) node=([a-z-]+) first=(\d+) last=(\d+) count=(\d+) firstBuild=(\d+) lastBuild=(\d+) countMode=(event|state-entry)""")
        fun readReport(report: String): View? {
            val lines = report.lineSequence().toList()
            val start = lines.indexOf(START)
            val end = lines.indexOf(END)
            if (start < 0 || end <= start + 1 || lines.count { it == START } != 1 || lines.count { it == END } != 1) return null
            val m = meta.matchEntire(lines[start + 1]) ?: return null
            val entries = mutableListOf<DiagnosticIncidentCount>()
            for (line in lines.subList(start + 2, end)) {
                val v = row.matchEntire(line)?.groupValues ?: return null
                val k = DiagnosticIncidentKind.entries.firstOrNull { it.name == v[1] && it.node == v[2] && it.countMode == v[8] } ?: return null
                if (entries.any { it.kind == k }) return null
                entries.add(DiagnosticIncidentCount(k, v[3].toLongOrNull() ?: return null, v[4].toLongOrNull() ?: return null,
                    v[5].toLongOrNull()?.takeIf { it > 0 } ?: return null, v[6].toIntOrNull() ?: return null, v[7].toIntOrNull() ?: return null))
            }
            if (entries.size != m.groupValues[3].toIntOrNull() || m.groupValues[4].toIntOrNull() != DiagnosticIncidentKind.entries.size) return null
            val appSince = m.groupValues[5].toLongOrNull()
            if (entries.any { it.kind.appOwned } && appSince == null) return null
            return View(lines.subList(start, end + 1).joinToString("\n") + "\n", m.groupValues[1].toLongOrNull() ?: return null,
                m.groupValues[2] == "true", entries, appSince, m.groupValues[6] == "true")
        }
    }
}

internal class DiagnosticTrace(context: Context) {
    private val prefs = context.getSharedPreferences("diagnostic-metadata-v1", Context.MODE_PRIVATE)
    private val restored = loadSnapshot(prefs.all)
    private val timeline = restored.timeline
    private val trials = restored.trials
    private val incidents = restored.incidents
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var pending = false
    private val write = Runnable { pending = false; save() }
    // Only the actual service lifecycle owner closes a previous active trial.
    // Random, process-local capture epoch: no device ID, address, account or request ID.
    // A service restart (including a reboot with the same elapsed clock value) gets a new epoch.
    private var nexusCaptureEpoch: String? = null
    fun onServiceStarted() {
        nexusCaptureEpoch = java.util.UUID.randomUUID().toString().replace("-", "")
        if (trials.closeRestoredActive()) save()
    }

    /** Persisted-report readers receive immutable text, never a journal writer
     * or a Handler. Both sections come from one preferences snapshot. */
    data class PersistedReport(val timeline: String, val linkTrials: String)
    private data class Snapshot(val timeline: DiagnosticTimeline, val trials: LinkTrialJournal, val incidents: DiagnosticIncidentJournal)
    companion object {
        // App and service write distinct keys in the existing private diagnostic
        // preferences. No second service writer and no new telemetry store.
        private const val APP_HISTORY_KEY = "app-incident-counts-v1"
        private val appHistoryLock = Any()
        private var appWriteFailed = false
        private fun appHistory(values: Map<String, *>): DiagnosticIncidentJournal =
            DiagnosticIncidentJournal(values[APP_HISTORY_KEY] as? String, appOwned = true).also {
                if (appWriteFailed || (values.containsKey(APP_HISTORY_KEY) && values[APP_HISTORY_KEY] !is String)) it.noteLoss()
            }
        fun recordApp(context: Context, kind: DiagnosticIncidentKind) {
            require(kind.appOwned)
            synchronized(appHistoryLock) {
                // Diagnostic persistence must not change install/operation outcome.
                runCatching {
                    val storage = context.applicationContext.getSharedPreferences("diagnostic-metadata-v1", Context.MODE_PRIVATE)
                    val history = appHistory(storage.all)
                    history.recordApp(System.currentTimeMillis(), kind, BuildConfig.VERSION_CODE)
                    // Terminal boundaries only; no progress-loop disk traffic.
                    if (!storage.edit().putString(APP_HISTORY_KEY, history.json()).commit()) appWriteFailed = true
                }.onFailure { appWriteFailed = true }
            }
        }
        private fun loadSnapshot(values: Map<String, *>): Snapshot {
            val timeline = DiagnosticTimeline(runCatching {
                val saved = JSONArray(values["events"] as? String ?: "[]")
                (maxOf(0, saved.length() - 400) until saved.length()).map { saved.getString(it) }
            }.getOrDefault(emptyList()), dropped = runCatching {
                // A restored window keeps its own loss record; otherwise an
                // incomplete saved report would read as a complete one.
                val saved = JSONObject(values["dropped"] as? String ?: "{}")
                saved.keys().asSequence().associateWith { saved.optInt(it) }
            }.getOrDefault(emptyMap()))
            val trials = LinkTrialJournal(runCatching {
                JSONArray(values["link-trials"] as? String ?: "[]")
            }.getOrDefault(JSONArray()))
            return Snapshot(timeline, trials, DiagnosticIncidentJournal(values["incident-counts-v1"] as? String))
        }

        fun readPersisted(context: Context): PersistedReport {
            return synchronized(appHistoryLock) {
                val values = context.getSharedPreferences("diagnostic-metadata-v1", Context.MODE_PRIVATE).all
                val snapshot = loadSnapshot(values)
                PersistedReport(snapshot.timeline.windowSummary() + "\n" + snapshot.incidents.export(appHistory(values)) + snapshot.timeline.entries().joinToString("\n"),
                    snapshot.trials.export())
            }
        }
    }
    private fun save() { prefs.edit().putString("events", JSONArray(timeline.entries()).toString())
        .putString("dropped", timeline.droppedJson().toString())
        .putString("link-trials", trials.json().toString()).putString("incident-counts-v1", incidents.json()).apply() }
    // Coalesce bursts of state changes into one private metadata write.
    fun event(category: String, detail: String, snapshot: Boolean = false, scope: String = "") {
        val at = System.currentTimeMillis()
        val scopedDetail = NexusTimeline.scopedSnapshot(category, detail, snapshot, nexusCaptureEpoch, scope)
        val added = timeline.add(at, category, scopedDetail, snapshot)
        // Keep the established incident vocabulary and trial data unchanged.
        if (added) incidents.observe(at, category, detail, BuildConfig.VERSION_CODE, snapshot)
        val captured = trials.add(at, category, detail, scope, snapshot)
        if ((added || captured) && !pending) {
            pending = true; main.postDelayed(write, 500L)
        }
    }
    val activeLinkTrial: String? get() = trials.activeCondition
    fun beginLinkTrial(condition: String, scope: String) { trials.begin(condition, System.currentTimeMillis(), scope); flush() }
    fun endLinkTrial() { trials.end(System.currentTimeMillis()); flush() }
    fun flush() { main.removeCallbacks(write); pending = false; save() }
    fun export() = synchronized(appHistoryLock) {
        timeline.windowSummary() + "\n" + incidents.export(appHistory(prefs.all)) + timeline.entries().joinToString("\n")
    }
    /** Same bounded, validated index used by the unified diagnostic report.
     * Read on the service's main thread, without raw logs or new persistence. */
    fun retainedProblemView(): DiagnosticIncidentJournal.View? = synchronized(appHistoryLock) {
        DiagnosticIncidentJournal.readReport(incidents.export(appHistory(prefs.all)))
    }
    fun exportLinkTrials() = trials.export()
    fun exportLinkHistory() = timeline.entries().filter { LinkTrialJournal.relevant(it.substringAfter(" | ").substringBefore(" | ")) }.takeLast(100).joinToString("\n")
    fun clear() {
        main.removeCallbacks(write); pending = false; timeline.clear(); trials.clear(); incidents.clear()
        synchronized(appHistoryLock) {
            val app = DiagnosticIncidentJournal(appOwned = true).apply { clear() }
            prefs.edit().remove("events").remove("dropped").remove("link-trials")
                .putString("incident-counts-v1", incidents.json()).putString(APP_HISTORY_KEY, app.json()).apply()
            appWriteFailed = false
        }
    }
}

/** Report wire structure rather than raw JSON or arbitrary capability names. */
internal object DiagnosticCapabilityShape {
    private val versionPattern = Regex("""[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}""")
    fun describe(payload: ByteArray): String {
        if (payload.size !in 1..8192) return "size-invalid"
        val body = runCatching { JSONObject(payload.toString(Charsets.UTF_8)) }.getOrNull()
            ?: return "json-invalid"
        val type = (body.opt("type") as? Int)?.takeIf { it in 1..3 }?.toString() ?: "invalid"
        val ret = when (val value = body.opt("ret")) {
            null -> "absent"
            "OK", "TEMP_UNAVAILABLE", "UNSUPPORTED_TYPE", "INVALID_REQUEST", "INTERNAL_ERROR" -> value.toString()
            else -> "other"
        }
        val list = body.optJSONArray("capabilities")
        if (list == null) return "type=$type ret=$ret entries=absent"
        if (list.length() > 64) return "type=$type ret=$ret entries=oversize"
        var objects = 0
        var pairs = 0
        var other = 0
        val versions = linkedSetOf<String>()
        fun navVersion(value: Any?) {
            versions.add((value as? String)?.takeIf { versionPattern.matches(it) } ?: "invalid")
        }
        for (i in 0 until list.length()) {
            when (val entry = list.opt(i)) {
                is JSONObject -> {
                    val key = entry.keys().let { if (it.hasNext()) it.next() else "" }
                    if (entry.length() == 1 && entry.opt(key) is String) objects++ else other++
                    if (entry.has("app.navigation.main")) navVersion(entry.opt("app.navigation.main"))
                }
                is JSONArray -> {
                    if (entry.length() == 2 && entry.opt(0) is String && entry.opt(1) is String) pairs++ else other++
                    if (entry.opt(0) == "app.navigation.main") navVersion(entry.opt(1))
                }
                else -> other++
            }
        }
        return "type=$type ret=$ret entries=${list.length()} objects=$objects pairs=$pairs other=$other navVersion=${versions.joinToString(",").ifEmpty { "absent" }}"
    }
}
