// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import com.openrayneo.android.SystemStatusPolicy.Phase
import com.openrayneo.android.SystemStatusPolicy.Status
import kotlinx.coroutines.launch

private data class SystemRow(val id: String, val group: String, val title: String, val status: Status,
                             val detail: String, val route: String, val permitted: Boolean? = null, val needsAction: Boolean = false)
private fun status(phase: Phase, label: String) = Status(phase, label)
private fun SystemRow.attention() = needsAction || status.phase == Phase.ERROR
private fun SystemRow.priority() = when {
    attention() -> 0
    working() -> 1
    status.phase == Phase.WAITING -> 2
    status.phase == Phase.READY -> 3
    else -> 4
}
private fun SystemRow.working() = status.phase in setOf(Phase.ACTIVE, Phase.BUSY)
internal fun deviceConnectionStatus(s: CompanionState) = when {
    !s.available -> status(Phase.UNKNOWN, "서비스 대기")
    s.glasses.link.phase == LinkPhase.FULL && !s.glasses.disconnecting -> when (s.deviceSettings.readback) {
        DeviceReadback.VERIFIED -> status(Phase.READY, "기기 응답 확인")
        DeviceReadback.FAILED -> status(Phase.ERROR, "기기 응답 실패")
        else -> status(Phase.WAITING, "기기 응답 확인 중")
    }
    else -> SystemStatusPolicy.link(s.glasses.link.phase.name, s.glasses.link.reconnectWaiting, s.glasses.disconnecting)
}
internal fun recording(s: CompanionState) = if (!s.available) status(Phase.UNKNOWN, "미확인") else with(s.conversation) {
    SystemStatusPolicy.capture(running, stopping, reprocessing, liveTranscriptOnly, s.alwaysOnResumePending,
        s.audioLevels.coordinatorState().phase.name, mode == ConversationMode.ENROLL)
}
internal fun selectedAiStatus(model: AppModel) = SystemStatusPolicy.selectedAi(
    model.state.available, model.aiLegacy, model.aiConfigured, model.state.agentServer.pollRecent,
    recentAnswer = model.state.phoneAnswer.isNotBlank() &&
        model.state.phoneStatus.startsWith("AI 답변 완료") && !model.state.phoneRunning,
)
private fun rows(model: AppModel, phoneInput: String?): List<SystemRow> {
    val s = model.state; val c = s.conversation; val cfg = model.config
    val linked = s.hasFullLink
    val audio = s.audioLevels.coordinatorState()
    val rec = recording(s)
    val live = c.running && !c.reprocessing && !c.stopping
    val ai = model.aiReady
    val mic = if (linked && s.deviceSettings.loaded) s.deviceSettings.settings.optJSONObject("privacyConfig")?.deviceFlag("mic_switch") else null
    val firmware = if (linked && s.deviceSettings.loaded) s.deviceSettings.settings.optJSONObject("voiceAssistantConfig")?.deviceFlag("voiceWakeup") else null
    val firmwareAI = if (linked && s.deviceSettings.loaded) s.deviceSettings.settings.optJSONObject("voiceAssistantConfig")?.deviceFlag("enabled") else null
    val speech = c.modelReady && model.speechConfigured
    val ambient = cfg.optBoolean("ambientWakeEnabled")
    val fast = cfg.optBoolean("fastRealtimeHints")
    val native = cfg.optBoolean("nativeAutoAnswer")
    val hearing = live && (c.source == ConversationSource.ALWAYS_ON || c.source == ConversationSource.REALTIME && fast)
    val updates = model.updateCheck
    val off = status(Phase.OFF, "꺼짐")
    val unknown = status(Phase.UNKNOWN, "미확인")
    fun active(on: Boolean) = SystemStatusPolicy.activity(on)
    fun allowed(on: Boolean, ready: Boolean, running: Boolean = false, blocked: Boolean = false): Status = when {
        !on -> off
        blocked -> status(Phase.BLOCKED, "일시 제한")
        running -> status(Phase.ACTIVE, "작동 중")
        !ready -> status(Phase.WAITING, "조건 대기")
        else -> status(Phase.READY, "켜짐")
    }
    return buildList {
        fun addRow(id: String, g: String, title: String, st: Status, detail: String, route: String, permit: Boolean? = null, needsAction: Boolean = false) {
            // Service-backed rows must never claim off/ready from a default disconnected snapshot.
            add(SystemRow(id, g, title, if (!s.available && g != "유지관리" && title != "휴대폰 마이크") unknown else st,
                if (!s.available && g != "유지관리" && title != "휴대폰 마이크") "서비스 상태 확인 대기" else detail, route, permit, s.available && needsAction))
        }
        addRow("link","기기", "안경 연결", deviceConnectionStatus(s), if (linked) {
            val battery = if (s.deviceSettings.loaded) s.deviceSettings.status.deviceInt("battery")?.takeIf { it in 0..100 } else null
            "BLE·SPP 연결 · " + s.deviceSettings.readback.label + if (battery != null) " · 배터리 $battery%" else ""
        } else when {
            !model.bluetoothAllowed -> "근처 기기 권한 필요"
            s.glasses.link.phase == LinkPhase.BLE_ONLY -> "SPP 연결 미완료 · 음성 및 HUD 사용 불가"
            s.glasses.link.reconnectWaiting -> "동일 안경 자동 재연결 대기"
            else -> "블루투스 연결 상태"
        }, "device", needsAction = !model.bluetoothAllowed || s.glasses.link.phase == LinkPhase.BLE_ONLY)
        addRow("glasses-mic","기기", "안경 마이크 설정", when (mic) { true -> status(Phase.READY,"켜짐"); false -> off; null -> unknown }, "기기 보고값 · 실제 음성 수신과 별도", "device-settings", mic)
        addRow("hud","기기", "안경 화면", when {
            !linked -> unknown
            s.glasses.error != null -> status(Phase.ERROR,"오류")
            s.glasses.ownership == DisplayOwnership.YIELDED -> status(Phase.BLOCKED,"표시 양보")
            s.glasses.session?.phase == PagePhase.READY -> status(Phase.READY,"세션 준비")
            s.glasses.session != null -> status(Phase.BUSY,"전환 중")
            else -> status(Phase.READY,"유휴")
        }, "휴대폰의 전송 세션 기준 · 실표시는 별도", "display-controls")
        addRow("glasses-audio","음성·기록", "안경 음성 수신", when(audio.phase) {
            AudioPhase.RECEIVING -> status(Phase.ACTIVE,"수신 중")
            AudioPhase.WAITING_PACKET, AudioPhase.WAITING_PCM -> status(Phase.WAITING,"수신 대기")
            AudioPhase.STALLED -> status(Phase.BLOCKED,"수신 중단")
            AudioPhase.FAILED -> status(Phase.ERROR,"오류")
            AudioPhase.STOPPED -> off
        }, when(audio.phase) {
            AudioPhase.WAITING_PACKET -> "첫 오디오 패킷 대기"
            AudioPhase.WAITING_PCM -> "패킷 수신됨 · PCM 디코딩 대기"
            AudioPhase.STALLED -> "최근 3초간 PCM 미수신"
            AudioPhase.FAILED -> "오디오 디코더 오류 · 진단에서 확인"
            else -> "최근 PCM 기준 · 실제 발화 여부와 별도"
        }, "diagnostics", needsAction = audio.phase == AudioPhase.STALLED)
        addRow("phone-mic","음성·기록", "휴대폰 마이크", if(phoneInput == null) off else status(if(phoneInput == "마이크 입력 중") Phase.ACTIVE else Phase.BUSY, phoneInput), "직접 음성 질문 입력 · 자동 전송 없음", "ai")
        addRow("recording","음성·기록", "기록", rec, when {
            c.reprocessing -> "저장된 원본 재처리 · 새 녹음 아님"
            live -> c.mode.title + " · " + if(c.liveTranscriptOnly) "원본 미보존" else if(c.mode == ConversationMode.ENROLL) "목소리 등록" else "원본 보존 설정"
            else -> "직접 시작한 기록만 실행"
        }, "records")
        addRow("asr-config","음성·기록", "음성 인식 설정", if(model.speechConfigured) status(Phase.READY,"설정됨") else status(Phase.BLOCKED,"설정 필요"), "모델 확보 또는 외부 설정 · 인식 성공과 별도", "voice-asr", needsAction = !model.speechConfigured)
        addRow("speaker-engine","음성·기록", "기록·화자 엔진", if(c.modelReady) status(Phase.READY,"초기화 완료") else if(c.error != null) status(Phase.ERROR,"초기화 실패") else status(Phase.WAITING,"초기화 대기"), "실제 화자 식별 품질은 별도", "voice-profiles")
        addRow("record-summary","음성·기록", "기록 요약", if(c.summarizing) status(Phase.ACTIVE,"요약 중") else off, "저장된 기록 처리", "records")
        if (c.recovery.needsAttention) addRow("record-archive","음성·기록", "기록 보관", SystemStatusPolicy.archive(c.recovery), c.recovery.notice(), "records")
        addRow("tts","음성·기록", "음성 출력", active(s.speechPlaying), "휴대폰 오디오 경로", "voice-settings")
        addRow("ai-provider","AI·기억", "AI 연결", selectedAiStatus(model), model.aiStatus, "model", model.aiConfigured, !ai)
        addRow("ai-task","AI·기억", "AI 질문·업무", s.aiQuestionStatus,
            "휴대폰에서 관측한 요청 상태 · 실제 안경 출력과 별도", "ai")
        addRow("firmware-ai","AI·기억", "안경 AI 자체 활성화", when (firmwareAI) {
            true -> status(Phase.READY,"기기 설정 켜짐"); false -> off; null -> unknown
        }, "펌웨어 보고값 · 실제 호출과 별도", "korean-wake", firmwareAI, firmwareAI == false)
        addRow("native-wake","AI·기억", "기본 AI 호출", allowed(native, linked && speech && s.nativeWakeObserved && mic == true && firmware == true && firmwareAI == true,
            live && c.source == ConversationSource.NATIVE && speech && s.nativeWakeObserved, mic == false || firmware == false || firmwareAI == false),
            "현재 연결의 이벤트: " + s.nativeWakeStatus, "korean-wake", native)
        addRow("korean-wake","AI·기억", "한국어 호출", when {
            s.wakePending -> status(Phase.BUSY,"준비 중")
            s.wakeActive -> status(Phase.ACTIVE,"호출 듣는 중")
            else -> allowed(ambient, linked && speech && ai && hearing, false, mic == false)
        }, "명시 호출 또는 기록 중 감지", "korean-wake", ambient)
        addRow("realtime-hint","AI·기억", "실시간 힌트", allowed(fast, linked && speech && ai && live && c.source == ConversationSource.REALTIME && audio.phase == AudioPhase.RECEIVING,
            false, s.focusMode || !s.appNotificationsEnabled || mic == false), "활성 설정 · 실제 힌트 생성은 별도", "feature-controls", fast)
        addRow("memory-suggest","AI·기억", "기억 추천", allowed(cfg.optBoolean("memorySuggestOnSend"), !s.migration.busy, blocked = s.migration.busy), "질문 작성 시 기기 내 검색", "feature-controls", cfg.optBoolean("memorySuggestOnSend"))
        addRow("chat-continuity","AI·기억", "대화 이어가기", if(s.chatContinuityError.isNotBlank()) status(Phase.ERROR,"오류") else allowed(s.chatContinuity.enabled, ai, s.chatContinuityBusy), "일반 대화 맥락 저장", "ai", s.chatContinuity.enabled)
        if (s.outboxRecovery.needsAttention) addRow("outbox","AI·기억", "AI 작업 대기열", SystemStatusPolicy.outbox(s.outboxRecovery), s.outboxRecovery.notice(), "ai")
        addRow("pc-link","업무", "PC 연결", if(s.computerConnected) status(Phase.READY,"연결됨") else status(Phase.OFF,"미연결"), "Codex 연결", "computer")
        addRow("pc-task","업무", "PC 작업", active(s.computerRunning), "PC 작업 처리", "ai")
        val pending = s.aiApprovalCount
        addRow("approval","업무", "작업 승인", if(pending > 0) status(Phase.WAITING,"${pending}건 대기") else off, "명시적 확인 필요", "ai-work", needsAction = pending > 0)
        if (s.aiActiveToolCount > 0 || s.aiAttentionCount > 0)
            addRow("ai-work","업무", "AI 작업 관리", if (s.aiActiveToolCount > 0) status(Phase.ACTIVE, "${s.aiActiveToolCount}건 실행 중")
                else status(Phase.WAITING, "${s.aiAttentionCount}건 대기·재확인"),
                "실행 ${s.aiActiveToolCount}건 · 대기·재확인 ${s.aiAttentionCount}건 · 실제 효과 별도 확인",
                "ai-work", needsAction = s.aiAttentionCount > 0)
        val caption = s.realtimeCaptionStatus
        addRow("caption","번역·도구", "실시간 자막", caption, when {
            s.realtimeCaptionActive && s.mediaCaption.busy -> s.mediaCaption.detail + " · 확정 인식 및 실제 안경 표시 별도 확인"
            s.realtimeCaptionActive -> s.realtimeCaptionLabel
            caption.phase == Phase.ERROR -> s.mediaCaption.detail
            else -> "안경 마이크·YouTube·재생음 / 원문·번역"
        }, s.captionWorkspace, needsAction = s.captionNeedsAudioCheck)
        val selectedNav = s.navigationEntries.firstOrNull { it.key == s.glasses.navigation.key }
        val navPage = s.glasses.session?.takeIf { it.mode == PageMode.NAVIGATION && it.phase == PagePhase.READY }
        val nav = SystemStatusPolicy.navigation(
            available = s.available, nativeClosePending = s.glasses.nativeNavigationClosePending,
            nativeOwned = s.glasses.intent == DisplayIntent.NativeNavigation, nativeRoutePending = s.nativeRoutePending,
            nativeCheckPending = s.nativeStartTestPending, feedSwitchPending = s.navigationSwitchPending,
            feedEnabled = s.glasses.navigation.enabled, notificationAllowed = model.notificationAllowed,
            listenerConnected = s.notificationConnected, linked = linked, instructionPresent = selectedNav?.safeInstruction != null,
            pageReady = navPage != null, writeMatched = navPage != null && navPage.writtenContent == navPage.content,
        )
        addRow("navigation","번역·도구", "길 안내", nav.status, when {
            nav.native -> "순정 내비 · 휴대폰에서 관측한 세션 상태 · 실물 화면 별도 확인"
            s.navigationSwitchStatus.isNotBlank() -> s.navigationSwitchStatus
            s.glasses.navigation.enabled -> s.navigationStatus + " · 실물 화면 별도 확인"
            else -> "순정 지도 또는 네이버지도 알림 연동"
        }, "navigation", needsAction = nav.needsAction)
        addRow("teleprompter","번역·도구", "프롬프터", when {
            s.teleprompter.busy -> status(Phase.BUSY,"전송 중")
            s.teleprompter.active != null && s.teleprompter.paused -> status(Phase.BLOCKED,"일시정지")
            s.teleprompter.active != null -> status(Phase.ACTIVE,"세션 실행")
            else -> off
        }, "원고 전송 상태", "teleprompter")
        addRow("timer","번역·도구", "타이머", active(s.timerRunning), "휴대폰 타이머", "local-clock")
        addRow("stopwatch","번역·도구", "스톱워치", active(s.stopwatchRunning), "휴대폰 시간 측정", "local-clock")
        addRow("focus","자동 기능", "집중 모드", allowed(s.focusMode,true), "자동 알림·힌트 제한", "feature-controls", s.focusMode)
        val forwarding = model.phoneNotificationSetup()
        val forwardingConfigured = forwarding.enabled && forwarding.eligibleCount > 0
        val phoneOutput = s.appNotificationsEnabled && forwardingConfigured
        val missingApps = forwarding.enabled && forwarding.eligibleCount == 0 && s.appNotificationsEnabled
        addRow("notifications","자동 기능", "휴대폰 알림", if (missingApps) status(Phase.WAITING, "전달 앱 선택 필요")
            else allowed(phoneOutput, linked && model.notificationAllowed && s.notificationConnected, blocked = s.focusMode), when {
            !s.appNotificationsEnabled -> "안경 알림 출력 꺼짐"
            forwarding.eligibleCount == 0 -> "전달 허용 앱 없음"
            !forwarding.enabled -> "휴대폰 알림 전달 꺼짐"
            s.focusMode -> "집중 모드에서 전달 제한"
            !model.notificationAllowed -> "알림 접근 권한 필요"
            !linked -> "안경 연결 대기"
            !s.notificationConnected -> "알림 리스너 연결 대기"
            else -> "허용 앱 ${forwarding.eligibleCount}개 · 실제 전달 미확인"
        }, "phone-notifications", phoneOutput, missingApps || (phoneOutput && !s.focusMode && linked &&
            (!model.notificationAllowed || s.notificationReadPhase == NotificationReadPhase.FAILED)))
        addRow("foreground-service","자동 기능", "백그라운드 서비스", active(s.foregroundService), "Android 지속 알림 서비스", "device")
        addRow("record-sync","자동 기능", "기록 동기화", when {
            s.recordSync.failure != null && !s.recordSync.enabled -> status(Phase.ERROR,"연결 오류")
            s.recordSync.failure != null || s.recordSync.exchangeFailed || s.recordSync.audioTransferFailed -> status(Phase.BLOCKED,"일부 오류")
            else -> allowed(s.recordSync.enabled,true)
        }, "연결 서버 활성 여부 · 전송 성공 별도", "agent-api", s.recordSync.enabled)
        addRow("translation-model","유지관리", "번역 모델 준비", if(s.mediaTranslation.preparing || s.offlinePreparing) status(Phase.BUSY,"준비 중") else off, "필요할 때 내장 모델 준비", "captions")
        addRow("migration","유지관리", "기록 이전", if(!s.available) unknown else if(s.migration.busy) status(Phase.BUSY,"이전 중") else if(s.migration.previewFailed || s.migration.failed > 0) status(Phase.ERROR,"이전 실패") else off, "기존 앱 기록 가져오기", "record-migration")
        if (model.error != null) addRow("app-ui", "유지관리", "앱 상태", status(Phase.ERROR,"오류"), "앱 오류 정보 있음", "diagnostics")
        if(AppUpdate.supported) addRow("update","유지관리", "앱 업데이트", when {
            AppUpdateInstall.state.busy -> status(Phase.BUSY, AppUpdateInstall.view.headline)
            AppUpdateInstall.stage == UpdateInstallStage.INSTALLED -> status(Phase.READY, "설치 완료")
            AppUpdateInstall.stage == UpdateInstallStage.FAILED -> status(Phase.ERROR, "설치 실패")
            AppUpdateInstall.stage == UpdateInstallStage.INTERRUPTED -> status(Phase.WAITING, "설치 결과 미확인")
            updates.downloading -> status(Phase.BUSY, "다운로드·검증")
            updates.checking -> status(Phase.BUSY,"확인 중")
            updates.error.isNotBlank() -> status(Phase.ERROR,"확인 실패")
            updates.downloadFailed -> status(Phase.ERROR,"다운로드 실패")
            updates.candidate != null -> status(Phase.READY,"새 버전 있음")
            else -> status(Phase.READY,"대기")
        }, when {
            AppUpdateInstall.state.busy && AppUpdateInstall.view.detail.isNotBlank() -> AppUpdateInstall.view.detail
            updates.downloading && updates.downloadTotal > 0 -> "전송 ${(updates.downloadProgress * 100 / updates.downloadTotal).coerceIn(0,100)}% · 복원 별도"
            else -> "서명 검증 후 사용자 승인"
        }, "app-update")
    }
}

/** One read-only projection for the visual monitor and the default clipboard report.
 * These are phone-side observations, not peer acknowledgement or physical success.
 * No raw messages, transcript, model credentials or user-entered labels are exported. */

private data class NexusPath(val id: String, val label: String, val nodes: List<String>)
private val nexusPaths = listOf(
    NexusPath("voice-ai", "안경 AI 질문", listOf("link", "glasses-mic", "glasses-audio", "asr-config", "ai-provider", "ai-task", "hud")),
    NexusPath("phone-ai", "휴대폰 AI 질문", listOf("phone-mic", "asr-config", "ai-provider", "ai-task", "chat-continuity")),
    NexusPath("caption", "안경 자막", listOf("link", "glasses-audio", "asr-config", "caption", "hud")),
    NexusPath("records", "안경 음성 기록", listOf("link", "glasses-audio", "speaker-engine", "recording", "record-summary")),
    NexusPath("nav-feed", "알림 기반 길 안내", listOf("link", "notifications", "navigation", "hud")),
    NexusPath("pc", "PC 작업", listOf("pc-link", "pc-task"))
)
// Existing conditional reference paths, explicitly associated with the feature
// they describe. These are view associations, not new runtime dependencies.
private val nexusFeatureReferencePaths = mapOf(
    "U01" to listOf("nav-feed"),
    "U02" to listOf("caption"),
    "U05" to listOf("voice-ai", "phone-ai"),
    "U07" to listOf("records"),
    "U19" to listOf("pc")
)

private data class NexusSnapshot(val rows: List<SystemRow>, val issues: List<NexusIssue>,
                                 val available: Boolean, val capturedAt: Long, val boundaries: List<NexusBoundaries.Observation>,
                                 val resources: List<NexusResources.Observation>) {
    fun row(id: String) = rows.firstOrNull { it.id == id }
    fun export(): String = buildString {
        appendLine("[Nexus current issues v1]")
        appendLine("capturedAt=$capturedAt capture=best-effort serviceAvailable=$available rows=${rows.size} issues=${issues.size} coverage=registered-current-status-only historyCoverage=separate physicalHud=unobserved")
        issues.forEach { issue ->
            val r = row(issue.nodeId)
            appendLine("issue=${issue.id} node=${issue.nodeId} kind=${issue.kind} reason=${issue.reason} phase=${r?.status?.phase ?: Phase.UNKNOWN} permitted=${r?.permitted ?: "n/a"}" + if (issue.facts.isBlank()) "" else " ${issue.facts}")
        }
        appendLine("[Nexus status node index]")
        rows.forEach { r ->
            appendLine("node=${r.id} feature=${r.group}/${r.title} phase=${r.status.phase} permitted=${r.permitted ?: "n/a"} attention=${r.attention()}")
        }
        appendLine("[Nexus reference paths — conditional, not observed transport edges]")
        nexusPaths.forEach { p ->
            appendLine("path=${p.id} nodes=${p.nodes.joinToString(">")} observedEdges=unknown")
        }
        appendLine("Nexus issue index end: issues=${issues.size} rows=${rows.size}")
        append(NexusFeatureCatalog.export(rows.map { it.id }.toSet()))
        append(NexusBoundaries.export(boundaries, capturedAt))
        append(NexusResources.export(resources, capturedAt))
    }
}
private fun nexusSnapshot(model: AppModel, phoneInput: String?): NexusSnapshot {
    val data = rows(model, phoneInput)
    val s = model.state
    val issues = buildList<NexusIssue> {
        // facts are fixed keys and typed counts/booleans, never user content or error prose.
        fun addIssue(node: String, kind: NexusKind, reason: String, label: String, facts: String = "") {
            add(NexusIssue("$node.$reason", node, kind, reason, label, facts))
        }
        // Independent conditions: the first blocked prerequisite must not hide
        // a second one. These are observations, not causal dependency verdicts.
        if (s.available) {
            val archive = s.conversation.recovery
            val outbox = s.outboxRecovery
            addAll(NexusCurrentIssues.evaluate(NexusCurrentIssues.Input(
                sync = NexusCurrentIssues.Endpoint(s.recordSync.enabled, s.recordSync.failure),
                agent = NexusCurrentIssues.Endpoint(s.agentServer.enabled, s.agentServer.failure),
                exchangeFailed = s.recordSync.exchangeFailed, audioTransferFailed = s.recordSync.audioTransferFailed,
                archive = NexusCurrentIssues.Archive(archive.keyUnavailable, archive.quarantined.size, archive.unreadable.size, archive.recovered.size),
                outbox = NexusCurrentIssues.Outbox(outbox.keyUnavailable, outbox.quarantined.size, outbox.unreadable, outbox.recovered, outbox.skippedRows),
                migrationPreviewFailed = s.migration.previewFailed, migrationFailed = s.migration.failed,
                linked = s.hasFullLink, readback = s.deviceSettings.readback.name, clockSent = s.deviceSettings.initialization.clockSent,
                audioActive = s.audioLevels.active, audioDropped = s.audioLevels.dropped,
                mediaCurrent = s.mediaCaption.id != null, mediaDropped = s.mediaCaption.dropped,
                navigationClosePending = s.glasses.nativeNavigationClosePending, mediaInterrupted = s.glasses.mediaSubtitleInterrupted,
                mediaError = s.mediaCaption.phase == MediaCapturePhase.ERROR, hudError = s.glasses.error != null,
                recordError = s.conversation.error != null, chatError = s.chatContinuityError.isNotBlank()
            )))
            addAll(NexusCurrentIssues.evaluateGuards(NexusCurrentIssues.Guards(
                linked = s.hasFullLink, readback = s.deviceSettings.readback.name,
                audioPhase = s.audioLevels.coordinatorState().phase.name,
                navigationEnabled = s.glasses.navigation.enabled, notificationsEnabled = s.appNotificationsEnabled && model.phoneNotificationSetup().let { it.enabled && it.eligibleCount > 0 },
                focused = s.focusMode, notificationAllowed = model.notificationAllowed, listenerConnected = s.notificationConnected,
                captionAudioCheck = s.captionNeedsAudioCheck, mediaSamples = s.mediaCaption.samples.toLong(),
                approvals = s.aiApprovalCount, attention = s.aiAttentionCount
            )))
        }
        if (AppUpdate.supported) {
            if (AppUpdateInstall.stage == UpdateInstallStage.INTERRUPTED) addIssue("update", NexusKind.ACTION_REQUIRED, "INSTALL_INTERRUPTED", "설치 결과 미확인 · 이전 세션 중단")
            if (AppUpdateInstall.stage == UpdateInstallStage.CONFIRMING) addIssue("update", NexusKind.ACTION_REQUIRED, "INSTALL_CONFIRMATION", "Android 설치 확인 대기")
            if (AppUpdateInstall.stage == UpdateInstallStage.FAILED) addIssue("update", NexusKind.ERROR, "INSTALL_FAILED", "설치 실패")
            if (model.updateCheck.error.isNotBlank()) addIssue("update", NexusKind.ERROR, "UPDATE_CHECK_FAILED", "업데이트 확인 오류 정보 있음")
            if (model.updateCheck.downloadFailed) addIssue("update", NexusKind.ERROR, "UPDATE_DOWNLOAD_FAILED", "다운로드·검증 실패")
        }
        for (r in data) {
            val kind = when {
                r.status.phase == Phase.ERROR -> NexusKind.ERROR
                r.status.phase == Phase.UNKNOWN -> NexusKind.OBSERVATION_GAP
                r.status.phase == Phase.BLOCKED -> NexusKind.RESTRICTION
                r.attention() -> NexusKind.ACTION_REQUIRED
                else -> null
            } ?: continue
            if (any { it.nodeId == r.id && it.kind == kind }) continue
            val reason = when {
                r.status.phase == Phase.UNKNOWN && !s.available -> "SERVICE_UNAVAILABLE"
                r.id == "link" && !model.bluetoothAllowed -> "BLUETOOTH_PERMISSION"
                r.id == "link" && s.glasses.link.phase == LinkPhase.BLE_ONLY -> "SPP_INCOMPLETE"
                r.id == "link" && s.deviceSettings.readback == DeviceReadback.FAILED -> "DEVICE_READBACK_FAILED"
                r.id == "hud" && s.glasses.error != null -> "HUD_ERROR_PRESENT"
                r.id == "hud" && s.glasses.ownership == DisplayOwnership.YIELDED -> "HUD_OWNERSHIP_YIELDED"
                r.id == "glasses-audio" && s.audioLevels.coordinatorState().phase == AudioPhase.STALLED -> "PCM_STALLED"
                r.id == "glasses-audio" && s.audioLevels.coordinatorState().phase == AudioPhase.FAILED -> "AUDIO_DECODER_FAILED"
                r.id == "asr-config" && !model.speechConfigured -> "ASR_SETUP_REQUIRED"
                r.id == "ai-provider" && !model.aiConfigured -> "AI_SETUP_REQUIRED"
                r.id == "firmware-ai" && r.permitted == false -> "FIRMWARE_AI_DISABLED"
                r.id == "approval" -> "APPROVAL_PENDING"
                r.id == "caption" && s.captionNeedsAudioCheck -> "CAPTION_AUDIO_CHECK"
                r.id == "navigation" && r.status.phase == Phase.BLOCKED && !model.notificationAllowed -> "NOTIFICATION_PERMISSION"
                r.id == "navigation" && r.status.phase == Phase.BLOCKED && !s.notificationConnected -> "NOTIFICATION_LISTENER_UNAVAILABLE"
                r.id == "navigation" && r.status.phase == Phase.BLOCKED && !s.hasFullLink -> "LINK_NOT_FULL"
                r.id == "notifications" && r.status.label == "전달 앱 선택 필요" -> "NOTIFICATION_APP_SELECTION_REQUIRED"
                r.id == "notifications" && s.focusMode -> "FOCUS_POLICY"
                r.id == "notifications" && !model.notificationAllowed -> "NOTIFICATION_PERMISSION"
                r.id == "notifications" && !s.notificationConnected -> "NOTIFICATION_LISTENER_UNAVAILABLE"
                r.id == "teleprompter" && s.teleprompter.paused -> "USER_OR_SESSION_PAUSE"
                r.id == "chat-continuity" && s.chatContinuityError.isNotBlank() -> "CHAT_CONTINUITY_ERROR"
                r.id == "app-ui" -> "APP_ERROR_PRESENT"
                r.id == "update" && AppUpdateInstall.stage == UpdateInstallStage.FAILED -> "INSTALL_FAILED"
                r.id == "update" && model.updateCheck.error.isNotBlank() -> "UPDATE_CHECK_FAILED"
                else -> "STATUS_${r.status.phase.name}"
            }
            addIssue(r.id, kind, reason, r.status.label)
        }
        // Errors already represented by raw booleans can be masked by a ready/active
        // row. Keep those observations visible without assigning an unproved cause.
        if (s.available) {
            if (s.glasses.link.lastFailure != null && none { it.nodeId == "link" && it.kind == NexusKind.ERROR })
                addIssue("link", NexusKind.ACTION_REQUIRED, "LINK_FAILURE_RETAINED", "최근 연결 실패 정보 있음")
        }
    }.distinctBy { it.id }
    val g = s.glasses
    val audio = s.audioLevels
    val media = s.mediaCaption
    val page = g.session
    val boundaryFacts = NexusBoundaries.Input(
        available = s.available, linkPhase = g.link.phase.name, disconnecting = g.disconnecting,
        bluetoothAllowed = model.bluetoothAllowed, readback = s.deviceSettings.readback.name,
        audioActive = audio.active, audioPhase = audio.coordinatorState().phase.name,
        audioPackets = audio.receivedPackets, audioSamples = audio.samples, audioDropped = audio.dropped,
        mediaPhase = media.phase.name, mediaSession = media.id != null, mediaSamples = media.samples,
        mediaNonzero = media.heardNonzero, mediaDropped = media.dropped, mediaFinals = s.mediaFinalCount,
        hudYielded = g.ownership == DisplayOwnership.YIELDED, hudError = g.error != null,
        pagePhase = page?.phase?.name, pagePaused = page?.nativePaused == true,
        pageWritten = page != null && page.writtenContent == page.content,
        navigationEnabled = g.navigation.enabled, notificationAllowed = model.notificationAllowed,
        listenerConnected = s.notificationConnected,
        instructionPresent = s.navigationEntries.firstOrNull { it.key == g.navigation.key }?.safeInstruction != null
    )
    // Only existing read-only service getters and admission predicates. Never
    // call start/stop, refreshRecorder, or claim the private audioOwner lease.
    val service = if (s.available) runCatching { model.service() }.getOrNull() else null
    val voice = runCatching { service?.voiceTransport }.getOrNull()
    val recorder = s.deviceSettings.initialization.recorder
    val c = s.conversation
    val resourceFacts = NexusResources.Input(
        available = s.available, linked = s.hasFullLink && model.bluetoothAllowed,
        voiceSource = voice?.source?.name, nativeActive = voice?.nativeActive, peerOpen = voice?.peerVoiceOpen,
        pagePresent = page != null, pageAudio = page?.receivesGlassesAudio == true,
        pagePaused = page?.nativePaused == true, pageClosing = page?.phase == PagePhase.CLOSING,
        decoderActive = audio.active, recorder = recorder.name, recorderOccupied = recorder.occupied,
        phoneInput = when (phoneInput) { null -> "NONE"; "마이크 입력 중" -> "CAPTURING"; else -> "PROCESSING" },
        recordRunning = c.running, recordStopping = c.stopping, recordReplay = c.reprocessing,
        recordResume = s.alwaysOnResumePending, translator = s.translationActive,
        media = media.busy, wake = s.wakeActive, wakePending = s.wakePending, mobileAi = s.phoneRunning,
        voiceAi = s.voiceAiPending || s.assistantQuestion?.fromVoice == true, computerAi = s.computerRunning,
        tts = s.speechPlaying, yielded = g.ownership == DisplayOwnership.YIELDED,
        hudIntent = when (g.intent) {
            DisplayIntent.Idle -> "Idle"
            DisplayIntent.PromptStandby -> "PromptStandby"
            DisplayIntent.BlankPrompt -> "BlankPrompt"
            DisplayIntent.Navigation -> "Navigation"
            DisplayIntent.NativeNavigation -> "NativeNavigation"
            DisplayIntent.Translation -> "Translation"
            is DisplayIntent.Answer -> "Answer"
        }, hudError = g.error != null,
        recordConflict = s.recordingConflictRoute,
        uiModelSwitch = model.aiSwitchAllowed,
        serviceModelSwitch = runCatching { service?.canSwitchAiModel() }.getOrNull()
    )
    return NexusSnapshot(data, issues, s.available, System.currentTimeMillis(),
        NexusBoundaries.evaluate(boundaryFacts), NexusResources.evaluate(resourceFacts))
}


/** One-hop topology for the selected feature. Full catalog is searchable;
 * don't squeeze 51 nodes onto one phone screen. Use the same issue projection
 * as the report, never infer downstream failure from a design dependency. */
/** Stable design-only layering; unresolvable future nodes remain visible in a final lane. */
private fun nexusDesignLayers(features: List<NexusFeatureCatalog.Feature>): List<List<NexusFeatureCatalog.Feature>> {
    // Fixed visual ordering for the current 51-node catalog. Measured against
    // the orthogonal connector geometry, not inferred runtime dependencies.
    // Keep B01..B09 in roadmap order; order later columns to reduce crossings
    // and collinear overlaps. Topological layering is still derived below.
    // Unknown/new IDs retain catalog order after known IDs within their layer.
    // Never optimize on status changes or filters: positions must stay stable.
    val visualOrder = listOf(
        "B01", "B02", "B03", "B04", "B05", "B06", "B07", "B08", "B09",
        "U14", "U10", "U09", "U07", "U02", "U05", "U04", "U03", "U01", "U13",
        "U08", "U12", "U16", "U17", "U15", "U06", "U27", "U11", "U36", "U32", "U41", "U26", "U34", "U23",
        "U18", "U24", "U33", "U22", "U19", "U21", "U28", "U25", "U42",
        "U20", "U29", "U40", "U31", "U30", "U39", "U37",
        "U35", "U38"
    ).withIndex().associate { (rank, id) -> id to rank }
    val remaining = features.toMutableList()
    val placed = mutableSetOf<String>()
    return buildList {
        while (remaining.isNotEmpty()) {
            val ready = remaining.filter { feature -> feature.prerequisites.all { it in placed } }
            if (ready.isEmpty()) {
                add(remaining.toList())
                break
            }
            add(ready.sortedBy { visualOrder[it.id] ?: Int.MAX_VALUE })
            placed.addAll(ready.map { it.id })
            remaining.removeAll(ready.toSet())
        }
    }
}

/** The canvas shows only catalog design edges. Current state belongs to nodes, not edges. */
@Composable
private fun NexusDesignGraph(
    selectedId: String,
    snapshot: NexusSnapshot?,
    flag: (NexusFeatureCatalog.Feature) -> Pair<String, OpticalStatusTone>,
    select: (String) -> Unit,
    openEvidence: (String) -> Unit,
    historicalIds: Set<String>? = null,
    navigation: @Composable () -> Unit = {},
) {
    val catalog = NexusFeatureCatalog
    val layers = remember { nexusDesignLayers(catalog.features) }
    val positions = remember(layers) {
        layers.flatMapIndexed { x, lane -> lane.mapIndexed { y, f -> f.id to (x to y) } }.toMap()
    }
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    var zoomIndex by rememberSaveable { mutableIntStateOf(1) }
    var edgeMode by rememberSaveable { mutableStateOf(if (historicalIds == null) "all" else "direct") }
    val levels = listOf(0.8f, 1f, 1.25f, 1.5f)
    val zoom = levels[zoomIndex.coerceIn(0, levels.lastIndex)]
    // Keep the node hit target and text readable even at the smallest zoom and large font.
    val fontScale = density.fontScale.coerceIn(1f, 2f)
    val screenHeight = LocalConfiguration.current.screenHeightDp
    var largeMap by rememberSaveable { mutableStateOf(false) }
    val mapHeight = if (largeMap) (screenHeight * 0.78f).coerceIn(220f, 720f).dp
        else (screenHeight * 0.48f).coerceIn(220f, 460f).dp
    val nodeWidth = (176f * zoom * minOf(fontScale, 1.4f)).dp
    val nodeHeight = (100f * zoom * fontScale).dp
    val stepX = nodeWidth + (44f * zoom).dp
    val stepY = nodeHeight + (24f * zoom).dp
    val inset = 12.dp
    val width = inset * 2 + stepX * (layers.size - 1).coerceAtLeast(0) + nodeWidth
    val height = inset * 2 + stepY * (layers.maxOfOrNull { it.size } ?: 1)
    val horizontal = rememberScrollState()
    val vertical = rememberScrollState()
    val scope = rememberCoroutineScope()
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    // Ephemeral pinch anchor: normalized canvas coordinate and viewport pixel.
    // It is not persisted across a selected feature change or process recreation.
    var pinchAnchor by remember(selectedId) { mutableStateOf<Pair<Offset, Offset>?>(null) }
    val canvasWidth = with(density) { width.toPx() }
    val canvasHeight = with(density) { height.toPx() }
    val selected = catalog.byId[selectedId]
    val direct = (selected?.prerequisites.orEmpty() + catalog.downstream(selectedId).map { it.id }).toSet()
    val ancestors = remember(selectedId) {
        val seen = linkedSetOf(selectedId)
        val queue = ArrayDeque<String>()
        queue.add(selectedId)
        while (queue.isNotEmpty()) {
            catalog.upstream(queue.removeFirst()).forEach { if (seen.add(it.id)) queue.add(it.id) }
        }
        seen - selectedId
    }
    val descendants = remember(selectedId) { catalog.descendants(selectedId) }
    val related = when (edgeMode) {
        "upstream" -> ancestors
        "downstream" -> descendants
        "all" -> catalog.byId.keys - selectedId
        else -> direct
    }
    val edges = remember { catalog.features.flatMap { f -> f.prerequisites.map { it to f.id } } }
    val visibleEdges = when (edgeMode) {
        "all" -> edges
        "upstream", "downstream" -> edges.filter { (a,b) ->
            (a == selectedId || a in related) && (b == selectedId || b in related)
        }
        else -> edges.filter { (a,b) -> a == selectedId || b == selectedId }
    }
    // Trace exactly one registered design edge, never an inferred runtime path.
    // Keep node positions and the selected dependency scope unchanged.
    val traceEdges = remember(visibleEdges, selectedId) {
        visibleEdges.sortedBy { (a,b) -> if (a == selectedId || b == selectedId) 0 else 1 }
    }
    var traceIndex by rememberSaveable(selectedId, edgeMode) { mutableIntStateOf(-1) }
    val traceEdge = traceEdges.getOrNull(traceIndex)
    // A shortest chain of registered design edges, not a runtime trace.
    // Walk backwards for prerequisites, then restore the original arrow direction.
    val designPaths = remember(selectedId, edgeMode, visibleEdges) {
        val paths = linkedMapOf<String, List<String>>()
        if (edgeMode == "upstream" || edgeMode == "downstream") {
            val reverse = edgeMode == "upstream"
            val adjacency = visibleEdges.groupBy { if (reverse) it.second else it.first }
            val queue = ArrayDeque<String>()
            paths[selectedId] = listOf(selectedId)
            queue.add(selectedId)
            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                adjacency[current].orEmpty().forEach { edge ->
                    val next = if (reverse) edge.first else edge.second
                    if (next !in paths) {
                        paths[next] = paths.getValue(current) + next
                        queue.add(next)
                    }
                }
            }
            paths.remove(selectedId)
            if (reverse) paths.replaceAll { _, chain -> chain.reversed() }
        }
        paths.toMap()
    }
    var pathTarget by rememberSaveable(selectedId, edgeMode) { mutableStateOf("") }
    var pathMenu by remember(selectedId, edgeMode) { mutableStateOf(false) }
    var allPathBranches by rememberSaveable(selectedId, edgeMode) { mutableStateOf(false) }
    val pathNodes = designPaths[pathTarget].orEmpty()
    val pathEdges = pathNodes.zipWithNext()
    // Intersect forward reachability from the source with backward reachability
    // from the destination. The catalog is a design DAG; no path enumeration
    // or invented edges. Reuse the exact arrows for both map and minimap.
    val corridorEdges = remember(pathNodes, visibleEdges) {
        if (pathNodes.isEmpty()) emptyList() else {
            fun reachable(root: String, reverse: Boolean): Set<String> {
                val adjacency = visibleEdges.groupBy { if (reverse) it.second else it.first }
                val seen = linkedSetOf(root)
                val queue = ArrayDeque<String>()
                queue.add(root)
                while (queue.isNotEmpty()) {
                    adjacency[queue.removeFirst()].orEmpty().forEach { edge ->
                        val next = if (reverse) edge.first else edge.second
                        if (seen.add(next)) queue.add(next)
                    }
                }
                return seen
            }
            val forward = reachable(pathNodes.first(), false)
            val backward = reachable(pathNodes.last(), true)
            visibleEdges.filter { (a, b) -> a in forward && b in backward }
        }
    }
    val selectedPathEdges = if (allPathBranches) corridorEdges else pathEdges
    val drawnEdges = when {
        selectedPathEdges.isNotEmpty() -> selectedPathEdges
        traceEdge != null -> listOf(traceEdge)
        else -> visibleEdges
    }
    val pathEndpointIds = selectedPathEdges.flatMap { (a, b) -> listOf(a, b) }.toSet()
    val traceEndpoints = if (pathNodes.isNotEmpty()) pathEndpointIds
        else traceEdge?.let { setOf(it.first, it.second) }.orEmpty()
    val isolating = traceEdge != null || selectedPathEdges.isNotEmpty()
    // Coverage is registry/row presence only, not actual runtime success.
    // Never recolor historical evidence or change the issue navigation.
    var coverageRequested by rememberSaveable { mutableStateOf(false) }
    val coverageMode = coverageRequested && snapshot != null && historicalIds == null
    val coverage = catalog.features.associate { feature ->
        val registered = feature.statusIds.distinct()
        feature.id to (registered.count { snapshot?.row(it) != null } to registered.size)
    }
    fun coverageLabel(id: String): String {
        val (present, registered) = coverage.getValue(id)
        return if (registered == 0) "진단 미등록" else "상태 행 $present/$registered"
    }
    val flags = catalog.features.associate { it.id to flag(it) }
    val issueNodes = catalog.features.filter { f ->
        flags.getValue(f.id).second in setOf(OpticalStatusTone.ERROR, OpticalStatusTone.ACTION)
    }.sortedBy { if (flags.getValue(it.id).second == OpticalStatusTone.ERROR) 0 else 1 }
    val issueIndex = issueNodes.indexOfFirst { it.id == selectedId }
    fun nodeInk(tone: OpticalStatusTone) = when (tone) {
        OpticalStatusTone.ERROR -> colors.error
        OpticalStatusTone.ACTION -> colors.tertiary
        OpticalStatusTone.ACTIVE -> colors.primary
        OpticalStatusTone.WAITING -> colors.secondary
        else -> colors.onSurfaceVariant
    }
    fun displayInk(id: String): Color {
        if (!coverageMode) return nodeInk(flags.getValue(id).second)
        val (present, registered) = coverage.getValue(id)
        return when {
            registered == 0 -> colors.outline
            present == 0 -> colors.secondary
            present < registered -> colors.tertiary
            else -> colors.primary
        }
    }
    suspend fun centerNode(id: String) {
        val (x, y) = positions[id] ?: return
        if (viewport.width == 0 || viewport.height == 0 ||
            horizontal.maxValue == Int.MAX_VALUE || vertical.maxValue == Int.MAX_VALUE) return
        horizontal.scrollTo((with(density) { (inset + stepX * x + nodeWidth / 2).roundToPx() } -
            viewport.width / 2).coerceIn(0, horizontal.maxValue))
        vertical.scrollTo((with(density) { (inset + stepY * y + nodeHeight / 2).roundToPx() } -
            viewport.height / 2).coerceIn(0, vertical.maxValue))
    }
    suspend fun centerSelection() = centerNode(selectedId)
    // Search, issue links, node selection and zoom share the same selected ID.
    // Wait until scroll extents reflect the measured canvas; dragging itself does not restart this.
    LaunchedEffect(selectedId, zoomIndex, viewport, horizontal.maxValue, vertical.maxValue) {
        if (viewport.width == 0 || viewport.height == 0 ||
            horizontal.maxValue == Int.MAX_VALUE || vertical.maxValue == Int.MAX_VALUE) return@LaunchedEffect
        val anchor = pinchAnchor
        if (anchor == null) centerSelection()
        else {
            // Do not apply the new anchor to stale scroll bounds before remeasure.
            val expectedX = (canvasWidth.toInt() - viewport.width).coerceAtLeast(0)
            val expectedY = (canvasHeight.toInt() - viewport.height).coerceAtLeast(0)
            if (kotlin.math.abs(horizontal.maxValue - expectedX) <= 2 &&
                kotlin.math.abs(vertical.maxValue - expectedY) <= 2) {
                horizontal.scrollTo((anchor.first.x * canvasWidth - anchor.second.x).toInt()
                    .coerceIn(0, horizontal.maxValue))
                vertical.scrollTo((anchor.first.y * canvasHeight - anchor.second.y).toInt()
                    .coerceIn(0, vertical.maxValue))
                pinchAnchor = null
            }
        }
    }
    // Independent axes preserve scroll fractions in the compressed overview.
    // A node tap selects that feature; empty space pans the detail viewport.
    // Neither action runs a feature or changes its service state.
    Text("전체 기능도 · ${catalog.features.size}개 대표 기능", style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.semantics { heading() })
    Box(Modifier.fillMaxWidth().height(if (historicalIds == null) 180.dp else 116.dp).clip(OpticalControlShape)
        .background(colors.surface).border(1.dp, colors.outlineVariant, OpticalControlShape)
        .semantics {
            // Read in the semantics block, not during composition. The accessible
            // position is the real scroll offset, not the last requested tap.
            val x = horizontal.maxValue.takeIf { it in 1 until Int.MAX_VALUE }?.let { horizontal.value * 100L / it } ?: 0L
            val y = vertical.maxValue.takeIf { it in 1 until Int.MAX_VALUE }?.let { vertical.value * 100L / it } ?: 0L
            contentDescription = "전체 기능 지도 위치 X ${x}% Y ${y}% · 실제 지도 높이 ${viewport.height}px. 기능을 탭하여 선택하거나 빈 공간을 탭하여 이동합니다. 기능 검색으로도 선택할 수 있습니다."
        }
        .testTag("nexus-graph-minimap")
        .pointerInput(canvasWidth, canvasHeight, viewport, selectedId) {
            detectTapGestures { point ->
                if (size.width > 0 && size.height > 0 && viewport.width > 0 && viewport.height > 0 &&
                    horizontal.maxValue != Int.MAX_VALUE && vertical.maxValue != Int.MAX_VALUE) {
                    val px = point.x / size.width * canvasWidth
                    val py = point.y / size.height * canvasHeight
                    val hit = positions.entries.firstOrNull { (_, cell) ->
                        val (x, y) = cell
                        val left = with(density) { (inset + stepX * x).toPx() }
                        val top = with(density) { (inset + stepY * y).toPx() }
                        px >= left && px <= left + with(density) { nodeWidth.toPx() } &&
                            py >= top && py <= top + with(density) { nodeHeight.toPx() }
                    }?.key
                    if (hit != null && hit != selectedId) {
                        select(hit)
                        return@detectTapGestures
                    }
                    val targetX = (px - viewport.width / 2f).toInt()
                    val targetY = (py - viewport.height / 2f).toInt()
                    scope.launch {
                        horizontal.scrollTo(targetX.coerceIn(0,horizontal.maxValue))
                        vertical.scrollTo(targetY.coerceIn(0,vertical.maxValue))
                    }
                }
            }
        }.drawBehind {
            val sx = size.width / canvasWidth.coerceAtLeast(1f)
            val sy = size.height / canvasHeight.coerceAtLeast(1f)
            fun center(id: String): Offset {
                val (x,y) = positions.getValue(id)
                return Offset((inset+stepX*x+nodeWidth/2).toPx()*sx,(inset+stepY*y+nodeHeight/2).toPx()*sy)
            }
            // The minimap is a compressed overview, not a second evidence
            // layer. Keep the same dashed design-edge convention.
            val miniDash = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 2.dp.toPx()))
            drawnEdges.forEach { (a,b) ->
                val ink = if (isolating) colors.primary else colors.outline.copy(alpha=0.5f)
                drawLine(ink,center(a),center(b),
                    strokeWidth=(if (isolating) 1.6.dp else 0.7.dp).toPx(),pathEffect=miniDash)
            }
            val idPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = colors.onSurface.toArgb()
                textAlign = android.graphics.Paint.Align.CENTER
            }
            catalog.features.forEach { f ->
                val (x,y) = positions.getValue(f.id)
                val start = Offset((inset+stepX*x).toPx()*sx,(inset+stepY*y).toPx()*sy)
                val extent = androidx.compose.ui.geometry.Size(nodeWidth.toPx()*sx,nodeHeight.toPx()*sy)
                val tone = flags.getValue(f.id).second
                val inSample = historicalIds?.contains(f.id) == true
                val ink = when {
                    coverageMode -> displayInk(f.id)
                    tone == OpticalStatusTone.ERROR || tone == OpticalStatusTone.ACTION -> nodeInk(tone)
                    f.id == selectedId || inSample || f.id in traceEndpoints -> colors.primary
                    else -> nodeInk(tone)
                }
                val emphasis = coverageMode || f.id == selectedId || inSample || f.id in traceEndpoints ||
                    tone == OpticalStatusTone.ERROR || tone == OpticalStatusTone.ACTION
                // Opaque reading surface keeps text contrast independent of the status color.
                drawRect(colors.surface,start,extent)
                drawRect(ink.copy(alpha = if (emphasis) 0.24f else 0.07f),start,extent)
                drawRect(ink.copy(alpha = if (emphasis) 1f else .58f),start,extent,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = if (emphasis) 1.2.dp.toPx() else .65.dp.toPx()))
                if (extent.width >= 14.dp.toPx() && extent.height >= 8.dp.toPx()) {
                    idPaint.textSize = minOf(10.dp.toPx(), extent.height * .78f)
                    val available = extent.width - 2.dp.toPx()
                    // Prefer the actual feature name, then its first meaningful segment,
                    // then the stable ID. Never substitute a made-up capability.
                    val shortName = f.title.substringBefore('·').substringBefore(' ').trim()
                    val label = listOf(f.title, shortName, f.id).firstOrNull { it.isNotBlank() && idPaint.measureText(it) <= available }
                    if (label != null) drawContext.canvas.nativeCanvas.drawText(label, start.x + extent.width / 2f,
                        start.y + extent.height / 2f - (idPaint.ascent() + idPaint.descent()) / 2f, idPaint)
                }
                if (f.id == selectedId || f.id in traceEndpoints) drawRect(colors.primary,start,extent,
                    style=androidx.compose.ui.graphics.drawscope.Stroke(width=1.5.dp.toPx()))
            }
            if (viewport.width > 0 && viewport.height > 0 && horizontal.maxValue != Int.MAX_VALUE && vertical.maxValue != Int.MAX_VALUE) {
                val left = (horizontal.value*sx).coerceIn(0f,size.width)
                val top = (vertical.value*sy).coerceIn(0f,size.height)
                val rect = androidx.compose.ui.geometry.Size((viewport.width*sx).coerceIn(0f,size.width-left),
                    (viewport.height*sy).coerceIn(0f,size.height-top))
                drawRect(colors.primary.copy(alpha=0.12f),Offset(left,top),rect)
                drawRect(colors.primary,Offset(left,top),rect,style=androidx.compose.ui.graphics.drawscope.Stroke(width=2.dp.toPx()))
            }
        })
    Note(if (coverageMode) "점선: 설계 관계 · 색: 진단 연결 범위" else "점선: 설계 관계 · 기능 탭: 선택 · 빈 공간 탭: 이동")
    if (!coverageMode && historicalIds == null) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            listOf("오류" to OpticalStatusTone.ERROR, "확인·제한" to OpticalStatusTone.ACTION,
                "작동" to OpticalStatusTone.ACTIVE, "대기" to OpticalStatusTone.WAITING,
                "기타·미확인" to OpticalStatusTone.NEUTRAL).forEach { (label, tone) ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(Modifier.size(8.dp).background(nodeInk(tone), androidx.compose.foundation.shape.CircleShape))
                    Text(label, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
    selected?.let {
        Text("${it.id} ${it.title}", style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.testTag("nexus-graph-selection"))
        val (label, tone) = flag(it)
        OpticalStateLine(label, tone)
    }
    Text(if (historicalIds == null) "상세 기능도" else "과거 표본 · 상세 기능도",
        style = MaterialTheme.typography.titleSmall)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        IconButton(onClick = { pinchAnchor = null; zoomIndex-- }, enabled = zoomIndex > 0,
            modifier = Modifier.size(OpticalMetrics.touchTarget).testTag("nexus-graph-zoom-out")) { Icon(Icons.Outlined.Remove, "축소") }
        Text("${(zoom * 100).toInt()}%", modifier = Modifier.testTag("nexus-graph-zoom-level"),
            style = MaterialTheme.typography.labelLarge)
        IconButton(onClick = { pinchAnchor = null; zoomIndex++ }, enabled = zoomIndex < levels.lastIndex,
            modifier = Modifier.size(OpticalMetrics.touchTarget).testTag("nexus-graph-zoom-in")) { Icon(Icons.Outlined.Add, "확대") }
        IconButton(onClick = { pinchAnchor = null; scope.launch { centerSelection() } },
            modifier = Modifier.size(OpticalMetrics.touchTarget).testTag("nexus-graph-center")) { Icon(Icons.Outlined.MyLocation, "선택 위치") }
        IconButton(onClick = { pinchAnchor = null; largeMap = !largeMap },
            modifier = Modifier.size(OpticalMetrics.touchTarget).testTag("nexus-graph-large")) {
            Icon(if (largeMap) Icons.Outlined.FullscreenExit else Icons.Outlined.Fullscreen, if (largeMap) "기본 지도" else "지도 크게 보기")
        }
    }
    Box(Modifier.fillMaxWidth().height(mapHeight).clip(OpticalControlShape)
        .border(1.dp, colors.outlineVariant, OpticalControlShape)
        .onSizeChanged { viewport = it }
        .pointerInput(zoomIndex, canvasWidth, canvasHeight, viewport) {
            // Observe one-finger gestures without consuming them. Once two
            // pointers are down, claim the gesture before child scroll/click
            // handlers, including the last finger until all are released.
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                var multi = false
                var ratio = 1f
                var anchor: Offset? = null
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val pressed = event.changes.count { it.pressed }
                    if (pressed >= 2) multi = true
                    if (multi) {
                        if (pressed >= 2 && event.changes.count { it.pressed && it.previousPressed } >= 2) {
                            val delta = event.calculatePan()
                            if (delta.x.isFinite() && delta.y.isFinite() &&
                                horizontal.maxValue != Int.MAX_VALUE && vertical.maxValue != Int.MAX_VALUE) {
                                // Dispatch only on the dedicated multi-touch path;
                                // single-finger scroll retains normal nested scroll.
                                horizontal.dispatchRawDelta(-delta.x)
                                vertical.dispatchRawDelta(-delta.y)
                            }
                            val factor = event.calculateZoom()
                            if (factor.isFinite() && factor > 0f) ratio = (ratio * factor).coerceIn(0.4f, 2.5f)
                            val center = event.calculateCentroid()
                            if (center.x.isFinite() && center.y.isFinite()) anchor = center
                        }
                        event.changes.forEach { it.consume() }
                    }
                } while (event.changes.any { it.pressed })
                // Change real node dimensions only once per gesture; avoids
                // relayout and scroll-extent races for every pointer sample.
                val focus = anchor
                if (multi && focus != null &&
                    viewport.width > 0 && viewport.height > 0 &&
                    horizontal.maxValue != Int.MAX_VALUE && vertical.maxValue != Int.MAX_VALUE) {
                    val target = (zoom * ratio).coerceIn(levels.first(), levels.last())
                    val next = levels.indices.minByOrNull { kotlin.math.abs(levels[it] - target) } ?: zoomIndex
                    if (next != zoomIndex) {
                        pinchAnchor = Offset(
                            ((horizontal.value + focus.x) / canvasWidth.coerceAtLeast(1f)).coerceIn(0f, 1f),
                            ((vertical.value + focus.y) / canvasHeight.coerceAtLeast(1f)).coerceIn(0f, 1f)
                        ) to focus
                        zoomIndex = next
                    }
                }
            }
        }
        .horizontalScroll(horizontal).verticalScroll(vertical).testTag("nexus-design-graph")) {
        Box(Modifier.size(width, height).drawBehind {
            val dash = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))
            val arrow = 5.dp.toPx()
            // Draw selected edges last so they stay legible where several design edges meet.
            drawnEdges.sortedBy { (a, b) -> if (a == selectedId || b == selectedId) 1 else 0 }.forEach { (a, b) ->
                val active = isolating || a == selectedId || b == selectedId
                val from = positions[a] ?: return@forEach
                val to = positions[b] ?: return@forEach
                val x1 = (inset + stepX * from.first + nodeWidth).toPx()
                val y1 = (inset + stepY * from.second + nodeHeight / 2).toPx()
                val x2 = (inset + stepX * to.first).toPx()
                val y2 = (inset + stepY * to.second + nodeHeight / 2).toPx()
                val exitX = x1 + (44f * zoom / 2).dp.toPx()
                val entryX = x2 - (44f * zoom / 2).dp.toPx()
                val corridorY = (inset + stepY * from.second + nodeHeight + (12f * zoom).dp).toPx()
                val ink = if (active || edgeMode == "upstream" || edgeMode == "downstream") colors.primary else colors.outline
                val stroke = (if (active) 2.dp else 1.dp).toPx()
                val line = androidx.compose.ui.graphics.Path().apply {
                    moveTo(x1, y1)
                    if (to.first > from.first + 1) {
                        // A long edge crosses intermediate columns only inside the row gap.
                        lineTo(exitX, y1)
                        lineTo(exitX, corridorY)
                        lineTo(entryX, corridorY)
                        lineTo(entryX, y2)
                    } else {
                        val bend = (x1 + x2) / 2f
                        lineTo(bend, y1)
                        lineTo(bend, y2)
                    }
                    lineTo(x2, y2)
                }
                val edgeInk = if (active) ink else ink.copy(alpha = if (edgeMode == "all") 0.48f else 0.78f)
                drawPath(line, edgeInk, style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke, pathEffect = dash))
                val tail = if (x2 >= x1) x2 - arrow else x2 + arrow
                drawLine(edgeInk, Offset(tail, y2 - arrow), Offset(x2, y2), strokeWidth = stroke)
                drawLine(edgeInk, Offset(tail, y2 + arrow), Offset(x2, y2), strokeWidth = stroke)
            }
        }) {
            catalog.features.forEach { f ->
                val (x, y) = positions.getValue(f.id)
                val (stateLabel, tone) = flags.getValue(f.id)
                val label = if (coverageMode) coverageLabel(f.id) else stateLabel
                val chosen = f.id == selectedId
                val inSample = historicalIds?.contains(f.id) == true
                val ink = if (coverageMode) displayInk(f.id) else if (inSample && tone == OpticalStatusTone.NEUTRAL) colors.primary else nodeInk(tone)
                Column(Modifier.offset(x = inset + stepX * x, y = inset + stepY * y)
                    .size(nodeWidth, nodeHeight)
                    .clip(OpticalControlShape)
                    .background(colors.surface)
                    .border(if (chosen || f.id in traceEndpoints) 2.dp else 1.dp,
                        if (chosen || f.id in traceEndpoints) colors.primary else if (inSample) ink
                        else if (!isolating && edgeMode != "all" && f.id in related) colors.primary else colors.outlineVariant, OpticalControlShape)
                    .selectable(selected = chosen, role = Role.Button, onClick = { select(f.id) })
                    .semantics { contentDescription = "${f.id} ${f.title} · $label" }
                    .testTag(if (historicalIds == null) "nexus-graph-node-${f.id}" else "nexus-past-node-${f.id}")
                    .padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(Modifier.size(7.dp).background(ink, androidx.compose.foundation.shape.CircleShape))
                        Text(f.id, style = MaterialTheme.typography.labelMedium,
                            color = if (chosen) colors.primary else colors.onSurfaceVariant)
                    }
                    Text(f.title, style = MaterialTheme.typography.labelLarge,
                        color = colors.onSurface,
                        maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Text(label, style = MaterialTheme.typography.labelSmall, color = ink,
                        maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            }
        }
    }
    Note("두 손가락으로 지도 이동 · 핀치 후 배율 단계 적용 · 한 손가락 스크롤·선택 유지")
    navigation()
    if (snapshot != null && historicalIds == null) {
        ToolOutlinedButton(onClick = { coverageRequested = !coverageRequested },
            modifier = Modifier.fillMaxWidth().semantics {
                stateDescription = if (coverageMode) "진단 연결 범위" else "관련 상태"
            }.testTag("nexus-coverage-toggle")) {
            Text(if (coverageMode) "관련 상태 지도 보기" else "진단 연결 범위 보기")
        }
        if (coverageMode) {
            Text(coverageLabel(selectedId), modifier = Modifier.testTag("nexus-coverage-selection"),
                style = MaterialTheme.typography.labelLarge, color = displayInk(selectedId))
            val unregistered = coverage.values.count { (_, total) -> total == 0 }
            val absent = coverage.values.count { (present, total) -> total > 0 && present == 0 }
            val partial = coverage.values.count { (present, total) -> present in 1 until total }
            val present = coverage.values.count { (count, total) -> total > 0 && count == total }
            Text("등록 ${coverage.size - unregistered}/${coverage.size}개 · 미등록 ${unregistered}개",
                style = MaterialTheme.typography.labelLarge, modifier = Modifier.testTag("nexus-coverage-summary"))
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                listOf(Triple("미등록", unregistered, colors.outline),
                    Triple("등록 · 행 없음", absent, colors.secondary),
                    Triple("일부 행 있음", partial, colors.tertiary),
                    Triple("등록 행 모두 있음", present, colors.primary)).forEach { (name, count, ink) ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.size(9.dp).background(ink, androidx.compose.foundation.shape.CircleShape))
                        Text("$name · ${count}개", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            Note("등록과 현재 상태 행의 존재만 표시합니다. 정상 작동·실제 관측·복구 성공을 뜻하지 않습니다.")
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        listOf("direct" to "직접", "upstream" to "전체 선행", "downstream" to "전체 후속", "all" to "전체 지도").forEach { (id,label) ->
            ToolOutlinedButton(onClick = { edgeMode = id }, modifier = Modifier
                .semantics { stateDescription = if (edgeMode == id) "선택됨" else "선택 안 됨" }
                .testTag("nexus-graph-mode-$id")) {
                Text(if (edgeMode == id) "✓ $label" else label)
            }
        }
    }
    Text("선택 범위 ${related.size+1}개 · 표시 설계선 ${drawnEdges.size}/${visibleEdges.size}개 · 전체 노드 위치 유지",
        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
        modifier = Modifier.testTag("nexus-graph-summary"))
    ToolOutlinedButton(onClick = { pathTarget = ""; allPathBranches = false; traceIndex = if (traceEdge == null) 0 else -1 },
        enabled = traceEdges.isNotEmpty(),
        modifier = Modifier.fillMaxWidth().testTag("nexus-trace-toggle")) {
        Text(if (traceEdge == null) "연결선 하나씩 추적" else "범위 내 모든 연결선 보기")
    }
    traceEdge?.let { (from,to) ->
        Text("설계선 ${traceIndex+1}/${traceEdges.size} · $from → $to",
            style = MaterialTheme.typography.labelLarge, color = colors.primary,
            modifier = Modifier.testTag("nexus-trace-label"))
        Note("${catalog.byId[from]?.title ?: from} → ${catalog.byId[to]?.title ?: to} · 실제 호출·장애 전파 미확인")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ToolOutlinedButton(onClick = { traceIndex-- }, enabled = traceIndex > 0,
                modifier = Modifier.testTag("nexus-trace-prev")) { Text("이전 선") }
            ToolOutlinedButton(onClick = { traceIndex++ }, enabled = traceIndex < traceEdges.lastIndex,
                modifier = Modifier.testTag("nexus-trace-next")) { Text("다음 선") }
            ToolOutlinedButton(onClick = { scope.launch { centerNode(from) } },
                modifier = Modifier.testTag("nexus-trace-from")) { Text("선행 위치") }
            ToolOutlinedButton(onClick = { scope.launch { centerNode(to) } },
                modifier = Modifier.testTag("nexus-trace-to")) { Text("후속 위치") }
        }
    }
    if (designPaths.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Box {
                ToolOutlinedButton(onClick = { pathMenu = true },
                    modifier = Modifier.testTag("nexus-path-picker")) {
                    Text(if (pathNodes.isEmpty()) "설계 경로 선택" else "경로 대상 변경")
                }
                DropdownMenu(expanded = pathMenu, onDismissRequest = { pathMenu = false },
                    modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("nexus-path-menu")) {
                    catalog.features.filter { it.id in designPaths }.forEach { feature ->
                        DropdownMenuItem(text = {
                            Text("${feature.id} ${feature.title} · ${designPaths.getValue(feature.id).size - 1}선")
                        }, onClick = {
                            pathTarget = feature.id
                            allPathBranches = false
                            traceIndex = -1
                            pathMenu = false
                            scope.launch { centerNode(feature.id) }
                        }, modifier = Modifier.testTag("nexus-path-target-${feature.id}"))
                    }
                }
            }
            if (pathNodes.isNotEmpty()) {
                ToolOutlinedButton(onClick = { pathTarget = ""; allPathBranches = false },
                    modifier = Modifier.testTag("nexus-path-clear")) { Text("경로 해제") }
            }
        }
        if (pathNodes.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ToolOutlinedButton(onClick = { allPathBranches = false },
                    modifier = Modifier.semantics { stateDescription = if (!allPathBranches) "선택됨" else "선택 안 됨" }
                        .testTag("nexus-path-shortest")) { Text(if (!allPathBranches) "✓ 최단 경로" else "최단 경로") }
                ToolOutlinedButton(onClick = { allPathBranches = true },
                    modifier = Modifier.semantics { stateDescription = if (allPathBranches) "선택됨" else "선택 안 됨" }
                        .testTag("nexus-path-branches")) { Text(if (allPathBranches) "✓ 전체 경로" else "전체 경로") }
            }
            Text(if (allPathBranches)
                "전체 설계 경로 · ${pathEndpointIds.size}개 기능 · ${selectedPathEdges.size}선 · ${pathNodes.first()} → ${pathNodes.last()}"
                else "최단 설계 경로 · ${pathEdges.size}선 · ${pathNodes.joinToString(" → ")}",
                style = MaterialTheme.typography.labelLarge, color = colors.primary,
                modifier = Modifier.testTag("nexus-path-label"))
            Note(if (allPathBranches) "두 기능을 잇는 등록 설계선의 합집합 · 실제 호출·장애 전파 미확인"
                else "등록된 최단 경로 중 하나 · 실제 호출 순서·장애 전파 미확인")
            val jumpIds = if (allPathBranches)
                layers.flatten().map { it.id }.filter { it in pathEndpointIds } else pathNodes
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                jumpIds.forEach { id ->
                    ToolOutlinedButton(onClick = { scope.launch { centerNode(id) } },
                        modifier = Modifier.semantics {
                            contentDescription = "${catalog.byId[id]?.title ?: id} 위치"
                        }.testTag("nexus-path-step-$id")) { Text(id) }
                }
            }
        }
    }
    // Keep the map ahead of the longer selected-node explanation on compact
    // screens. No status or evidence is removed; the details remain below it.
    selected?.let {
        Note("직접 선행 ${it.prerequisites.size}개 · 직접 후속 ${catalog.downstream(it.id).size}개")
        // Never insert a live boundary/resource summary into a historical map.
        if (snapshot != null && historicalIds == null) {
            val ids = it.statusIds.toSet()
            val boundary = snapshot.boundaries.filter { e -> e.kind.related.any { id -> id in ids } }
            val resources = snapshot.resources.filter { e -> e.kind.related.any { id -> id in ids } }
            val observed = boundary.count { e -> e.outcome == NexusBoundaries.Outcome.OBSERVED }
            val restricted = boundary.count { e -> e.outcome in setOf(NexusBoundaries.Outcome.ERROR, NexusBoundaries.Outcome.RESTRICTED) }
            val limited = resources.count { e -> e.state == NexusResources.State.RESTRICTED }
            if (boundary.isNotEmpty() || resources.isNotEmpty()) {
                OpticalStateLine("관련 관측 경계 $observed/${boundary.size} · 오류·제한 $restricted · 자원 제한 $limited/${resources.size}",
                    if (restricted + limited > 0) OpticalStatusTone.ACTION else OpticalStatusTone.NEUTRAL)
                ToolOutlinedButton(onClick = { openEvidence(it.id) }, modifier = Modifier.fillMaxWidth()) { Text("관측 근거 열기") }
            } else Note("연결된 전달 경계·자원 관측 없음")
        } else if (historicalIds != null) Note("선택한 과거 표본의 연관 표시만 · 당시 경계·자원 상태는 복원하지 않음")
    }
    Note(if (coverageMode) "왼쪽 선행 → 오른쪽 후속 · 모든 연결선은 설계 관계입니다. 색은 진단 연결 범위만 표시합니다." else "왼쪽 선행 → 오른쪽 후속 · 모든 연결선은 설계 관계입니다. 색은 노드 관련 상태만 표시합니다.")
    if (issueNodes.isNotEmpty()) {
        Note((if (historicalIds == null) "확인 필요 기능" else "표본의 문제 표식 관련 기능") +
            " ${issueNodes.size}개 · 공유 상태 중복 가능" +
            if (issueIndex >= 0) " · ${issueIndex+1}/${issueNodes.size}" else "")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ToolOutlinedButton(onClick = {
                select(issueNodes[if (issueIndex <= 0) issueNodes.lastIndex else issueIndex-1].id)
            }) { Text("이전 문제 기능") }
            ToolOutlinedButton(onClick = {
                select(issueNodes[(issueIndex+1) % issueNodes.size].id)
            }) { Text("다음 문제 기능") }
        }
    }
    Note("오류 표시는 관련 상태의 관측이며 장애 전파 판정이 아닙니다.")
}

@Composable
private fun NexusCatalogMonitor(snapshot: NexusSnapshot, go: (String) -> Unit, selectedId: String,
                                select: (String) -> Unit, returnToMonitor: () -> Unit,
                                openEvidence: (String?) -> Unit, openTimeline: (String) -> Unit,
                                openSharedStatus: (String) -> Unit, openComponents: () -> Unit,
                                navigation: @Composable () -> Unit) {
    val catalog = NexusFeatureCatalog
    val titles = snapshot.rows.associate { it.id to it.title }
    val issuesByNode = snapshot.issues.groupBy { it.nodeId }
    fun issues(f: NexusFeatureCatalog.Feature) = f.statusIds.flatMap { issuesByNode[it].orEmpty() }.distinctBy { it.id }
    fun present(f: NexusFeatureCatalog.Feature) = f.statusIds.mapNotNull(snapshot::row)
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf("all") }
    var catalogOpen by rememberSaveable { mutableStateOf(false) }
    var group by rememberSaveable { mutableStateOf("base") }
    val current = catalog.byId[selectedId] ?: catalog.features.first()
    val colors = MaterialTheme.colorScheme
    fun flag(f: NexusFeatureCatalog.Feature): Pair<String, OpticalStatusTone> {
        val found = issues(f)
        val observed = present(f)
        return when {
            found.any { it.kind == NexusKind.ERROR } -> "관련 오류 ${found.count { it.kind == NexusKind.ERROR }}건" to OpticalStatusTone.ERROR
            found.any { it.kind == NexusKind.RESTRICTION || it.kind == NexusKind.ACTION_REQUIRED } ->
                "관련 확인·제한 ${found.count { it.kind == NexusKind.RESTRICTION || it.kind == NexusKind.ACTION_REQUIRED }}건" to OpticalStatusTone.ACTION
            f.statusIds.isEmpty() -> "상태 연결 전" to OpticalStatusTone.NEUTRAL
            observed.isEmpty() -> "현재 상태 행 없음" to OpticalStatusTone.NEUTRAL
            found.any { it.kind == NexusKind.OBSERVATION_GAP } || observed.any { it.status.phase == Phase.UNKNOWN } ->
                "관측 공백 있음" to OpticalStatusTone.NEUTRAL
            observed.any { it.status.phase == Phase.ACTIVE || it.status.phase == Phase.BUSY } ->
                "관련 작동 ${observed.count { it.status.phase == Phase.ACTIVE || it.status.phase == Phase.BUSY }}건" to OpticalStatusTone.ACTIVE
            observed.any { it.status.phase == Phase.WAITING } ->
                "관련 대기 ${observed.count { it.status.phase == Phase.WAITING }}건" to OpticalStatusTone.WAITING
            observed.size < f.statusIds.distinct().size -> "상태 행 ${observed.size}/${f.statusIds.distinct().size}개" to OpticalStatusTone.NEUTRAL
            else -> "상태 ${observed.size}개 연결" to OpticalStatusTone.NEUTRAL
        }
    }
    val withRows = catalog.features.count { present(it).isNotEmpty() }
    val withIssues = catalog.features.count { f -> issues(f).any { it.kind != NexusKind.OBSERVATION_GAP } }
    // Keep the search input directly reachable while moving summary/toggle below the map
    // so the minimap stays visible in the first viewport even on 320dp large-font screens.
    OpticalSearchField(query, { query = it }, "기능명·ID·상태 검색")
    if (catalogOpen || query.isNotBlank()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf("all" to "전체", "issue" to "확인 필요", "observed" to "상태 행 있음", "unmapped" to "상태 행 없음").forEach { (id, label) ->
                ToolOutlinedButton(onClick = { filter = id }) { Text(if (filter == id) "✓ $label" else label) }
            }
        }
        val matching = catalog.search(query, titles).filter { f ->
            when (filter) {
                "issue" -> issues(f).any { it.kind != NexusKind.OBSERVATION_GAP }
                "observed" -> present(f).isNotEmpty()
                "unmapped" -> present(f).isEmpty()
                else -> true
            }
        }
        val groups = listOf("base" to "공통 기반", "core" to "기존 주력", "work" to "업무·기억", "extra" to "확장")
        fun bucket(f: NexusFeatureCatalog.Feature): String = when {
            f.id.startsWith("B") -> "base"
            f.id.drop(1).toInt() <= 14 -> "core"
            f.id.drop(1).toInt() <= 24 -> "work"
            else -> "extra"
        }
        val shown = if (query.isNotBlank() || filter != "all") matching else matching.filter { bucket(it) == group }
        if (query.isBlank() && filter == "all") FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            groups.forEach { (id, label) ->
                ToolOutlinedButton(onClick = { group = id }) { Text(if (group == id) "✓ $label" else label) }
            }
        }
        Note("검색·필터 결과 ${matching.size}개 · 표시 ${shown.size}개")
        shown.forEach { f ->
            val (label, tone) = flag(f)
            Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(OpticalControlShape)
                .clickable(role = Role.Button) {
                    query = ""; catalogOpen = false; select(f.id)
                    returnToMonitor()
                }
                .testTag("nexus-catalog-feature-${f.id}")
                .padding(vertical = 6.dp, horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(f.id + " " + f.title, style = MaterialTheme.typography.titleSmall)
                OpticalStateLine(label, tone)
            }
        }
        if (shown.isEmpty()) Note("조건에 맞는 기능이 없습니다.")
    }
    NexusDesignGraph(current.id, snapshot, ::flag, { id -> query = ""; catalogOpen = false; select(id) }, openEvidence,
        navigation = {
            Text("대표 기능 ${catalog.features.size} · 설계 연결 ${catalog.edgeCount}", style = MaterialTheme.typography.titleSmall)
            Note("현재 상태 행 연결 ${withRows}개 기능 · 확인할 관련 상태 ${withIssues}개 기능")
            TextButton(onClick = { catalogOpen = !catalogOpen },
                modifier = Modifier.testTag("nexus-catalog-toggle")) {
                Text(if (catalogOpen) "기능 목록 접기" else "전체 기능 목록 (${catalog.features.size})")
            }
            // Selection-specific actions follow the map instead of displacing it.
            TextButton(onClick = { openEvidence(null) },
                modifier = Modifier.testTag("nexus-to-observed")) { Text("관측 관계도 전환") }
            TextButton(onClick = openComponents,
                modifier = Modifier.testTag("nexus-components-open")) {
                Text("${current.id} ${current.title} · 내부 구성 지도")
            }
            current.statusIds.distinct().forEach { id ->
                val sharedCount = catalog.forStatus(id).size
                if (sharedCount > 1) TextButton(onClick = { openSharedStatus(id) },
                    modifier = Modifier.testTag("nexus-feature-shared-$id")) {
                    Text("${snapshot.row(id)?.title ?: id} · 공유 상태 지도 (${sharedCount}개 기능)")
                }
            }
            navigation()
        })
    Note("설계 관계 · 실제 통신 및 장애 전파는 미확인. 여러 기능이 같은 상태를 공유할 수 있습니다.")
    val before = catalog.upstream(current.id)
    val after = catalog.downstream(current.id)
    // Actual drawn branch spine. The labels and selectable cards are the
    // equivalent accessible representation; line geometry is decorative.
    @Composable
    fun branch(f: NexusFeatureCatalog.Feature, upstream: Boolean, first: Boolean, last: Boolean) {
        val (label, tone) = flag(f)
        val ink = colors.outline
        Row(Modifier.fillMaxWidth().drawBehind {
            val x = 10.dp.toPx()
            val edge = 24.dp.toPx()
            val y = size.height / 2
            val w = 1.dp.toPx()
            val arrow = 3.dp.toPx()
            val fromY = if (upstream && first) y else 0f
            val toY = if (!upstream && last) y else size.height
            drawLine(ink, Offset(x, fromY), Offset(x, toY), strokeWidth = w)
            drawLine(ink, Offset(x, y), Offset(edge, y), strokeWidth = w)
            val tip = if (upstream) x else edge
            val tail = if (upstream) tip + arrow else tip - arrow
            drawLine(ink, Offset(tail, y - arrow), Offset(tip, y), strokeWidth = w)
            drawLine(ink, Offset(tail, y + arrow), Offset(tip, y), strokeWidth = w)
        }, verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.width(24.dp))
            Column(Modifier.weight(1f).padding(vertical = 3.dp).heightIn(min = 48.dp).clip(OpticalControlShape)
                .border(1.dp, colors.outlineVariant, OpticalControlShape)
                .clickable(role = Role.Button) {
                    catalogOpen = false
                    select(f.id)
                    returnToMonitor()
                }
                .padding(8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(f.id + " " + f.title, style = MaterialTheme.typography.titleSmall)
                OpticalStateLine(label, tone)
            }
        }
    }
    Column(Modifier.fillMaxWidth().clip(OpticalControlShape).border(2.dp, colors.primary, OpticalControlShape)
        .padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(current.id + " " + current.title, style = MaterialTheme.typography.titleMedium)
        val (label, tone) = flag(current)
        OpticalStateLine(label, tone)
        Note("직접 후속 ${after.size}개 · 설계상 전체 후속 후보 ${catalog.descendants(current.id).size}개")
        if (current.statusIds.isNotEmpty()) ToolOutlinedButton(onClick = { openEvidence(current.id) },
            modifier = Modifier.fillMaxWidth()) { Text("이 기능의 관측 연결망") }
        if (NexusTimeline.Lane.entries.any { lane -> nexusTimelineStatusIds(lane).any { it in current.statusIds } })
            ToolOutlinedButton(onClick = { openTimeline(current.id) }, modifier = Modifier.fillMaxWidth()) { Text("이 기능의 관측 이력") }
        if (current.statusIds.isEmpty()) Note("이 기능의 진단 상태는 아직 연결되지 않았습니다.")
        current.statusIds.forEach { id ->
            val row = snapshot.row(id)
            if (row == null) Note("$id · 현재 상태 행 없음")
            else {
                HorizontalDivider(color = colors.outlineVariant)
                Text(row.title, style = MaterialTheme.typography.titleSmall)
                OpticalStateLine(row.status.label, statusTone(row.status.phase))
                Note(row.detail)
                issuesByNode[id].orEmpty().forEach { issue ->
                    OpticalStateLine(issue.label, when (issue.kind) {
                        NexusKind.ERROR -> OpticalStatusTone.ERROR
                        NexusKind.ACTION_REQUIRED, NexusKind.RESTRICTION -> OpticalStatusTone.ACTION
                        NexusKind.OBSERVATION_GAP -> OpticalStatusTone.NEUTRAL
                    })
                    Text(issue.reason + if (issue.facts.isBlank()) "" else " · " + issue.facts,
                        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
                ToolOutlinedButton(onClick = { go(row.route) }) { Text("관련 기능 열기") }
            }
        }
    }
    Text("직접 선행 ${before.size}개", style = MaterialTheme.typography.labelLarge)
    if (before.isEmpty()) Note("원장에 직접 선행 관계가 명시되지 않음")
    else Column { before.forEachIndexed { index, f -> branch(f, true, index == 0, index == before.lastIndex) } }
    Text("직접 후속 ${after.size}개", style = MaterialTheme.typography.labelLarge)
    if (after.isEmpty()) Note("원장에 직접 후속 관계가 명시되지 않음")
    else Column { after.forEachIndexed { index, f -> branch(f, false, index == 0, index == after.lastIndex) } }
    if (current.statusIds.isNotEmpty()) {
        NexusBoundaryMonitor(snapshot, current.statusIds.toSet())
        if (snapshot.resources.any { e -> e.kind.related.any { it in current.statusIds } })
            NexusResourceMonitor(snapshot, go, current.statusIds.toSet())
    }
}


/** Direct registry membership and reference processing order are separate
 * views. Never promote a reference arrow to observed runtime delivery. */
@Composable
private fun NexusFeatureComponents(snapshot: NexusSnapshot, feature: NexusFeatureCatalog.Feature,
                                   go: (String) -> Unit, openSharedStatus: (String) -> Unit,
                                   openTimeline: (String) -> Unit, back: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val directIds = feature.statusIds.distinct()
    val paths = nexusPaths.filter { it.id in nexusFeatureReferencePaths[feature.id].orEmpty() }
    var pathId by rememberSaveable(feature.id) { mutableStateOf("") }
    var chosen by rememberSaveable(feature.id, pathId) { mutableStateOf<String?>(null) }
    val reference = paths.firstOrNull { it.id == pathId }
    val ids = reference?.nodes?.distinct() ?: directIds
    val related = ids.toSet()
    val boundaries = snapshot.boundaries.filter { e -> e.kind.related.any { it in related } }
    val resources = snapshot.resources.filter { e -> e.kind.related.any { it in related } }
    val uniqueIssues = snapshot.issues.filter { it.nodeId in related }.distinctBy { it.id }
    Text("${feature.id} ${feature.title} · 내부 구성 지도", style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.testTag("nexus-components-title"))
    ToolOutlinedButton(onClick = back, modifier = Modifier.fillMaxWidth().testTag("nexus-components-return")) {
        Text("전체 기능 지도로 돌아가기")
    }
    Note("등록 구성과 참고 처리 단계입니다. 실제 소스 호출 그래프·동일 실행의 전달 순서는 아닙니다.")
    if (paths.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        (listOf("" to "직접 등록 상태") + paths.map { it.id to it.label }).forEach { (id, label) ->
            ToolOutlinedButton(onClick = { pathId = id; chosen = null },
                modifier = Modifier.semantics { stateDescription = if (pathId == id) "선택됨" else "선택 안 됨" }
                    .testTag("nexus-components-mode-${id.ifEmpty { "direct" }}")) {
                Text(if (pathId == id) "✓ $label" else label)
            }
        }
    }
    Text("구성 상태 ${ids.size}개 · 현재 행 ${ids.count { snapshot.row(it) != null }}개 · 고유 문제 ${uniqueIssues.size}건",
        style = MaterialTheme.typography.labelLarge, modifier = Modifier.testTag("nexus-components-summary"))
    Note("상태 ID 연관 경계 ${boundaries.size}개 · 자원 ${resources.size}개")
    Note("같은 상태 ID를 쓰는 다른 기능의 관측도 포함될 수 있습니다. 이 경로의 실측 성공·장애 근거는 아닙니다.")
    if (ids.isEmpty()) Note("직접 등록 상태 없음 · 내부 구성 및 관측 근거 미연결")
    else {
        Text(if (reference == null) "직접 상태 연결" else "참고 처리 순서 · ${reference.label}",
            style = MaterialTheme.typography.titleSmall)
        Note(if (reference == null) "점선 분기: 등록 상태 ID 연결, 방향 없음"
            else "점선 화살표: 기존 참고 순서, 실제 호출·전달 측정 아님")
        Column(Modifier.fillMaxWidth().clip(OpticalControlShape).border(1.dp, colors.outlineVariant, OpticalControlShape)
            .padding(8.dp).testTag("nexus-components-topology")) {
            if (reference == null) Text("${feature.id} ${feature.title}", style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.fillMaxWidth().padding(8.dp))
            ids.forEachIndexed { index, id ->
                val row = snapshot.row(id)
                val problems = uniqueIssues.filter { it.nodeId == id }
                val tone = when {
                    problems.any { it.kind == NexusKind.ERROR } -> OpticalStatusTone.ERROR
                    problems.any { it.kind != NexusKind.OBSERVATION_GAP } -> OpticalStatusTone.ACTION
                    row == null || problems.any { it.kind == NexusKind.OBSERVATION_GAP } -> OpticalStatusTone.NEUTRAL
                    else -> statusTone(row.status.phase)
                }
                val selected = chosen == id
                val ink = colors.outline
                if (reference != null && index > 0) Box(Modifier.fillMaxWidth().height(20.dp).drawBehind {
                    val x = size.width / 2
                    val a = 4.dp.toPx()
                    val w = 1.5.dp.toPx()
                    drawLine(ink, Offset(x, 0f), Offset(x, size.height), strokeWidth = w,
                        pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx())))
                    drawLine(ink, Offset(x-a, size.height-a), Offset(x, size.height), strokeWidth = w)
                    drawLine(ink, Offset(x+a, size.height-a), Offset(x, size.height), strokeWidth = w)
                })
                Row(Modifier.fillMaxWidth().drawBehind {
                    if (reference == null) {
                        val x = 10.dp.toPx()
                        val y = size.height / 2
                        val dash = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))
                        drawLine(ink, Offset(x, 0f), Offset(x, if (index == ids.lastIndex) y else size.height),
                            strokeWidth = 1.5.dp.toPx(), pathEffect = dash)
                        drawLine(ink, Offset(x, y), Offset(24.dp.toPx(), y), strokeWidth = 1.5.dp.toPx(), pathEffect = dash)
                    }
                }, verticalAlignment = Alignment.CenterVertically) {
                    if (reference == null) Spacer(Modifier.width(24.dp))
                    Column(Modifier.weight(1f).heightIn(min = 48.dp).clip(OpticalControlShape)
                        .border(if (selected) 2.dp else 1.dp,
                            if (selected) colors.primary else colors.outlineVariant, OpticalControlShape)
                        .selectable(selected = selected, role = Role.Button) { chosen = if (selected) null else id }
                        .testTag("nexus-component-node-$id").padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text((if (reference == null) "" else "${index+1}. ") + (row?.title ?: id),
                            style = MaterialTheme.typography.titleSmall)
                        OpticalStateLine(row?.status?.label ?: "현재 상태 행 없음",
                            statusTone(row?.status?.phase ?: Phase.UNKNOWN))
                        if (problems.isNotEmpty()) OpticalStateLine(
                            "오류 ${problems.count { it.kind == NexusKind.ERROR }} · 확인·제한 ${problems.count { it.kind == NexusKind.ACTION_REQUIRED || it.kind == NexusKind.RESTRICTION }} · 공백 ${problems.count { it.kind == NexusKind.OBSERVATION_GAP }}",
                            tone)
                        Note((if (id in directIds) "직접 등록" else "참고 경로 연관") +
                            " · 경계 ${boundaries.count { id in it.kind.related }} · 자원 ${resources.count { id in it.kind.related }}")
                    }
                }
            }
        }
        val selectedId = chosen?.takeIf { it in related }
        if (selectedId == null) Note("구성 상태를 선택하면 해당 상태의 원래 관측 근거가 열립니다.")
        else {
            val row = snapshot.row(selectedId)
            val selectedIssues = uniqueIssues.filter { it.nodeId == selectedId }
            Column(Modifier.fillMaxWidth().clip(OpticalControlShape).border(1.dp, colors.primary, OpticalControlShape)
                .padding(10.dp).testTag("nexus-component-detail-$selectedId"), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(row?.title ?: selectedId, style = MaterialTheme.typography.titleSmall)
                Note("상태 ID · $selectedId")
                if (row == null) Note("현재 상태 행 없음") else {
                    OpticalStateLine(row.status.label, statusTone(row.status.phase))
                    Note(row.detail)
                    ToolOutlinedButton(onClick = { go(row.route) }) { Text("관련 기능 열기") }
                }
                Text("고유 문제 ${selectedIssues.size}건", style = MaterialTheme.typography.labelLarge)
                if (selectedIssues.isEmpty()) Note("등록 문제 관측 없음 · 정상 보장 아님")
                selectedIssues.forEach { issue ->
                    OpticalStateLine(issue.label, when (issue.kind) {
                        NexusKind.ERROR -> OpticalStatusTone.ERROR
                        NexusKind.ACTION_REQUIRED, NexusKind.RESTRICTION -> OpticalStatusTone.ACTION
                        NexusKind.OBSERVATION_GAP -> OpticalStatusTone.NEUTRAL
                    })
                    Note(issue.reason + if (issue.facts.isBlank()) "" else " · " + issue.facts)
                }
                if (NexusFeatureCatalog.forStatus(selectedId).size > 1)
                    ToolOutlinedButton(onClick = { openSharedStatus(selectedId) }) { Text("공유 상태 지도") }
                if (boundaries.any { selectedId in it.kind.related })
                    NexusBoundaryMonitor(snapshot, setOf(selectedId))
                else Note("이 상태에 등록된 전달 경계 없음")
                if (resources.any { selectedId in it.kind.related })
                    NexusResourceMonitor(snapshot, go, setOf(selectedId))
                else Note("이 상태에 등록된 자원 관측 없음")
            }
        }
    }
    if (NexusTimeline.Lane.entries.any { lane -> nexusTimelineStatusIds(lane).any { it in directIds } })
        ToolOutlinedButton(onClick = { openTimeline(feature.id) }, modifier = Modifier.fillMaxWidth()) {
            Text("대표 기능의 관측 이력")
        }
}

/** Compact independent boundary components. Shared endpoints are merged only
 * when their registered IDs match; no edge is inferred from adjacent labels. */
@Composable
private fun NexusBoundaryTopology(
    visible: List<NexusBoundaries.Observation>, chosen: String?,
    endpoint: (String) -> String, label: (NexusBoundaries.Outcome) -> String,
    tone: (NexusBoundaries.Outcome) -> OpticalStatusTone, choose: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val byKind = visible.associateBy { it.kind }
    val chains = remember {
        val kinds = NexusBoundaries.Kind.entries
        val targets = kinds.map { it.to }.toSet()
        val used = mutableSetOf<NexusBoundaries.Kind>()
        val rows = mutableListOf<List<NexusBoundaries.Kind>>()
        // The registered boundary catalog consists of independent paths.
        // Preserve any future branching/cyclic edge as its own row rather than drop it.
        for (root in kinds.filter { it.from !in targets } + kinds) {
            if (!used.add(root)) continue
            val chain = mutableListOf(root)
            while (true) {
                val next = kinds.filter { it.from == chain.last().to && it !in used }
                if (next.size != 1 || chain.size >= 2) break
                chain.add(next.single())
                used.add(next.single())
            }
            rows.add(chain)
        }
        rows
    }
    // Split a filtered path into its actually visible contiguous fragments.
    // An omitted boundary must not create an implied edge.
    val rows = chains.flatMap { chain ->
        val fragments = mutableListOf<MutableList<NexusBoundaries.Observation>>()
        var current: MutableList<NexusBoundaries.Observation>? = null
        chain.forEach { kind ->
            val observation = byKind[kind]
            if (observation == null) current = null
            else {
                val fragment = current ?: mutableListOf<NexusBoundaries.Observation>().also { fragments.add(it); current = it }
                fragment.add(observation)
            }
        }
        fragments
    }
    @Composable fun endpointNode(id: String) {
        Column(Modifier.width(112.dp).heightIn(min = 76.dp)
            .clip(OpticalControlShape).background(colors.surfaceVariant.copy(alpha = 0.42f))
            .border(1.dp, colors.outlineVariant, OpticalControlShape).padding(8.dp),
            verticalArrangement = Arrangement.Center) {
            Text(endpoint(id), style = MaterialTheme.typography.labelLarge)
        }
    }
    Note("독립 경계 지도 · 같은 끝점 ID만 공유 · 가로 이동 가능")
    Column(Modifier.fillMaxWidth().clip(OpticalControlShape)
        .border(1.dp, colors.outlineVariant, OpticalControlShape)
        .horizontalScroll(rememberScrollState()).padding(8.dp)
        .testTag("nexus-boundary-topology"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        rows.forEach { row ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                endpointNode(row.first().kind.from)
                row.forEach { e ->
                    val selected = chosen == e.kind.name
                    val ink = when (e.outcome) {
                        NexusBoundaries.Outcome.ERROR -> colors.error
                        NexusBoundaries.Outcome.RESTRICTED -> colors.tertiary
                        NexusBoundaries.Outcome.OBSERVED -> colors.primary
                        else -> colors.onSurfaceVariant
                    }
                    Column(Modifier.width(88.dp).heightIn(min = 76.dp).clip(OpticalControlShape)
                        .border(if (selected) 2.dp else 1.dp,
                            if (selected) colors.primary else colors.outlineVariant, OpticalControlShape)
                        .selectable(selected = selected, role = Role.Button) { choose(e.kind.name) }
                        .semantics { contentDescription = e.kind.label + " · " + label(e.outcome) }
                        .testTag("nexus-boundary-map-${e.kind.name}").padding(4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        OpticalStateLine(label(e.outcome), tone(e.outcome))
                        Box(Modifier.fillMaxWidth().height(22.dp).drawBehind {
                            val y = size.height / 2
                            val arrow = 5.dp.toPx()
                            val stroke = 1.5.dp.toPx()
                            val dash = if (e.outcome == NexusBoundaries.Outcome.OBSERVED) null else
                                androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))
                            drawLine(ink, Offset(2f,y),Offset(size.width-2f,y),strokeWidth=stroke,pathEffect=dash)
                            drawLine(ink,Offset(size.width-arrow-2f,y-arrow),Offset(size.width-2f,y),strokeWidth=stroke)
                            drawLine(ink,Offset(size.width-arrow-2f,y+arrow),Offset(size.width-2f,y),strokeWidth=stroke)
                        })
                    }
                    endpointNode(e.kind.to)
                }
            }
        }
    }
}

/** A selected resource and the exact registered state/feature associations.
 * No inferred connections between features, and no claim of concurrent use. */
@Composable
private fun NexusResourceTopology(snapshot: NexusSnapshot, observation: NexusResources.Observation,
                                  label: String, selectFeature: (String) -> Unit) {
    val ids = observation.kind.related.distinct()
    val catalog = NexusFeatureCatalog
    val features = ids.flatMap(catalog::forStatus).distinctBy { it.id }
    val colors = MaterialTheme.colorScheme
    val fontScale = LocalDensity.current.fontScale.coerceIn(1f, 2f)
    val cardWidth = (142f * minOf(fontScale, 1.4f)).dp
    val cardHeight = (86f * fontScale).dp
    val stepY = cardHeight + 14.dp
    val gap = 38.dp
    val inset = 8.dp
    val middleX = inset + cardWidth + gap
    val rightX = middleX + cardWidth + gap
    val rows = maxOf(ids.size, features.size, 1)
    val height = inset * 2 + cardHeight + stepY * (rows-1)
    fun top(index: Int, count: Int) = inset + stepY * (index + (rows-count)/2f)
    val rootTop = top(0,1)
    val tone = when (observation.state) {
        NexusResources.State.RESTRICTED -> OpticalStatusTone.ACTION
        NexusResources.State.ACTIVE -> OpticalStatusTone.ACTIVE
        NexusResources.State.WAITING -> OpticalStatusTone.WAITING
        else -> OpticalStatusTone.NEUTRAL
    }
    val rootInk = when (tone) {
        OpticalStatusTone.ACTION -> colors.tertiary
        OpticalStatusTone.ACTIVE -> colors.primary
        else -> colors.outline
    }
    Note("자원 — 등록 상태 — 관련 기능 · 점선은 상태 연결이며 점유·충돌 판정이 아님")
    Box(Modifier.fillMaxWidth().clip(OpticalControlShape).border(1.dp, colors.outlineVariant, OpticalControlShape)
        .horizontalScroll(rememberScrollState()).testTag("nexus-resource-topology")) {
        Box(Modifier.size(rightX+cardWidth+inset,height).drawBehind {
            val dash = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(),3.dp.toPx()))
            fun link(x1: Float,y1: Float,x2: Float,y2: Float,ink: Color) {
                val mid = (x1+x2)/2f
                val path = androidx.compose.ui.graphics.Path().apply {
                    moveTo(x1,y1); lineTo(mid,y1); lineTo(mid,y2); lineTo(x2,y2)
                }
                drawPath(path,ink,style=androidx.compose.ui.graphics.drawscope.Stroke(width=1.2.dp.toPx(),pathEffect=dash))
            }
            ids.forEachIndexed { i,id ->
                val y = (top(i,ids.size)+cardHeight/2).toPx()
                link((inset+cardWidth).toPx(),(rootTop+cardHeight/2).toPx(),middleX.toPx(),y,rootInk)
                features.forEachIndexed { j,f ->
                    if (id in f.statusIds) link((middleX+cardWidth).toPx(),y,rightX.toPx(),
                        (top(j,features.size)+cardHeight/2).toPx(),colors.outline)
                }
            }
        }) {
            Column(Modifier.offset(x=inset,y=rootTop).size(cardWidth,cardHeight)
                .clip(OpticalControlShape).background(colors.surface)
                .border(2.dp,rootInk,OpticalControlShape).padding(8.dp),verticalArrangement=Arrangement.Center) {
                Text(observation.kind.label,style=MaterialTheme.typography.labelLarge,maxLines=2,
                    overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                OpticalStateLine(label,tone)
            }
            ids.forEachIndexed { i,id ->
                val row = snapshot.row(id)
                Column(Modifier.offset(x=middleX,y=top(i,ids.size)).size(cardWidth,cardHeight)
                    .clip(OpticalControlShape).background(colors.surface)
                    .border(1.dp,colors.outlineVariant,OpticalControlShape).padding(8.dp),verticalArrangement=Arrangement.Center) {
                    Text(row?.title ?: id,style=MaterialTheme.typography.labelLarge,maxLines=2,
                        overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    if (row != null) OpticalStateLine(row.status.label,statusTone(row.status.phase))
                    else Note("현재 상태 행 없음")
                }
            }
            features.forEachIndexed { i,f ->
                Column(Modifier.offset(x=rightX,y=top(i,features.size)).size(cardWidth,cardHeight)
                    .clip(OpticalControlShape).background(colors.surface)
                    .border(1.dp,colors.outlineVariant,OpticalControlShape)
                    .clickable(role=Role.Button) { selectFeature(f.id) }
                    .testTag("nexus-resource-feature-${f.id}").padding(8.dp),verticalArrangement=Arrangement.Center) {
                    Text(f.id,style=MaterialTheme.typography.labelMedium,color=colors.primary)
                    Text(f.title,style=MaterialTheme.typography.labelLarge,maxLines=2,
                        overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            }
        }
    }
    Note("등록 상태 ${ids.size}개 · 관련 기능 ${features.size}개 · 관련 기능을 누르면 설계 지도로 이동")
}

/** Real observed boundaries remain distinct from the roadmap's design edges. */
@Composable
private fun NexusBoundaryMonitor(snapshot: NexusSnapshot, related: Set<String>? = null,
                                 only: NexusBoundaries.Kind? = null) {
    val selected = snapshot.boundaries.filter { e -> (only == null || e.kind == only) &&
        (related == null || e.kind.related.any { it in related }) }
    val colors = MaterialTheme.colorScheme
    Text("휴대폰 관측 경계", style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.testTag("nexus-boundary-detail"))
    Note("각 단계의 독립 관측 · 동일 실행의 종단 간 성공이나 실제 HUD 표시를 의미하지 않습니다.")
    if (selected.isEmpty()) Note("이 기능의 관측 경계는 아직 연결되지 않았습니다.")
    selected.forEach { e ->
        val (label,tone) = when (e.outcome) {
            NexusBoundaries.Outcome.OBSERVED -> "관측됨" to OpticalStatusTone.NEUTRAL
            NexusBoundaries.Outcome.WAITING -> "대기" to OpticalStatusTone.NEUTRAL
            NexusBoundaries.Outcome.RESTRICTED -> "제한" to OpticalStatusTone.ACTION
            NexusBoundaries.Outcome.ERROR -> "오류" to OpticalStatusTone.ERROR
            NexusBoundaries.Outcome.INACTIVE -> "비활성" to OpticalStatusTone.NEUTRAL
            NexusBoundaries.Outcome.UNKNOWN -> "미확인" to OpticalStatusTone.NEUTRAL
        }
        val description = when (e.reason) {
            "FULL_LINK" -> "현재 전체 연결 상태"
            "STATUS_AND_SETTINGS_REPLY" -> "기기 상태·설정 회신 확인"
            "STATUS_ONLY" -> "상태 회신만 확인"
            "SETTINGS_ONLY" -> "설정 회신만 확인"
            "READBACK_FAILED" -> "기기 응답 실패"
            "NO_RECENT_PACKET" -> "최근 패킷 없음 · 무음 가능"
            "PACKET_RECEIVED" -> "현재 디코더 패킷 수신"
            "PACKET_SEEN_BEFORE_DECODER_FAILURE" -> "디코더 실패 전 패킷 수신 이력"
            "PCM_RECEIVED" -> "최근 PCM 출력 관측"
            "PCM_STALLED" -> "패킷 수신 중 PCM 출력 지연"
            "DECODER_FAILED" -> "디코더 실패"
            "MEDIA_NONZERO_SEEN" -> "캡처 중 비무음 PCM 관측 이력"
            "MEDIA_PCM_SILENT" -> "PCM은 수신됨 · 무음"
            "MEDIA_FINAL_SEEN" -> "현재 캡처 확정 인식 이력"
            "CURRENT_CONTENT_WRITE_MATCH" -> "현재 내용의 로컬 쓰기 완료"
            "PHYSICAL_HUD_UNOBSERVED" -> "실제 안경 표시 확인 필요"
            "SELECTED_INSTRUCTION_PRESENT" -> "선택 안내 보존됨 · 최신 여부 미확인"
            "SPP_INCOMPLETE" -> "BLE만 연결"
            "BLUETOOTH_PERMISSION" -> "블루투스 권한 필요"
            "NOTIFICATION_PERMISSION" -> "알림 접근 권한 필요"
            "LISTENER_NOT_CONNECTED" -> "알림 리스너 미연결"
            "HUD_ERROR_PRESENT" -> "화면 오류 정보 있음"
            "HUD_YIELDED" -> "표시 소유권 양보"
            "PAGE_PAUSED" -> "페이지 일시정지"
            "SERVICE_UNAVAILABLE" -> "서비스 상태 미확인"
            "FULL_LINK_NOT_CURRENT" -> "현재 전체 연결 미확인"
            "LINK_CLOSING" -> "연결 해제 중"
            "LINK_PENDING" -> "연결·재연결 대기"
            "LINK_DISCONNECTED" -> "현재 미연결"
            "LINK_UNKNOWN" -> "연결 상태 미확인"
            "READBACK_PENDING" -> "기기 응답 대기"
            "DECODER_INACTIVE" -> "오디오 디코더 비활성"
            "PACKET_EVIDENCE_UNKNOWN" -> "패킷 수신 근거 부족"
            "PCM_WITH_LOSS" -> "PCM 수신 · 누락 관측"
            "PCM_EVIDENCE_UNKNOWN" -> "PCM 출력 근거 부족"
            "WAITING_PACKET" -> "패킷 수신 대기"
            "WAITING_PCM" -> "PCM 디코딩 대기"
            "MEDIA_CAPTURE_ERROR" -> "재생음 캡처 오류"
            "MEDIA_INACTIVE" -> "재생음 캡처 비활성"
            "MEDIA_LOSS_OBSERVED" -> "재생음 캡처 누락 관측"
            "MEDIA_PCM_PENDING" -> "재생음 PCM 수신 대기"
            "NO_CURRENT_MEDIA_ATTEMPT" -> "현재 캡처 시도 없음"
            "MEDIA_FINAL_PENDING" -> "확정 인식 대기"
            "NO_APP_PAGE" -> "앱 관리 페이지 없음"
            "CURRENT_CONTENT_WRITE_PENDING" -> "현재 내용 쓰기 완료 대기"
            "NAV_FEED_OFF" -> "알림 기반 길 안내 꺼짐"
            "INSTRUCTION_PENDING" -> "선택 안내 대기"
            else -> "관측 상태 미확인"
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(24.dp).drawBehind {
                val y = size.height / 2
                val w = 1.5.dp.toPx()
                val ink = when (e.outcome) {
                    NexusBoundaries.Outcome.ERROR -> colors.error
                    NexusBoundaries.Outcome.RESTRICTED -> colors.tertiary
                    else -> colors.onSurfaceVariant
                }
                drawLine(ink, Offset(0f,y), Offset(size.width,y), strokeWidth = w,
                    pathEffect = if (e.outcome == NexusBoundaries.Outcome.OBSERVED) null else androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(),3.dp.toPx())))
                drawLine(ink, Offset(size.width-4.dp.toPx(),y-4.dp.toPx()),Offset(size.width,y),strokeWidth=w)
                drawLine(ink, Offset(size.width-4.dp.toPx(),y+4.dp.toPx()),Offset(size.width,y),strokeWidth=w)
            })
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(e.kind.label, style = MaterialTheme.typography.titleSmall)
                OpticalStateLine("$label · $description", tone)
                if (e.facts.isNotBlank()) Note(e.facts)
            }
        }
    }
}


@Composable
private fun NexusResourceMonitor(snapshot: NexusSnapshot, go: (String) -> Unit, related: Set<String>? = null,
                                 only: NexusResources.Kind? = null) {
    val rows = snapshot.resources.filter { e -> (only == null || e.kind == only) &&
        (related == null || e.kind.related.any { it in related }) }
    val colors = MaterialTheme.colorScheme
    Text("자원·전환 상태", style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.testTag("nexus-resource-detail"))
    Note("앱 활동과 실제 전환 조건 기준 · ASR 엔진·안경 마이크의 독점 소유권은 별도")
    rows.forEach { e ->
        val (label, tone) = when (e.state) {
            NexusResources.State.ACTIVE -> "활동 관측" to OpticalStatusTone.NEUTRAL
            NexusResources.State.WAITING -> "요청·대기" to OpticalStatusTone.NEUTRAL
            NexusResources.State.RESTRICTED -> "제한" to OpticalStatusTone.ACTION
            NexusResources.State.NO_ACTIVITY -> "활동 보고 없음" to OpticalStatusTone.NEUTRAL
            NexusResources.State.UNKNOWN -> "미확인" to OpticalStatusTone.NEUTRAL
            NexusResources.State.PASS -> "현재 검사 통과" to OpticalStatusTone.NEUTRAL
        }
        val reason = when (e.reason) {
            "SERVICE_UNAVAILABLE" -> "서비스 미연결"
            "LINK_NOT_CURRENT" -> "현재 전체 연결 확인 필요"
            "VOICE_SOURCE_PRESENT" -> "음성 전송 소스 활성"
            "NATIVE_WAKE_ACTIVE" -> "안경 자체 호출 활성"
            "PEER_EXIT_UNCONFIRMED" -> "안경 음성 페이지 종료 응답 대기"
            "NO_TRANSPORT_SOURCE" -> "전송 소스·호출·열린 음성 페이지 없음"
            "TRANSPORT_NOT_READ" -> "전송 상태 읽기 불가"
            "PAGE_CLOSING" -> "페이지 종료 중"
            "PAGE_PAUSED" -> "페이지 일시정지"
            "PAGE_AUDIO_REQUESTED" -> "페이지 오디오 요청 · 실제 소유권 미확인"
            "DECODER_OWNER_UNKNOWN" -> "디코더 작동 · 페이지 소유권 미확인"
            "NO_PAGE_AUDIO_REQUEST" -> "페이지 오디오 요청 없음"
            "DEVICE_RECORDER_OCCUPIED" -> "안경 자체 녹음 중·일시정지 상태"
            "DEVICE_RECORDER_IDLE_REPORTED" -> "안경 자체 녹음 유휴 응답"
            "DEVICE_RECORDER_UNCONFIRMED" -> "안경 자체 녹음 상태 미확인"
            "PHONE_INPUT_ACTIVE" -> "휴대폰 음성 입력 중"
            "PHONE_INPUT_PROCESSING" -> "음성 입력 처리 중"
            "NO_PHONE_INPUT_REPORTED" -> "휴대폰 질문 입력 없음"
            "ASR_RELATED_WORKLOAD" -> "관련 작업 관측 · 엔진 점유 미확인"
            "NO_ASR_WORKLOAD_REPORTED" -> "등록된 음성 인식 관련 작업 없음"
            "MOBILE_AI_RUNNING" -> "휴대폰 AI 작업 진행"
            "VOICE_AI_PENDING" -> "음성 질문·응답 대기"
            "NO_MOBILE_AI_ACTIVITY" -> "휴대폰 AI 활동 없음"
            "PC_RUNNING" -> "PC 작업 진행"
            "NO_PC_ACTIVITY" -> "PC 작업 활동 없음"
            "TTS_PLAYING" -> "음성 출력 작동"
            "NO_TTS_ACTIVITY" -> "음성 출력 활동 없음"
            "HUD_YIELDED" -> "안경 표시 소유권 양보"
            "HUD_ERROR_REPORTED" -> "안경 화면 오류 정보 있음"
            "APP_DISPLAY_INTENT" -> "앱 화면 의도·세션 존재"
            "NO_APP_DISPLAY_INTENT" -> "앱 관리 화면 의도 없음"
            "LINK_REQUIRED" -> "안경 전체 연결 필요"
            "HOME_CONFLICT_ROUTE" -> "홈 기록 진입 제한 · 관련 기능 확인"
            "NO_HOME_CONFLICT_REPORTED" -> "홈 충돌 표시 없음 · 서비스 실행 허가는 별도"
            "UI_SWITCH_GUARD" -> "앱의 모델 전환 조건 미충족"
            "SERVICE_SWITCH_GUARD" -> "서비스의 모델 전환 조건 미충족"
            "SWITCH_PREDICATES_PASS" -> "앱·서비스의 현재 검사 통과"
            "SERVICE_SWITCH_UNKNOWN" -> "서비스 모델 전환 조건 미확인"
            else -> "상태 미확인"
        }
        Column(Modifier.fillMaxWidth().clip(OpticalControlShape)
            .border(1.dp, colors.outlineVariant, OpticalControlShape).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(e.kind.label, style = MaterialTheme.typography.titleSmall)
            OpticalStateLine("$label · $reason", tone)
            if (e.facts.isNotBlank()) Note(e.facts)
            if (e.kind == NexusResources.Kind.RECORD_ENTRY && e.reason == "HOME_CONFLICT_ROUTE") {
                val route = e.facts.substringAfter(" route=", "")
                if (route in setOf("records","korean-wake","caption-media-start","captions","teleprompter","navigation","ai","record-migration","display-controls"))
                    ToolOutlinedButton(onClick = { go(route) }) { Text("관련 기능 열기") }
            }
        }
    }
}



/** A membership map, not a call graph. One status node is shown once,
 * and each branch is an exact catalog statusIds membership. No arrows. */
@Composable
private fun NexusSharedStatusTopology(snapshot: NexusSnapshot, id: String,
                                      selectFeature: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val features = NexusFeatureCatalog.forStatus(id)
    val row = snapshot.row(id)
    val issues = snapshot.issues.filter { it.nodeId == id }.distinctBy { it.id }
    val errors = issues.count { it.kind == NexusKind.ERROR }
    val checks = issues.count { it.kind == NexusKind.ACTION_REQUIRED || it.kind == NexusKind.RESTRICTION }
    val gaps = issues.count { it.kind == NexusKind.OBSERVATION_GAP }
    val tone = when {
        errors > 0 -> OpticalStatusTone.ERROR
        checks > 0 -> OpticalStatusTone.ACTION
        gaps > 0 || row == null -> OpticalStatusTone.NEUTRAL
        else -> statusTone(row.status.phase)
    }
    Column(Modifier.fillMaxWidth().clip(OpticalControlShape)
        .border(1.dp, colors.outlineVariant, OpticalControlShape)
        .padding(10.dp).testTag("nexus-shared-topology")) {
        Column(Modifier.fillMaxWidth().clip(OpticalControlShape)
            .background(colors.surfaceVariant.copy(alpha = 0.42f))
            .border(1.dp, colors.outline, OpticalControlShape).padding(10.dp)
            .testTag("nexus-shared-status-$id"), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(row?.title ?: id, style = MaterialTheme.typography.titleSmall)
            Note("상태 ID · $id")
            OpticalStateLine(row?.status?.label ?: "현재 상태 행 없음", tone)
            Text("고유 문제 ${issues.size}건 · 직접 연결 기능 ${features.size}개",
                style = MaterialTheme.typography.labelLarge, modifier = Modifier.testTag("nexus-shared-summary"))
            Note("오류 $errors · 확인·제한 $checks · 관측 공백 $gaps")
        }
        // A neutral dashed spine deliberately has no direction or error
        // propagation color. Cards remain individually selectable and readable.
        val ink = colors.outline
        features.forEachIndexed { index, feature ->
            Row(Modifier.fillMaxWidth().drawBehind {
                val x = 12.dp.toPx()
                val y = size.height / 2
                val end = 28.dp.toPx()
                val dash = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))
                drawLine(ink, Offset(x, 0f), Offset(x, if (index == features.lastIndex) y else size.height),
                    strokeWidth = 1.5.dp.toPx(), pathEffect = dash)
                drawLine(ink, Offset(x, y), Offset(end, y), strokeWidth = 1.5.dp.toPx(), pathEffect = dash)
            }, verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.width(28.dp))
                Column(Modifier.weight(1f).heightIn(min = 48.dp).clip(OpticalControlShape)
                    .border(1.dp, colors.outlineVariant, OpticalControlShape)
                    .clickable(role = Role.Button) { selectFeature(feature.id) }
                    .testTag("nexus-shared-feature-${feature.id}").padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("${feature.id} ${feature.title}", style = MaterialTheme.typography.titleSmall)
                    Note("등록 상태 공유 · 설계 지도 열기")
                }
            }
        }
        Note("점선은 같은 상태 ID의 등록 관계입니다. 기능별 실행·실패나 장애 전파를 나타내지 않습니다.")
    }
}

/** Cross-reference existing independent evidence; never promote design dependencies
 * into measured transport edges, or shared status into a root-cause verdict. */
@Composable
private fun NexusEvidenceNetwork(snapshot: NexusSnapshot, go: (String) -> Unit,
                                 focusId: String?, clearFocus: () -> Unit, selectFeature: (String) -> Unit,
                                 openTimeline: (String?) -> Unit, returnToDesign: () -> Unit,
                                 initialSharedId: String? = null) {
    val catalog = NexusFeatureCatalog
    val focus = focusId?.let(catalog.byId::get)
    val scope = focus?.statusIds?.toSet()
    var section by rememberSaveable { mutableStateOf(if (initialSharedId != null) "shared" else "boundary") }
    var spatial by rememberSaveable { mutableStateOf(true) }
    var chosen by rememberSaveable { mutableStateOf(initialSharedId) }
    var attentionOnly by rememberSaveable { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    fun inScope(ids: List<String>) = scope == null || ids.any { it in scope }
    val boundaries = snapshot.boundaries.filter { inScope(it.kind.related) }
    val resources = snapshot.resources.filter { inScope(it.kind.related) }
    val issuesByStatus = snapshot.issues.groupBy { it.nodeId }
    // Use the registry, not the presence of a current issue, as the membership
    // source. Missing status rows and zero issues are not a healthy verdict.
    val shared = catalog.features.flatMap { it.statusIds }.distinct()
        .filter { id -> inScope(listOf(id)) && catalog.forStatus(id).size > 1 }
        .map { id -> id to issuesByStatus[id].orEmpty().distinctBy { it.id } }
        .sortedWith(compareBy(
            { (_, issues) -> if (issues.any { it.kind == NexusKind.ERROR }) 0 else if (issues.any { it.kind != NexusKind.OBSERVATION_GAP }) 1 else if (issues.isNotEmpty()) 2 else 3 },
            { (id, _) -> id }))
    fun boundaryLabel(outcome: NexusBoundaries.Outcome) = when (outcome) {
        NexusBoundaries.Outcome.OBSERVED -> "관측됨"
        NexusBoundaries.Outcome.WAITING -> "대기"
        NexusBoundaries.Outcome.RESTRICTED -> "제한"
        NexusBoundaries.Outcome.ERROR -> "오류"
        NexusBoundaries.Outcome.INACTIVE -> "비활성"
        NexusBoundaries.Outcome.UNKNOWN -> "미확인"
    }
    fun boundaryTone(outcome: NexusBoundaries.Outcome) = when (outcome) {
        NexusBoundaries.Outcome.ERROR -> OpticalStatusTone.ERROR
        NexusBoundaries.Outcome.RESTRICTED -> OpticalStatusTone.ACTION
        else -> OpticalStatusTone.NEUTRAL
    }
    fun resourceLabel(state: NexusResources.State) = when (state) {
        NexusResources.State.ACTIVE -> "활동 관측"
        NexusResources.State.WAITING -> "요청·대기"
        NexusResources.State.RESTRICTED -> "제한"
        NexusResources.State.NO_ACTIVITY -> "활동 보고 없음"
        NexusResources.State.UNKNOWN -> "미확인"
        NexusResources.State.PASS -> "현재 검사 통과"
    }
    fun endpoint(id: String) = when (id) {
        "glasses" -> "안경"
        "phone-transport" -> "휴대폰 연결"
        "device-reply" -> "기기 응답"
        "phone-settings" -> "앱 상태"
        "glasses-audio" -> "안경 음성"
        "phone-packet" -> "패킷 수신"
        "phone-pcm" -> "PCM 디코딩"
        "phone-playback" -> "재생음"
        "media-pcm" -> "미디어 PCM"
        "media-session" -> "미디어 자막"
        "asr-final" -> "확정 인식"
        "phone-page" -> "앱 화면"
        "local-write" -> "로컬 쓰기"
        "physical-hud" -> "실제 안경 표시"
        "android-listener" -> "알림 리스너"
        "navigation-entry" -> "선택 길 안내"
        else -> id
    }
    @Composable
    fun linkedFeatures(ids: List<String>) {
        val features = ids.flatMap(catalog::forStatus).distinctBy { it.id }
        Text("연결된 상태 ID", style = MaterialTheme.typography.labelMedium)
        ids.distinct().forEach { id ->
            val row = snapshot.row(id)
            if (row == null) Note("$id · 현재 상태 행 없음")
            else {
                OpticalStateLine(row.title + " · " + row.status.label, statusTone(row.status.phase))
                ToolOutlinedButton(onClick = { go(row.route) }) { Text("관련 기능 열기") }
            }
        }
        Text("같은 관측과 연결된 설계 기능 ${features.size}개", style = MaterialTheme.typography.labelMedium)
        Note("상태 연결을 공유하는 기능입니다. 실행 여부나 장애 전파는 판정하지 않습니다.")
        features.forEach { feature ->
            ToolOutlinedButton(onClick = { selectFeature(feature.id) }, modifier = Modifier.fillMaxWidth()) {
                Text("지도 · ${feature.id} ${feature.title}")
            }
        }
        if (features.isEmpty()) Note("등록된 설계 기능 연결 없음")
    }
    Text("관측 연결망", style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.testTag("nexus-evidence-title"))
    Note("현재 휴대폰 관측 경계·자원·공유 상태입니다. 동일 실행의 연속 경로나 인과관계는 확인되지 않았습니다.")
    ToolOutlinedButton(onClick = returnToDesign, modifier = Modifier.fillMaxWidth()) { Text("설계 관계도 전환") }
    if (focus != null) {
        Text("범위: ${focus.id} ${focus.title}", style = MaterialTheme.typography.titleSmall)
        ToolOutlinedButton(onClick = { chosen = null; clearFocus() }) { Text("전체 관측 보기") }
    }
    Note("전달 경계 ${boundaries.size}개 · 자원 ${resources.size}개 · 공유 상태 ${shared.size}개 / 문제 관측 ${shared.count { it.second.isNotEmpty() }}개")
    ToolOutlinedButton(onClick = { openTimeline(focusId) }, modifier = Modifier.fillMaxWidth()) { Text("관련 관측 이력") }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        listOf("boundary" to "전달 경계", "resource" to "자원 연결", "shared" to "공유 상태").forEach { (id, label) ->
            ToolOutlinedButton(onClick = { section = id; chosen = null },
                modifier = Modifier.testTag("nexus-evidence-section-$id")) { Text(if (section == id) "✓ $label" else label) }
        }
        ToolOutlinedButton(onClick = { attentionOnly = !attentionOnly; chosen = null }) {
            Text(if (attentionOnly) "✓ 오류·제한만" else "오류·제한만")
        }
    }
    if (section != "shared") ToolOutlinedButton(onClick = { spatial = !spatial }, modifier = Modifier.fillMaxWidth()) {
        Text(if (spatial) "보기: 공간형 지도 · 목록으로 전환" else "보기: 목록 · 공간형 지도로 전환")
    }
    if (section == "boundary") {
        Note("실선은 해당 경계에서 관측된 사실, 점선은 그 밖의 상태입니다. 실선도 종단 간 전달 성공을 뜻하지 않습니다.")
        val visible = boundaries.filter { !attentionOnly || it.outcome in setOf(NexusBoundaries.Outcome.ERROR, NexusBoundaries.Outcome.RESTRICTED) }
        if (visible.isEmpty()) Note("이 범위에 표시할 전달 경계 없음")
        if (spatial && visible.isNotEmpty()) {
            NexusBoundaryTopology(visible, chosen, ::endpoint, ::boundaryLabel, ::boundaryTone) {
                chosen = if (chosen == it) null else it
            }
            if (chosen == null) Note("지도에서 전달 경계를 선택하면 원래 판정 근거가 열립니다.")
        }
        visible.filter { !spatial || chosen == it.kind.name }.forEach { e ->
            val key = e.kind.name
            val selected = chosen == key
            val tone = boundaryTone(e.outcome)
            val ink = when (tone) {
                OpticalStatusTone.ERROR -> colors.error
                OpticalStatusTone.ACTION -> colors.tertiary
                else -> colors.onSurfaceVariant
            }
            Column(Modifier.fillMaxWidth().clip(OpticalControlShape)
                .border(if (selected) 2.dp else 1.dp, if (selected) colors.primary else colors.outlineVariant, OpticalControlShape)
                .padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .clickable(role = Role.Button) { chosen = if (selected) null else key }
                    .testTag("nexus-evidence-boundary-$key"),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(endpoint(e.kind.from), modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                    Box(Modifier.size(30.dp, 24.dp).drawBehind {
                        val y = size.height / 2
                        val w = 1.5.dp.toPx()
                        val a = 4.dp.toPx()
                        drawLine(ink, Offset(0f, y), Offset(size.width, y), strokeWidth = w,
                            pathEffect = if (e.outcome == NexusBoundaries.Outcome.OBSERVED) null else
                                androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())))
                        drawLine(ink, Offset(size.width-a, y-a), Offset(size.width, y), strokeWidth = w)
                        drawLine(ink, Offset(size.width-a, y+a), Offset(size.width, y), strokeWidth = w)
                    })
                    Text(endpoint(e.kind.to), modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                }
                OpticalStateLine(boundaryLabel(e.outcome), tone)
                if (selected) {
                    NexusBoundaryMonitor(snapshot, only = e.kind)
                    linkedFeatures(e.kind.related)
                }
            }
        }
    } else if (section == "resource") {
        Note("자원과 관련 상태의 연결입니다. 독점 점유나 실제 충돌은 기존 검사 근거가 있는 경우에만 표시합니다.")
        val visible = resources.filter { !attentionOnly || it.state == NexusResources.State.RESTRICTED }
        if (visible.isEmpty()) Note("이 범위에 표시할 자원 관측 없음")
        if (spatial && visible.isNotEmpty()) {
            // Select an actual resource, then show its registered state-to-feature
            // associations. A dashed association is never an exclusive lease.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                visible.forEach { e ->
                    val ink = when (e.state) {
                        NexusResources.State.RESTRICTED -> OpticalStatusTone.ACTION
                        NexusResources.State.ACTIVE -> OpticalStatusTone.ACTIVE
                        NexusResources.State.WAITING -> OpticalStatusTone.WAITING
                        else -> OpticalStatusTone.NEUTRAL
                    }
                    Column(Modifier.widthIn(min = 132.dp, max = 180.dp).heightIn(min = 60.dp)
                        .clip(OpticalControlShape)
                        .border(if (chosen == e.kind.name) 2.dp else 1.dp,
                            if (chosen == e.kind.name) colors.primary else colors.outlineVariant, OpticalControlShape)
                        .selectable(selected = chosen == e.kind.name, role = Role.Button) {
                            chosen = if (chosen == e.kind.name) null else e.kind.name
                        }.testTag("nexus-resource-map-${e.kind.name}").padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(e.kind.label, style = MaterialTheme.typography.labelLarge)
                        OpticalStateLine(resourceLabel(e.state), ink)
                    }
                }
            }
            val selectedResource = visible.firstOrNull { it.kind.name == chosen }
            if (selectedResource == null) Note("자원을 선택하면 관련 상태와 설계 기능의 연결 지도가 열립니다.")
            else NexusResourceTopology(snapshot, selectedResource, resourceLabel(selectedResource.state), selectFeature)
        }
        visible.filter { !spatial || chosen == it.kind.name }.forEach { e ->
            val key = e.kind.name
            val selected = chosen == key
            Column(Modifier.fillMaxWidth().clip(OpticalControlShape)
                .border(if (selected) 2.dp else 1.dp, if (selected) colors.primary else colors.outlineVariant, OpticalControlShape)
                .padding(8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Column(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .clickable(role = Role.Button) { chosen = if (selected) null else key }
                    .testTag("nexus-evidence-resource-$key")) {
                    Text(e.kind.label, style = MaterialTheme.typography.titleSmall)
                    OpticalStateLine(resourceLabel(e.state), if (e.state == NexusResources.State.RESTRICTED) OpticalStatusTone.ACTION else OpticalStatusTone.NEUTRAL)
                    Note("관련 상태 ${e.kind.related.distinct().size}개")
                }
                if (selected) {
                    NexusResourceMonitor(snapshot, go, only = e.kind)
                    linkedFeatures(e.kind.related)
                }
            }
        }
    } else {
        Note("하나의 등록 상태를 여러 설계 기능이 공유하는 경우입니다. 같은 문제 ID를 기능별로 중복 집계하지 않으며 원인 확정이 아닙니다.")
        val visible = shared.filter { (_, issues) -> !attentionOnly || issues.any { it.kind != NexusKind.OBSERVATION_GAP } }
            .sortedBy { (id, _) -> if (id == initialSharedId) 0 else 1 }
        if (visible.isEmpty()) Note("이 범위에 표시할 공유 상태 없음")
        visible.forEach { (id, issues) ->
            val selected = chosen == id
            Column(Modifier.fillMaxWidth().clip(OpticalControlShape)
                .border(if (selected) 2.dp else 1.dp, if (selected) colors.primary else colors.outlineVariant, OpticalControlShape)
                .padding(8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Column(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .clickable(role = Role.Button) { chosen = if (selected) null else id }
                    .testTag("nexus-evidence-shared-$id")) {
                    Text(snapshot.row(id)?.title ?: id, style = MaterialTheme.typography.titleSmall)
                    OpticalStateLine("고유 문제 ${issues.size}건 · 연결 기능 ${catalog.forStatus(id).size}개",
                        if (issues.any { it.kind == NexusKind.ERROR }) OpticalStatusTone.ERROR
                        else if (issues.any { it.kind != NexusKind.OBSERVATION_GAP }) OpticalStatusTone.ACTION else OpticalStatusTone.NEUTRAL)
                    if (issues.isEmpty()) Note(if (snapshot.row(id) == null) "현재 상태 행 없음" else "등록 문제 관측 없음 · 정상 보장 아님")
                }
                if (selected) {
                    NexusSharedStatusTopology(snapshot, id, selectFeature)
                    issues.forEach { issue ->
                        OpticalStateLine(issue.label, when (issue.kind) {
                            NexusKind.ERROR -> OpticalStatusTone.ERROR
                            NexusKind.RESTRICTION, NexusKind.ACTION_REQUIRED -> OpticalStatusTone.ACTION
                            NexusKind.OBSERVATION_GAP -> OpticalStatusTone.NEUTRAL
                        })
                        Note(issue.reason + if (issue.facts.isBlank()) "" else " · " + issue.facts)
                    }
                    snapshot.row(id)?.let { row ->
                        ToolOutlinedButton(onClick = { go(row.route) }) { Text("관련 기능 열기") }
                    }
                }
            }
        }
    }
}

/** Keep user-facing state words separate from the stable export vocabulary. */
private fun timelineFact(token: String): String {
    val key = token.substringBefore('=')
    val value = token.substringAfter('=', "")
    val label = when (key) {
        "link" -> "연결"; "disconnecting" -> "연결 해제"; "foreground" -> "서비스"
        "readback" -> "기기 응답"; "mic" -> "안경 마이크"; "phase" -> "단계"
        "firstPacket" -> "첫 패킷"; "firstPCM" -> "첫 PCM"; "dropped", "mediaDropped" -> "누락"
        "error" -> "오류"; "owner" -> "화면 제어"; "written" -> "내용 쓰기"
        "active" -> "세션"; "caption" -> "자막 모드"; "partial" -> "중간 인식"; "final", "mediaFinal" -> "확정 인식"
        "asrStarted" -> "인식 시작"; "retries" -> "재시도"; "media" -> "재생음 캡처"
        "mediaSamples", "samples" -> "PCM 샘플"; "mediaHeard", "heard" -> "비무음 PCM"
        "accepted" -> if (value in setOf("true","false","null")) "시작 수락" else "수락 샘플"
        "end" -> "종료 사유"; "running" -> "기록 실행"; "stopping" -> "종료 중"
        "modelReady" -> "기록 모델 준비"; "decoded" -> "디코딩"; "activeRecord" -> "기록 존재"
        "transcriptOnly" -> "전사 전용"; "firstFinalMs" -> "첫 확정 전사"
        "prepared" -> "경로 준비"; "calculating" -> "경로 계산"; "waiting" -> "내비 대기"
        "ready" -> "기기 준비"; "closing" -> "종료"; "guidanceWrite" -> "안내 쓰기"
        "hudFrame" -> "프레임 응답"; "mapCommit" -> "지도 커밋 관측"
        "phoneRunning" -> "휴대폰 AI"; "computerRunning" -> "PC AI"; "voicePending" -> "음성 응답 대기"
        "hintPending" -> "힌트 대기"; "stream" -> "스트림"; "preview" -> "미리보기"; "answerPresent" -> "답변 존재"
        "failure" -> "실패 유형"; "exchangeFailed" -> "기록 교환 실패"; "audioFailed" -> "음성 전송 실패"
        "previewFailed" -> "미리보기 실패"; "transferFailed" -> "이전 실패"
        else -> key
    }
    val state = when (value) {
        "true", "present" -> "있음"; "false", "none" -> "없음"; "unknown", "null" -> "미확인"
        "FULL" -> "전체 연결"; "BLE_ONLY" -> "BLE만 연결"; "DISCONNECTED" -> "미연결"; "SCANNING" -> "검색 중"
        "CONNECTING" -> "연결 중"; "RETRY_WAIT" -> "재연결 대기"; "CLOSING" -> "종료 중"
        "NONE" -> if (key == "failure") "등록 실패 없음" else "미확인"
        "PENDING" -> "대기"; "STATUS_ONLY" -> "상태만 확인"; "SETTINGS_ONLY" -> "설정만 확인"
        "VERIFIED" -> "상태·설정 회신"; "FAILED" -> "실패"; "STOPPED" -> "중지"
        "WAITING_PACKET" -> "패킷 대기"; "WAITING_PCM" -> "PCM 대기"; "RECEIVING" -> "수신 중"; "STALLED" -> "PCM 지연"
        "APP" -> "앱"; "YIELDED" -> "양보"; "STARTING" -> "시작 중"; "LAYOUT" -> "레이아웃 준비"
        "SETTLING" -> "내용 전송"; "READY" -> "준비"; "IDLE" -> "유휴"; "CAPTURING" -> "캡처 중"; "STOPPING" -> "종료 중"; "ERROR" -> "오류"
        "user-stop" -> "정상 종료 분류"; "peer-closed" -> "기기 종료 응답"; "peer-interrupted" -> "기기 측 중단"
        "system-revoke" -> "시스템 회수"; "start-timeout" -> "시작 시간 초과"; "supply-stalled" -> "PCM 공급 중단"
        "teardown-timeout" -> "종료 확인 시간 초과"; "service-end", "link-service-end" -> "서비스 종료"
        "link-changed" -> "연결 변경"; "start-cancelled" -> "시작 취소"; "error" -> "기타 오류"
        "BIND_FAILED" -> "포트 열기 실패"; "SETTINGS_FAILED" -> "설정 저장 실패"; "LISTENER_FAILED" -> "리스너 실패"
        "LAN_BIND_FAILED" -> "LAN 열기 실패"; "LOOPBACK_RESTORE_FAILED" -> "로컬 연결 복귀 실패"
        else -> value
    }
    return "$label: $state"
}

/** Lane associations describe logged fields, not proof a particular feature ran. */
private fun nexusTimelineStatusIds(lane: NexusTimeline.Lane): Set<String> = when (lane) {
    NexusTimeline.Lane.LINK -> setOf("link", "glasses-mic", "foreground-service")
    NexusTimeline.Lane.AUDIO -> setOf("glasses-audio")
    NexusTimeline.Lane.HUD -> setOf("hud")
    NexusTimeline.Lane.CAPTION, NexusTimeline.Lane.MEDIA_END -> setOf("caption")
    NexusTimeline.Lane.RECORD -> setOf("recording", "speaker-engine")
    NexusTimeline.Lane.NAV -> setOf("navigation")
    NexusTimeline.Lane.AI -> setOf("ai-task", "pc-task", "realtime-hint")
    NexusTimeline.Lane.SYNC -> setOf("record-sync")
    NexusTimeline.Lane.AGENT -> setOf("ai-provider")
    NexusTimeline.Lane.MIGRATION -> setOf("migration")
}

/** Reuse the journal's typed condition classifier. The timeline compresses retry counts
 * to presence/absence; restore only that predicate, never an original numeric count.
 * A condition absent from the next sample does not prove the operation recovered. */
private fun nexusTimelineConditions(lane: NexusTimeline.Lane, facts: String): Set<DiagnosticIncidentKind>? {
    val normalized = if (lane == NexusTimeline.Lane.CAPTION) facts.split(' ').joinToString(" ") {
        when (it) { "retries=present" -> "retries=1"; "retries=none" -> "retries=0"; else -> it }
    } else facts
    return DiagnosticIncidentKind.stateKinds(lane.category, normalized)
}

private data class NexusTimelineChange(
    val present: Set<DiagnosticIncidentKind>,
    val entered: Set<DiagnosticIncidentKind>,
    val noLongerReported: Set<DiagnosticIncidentKind>,
    val terminal: DiagnosticIncidentKind?
) {
    val relevant get() = present.isNotEmpty() || noLongerReported.isNotEmpty() || terminal != null
}

private fun nexusTimelineChange(event: NexusTimeline.Event): NexusTimelineChange {
    val current = nexusTimelineConditions(event.lane, event.facts)
    val previous = event.previous?.let { nexusTimelineConditions(event.lane, it) }
    return NexusTimelineChange(
        present = current.orEmpty(),
        entered = if (current != null && previous != null) current - previous else emptySet(),
        noLongerReported = if (current != null && previous != null) previous - current else emptySet(),
        terminal = if (event.lane == NexusTimeline.Lane.MEDIA_END)
            DiagnosticIncidentKind.classify(event.lane.category, event.facts) else null
    )
}

/** Historical projection of one retained event. No carry-forward, wall-clock
 * interpolation, current-state substitution, causal edge or recovery verdict. */
@Composable
private fun NexusHistoricalMap(view: NexusTimeline.View, ordinal: Int, focusId: String?,
                               selectOrdinal: (Int) -> Unit, returnToTimeline: () -> Unit,
                               returnToLiveMap: () -> Unit) {
    val event = view.events.firstOrNull { it.ordinal == ordinal } ?: return
    val catalog = NexusFeatureCatalog
    val related = nexusTimelineStatusIds(event.lane).flatMap(catalog::forStatus).distinctBy { it.id }
    val relatedIds = related.map { it.id }.toSet()
    val change = nexusTimelineChange(event)
    val kinds = (change.present + listOfNotNull(change.terminal)).distinct()
    val classifierAvailable = event.lane == NexusTimeline.Lane.MEDIA_END ||
        nexusTimelineConditions(event.lane,event.facts) != null
    var navigationMode by remember { mutableStateOf("all") }
    val mode = if (navigationMode == "run" && event.mediaRun == null) "all" else navigationMode
    val candidates = view.events.filter {
        when (mode) {
            "lane" -> it.lane == event.lane
            "run" -> event.mediaRun != null && it.mediaRun == event.mediaRun
            else -> true
        }
    }
    val index = candidates.indexOfFirst { it.ordinal == ordinal }
    var chosen by remember(ordinal) {
        mutableStateOf(focusId?.takeIf { it in relatedIds } ?: related.firstOrNull()?.id ?: catalog.features.first().id)
    }
    val epochs = view.events.mapNotNull { it.scope?.epoch }.distinct()
    val runs = view.events.mapNotNull { it.mediaRun }.distinct()
    Text("과거 관측 표본 · 현재 상태 아님", style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.semantics { heading() }.testTag("nexus-past-map"))
    Note("원장 행 ${event.ordinal}/${view.retained} · " +
        java.text.DateFormat.getDateTimeInstance().format(java.util.Date(event.at)) + " · " + event.lane.label)
    Note("해당 시각의 단일 보존 표본만 강조합니다. 다른 기능의 과거 상태는 미관측이며, 전체 시스템의 동시 상태를 복원하지 않습니다.")
    if (view.dropped > 0 || view.malformed > 0 || view.events.size < view.transitions)
        Note("원장 제외 ${view.dropped}행 · 형식 미지원 ${view.malformed}행 · 요약 제외 ${view.transitions-view.events.size}건")
    event.scope?.let { s -> Note("서비스 ${epochs.indexOf(s.epoch)+1} · BLE ${s.generation} · SPP ${s.spp}") }
        ?: Note("연결 범위 미식별")
    event.mediaRun?.let { Note("미디어 캡처 시도 ${runs.indexOf(it)+1} · 동일 시도 내에서도 각 관측은 독립 표본") }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ToolOutlinedButton(onClick = returnToTimeline, modifier = Modifier.testTag("nexus-past-return")) { Text("시간축 돌아가기") }
        ToolOutlinedButton(onClick = returnToLiveMap, modifier = Modifier.testTag("nexus-past-live")) { Text("현재 지도 돌아가기") }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ToolOutlinedButton(onClick = { navigationMode = "all" }) { Text(if (mode == "all") "✓ 전체 표본" else "전체 표본") }
        ToolOutlinedButton(onClick = { navigationMode = "lane" }) { Text(if (mode == "lane") "✓ 같은 기록 유형" else "같은 기록 유형") }
        if (event.mediaRun != null) ToolOutlinedButton(onClick = { navigationMode = "run" }) {
            Text(if (mode == "run") "✓ 같은 캡처 시도" else "같은 캡처 시도")
        }
    }
    Note("보존 요약의 기록 순서 ${index+1}/${candidates.size} · 시각 역행 ${view.clockBackwards}회")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ToolOutlinedButton(onClick = { candidates.getOrNull(index-1)?.let { selectOrdinal(it.ordinal) } }) {
            Text(if (index > 0) "이전 표본" else "이전 표본 없음")
        }
        ToolOutlinedButton(onClick = { candidates.getOrNull(index+1)?.let { selectOrdinal(it.ordinal) } }) {
            Text(if (index < candidates.lastIndex) "다음 표본" else "다음 표본 없음")
        }
    }
    if (kinds.isNotEmpty()) kinds.forEach { OpticalStateLine("표본의 문제 표식 · " + it.label, OpticalStatusTone.ACTION) }
    else Note(if (classifierAvailable) "이 표본에서 등록 문제 표식 미분류 · 정상 증명 아님" else "이 기록 유형의 상태 문제 분류 미지원")
    change.noLongerReported.forEach { Note("이전 대비 미분류 · " + it.label + " · 복구 미확인") }
    if (event.previous != null) {
        val prior = event.previous.split(' ').associateBy { it.substringBefore('=') }
        val differences = event.facts.split(' ').filter { prior[it.substringBefore('=')] != it }
        Text("이전 보존 표본 대비", style = MaterialTheme.typography.labelLarge)
        differences.forEach { token ->
            val old = prior[token.substringBefore('=')]
            Note(if (old == null) timelineFact(token) else timelineFact(old) + " → " + timelineFact(token))
        }
    } else Note("비교 가능한 이전 표본 없음 · 실행 시작을 의미하지 않음")
    Text("선택 표본의 실제 기록 필드", style = MaterialTheme.typography.labelLarge)
    Note(event.facts.split(' ').joinToString(" · ", transform = ::timelineFact))
    Text("관련 대표 기능 ${related.size}/${catalog.features.size}", style = MaterialTheme.typography.labelLarge)
    Note("등록 상태 연결을 공유하는 기능입니다. 특정 기능이 당시 실행됐다는 증거는 아닙니다.")
    related.forEach { feature ->
        ToolOutlinedButton(onClick = { chosen = feature.id }, modifier = Modifier.fillMaxWidth()) {
            Text((if (chosen == feature.id) "✓ " else "") + feature.id + " " + feature.title)
        }
    }
    NexusDesignGraph(chosen, null, { feature ->
        when {
            feature.id !in relatedIds -> "이 표본에서 미관측" to OpticalStatusTone.NEUTRAL
            kinds.isNotEmpty() -> "관련 과거 문제 표식" to OpticalStatusTone.ACTION
            event.lane == NexusTimeline.Lane.MEDIA_END -> "관련 종료 관측" to OpticalStatusTone.NEUTRAL
            else -> "관련 과거 표본" to OpticalStatusTone.NEUTRAL
        }
    }, { chosen = it }, {}, historicalIds = relatedIds)
}

@Composable
private fun NexusTimelineMonitor(view: NexusTimeline.View?, loaded: Boolean, reload: () -> Unit,
                                 focusId: String?, clearFocus: () -> Unit,
                                 selectFeature: (String) -> Unit, openHistoricalMap: (Int) -> Unit) {
    var filter by rememberSaveable { mutableStateOf("ALL") }
    var limit by rememberSaveable { mutableStateOf(12) }
    var problemsOnly by rememberSaveable { mutableStateOf(false) }
    var selectedMediaRun by remember { mutableStateOf<String?>(null) }
    val colors = MaterialTheme.colorScheme
    val focus = focusId?.let(NexusFeatureCatalog.byId::get)
    val lanes = NexusTimeline.Lane.entries.filter { lane ->
        focus == null || nexusTimelineStatusIds(lane).any { it in focus.statusIds }
    }
    Text("관측 시간축", style = MaterialTheme.typography.titleSmall)
    Note("보존된 기록 순서 · 실제 실행 ID 연결 및 복구 확인은 별도. 오류 뒤 정상 상태가 기록돼도 동일 작업 복구를 의미하지 않습니다.")
    if (focus != null) {
        Text("범위: ${focus.id} ${focus.title}", style = MaterialTheme.typography.titleSmall)
        Note("연결된 기록 유형 ${lanes.size}개 · 다른 기능의 공유 관측이 포함될 수 있습니다.")
        ToolOutlinedButton(onClick = clearFocus) { Text("전체 시간축") }
    }
    ToolOutlinedButton(onClick = { reload(); limit = 12; selectedMediaRun = null },
        modifier = Modifier.fillMaxWidth().testTag("nexus-timeline-read")) {
        Text(if (loaded) "시간축 새로 읽기" else "시간축 읽기")
    }
    val data = view
    if (loaded && data == null) Text("보존 기록의 범위 또는 형식을 확인할 수 없습니다.",
        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
        modifier = Modifier.testTag("nexus-timeline-unavailable"))
    if (data != null) {
        Note("원본 ${data.retained}행 · 원장 제외 ${data.dropped}행 · 상태 변화·종료 관측 ${data.transitions}건")
        Note("표시 후보 ${data.events.size}건 · 요약 제외 ${data.transitions-data.events.size}건 · 기타 ${data.ignored}행 · 반복 상태 ${data.duplicates}행 · 형식 미지원 ${data.malformed}행")
        if (data.clockBackwards > 0) OpticalStateLine("시각 역행 ${data.clockBackwards}회 · 기록 순서 유지", OpticalStatusTone.ACTION)
        if (data.dropped > 0 || data.malformed > 0) Note("누락 가능 · 상태 변화의 정확한 시작·종료 시각은 알 수 없음")
        val scoped = data.events.filter { it.lane in lanes }
        val epochs = data.events.mapNotNull { it.scope?.epoch }.distinct()
        val mediaRuns = data.events.mapNotNull { it.mediaRun }.distinct()
        val changes = scoped.associate { it.ordinal to nexusTimelineChange(it) }
        Note("연결 범위 식별 ${scoped.count { it.scope != null }}건 · 미식별 ${scoped.count { it.scope == null }}건")
        Note("서비스·BLE·SPP 범위와 미디어 캡처 시도 식별 · 다른 기능의 동일 실행은 미확인")
        if (selectedMediaRun != null) ToolOutlinedButton(onClick = { selectedMediaRun = null; limit = 12 }) { Text("캡처 시도 필터 해제") }
        Note("범위 내 보존 관측 ${scoped.size}건 · 문제 상태·종료·조건 변화 관측 ${changes.values.count { it.relevant }}건")
        Note("누적 장애 건수와 별개 · 요약된 상태 표본 기준이며 종료나 재설정으로도 문제 표식이 사라질 수 있습니다.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ToolOutlinedButton(onClick = { filter = "ALL"; limit = 12 }) { Text(if (filter == "ALL") "✓ 전체" else "전체") }
            ToolOutlinedButton(onClick = { problemsOnly = !problemsOnly; limit = 12 }) {
                Text(if (problemsOnly) "✓ 문제·변화" else "문제·변화만")
            }
            lanes.filter { lane -> scoped.any { it.lane == lane } }.forEach { lane ->
                ToolOutlinedButton(onClick = { filter = lane.name; limit = 12 }) {
                    Text(if (filter == lane.name) "✓ ${lane.label}" else lane.label)
                }
            }
        }
        val effectiveFilter = filter.takeIf { candidate -> lanes.any { it.name == candidate } } ?: "ALL"
        val matches = scoped.filter { (effectiveFilter == "ALL" || it.lane.name == effectiveFilter) &&
            (selectedMediaRun == null || it.mediaRun == selectedMediaRun) &&
            (!problemsOnly || changes.getValue(it.ordinal).relevant) }.asReversed()
        if (matches.isEmpty()) Text("선택한 범위의 보존 관측 없음 · 미발생을 의미하지 않습니다.",
            style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
            modifier = Modifier.testTag("nexus-timeline-empty"))
        matches.take(limit).forEach { e ->
            val change = changes.getValue(e.ordinal)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(18.dp).drawBehind {
                    drawLine(colors.outlineVariant, Offset(size.width/2,0f),Offset(size.width/2,size.height),strokeWidth=1.dp.toPx())
                    drawCircle(if (change.present.isNotEmpty() || change.terminal != null) colors.error
                        else if (change.noLongerReported.isNotEmpty()) colors.tertiary else colors.primary,
                        radius=3.dp.toPx(), center=Offset(size.width/2,size.height/2))
                })
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(e.lane.label + " · " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(e.at)), style = MaterialTheme.typography.titleSmall)
                    val scope = e.scope
                    if (scope != null) Note("서비스 ${epochs.indexOf(scope.epoch) + 1} · BLE ${scope.generation} · SPP ${scope.spp}")
                    else Note("연결 범위 미식별")
                    e.mediaRun?.let { run ->
                        Note("미디어 캡처 시도 ${mediaRuns.indexOf(run) + 1} · 보존 요약 ${data.events.count { it.mediaRun == run }}건")
                        ToolOutlinedButton(onClick = {
                            selectedMediaRun = if (selectedMediaRun == run) null else run
                            filter = "ALL"; problemsOnly = false; limit = 12
                        }) { Text(if (selectedMediaRun == run) "시도 필터 해제" else "같은 캡처 시도 보기") }
                    }
                    Note(when {
                        e.lane == NexusTimeline.Lane.MEDIA_END -> "종료 관측 · 실제 HUD 확인 별도"
                        e.mediaRunChanged -> "캡처 시도 변경 · 이전 표본과 비교하지 않음"
                        e.scopeChanged -> "연결 범위 변경 · 이전 표본과 비교하지 않음"
                        e.previous == null -> "기준 관측 · 시작 여부 미확인"
                        scope == null -> "이전 보존 상태와 다름 · 동일 연결 미확인"
                        else -> "같은 연결 범위의 이전 보존 상태와 다름"
                    })
                    change.present.forEach { kind ->
                        OpticalStateLine((if (kind in change.entered) "이전 표본 대비 새 관측 · " else "문제 표식 관측 · ") + kind.label,
                            OpticalStatusTone.ACTION)
                    }
                    change.noLongerReported.forEach { kind ->
                        OpticalStateLine("이번 표본에서 미분류 · " + kind.label, OpticalStatusTone.NEUTRAL)
                    }
                    if (change.noLongerReported.isNotEmpty()) Note("동일 작업 복구 여부 미확인")
                    change.terminal?.let { OpticalStateLine("종료 사유 관측 · " + it.label, OpticalStatusTone.ACTION) }
                    if (e.previous != null) {
                        val prior = e.previous.split(' ').associateBy { it.substringBefore('=') }
                        val changed = e.facts.split(' ').filter { prior[it.substringBefore('=')] != it }
                        Text(changed.joinToString(" · ") { token ->
                            val old = prior[token.substringBefore('=')]
                            if (old == null) timelineFact(token) else timelineFact(old) + " → " + timelineFact(token)
                        }, style = MaterialTheme.typography.bodyMedium)
                        Note("현재 관측: " + e.facts.split(' ').joinToString(" · ", transform = ::timelineFact))
                    } else Text(e.facts.split(' ').joinToString(" · ", transform = ::timelineFact), style = MaterialTheme.typography.bodyMedium)
                    ToolOutlinedButton(onClick = { openHistoricalMap(e.ordinal) },
                        modifier = Modifier.fillMaxWidth().testTag("nexus-timeline-map-${e.ordinal}")) { Text("이 과거 표본을 지도에서 보기") }
                    val related = nexusTimelineStatusIds(e.lane).flatMap(NexusFeatureCatalog::forStatus).distinctBy { it.id }
                    if (related.isNotEmpty()) {
                        var linksOpen by remember(e.ordinal, e.at, e.lane) { mutableStateOf(false) }
                        ToolOutlinedButton(onClick = { linksOpen = !linksOpen }) {
                            Text(if (linksOpen) "관련 기능 접기" else "관련 기능 ${related.size}개")
                        }
                        if (linksOpen) related.forEach { feature ->
                            ToolOutlinedButton(onClick = { selectFeature(feature.id) }, modifier = Modifier.fillMaxWidth()) {
                                Text("지도 · ${feature.id} ${feature.title}")
                            }
                        }
                    }
                }
            }
        }
        if (matches.size > limit) ToolOutlinedButton(onClick = { limit += 12 }, modifier = Modifier.fillMaxWidth()) { Text("이전 관측 더 보기") }
    }
}

@Composable
private fun NexusMonitor(snapshot: NexusSnapshot, go: (String) -> Unit, returnToMonitor: () -> Unit,
                         expanded: Boolean, changeExpanded: (Boolean) -> Unit,
                         readTimeline: () -> NexusTimeline.View?, readHistory: () -> DiagnosticIncidentJournal.View?) {
    var viewMode by rememberSaveable { mutableStateOf("catalog") }
    var issueFilter by rememberSaveable { mutableStateOf("all") }
    var featureId by rememberSaveable { mutableStateOf("B01") }
    var evidenceFocus by rememberSaveable { mutableStateOf<String?>(null) }
    var evidenceSharedId by rememberSaveable { mutableStateOf<String?>(null) }
    var timelineFocus by rememberSaveable { mutableStateOf<String?>(null) }
    // Keep the exact immutable read across timeline/map navigation. Do not
    // re-read the changing journal while an ordinal is selected.
    var timelineView by remember { mutableStateOf<NexusTimeline.View?>(null) }
    var timelineLoaded by remember { mutableStateOf(false) }
    var historicalOrdinal by remember { mutableStateOf<Int?>(null) }
    var pathId by rememberSaveable { mutableStateOf("voice-ai") }
    var selectedNode by rememberSaveable { mutableStateOf<String?>(null) }
    var history by remember { mutableStateOf<DiagnosticIncidentJournal.View?>(null) }
    var historyRead by remember { mutableStateOf(false) }
    fun selectMode(mode: String) { viewMode = mode; returnToMonitor() }
    fun openEvidence(id: String?) { evidenceFocus = id; evidenceSharedId = null; selectMode("boundaries") }
    fun openSharedStatus(id: String) {
        evidenceFocus = null
        evidenceSharedId = id
        selectMode("boundaries")
    }
    fun openTimeline(id: String?) { timelineFocus = id; selectMode("timeline") }
    fun reloadTimeline() {
        timelineView = readTimeline()
        timelineLoaded = true
        historicalOrdinal = null
    }
    fun openHistoricalMap(ordinal: Int) {
        if (timelineView?.events?.any { it.ordinal == ordinal } != true) return
        historicalOrdinal = ordinal
        selectMode("past-map")
    }
    fun selectFeature(id: String) {
        featureId = id
        if (viewMode != "catalog") selectMode("catalog")
    }
    val errors = snapshot.issues.count { it.kind == NexusKind.ERROR }
    val checks = snapshot.issues.count { it.kind == NexusKind.ACTION_REQUIRED || it.kind == NexusKind.RESTRICTION }
    val gaps = snapshot.issues.count { it.kind == NexusKind.OBSERVATION_GAP }
    val filteredIssues = snapshot.issues.filter { issue ->
        when (issueFilter) {
            "error" -> issue.kind == NexusKind.ERROR
            "check" -> issue.kind == NexusKind.ACTION_REQUIRED || issue.kind == NexusKind.RESTRICTION
            "gap" -> issue.kind == NexusKind.OBSERVATION_GAP
            else -> true
        }
    }
    val colors = MaterialTheme.colorScheme
    val modeNavigation: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf("catalog" to "기능도", "issues" to "현재 문제", "paths" to "실행 경로", "boundaries" to "관측 관계", "resources" to "자원", "timeline" to "시간축", "history" to "문제 이력").forEach { (mode, label) ->
                val selected = viewMode == mode || (mode == "timeline" && viewMode == "past-map") ||
                    (mode == "catalog" && viewMode == "components")
                FilterChip(selected = selected,
                    onClick = { when (mode) { "boundaries" -> openEvidence(null); "timeline" -> openTimeline(null); else -> selectMode(mode) } },
                    label = { Text(label) },
                    modifier = Modifier.heightIn(min = OpticalMetrics.touchTarget).testTag("nexus-tab-$mode"),
                    shape = OpticalControlShape)
            }
        }
        TextButton(onClick = { changeExpanded(false) },
            modifier = Modifier.testTag("nexus-expand")) { Text("시스템 현황 보기") }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("기능 연결망", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        OpticalStateLine("오류 $errors · 확인·제한 $checks · 관측 공백 $gaps",
            when { errors > 0 -> OpticalStatusTone.ERROR; checks > 0 -> OpticalStatusTone.ACTION; else -> OpticalStatusTone.NEUTRAL })
        if (!expanded) {
            Note("현재 등록된 상태 기준 · 실제 안경 표시와 연결선 전달 성공은 별도 확인")
            ToolOutlinedButton(onClick = { changeExpanded(true) },
                modifier = Modifier.fillMaxWidth().testTag("nexus-expand")) { Text("연결망·문제 상세 보기") }
        }
        if (!expanded && errors + checks > 0) {
            val preview = NexusIssuePresentation.compact(snapshot.issues)
            val affected = snapshot.issues.filter { it.kind != NexusKind.OBSERVATION_GAP }.map { it.nodeId }.distinct().size
            preview.forEach { issue ->
                OpticalStateLine((snapshot.row(issue.nodeId)?.title ?: "앱 상태") + " · " +
                    NexusIssuePresentation.label(issue.kind) + " · " + issue.label,
                    if (issue.kind == NexusKind.ERROR) OpticalStatusTone.ERROR else OpticalStatusTone.ACTION)
            }
            if (affected > preview.size) Note("확인 대상 ${affected}개 중 ${preview.size}개 표시 · 문제 상세에서 전체 확인")
        }
        if (expanded) {
            modeNavigation()
            if (viewMode == "catalog") NexusCatalogMonitor(snapshot, go, featureId, ::selectFeature, returnToMonitor, ::openEvidence, ::openTimeline, ::openSharedStatus,
                { selectMode("components") }, {})
            else if (viewMode == "components") {
                val feature = NexusFeatureCatalog.byId[featureId] ?: NexusFeatureCatalog.features.first()
                NexusFeatureComponents(snapshot, feature, go, ::openSharedStatus, ::openTimeline) { selectMode("catalog") }
            }
            else if (viewMode == "boundaries") key(evidenceFocus, evidenceSharedId) {
                NexusEvidenceNetwork(snapshot, go, evidenceFocus, { evidenceFocus = null; evidenceSharedId = null }, ::selectFeature, ::openTimeline,
                    { selectMode("catalog") }, initialSharedId = evidenceSharedId)
            }
            else if (viewMode == "resources") NexusResourceMonitor(snapshot, go)
            else if (viewMode == "timeline") key(timelineFocus) {
                NexusTimelineMonitor(timelineView, timelineLoaded, ::reloadTimeline, timelineFocus,
                    { timelineFocus = null }, ::selectFeature, ::openHistoricalMap)
            }
            else if (viewMode == "past-map") {
                val retained = timelineView
                val ordinal = historicalOrdinal
                if (retained == null || ordinal == null || retained.events.none { it.ordinal == ordinal }) {
                    Note("선택된 과거 표본을 유지할 수 없습니다. 시간축에서 다시 읽어 주세요.")
                    ToolOutlinedButton(onClick = { selectMode("timeline") }) { Text("시간축 돌아가기") }
                } else NexusHistoricalMap(retained, ordinal, timelineFocus, { historicalOrdinal = it },
                    { selectMode("timeline") }, { selectMode("catalog") })
            }
            else if (viewMode == "paths") {
            val path = nexusPaths.firstOrNull { it.id == pathId } ?: nexusPaths.first()
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                nexusPaths.forEach { candidate ->
                    ToolOutlinedButton(onClick = { pathId = candidate.id; selectedNode = null }) {
                        Text(if (candidate.id == path.id) "✓ ${candidate.label}" else candidate.label)
                    }
                }
            }
            Note("참고 실행 경로 · 단계별 현재 상태. 연결선은 실측된 호출이나 필수 의존성 판정이 아닙니다.")
            path.nodes.forEachIndexed { index, id ->
                if (index > 0) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        Text("↓", style = MaterialTheme.typography.titleMedium, color = colors.onSurfaceVariant)
                    }
                }
                val r = snapshot.row(id)
                val phase = r?.status?.phase ?: Phase.UNKNOWN
                val nodeIssues = snapshot.issues.filter { it.nodeId == id }
                val ink = when {
                    nodeIssues.any { it.kind == NexusKind.ERROR } -> colors.error
                    nodeIssues.any { it.kind != NexusKind.OBSERVATION_GAP } -> colors.tertiary
                    else -> statusColor(phase)
                }
                Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(OpticalControlShape)
                    .border(if (selectedNode == id) 2.dp else 1.dp, ink, OpticalControlShape)
                    .clickable(role = Role.Button) { selectedNode = if (selectedNode == id) null else id }
                    .padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(r?.title ?: id, style = MaterialTheme.typography.titleSmall)
                    OpticalStateLine(r?.status?.label ?: "관측 없음", statusTone(phase))
                    if (nodeIssues.any { it.kind != NexusKind.OBSERVATION_GAP })
                        OpticalStateLine("확인할 문제 있음", if (nodeIssues.any { it.kind == NexusKind.ERROR }) OpticalStatusTone.ERROR else OpticalStatusTone.ACTION)
                    if (selectedNode == id && r != null) {
                        Note(r.detail)
                        snapshot.issues.filter { it.nodeId == id }.forEach { issue ->
                            Text("${issue.label} · ${issue.reason}", style = MaterialTheme.typography.labelMedium)
                        }
                        ToolOutlinedButton(onClick = { go(r.route) }) { Text("관련 기능 열기") }
                    }
                }
            }
            }
            if (viewMode == "issues") {
            HorizontalDivider(color = colors.outlineVariant)
            // Keep the first graph viewport intact; show category controls only
            // in the existing current-issues workspace (overview → details).
            Note("전체 기능 정상 여부가 아닌 휴대폰에서 확인한 상태 기준")
            FlowRow(Modifier.fillMaxWidth().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(
                    Triple("all", "전체", snapshot.issues.size),
                    Triple("error", "오류", errors),
                    Triple("check", "확인·제한", checks),
                    Triple("gap", "관측 공백", gaps),
                ).forEach { (key, title, count) ->
                    FilterChip(
                        selected = viewMode == "issues" && issueFilter == key,
                        onClick = { issueFilter = key },
                        label = { Text("$title $count 건") },
                        modifier = Modifier.heightIn(min = OpticalMetrics.touchTarget)
                            .testTag("nexus-issue-filter-$key"),
                        shape = OpticalControlShape,
                    )
                }
            }

            Text("현재 문제·제약·관측 공백 · ${filteredIssues.size}건 / 전체 ${snapshot.issues.size}건",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.testTag("nexus-issue-results"))
            if (filteredIssues.isEmpty()) Note(
                if (snapshot.issues.isEmpty()) "등록 상태에서 발견된 문제 없음 · 전체 기능 성공을 의미하지 않습니다."
                else "선택한 유형의 표식 없음 · 전체 상태는 상단 전체에서 확인")
            filteredIssues.groupBy { it.nodeId }.entries.sortedBy { (_, entries) ->
                entries.minOf { NexusIssuePresentation.priority(it.kind) }
            }.forEach { (id, issues) ->
                val r = snapshot.row(id)
                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(r?.title ?: "앱 상태", style = MaterialTheme.typography.titleSmall)
                    issues.sortedBy { NexusIssuePresentation.priority(it.kind) }.forEach { issue ->
                        OpticalStateLine(NexusIssuePresentation.label(issue.kind) + " · " + issue.label, when (issue.kind) {
                            NexusKind.ERROR -> OpticalStatusTone.ERROR
                            NexusKind.ACTION_REQUIRED, NexusKind.RESTRICTION -> OpticalStatusTone.ACTION
                            NexusKind.OBSERVATION_GAP -> OpticalStatusTone.NEUTRAL
                        })
                        Text(issue.reason + if (issue.facts.isBlank()) "" else " · " + issue.facts, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    }
                    if (r != null) ToolOutlinedButton(onClick = { go(r.route) }) { Text("관련 기능 열기") }
                    val features = NexusFeatureCatalog.forStatus(id)
                    if (features.isNotEmpty()) {
                        if (features.size > 1) ToolOutlinedButton(onClick = { openSharedStatus(id) },
                            modifier = Modifier.fillMaxWidth().testTag("nexus-issue-shared-$id")) {
                            Text("공유 상태 지도 · ${features.size}개 기능")
                        }
                        Text("관련 설계 기능", style = MaterialTheme.typography.labelMedium)
                        features.forEach { feature ->
                            ToolOutlinedButton(onClick = { selectFeature(feature.id) }, modifier = Modifier.fillMaxWidth()) {
                                Text("지도 · " + feature.title)
                            }
                        }
                    } else Note("연결망에 등록된 관련 기능 없음")
                }
            }
            }
            if (viewMode == "history") {
            HorizontalDivider(color = colors.outlineVariant)
            Text("누적 문제 관측", style = MaterialTheme.typography.titleSmall)
            ToolOutlinedButton(onClick = { history = readHistory(); historyRead = true }, modifier = Modifier.fillMaxWidth()) {
                Text(if (historyRead) "관측 이력 새로 읽기" else "관측 이력 읽기")
            }
            if (historyRead) {
                val retained = history
                if (retained == null) Note("관측 이력을 읽을 수 없습니다 · 보고서에서 수집 상태 확인")
                else {
                    Note("이벤트 또는 이상 상태 진입 관측 횟수 · 현재 장애·복구와 별도 · 서비스 재시작 시 재관측 가능")
                    if (retained.priorLoss || retained.appPriorLoss) OpticalStateLine("진단 이력 저장·복원 불완전 가능", OpticalStatusTone.ERROR)
                    if (retained.since == 0L) Note("아직 새 관측 집계 시작 전")
                    else Note("집계 시작: " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(retained.since)))
                    if (retained.appSince == null) Note("앱 자체 이력 수집 범위 미확인")
                    else if (retained.appSince > 0L) Note("앱 자체 문제 관측 시작: " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(retained.appSince)))
                    else Note("앱 자체 등록 문제 관측 없음")
                    if (retained.rows.isEmpty()) Note("등록된 종류의 문제 관측 없음 · 전체 정상 보장 아님")
                    retained.rows.forEach { entry ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(entry.kind.label, style = MaterialTheme.typography.titleSmall)
                                Note("최근: " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(entry.last)) + " · 빌드 " + entry.lastBuild)
                                val related = snapshot.row(entry.kind.node)
                                if (related != null) Text(related.title, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                            }
                            Text(if (entry.kind.stateEntry) "상태 ${entry.count}회" else "${entry.count}회", style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
            }
            }
        }
    }
}

/** Read-only current state plus existing privacy-minimized diagnostic history. */
internal fun unifiedDiagnosticReport(model: AppModel, phoneInput: String? = null,
    includeDetails: Boolean = false, includeAi: Boolean = false, compact: Boolean = true): String {
    require(!compact || (!includeDetails && !includeAi)) { "민감한 내용은 미리보기 후 파일로만 저장하세요." }
    val s = model.state
    val reportId = java.util.UUID.randomUUID().toString()
    val nexus = nexusSnapshot(model, phoneInput)
    val prefix = buildString {
    appendLine("OpenRayneo unified status v1")
    appendLine("version=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) commit=${BuildConfig.GIT_COMMIT}")
    appendLine("reportId=$reportId nexusSchema=1")
    appendLine("capturedAt=${System.currentTimeMillis()} Android=${android.os.Build.VERSION.SDK_INT} serviceAvailable=${s.available}")
    appendLine("Phone-side observations only; physical HUD results require user observation.")
    val update = model.updateCheck
    appendLine("[Current permissions and update]")
    val app = model.getApplication<android.app.Application>()
    fun permitted(permission: String) = app.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
    // Only the validation package declares REQUEST_INSTALL_PACKAGES. A read-only
    // report must remain available in debug/release, without adding that permission.
    val installPackages = if (!AppUpdate.supported) "n/a" else try {
        app.packageManager.canRequestPackageInstalls().toString()
    } catch (_: SecurityException) {
        "unknown"
    }
    appendLine("microphone=${permitted(android.Manifest.permission.RECORD_AUDIO)} preciseLocation=${permitted(android.Manifest.permission.ACCESS_FINE_LOCATION)} coarseLocation=${permitted(android.Manifest.permission.ACCESS_COARSE_LOCATION)} installPackages=$installPackages")
    appendLine("bluetooth=${model.bluetoothAllowed} notificationAccess=${model.notificationAllowed} backgroundNotifications=${model.backgroundNotifications} shizuku=${ShizukuPlayback.status().name}")
    appendLine("updateSupported=${AppUpdate.supported} checking=${update.checking} candidate=${update.candidate?.code ?: "none"} downloading=${update.downloading} bytes=${update.downloadProgress}/${update.downloadTotal} installStage=${AppUpdateInstall.stage} checkError=${update.error.isNotBlank()} downloadFailed=${update.downloadFailed}")
    val ai = when (AiModelSelection.selected(model.config)) {
        AiModelSelection.LEGACY -> "legacy"
        AiModelSelection.GPT -> "gpt"
        AiModelSelection.CHATGPT_PLAN -> "chatgpt-plan"
        AiModelSelection.RAYNEO -> "rayneo"
        else -> "custom"
    }
    appendLine("aiProvider=$ai configured=${model.aiConfigured} ready=${model.aiReady} subscriptionBusy=${model.subscriptionBusy}")
    appendLine("[Current feature status — all rows, independent of screen filter]")
    nexus.rows.forEach { row ->
        appendLine("${row.group}/${row.title}: phase=${row.status.phase.name} permitted=${row.permitted ?: "n/a"} attention=${row.attention()}")
    }
    if (s.available) {
        val g = s.glasses
        val init = s.deviceSettings.initialization
        val firmware = init.firmwareVersion?.takeIf { it.matches(Regex("[0-9]{1,4}(\\.[0-9]{1,4}){1,4}")) }
        appendLine("[Current device and session]")
        val scope = runCatching { model.service().connection.diagnosticScope }.getOrNull()
        appendLine("transportScope=${scope ?: "unavailable"}")
        appendLine("link=${g.link.phase} reconnectWaiting=${g.link.reconnectWaiting} disconnecting=${g.disconnecting} failurePresent=${g.link.lastFailure != null} readback=${s.deviceSettings.readback}")
        appendLine("firmware=${firmware ?: "unknown"} battery=${s.deviceSettings.status.deviceInt("battery")?.takeIf { it in 0..100 } ?: "unknown"} clockSent=${init.clockSent} recorder=${init.recorder}")
        appendLine("hudOwnership=${g.ownership} pageMode=${g.session?.mode} pagePhase=${g.session?.phase} paused=${g.session?.nativePaused} writeMatches=${g.session?.let { it.writtenContent == it.content }} hudError=${g.error != null} nativeNavigation=${g.intent == DisplayIntent.NativeNavigation}")
        appendLine("audio=${g.audio.phase} nativeWakeObserved=${s.nativeWakeObserved} captionActive=${s.captionActive} translationActive=${s.translationActive} offlineReady=${s.offlineReady} offlinePreparing=${s.offlinePreparing}")
        val media = s.mediaCaption
        appendLine("mediaPhase=${media.phase} backend=${media.options.backend} scope=${media.options.scope} language=${media.options.language} translate=${media.options.translateToKorean} model=${media.options.koreanModel} twoPass=${media.options.twoPass} samples=${media.samples} dropped=${media.dropped} firstPcmMs=${media.firstPcmMs} nonzero=${media.heardNonzero} finalCount=${if (media.id != null) s.mediaFinalCount else -1}")
        appendLine("navigationEnabled=${g.navigation.enabled} notificationsConnected=${s.notificationConnected} notificationPhase=${s.notificationReadPhase} sources=${s.navigationEntries.size} switchPending=${s.navigationSwitchPending} routeCanPrepare=${s.nativeRouteCanPrepare} nativeStartCanRun=${s.nativeStartTestCanRun} nativeStartPending=${s.nativeStartTestPending} routePending=${s.nativeRoutePending} presetHandoff=${s.nativePresetHandoffEnabled} presetPending=${s.nativePresetPending} presetCanSync=${s.nativePresetCanSync}")
        val forwarding = model.phoneNotificationSetup()
        appendLine("phoneForwardingEnabled=${forwarding.enabled} selectedEligibleApps=${forwarding.eligibleCount} globalOutputEnabled=${s.appNotificationsEnabled} physicalDelivery=unknown")
        s.navigationEvidence.forEach { e ->
            appendLine("navigationSource=${if (e.packageName == NavigationFeed.PACKAGE) "naver" else "other"} observed=${e.observed} recognized=${e.recognized} unrecognized=${e.unrecognized} walkSteps=${e.walkSteps} nowBarSteps=${e.nowBarSteps} nowBarProgress=${e.nowBarProgress}")
        }
        appendLine("recording=${s.conversation.running} source=${s.conversation.source} mode=${s.conversation.mode} modelReady=${s.conversation.modelReady} recordError=${s.conversation.recordError} resumePending=${s.alwaysOnResumePending}")
        appendLine("phoneAiRunning=${s.phoneRunning} voiceAiPending=${s.voiceAiPending} computerConnected=${s.computerConnected} approvals=${s.aiApprovalCount} activeTasks=${s.aiActiveToolCount} attentionTasks=${s.aiAttentionCount}")
        appendLine("assistantQuestionActive=${s.assistantQuestion != null} assistantQuestionInput=${s.assistantQuestion?.let { if (it.fromVoice) "VOICE" else "PHONE" } ?: "NONE"}")
        appendLine("sharedChatEnabled=${s.chatContinuity.enabled} sharedTurns=${s.chatContinuity.turns.size} wakeArchiveEnabled=${s.chatContinuity.wakeArchiveEnabled} wakeArchiveTurns=${s.chatContinuity.wakeTurns.size} sharedChatError=${s.chatContinuityError.isNotBlank()}")
        appendLine("activeLinkTrial=${s.activeLinkTrial ?: "none"} rawLogCount=${s.logs.size} uiErrorPresent=${model.error != null}")
    } else appendLine("Service unavailable: live device facts unknown; retained evidence follows.")
    // Keep current issue envelopes outside the raw-history compaction budget.
    append(nexus.export())
    appendLine("[Recent diagnostic evidence / labelled comparisons]")
    }
    val evidence = model.diagnosticReport(includeDetails, includeAi)
    val history = DiagnosticIncidentJournal.readReport(evidence)
    val protected = prefix + NexusTimeline.export(NexusTimeline.read(evidence)) + when {
        compact && history != null -> history.block
        history == null -> "[Nexus retained problem observations unavailable or incomplete]\n"
        else -> ""
    }
    val raw = if (compact && history != null) evidence.replace(history.block.trimEnd(), "") else evidence
    val suffix = buildString {
    appendLine()
    appendLine("[Export scope] details=$includeDetails ai=$includeAi compact=$compact. Only retained evidence; unavailable and expired history cannot be reconstructed.")
    if (includeDetails || includeAi) appendLine("[Privacy] Optional text may contain private or sensitive information. Review before sharing. No new recording or automatic upload.")
    else appendLine("[Privacy] Raw logs, free-text errors, conversation/recording contents, route coordinates and credentials are not requested by this export.")
    appendLine("[Report end] reportId=$reportId currentIssues=${nexus.issues.size} currentRows=${nexus.rows.size} coverage=partial-registered-status historyMayBeIncomplete=true")
    }
    return if (compact) DiagnosticClipboard.assemble(protected, raw, suffix, history != null)
        else protected + raw + suffix
}

internal fun statusTone(phase: Phase): OpticalStatusTone = when(phase) {
    Phase.ERROR -> OpticalStatusTone.ERROR
    Phase.BLOCKED -> OpticalStatusTone.ACTION
    Phase.ACTIVE -> OpticalStatusTone.ACTIVE
    Phase.READY -> OpticalStatusTone.READY
    Phase.BUSY, Phase.WAITING -> OpticalStatusTone.WAITING
    else -> OpticalStatusTone.NEUTRAL
}
@Composable private fun statusColor(phase: Phase): Color = opticalStatusInk(statusTone(phase))
/** The ordinary frame exposes one accessible status destination. Only
 * attention and real ongoing capture use the separate text surface below. */
@Composable
internal fun SystemStatusIndicator(model: AppModel, phoneInput: String?, compact: Boolean, open: () -> Unit) {
    val s = model.state
    val rec = recording(s)
    val caption = s.realtimeCaptionStatus
    val capture = when {
        phoneInput != null -> status(if (phoneInput == "마이크 입력 중") Phase.ACTIVE else Phase.BUSY, phoneInput)
        !s.available -> status(Phase.UNKNOWN, "기록 미확인")
        s.conversation.running || s.conversation.stopping || s.alwaysOnResumePending -> rec
        s.realtimeCaptionActive -> status(caption.phase, s.realtimeCaptionLabel)
        s.wakeActive || s.wakePending -> status(Phase.WAITING, "호출 대기")
        s.audioLevels.active -> status(Phase.ACTIVE, "음성 수신 세션")
        caption.phase in setOf(Phase.BUSY, Phase.ERROR) -> caption
        else -> rec
    }
    val link = deviceConnectionStatus(s)
    val ai = selectedAiStatus(model)
    val live = s.aiLiveStatuses
    val aiDisplayPhase = if (ai.phase == Phase.ERROR) Phase.ERROR else live.firstOrNull()?.phase ?: ai.phase
    val description = "안경 · ${link.label}; 기록·입력 · ${capture.label}; AI 연결 · ${ai.label}" +
        live.joinToString("") { "; " + it.label }
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val pressed by interaction.collectIsPressedAsState()
    Surface(onClick = open, color = opticalPressFill(pressed, colors.background, colors.surfaceContainerHigh),
        shape = OpticalControlShape,
        modifier = Modifier.semantics {
            contentDescription = "시스템 현황 열기"
            stateDescription = description
        },
        border = if (focused) androidx.compose.foundation.BorderStroke(2.dp, colors.primary) else null,
        interactionSource = interaction) {
        Row(Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)) {
            if (compact) {
                val tone = when {
                    link.phase == Phase.ERROR || capture.phase == Phase.ERROR || ai.phase == Phase.ERROR -> Phase.ERROR
                    aiDisplayPhase == Phase.WAITING -> Phase.WAITING
                    capture.phase == Phase.ACTIVE -> Phase.ACTIVE
                    live.isNotEmpty() -> aiDisplayPhase
                    else -> Phase.UNKNOWN
                }
                OpticalHeaderStatus(tone, glyphSize = 24) { ink ->
                    Icon(Icons.Outlined.Info, null, Modifier.size(24.dp), tint = ink)
                }
            } else {
                OpticalHeaderStatus(link.phase) { ink ->
                    OpticalFrameGlyph(4, ink, Modifier.size(20.dp))
                }
                OpticalHeaderStatus(capture.phase) { ink ->
                    Icon(Icons.Outlined.MicNone, null, Modifier.size(20.dp), tint = ink)
                }
                OpticalHeaderStatus(aiDisplayPhase) { ink ->
                    OpticalFrameGlyph(1, ink, Modifier.size(20.dp))
                }
            }
        }
    }
}

/** Domain glyph above its state silhouette; the parent owns the single action and semantics. */
@Composable
private fun OpticalHeaderStatus(phase: Phase, glyphSize: Int = 20, glyph: @Composable (Color) -> Unit) {
    val ink = statusColor(phase)
    Column(Modifier.width(glyphSize.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)) {
        glyph(ink)
        OpticalStatusMarker(statusTone(phase), ink)
    }
}

/** Never suppress active recording/input, approvals or actual errors to gain space.
 * Ordinary disconnected/off/unconfirmed setup is available in the header action. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SystemStatusStrip(model: AppModel, phoneInput: String?) {
    val s = model.state
    val rec = recording(s)
    val caption = s.realtimeCaptionStatus
    val link = deviceConnectionStatus(s)
    val ai = selectedAiStatus(model)
    val attention = buildList<Pair<String, Phase>> {
        if (phoneInput != null) add(phoneInput to if (phoneInput == "마이크 입력 중") Phase.ACTIVE else Phase.BUSY)
        if (s.conversation.running || s.conversation.stopping || s.alwaysOnResumePending || s.conversation.reprocessing)
            add(rec.label to rec.phase)
        if (s.realtimeCaptionActive || caption.phase in setOf(Phase.BUSY, Phase.ERROR))
            add((if (s.realtimeCaptionActive) s.realtimeCaptionLabel else caption.label) to caption.phase)
        if (s.wakeActive || s.wakePending) add("호출 대기" to Phase.WAITING)
        if (s.audioLevels.active && none { it.second == Phase.ACTIVE }) add("음성 수신 세션" to Phase.ACTIVE)
        if (link.phase in setOf(Phase.ERROR, Phase.BLOCKED)) add("안경 · ${link.label}" to link.phase)
        if (ai.phase == Phase.ERROR) add("AI · ${ai.label}" to ai.phase)
        s.aiLiveStatuses.forEach { add(it.label to it.phase) }
    }.distinctBy { it.first }
    if (attention.isNotEmpty()) {
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            attention.forEach { (label, phase) ->
                val labelStyle = MaterialTheme.typography.labelMedium
                val ink = if (label == "녹음 중" || label == "마이크 입력 중") MaterialTheme.colorScheme.error else statusColor(phase)
                val markerTop = ((with(LocalDensity.current) { labelStyle.lineHeight.toDp() } - 10.dp) / 2).coerceAtLeast(0.dp)
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    OpticalStatusMarker(statusTone(phase), ink, Modifier.padding(top = markerTop))
                    Text(label, style = labelStyle, color = ink, modifier = Modifier.weight(1f, fill = false))
                }
            }
        }
    }
}
@OptIn(ExperimentalComposeUiApi::class)
@Composable internal fun SystemStatusScreen(model: AppModel, phoneInput: String?, navigate: (Int)->Unit, open: (String)->Unit, connect: ()->Unit, directNexus: Boolean = false) {
    var filter by rememberSaveable { mutableStateOf("전체") }
    val listState = rememberLazyListState()
    var nexusExpanded by rememberSaveable { mutableStateOf(false) }
    val nexusScroll = rememberScrollState()
    val nexusScope = rememberCoroutineScope()
    BackHandler(enabled = nexusExpanded && !directNexus) { nexusExpanded = false }
    fun selectFilter(value: String) {
        if (filter != value) {
            filter = value
            // Return to the filter/result boundary on deliberate selection,
            // not on every incoming status update or configuration change.
            listState.requestScrollToItem(0)
        }
    }
    val nexus = nexusSnapshot(model, phoneInput)
    val data = nexus.rows
    val active = data.count { it.working() }; val attention = data.count { it.attention() }
    val visible = data.filter { filter == "전체" || filter == "작동 중" && it.working() || filter == "확인 필요" && it.attention() }
    val ordered = visible.sortedBy { it.priority() }
    val urgent = ordered.filter { it.attention() || it.working() }
    val remaining = ordered.filterNot { it.attention() || it.working() }
    val sections = buildList<Pair<String,List<SystemRow>>> {
        if(urgent.isNotEmpty()) add("현재 활동 · 확인 필요" to urgent)
        remaining.groupBy { it.group }.forEach { (group, entries) -> add(group to entries) }
    }
    fun go(route: String) { when(route) {
        "device" -> if(model.state.hasFullLink || model.state.linkRecoveryInProgress) navigate(4) else connect()
        "ai" -> navigate(1)
        "ai-work" -> { model.aiWorkOpenRequested = true; navigate(1) }
        "records" -> navigate(2)
        else -> open(route)
    } }
    // The expanded monitor is a separate scroll surface, not a multi-screen
    // lazy item nested among unrelated status rows. Preserve the status list
    // position on exit; keep the graph's own pan/zoom independent.
    if (directNexus || nexusExpanded) {
        Column(Modifier.fillMaxSize()
            .semantics { testTagsAsResourceId = true }.testTag("nexus-status-scroll")
            .verticalScroll(nexusScroll).padding(16.dp)) {
            NexusMonitor(nexus, ::go,
                returnToMonitor = { nexusScope.launch { nexusScroll.scrollTo(0) } },
                expanded = true, changeExpanded = { if (directNexus) open("system-status") else nexusExpanded = it },
                readTimeline = { runCatching { NexusTimeline.read(model.diagnosticReport(false, false)) }.getOrNull() }) {
                runCatching { DiagnosticIncidentJournal.readReport(model.diagnosticReport(false, false)) }.getOrNull()
            }
        }
        return
    }
    LazyColumn(state = listState, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("nexus-status-scroll")) {
        item(key = "status-filter-header") {
            OpticalHeroPanel {
                Text("현재 시스템 상태", style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.semantics { heading() })
                UnifiedDiagnosticCopyButton(model, phoneInput)
                ToolOutlinedButton(onClick = { open("diagnostics") }, modifier = Modifier.fillMaxWidth()) {
                    Text("진단 파일·상세 이력")
                }
                StatusFilterBank(data.size, active, attention, filter, ::selectFilter)
                if (visible.isEmpty()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    OpticalStateLine("해당 상태의 항목이 없습니다.", OpticalStatusTone.NEUTRAL)
                    if (filter != "전체") ToolOutlinedButton(onClick = { selectFilter("전체") },
                        modifier = Modifier.fillMaxWidth()) { Text("전체 상태 보기") }
                }
                val s = model.state
                if(s.conversation.running || s.alwaysOnResumePending)
                    ToolOutlinedButton(onClick = { model.attempt { model.service().stopConversation() } }, enabled = !s.conversation.stopping) { Text(if(s.conversation.reprocessing) "재전사 중지" else "기록 중지") }
                if(s.realtimeCaptionActive) ToolOutlinedButton(onClick = { model.attempt { model.service().stopRealtimeCaption() } }, enabled = s.captionStopEnabled) { Text(s.captionStopLabel) }
                if(s.wakeActive || s.wakePending) ToolOutlinedButton(onClick = { model.attempt { model.service().cancelKoreanWake() } }) { Text("호출 중지") }
                s.unclaimedPeerVoiceExitOffer?.let { offer ->
                    ToolOutlinedButton(onClick = { model.attempt { model.service().requestUnclaimedPeerVoiceExit(offer) } },
                        modifier = Modifier.fillMaxWidth()) { Text("안경 AI 종료 요청") }
                }
                if(s.speechPlaying) ToolOutlinedButton(onClick = { model.attempt { model.service().speechOutput.stop() } }) { Text("음성 출력 중지") }
                UiDetails("상태 표시 기준", "켜짐은 사용 허용 또는 연결 설정, 작동 중은 관측된 세션입니다. 꺼짐은 오류가 아닙니다.")
            }
        }
        item(key = "nexus-monitor") { NexusMonitor(nexus, ::go, returnToMonitor = {},
            expanded = false, changeExpanded = {
                nexusExpanded = it
                if (it) nexusScope.launch { nexusScroll.scrollTo(0) }
            },
            readTimeline = { runCatching { NexusTimeline.read(model.diagnosticReport(false, false)) }.getOrNull() }) {
            runCatching { DiagnosticIncidentJournal.readReport(model.diagnosticReport(false, false)) }.getOrNull()
        } }
        sections.forEach { (group, entries) ->
            item(key = "group:"+group) { SectionLabel(group) }
            items(entries, key = { it.id }) { row ->
                Column {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    val interaction = remember { MutableInteractionSource() }
                    val focused by interaction.collectIsFocusedAsState()
                    val pressed by interaction.collectIsPressedAsState()
                    val colors = MaterialTheme.colorScheme
                    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp)
                        .clip(OpticalControlShape)
                        .background(if (pressed) colors.surfaceContainerHighest else Color.Transparent)
                        .then(if (focused) Modifier.border(2.dp, colors.primary, OpticalControlShape) else Modifier)
                        .clickable(role = Role.Button, interactionSource = interaction,
                            indication = LocalIndication.current, onClick = { go(row.route) })
                        .padding(vertical = 10.dp, horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(row.title, style = MaterialTheme.typography.titleSmall)
                            OpticalStateLine(row.status.label, statusTone(row.status.phase))
                            if (row.detail.isNotBlank() && row.detail != row.status.label) Note(row.detail)
                            row.permitted?.takeUnless { (it && row.status.label == "켜짐") || (!it && row.status.label == "꺼짐") }?.let { Text(if(it) "허용 설정 켜짐" else "허용 설정 꺼짐",
                                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                        Icon(Icons.Outlined.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        item { ToolOutlinedButton(onClick = { open("feature-controls") }, modifier = Modifier.fillMaxWidth()) { Text("자동 기능 허용 설정 관리") } }
    }
}

/** Metrics are the actual filters, rather than separate counters and duplicate chips. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun StatusFilterBank(total: Int, active: Int, attention: Int, filter: String, select: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val items = listOf(
        "all" to Triple("전체", total, colors.onSurface),
        "active" to Triple("작동 중", active, if (active > 0) OpticalActiveInk() else colors.onSurfaceVariant),
        "attention" to Triple("확인 필요", attention, if (attention > 0) colors.tertiary else colors.onSurfaceVariant),
    )
    BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup().semantics { testTagsAsResourceId = true }) {
        if (maxWidth >= 300.dp && LocalDensity.current.fontScale <= 1.3f) {
            Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items.forEach { (key, item) ->
                    val (title, count, ink) = item
                    StatusFilterTile(key, title, count, ink, filter == title, true,
                        Modifier.weight(1f).fillMaxHeight()) { select(title) }
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items.forEach { (key, item) ->
                    val (title, count, ink) = item
                    StatusFilterTile(key, title, count, ink, filter == title, false, Modifier.fillMaxWidth()) { select(title) }
                }
            }
        }
    }
}

@Composable
private fun StatusFilterTile(key: String, title: String, count: Int, ink: Color, selected: Boolean,
                             wide: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val pressed by interaction.collectIsPressedAsState()
    val surface = modifier.heightIn(min = 48.dp).clip(OpticalControlShape)
        .background(when {
            pressed -> colors.surfaceContainerHighest
            selected -> colors.surfaceContainerHigh
            else -> colors.surfaceContainerLowest
        })
        .border(if (focused) 2.dp else 1.dp, if (selected || focused) colors.primary else colors.outline, OpticalControlShape)
        // Expose the visible name and live count once on the actual control.
        // Leave selected-state wording to Compose, rather than replacing it
        // with a count. Stable IDs identify the clickable node in UIAutomator
        // even if its legacy class name is exposed on a virtual child.
        .selectable(selected = selected, role = Role.RadioButton, interactionSource = interaction,
            indication = LocalIndication.current, onClick = onClick)
        .testTag("system-status-filter-$key")
        .semantics { contentDescription = "$title, ${count}개" }
        .padding(horizontal = 8.dp, vertical = 10.dp)
    if (wide) {
        Column(surface, verticalArrangement = Arrangement.SpaceBetween) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f).clearAndSetSemantics {})
                if (selected) Icon(Icons.Outlined.Check, null, tint = colors.primary, modifier = Modifier.size(16.dp))
                else Spacer(Modifier.size(16.dp))
            }
            Spacer(Modifier.height(6.dp))
            Text(count.toString(), style = MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings = "tnum"), color = ink,
                modifier = Modifier.clearAndSetSemantics {})
        }
    } else {
        Row(surface, horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f).clearAndSetSemantics {})
            Text(count.toString(), style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"), color = ink,
                modifier = Modifier.clearAndSetSemantics {})
            if (selected) Icon(Icons.Outlined.Check, null, tint = colors.primary, modifier = Modifier.size(16.dp))
            else Spacer(Modifier.size(16.dp))
        }
    }
}
