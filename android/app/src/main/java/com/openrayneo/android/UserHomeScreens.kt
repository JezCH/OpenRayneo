// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Equal-weight daily shortcuts at normal width; readable full-width controls
 * at narrow widths or expanded font scale. No query or device write on entry.
 */
@Composable
private fun OpticalHomeToday(open: (String) -> Unit) {
    val destinations = listOf(
        Triple("할 일", "content-tasks", Icons.Outlined.Checklist),
        Triple("일정", "content-schedule", Icons.Outlined.CalendarToday),
        Triple("날씨", "content-weather", Icons.Outlined.WbSunny),
    )
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= OpticalMetrics.pairedLayoutWidth &&
            LocalDensity.current.fontScale <= OpticalMetrics.expandedFontScale) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                destinations.forEach { (title, route, icon) ->
                    ToolOutlinedButton(onClick = { open(route) }, modifier = Modifier.weight(1f)) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(icon, null, modifier = Modifier.size(18.dp))
                            Text(title, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                destinations.forEach { (title, route, icon) ->
                    OpticalQuickTile(title, "", icon, Modifier.fillMaxWidth()) { open(route) }
                }
            }
        }
    }
}

private data class BriefingInterval(val label: String, val start: Float, val end: Float)

private fun briefingInterval(from: Long, to: Long, begin: Long, end: Long,
    zone: java.time.ZoneId): BriefingInterval? {
    if (from == Long.MIN_VALUE || to <= from || end <= begin || from >= end || to <= begin) return null
    val ordinaryDay = end - begin == 86_400L
    fun clock(value: Long): String {
        val local = java.time.Instant.ofEpochSecond(value).atZone(zone)
        val pattern = (if (local.second == 0) "HH:mm" else "HH:mm:ss") + if (ordinaryDay) "" else " XXX"
        return local.format(java.time.format.DateTimeFormatter.ofPattern(pattern))
    }
    val startLabel = if (from < begin) "이전부터" else clock(from)
    val endLabel = when {
        to > end -> "이후까지"
        to == end && ordinaryDay -> "24:00"
        to == end -> "다음 날 ${clock(to)}"
        else -> clock(to)
    }
    val daySeconds = (end - begin).toDouble()
    return BriefingInterval("$startLabel – $endLabel",
        ((maxOf(from, begin) - begin) / daySeconds).toFloat(),
        ((minOf(to, end) - begin) / daySeconds).toFloat())
}

/** Preview remaining scheduled time ranges before elapsed ranges.
 * Clock position is not evidence that an activity actually started or finished.
 * Only the caller's valid, overlapping local-day intervals are supplied here.
 */
internal fun briefingSchedulePreviewIndices(intervals: List<Pair<Long, Long>>, observedAt: Long): List<Int> {
    val remaining = intervals.indices.filter { intervals[it].second > observedAt }
        .sortedBy { intervals[it].first }
    val elapsed = intervals.indices.filter { intervals[it].second <= observedAt }
        .sortedByDescending { intervals[it].second }
    return (remaining + elapsed).take(2)
}

/** Read-only projection of the existing device-backed planning store.
 * Cached rows are not a fresh device read. Editing stays in canonical routes. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkspacePlanSummary(model: AppModel, open: (String) -> Unit, weather: Boolean = false) {
    val state = model.state.content
    val zone = java.time.ZoneId.systemDefault()
    val observed = java.time.Instant.now().atZone(zone)
    val today = observed.toLocalDate()
    val begin = today.atStartOfDay(zone).toEpochSecond()
    val end = today.plusDays(1).atStartOfDay(zone).toEpochSecond()
    val tasks = state.todos.filter { it.optInt("status") != 1 || it.optString("syncState") == "outcome_unknown" }
    val scheduleTimes = state.schedules.map { row ->
        Triple(row, row.optLong("startTime", Long.MIN_VALUE), row.optLong("endTime", Long.MIN_VALUE))
    }
    val timedSchedules = scheduleTimes.filter { (_, from, to) -> from != Long.MIN_VALUE && to > from }
    val schedules = timedSchedules.filter { (_, from, to) -> from < end && to > begin }.sortedBy { it.second }
    val unknownScheduleCount = scheduleTimes.size - timedSchedules.size
    val preview = briefingSchedulePreviewIndices(schedules.map { it.second to it.third },
        observed.toEpochSecond()).map { schedules[it] }
    Text(today.format(java.time.format.DateTimeFormatter.ofPattern("M월 d일")), style = MaterialTheme.typography.titleSmall)
    if (state.todos.isNotEmpty() || state.schedules.isNotEmpty()) {
        Note("최근 읽은 안경 콘텐츠 · 현재 기기 값은 각 화면에서 확인")
        if (state.todos.isNotEmpty()) Text("미완료·확인 대기 할 일 ${tasks.size}개", style = MaterialTheme.typography.labelLarge)
        tasks.take(2).forEach { row ->
            Text(row.optString("title") + if (row.optString("syncState") == "outcome_unknown") " · 결과 확인 대기" else "",
                style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
        if (state.schedules.isNotEmpty()) Text(
            (if (unknownScheduleCount > 0) "시각 확인된 오늘 일정 " else "오늘 일정 ") +
                "${schedules.size}개" + if (schedules.size > preview.size) " · ${preview.size}개 표시" else "",
            style = MaterialTheme.typography.labelLarge)
        if (preview.isNotEmpty()) {
            val basisPattern = if (end - begin == 86_400L) "HH:mm" else "HH:mm XXX"
            Note(observed.format(java.time.format.DateTimeFormatter.ofPattern(basisPattern)) +
                " 기준 · 종료 시각이 남은 일정 우선")
        }
        if (preview.isNotEmpty()) BoxWithConstraints(Modifier.fillMaxWidth()) {
            // The same clock scale is useful only on a normal-length day and
            // when the actual content width and font scale leave enough room.
            val showBars = maxWidth >= OpticalMetrics.pairedLayoutWidth &&
                LocalConfiguration.current.screenWidthDp > OpticalMetrics.compactScreenWidthDp &&
                LocalDensity.current.fontScale <= OpticalMetrics.expandedFontScale &&
                end - begin == 86_400L
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (showBars) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("00:00", style = MaterialTheme.typography.labelSmall)
                    Text("24:00", style = MaterialTheme.typography.labelSmall)
                }
                preview.forEach { (row, from, to) ->
                    val interval = briefingInterval(from, to, begin, end, zone)
                    Text(row.optString("title"), style = MaterialTheme.typography.bodyMedium, maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    if (interval != null) {
                        Note(interval.label)
                        if (showBars) {
                            val trackColor = MaterialTheme.colorScheme.outlineVariant
                            val intervalColor = MaterialTheme.colorScheme.primary
                            androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(6.dp)) {
                                val y = size.height / 2f
                                drawLine(trackColor, androidx.compose.ui.geometry.Offset(0f, y),
                                    androidx.compose.ui.geometry.Offset(size.width, y), strokeWidth = size.height)
                                drawLine(intervalColor, androidx.compose.ui.geometry.Offset(size.width * interval.start, y),
                                    androidx.compose.ui.geometry.Offset(size.width * interval.end, y), strokeWidth = size.height)
                            }
                        }
                    }
                }
            }
        }
        if (unknownScheduleCount > 0) Note("시간 확인 필요 일정 ${unknownScheduleCount}개 · 오늘 여부 미확인")
    } else Note("할 일·일정은 연결 후 각 화면에서 확인")
    if (weather) OpticalHomeToday(open)
    else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { open("content-tasks") }) { Icon(Icons.Outlined.Checklist, null); Spacer(Modifier.width(4.dp)); Text("할 일") }
        TextButton(onClick = { open("content-schedule") }) { Icon(Icons.Outlined.CalendarToday, null); Spacer(Modifier.width(4.dp)); Text("일정") }
    }
}

private data class HomeActivityAction(
    val title: String,
    val action: String,
    val enabled: Boolean = true,
    val run: () -> Unit,
)

@Composable
internal fun HomeScreen(model: AppModel, navigate: (Int) -> Unit, open: (String) -> Unit, connect: () -> Unit, openQuestion: (Boolean) -> Unit) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    fun submitQuestion() {
        if (model.phoneDraft.isBlank()) return
        focus.clearFocus()
        keyboard?.hide()
        openQuestion(true)
    }
    val s = model.state
    val linked = s.hasFullLink
    val c = s.conversation
    val recordingBlocked = s.recordingConflictRoute != null
    var requested by remember { mutableStateOf<ConversationMode?>(null) }
    var hintRequested by remember { mutableStateOf(false) }
    var resume by remember { mutableStateOf(false) }
    fun entry(state: CompanionState, hint: Boolean) = SystemStatusPolicy.homeEntry(
        state.hasFullLink, state.linkRecoveryInProgress, state.recordingConflictRoute,
        state.conversation.modelReady && model.speechConfigured, hint,
        model.aiConfigured && model.aiReady, if (model.aiLegacy) "agent-api" else "model")
    fun enterRecording(mode: ConversationMode, hint: Boolean = false) {
        // Resolve again on click. Never stop another session or grant consent here.
        val next = entry(model.state, hint)
        when (next.kind) {
            SystemStatusPolicy.HomeEntryKind.CONNECT -> connect()
            SystemStatusPolicy.HomeEntryKind.CONNECTION -> open("connection")
            SystemStatusPolicy.HomeEntryKind.WORKSPACE -> when (val route = next.route) {
                "records" -> navigate(2)
                "ai" -> navigate(1)
                null -> open("display-controls")
                else -> open(route)
            }
            SystemStatusPolicy.HomeEntryKind.SPEECH, SystemStatusPolicy.HomeEntryKind.AI -> next.route?.let(open)
            SystemStatusPolicy.HomeEntryKind.CONSENT -> if (hint) hintRequested = true else { resume = false; requested = mode }
        }
    }
    fun entryHint(hint: Boolean, normal: String): String {
        val next = entry(s, hint)
        return when (next.kind) {
            // The primary home command already exposes the shared link recovery.
            // Preserve each tile's purpose and its existing click-time admission.
            SystemStatusPolicy.HomeEntryKind.CONNECT, SystemStatusPolicy.HomeEntryKind.CONNECTION -> normal
            SystemStatusPolicy.HomeEntryKind.SPEECH -> "음성 인식 준비 필요"
            SystemStatusPolicy.HomeEntryKind.AI -> "AI 연결 확인 필요"
            SystemStatusPolicy.HomeEntryKind.WORKSPACE -> when (next.route) {
                "records" -> "진행 중인 기록 확인"
                "ai" -> "진행 중인 AI 작업 확인"
                else -> (next.route?.let { CompanionRoutePolicy.title(it) } ?: "현재 기능") + " 확인"
            }
            SystemStatusPolicy.HomeEntryKind.CONSENT -> normal
        }
    }
    val dailyEntry = entry(s, false)
    val dailyLabel = when (dailyEntry.kind) {
        SystemStatusPolicy.HomeEntryKind.CONNECT -> "안경 연결"
        SystemStatusPolicy.HomeEntryKind.CONNECTION -> "연결 상태·복구 확인"
        SystemStatusPolicy.HomeEntryKind.SPEECH -> "음성 인식 준비"
        SystemStatusPolicy.HomeEntryKind.WORKSPACE -> "현재 기능 확인"
        SystemStatusPolicy.HomeEntryKind.AI -> "AI 연결 확인"
        SystemStatusPolicy.HomeEntryKind.CONSENT -> "일상 기록 시작"
    }
    val activity = when {
        !s.available -> "서비스 상태 확인 중"
        s.alwaysOnResumePending || c.stopping || c.running -> recording(s).label
        s.wakeActive -> "한국어 호출 대기 중"
        s.wakePending -> "한국어 호출 응답 대기 중"
        s.realtimeCaptionActive -> s.realtimeCaptionLabel
        s.teleprompter.active != null -> "프롬프터 사용 중"
        s.teleprompter.busy -> "프롬프터 준비 중"
        s.glasses.navigation.enabled -> "길 안내 중"
        s.aiQuestionStatus.phase == SystemStatusPolicy.Phase.BUSY -> s.aiQuestionStatus.label
        s.computerRunning -> "PC 작업 처리 중"
        s.migration.busy -> "기록 이전 중"
        s.mediaTranslation.preparing || s.offlinePreparing -> "번역 엔진 준비 중"
        s.speechPlaying -> if (s.speechEngineStarted) "음성 재생 중" else "음성 출력 준비 중"
        s.nativeWakeAvailable -> "안경 기본 호출 처리 중"
        c.summarizing -> "기록 요약 중"
        recordingBlocked -> "다른 기능 사용 중"
        else -> "대기 중"
    }
    // Preserve the existing primary-action order while retaining other active sessions.
    // These entries describe sessions/control availability, not verified HUD output.
    val activityActions = buildList<HomeActivityAction> {
        if (c.running || c.stopping || s.alwaysOnResumePending)
            add(HomeActivityAction(recording(s).label, if (c.stopping) "마무리 중…" else if (c.reprocessing) "재전사 중지" else "기록 중지", !c.stopping) { model.attempt { model.service().stopConversation() } })
        if (s.wakeActive || s.wakePending)
            add(HomeActivityAction(if (s.wakePending) "한국어 호출 응답 대기" else "한국어 호출 대기", "한국어 호출 중지") { model.attempt { model.service().cancelKoreanWake() } })
        if (s.realtimeCaptionActive)
            add(HomeActivityAction(s.realtimeCaptionLabel, s.captionStopLabel, s.captionStopEnabled) { model.attempt { model.service().stopRealtimeCaption() } })
        if (s.teleprompter.active != null || s.teleprompter.busy)
            add(HomeActivityAction(if (s.teleprompter.active != null) "프롬프터 사용 중" else "프롬프터 준비 중", "프롬프터 제어") { open("teleprompter") })
        if (s.glasses.navigation.enabled)
            add(HomeActivityAction("길 안내 세션", "길 안내 제어") { open("navigation") })
        if (s.aiQuestionStatus.phase == SystemStatusPolicy.Phase.BUSY || s.computerRunning)
            add(HomeActivityAction(if (s.aiQuestionStatus.phase == SystemStatusPolicy.Phase.BUSY) s.aiQuestionStatus.label else "PC 작업 처리 중",
                "AI 작업 확인") { open("work") })
        if (s.migration.busy)
            add(HomeActivityAction("기록 이전 중", "기록 이전 확인") { open("record-migration") })
        if (s.mediaTranslation.preparing || s.offlinePreparing)
            add(HomeActivityAction("번역 엔진 준비 중", "번역 준비 상태") { open("captions") })
        if (s.speechPlaying)
            add(HomeActivityAction(if (s.speechEngineStarted) "음성 재생 중" else "음성 출력 준비 중", "음성 재생 중지") { model.attempt { model.service().speechOutput.stop() } })
        if (s.nativeWakeAvailable)
            add(HomeActivityAction("안경 기본 호출 처리 중", "호출 상태 확인") { open("korean-wake") })
    }
    val primaryAction = activityActions.firstOrNull()
    val primaryLabel = primaryAction?.action ?: dailyLabel
    val primaryEnabled = primaryAction?.let { it.enabled && s.available } ?: !c.stopping
    val runPrimary: () -> Unit = primaryAction?.run ?: { enterRecording(ConversationMode.DAILY) }
    // A phone AI question does not require an attached or recording-ready pair of glasses.
    // Keep active-session controls first; expose recording/link recovery separately when idle.
    val idleCommand = primaryAction == null && s.available && !c.summarizing && !recordingBlocked
    val homeListState = rememberLazyListState()
    val coreInViewport by remember(homeListState) {
        derivedStateOf { homeListState.layoutInfo.visibleItemsInfo.any { it.key == "current-activity" } }
    }
    val coreVisible = model.opticalArtworkVisible && coreInViewport
    LazyColumn(state = homeListState, modifier = Modifier.imePadding(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item(key = "current-activity") {
            OpticalHeroPanel {
                // The command core is optical artwork, not fabricated telemetry.
                // Preserve a compact recovery/activity surface when a task owns the device.
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val availableWidth = maxWidth
                    val wide = availableWidth >= OpticalMetrics.pairedLayoutWidth &&
                        LocalDensity.current.fontScale <= OpticalMetrics.expandedFontScale
                    // Work can outlive its question or run alongside another device activity.
                    // Read the existing live projection; a retained receipt is never live execution.
                    val liveAi = s.aiLiveStatuses.firstOrNull()
                    val ai = if (idleCommand) liveAi ?: selectedAiStatus(model) else liveAi
                    val recentResult = if (idleCommand && liveAi == null) {
                        s.agentReceipts.firstOrNull { it.kind == AiWorkQueuePolicy.Kind.HISTORY }
                    } else null
                    val blocked = !s.available || s.aiApprovalCount > 0 ||
                        (!idleCommand && (c.stopping || c.reprocessing))
                    val requesting = !blocked && (s.aiActiveToolCount > 0 ||
                        s.aiQuestionStatus.phase == SystemStatusPolicy.Phase.BUSY || s.computerRunning)
                    val playing = !idleCommand && !blocked && s.speechPlaying && s.speechEngineStarted
                    val source = model.takeIf { !idleCommand && !blocked && s.audioLevels.active && coreVisible }
                    val tone = when {
                        !s.available -> OpticalStatusTone.ERROR
                        s.aiApprovalCount > 0 -> OpticalStatusTone.ACTION
                        ai != null -> statusTone(ai.phase)
                        requesting -> OpticalStatusTone.WAITING
                        else -> OpticalStatusTone.NEUTRAL
                    }
                    val screenHeight = LocalConfiguration.current.screenHeightDp
                    val imeOpen = WindowInsets.ime.getBottom(LocalDensity.current) > 0
                    // Pending work is independent of the assistant's visual identity.
                    // Keep the central aperture in the idle workspace, even with retained receipts.
                    // Reclaim vertical space for editing and active-session recovery.
                    val centered = idleCommand && !imeOpen && model.phoneDraft.isBlank()
                    val coreSize = when {
                        centered && wide && screenHeight >= 760 -> 128.dp
                        centered && wide && screenHeight >= 640 -> 112.dp
                        centered -> 88.dp
                        else -> 64.dp
                    }.coerceAtMost(availableWidth)
                    val expressive = centered && wide && tone != OpticalStatusTone.ERROR &&
                        tone != OpticalStatusTone.ACTION
                    val core: @Composable () -> Unit = {
                        EdithPrecisionCore(
                            Modifier.size(coreSize),
                            tone, coreVisible, compact = !expressive,
                            motionAllowed = !blocked, requesting = requesting, playing = playing,
                            audioModel = source, audioSession = if (source == null) 0L else s.audioLevels.startedAt)
                    }
                    val commandHeading: @Composable () -> Unit = {
                        if (idleCommand) {
                            Text("질문하기", style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.semantics { heading() })
                            if (ai != null) OpticalStateLine("AI · " + ai.label, tone)
                            // Reuse the receipt's qualified status, not a fabricated success.
                            // History is visibly separate from the live state and never animates the core.
                            recentResult?.let { receipt ->
                                Text("최근 업무 · " + receipt.origin + " · " + receipt.status,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        } else {
                            Text("현재 활동", style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(activity, style = MaterialTheme.typography.headlineSmall,
                                modifier = Modifier.semantics { heading() })
                            if (ai != null && ai.label != activity)
                                OpticalStateLine("AI · " + ai.label, tone)
                        }
                    }
                    if (centered) {
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            core()
                            commandHeading()
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                commandHeading()
                            }
                            if (wide) core()
                        }
                    }
                }
                // Stop/recovery stays first. Submit only on an explicit user
                // action; the existing EDITH composer owns readiness and send.
                if (!idleCommand) ToolButton(onClick = runPrimary, enabled = primaryEnabled,
                    modifier = Modifier.fillMaxWidth()) { Text(primaryLabel) }
                OpticalOutlinedField(model.phoneDraft, { model.phoneDraft = it },
                    "질문 입력", modifier = Modifier.fillMaxWidth(), maxLines = 2,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submitQuestion() }),
                    trailingIcon = {
                        IconButton(onClick = { submitQuestion() }, enabled = model.phoneDraft.isNotBlank()) {
                            Icon(Icons.AutoMirrored.Outlined.Send, "EDITH에 질문 전송")
                        }
                    })
                if (idleCommand && dailyEntry.kind != SystemStatusPolicy.HomeEntryKind.CONSENT)
                    TextButton(onClick = runPrimary, enabled = primaryEnabled,
                        modifier = Modifier.heightIn(min = OpticalMetrics.touchTarget)) { Text(primaryLabel) }
                if (model.config.optBoolean("ambientWakeEnabled") && c.running && !c.reprocessing && (c.source == ConversationSource.ALWAYS_ON || (c.source == ConversationSource.REALTIME && model.config.optBoolean("fastRealtimeHints")))) Note("한국어 호출: " + s.ambientWakeStatus)
            }
        }
        // A previous recording failure is not an error of the shared AI draft.
        if (c.error != null) item(key = "record-recovery") {
            OpticalRecoveryLink(if (c.running || c.stopping) "기록 확인 필요" else "최근 기록 오류",
                c.error) { navigate(2) }
        }
        if (s.aiHasWorkAttention) item(key = "work-attention") {
            // The persistent status strip already reports current work counts.
            // Keep a direct action rather than repeating the same status in a large card.
            TextButton(onClick = { open("work") },
                modifier = Modifier.fillMaxWidth().heightIn(min = OpticalMetrics.touchTarget)) {
                Icon(Icons.Outlined.AutoAwesome, null)
                Spacer(Modifier.width(8.dp))
                Text(when {
                    s.aiApprovalCount > 0 -> "승인 요청 확인"
                    s.aiActiveToolCount > 0 -> "실행 중인 작업 확인"
                    else -> "대기·재확인 작업 확인"
                })
            }
        }
        if (s.available && activityActions.size > 1) item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel("함께 사용 중")
                activityActions.drop(1).forEach { entry ->
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    OpticalActivityActionRow(entry.title, entry.action, entry.enabled, entry.run)
                }
            }
        }
        // Keep the existing media capture state and route; do not restart or
        // switch capture backends automatically when sound is absent or capture fails.
        if (s.realtimeCaptionStatus.phase == SystemStatusPolicy.Phase.ERROR) item {
            OpticalRecoveryLink("최근 재생음 자막 오류", s.mediaCaption.detail.ifBlank { "자막 수집 방식과 권한을 확인하세요." }) { open("caption-media-start") }
        }
        if (s.captionNeedsAudioCheck) item {
            FeatureLink("재생음이 감지되지 않음", "재생 및 캡처 권한 확인", Icons.Outlined.GraphicEq) { open("caption-media-start") }
        }
        item(key = "core-launch-heading") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text("바로 사용", style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f).semantics { heading() })
            }
        }
        item(key = "core-launch-bank") {
            OpticalCommandBank(first = { tileModifier ->
                OpticalLaunchTile("일상 기록", entryHint(false, "전사 · 기억"), OpticalCommand.RECORD, tileModifier, banked = true) {
                    enterRecording(ConversationMode.DAILY)
                }
            }, second = { tileModifier ->
                OpticalLaunchTile("회의 기록", entryHint(false, "전사 · 요약"), OpticalCommand.MEETING, tileModifier, banked = true) {
                    enterRecording(ConversationMode.MEETING)
                }
            }, third = { tileModifier ->
                OpticalLaunchTile("실시간 힌트", entryHint(true, "대화 중 짧은 도움"), OpticalCommand.HINT, tileModifier, banked = true) {
                    enterRecording(ConversationMode.DAILY, hint = true)
                }
            }, fourth = { tileModifier ->
                OpticalLaunchTile("한국어 호출", "", OpticalCommand.WAKE, tileModifier, banked = true) { open("korean-wake") }
            })
        }
        item(key = "today-tools") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SectionLabel("오늘의 브리핑")
                WorkspacePlanSummary(model, open, weather = true)
            }
        }
        item(key = "work-overview-link") {
            FeatureLink("전체 업무 보기", "진행 · 승인 · 결과 · 일정", Icons.Outlined.Checklist) { open("work") }
        }
        item(key = "assistant-continuity") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SectionLabel("대화 및 제안")
                FeatureLink("대화 이어가기", "현재 AI 대화 · 답변 및 이전 내용", Icons.AutoMirrored.Outlined.Chat) { openQuestion(false) }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                FeatureLink("EDITH의 제안", "기록에서 추천된 일정 및 할 일 확인", Icons.Outlined.AutoAwesome) { open("follow-up-inbox") }
            }
        }
        item(key = "caption-launch-heading") {
            Text("실시간 자막 · 휴대폰에서 시작", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(top = 8.dp, bottom = 2.dp).semantics { heading() })
        }
        item(key = "caption-launch-bank") {
            OpticalCommandBank(first = { tileModifier ->
                OpticalLaunchTile("영상 자막", "유튜브·휴대폰 재생음", OpticalCommand.VIDEO, tileModifier, banked = true) { open("caption-media-start") }
            }, second = { tileModifier ->
                OpticalLaunchTile("한영 통역", "", OpticalCommand.INTERPRET, tileModifier, banked = true) { open("caption-bilingual-start") }
            }, third = { tileModifier ->
                OpticalLaunchTile("주변 대화 자막", "자동 한국어 자막", OpticalCommand.AMBIENT, tileModifier, banked = true) { open("caption-ambient-start") }
            }, fourth = { tileModifier ->
                OpticalLaunchTile("자막 설정·진단", "", OpticalCommand.TUNE, tileModifier, banked = true) { open("captions") }
            })
        }
        item(key = "caption-launch-note") {
            if (s.realtimeCaptionActive) Note("다른 자막을 시작하려면 현재 자막을 중지하세요.")
        }
        item(key = "navigation-launch") {
            OpticalLaunchTile("길 안내", "", OpticalCommand.ROUTE, Modifier.fillMaxWidth()) { open("navigation") }
        }
        item { FeatureLink("모든 기능", "자막 · 프롬프터 · 길 안내 · 날씨", Icons.Outlined.Dashboard) { navigate(3) } }
        item {
            FeatureLink("Nexus", "전체 기능 연결 · 상태 · 진단", Icons.Outlined.AccountTree) {
                navigate(CompanionRoutePolicy.NEXUS)
            }
        }
        item { SectionLabel("시스템 및 설정") }
        item(key = "home-system-channels") {
            val ai = selectedAiStatus(model)
            val connection = deviceConnectionStatus(s)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                HomeStatusChannel("AI 연결", "AI 설정",
                    onClick = { open(if (model.aiLegacy) "agent-api" else "model") }) {
                    OpticalStateLine(ai.label, statusTone(ai.phase))
                    if (!model.aiLegacy && model.aiConfigured && model.aiStatus != ai.label) Note(model.aiStatus)
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                HomeStatusChannel(model.deviceName, if (managesConnection(s)) "연결 관리" else "안경 연결",
                    onClick = { if (managesConnection(model.state)) open("connection") else connect() }) {
                    OpticalStateLine(connection.label, statusTone(connection.phase))
                    if (linked) Note("통신 연결 · " + s.deviceSettings.readback.label)
                    else if (s.glasses.link.detail.isNotBlank() && s.glasses.link.detail != connection.label) Note(s.glasses.link.detail)
                    if (!linked) s.glasses.link.lastFailure?.let { Note("최근 연결 원인: $it") }
                    if (linked && s.deviceSettings.loaded && s.deviceSettings.readback == DeviceReadback.VERIFIED)
                        s.deviceSettings.status.deviceInt("battery")?.takeIf { it in 0..100 }?.let {
                            Text("배터리 $it%", style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
                        }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                HomeStatusChannel("음성 인식", "인식 설정", onClick = { open("voice-asr") }) {
                    val configured = model.speechConfigured
                    val speechLabel = when {
                        !s.available -> "서비스 준비 중"
                        !configured -> "인식 모델 설정 필요"
                        !c.modelReady -> "기록 엔진 초기화 대기"
                        SpeechRounds.model(model.config) == null -> "외부 음성 인식 설정됨"
                        else -> "기기 내장 모델 확보됨"
                    }
                    OpticalStateLine(speechLabel, when {
                        !s.available || configured && !c.modelReady -> OpticalStatusTone.WAITING
                        !configured -> OpticalStatusTone.ACTION
                        else -> OpticalStatusTone.NEUTRAL
                    })
                }
                if (s.glasses.link.reconnectWaiting) TextButton(onClick = { model.attempt { model.service().disconnect() } },
                    enabled = s.available, modifier = Modifier.heightIn(min = 48.dp)) { Text("자동 재연결 중지") }
            }
        }

        item { FeatureLink("자동 기능 관리", if (model.recommendedPending) "호출·힌트·기억·알림 설정 확인" else "호출·힌트·기억·알림의 실행 상태", Icons.Outlined.Tune) { open("feature-controls") } }
        if (AppUpdate.supported && model.updateCheck.candidate != null && model.updateCheck.error.isBlank()) {
            val installView = AppUpdateInstall.view
            val subtitle = if (AppUpdateInstall.state.busy || AppUpdateInstall.stage == UpdateInstallStage.INSTALLED)
                installView.headline + " · " + installView.detail else model.updateCheck.summary
            item { FeatureLink("앱 업데이트", subtitle, Icons.Outlined.Settings) { open("app-update") } }
        }
        item {
            Column {
                OpticalSwitchRow(checked = s.focusMode, enabled = linked && s.available,
                    onCheckedChange = { enabled ->
                        model.attempt { model.service().applyFocusCommand(if (enabled) FocusPolicy.Command.FOCUS_ON else FocusPolicy.Command.FOCUS_OFF) }
                    }) {
                    Text("집중 모드", style = MaterialTheme.typography.titleMedium)
                    Note("기록은 유지하고 자동 힌트와 일부 알림을 제한")
                }
            }
        }
        item {
            FeatureLink("기록 찾아보기", "저장된 기록 " + c.records.size + "개", Icons.Outlined.FolderOpen) { navigate(2) }
            if (c.recovery.needsAttention) Note(c.recovery.notice())
        }
    }
    requested?.let { mode ->
        OpticalDecisionDialog(onDismissRequest = { requested = null },
            title = { Text(mode.title + " 기록을 시작할까요?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("안경 마이크의 대화를 인식하고 기록합니다. 현재 보존 설정에 따라 원본 음성이 저장될 수 있으며, 설정된 AI 서비스에 전사가 전달될 수 있습니다. 참여자 동의와 장소 보안 규칙을 확인하세요.")
                    if (mode == ConversationMode.DAILY) OpticalCheckRow(checked = resume, onCheckedChange = { resume = it }) {
                        Text("이번 기록만 같은 안경 재연결 시 자동 재개 (서비스 종료 전까지)")
                    }
                }
            },
            confirmButton = { OpticalDialogConfirm(enabled = linked && c.modelReady && model.speechConfigured && !recordingBlocked,
                onClick = {
                    requested = null
                    model.attempt { model.service().startConversation(mode, ConversationSource.ALWAYS_ON, resumeOnReconnect = mode == ConversationMode.DAILY && resume) }
                }) { Text("동의하고 시작") } },
            dismissButton = { OpticalDialogDismiss(onClick = { requested = null }) { Text("취소") } })
    }
    if (hintRequested) OpticalDecisionDialog(onDismissRequest = { hintRequested = false },
        title = { Text("실시간 힌트를 시작할까요?") },
        text = { Text("안경 음성을 인식하고 일상 기록을 시작합니다. 현재 발화는 연결된 AI 모델에 전송될 수 있으며 이용량이나 요금이 발생할 수 있습니다. 참여자 동의와 보안 규칙을 확인하세요.") },
        confirmButton = { OpticalDialogConfirm(enabled = linked && c.modelReady && model.speechConfigured && model.aiConfigured && model.aiReady && !recordingBlocked,
            onClick = { hintRequested = false; model.attempt { model.service().startRealtimeHint() } }) { Text("동의하고 시작") } },
        dismissButton = { OpticalDialogDismiss(onClick = { hintRequested = false }) { Text("취소") } })
}

/** Two real system channels share a quiet instrument plane. Reflow
 * controls rather than compressing device names and diagnostic text. */
@Composable
private fun HomeStatusChannel(title: String, action: String, onClick: () -> Unit,
    content: @Composable ColumnScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 260.dp || LocalDensity.current.fontScale > 1.3f
        val summary: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.labelLarge)
                content()
            }
        }
        if (compact) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            summary(Modifier.fillMaxWidth())
            TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(action) }
        } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            summary(Modifier.weight(1f))
            TextButton(onClick = onClick, modifier = Modifier.heightIn(min = 48.dp)) { Text(action) }
        }
    }
}

private data class ToolDestination(
    val title: String,
    val searchKeywords: String,
    val icon: ImageVector,
    val status: String? = null,
    val symbol: OpticalCommand? = null,
    val capabilities: String = "",
    val id: String = title,
    val signal: SystemStatusPolicy.Status? = null,
    val open: () -> Unit,
)

/** Group related destinations without giving every navigation row its own card. */
@Composable
private fun ToolDestinationGroup(title: String, destinations: List<ToolDestination>) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 2.dp).semantics { heading() })
        destinations.forEachIndexed { index, destination ->
            key(destination.id) {
                val status: (@Composable () -> Unit)? = if (destination.signal == null && destination.status == null) null else {
                    {
                        if (destination.signal != null)
                            OpticalStateLine(destination.signal.label, statusTone(destination.signal.phase))
                        else destination.status?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) }
                    }
                }
                OpticalNavigationRow(destination.title, destination.capabilities, destination.icon,
                    symbol = destination.symbol, status = status, onClick = destination.open)
                if (index < destinations.lastIndex)
                    HorizontalDivider(Modifier.padding(start = 38.dp), color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}

@Composable
internal fun ToolsScreen(model: AppModel, open: (String) -> Unit, navigate: (Int) -> Unit) {
    val s = model.state
    val visible = s.available
    val recordingStatus = if (visible && (s.conversation.running || s.conversation.stopping || s.alwaysOnResumePending)) recording(s).label else null
    // Use the existing capture observation, not translator.active, for a
    // playback attempt that is starting, stopping, or failed. Search can hide
    // the parent row, so the matching variant must carry its own real status.
    val playbackSignal = when {
        !visible -> null
        s.mediaCaption.busy -> s.playbackObservation.status
        s.mediaCaption.phase == MediaCapturePhase.ERROR ->
            SystemStatusPolicy.Status(SystemStatusPolicy.Phase.ERROR, "최근 재생음 오류")
        else -> null
    }
    val ambientSignal = if (visible && s.realtimeCaptionActive && !s.mediaCaption.busy)
        s.realtimeCaptionStatus.copy(label = s.realtimeCaptionLabel) else null
    val captionSignal = when {
        !visible -> null
        s.mediaCaption.busy -> playbackSignal?.let { it.copy(label = "재생음 · " + it.label) }
        ambientSignal != null -> ambientSignal
        s.mediaTranslation.preparing || s.offlinePreparing -> s.realtimeCaptionStatus
        else -> playbackSignal
    }
    var query by rememberSaveable { mutableStateOf("") }
    val terms = CompanionRoutePolicy.searchTerms(query)
    val catalog = if (terms.isEmpty()) CompanionRoutePolicy.primaryTools else CompanionRoutePolicy.tools
    val groups = catalog.groupBy { checkNotNull(it.tool).group }
    val matches = groups.mapNotNull { (group, entries) ->
        val destinations = entries.filter { CompanionRoutePolicy.matchesTool(it, terms) }.map { feature ->
            val entry = checkNotNull(feature.tool)
            val symbol = when (feature.id) {
                "captions" -> OpticalCommand.CAPTION
                "teleprompter" -> OpticalCommand.PROMPTER
                "navigation" -> OpticalCommand.ROUTE
                "local-clock" -> OpticalCommand.CLOCK
                "records" -> OpticalCommand.RECORD
                "korean-wake" -> OpticalCommand.WAKE
                "display-controls" -> OpticalCommand.DISPLAY
                else -> null
            }
            val icon = when (feature.id) {
                "teleprompter" -> Icons.Outlined.Description
                "navigation" -> Icons.Outlined.NearMe
                "local-clock" -> Icons.Outlined.Timer
                "content-tasks" -> Icons.Outlined.Checklist
                "content-schedule" -> Icons.Outlined.CalendarToday
                "content-weather" -> Icons.Outlined.WbSunny
                "phone-media" -> Icons.Outlined.PlayArrow
                "korean-wake" -> Icons.Outlined.Mic
                "display-controls" -> Icons.Outlined.Visibility
                else -> Icons.Outlined.GraphicEq
            }
            val status = if (!visible) null else when (feature.id) {
                "records" -> recordingStatus
                "teleprompter" -> if (s.teleprompter.active != null || s.teleprompter.busy) s.teleprompter.notice else null
                "navigation" -> if (s.glasses.navigation.enabled) "안내 중" else null
                "korean-wake" -> when {
                    s.wakeActive -> "호출 대기 중"
                    s.wakePending -> "질문 응답 대기 중"
                    s.nativeWakeAvailable -> "기본 호출 처리 중"
                    else -> null
                }
                else -> null
            }
            ToolDestination(entry.title, entry.aliases, icon, status = status, symbol = symbol, capabilities = entry.detail, id = feature.id,
                signal = captionSignal.takeIf { feature.id == "captions" }) {
                feature.route?.let(open) ?: feature.tab?.let(navigate)
            }
        }
        val expanded = if (group == "대화·언어") {
            val actions = CompanionRoutePolicy.matchingCaptionVariants(terms).map { variant ->
                val symbol = when (variant.route) {
                    "caption-media-start" -> OpticalCommand.VIDEO
                    "caption-bilingual-start" -> OpticalCommand.INTERPRET
                    "caption-ambient-start" -> OpticalCommand.AMBIENT
                    else -> OpticalCommand.CAPTION
                }
                val signal = when (variant.route) {
                    "caption-media-start" -> playbackSignal
                    "caption-bilingual-start" -> ambientSignal.takeIf { !s.automaticKoreanCaptions && !s.captionActive }
                    "caption-ambient-start" -> ambientSignal.takeIf { s.automaticKoreanCaptions }
                    else -> null
                }
                ToolDestination(variant.title, "", Icons.Outlined.GraphicEq,
                    symbol = symbol, capabilities = variant.detail, id = variant.route, signal = signal) { open(variant.route) }
            }
            val parentIndex = destinations.indexOfFirst { it.id == "captions" }
            // Searching a visible action must reach its focused entry, even if
            // the generic captions entry does not match. Browse order stays stable.
            if (terms.isNotEmpty() || parentIndex < 0) actions + destinations
            else destinations.take(parentIndex + 1) + actions + destinations.drop(parentIndex + 1)
        } else destinations
        if (expanded.isEmpty()) null else group to expanded
    }
    val settingShortcuts = CompanionRoutePolicy.settingShortcuts(terms, AppUpdate.supported).map { feature ->
        val entry = checkNotNull(feature.setting)
        // Reuse a known destination's visual identity when search exposes it
        // through another entry. The label still distinguishes a setting from
        // an executable command; these glyphs do not imply current readiness.
        val symbol = when (feature.id) {
            "korean-wake" -> OpticalCommand.WAKE
            "teleprompter" -> OpticalCommand.PROMPTER
            "voice-output" -> OpticalCommand.DISPLAY
            else -> null
        }
        val icon = when (feature.id) {
            "content" -> Icons.Outlined.Dashboard
            "computer" -> Icons.Outlined.Computer
            "phone-notifications" -> Icons.Outlined.NotificationsNone
            "diagnostics" -> Icons.Outlined.Tune
            else -> Icons.Outlined.Settings
        }
        ToolDestination(entry.title, entry.aliases, icon, symbol = symbol,
            capabilities = "${entry.group} · 설정 바로가기", id = feature.id) {
            open(checkNotNull(feature.route))
        }
    }
    LazyColumn(modifier = Modifier.imePadding(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            OpticalSearchField(query, { query = it }, "기능 찾기")
            if (terms.isNotEmpty()) Text("검색 결과 ${matches.sumOf { it.second.size } + settingShortcuts.size}개",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp))
        }
        matches.forEach { (group, destinations) ->
            item(key = group) { ToolDestinationGroup(group, destinations) }
        }
        if (settingShortcuts.isNotEmpty()) item(key = "settings-shortcuts") {
            ToolDestinationGroup("설정 바로가기", settingShortcuts)
        }
        if (matches.isEmpty() && settingShortcuts.isEmpty()) item {
            Note("검색 결과 없음")
            ToolOutlinedButton(onClick = { query = "" }, modifier = Modifier.fillMaxWidth()) { Text("전체 기능 보기") }
        }
    }
}

/** Explicitly yield our transport; never infer or change another app's connection. */
@Composable
internal fun ConnectionReleaseControls(model: AppModel) {
    val s = model.state
    val link = s.glasses.link
    val releasing = s.glasses.disconnecting || link.phase == LinkPhase.CLOSING
    val canRelease = link.reconnectWaiting || link.phase in setOf(LinkPhase.FULL, LinkPhase.BLE_ONLY, LinkPhase.CONNECTING, LinkPhase.SCANNING, LinkPhase.RETRY_WAIT)
    if (releasing) Note("안경 연결 해제 중 · 완료 후 공식 앱을 여세요.")
    else if (canRelease) {
        ToolOutlinedButton(onClick = { model.attempt { model.service().disconnect() } }, enabled = s.available) {
            Text(if (link.reconnectWaiting) "자동 재연결 중지 · 연결 반환" else "연결 해제 · 공식 앱 사용")
        }
        Note("자체 앱 연결과 기록 자동 복구를 종료합니다. 페어링·계정·저장 기록은 유지됩니다.")
    } else if (s.available && link.phase == LinkPhase.DISCONNECTED) {
        Note("공식 앱에서 연결할 수 있습니다. 돌아올 때 공식 앱 연결을 먼저 해제하세요.")
    } else Note("연결 상태 확인 중")
    Note("두 앱의 동시 제어는 검증되지 않았습니다. 앱 전환 시 연결과 자동 재연결을 먼저 종료하세요.")
}

private fun managesConnection(state: CompanionState): Boolean =
    state.linkRecoveryInProgress || state.glasses.link.reconnectWaiting || state.glasses.link.phase in setOf(
        LinkPhase.FULL, LinkPhase.BLE_ONLY, LinkPhase.CONNECTING, LinkPhase.SCANNING, LinkPhase.RETRY_WAIT, LinkPhase.CLOSING,
    )

@Composable
internal fun DeviceOverview(model: AppModel, connect: () -> Unit, open: (String) -> Unit) {
    val s = model.state
    val linked = s.hasFullLink
    val connection = deviceConnectionStatus(s)
    val battery = if (linked && s.deviceSettings.loaded && s.deviceSettings.readback == DeviceReadback.VERIFIED)
        s.deviceSettings.status.deviceInt("battery")?.takeIf { it in 0..100 } else null
    val managing = managesConnection(s)
    LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            OpticalHeroPanel {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val showArt = maxWidth >= 280.dp && androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.3f
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(model.deviceName, style = MaterialTheme.typography.headlineSmall)
                            OpticalStateLine(connection.label, statusTone(connection.phase))
                        }
                        if (showArt)
                            GlassesArtwork(Modifier.width(128.dp).height(78.dp), MaterialTheme.colorScheme.primary)
                    }
                }
                // A dedicated instrument readout: the percentage and scale are
                // driven by the same verified device report. Never draw an empty
                // gauge for a missing report (it could be mistaken for 0%).
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (battery != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("배터리", style = MaterialTheme.typography.titleSmall)
                                Text("기기 보고값", style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text("${battery}%", style = MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings = "tnum"))
                        }
                        LinearProgressIndicator(progress = { battery / 100f },
                            modifier = Modifier.fillMaxWidth().height(4.dp),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest)
                    }
                } else {
                    Text("배터리 미확인", style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                // Keep the actual device readback boundary next to the battery;
                // transport diagnostics are secondary to the connection action.
                if (linked) Note("안경 표시·음성 수신 미확인")
                else if (s.available && s.glasses.link.detail.isNotBlank() && s.glasses.link.detail != connection.label)
                    Note(s.glasses.link.detail)
                ToolButton(onClick = { if (managing) open("connection") else connect() },
                    modifier = Modifier.fillMaxWidth()) { Text(if (managing) "연결 관리" else "안경 연결") }
                if (!linked || s.glasses.link.lastFailure != null) {
                    TextButton(onClick = { open("diagnostics") }, modifier = Modifier.fillMaxWidth()) {
                        Text("연결 문제 해결")
                    }
                }
                if (s.available) s.glasses.link.lastFailure?.let { Note("최근 연결 문제: $it") }
                if (linked) UiDetails("통신 및 기기 응답",
                    "BLE·SPP 연결 · " + s.deviceSettings.readback.label + "\n표시 세션: " + s.glasses.displayDescription)
                if (managing) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    ConnectionReleaseControls(model)
                }
            }
        }
        item {
            ToolDestinationGroup("안경 사용 및 설정", listOf(
                ToolDestination("안경 설정", "밝기 · 배터리 · 화면 위치 · 제스처 · 언어", Icons.Outlined.Settings, capabilities = "밝기 · 화면 · 제스처 · 언어") { open("device-settings") },
                ToolDestination("휴대폰 알림", "앱별 전달 · 본문 표시", Icons.Outlined.NotificationsNone, capabilities = "앱별 전달 · 본문") { open("phone-notifications") },
                ToolDestination("홈 화면 및 위젯", "레이아웃 · 콘텐츠", Icons.Outlined.Dashboard, capabilities = "레이아웃 · 콘텐츠") { open("content") },
                ToolDestination("화면 및 오디오", "현재 표시 · 수신 상태 · 중지", Icons.Outlined.Visibility, symbol = OpticalCommand.DISPLAY) { open("display-controls") },
            ))
        }
        item {
            ToolDestinationGroup("컴퓨터 및 외부 기기", listOf(
                ToolDestination("컴퓨터 연결", "PC 실행기 · Codex", Icons.Outlined.Computer,
                    status = if (!s.available) "서비스 준비 중" else if (s.computerConnected) "연결됨" else "연결되지 않음",
                    capabilities = "PC 실행기 · 연결 설정") { open("computer") },
            ))
        }
        item {
            ToolDestinationGroup("고급 및 문제 해결", buildList {
                // Recovery is already exposed above when disconnected or failed.
                if (linked && s.glasses.link.lastFailure == null)
                    add(ToolDestination("연결 문제 해결", "테스트 알림 · 연결 로그", Icons.Outlined.Tune, capabilities = "테스트 알림 · 연결 로그") { open("diagnostics") })
                add(ToolDestination("한글 표시 검사", "내장 폰트 · 글리프 확인", Icons.Outlined.Visibility) { open("korean-glyphs") })
            })
        }
        if (!managing) item { ContentCard {
            Text("다른 앱과 연결 전환", style = MaterialTheme.typography.titleMedium)
            ConnectionReleaseControls(model)
        } }
    }
}
