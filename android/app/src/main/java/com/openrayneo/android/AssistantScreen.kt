// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import org.json.JSONArray
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun AssistantScreen(model: AppModel, actions: UiActions, keyboardVisible: Boolean = false,
    homeQuestionRequested: Boolean = false, onHomeQuestionOpened: () -> Unit = {},
    homeSubmitDraft: String? = null,
    openMemory: (MemoryAttachmentTrace.Source) -> Unit, configure: (String) -> Unit) {
    var mobile by rememberSaveable { mutableStateOf(true) }
    var executeTask by remember(model.aiLegacy) { mutableStateOf(false) }
    var directQuestionOnly by remember(model.aiLegacy) { mutableStateOf(false) }
    var memoryQuestion by remember { mutableStateOf(false) }
    var rewriteSource by remember { mutableStateOf<Pair<String, AiModelSelection.Profile>?>(null) }
    var autoMemory by remember { mutableStateOf(false) }
    var continuityDialog by remember { mutableStateOf(false) }
    var correctionCandidate by remember { mutableStateOf<String?>(null) }
    var scopedRuleCandidate by remember { mutableStateOf<String?>(null) }
    var correctionConsent by remember { mutableStateOf(false) }
    var correctionRevision by remember { mutableIntStateOf(0) }
    val correctionContext = LocalContext.current.applicationContext
    val correctionStore = remember(correctionContext) { OrdinaryContextStore(correctionContext) }
    var showPhoneSession by rememberSaveable { mutableStateOf(false) }
    var confirmNewChat by remember { mutableStateOf(false) }
    var showDiagnostics by rememberSaveable { mutableStateOf(false) }
    var showContextOptions by rememberSaveable { mutableStateOf(false) }
    var showModeMenu by remember { mutableStateOf(false) }
    var showWorkspaceMenu by remember { mutableStateOf(false) }
    var workQueueExpanded by rememberSaveable { mutableStateOf(false) }
    var receiptHistoryExpanded by rememberSaveable { mutableStateOf(false) }
    var receiptAttentionExpanded by rememberSaveable { mutableStateOf(false) }
    val suggestMemory = model.config.optBoolean("memorySuggestOnSend")
    val s = model.state
    // These are the visible prerequisites only. BridgeService remains authoritative
    // for transient native/audio ownership and request acceptance.
    val hudBlock = when {
        !s.available -> "휴대폰 서비스 연결 필요"
        s.glasses.link.phase != LinkPhase.FULL || s.glasses.disconnecting -> "안경 완전 연결 필요"
        s.glasses.intent == DisplayIntent.NativeNavigation -> "순정 내비 종료 필요"
        s.conversation.running -> "현재 기록 종료 필요"
        s.translationActive -> "번역 종료 필요"
        else -> null
    }
    val pcConfigured = listOf("codexUrl", "codexToken").all { model.config.optString(it).isNotBlank() }
    val pcAccessible = model.aiLegacy || model.aiConfigured || pcConfigured || s.computerConnected || s.computerRunning || s.approvals.isNotEmpty() ||
        model.computerHistory.isNotEmpty() || s.computerQuestion.isNotBlank() || model.computerDraft.isNotBlank()
    LaunchedEffect(pcAccessible) { if (!pcAccessible) mobile = true }
    // Explicit home draft handoff selects the mobile conversation, never the PC
    // executor. All existing mode, provider, memory and send guards remain.
    LaunchedEffect(homeQuestionRequested) {
        if (homeQuestionRequested) {
            mobile = true
            if (homeSubmitDraft != null) {
                // Home sends a normal EDITH question, never a previously
                // selected PC executor or legacy explicit durable-task mode.
                executeTask = false
                directQuestionOnly = false
            }
        }
    }
    val source = if (mobile) AnswerSource.MOBILE_AGENT else AnswerSource.COMPUTER_CODEX
    val running = if (mobile) s.phoneRunning else s.computerRunning
    val question = if (mobile) s.phoneQuestion else s.computerQuestion
    val answer = if (mobile) model.currentPhoneAnswer() else s.computerAnswer
    val status = if (mobile) model.currentPhoneStatus() else s.computerStatus
    // Keep local form drafts across LazyColumn recycling, not across changed turns.
    var dialogueFormValues by remember(mobile, question, answer) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var dialogueDismissed by remember(mobile, question, answer) { mutableStateOf(false) }
    // The existing consented context is the shared dialogue, not a second store.
    // The phone session still holds full answers, local commands and work results.
    val sharedAvailable = mobile && s.chatContinuity.enabled && s.chatContinuity.turns.isNotEmpty()
    val sharedView = sharedAvailable && !showPhoneSession
    val sharedTurns = if (sharedView) s.chatContinuity.turns else emptyList()
    val currentInShared = sharedTurns.any { it === s.phoneSharedTurn }
    val history = if (!mobile) model.computerHistory else if (sharedView) emptyList() else model.phoneHistory
    val configured =
        if (mobile)
            model.aiConfigured
        else model.aiLegacy && listOf("codexUrl", "codexToken").all { model.config.optString(it).isNotBlank() }
    val draft = if (mobile) model.phoneDraft else model.computerDraft
    val interactive = s.assistantQuestion.takeIf { mobile }
    val assistantBusy = running || interactive != null
    // A legacy durable task remains a separate execution; only a model question
    // contends for the shared interactive slot. Preserve the draft in either case.
    val interactiveBlocked = interactive != null && (!model.aiLegacy || !executeTask)
    val phoneQuestionOnly = mobile && (if (model.aiLegacy) !executeTask else directQuestionOnly)
    val toolCaptureBlocked = !phoneQuestionOnly && s.assistantToolBlock.isNotBlank()
    val localReadKind = if (mobile) NativeStatusQuestion.parseExplicit(draft) else null
    val localSelfStatus = localReadKind == NativeStatusQuestion.Kind.SELF_STATUS
    val localReport = localReadKind == NativeStatusQuestion.Kind.DEVELOPMENT_REPORT
    val localPhoneStatus = localReadKind == NativeStatusQuestion.Kind.PHONE_STATUS
    // These explicit reads are already handled locally by BridgeService before
    // provider dispatch. A disconnected AI model must not hide existing work.
    val localWorkStatus = localReadKind == NativeStatusQuestion.Kind.WORK ||
        localReadKind == NativeStatusQuestion.Kind.WORK_RESULT ||
        localReadKind == NativeStatusQuestion.Kind.PC_WORK
    val localBriefing = mobile && LocalScheduleRead.briefing(draft)
    val localDecision = mobile && NativeStatusQuestion.decisionBrief(draft)
    val localWorkRead = localBriefing || localDecision || localWorkStatus
    val localPhoneRead = localReadKind == NativeStatusQuestion.Kind.PHONE_BATTERY ||
        localReadKind == NativeStatusQuestion.Kind.SHARED_ANSWER || localSelfStatus || localReport ||
        localPhoneStatus || localWorkRead
    val localReplay = localReadKind == NativeStatusQuestion.Kind.SHARED_ANSWER
    val providerInputReady = s.available && configured && (if (mobile) model.aiReady else s.computerConnected) && !running && !interactiveBlocked && !toolCaptureBlocked
    // Local reads don't require a configured model, but preserve the existing service and
    // interactive/capture guards. Model readiness stays independent of local availability.
    val localInputReady = localPhoneRead && s.available && !running && !interactiveBlocked && !toolCaptureBlocked &&
        (!localWorkRead || interactive == null)
    val inputReady = if (localWorkRead) localInputReady else providerInputReady || localInputReady
    val stopCurrent: () -> Unit = {
        model.attempt {
            val target = interactive?.takeIf { !running || !it.fromVoice }
            if (mobile && running && LocalScheduleRead.briefing(question)) model.service().cancelAnswer(source)
            else if (target != null) model.service().cancelInteractiveQuestion(target.id)
            else model.service().cancelAnswer(source)
        }
    }
    val pendingHere = if (mobile) s.agentReviews.size else s.approvals.size
    val pendingTotal = s.aiApprovalCount
    val activeTools = s.aiActiveToolCount
    val unresolvedTools = s.aiAttentionCount
    val hasWorkQueue = pendingTotal > 0 || s.agentReceipts.isNotEmpty()
    val showWorkQueue = hasWorkQueue && (workQueueExpanded || pendingTotal > 0 || activeTools > 0)
    // Enlarged text or a short screen must have a scrollable header and composer.
    val constrained = androidx.compose.ui.platform.LocalDensity.current.fontScale > OpticalMetrics.expandedFontScale ||
        androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp < 500
    // Keep the same composer location during normal connection/request changes.
    // Small/large-font viewports scroll instead of reserving a fixed tall composer.
    val scrollWorkspace = constrained
    // In an empty, unconfigured workspace at large text sizes, keep the
    // editable draft next to the connection action, before secondary guidance.
    // Existing conversations and approvals retain their original reading order.
    val compactSetup = scrollWorkspace && !configured && (mobile || model.aiLegacy) &&
        !running && question.isBlank() && history.isEmpty() && sharedTurns.isEmpty() && !hasWorkQueue
    val navigationPending = mobile && s.phoneNavigationPending
    val statusDetail = when {
        navigationPending -> if (s.phoneNavigationCandidateToken.isNotBlank()) "목적지 확인 대기" else "길 안내 실행 중"
        interactive?.fromVoice == true && !running -> "EDITH · 안경 음성 질문 응답 중"
        mobile && configured && question.isBlank() && !running -> model.aiStatus
        else -> status
    }
    val destinationLabel = if (!mobile) "컴퓨터 Codex" else if (model.aiLegacy) "로컬 Agent" else AiModelSelection.label(model.config)
    // Selected AI owns new delegation requests. The PC tab configures the
    // worker and exposes its actual results without opening a second composer.
    val showSourceSelector = pcAccessible || !mobile
    val rewriteVisible = mobile && !model.aiLegacy && !executeTask
    val rewriteReady = rewriteVisible && s.available && model.aiReady && !assistantBusy &&
        !s.migration.busy && draft.isNotBlank() && draft.length <= 2000 && rewriteSource == null
    val openRewrite: () -> Unit = {
        if (rewriteReady && model.phoneDraft == draft)
            AiModelSelection.direct(model.config)?.let { rewriteSource = draft to it }
    }
    rewriteSource?.let { (original, profile) ->
        DraftRewriteDialog(original, profile, submit = { mode, completion ->
            model.service().rewriteDraft(original, profile, mode, completion)
        }, onCopied = { model.notice = "편집 결과가 복사됨 · 원문 유지" },
            replaceSelection = { edited ->
                check(mobile && !executeTask && model.phoneDraft == original)
                model.phoneDraft = edited
                model.notice = "편집 결과를 초안에 적용했습니다 · 전송하지 않음"
            },
            replacementLabel = "초안에 적용",
            shortcutHint = "연결 키보드: 입력창에서 Ctrl+Shift+R",
            dismiss = { rewriteSource = null })
    }
    // Search locally after a pause in typing; cancellation prevents stale recommendations.
    var suggestionCount by remember { mutableIntStateOf(0) }
    LaunchedEffect(draft, mobile, executeTask, suggestMemory, running, s.available, s.migration.busy,
        model.config.optString("memorySuggestionDays"), model.config.optString("memorySuggestionLimit")) {
        suggestionCount = 0
        if (mobile && !executeTask && suggestMemory && !running && s.available && !s.migration.busy && draft.trim().length >= 4 && draft.length <= 2000) {
            delay(800)
            suggestionCount = suspendCancellableCoroutine<Int> { continuation ->
                try {
                    model.service().suggestQuestionMemory(draft) { result ->
                        if (continuation.isActive) continuation.resume(result.getOrNull()?.hits?.size ?: 0)
                    }
                } catch (_: Exception) { if (continuation.isActive) continuation.resume(0) }
            }
        }
    }
    val phoneList = rememberLazyListState()
    val computerList = rememberLazyListState()
    val list = if (mobile) phoneList else computerList
    var followLatest by remember(source) { mutableStateOf(true) }
    // Use the same exact readiness gate and send handler as the composer.
    // Consume before submitting; never retry later when readiness changes.
    LaunchedEffect(homeQuestionRequested, mobile, executeTask, directQuestionOnly) {
        if (homeQuestionRequested && mobile &&
            (homeSubmitDraft == null || (!executeTask && !directQuestionOnly))) {
            val requested = homeSubmitDraft
            onHomeQuestionOpened()
            if (requested != null) {
                if (model.phoneDraft == requested && requested.isNotBlank() && inputReady && !running && !interactiveBlocked) {
                    followLatest = true
                    model.send(AnswerSource.MOBILE_AGENT, executeTask = false, questionOnly = phoneQuestionOnly)
                } else {
                    model.notice = "전송하지 않았습니다. 질문 초안을 유지했습니다."
                }
            }
        }
    }
    val scrollScope = rememberCoroutineScope()
    LaunchedEffect(list, source) {
        snapshotFlow { list.isScrollInProgress to list.canScrollForward }
            .distinctUntilChanged()
            .collect { (scrolling, forward) -> if (scrolling) followLatest = !forward }
    }
    // Both executors share one work queue ahead of the conversation. Its anchor
    // has a fixed index (after the optional scrollable header), not a guessed
    // offset from the changing number of conversation and approval items.
    val workQueueIndex = if (scrollWorkspace) 1 else 0
    LaunchedEffect(model.aiWorkOpenRequested, source, hasWorkQueue, scrollWorkspace) {
        if (model.aiWorkOpenRequested) {
            if (hasWorkQueue) {
                workQueueExpanded = true
                // An explicit Home work entry should expose unresolved items, not only their count.
                if (unresolvedTools > 0) receiptAttentionExpanded = true
                withFrameNanos {}
                if (list.layoutInfo.totalItemsCount > workQueueIndex) {
                    list.scrollToItem(workQueueIndex)
                    followLatest = false
                }
            }
            model.aiWorkOpenRequested = false
        }
    }
    LaunchedEffect(source, s.approvals.map { it.id }, s.agentReviews.map { it.id }, scrollWorkspace, keyboardVisible) {
        if (!model.aiWorkOpenRequested && pendingTotal > 0 && !keyboardVisible && followLatest) {
            withFrameNanos {}
            if (list.layoutInfo.totalItemsCount > workQueueIndex) list.scrollToItem(workQueueIndex)
        }
    }
    LaunchedEffect(source, answer, question, sharedTurns, pendingTotal, scrollWorkspace, keyboardVisible) {
        if (!model.aiWorkOpenRequested && pendingTotal == 0 && !keyboardVisible && followLatest && (question.isNotBlank() || history.isNotEmpty() || sharedTurns.isNotEmpty())) {
            withFrameNanos {}
            val count = list.layoutInfo.totalItemsCount
            if (count > 0) list.scrollToItem(count - 1)
        }
    }
    // Keep these modals outside the keyboard-dependent composer branch so IME
    // visibility cannot dispose the editor and lose an uncommitted correction.
    correctionCandidate?.let { candidate ->
        PreferenceCorrectionDialog(candidate, onDismiss = { correctionCandidate = null }) { saved ->
            correctionCandidate = null
            correctionRevision++
            model.notice = "교정 기준 저장됨 · 자동 첨부는 별도 동의"
            correctionConsent = saved.shareWithAgent && saved.preferences.isNotBlank()
        }
    }
    scopedRuleCandidate?.let { candidate ->
        ScopedRuleDialog(candidate, onDismiss = { scopedRuleCandidate = null }) {
            scopedRuleCandidate = null
            correctionRevision++
            model.notice = "업무별 기준 변경됨 · 자동 첨부는 별도 동의"
            correctionConsent = true
        }
    }
    if (correctionConsent) OrdinaryContextDialog(correctionStore) {
        correctionConsent = false
        correctionRevision++
    }
    if (memoryQuestion) MemoryQuestionDialog(model, model.phoneDraft, autoMemory) { memoryQuestion = false; autoMemory = false }
    if (continuityDialog) OpticalDecisionDialog(
        onDismissRequest = { continuityDialog = false },
        title = { Text("휴대폰·안경 대화 이어가기") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Note("켜면 이후 성공한 일반 AI 질문과 답변을 최대 30턴까지 휴대폰에 암호화 저장합니다. 앱 재시작 후에도 두 기기가 공유하며, 질문마다 최근 3턴과 관련 과거 1턴(없으면 직전 1턴)을 설정된 AI로 전송할 수 있습니다.")
                Note("자동 기억을 참조한 답변과 그 후속 대화는 동의·원본·수신처가 유효한 동안에만 이번 앱 실행 중 이어갑니다. 디스크에 보존하거나 일반 알림으로 재표시하지 않습니다. 업무 실행·주변 녹음·별도 수동 기억 첨부 질문은 공유 맥락에서 제외합니다. 기존 저장 맥락에 민감한 내용이 있었다면 직접 초기화하세요.")
                Note("기억을 참고한 대화는 업무 도구로 이어서 실행하지 않습니다. 별도 실행은 휴대폰 또는 안경에서 '기억 없이 작업 내용'으로 요청하세요. 해당 요청에는 이전 대화와 자동 기억을 보내지 않습니다.")
                Note("안경 호출과 화자 구분은 본인 인증이 아닙니다. 민감한 질문은 공유하지 마세요. 새 대화 또는 공유 해제 시 이 저장 맥락을 초기화합니다. 기존 녹음 기록에는 영향이 없습니다.")
                if (s.chatContinuity.enabled) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text("한국어 전용 호출 기록", style = MaterialTheme.typography.titleSmall)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = s.chatContinuity.wakeArchiveEnabled,
                            enabled = s.available && !s.chatContinuityBusy,
                            onCheckedChange = { enabled -> model.attempt { model.service().configureWakeArchive(enabled) } })
                        Text(if (s.chatContinuity.wakeArchiveEnabled) "보존 켜짐 · ${s.chatContinuity.wakeTurns.size}턴" else "별도 보존 동의")
                    }
                    Note("전용 호출의 성공한 질문·답변만 별도로 최대 30턴 암호화 저장합니다. 다음 AI 질문에 자동 첨부하지 않습니다. 끄면 이 보존본을 삭제하며, 새 대화나 공유 해제 시에도 초기화됩니다. 안경 호출은 본인 인증이 아닙니다.")
                    Note("기존 진단 파일에서 AI 원문 포함을 선택하면 내보낼 수 있습니다.")
                }
                if (s.chatContinuityError.isNotBlank()) Text(s.chatContinuityError, color = MaterialTheme.colorScheme.error)
                }
                }
                if (s.chatContinuity.wakeTurns.isNotEmpty()) {
                    item { Text("전용 호출 보존본 · ${s.chatContinuity.wakeTurns.size}턴", style = MaterialTheme.typography.titleSmall) }
                    s.chatContinuity.wakeTurns.asReversed().forEach { turn ->
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(turn.question, style = MaterialTheme.typography.bodyMedium)
                                Text(turn.answer, style = MaterialTheme.typography.bodySmall)
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            }
                        }
                    }
                }
                if (s.chatContinuity.turns.isNotEmpty()) {
                    item { Text("저장된 맥락 ${s.chatContinuity.turns.size}턴", style = MaterialTheme.typography.titleSmall) }
                    s.chatContinuity.turns.asReversed().forEach { turn ->
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(if (turn.source == "phone") "휴대폰" else "안경", style = MaterialTheme.typography.labelMedium)
                                Text(turn.question, style = MaterialTheme.typography.bodyMedium)
                                Text(turn.answer, style = MaterialTheme.typography.bodySmall)
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            OpticalDialogConfirm(enabled = s.available && !s.chatContinuityBusy,
                destructive = s.chatContinuity.enabled, onClick = {
                model.attempt { model.service().configureChatContinuity(!s.chatContinuity.enabled); continuityDialog = false }
            }) { Text(if (s.chatContinuity.enabled) "공유 끄고 저장 맥락 초기화" else "동의하고 이어가기 켜기") }
        },
        dismissButton = { OpticalDialogDismiss(onClick = { continuityDialog = false }) { Text("닫기") } }
    )
    if (confirmNewChat) OpticalDecisionDialog(
        onDismissRequest = { confirmNewChat = false },
        title = { Text("새 대화 시작") },
        text = { Text("저장된 일반 대화 맥락과 한국어 전용 호출 보존본을 초기화합니다. 녹음 기록과 별도 개인화 정보는 유지됩니다.") },
        confirmButton = { OpticalDialogConfirm(destructive = true, onClick = { model.newConversation(AnswerSource.MOBILE_AGENT); confirmNewChat = false }) { Text("새 대화 시작") } },
        dismissButton = { OpticalDialogDismiss(onClick = { confirmNewChat = false }) { Text("취소") } }
    )
    // Chat is the primary workspace. Secondary routes remain explicit actions
    // without competing with the conversation or duplicating the top-level title.
    val openWorkQueue: () -> Unit = {
        workQueueExpanded = true
        if (unresolvedTools > 0) receiptAttentionExpanded = true
        scrollScope.launch {
            withFrameNanos {}
            if (list.layoutInfo.totalItemsCount > workQueueIndex) {
                list.scrollToItem(workQueueIndex)
                followLatest = false
            }
        }
    }
    val assistantHeader: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(if (mobile) destinationLabel else "PC 실행기",
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    if (!keyboardVisible) Text(when {
                        !s.available -> "서비스 연결 대기"
                        navigationPending -> if (s.phoneNavigationCandidateToken.isNotBlank()) "목적지 확인 필요" else "길 안내 실행 중"
                        assistantBusy -> "응답 처리 중"
                        !mobile && !model.aiLegacy -> if (s.computerConnected) "PC 연결됨" else "PC 미연결"
                        !configured -> "연결 설정 필요"
                        providerInputReady -> "입력 가능 · 응답 별도 확인"
                        else -> "연결 또는 도구 상태 확인 필요"
                    }, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (assistantBusy) IconButton(onClick = stopCurrent, modifier = Modifier.size(OpticalMetrics.touchTarget)) {
                    Icon(Icons.Outlined.Stop, "현재 AI 요청 취소")
                }
                if (!keyboardVisible) IconButton(
                    onClick = { if (mobile && (s.chatContinuity.turns.isNotEmpty() || s.chatContinuity.wakeTurns.isNotEmpty())) confirmNewChat = true else model.newConversation(source) },
                    enabled = s.available && !assistantBusy && (mobile || configured),
                    modifier = Modifier.size(OpticalMetrics.touchTarget),
                ) { Icon(Icons.Outlined.AddComment, "새 대화") }
                Box {
                    IconButton(onClick = { showWorkspaceMenu = true }, modifier = Modifier.size(OpticalMetrics.touchTarget)) {
                        Icon(Icons.Outlined.MoreVert, "대화 메뉴")
                    }
                    DropdownMenu(expanded = showWorkspaceMenu, onDismissRequest = { showWorkspaceMenu = false }) {
                        DropdownMenuItem(text = { Text(if (mobile) "AI 연결 및 모델 설정" else "PC 연결 설정") },
                            onClick = { showWorkspaceMenu = false; configure(if (mobile) "model" else "computer") })
                        if (showSourceSelector) DropdownMenuItem(
                            text = { Text(if (mobile) "PC 실행기 열기" else "EDITH 대화로 돌아가기") },
                            onClick = { mobile = !mobile; showWorkspaceMenu = false })
                        if (hasWorkQueue) DropdownMenuItem(
                            text = { Text(when {
                                pendingTotal > 0 -> "승인 대기 ${pendingTotal}건"
                                activeTools > 0 -> "실행 중인 작업 ${activeTools}건"
                                unresolvedTools > 0 -> "재확인할 작업 ${unresolvedTools}건"
                                else -> "작업 기록"
                            }) }, onClick = { showWorkspaceMenu = false; openWorkQueue() })
                        if (showWorkQueue && pendingTotal == 0 && activeTools == 0) DropdownMenuItem(
                            text = { Text("작업 기록 접기") }, onClick = { showWorkspaceMenu = false; workQueueExpanded = false })
                        if (AppUpdate.supported && mobile) DropdownMenuItem(
                            text = { Text("외부 AI 답변 표시") },
                            onClick = { showWorkspaceMenu = false; configure("external-hud") })
                        if (configured) DropdownMenuItem(
                            text = { Text(if (showDiagnostics) "AI 진단·무음 조작 닫기" else "AI 진단·무음 조작") },
                            onClick = {
                                showWorkspaceMenu = false
                                showDiagnostics = !showDiagnostics
                                if (showDiagnostics) scrollScope.launch { list.scrollToItem(0); followLatest = false }
                            })
                    }
                }
            }
            // Approval requests must not be hidden in a menu. Historical and
            // unresolved receipts can be reached on demand from the menu.
            if (!keyboardVisible && (pendingTotal > 0 || activeTools > 0)) TextButton(onClick = openWorkQueue) {
                Text(if (pendingTotal > 0) "승인 필요 ${pendingTotal}건" else "실행 중 ${activeTools}건",
                    style = MaterialTheme.typography.labelMedium)
            }
        }
    }
    val composerInteraction = remember { MutableInteractionSource() }
    val composerFocused by composerInteraction.collectIsFocusedAsState()
    val commandFieldShape = CutCornerShape(topStart = 8.dp, topEnd = 4.dp, bottomEnd = 8.dp, bottomStart = 4.dp)
    val commandActionShape = CutCornerShape(8.dp)
    val assistantComposer: @Composable () -> Unit = {
        // A fixed composer is a single dock, not a floating card nested above
        // navigation. The input itself keeps its explicit focus/control edge.
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = if (scrollWorkspace) OpticalFrameShape else androidx.compose.ui.graphics.RectangleShape) {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(0.dp),
            ) {
            if (!scrollWorkspace) {
                // Real text focus, not AI progress. The rail occupies the existing
                // divider height so opening the keyboard never shifts the dock.
                Box(Modifier.fillMaxWidth().height(1.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant)) {
                    if (composerFocused) Box(Modifier.align(Alignment.CenterStart)
                        .padding(start = 16.dp).width(36.dp).fillMaxHeight()
                        .background(MaterialTheme.colorScheme.primary))
                }
            }
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                val modeControl: @Composable () -> Unit = {
                    if (mobile) Box {
                        TextButton(onClick = { showModeMenu = true }, enabled = !running) {
                            Text(if (model.aiLegacy) {
                                if (executeTask) "업무 실행 ▾" else "일반 대화 ▾"
                            } else if (directQuestionOnly) "질문만 ▾" else "도구 ▾")
                        }
                        DropdownMenu(expanded = showModeMenu, onDismissRequest = { showModeMenu = false }) {
                            if (model.aiLegacy) {
                                DropdownMenuItem(text = { Text("일반 대화 · 도구 사용 안 함") },
                                    onClick = { executeTask = false; showModeMenu = false }, enabled = !running)
                                DropdownMenuItem(text = { Text("업무 실행 · 쓰기 작업 승인 필요") },
                                    onClick = { executeTask = true; showModeMenu = false }, enabled = !running)
                            } else {
                                DropdownMenuItem(text = { Text("도구 사용 가능 · 쓰기 작업 승인 필요") },
                                    onClick = { directQuestionOnly = false; showModeMenu = false }, enabled = !running)
                                DropdownMenuItem(text = { Text("질문 전용 · 앱 도구 사용 안 함") },
                                    onClick = { directQuestionOnly = true; showModeMenu = false }, enabled = !running)
                            }
                        }
                    }
                }
                val inputStatus: @Composable (Modifier) -> Unit = { field ->
                    if (localInputReady) Text("휴대폰 직접 조회 · AI 사용 없음", modifier = field,
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else if (!inputReady && !running) Text(when {
                        !s.available -> "서비스 준비 중 · 초안 유지"
                        !mobile && !model.aiLegacy -> "EDITH 대화에서 PC 위임 요청"
                        !configured -> "초안 유지 · 전송 불가"
                        interactiveBlocked -> "EDITH가 다른 질문에 응답 중 · 초안 유지"
                        toolCaptureBlocked -> s.assistantToolBlock + if (mobile) " · 또는 질문 전용 선택" else ""
                        mobile && !model.aiReady -> "AI 연결 확인 필요 · 초안 유지"
                        !mobile && !s.computerConnected -> "PC 재연결 필요 · 초안 유지"
                        else -> "전송 불가 · 초안 유지"
                    }, modifier = field, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.tertiary)
                }
                if (keyboardVisible) modeControl()
                if (localInputReady || (!inputReady && !running)) inputStatus(Modifier.fillMaxWidth())
                Row(
                    verticalAlignment = if (constrained && keyboardVisible) Alignment.CenterVertically else Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextField(
                        draft,
                        { if (mobile) model.phoneDraft = it else model.computerDraft = it },
                        Modifier.weight(1f).onPreviewKeyEvent { event ->
                            // Foreground composer only: a HID key can open review, never send.
                            val key = event.nativeKeyEvent
                            val chord = key.keyCode == android.view.KeyEvent.KEYCODE_R &&
                                key.isCtrlPressed && key.isShiftPressed && !key.isAltPressed && !key.isMetaPressed
                            if (!rewriteVisible || !chord) false else {
                                if (key.action == android.view.KeyEvent.ACTION_DOWN && key.repeatCount == 0)
                                    openRewrite()
                                true
                            }
                        }.border(
                            width = if (composerFocused) OpticalMetrics.focusStroke else OpticalMetrics.idleStroke,
                            color = if (composerFocused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                            shape = commandFieldShape,
                        ),
                        interactionSource = composerInteraction,
                        placeholder = {
                            Text(when {
                                !mobile -> if (constrained) "PC 작업 입력…" else "컴퓨터에 맡길 작업…"
                                executeTask -> if (constrained) "업무 입력…" else "실행할 업무를 입력하세요…"
                                else -> if (constrained) "질문 입력…" else "AI에게 질문하세요…"
                            })
                        },
                        maxLines = if (constrained && keyboardVisible) 2 else if (keyboardVisible) 3 else 5,
                        shape = commandFieldShape,
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                        ),
                    )
                    if (keyboardVisible && rewriteVisible)
                        FilledTonalIconButton(
                            onClick = openRewrite,
                            enabled = rewriteReady,
                            modifier = Modifier.size(OpticalMetrics.touchTarget),
                        ) { Icon(Icons.Outlined.Edit, "문장 다듬기") }
                    if (running || interactiveBlocked)
                        FilledIconButton(
                            onClick = stopCurrent,
                            Modifier.size(OpticalMetrics.touchTarget),
                            shape = commandActionShape,
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            ),
                        ) {
                            Icon(Icons.Outlined.Stop, "현재 작업 중지")
                        }
                    else
                        FilledIconButton(
                            onClick = {
                                followLatest = true
                                model.send(source, executeTask = mobile && executeTask, questionOnly = phoneQuestionOnly)
                                // A rejected request leaves the original draft and execution choice intact.
                                if (mobile && model.phoneDraft.isBlank()) executeTask = false
                            },
                            enabled = inputReady && draft.isNotBlank(),
                            modifier = Modifier.size(OpticalMetrics.touchTarget),
                            shape = commandActionShape,
                        ) {
                            Icon(
                                Icons.AutoMirrored.Outlined.Send,
                                if (localReplay) "최근 공유 답변 불러오기" else if (localReport) "개발 리포트 미리보기" else if (localSelfStatus) "EDITH 시스템 상태 직접 조회" else if (localBriefing) "오늘 브리핑 직접 조회" else if (localDecision) "승인 대기 직접 조회" else if (localWorkStatus) "작업 상태 직접 조회" else if (localPhoneStatus) "휴대폰 상태 직접 조회" else if (localPhoneRead) "휴대폰 배터리 직접 조회" else "$destinationLabel(으)로 보내기",
                            )
                        }
                }
                if (!keyboardVisible) FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(0.dp),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    modeControl()
                    if (mobile && !model.aiLegacy && directQuestionOnly && !localPhoneRead) {
                        TextButton(onClick = {
                            val original = model.phoneDraft
                            val requested = EdithConversationChoices.request(original)
                            if (requested != null) {
                                followLatest = true
                                model.phoneDraft = requested
                                model.send(AnswerSource.MOBILE_AGENT, questionOnly = true)
                                if (model.phoneDraft == requested) model.phoneDraft = original
                            }
                        }, enabled = providerInputReady && EdithConversationChoices.request(draft) != null,
                            contentPadding = PaddingValues(horizontal = 4.dp)) {
                            Text("대화형 답변 요청", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (mobile && !executeTask) {
                        IconButton(onClick = { autoMemory = suggestMemory && draft.isNotBlank(); memoryQuestion = true },
                            enabled = !localSelfStatus && !localReport && !localPhoneStatus && !localWorkRead && !assistantBusy && !s.migration.busy && draft.length <= 2000,
                            modifier = Modifier.size(OpticalMetrics.touchTarget)) {
                            Icon(Icons.Outlined.AttachFile, if (suggestionCount > 0) "관련 기억 ${suggestionCount}개 첨부" else "기억 첨부")
                        }
                        IconButton(onClick = { showContextOptions = !showContextOptions },
                            modifier = Modifier.size(OpticalMetrics.touchTarget)) {
                            Icon(Icons.Outlined.Tune, if (showContextOptions) "맥락 옵션 접기" else "대화 맥락 및 개인화")
                        }
                    }
                    if (rewriteVisible) {
                        IconButton(onClick = openRewrite, enabled = rewriteReady,
                            modifier = Modifier.size(OpticalMetrics.touchTarget)) {
                            Icon(Icons.Outlined.Edit, "문장 다듬기")
                        }
                    }
                    IconButton(
                        onClick = { actions.voice(source) },
                        enabled = mobile || model.aiLegacy,
                        modifier = Modifier.size(OpticalMetrics.touchTarget),
                    ) { Icon(Icons.Outlined.MicNone, "음성 입력") }
                }
                if (mobile && !executeTask && showContextOptions && !keyboardVisible) {
                    TextButton(onClick = { continuityDialog = true }, enabled = s.available) {
                        Text(if (s.chatContinuity.enabled) "대화 이어가기 켜짐 · ${s.chatContinuity.turns.size}턴" else "대화 이어가기 꺼짐 · 설정")
                    }
                    key(correctionRevision) { OrdinaryContextButton() }
                    TextButton(onClick = { correctionCandidate = model.phoneDraft },
                        enabled = !assistantBusy && !s.migration.busy) { Text("교정 기준 편집") }
                    TextButton(onClick = { scopedRuleCandidate = model.phoneDraft },
                        enabled = !assistantBusy && !s.migration.busy) { Text("업무별 기준") }
                }
                if (executeTask || localPhoneRead) Text(
                    if (localReplay) "공유 대화 저장본 조회 · AI 재호출 없음" else if (localReport) "개발 리포트 · 원문 및 저장은 휴대폰에서 확인" else if (localSelfStatus) "EDITH 시스템 상태 조회 · AI 호출 및 기억 전송 없음" else if (localWorkRead) "직접 조회 · AI 호출 및 기억 전송 없음" else if (localPhoneRead) "휴대폰 상태 조회 · 외부 전송 없음" else if (mobile && executeTask) "업무 실행 · 쓰기 작업 승인 필요" else if (mobile && !model.aiLegacy) "$destinationLabel · " + if (directQuestionOnly) "도구 없는 대화" else "필요 시 앱 도구 사용" else if (mobile) "$destinationLabel · 도구 없는 대화" else if (model.aiLegacy) "컴퓨터 Codex로 보내기" else "EDITH 대화에서 PC 위임",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (mobile && s.chatContinuityError.isNotBlank() && !keyboardVisible) Note(s.chatContinuityError)
            }
        }
        }
    }
    Column(Modifier.fillMaxSize().imePadding()) {
        if (!scrollWorkspace) assistantHeader()
        LazyColumn(
            state = list,
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (scrollWorkspace) item(key = "assistant-header") {
                assistantHeader()
                if (configured && statusDetail.isNotBlank() && !keyboardVisible) Note(statusDetail)
            }
            if (showWorkQueue) {
                item(key = "assistant-work-queue") {
                    OpticalPanel {
                        Text("AI 작업", style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.semantics { heading() })
                        if (pendingTotal > 0) OpticalStateLine(
                            "확인 대기: AI ${s.agentReviews.size}건 · PC ${s.approvals.size}건", OpticalStatusTone.ACTION)
                        if (activeTools > 0) OpticalStateLine("도구 실행 ${activeTools}건", OpticalStatusTone.ACTIVE)
                        if (unresolvedTools > 0) OpticalStateLine("대기·재확인 ${unresolvedTools}건", OpticalStatusTone.WAITING)
                        Note("승인·취소는 선택한 요청에만 적용됩니다.")
                    }
                }
                s.agentReviews.forEach { review ->
                    item(key = "agent-review:${review.id}") { AgentWriteReviewCard(model, review) }
                }
                s.approvals.forEach { request ->
                    item(key = "approval:${request.id}") { ApprovalCard(model, request) }
                }
                if (s.agentReceipts.isNotEmpty()) agentReceiptItems(model, s.agentReceipts,
                    receiptHistoryExpanded, { receiptHistoryExpanded = !receiptHistoryExpanded },
                    receiptAttentionExpanded, { receiptAttentionExpanded = !receiptAttentionExpanded }, configure)
            }
            if (mobile && s.nativeStartTestStatus.isNotBlank() &&
                !s.nativeStartTestStatus.startsWith("순정 시작·종료 시험 미실행") &&
                (s.nativeStartTestPending || s.agentReceipts.any { it.name == "native_navigation_start" }))
                item(key = "current-native-navigation") {
                    OpticalPanel {
                        Text("현재 길 안내 상태", style = MaterialTheme.typography.titleMedium)
                        Note(s.nativeStartTestStatus)
                    }
                }
            if (!mobile && !model.aiLegacy)
                item {
                    OpticalPanel {
                        Text("PC 실행기", style = MaterialTheme.typography.titleMedium)
                        OpticalStateLine(if (s.computerConnected) "연결됨" else "미연결",
                            if (s.computerConnected) OpticalStatusTone.ACTIVE else OpticalStatusTone.WAITING)
                        if (!s.computerConnected && pcConfigured) ToolButton(
                            onClick = { model.attempt { model.service().connectCodex() } }, enabled = s.available && !s.computerRunning
                        ) { Text("연결／세션 복구") }
                        TextButton(onClick = { configure("computer") }) { Text("PC 연결 설정") }
                        Note("EDITH에 ‘PC에 위임해 …’라고 요청하고 승인하세요. PC의 별도 계정·구독 한도를 사용합니다.")
                    }
                }
            else if (!configured)
                item {
                    OpticalPanel {
                        // The workspace header already owns the setup state.
                        ToolButton(onClick = { configure(if (mobile) "model" else "computer") },
                            modifier = Modifier.fillMaxWidth()) {
                            Text(if (mobile) "AI 연결 설정" else "컴퓨터 연결 설정")
                        }
                        if (!compactSetup && statusDetail.isNotBlank()) UiDetails("연결 도움말", statusDetail)
                    }
                }
            else if (mobile && !model.aiReady && !running)
                item {
                    OpticalPanel {
                        Text("AI 연결 대기 중", style = MaterialTheme.typography.titleMedium)
                        Note(model.aiStatus)
                        ToolButton(onClick = { configure("model") }) { Text("AI 연결 확인") }
                    }
                }
            else if (!mobile && !s.computerConnected)
                item {
                    ContentCard {
                        Text("컴퓨터 Codex 연결", style = MaterialTheme.typography.titleLarge)
                        UiDetails("컴퓨터 연결 도움말", "컴퓨터 연결 프로그램이 실행 중인지 확인하세요. USB 모드는 데이터 케이블과 포트 포워딩이 필요합니다.")
                        ToolButton(
                            onClick = { model.attempt { model.service().connectCodex() } },
                            enabled = s.available,
                        ) {
                            Text("연결／세션 복구")
                        }
                        TextButton(onClick = { configure("computer") }) { Text("연결 설정 확인") }
                    }
                }
            else if (question.isBlank() && history.isEmpty() && sharedTurns.isEmpty())
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (mobile) OpticalSignature(Modifier.size(56.dp))
                        else Icon(Icons.Outlined.Computer, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(if (mobile) "무엇을 도와드릴까요?" else "새 PC 작업",
                            style = MaterialTheme.typography.titleLarge,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    }
                }
            if (compactSetup) {
                item(key = "assistant-composer") { assistantComposer() }
                item(key = "assistant-setup-detail") {
                    if (statusDetail.isNotBlank()) UiDetails("연결 도움말", statusDetail)
                }
            }
            if (configured && showDiagnostics) item(key = "assistant-controls") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { showDiagnostics = false }) { Text("AI 진단·무음 조작 닫기") }
                    if (mobile) AgentProbeCard(model)
                    HudRemoteCard(model, source)
                }
            }
            if (sharedAvailable) item(key = "shared-dialogue-view") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("대화 범위", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val sharedLabel = "EDITH 공유 대화 · ${s.chatContinuity.turns.size}턴"
                    val phoneLabel = "휴대폰 세션 전체 기록"
                    val selectShared: () -> Unit = {
                        if (!sharedView) { showPhoneSession = false; followLatest = true }
                    }
                    val selectPhone: () -> Unit = {
                        if (sharedView) { showPhoneSession = true; followLatest = true }
                    }
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        if (maxWidth < 320.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > OpticalMetrics.expandedFontScale) {
                            Column {
                                OpticalRadioRow(sharedView, selectShared, sharedLabel)
                                OpticalRadioRow(!sharedView, selectPhone, phoneLabel)
                            }
                        } else SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            SegmentedButton(sharedView, selectShared,
                                CutCornerShape(topStart = 8.dp, bottomStart = 8.dp)) {
                                Text(sharedLabel, style = MaterialTheme.typography.labelMedium)
                            }
                            SegmentedButton(!sharedView, selectPhone,
                                CutCornerShape(topEnd = 8.dp, bottomEnd = 8.dp)) {
                                Text(phoneLabel, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
                if (sharedView) {
                    UiDetails("공유 대화 범위", "동의된 일반 대화만 표시합니다. 안경 기본 호출이나 휴대폰 입력에서 ‘마지막 공유 답변 보여줘’라고 하면 저장본을 재표시합니다. 전체 길이 답변과 업무 결과는 휴대폰 세션에서 확인할 수 있습니다.")
                    if (hudBlock != null) OpticalStateLine("안경 출력 · $hudBlock", OpticalStatusTone.ACTION)
                    if (s.speechPlaying) TextButton(onClick = { model.attempt { model.service().speechOutput.stop() } }) { Text("음성 중지") }
                    Note(s.speechStatus + " · 기본은 이어폰 경로 확인 후 재생합니다.")
                }
            }
            sharedTurns.forEach { turn ->
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        ConversationTurn(turn.question, turn.answer,
                            origin = if (turn.source == "glasses") "안경" else "휴대폰")
                        // The current phone turn already has full-length response actions below.
                        // Other retained turns use their exact object, not agent.answer.
                        if (turn !== s.phoneSharedTurn) {
                            val context = LocalContext.current
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ToolOutlinedButton(onClick = {
                                    model.attempt { model.service().revealSharedAnswer(turn) }
                                }, enabled = hudBlock == null) { Text("안경에 표시") }
                                TextButton(onClick = {
                                    model.attempt { model.service().speakSharedAnswer(turn) }
                                }, shape = OpticalControlShape, modifier = Modifier.heightIn(min = 48.dp),
                                    enabled = !s.speechPlaying && !s.conversation.running &&
                                    !s.translationActive && !s.nativeWakeAvailable && !s.teleprompter.smartFollow) { Text("한국어로 듣기") }
                                TextButton(shape = OpticalControlShape, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                                    model.attempt {
                                        val selected = model.service().sharedAnswer(turn)
                                        context.getSystemService(ClipboardManager::class.java)
                                            .setPrimaryClip(ClipData.newPlainText("답변", selected.answer))
                                        model.notice = "답변이 복사됨"
                                    }
                                }) { Text("복사") }
                            }
                        }
                    }
                }
            }
            history.forEach { record -> item { ConversationTurn(record.question, record.answer) } }
            if (question.isNotBlank())
                item {
                    if (!currentInShared) ConversationTurn(question, answer)
                    else Text("최근 휴대폰 답변 사용", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val candidateTurn = s.phoneNavigationCandidateTurn
                    if (mobile && candidateTurn != null && s.phoneNavigationCandidateToken.isNotBlank() &&
                        s.phoneNavigationCandidateToken == s.kakaoCandidateToken && s.kakaoCandidates.isNotEmpty()) {
                        val token = s.phoneNavigationCandidateToken
                        LaunchedEffect(candidateTurn, token) { model.service().markPhoneNavigationCandidatePresented(candidateTurn, token) }
                        val surface = EdithChoiceSurface(
                            surfaceId = token,
                            title = if (s.kakaoCandidates.size == 1) "이 목적지로 도보 안내할까요?" else "어느 목적지로 안내할까요?",
                            options = s.kakaoCandidates.map { candidate ->
                                EdithChoiceOption(candidate.id, candidate.name, candidate.address)
                            },
                            cancelLabel = "목적지 선택 취소",
                        )
                        EdithAgentChoiceSurface(surface) { event ->
                            // Resolve against the current data, not against arbitrary model arguments.
                            // BridgeService continues to enforce the original live navigation token.
                            if (event.surfaceId == s.phoneNavigationCandidateToken &&
                                event.surfaceId == s.kakaoCandidateToken) {
                                when (event.action) {
                                    EdithChoiceAction.SELECT -> s.kakaoCandidates
                                        .singleOrNull { it.id == event.optionId }?.let { candidate ->
                                            model.attempt { model.service().choosePhoneNavigationCandidate(candidateTurn, event.surfaceId, candidate.id) }
                                        }
                                    EdithChoiceAction.CANCEL ->
                                        model.attempt { model.service().cancelPhoneNavigationChoice(candidateTurn, event.surfaceId) }
                                }
                            }
                        }
                    }
                    if (mobile) s.phoneToolTurnStatus?.let { summary ->
                        Note(summary)
                    }
                    if (mobile) s.phoneMemoryAttachment?.let { trace ->
                        MemoryAttachmentPanel(trace, s, openMemory)
                    }
                    if (running) {
                        if (pendingHere > 0) {
                            OpticalStateLine("사용자 확인 대기", OpticalStatusTone.ACTION,
                                Modifier.fillMaxWidth().padding(top = 12.dp))
                        } else Row(
                            Modifier.padding(top = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = OpticalMetrics.focusStroke)
                            Note(status.ifBlank { "요청 처리 중" })
                        }
                    } else if (mobile && s.phoneNavigationPending) {
                        if (s.phoneNavigationCandidateToken.isBlank()) Note("길 안내 작업 진행 중 · 실제 시작 확인 대기")
                    } else if (answer.isNotBlank()) {
                        if (status.isNotBlank()) Note(status)
                        if (mobile && !s.phoneMemoryBound && !model.aiLegacy && !assistantBusy &&
                            !s.phoneNavigationPending && s.agentReviews.isEmpty()) {
                            val dialogue = remember(question, answer) {
                                EdithConversationChoices.parseSurface(question, answer)
                            }
                            if (dialogue != null && !dialogueDismissed) {
                                val surfaceId = remember(question, answer) {
                                    "dialogue_" + java.util.UUID.randomUUID().toString()
                                }
                                fun currentTurn(): Boolean {
                                    val current = model.state
                                    return current.phoneQuestion == question && current.phoneAnswer == answer &&
                                        !current.phoneRunning && current.assistantQuestion == null &&
                                        !current.phoneNavigationPending && current.agentReviews.isEmpty() &&
                                        !model.aiLegacy
                                }
                                fun prepareDraft(text: String) {
                                    if (currentTurn() && !dialogueDismissed) {
                                        if (model.phoneDraft.isBlank()) {
                                            model.phoneDraft = text
                                            directQuestionOnly = true
                                            followLatest = true
                                            model.notice = "질문 초안에 넣었습니다. 수신 모델과 내용을 확인 후 보내세요."
                                            dialogueFormValues = emptyMap()
                                            dialogueDismissed = true
                                        } else model.notice = "작성 중인 질문을 먼저 보내거나 비워 주세요."
                                    }
                                }
                                if (dialogue.kind == EdithDialogueKind.FORM) {
                                    EdithAgentFormSurface(surfaceId, dialogue.items, dialogueFormValues,
                                        onEdit = { field, value ->
                                            if (currentTurn() && !dialogueDismissed) {
                                                dialogueFormValues = dialogueFormValues + (field to value)
                                            }
                                        },
                                        onCancel = {
                                            if (currentTurn()) {
                                                dialogueFormValues = emptyMap()
                                                dialogueDismissed = true
                                            }
                                        },
                                        onSubmit = { values ->
                                            EdithConversationChoices.formFollowUp(question, dialogue.items, values)
                                                ?.let(::prepareDraft)
                                        })
                                } else {
                                    EdithAgentChoiceSurface(EdithChoiceSurface(
                                        surfaceId = surfaceId,
                                        title = if (dialogue.kind == EdithDialogueKind.COMPARE)
                                            "비교 항목 · 자세히 알아보기" else "선택하여 다음 질문 작성",
                                        options = dialogue.items.mapIndexed { index, item ->
                                            EdithChoiceOption(index, item.label, item.detail)
                                        },
                                        cancelLabel = "접기",
                                        kind = EdithChoiceKind.DIALOGUE,
                                    )) { event ->
                                        if (event.surfaceId == surfaceId && currentTurn() && !dialogueDismissed) {
                                            when (event.action) {
                                                EdithChoiceAction.CANCEL -> dialogueDismissed = true
                                                EdithChoiceAction.SELECT -> dialogue.items.getOrNull(event.optionId ?: -1)
                                                    ?.let { prepareDraft(EdithConversationChoices.followUp(question, it.label)) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        // One response work surface; HUD remains an explicit user action.
                        // Listening and stopping keep the original audio ownership guards.
                        val context = LocalContext.current
                        Column(Modifier.fillMaxWidth().padding(top = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            Text("답변 사용", style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (mobile && s.phoneMemoryBound) Note("기억 기반 임시 답변 · 안경에서는 허용된 명시적 질문으로 이어갈 수 있습니다.")
                            else if (hudBlock != null) OpticalStateLine("안경 출력 · $hudBlock", OpticalStatusTone.ACTION)
                            OpticalQuickPair(first = { control ->
                                ToolButton(
                                    onClick = {
                                        model.attempt { model.service().revealAnswer(source) }
                                    },
                                    enabled = hudBlock == null && (!mobile || !s.phoneMemoryBound),
                                    modifier = control,
                                ) { Text("안경에 표시") }
                            }, second = { control ->
                                ToolOutlinedButton(onClick = {
                                    model.attempt {
                                        val selected = if (mobile)
                                            model.service().agent.checkedAnswer(question, answer) else answer
                                        context.getSystemService(ClipboardManager::class.java)
                                            .setPrimaryClip(ClipData.newPlainText("답변", selected))
                                        model.notice = "답변이 복사됨"
                                    }
                                }, modifier = control) { Text("복사") }
                            })
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = {
                                    model.attempt {
                                        check(!mobile || !model.service().agent.memoryBoundAnswer) { "기억 기반 임시 답변은 휴대폰 화면에서 확인하세요" }
                                        val selected = if (mobile)
                                            model.service().agent.checkedAnswer(question, answer) else answer
                                        model.service().speakKorean(selected)
                                    }
                                }, enabled = (!mobile || !s.phoneMemoryBound) && !s.speechPlaying && !s.conversation.running && !s.translationActive && !s.nativeWakeAvailable && !s.teleprompter.smartFollow) { Text("한국어로 듣기") }
                                if (s.speechPlaying) TextButton(onClick = { model.attempt { model.service().speechOutput.stop() } }) { Text("음성 중지") }
                            }
                            Note(s.speechStatus + " · 기본은 이어폰 경로 확인 후 재생합니다. 무음이 필요한 장소에서는 HUD만 사용하세요.")
                        }
                    } else {
                        Note(status.ifBlank { "이 요청에 표시할 답변이 없습니다." })
                    }
                    if (!running && draft.isBlank()) TextButton(onClick = {
                        if (mobile) model.phoneDraft = question else model.computerDraft = question
                    }) { Text("이 질문 다시 편집") }
                }
            if ((s.glasses.intent as? DisplayIntent.Answer)?.ref?.source == source)
                item(key = "assistant-hud-output") {
                    OpticalHeroPanel {
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Outlined.Visibility, contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
                            Text("안경 답변 출력", style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.semantics { heading() })
                        }
                        OpticalStateLine("휴대폰 측 출력 상태 · 실제 렌즈 미확인", OpticalStatusTone.NEUTRAL)
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        GlassesOutputPreview(s.glasses)
                        if (
                            (s.glasses.intent as? DisplayIntent.Answer)?.returnTo ==
                                ReturnTarget.NAVIGATION
                        )
                            Note("약 12초 후 길 안내로 복귀 예정")
                        ToolOutlinedButton(
                            onClick = { model.attempt { model.service().dismissAnswer() } },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("안경 답변 종료")
                        }
                    }
                }
            if (scrollWorkspace && !compactSetup) item(key = "assistant-composer") { assistantComposer() }
            item(key = "conversation-end") { Spacer(Modifier.height(1.dp)) }
        }
        if (!scrollWorkspace) assistantComposer()
    }
}

@Composable
private fun MemoryAttachmentPanel(trace: MemoryAttachmentTrace, state: CompanionState,
    openMemory: (MemoryAttachmentTrace.Source) -> Unit) {
    OpticalPanel {
        Text("이번 질문에 첨부한 자료", style = MaterialTheme.typography.titleMedium)
        Note(trace.targetLabel + " · 전사 ${trace.sources.size}개 · 개인화 ${trace.profileCount}개")
        Note("첨부 예정 자료 · 실제 전송 및 인용 여부는 미확인")
        trace.sources.forEachIndexed { index, source ->
            if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            val record = state.conversation.records.firstOrNull { it.id == source.recordId }
            val freshness = source.state(record?.revision, record?.segments?.any { it.id == source.segmentId } == true)
            val time = java.text.SimpleDateFormat("yyyy.MM.dd HH:mm", java.util.Locale.KOREA).format(java.util.Date(source.start))
            Text(record?.title ?: "기록 원문", style = MaterialTheme.typography.titleSmall)
            Text(time, style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            val sourceCondition = when {
                !state.available || state.migration.busy -> "현재 원문 상태 미확인" to OpticalStatusTone.WAITING
                freshness == MemoryAttachmentTrace.SourceState.CURRENT -> "첨부 당시 기록 버전과 일치" to OpticalStatusTone.READY
                freshness == MemoryAttachmentTrace.SourceState.CHANGED -> "기록이 변경됨 · 이전 답변의 출처와 다를 수 있음" to OpticalStatusTone.ACTION
                else -> "현재 기기에서 원문을 찾지 못함" to OpticalStatusTone.ACTION
            }
            OpticalStateLine(sourceCondition.first, sourceCondition.second)
            if (state.available && !state.migration.busy && freshness == MemoryAttachmentTrace.SourceState.CURRENT)
                ToolOutlinedButton(onClick = { openMemory(source) }) { Text("이 원문 확인") }
        }
        if (trace.profileCount > 0) Note("개인화 정보의 값은 여기 별도로 복제하거나 저장하지 않습니다.")
    }
}

@Composable
private fun HudRemoteCard(model: AppModel, source: AnswerSource) {
    val s = model.state
    val mobile = source == AnswerSource.MOBILE_AGENT
    val answer = if (mobile) model.currentPhoneAnswer() else s.computerAnswer
    val question = if (mobile) s.phoneQuestion else s.computerQuestion
    val running = if (mobile) s.phoneRunning else s.computerRunning
    val eligible = s.available && s.glasses.link.phase == LinkPhase.FULL &&
        !s.glasses.disconnecting && s.glasses.ownership == DisplayOwnership.APP
    val canHide = (s.glasses.intent as? DisplayIntent.Answer)?.ref?.source == source
    OpticalPanel {
        SectionLabel("안경 무음 조작")
        if (!eligible) OpticalStateLine("완전 연결 및 화면 제어 상태 확인", OpticalStatusTone.ACTION)
        ScopedHudKeyControls(
            scopeKey = listOf(source, question, answer), mode = HudKeyMode.ANSWER,
            eligible = eligible, busy = false, canShow = !running && answer.isNotBlank() && (!mobile || !s.phoneMemoryBound),
            canHide = canHide,
            show = { model.attempt { model.service().hudKey(source, true) } },
            hide = { model.attempt { model.service().hudKey(source, false) } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AgentProbeCard(model: AppModel, initiallyExpanded: Boolean = false) {
    val s = model.state
    val p = s.agentProbe
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    var consent by remember { mutableStateOf(false) }
    var target by remember(model.aiLegacy) { mutableStateOf(AgentProbePolicy.Target.DEFAULT) }
    val canStart = s.available && model.aiConfigured && model.aiSwitchAllowed && s.assistantQuestion == null && p.phase != AgentProbePolicy.Phase.WAITING
    OpticalPanel {
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "AI 연결 진단 접기" else "AI 연결 및 안경 표시 진단")
        }
        if (expanded) {
            Note("테스트 코드 한 건 · 개인 자료 및 도구 사용 없음 · 이용량 또는 비용 발생 가능")
            if (model.aiLegacy) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = target == AgentProbePolicy.Target.DEFAULT, onClick = { target = AgentProbePolicy.Target.DEFAULT }, label = { Text("기본 질문 모델") }, enabled = p.phase != AgentProbePolicy.Phase.WAITING)
                FilterChip(selected = target == AgentProbePolicy.Target.AMBIENT, onClick = { target = AgentProbePolicy.Target.AMBIENT }, label = { Text("상시 힌트 모델") }, enabled = p.phase != AgentProbePolicy.Phase.WAITING)
            }
            Note(when (p.phase) {
                AgentProbePolicy.Phase.IDLE -> "실행 전"
                AgentProbePolicy.Phase.WAITING -> "응답 대기 (최대 60초, 대기열 포함)"
                AgentProbePolicy.Phase.PASSED -> "테스트 코드 일치 · 휴대폰 응답 수신 확인"
                AgentProbePolicy.Phase.MISMATCH -> "응답은 도착했지만 코드 불일치"
                AgentProbePolicy.Phase.FAILED -> if (model.aiLegacy) "응답 실패 또는 만료 · DSH 연결과 모델 설정 확인" else "응답 실패 또는 만료 · 선택 모델 인증·사용량·인터넷 확인"
                AgentProbePolicy.Phase.CANCELLED -> "취소됨"
            })
            if (p.phase != AgentProbePolicy.Phase.IDLE) {
                Note("최근 진단 대상: " + if (!model.aiLegacy) "선택 모델" else if (p.target == AgentProbePolicy.Target.AMBIENT) "상시 힌트 모델" else "기본 질문 모델")
                val route = p.modelRoute
                if (route != null) {
                    Note((if (model.aiLegacy) "DSH 보고 경로: " else "요청 경로 / 공급자 보고 모델: ") + "${route.provider} / ${route.model}")
                    if (model.aiLegacy) {
                        Note(when (route.selection) { "ambient_override" -> "상시 전용 모델"; "ambient_default" -> "상시 모델 미설정 · 기본 모델 사용"; else -> "기본 모델" })
                        if (!route.matches(p.target)) Note("요청한 경로와 보고 경로가 다릅니다. 플러그인 설정을 확인하세요.")
                    }
                } else if (p.phase != AgentProbePolicy.Phase.WAITING)
                    Note(if (model.aiLegacy) "모델 경로 미보고 · DSH 플러그인 연결 확인" else "공급자 모델명 미보고")
                UiDetails("진단 범위", "최근 테스트 응답의 근거입니다. 실제 공급자 내부 모델·계정·과금, 일반 업무 실행, 제조사 AI 이용권 또는 안경 마이크까지 검증하지 않습니다.")
            }
            if (p.elapsedMs != null) Note("전체 대기·응답 시간: ${p.elapsedMs}ms")
            if (p.code.isNotBlank()) Note("테스트 코드: ${p.code}")
            if (p.phase == AgentProbePolicy.Phase.WAITING) {
                TextButton(onClick = { model.attempt { model.service().cancelAgentProbe() } }) { Text("진단 취소") }
            } else {
                ToolButton(onClick = { consent = true }, enabled = canStart) { Text("AI 응답 진단 실행") }
                if (!canStart) Note(if (!s.available) "휴대폰 서비스 연결 필요" else if (!model.aiConfigured) "모델 연결 설정 필요" else "진행 중인 작업 종료 후 실행")
            }
            if (p.phase == AgentProbePolicy.Phase.PASSED) {
                when (p.hud) {
                    AgentProbePolicy.Hud.NOT_SENT -> TextButton(onClick = { model.attempt { model.service().sendAgentProbeHud() } },
                        enabled = s.glasses.link.phase == LinkPhase.FULL && !s.glasses.disconnecting &&
                            !s.focusMode && s.appNotificationsEnabled) { Text("같은 코드를 안경 알림으로 보내기") }
                    AgentProbePolicy.Hud.REQUESTED -> {
                        Note("안경 알림 전송을 요청했습니다. 실제 표시 여부는 확인되지 않았습니다.")
                        TextButton(onClick = { model.attempt { model.service().confirmAgentProbeHud() } }) { Text("안경에서 같은 코드가 보였음") }
                    }
                    AgentProbePolicy.Hud.CONFIRMED -> Note("사용자가 실제 안경에서 같은 코드 표시를 확인함")
                }
            }
        }
    }
    if (consent) OpticalDecisionDialog(onDismissRequest = { consent = false },
        title = { Text("AI 모델에 진단 요청을 보낼까요?") },
        text = { Text(if (model.aiLegacy) "선택한 DSH 모델 경로에 테스트 코드 한 건을 보냅니다. 이용량 또는 비용이 발생할 수 있습니다." else "현재 선택 모델에 테스트 코드 한 건을 보냅니다. 다른 모델로 전환하지 않으며 사용량 또는 비용이 발생할 수 있습니다.") },
        confirmButton = { OpticalDialogConfirm(enabled = canStart, onClick = { consent = false; model.attempt { model.service().startAgentProbe(if (model.aiLegacy) target else AgentProbePolicy.Target.DEFAULT) } }) { Text("진단 실행") } },
        dismissButton = { OpticalDialogDismiss(onClick = { consent = false }) { Text("취소") } })
}

@Composable
private fun ConversationTurn(question: String, answer: String, origin: String? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            // The channel header belongs to the actual question. Unknown origins
            // stay unlabelled; this static glyph is not a delivery/read receipt.
            Surface(
                modifier = Modifier.align(Alignment.End).widthIn(max = 320.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = CutCornerShape(topStart = 10.dp, topEnd = 4.dp, bottomStart = 10.dp, bottomEnd = 10.dp),
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = androidx.compose.foundation.BorderStroke(OpticalMetrics.idleStroke,
                    MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(origin?.let { "$it · 질문" } ?: "질문",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f).semantics { heading() })
                        Icon(Icons.AutoMirrored.Outlined.Send, null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    SelectionContainer {
                        Text(question, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
        if (answer.isNotBlank())
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    // A static brand mark identifies the reading surface, not
                    // inference, a particular provider, or external task success.
                    OpticalSignature(Modifier.size(24.dp))
                    Text("AI 답변", style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.semantics { heading() })
                    HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
                }
                // A quiet channel rail associates long/streamed answer text with
                // its heading without another card or invented "connected" state.
                val railInk = MaterialTheme.colorScheme.outline
                SelectionContainer {
                    Column(Modifier.fillMaxWidth().drawBehind {
                        val stroke = OpticalMetrics.idleStroke.toPx()
                        val x = if (layoutDirection == LayoutDirection.Ltr) stroke / 2f else size.width - stroke / 2f
                        drawLine(railInk, Offset(x, 0f), Offset(x, size.height), strokeWidth = stroke)
                    }.padding(start = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        answer.split("```").forEachIndexed { index, part ->
                            if (index % 2 == 0)
                                Text(part.trim(), style = MaterialTheme.typography.bodyLarge)
                            else
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                    shape = MaterialTheme.shapes.small,
                                ) {
                                    Text(
                                        part.trim(),
                                        Modifier.fillMaxWidth().padding(12.dp),
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                        }
                    }
                }
            }
    }
}

/** Persistent work has its own entry point. All approval and receipt actions use
 * the same state and handlers as the assistant; no second queue or storage. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkWorkspace(model: AppModel, open: (String) -> Unit, openAssistant: () -> Unit) {
    val s = model.state
    var historyExpanded by rememberSaveable { mutableStateOf(false) }
    var attentionExpanded by rememberSaveable { mutableStateOf(true) }
    // Urgent work must precede optional planning, even if a retained receipt
    // is not reflected in the aggregate counter. No additional execution path.
    val hasCurrentWork = s.aiHasWorkAttention || s.computerRunning || s.phoneRunning ||
        s.agentReviews.isNotEmpty() || s.approvals.isNotEmpty() ||
        s.agentReceipts.any { it.kind != AiWorkQueuePolicy.Kind.HISTORY }
    val planning: LazyListScope.() -> Unit = {
        item(key = "work-planning") {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text("오늘의 계획", style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { heading() })
                WorkspacePlanSummary(model, open)
                TextButton(onClick = { open("follow-up-inbox") },
                    modifier = Modifier.heightIn(min = OpticalMetrics.touchTarget)) {
                    Icon(Icons.Outlined.AutoAwesome, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("추천 일정 및 할 일")
                }
            }
        }
    }
    LazyColumn(modifier = Modifier.fillMaxSize().imePadding(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item(key = "work-current") {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(0.dp)) {
                    Box(Modifier.heightIn(min = OpticalMetrics.touchTarget), contentAlignment = Alignment.CenterStart) {
                        Text("작업 및 승인", style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.semantics { heading() })
                    }
                    ToolButton(onClick = openAssistant) { Text("EDITH에 작업 요청") }
                }
                if (!s.available) OpticalStateLine("서비스 상태 확인 중", OpticalStatusTone.WAITING)
                else {
                    if (s.aiApprovalCount > 0) OpticalStateLine("승인 대기 ${s.aiApprovalCount}건", OpticalStatusTone.ACTION)
                    if (s.aiActiveToolCount > 0) OpticalStateLine("도구 실행 ${s.aiActiveToolCount}건", OpticalStatusTone.ACTIVE)
                    if (s.aiAttentionCount > 0) OpticalStateLine("대기·재확인 ${s.aiAttentionCount}건", OpticalStatusTone.WAITING)
                    if (s.computerRunning || s.phoneRunning) OpticalStateLine("AI 응답 또는 PC 작업 처리 중", OpticalStatusTone.ACTIVE)
                    if (!hasCurrentWork) Note("현재 확인할 실행·승인 요청 없음")
                }
            }
        }
        s.agentReviews.forEach { review ->
            item(key = "agent-review:${review.id}") { AgentWriteReviewCard(model, review) }
        }
        s.approvals.forEach { request ->
            item(key = "approval:${request.id}") { ApprovalCard(model, request) }
        }
        if (!hasCurrentWork) planning()
        if (s.agentReceipts.isEmpty()) item(key = "work-results-empty") {
            SectionLabel("작업 결과")
            Note(if (s.available) "현재 보존된 작업 기록 없음" else "서비스 연결 후 작업 기록 확인")
        }
        if (s.agentReceipts.isNotEmpty()) agentReceiptItems(model, s.agentReceipts,
            historyExpanded, { historyExpanded = !historyExpanded },
            attentionExpanded, { attentionExpanded = !attentionExpanded }, open)
        if (hasCurrentWork) planning()
    }
}

private fun LazyListScope.agentReceiptItems(model: AppModel, receipts: List<LocalAgentServer.Receipt>,
    historyExpanded: Boolean, toggleHistory: () -> Unit, attentionExpanded: Boolean, toggleAttention: () -> Unit,
    openDestination: (String) -> Unit) {
    val active = receipts.filter { it.kind == AiWorkQueuePolicy.Kind.ACTIVE }
    val attention = receipts.filter { it.kind == AiWorkQueuePolicy.Kind.ATTENTION }
    val history = receipts.filter { it.kind == AiWorkQueuePolicy.Kind.HISTORY }
    val dismissible = attention.filter { it.canDismissAttention }
    item(key = "agent-receipts") {
        OpticalPanel {
            Text("작업 기록", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() })
            Note("결과 미확인 작업은 자동 재실행하지 않습니다.")
            if (active.isNotEmpty()) {
                OpticalStateLine("실행 중 ${active.size}건", OpticalStatusTone.ACTIVE)
                Note("남은 실행 취소는 이미 실행된 변경을 되돌리지 않습니다.")
            }
        }
    }
    active.forEach { receipt ->
        item(key = "receipt:${receipt.origin}:${receipt.id}") {
            OpticalPanel {
                AgentReceiptLine(receipt)
                if (receipt.canCancelRemaining) ToolOutlinedButton(onClick = {
                    model.attempt { model.service().agentServer.cancelReviewExecution(receipt.id) }
                }, enabled = model.state.available) { Text("이 작업의 남은 실행 취소") }
            }
        }
    }
    if (attention.isNotEmpty()) {
        item(key = "receipt-attention-toggle") {
            TextButton(onClick = toggleAttention, modifier = Modifier.fillMaxWidth()) {
                Text("대기·재확인 ${attention.size}건 · " + if (attentionExpanded) "접기" else "보기")
            }
            if (dismissible.isNotEmpty()) {
                ToolOutlinedButton(onClick = {
                    model.attempt { model.service().agentServer.dismissReceiptAttention(dismissible.mapTo(mutableSetOf()) { it.attentionKey }) }
                }, enabled = model.state.available, modifier = Modifier.fillMaxWidth()) {
                    Text("재확인 알림 ${dismissible.size}건 정리")
                }
                Note("실행 결과는 바뀌지 않으며 작업 기록은 보존됩니다.")
            }
        }
        (if (attentionExpanded) attention else emptyList()).forEach { receipt ->
            item(key = "receipt:${receipt.origin}:${receipt.id}") { OpticalPanel { AgentReceiptLine(receipt, openDestination, model) } }
        }
    }
    if (history.isNotEmpty()) {
        item(key = "receipt-history-toggle") {
            TextButton(onClick = toggleHistory, modifier = Modifier.fillMaxWidth()) {
                Text("지난 ${TaskReceiptBook.retentionDays}일 작업 기록 ${history.size}건 · " +
                    if (historyExpanded) "접기" else "보기")
            }
        }
        if (historyExpanded) {
            // The list reaches exactly as far back as the receipt book keeps a row, so the one
            // place the user sees it is also the one place the end of that window is stated.
            item(key = "receipt-history-notice") { Note(TaskReceiptBook.retentionNotice()) }
            history.forEach { receipt ->
                item(key = "receipt:${receipt.origin}:${receipt.id}") { OpticalPanel { AgentReceiptLine(receipt, openDestination, model) } }
            }
        }
    }
}

@Composable
private fun AgentReceiptLine(receipt: LocalAgentServer.Receipt, openDestination: ((String) -> Unit)? = null,
    model: AppModel? = null) {
    // Queue grouping is not proof of successful execution. History stays
    // neutral even for completed receipts; preserve the authoritative status.
    val tone = when (receipt.kind) {
        AiWorkQueuePolicy.Kind.ACTIVE -> OpticalStatusTone.ACTIVE
        AiWorkQueuePolicy.Kind.ATTENTION -> OpticalStatusTone.WAITING
        AiWorkQueuePolicy.Kind.HISTORY -> OpticalStatusTone.NEUTRAL
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OpticalStateLine(receipt.status, tone)
        Text(SelectedToolApproval.label(receipt.name), style = MaterialTheme.typography.titleMedium)
        Text(receipt.origin + " · " + java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.KOREA).format(java.util.Date(receipt.createdAt)),
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (receipt.detail.isNotBlank()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SelectionContainer { Text(receipt.detail, style = MaterialTheme.typography.bodyMedium) }
        }
        if (model != null && receipt.kind == AiWorkQueuePolicy.Kind.ATTENTION && receipt.canDismissAttention) {
            ToolOutlinedButton(onClick = {
                model.attempt { model.service().agentServer.dismissReceiptAttention(setOf(receipt.attentionKey)) }
            }, enabled = model.state.available, modifier = Modifier.fillMaxWidth()) { Text("재확인 알림 해제") }
        }
        if (model != null && receipt.attentionDismissed) {
            Note("재확인 알림 해제됨 · 실행 결과는 그대로입니다.")
            ToolOutlinedButton(onClick = {
                model.attempt { model.service().agentServer.restoreReceiptAttention(receipt.attentionKey) }
            }, enabled = model.state.available, modifier = Modifier.fillMaxWidth()) { Text("재확인 목록에 다시 표시") }
        }
        if (model != null && receipt.origin == "외부 Agent" && receipt.name == "외부 Agent 요청")
            RelayWorkCheck(model, receipt)
        if (model != null && receipt.contentResultRef != null && receipt.kind != AiWorkQueuePolicy.Kind.ACTIVE)
            ContentReceiptCheck(model, receipt)
        if (openDestination != null && receipt.kind != AiWorkQueuePolicy.Kind.ACTIVE) {
            CompanionRoutePolicy.receiptDestination(receipt.name)?.let { destination ->
                ToolOutlinedButton(onClick = { openDestination(destination.route) }, modifier = Modifier.fillMaxWidth()) {
                    Text(destination.label)
                }
                Note("현재 상태 확인용 · 이 작업의 실행 결과를 보증하거나 재실행하지 않습니다.")
            }
        }
    }
}

private data class RelayWorkObservation(val requestId: String, val sessionId: String, val label: String, val canInspectTurn: Boolean)

private fun relayWorkObservation(expectedId: String, actualId: Any?, state: Any?, sessionId: Any?): RelayWorkObservation {
    require(expectedId.isNotBlank() && actualId == expectedId && sessionId is String) { "작업 조회 정보가 일치하지 않습니다" }
    val label = when (state) {
        "queued" -> "Agent 수신 미확인"
        "running" -> if (sessionId.isBlank()) "Agent 수신 · 세션 미확인" else "Agent 세션 연결 보고 · 완료 미확인"
        "unknown" -> "결과 미확인 · 자동 재실행 금지"
        "completed" -> "Agent 완료 보고 · 실제 효과 별도 확인"
        "failed" -> "Agent 실패 보고 · 이미 실행된 변경 확인"
        "cancelled" -> "취소 기록"
        else -> error("지원하지 않는 업무 상태입니다")
    }
    return RelayWorkObservation(expectedId, sessionId, label, state == "running" && sessionId.isNotBlank())
}

@Composable
private fun RelayWorkCheck(model: AppModel, receipt: LocalAgentServer.Receipt) {
    val available = model.state.available
    var observation by remember(model, receipt.attentionKey, available) { mutableStateOf<RelayWorkObservation?>(null) }
    ToolOutlinedButton(onClick = {
        observation = null
        model.attempt {
            check(model.state.available) { "연결 서비스 상태를 확인하세요" }
            val owner = model.service()
            val status = owner.agent.harness.status(receipt.id)
            check(model.state.available && model.service() === owner) { "연결 서비스가 변경되었습니다. 다시 조회하세요" }
            observation = relayWorkObservation(receipt.id, status.opt("id"), status.opt("state"), status.opt("sessionId"))
        }
    }, enabled = available, modifier = Modifier.fillMaxWidth()) {
        Text(if (observation == null) "DSH 작업·세션 확인" else "DSH 작업 다시 조회")
    }
    observation?.let { result ->
        OpticalStateLine(result.label, OpticalStatusTone.NEUTRAL)
        SelectionContainer {
            Column {
                Text("업무 ID: ${result.requestId}", style = MaterialTheme.typography.bodySmall)
                if (result.sessionId.isNotBlank())
                    Text("보고된 세션 ID: ${result.sessionId}", style = MaterialTheme.typography.bodySmall)
            }
        }
        if (result.canInspectTurn)
            Note("조회 시점의 연결 보고입니다. DSH Go에서 같은 세션의 현재 작업을 확인한 뒤 직접 추가 지시하세요.")
    }
}

@Composable
private fun ContentReceiptCheck(model: AppModel, receipt: LocalAgentServer.Receipt) {
    val reference = receipt.contentResultRef ?: return
    val scheduleObservation = ContentReceiptIdentity.isScheduleObservation(reference)
    val service = if (model.state.available) runCatching { model.service() }.getOrNull() else null
    val target = service?.content?.receiptTarget()
    var checking by remember(receipt.id, reference, service, target) { mutableStateOf(false) }
    var observation by remember(receipt.id, reference, service, target) { mutableStateOf<String?>(null) }
    ToolOutlinedButton(onClick = {
        val owner = service ?: return@ToolOutlinedButton
        checking = true
        observation = null
        runCatching {
            owner.content.verifyReceiptItem(receipt.id, receipt.name, reference) { result ->
                checking = false
                observation = if (runCatching { model.service() === owner && owner.content.receiptTarget() == target }.getOrDefault(false)) {
                    result.fold({
                        if (it.opt("matched") == true) {
                            val label = when (it.opt("requestedStateMatches")) {
                                true -> if (scheduleObservation) "동일 일정 ID · 현재 요청값 일치" else "현재 요청값 일치"
                                false -> if (scheduleObservation) "동일 일정 ID · 현재 값 다름" else "동일 항목 · 현재 값 다름"
                                else -> if (scheduleObservation) "동일 일정 ID · 요청값 비교 불가" else "동일 항목 · 요청값 비교 불가"
                            }
                            (if (ContentReceiptIdentity.isIntent(reference)) label else "재조회 시 일치") + ": " + it.optString("title")
                        } else "현재 목록에서 해당 항목 미확인 · 삭제 여부나 과거 작업 실패를 확정할 수 없음"
                    }, { "항목 재조회 실패 · 연결 상태 확인" })
                } else null
            }
        }.onFailure { checking = false; observation = "항목 재조회 불가 · 연결 및 진행 작업 확인" }
    }, enabled = target != null && !model.state.content.busy && !checking, modifier = Modifier.fillMaxWidth()) {
        Text(if (checking) "항목 확인 중…" else if (scheduleObservation) "현재 일정 요청값 확인" else "해당 항목 다시 확인")
    }
    observation?.let { Note(it) }
    if (scheduleObservation) Note("현재 일정 ID·요청값 비교 · 생성 신원 및 과거 전송 성공 미확인 · 재실행하지 않습니다.")
    else if (ContentReceiptIdentity.isIntent(reference)) Note("현재 목록과 요청값 비교 · 과거 전송 성공을 확정하거나 재실행하지 않습니다.")
    if (target == null) Note("안경 연결 후 확인할 수 있습니다.")
}

@Composable
private fun AgentWriteReviewCard(model: AppModel, review: LocalAgentServer.Review) {
    Surface(modifier = Modifier.fillMaxWidth(), shape = OpticalFrameShape,
        color = MaterialTheme.colorScheme.surfaceContainerLow, contentColor = MaterialTheme.colorScheme.onSurface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary)) {
      Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OpticalStateLine("승인 대기", OpticalStatusTone.ACTION)
        Text("작업 실행 확인", style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.semantics { heading() })
        Note("요청 내용을 확인하세요. 휴대폰에서 승인해야 실행합니다. 거절하거나 40초 이내 승인하지 않으면 실행하지 않습니다.")
        Text(SelectedToolApproval.label(review.name), fontWeight = FontWeight.Medium)
        Surface(modifier = Modifier.fillMaxWidth(), shape = OpticalControlShape,
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            contentColor = MaterialTheme.colorScheme.onSurface) {
            SelectionContainer {
                Text(review.arguments, modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
            }
        }
        Text("승인 기한", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.KOREA).format(java.util.Date(review.expiresAt)),
            style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        OpticalQuickPair(first = { control ->
            ToolOutlinedButton(onClick = { model.attempt { model.service().agentServer.review(review.id, false) } }, modifier = control) { Text("거절") }
        }, second = { control ->
            ToolButton(onClick = { model.attempt { model.service().agentServer.review(review.id, true) } }, modifier = control) { Text("이 작업만 승인") }
        })
      }
    }
}

@Composable
private fun ApprovalCard(model: AppModel, request: CodexClient.Request) {
    val answers = remember(request.id) { mutableStateMapOf<String, String>() }
    val asksForInput = request.method == "item/tool/requestUserInput"
    // Distinguish a question from the existing permission decision before any
    // details or controls. Neither appearance changes the request contract.
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = OpticalFrameShape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = androidx.compose.foundation.BorderStroke(OpticalMetrics.idleStroke,
            if (asksForInput) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.tertiary),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OpticalStateLine(if (asksForInput) "응답 대기" else "승인 대기", OpticalStatusTone.ACTION)
            Text(if (asksForInput) "컴퓨터가 응답을 기다립니다" else "PC 요청 승인",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { heading() })
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (asksForInput) {
                val questions = request.params.getJSONArray("questions")
                for (index in 0 until questions.length()) {
                    val question = questions.getJSONObject(index)
                    val id = question.getString("id")
                    Text(question.getString("question"), fontWeight = FontWeight.Medium)
                    question.optJSONArray("options")?.let { options ->
                        for (i in 0 until options.length()) {
                            val option = options.getJSONObject(i)
                            FilterChip(
                                selected = answers[id] == option.optString("label"),
                                onClick = { answers[id] = option.optString("label") },
                                label = { Text(option.optString("label")) },
                            )
                            if (option.optString("description").isNotBlank())
                                Note(option.optString("description"))
                        }
                    }
                    OpticalOutlinedField(
                        answers[id].orEmpty(),
                        { answers[id] = it },
                        label = if (questions.length() > 1) "응답 ${index + 1}" else "내 응답",
                        modifier = Modifier.fillMaxWidth(),
                        helperText = if (question.optBoolean("isSecret")) "입력한 내용은 화면에서 가려집니다." else null,
                        keyboardOptions =
                            KeyboardOptions(
                                keyboardType =
                                    if (question.optBoolean("isSecret"))
                                        androidx.compose.ui.text.input.KeyboardType.Password
                                    else androidx.compose.ui.text.input.KeyboardType.Text
                            ),
                        visualTransformation =
                            if (question.optBoolean("isSecret"))
                                androidx.compose.ui.text.input.PasswordVisualTransformation()
                            else androidx.compose.ui.text.input.VisualTransformation.None,
                    )
                }
                ToolButton(
                    onClick = {
                        model.attempt {
                            val response = JSONObject()
                            answers.forEach { (id, value) ->
                                response.put(
                                    id,
                                    JSONObject().put("answers", JSONArray().put(value)),
                                )
                            }
                            model
                                .service()
                                .codex
                                .reply(request, JSONObject().put("answers", response))
                        }
                    },
                    enabled =
                        (0 until questions.length()).all {
                            answers[questions.getJSONObject(it).getString("id")]?.isNotBlank() ==
                                true
                        },
                ) {
                    Text("응답 제출")
                }
            } else {
                SelectionContainer {
                    Text(request.details, style = MaterialTheme.typography.bodyMedium)
                }
                ToolButton(
                    onClick = {
                        model.attempt {
                            model
                                .service()
                                .codex
                                .reply(request, JSONObject().put("decision", "accept"))
                        }
                    }
                ) {
                    Text("이번만 허용")
                }
                ToolOutlinedButton(
                    onClick = {
                        model.attempt {
                            model
                                .service()
                                .codex
                                .reply(request, JSONObject().put("decision", "decline"))
                        }
                    }
                ) {
                    Text("거부")
                }
            }
        }
    }
}

// A first local EDITH agent-UI catalog surface. This is a typed adapter for an
// existing trusted tool result, not a general A2UI wire parser or model authority.
// The surface identity and option IDs scope events; labels are display data only.
private enum class EdithChoiceAction { SELECT, CANCEL }

private enum class EdithChoiceKind(val selectEvent: String, val cancelEvent: String) {
    NAVIGATION("select_navigation", "cancel_navigation"),
    DIALOGUE("select_dialogue_option", "dismiss_dialogue_choices"),
}

// The model returns readable text, not executable UI or tool JSON.
// Opt-in is part of the original question; malformed output remains text.
private enum class EdithDialogueKind { CHOICES, FORM, COMPARE }

private data class EdithDialogueItem(val label: String, val detail: String = "")

private data class EdithDialogueSurface(val kind: EdithDialogueKind, val items: List<EdithDialogueItem>)

private object EdithConversationChoices {
    private const val LEGACY_FORMAT = "\n\n[선택형 답변 요청] 필요한 경우에만 답변 마지막에 선택지: 라는 줄을 쓰고, 그 아래 1. 항목 형식으로 서로 다른 선택지 2~5개를 한 줄씩 작성해. 각 항목은 100자 이내. 코드나 명령 실행 없이 읽을 수 있는 일반 텍스트로 답해."
    private const val FORMAT = "\n\n[대화형 답변 요청] 필요한 경우에만 일반 답변 마지막에 다음 중 한 가지를 추가해. 선택지: 아래에 2~5개 선택 항목, 입력 항목: 아래에 필요한 비밀정보가 아닌 입력 항목 1~5개, 비교 항목: 아래에 2~5개 대안(이름 | 핵심 차이). 각 줄은 1. 항목부터 연속 번호, 이름 100자, 핵심 차이 240자 이내. 코드나 명령 대신 읽을 수 있는 일반 텍스트로 답해."
    private val item = Regex("^([1-5])\\. (.+)$")
    private val markers = mapOf("선택지:" to EdithDialogueKind.CHOICES, "입력 항목:" to EdithDialogueKind.FORM,
        "비교 항목:" to EdithDialogueKind.COMPARE)

    fun request(question: String): String? {
        val clean = question.trim()
        return if (clean.isBlank() || clean.length > 2000 || FORMAT in clean || LEGACY_FORMAT in clean) null else clean + FORMAT
    }

    private fun safeLabel(value: String, limit: Int) = value.isNotBlank() && value.length <= limit &&
        value.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() || it == '\u0060' }

    fun parseSurface(question: String, answer: String): EdithDialogueSurface? {
        val legacy = question.endsWith(LEGACY_FORMAT)
        if ((!legacy && !question.endsWith(FORMAT)) || answer.length > 16000) return null
        val lines = answer.trimEnd().lines()
        val start = lines.indexOfLast { it.trim() in markers }
        if (start < 0) return null
        val kind = markers.getValue(lines[start].trim())
        if (legacy && kind != EdithDialogueKind.CHOICES) return null
        val tail = lines.drop(start + 1).filter { it.isNotBlank() }
        if (tail.size !in (if (kind == EdithDialogueKind.FORM) 1 else 2)..5) return null
        val result = ArrayList<EdithDialogueItem>(tail.size)
        tail.forEachIndexed { index, line ->
            val match = item.matchEntire(line.trim()) ?: return null
            if (match.groupValues[1].toInt() != index + 1) return null
            val raw = match.groupValues[2].trim()
            val parts = raw.split('|')
            if (kind == EdithDialogueKind.COMPARE && parts.size != 2) return null
            if (kind != EdithDialogueKind.COMPARE && parts.size != 1) return null
            val label = parts[0].trim()
            val detail = if (kind == EdithDialogueKind.COMPARE) parts[1].trim() else ""
            if (!safeLabel(label, 100) || result.any { it.label == label } ||
                (kind == EdithDialogueKind.COMPARE && !safeLabel(detail, 240))) return null
            result.add(EdithDialogueItem(label, detail))
        }
        return EdithDialogueSurface(kind, result)
    }

    private fun original(question: String) = question.removeSuffix(FORMAT).removeSuffix(LEGACY_FORMAT).trim()

    fun followUp(question: String, label: String): String =
        "앞선 질문: " + original(question) + "\n선택한 항목: " + label + "\n이 선택에 관해 설명을 이어가 줘."

    fun formFollowUp(question: String, fields: List<EdithDialogueItem>, values: Map<String, String>): String? {
        val expected = fields.indices.map { "field_$it" }.toSet()
        if (fields.size !in 1..5 || values.keys != expected ||
            values.values.any { it.length > 500 || it.isBlank() }) return null
        return buildString {
            append("앞선 질문: ").append(original(question)).append("\n입력한 참고 정보:")
            fields.forEachIndexed { index, field ->
                append("\n").append(field.label).append(": ").append(values.getValue("field_$index"))
            }
            append("\n이 정보를 참고하여 답변을 이어가 줘.")
        }
    }
}

private data class EdithChoiceOption<T : Any>(
    val id: T,
    val title: String,
    val detail: String,
)

private data class EdithChoiceSurface<T : Any>(
    val surfaceId: String,
    val title: String,
    val options: List<EdithChoiceOption<T>>,
    val cancelLabel: String,
    val kind: EdithChoiceKind = EdithChoiceKind.NAVIGATION,
)

private data class EdithChoiceEvent<T : Any>(
    val surfaceId: String,
    val action: EdithChoiceAction,
    val optionId: T? = null,
)

// A2UI 1.0 basic catalog subset. Only local projections of tool results or
// bounded display-only model choices enter this processor; no arbitrary model JSON.
// No dynamic code, external resources, function calls or tool authority.
private const val EDITH_A2UI_CATALOG = "https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json"

private fun edithA2uiMessage(name: String, payload: JSONObject) =
    JSONObject().put("version", "1.0").put(name, payload)

private fun edithA2uiBinding(path: String) = JSONObject().put("@path", "/$path")

private data class EdithA2uiSnapshot(
    val surfaceId: String,
    val components: Map<String, JSONObject> = emptyMap(),
    val data: Map<String, String> = emptyMap(),
) {
    // Flat scalar data bindings are sufficient for this trusted choice surface.
    fun resolve(value: Any?): String? = when (value) {
        is String -> value
        is JSONObject -> if (value.length() == 1) {
            val path = value.opt("@path") as? String
            if (path != null && path.startsWith("/")) data[path.substring(1)] else null
        } else null
        else -> null
    }

    fun update(message: JSONObject): EdithA2uiSnapshot {
        require(message.optString("version") == "1.0" && message.length() == 2)
        if (message.has("updateComponents")) {
            val body = message.getJSONObject("updateComponents")
            require(body.getString("surfaceId") == surfaceId)
            val updates = body.getJSONArray("components")
            val next = components.toMutableMap()
            for (i in 0 until updates.length()) {
                val node = updates.getJSONObject(i)
                require(node.getString("component") in setOf("Column", "Text", "Button", "TextField"))
                next[node.getString("id")] = node
            }
            return copy(components = next.toMap())
        }
        val body = message.getJSONObject("updateDataModel")
        require(body.getString("surfaceId") == surfaceId)
        val path = body.getString("path")
        require(path.startsWith("/") && path.length > 1 && '/' !in path.substring(1))
        val field = path.substring(1)
        return if (body.isNull("value")) copy(data = data - field)
        else copy(data = data + (field to body.getString("value")))
    }

    fun action(componentId: String): JSONObject? {
        val node = components[componentId] ?: return null
        if (node.optString("component") != "Button") return null
        val event = node.optJSONObject("action")?.optJSONObject("event") ?: return null
        val name = event.optString("name")
        if (name !in setOf("submit_dialogue_form", "dismiss_dialogue_form") &&
            EdithChoiceKind.entries.none { name == it.selectEvent || name == it.cancelEvent }) return null
        val context = JSONObject()
        val bindings = event.optJSONObject("context") ?: JSONObject()
        val keys = bindings.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            context.put(key, resolve(bindings.opt(key)) ?: return null)
        }
        return edithA2uiMessage("action", JSONObject()
            .put("name", name).put("surfaceId", surfaceId)
            .put("sourceComponentId", componentId)
            .put("timestamp", java.time.Instant.now().toString())
            .put("context", context))
    }

    companion object {
        fun create(message: JSONObject): EdithA2uiSnapshot {
            require(message.optString("version") == "1.0" && message.length() == 2)
            val body = message.getJSONObject("createSurface")
            require(body.getString("catalogId") == EDITH_A2UI_CATALOG)
            return EdithA2uiSnapshot(body.getString("surfaceId"))
        }
    }
}

private data class EdithA2uiProjection<T : Any>(
    val surfaceId: String,
    val options: Map<String, EdithChoiceOption<T>>,
    val layout: List<String>,
    val duplicateIds: Boolean,
    val values: Map<String, String>,
    val kind: EdithChoiceKind,
) {
    fun initial(): EdithA2uiSnapshot {
        var snapshot = EdithA2uiSnapshot.create(edithA2uiMessage("createSurface", JSONObject()
            .put("surfaceId", surfaceId).put("catalogId", EDITH_A2UI_CATALOG)))
        val nodes = JSONArray()
        val children = JSONArray().put("heading")
        fun node(id: String, type: String) = JSONObject().put("id", id).put("component", type)
        fun boundText(id: String, field: String, variant: String? = null) {
            val text = node(id, "Text").put("text", edithA2uiBinding(field))
            if (variant != null) text.put("variant", variant)
            nodes.put(text)
        }
        fun button(id: String, child: String, name: String, context: JSONObject) {
            nodes.put(node(id, "Button").put("child", child).put("action",
                JSONObject().put("event", JSONObject().put("name", name).put("context", context))))
        }
        boundText("heading", "title", "h3")
        layout.forEach { id ->
            children.put(id)
            boundText("${id}_label", "${id}_title")
            boundText("${id}_detail", "${id}_detail", "caption")
            nodes.put(node("${id}_body", "Column")
                .put("children", JSONArray().put("${id}_label").put("${id}_detail")))
            button(id, "${id}_body", kind.selectEvent,
                JSONObject().put("optionId", edithA2uiBinding("${id}_option")))
        }
        if (duplicateIds) {
            children.put("duplicate_notice")
            nodes.put(node("duplicate_notice", "Text").put("text", "중복된 선택지는 사용할 수 없습니다."))
        }
        children.put("cancel")
        boundText("cancel_label", "cancelLabel")
        button("cancel", "cancel_label", kind.cancelEvent, JSONObject())
        nodes.put(node("root", "Column").put("children", children))
        snapshot = snapshot.update(edithA2uiMessage("updateComponents", JSONObject()
            .put("surfaceId", surfaceId).put("components", nodes)))
        return patch(snapshot)
    }

    // Only changed bindings are emitted. Layout is retained while IDs/order stay
    // the same. No model request is necessary when a tool changes a data field.
    fun patch(previous: EdithA2uiSnapshot): EdithA2uiSnapshot {
        var next = previous
        values.forEach { (field, value) ->
            if (next.data[field] != value) {
                next = next.update(edithA2uiMessage("updateDataModel", JSONObject()
                    .put("surfaceId", surfaceId).put("path", "/$field").put("value", value)))
            }
        }
        return next
    }
}

private fun <T : Any> EdithChoiceSurface<T>.a2uiProjection(): EdithA2uiProjection<T> {
    // Hex produces stable identifier-safe keys without hashing/collision risk.
    fun keyFor(id: T) = "option_" + id.toString().toByteArray(Charsets.UTF_8)
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    val groups = options.groupBy { keyFor(it.id) }
    val unique = linkedMapOf<String, EdithChoiceOption<T>>()
    val values = linkedMapOf("title" to title, "cancelLabel" to cancelLabel)
    options.forEachIndexed { index, option ->
        val id = keyFor(option.id)
        if (groups[id]?.size == 1) {
            unique[id] = option
            values["${id}_title"] = "${index + 1}. ${option.title}"
            values["${id}_detail"] = option.detail
            values["${id}_option"] = option.id.toString()
        }
    }
    return EdithA2uiProjection(surfaceId, unique.toMap(), unique.keys.toList(),
        unique.size != options.size, values.toMap(), kind)
}

@Composable
private fun EdithA2uiNode(
    snapshot: EdithA2uiSnapshot,
    componentId: String,
    onAction: (JSONObject) -> Unit,
    depth: Int = 0,
    onEdit: ((String, String) -> Unit)? = null,
    submitEnabled: Boolean = true,
) {
    if (depth > 5) return
    val node = snapshot.components[componentId] ?: return
    when (node.optString("component")) {
        "Column" -> {
            val children = node.optJSONArray("children") ?: return
            Column(
                modifier = if (componentId == "root") Modifier.fillMaxWidth().padding(top = 8.dp) else Modifier,
                verticalArrangement = Arrangement.spacedBy(if (componentId == "root") 6.dp else 0.dp),
            ) {
                for (i in 0 until children.length()) {
                    val id = children.getString(i)
                    key(id) { EdithA2uiNode(snapshot, id, onAction, depth + 1, onEdit, submitEnabled) }
                }
            }
        }
        "Text" -> {
            val text = snapshot.resolve(node.opt("text")) ?: return
            if (text.isNotBlank()) {
                if (componentId == "duplicate_notice") {
                    OpticalStateLine(text, OpticalStatusTone.ACTION)
                } else when (node.optString("variant")) {
                    "h3" -> Text(text, style = MaterialTheme.typography.titleSmall)
                    "caption" -> Text(text, style = MaterialTheme.typography.bodySmall)
                    else -> Text(text)
                }
            }
        }
        "TextField" -> {
            val binding = node.optJSONObject("value")?.optString("@path") ?: return
            val field = binding.removePrefix("/")
            if (onEdit == null || !binding.startsWith("/") || field !in snapshot.data) return
            val label = snapshot.resolve(node.opt("label")) ?: return
            OpticalOutlinedField(snapshot.data.getValue(field), { value ->
                if (value.length <= 500) onEdit(field, value)
            }, label = label, modifier = Modifier.fillMaxWidth(), maxLines = 4)
        }
        "Button" -> {
            val child = node.optString("child")
            val click: () -> Unit = { snapshot.action(componentId)?.let(onAction); Unit }
            if (componentId == "cancel") {
                TextButton(onClick = click) { EdithA2uiNode(snapshot, child, onAction, depth + 1, onEdit, submitEnabled) }
            } else {
                ToolOutlinedButton(onClick = click, enabled = componentId != "submit" || submitEnabled, modifier = Modifier.fillMaxWidth()) {
                    EdithA2uiNode(snapshot, child, onAction, depth + 1, onEdit, submitEnabled)
                }
            }
        }
    }
}

@Composable
private fun <T : Any> EdithAgentChoiceSurface(
    surface: EdithChoiceSurface<T>,
    onAction: (EdithChoiceEvent<T>) -> Unit,
) {
    val projection = remember(surface) { surface.a2uiProjection() }
    val latestProjection by rememberUpdatedState(projection)
    val latestAction by rememberUpdatedState(onAction)
    var snapshot by remember(projection.surfaceId, projection.layout, projection.duplicateIds, projection.kind) {
        mutableStateOf(projection.initial())
    }
    LaunchedEffect(projection.values) {
        snapshot = projection.patch(snapshot)
    }
    val rendered = snapshot
    key(surface.surfaceId) {
        EdithA2uiNode(rendered, "root", { envelope ->
            val active = latestProjection
            // An event from a previous layout or data revision must never be
            // reinterpreted as the user's selection of a newly displayed item.
            if (active.surfaceId == rendered.surfaceId &&
                active.layout == projection.layout && active.duplicateIds == projection.duplicateIds &&
                active.kind == projection.kind &&
                active.values == rendered.data) {
                val action = envelope.getJSONObject("action")
                if (action.optString("surfaceId") == active.surfaceId) {
                    val component = action.optString("sourceComponentId")
                    when (action.optString("name")) {
                        active.kind.selectEvent -> active.options[component]?.let { option ->
                            if (action.getJSONObject("context").optString("optionId") == option.id.toString()) {
                                latestAction(EdithChoiceEvent(active.surfaceId, EdithChoiceAction.SELECT, option.id))
                            }
                        }
                        active.kind.cancelEvent -> if (component == "cancel") {
                            latestAction(EdithChoiceEvent(active.surfaceId, EdithChoiceAction.CANCEL))
                        }
                    }
                }
            }
        })
    }
}


// Trusted local projection of the model's bounded field labels, not model UI JSON.
// TextField edits are renderer-owned; only explicit draft creation resolves them.
private fun edithFormSnapshot(surfaceId: String, fields: List<EdithDialogueItem>): EdithA2uiSnapshot {
    val nodes = JSONArray()
    val children = JSONArray().put("heading").put("privacy")
    fun node(id: String, kind: String) = JSONObject().put("id", id).put("component", kind)
    nodes.put(node("heading", "Text").put("text", "추가 정보 입력").put("variant", "h3"))
    nodes.put(node("privacy", "Text").put("text", "보낼 정보만 입력하세요. 비밀번호·인증번호 등 비밀정보는 입력하지 마세요.").put("variant", "caption"))
    val context = JSONObject()
    fields.forEachIndexed { index, field ->
        val id = "field_$index"
        children.put(id)
        nodes.put(node(id, "TextField").put("label", field.label)
            .put("value", edithA2uiBinding(id)).put("variant", "shortText"))
        context.put(id, edithA2uiBinding(id))
    }
    fun button(id: String, label: String, event: String, bindings: JSONObject) {
        children.put(id)
        nodes.put(node(id + "_label", "Text").put("text", label))
        nodes.put(node(id, "Button").put("child", id + "_label").put("action",
            JSONObject().put("event", JSONObject().put("name", event).put("context", bindings))))
    }
    button("submit", "질문 초안 작성", "submit_dialogue_form", context)
    button("cancel", "입력 취소", "dismiss_dialogue_form", JSONObject())
    nodes.put(node("root", "Column").put("children", children))
    var snapshot = EdithA2uiSnapshot.create(edithA2uiMessage("createSurface", JSONObject()
        .put("surfaceId", surfaceId).put("catalogId", EDITH_A2UI_CATALOG)))
        .update(edithA2uiMessage("updateComponents", JSONObject()
            .put("surfaceId", surfaceId).put("components", nodes)))
    fields.indices.forEach { index ->
        snapshot = snapshot.update(edithA2uiMessage("updateDataModel", JSONObject()
            .put("surfaceId", surfaceId).put("path", "/field_$index").put("value", "")))
    }
    return snapshot
}

@Composable
private fun EdithAgentFormSurface(
    surfaceId: String,
    fields: List<EdithDialogueItem>,
    values: Map<String, String>,
    onEdit: (String, String) -> Unit,
    onCancel: () -> Unit,
    onSubmit: (Map<String, String>) -> Unit,
) {
    val base = remember(surfaceId, fields) { edithFormSnapshot(surfaceId, fields) }
    val rendered = remember(base, values) {
        values.entries.fold(base) { snapshot, (field, value) ->
            if (field !in base.data || snapshot.data[field] == value) snapshot else
                snapshot.update(edithA2uiMessage("updateDataModel", JSONObject()
                    .put("surfaceId", surfaceId).put("path", "/$field").put("value", value)))
        }
    }
    val latestRendered by rememberUpdatedState(rendered)
    val latestEdit by rememberUpdatedState(onEdit)
    val latestCancel by rememberUpdatedState(onCancel)
    val latestSubmit by rememberUpdatedState(onSubmit)
    key(surfaceId) {
        EdithA2uiNode(rendered, "root", { envelope ->
            val current = latestRendered
            if (current.surfaceId == rendered.surfaceId && current.data == rendered.data) {
                val action = envelope.getJSONObject("action")
                if (action.optString("surfaceId") == current.surfaceId) {
                    val component = action.optString("sourceComponentId")
                    when (action.optString("name")) {
                        "dismiss_dialogue_form" -> if (component == "cancel") latestCancel()
                        "submit_dialogue_form" -> if (component == "submit" && current.data.values.all { it.isNotBlank() }) {
                            val context = action.getJSONObject("context")
                            val bound = current.data.keys.associateWith { context.getString(it) }
                            if (bound == current.data) latestSubmit(bound)
                        }
                    }
                }
            }
        }, onEdit = { field, value ->
            if (latestRendered.surfaceId == rendered.surfaceId && field in latestRendered.data) latestEdit(field, value)
        }, submitEnabled = rendered.data.values.all { it.isNotBlank() })
    }
}
