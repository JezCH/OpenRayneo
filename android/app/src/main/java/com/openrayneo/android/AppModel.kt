// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.app.NotificationManager
import android.content.*
import android.content.pm.PackageManager
import android.os.IBinder
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import org.json.JSONObject

internal data class ChatRecord(val question: String, val answer: String)
internal data class SelectedContact(val name: String, val uri: String)

internal data class CompanionState(
    val available: Boolean = false,
    val foregroundService: Boolean = false,
    val timerRunning: Boolean = false,
    val stopwatchRunning: Boolean = false,
    val glasses: GlassesState = GlassesState(),
    val conversation: ConversationState = ConversationState(),
    val alwaysOnResumePending: Boolean = false,
    val focusMode: Boolean = false,
    val appNotificationsEnabled: Boolean = true,
    val deviceSettings: DeviceSettingsState = DeviceSettingsState(),
    val content: CompanionContentState = CompanionContentState(),
    val teleprompter: TeleprompterState = TeleprompterState(),
    val agentServer: AgentServerState = AgentServerState(),
    val agentProbe: AgentProbePolicy.State = AgentProbePolicy.State(),
    val recordSync: AgentServerState = AgentServerState(notice = "근거리 동기화가 꺼져 있음"),
    val migration: MigrationState = MigrationState(),
    val phoneEphemeral: Boolean = false,
    val phoneMemoryBound: Boolean = false,
    val phoneMemoryAttachment: MemoryAttachmentTrace? = null,
    val phoneSharedTurn: ChatContinuity.Turn? = null,
    val chatContinuity: ChatContinuity.State = ChatContinuity.State(),
    val chatContinuityError: String = "",
    val chatContinuityBusy: Boolean = false,
    val developmentReportRequest: String? = null,
    /** A11: what the last open of the Agent outbox had to set aside or retry. */
    val outboxRecovery: RelayOutboxRecovery = RelayOutboxRecovery(),
    val nativeWakeAvailable: Boolean = false,
    val nativeWakeObserved: Boolean = false,
    val unclaimedPeerVoiceExitOffer: String? = null,
    val devices: List<RayneoConnection.Device> = emptyList(),
    val navigationEntries: List<NavigationFeed.Entry> = emptyList(),
    val navigationEvidence: List<NavigationFeed.SourceEvidence> = emptyList(),
    val navigationSwitchPending: Boolean = false,
    val navigationSwitchStatus: String = "",
    val nativeNavigationReadiness: String = "",
    val nativePresetStatus: String = "",
    val nativePresetPending: Boolean = false,
    val nativePresetHandoffEnabled: Boolean = false,
    val nativePresetCanSync: Boolean = false,
    val nativePresetConsentEpoch: String = "",
    val nativePresetSyncedRevision: Int? = null,
    val nativeStartTestStatus: String = "",
    val nativeStartTestCanRun: Boolean = false,
    val nativeRouteCanPrepare: Boolean = false,
    val nativeStartTestPending: Boolean = false,
    /** A pending start that already owns the route, unlike the read-only capability wait. */
    val nativeRoutePending: Boolean = false,
    val nativeCandidateProvider: String = "",
    val kakaoCandidateToken: String = "",
    val phoneNavigationCandidateToken: String = "",
    val phoneNavigationCandidateTurn: Int? = null,
    val phoneNavigationPending: Boolean = false,
    val kakaoCandidates: List<KakaoWalkingRoute.Candidate> = emptyList(),
    val navigationStatus: String = "네이버지도에서 길 안내를 시작하세요",
    val notificationConnected: Boolean = false,
    val phoneQuestion: String = "",
    val phoneAnswer: String = "",
    val phoneRunning: Boolean = false,
    val phoneToolTurnStatus: String? = null,
    val voiceAiPending: Boolean = false,
    val assistantQuestion: AssistantQuestionState? = null,
    val assistantToolBlock: String = "",
    val phoneStatus: String = "모델을 설정하면 대화를 시작할 수 있습니다",
    val computerQuestion: String = "",
    val computerAnswer: String = "",
    val computerRunning: Boolean = false,
    val computerStatus: String = "컴퓨터가 아직 연결되지 않음",
    val computerConnected: Boolean = false,
    val approvals: List<CodexClient.Request> = emptyList(),
    val agentReviews: List<LocalAgentServer.Review> = emptyList(),
    val agentReceipts: List<LocalAgentServer.Receipt> = emptyList(),
    val logs: List<String> = emptyList(),
    val activeLinkTrial: String? = null,
    val audioLevels: PromptAudio.State = PromptAudio.State(),
    val captureTimingStatus: String = "기록 시작 후 측정",
    val mediaCaption: MediaCaptionState = MediaCaptionState(),
    val mediaAsrStatus: String = "",
    val mediaFinalCount: Long = 0,
    val mediaTranslation: LocalMediaTranslationState = LocalMediaTranslationState(),
    val translationActive: Boolean = false,
    val captionActive: Boolean = false,
    val automaticKoreanCaptions: Boolean = false,
    val captionStatus: String = "실시간 자막 꺼짐",
    val translationStatus: String = "실시간 번역 꺼짐",
    val offlineReady: Boolean = false,
    val offlinePreparing: Boolean = false,
    val offlineStatus: String = "번역 모델 준비 필요",
    val speechPlaying: Boolean = false,
    val speechStatus: String = "음성 출력 대기",
    val wakeActive: Boolean = false,
    val wakePending: Boolean = false,
    val wakeResult: String = "한국어 호출 대기 꺼짐",
    val ambientWakeStatus: String = "호출 대기",
    val nativeWakeStatus: String = "아직 안경 깨우기 이벤트 없음",
    val hostVisibilityStatus: String = "연결 후 전송 대기",
    val recordingVisibilityStatus: String = "연결 후 전송 대기",
    val capabilityStatus: String = "협상 요청 미수신",
    val notificationReadStatus: String = "알림 리스너 서비스 대기 중",
    val notificationSnapshotAt: Long = 0,
    val notificationReadPhase: NotificationReadPhase = NotificationReadPhase.DISCONNECTED,
    val speechEngineStarted: Boolean = false,
    val unifiedCaptionActive: Boolean = false,
    val unifiedCaptionDetail: String = "",
) {
    // Derived UI facts: no new persisted or independently mutable state.
    val hasFullLink get() = available && glasses.link.phase == LinkPhase.FULL && !glasses.disconnecting
    val linkRecoveryInProgress get() = available && (glasses.link.reconnectWaiting || glasses.disconnecting ||
        glasses.link.phase in setOf(LinkPhase.BLE_ONLY, LinkPhase.CONNECTING, LinkPhase.SCANNING, LinkPhase.RETRY_WAIT, LinkPhase.CLOSING))
    val recordingActive get() = conversation.running || conversation.stopping || alwaysOnResumePending
    val aiApprovalCount get() = approvals.size + agentReviews.size
    val aiActiveToolCount get() = agentReceipts.count { it.kind == AiWorkQueuePolicy.Kind.ACTIVE }
    val aiAttentionCount get() = agentReceipts.count { it.kind == AiWorkQueuePolicy.Kind.ATTENTION }
    val aiHasWorkAttention get() = available && (aiApprovalCount > 0 || aiActiveToolCount > 0 || aiAttentionCount > 0)
    val aiQuestionStatus get() = SystemStatusPolicy.aiQuestion(available, assistantQuestion?.fromVoice, phoneRunning, voiceAiPending)
    val aiLiveStatuses get() = SystemStatusPolicy.aiActivities(available, aiQuestionStatus, aiApprovalCount,
        aiActiveToolCount, aiAttentionCount, computerRunning)
    val realtimeCaptionActive get() = translationActive && !wakeActive
    val playbackObservation get() = SystemStatusPolicy.playback(mediaCaption.phase.name, mediaCaption.samples.toLong(), mediaCaption.heardNonzero)
    val captionNeedsAudioCheck get() = available && realtimeCaptionActive && !unifiedCaptionActive && mediaCaption.busy &&
        SystemStatusPolicy.playbackNeedsCheck(playbackObservation, mediaCaption.samples.toLong())
    val captionStopEnabled get() = available && realtimeCaptionActive && (unifiedCaptionActive || mediaCaption.phase != MediaCapturePhase.STOPPING)
    val captionStopLabel get() = if (!unifiedCaptionActive && mediaCaption.phase == MediaCapturePhase.STOPPING) "자막 종료 중…" else "실시간 자막 종료"
    val realtimeCaptionLabel get() = "실시간 자막 · " + when {
        unifiedCaptionActive && glasses.session?.nativePaused == true -> "일시정지"
        unifiedCaptionActive -> "자동 입력"
        mediaCaption.busy -> playbackObservation.status.label
        glasses.session?.nativePaused == true -> "일시정지"
        automaticKoreanCaptions -> "주변 대화 한국어 자동 번역"
        captionActive -> "주변 대화 원문"
        else -> "주변 대화 번역"
    }
    val realtimeCaptionStatus: SystemStatusPolicy.Status get() {
        return when {
            !available -> SystemStatusPolicy.Status(SystemStatusPolicy.Phase.UNKNOWN, "미확인")
            unifiedCaptionActive && glasses.session?.nativePaused == true -> SystemStatusPolicy.Status(SystemStatusPolicy.Phase.WAITING, "일시정지")
            unifiedCaptionActive -> SystemStatusPolicy.Status(SystemStatusPolicy.Phase.ACTIVE, "자막 세션 작동 중")
            // Capture startup/shutdown can precede or outlive translator.active.
            mediaCaption.phase == MediaCapturePhase.STARTING || mediaCaption.phase == MediaCapturePhase.STOPPING -> playbackObservation.status
            realtimeCaptionActive && mediaCaption.busy -> playbackObservation.status
            realtimeCaptionActive && glasses.session?.nativePaused == true -> SystemStatusPolicy.Status(SystemStatusPolicy.Phase.WAITING, "일시정지")
            realtimeCaptionActive -> SystemStatusPolicy.Status(SystemStatusPolicy.Phase.ACTIVE, "자막 세션 작동 중")
            mediaTranslation.preparing || offlinePreparing -> SystemStatusPolicy.Status(SystemStatusPolicy.Phase.BUSY, "준비 중")
            mediaCaption.phase == MediaCapturePhase.ERROR -> SystemStatusPolicy.Status(SystemStatusPolicy.Phase.ERROR, "최근 재생음 오류")
            else -> SystemStatusPolicy.Status(SystemStatusPolicy.Phase.OFF, "꺼짐")
        }
    }
    val captionWorkspace get() = if (!unifiedCaptionActive && (mediaCaption.busy || realtimeCaptionStatus.phase == SystemStatusPolicy.Phase.ERROR)) "caption-media-start" else "captions"

    // Existing conservative Home recording guards, paired with the actual
    // workspace that can resolve them instead of sending every conflict to Memory.
    val recordingConflictRoute: String? get() = when {
        recordingActive -> "records"
        wakeActive || wakePending || nativeWakeAvailable -> "korean-wake"
        translationActive || captionActive || mediaCaption.busy -> captionWorkspace
        teleprompter.active != null || teleprompter.busy -> "teleprompter"
        glasses.navigation.enabled -> "navigation"
        phoneRunning || computerRunning -> "ai"
        migration.busy -> "record-migration"
        mediaTranslation.preparing || offlinePreparing -> "captions"
        speechPlaying || glasses.session != null || glasses.intent != DisplayIntent.Idle -> "display-controls"
        else -> null
    }
}

internal class AppModel(application: Application) : AndroidViewModel(application) {
    private val context = application
    fun phoneNotificationSetup() = PhoneNotificationForwarding.setup(context)
    private val preferences = context.getSharedPreferences("companion_ui", Context.MODE_PRIVATE)
    private val settings = AppSettings(context)
    val updateCheck = AppUpdateCheck(context)
    var subscriptionInfo by mutableStateOf(ChatGptSubscription.status())
        private set
    var subscriptionBusy by mutableStateOf(false)
        private set
    var subscriptionSigningIn by mutableStateOf(false)
        private set
    @Volatile private var subscriptionCancelRequested = false
    private val subscriptionWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    @SuppressLint(
        "StaticFieldLeak"
    ) // Application-bound service; the binding and observer are released in onCleared.
    private var bridge: BridgeService? = null
    private var bound = false
    @Volatile private var hostVisible = false
    fun setHostVisible(visible: Boolean) {
        hostVisible = visible
        if (!visible) stopOfflineTracking()
        bridge?.setHostVisible(visible)
    }
    // Android onPause does not imply invisibility (e.g. multi-window or a
    // permission dialog). Keep the protocol's resumed flag independent.
    var opticalArtworkVisible by mutableStateOf(false)
        private set
    // Keep the main-branch observer contract on the same visibility state.
    private val uiVisible: Boolean get() = opticalArtworkVisible
    fun setUiVisible(visible: Boolean) {
        opticalArtworkVisible = visible
        if (visible) refresh()
    }

    /** Renew a short presentation-analysis lease on the existing decoder only. */
    internal fun precisionAudioSnapshot(session: Long): PromptAudio.State? =
        if (opticalArtworkVisible) bridge?.precisionAudioLevels(session) else null
    var state by mutableStateOf(CompanionState())
        private set
    var replyCoachChoice by mutableStateOf<ReplyCoachPolicy.ChoiceView?>(null)
        private set

    var config by mutableStateOf(JSONObject())
        private set

    // The recording controller's modelReady is speaker processing initialization, not ASR.
    val speechConfigured: Boolean get() = SpeechRounds.ready(context, config)
    val mobileModelConfigured: Boolean get() = AiModelSelection.endpoint(config) != null

    val aiLegacy get() = AiModelSelection.legacy(config)
    val aiConfigured get() = if (aiLegacy) state.agentServer.enabled else AiModelSelection.direct(config) != null
    val aiReady get() = aiConfigured && (!aiLegacy || state.agentServer.pollRecent)
    val aiStatus get() = if (aiLegacy) state.agentServer.receiverStatus
        else if (AiModelSelection.disabled(config)) "선택 AI 중지됨 · 모델을 다시 선택하세요"
        else AiModelSelection.label(config) + if (aiConfigured) " · 설정됨 (응답 확인 별도)" else " · 연결 필요"
    val aiSwitchAllowed get() = !subscriptionBusy && !state.conversation.running && !state.conversation.stopping &&
        !state.conversation.summarizing && !state.translationActive && !state.wakeActive && !state.wakePending &&
        !state.phoneRunning && !state.computerRunning && !state.migration.busy &&
        !state.teleprompter.busy && state.teleprompter.active == null
    fun selectAiModel(id: String, profile: AiModelSelection.Profile? = null, modelIds: List<String>? = null,
        expectedSettings: Pair<String, String> = AiModelSelection.settingsSnapshot(config)): Boolean {
        var saved = false
        attempt {
            check(aiSwitchAllowed && bridge?.canSwitchAiModel() == true) {
                "진행 중인 AI·기록·번역 작업을 종료한 뒤 모델을 바꾸세요. 기존 기록은 유지됩니다."
            }
            val current = settings.read()
            check(AiModelSelection.settingsSnapshot(current) == expectedSettings) { "AI 설정이 변경되었습니다. 다시 열어 확인하세요." }
            require(profile == null || profile.id == id && id != AiModelSelection.DISABLED)
            val values = mutableMapOf(AiModelSelection.KEY to id)
            if (profile != null) values[AiModelSelection.PROFILES] = AiModelSelection.withProfile(current, profile, modelIds)
            val proposed = JSONObject(current.toString())
            values.forEach { (k,v) -> proposed.put(k,v) }
            require(id in setOf(AiModelSelection.LEGACY, AiModelSelection.DISABLED) || AiModelSelection.direct(proposed) != null) {
                "선택 모델 연결 정보가 준비되지 않았습니다"
            }
            commitConfig(values, expectedSettings)
            saved = true
        }
        return saved
    }

    fun removeApiProvider(id: String, expectedSettings: Pair<String, String>): Boolean {
        var saved = false
        attempt {
            check(aiSwitchAllowed && bridge?.canSwitchAiModel() == true) { "진행 중인 AI·기록·번역 작업을 종료하세요." }
            val current = settings.read()
            check(AiModelSelection.settingsSnapshot(current) == expectedSettings) { "AI 설정이 변경되었습니다. 다시 열어 확인하세요." }
            commitConfig(AiModelSelection.removal(current, id), expectedSettings)
            saved = true
        }
        return saved
    }

    fun connectSubscription() = subscriptionAction("ChatGPT 구독 인증", signingIn = true) {
        ChatGptSubscription.initialize(context)
        ChatGptSubscription.signIn { url ->
            main.post {
                if (subscriptionCancelRequested) { ChatGptSubscription.cancelSignIn(); return@post }
                runCatching {
                    context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure { ChatGptSubscription.cancelSignIn() }
            }
        }
        "ChatGPT 구독 인증 및 모델 목록 확인 완료 · 모델을 선택하세요"
    }
    fun cancelSubscription() { subscriptionCancelRequested = true; ChatGptSubscription.cancelSignIn() }
    fun refreshSubscriptionModels() = subscriptionAction("ChatGPT 모델 목록 조회") {
        ChatGptSubscription.refreshCatalog(); "ChatGPT 계정의 모델 목록을 갱신했습니다"
    }
    fun disconnectSubscription() = subscriptionAction("ChatGPT 구독 연결 해제") {
        if (ChatGptSubscription.signOut()) "ChatGPT 구독 연결 해제 완료"
        else "휴대폰 인증 제거 완료 · 서버 해제 미확인, ChatGPT 설정에서 연결 해제 가능"
    }
    private fun subscriptionAction(label: String, signingIn: Boolean = false, action: () -> String) = attempt {
        check(aiSwitchAllowed && bridge?.canSwitchAiModel() == true) { "기록·AI 작업을 종료한 뒤 인증 설정을 변경하세요" }
        check(ChatGptSubscription.beginMutation()) { "ChatGPT 인증 변경 진행 중" }
        // A previous account's diagnostic must not look like evidence for changed authentication.
        if (AiModelSelection.selected(config) == AiModelSelection.CHATGPT_PLAN) bridge?.resetAgentProbe()
        subscriptionCancelRequested = false
        subscriptionSigningIn = signingIn
        subscriptionBusy = true
        try { subscriptionWorker.execute {
            val result = try { runCatching(action) } finally { ChatGptSubscription.endMutation() }
            main.post {
                subscriptionBusy = false
                subscriptionSigningIn = false
                subscriptionInfo = ChatGptSubscription.status()
                refresh()
                result.fold({ notice = it }, {
                    if (subscriptionCancelRequested) notice = "ChatGPT 로그인 취소"
                    else error = "$label 실패 · 계정 권한, 브라우저 및 인터넷 연결을 확인하세요. 기존 API 설정은 변경하지 않았습니다."
                })
            }
        } } catch (failure: Exception) {
            ChatGptSubscription.endMutation(); subscriptionBusy = false; subscriptionSigningIn = false; throw failure
        }
    }

    var error by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)
    var bluetoothAllowed by mutableStateOf(false)
        private set

    var installedMaps by mutableStateOf<Set<String>>(emptySet())
        private set
    var notificationAllowed by mutableStateOf(false)
        private set

    var backgroundNotifications by mutableStateOf(false)
        private set

    var onboarding by mutableStateOf(!preferences.getBoolean("onboardingComplete", false))
        private set

    var onboardingStep by mutableIntStateOf(preferences.getInt("onboardingStep", 0))
        private set

    var appearance by mutableStateOf(preferences.getString("appearance", "system") ?: "system")
        private set

    var deviceName by
        mutableStateOf(preferences.getString("deviceName", "RayNeo iO") ?: "RayNeo iO")
        private set

    // Explicit external text preview only; never persisted or added to AI history.
    var externalHudDraft by mutableStateOf("")
    // Session-only amount of text per page. Not a device font setting.
    var externalHudDensity by mutableStateOf(ExternalHudDensity.STANDARD)
        private set
    var externalHudIncoming by mutableStateOf<String?>(null)
    var externalHudOpen by mutableStateOf(false)
    // A one-shot foreground navigation intention, not persisted work or consent.
    var aiWorkOpenRequested by mutableStateOf(false)
    var memorySourceOpenRequested by mutableStateOf<MemoryAttachmentTrace.Source?>(null)
    var externalHudTransfer by mutableStateOf(ExternalHudTransfer())
        private set
    private var externalHudTransferSequence = 0L
    var todoHudTransfer by mutableStateOf(ExternalHudTransfer())
        private set
    var readerHudTransfer by mutableStateOf(ExternalHudTransfer())
        private set
    private var readerHudDocument by mutableStateOf<String?>(null)
    private var readerHudBody by mutableStateOf<String?>(null)
    fun readerHudMatches(id: String?, body: String, page: Int) =
        readerHudDocument == id && readerHudBody == body && readerHudTransfer.page == page
    val reviewedHudBusy: Boolean get() = externalHudTransfer.busy || todoHudTransfer.busy || readerHudTransfer.busy

    fun sendReaderHudPage(id: String, expectedText: String, page: Int) = attempt {
        check(!reviewedHudBusy) { "현재 HUD 전송 결과를 먼저 기다리세요." }
        val current = service()
        val device = checkNotNull(current.authenticatedNavigationDevice) { "안경 연결을 확인하세요." }
        val library = current.teleprompter
        val document = checkNotNull(library.state.documents.firstOrNull { it.optString("did") == id })
        check(document.getString("text") == expectedText) { "원고가 변경되었습니다. 다시 선택하세요." }
        val pages = ExternalHudText.readerPages(expectedText)
        check(TeleprompterLibrary.readerPage(document, pages.size) == page) { "현재 읽기 페이지를 다시 확인하세요." }
        val body = checkNotNull(pages.getOrNull(page))
        current.checkExternalHudReady()
        readerHudDocument = id
        readerHudBody = expectedText
        readerHudTransfer = ExternalHudTransfer(page, ExternalHudTransfer.Phase.WRITING)
        try {
            current.sendExternalHudText(body) { result ->
                val same = runCatching {
                    service() === current && current.authenticatedNavigationDevice == device &&
                        library.state.documents.any { it.optString("did") == id && it.optString("text") == expectedText }
                }.getOrDefault(false)
                readerHudTransfer = readerHudTransfer.complete(result.isSuccess && same)
            }
        } catch (failure: Exception) {
            readerHudTransfer = readerHudTransfer.complete(false)
            throw failure
        }
    }

    var todoHudDisplay by mutableStateOf(TodoHudPages.Display(
        mode = runCatching { TodoHudPages.Mode.valueOf(preferences.getString("todoHudMode", "PAGED").orEmpty()) }
            .getOrDefault(TodoHudPages.Mode.PAGED),
        rows = preferences.getInt("todoHudRows", 3).coerceIn(2, 10),
        pushOnPage = preferences.getBoolean("todoHudPushOnPage", false),
        focusRows = preferences.getInt("todoHudFocusRows", 1).coerceIn(1, 3)
    ))
        private set
    fun updateTodoHudDisplay(value: TodoHudPages.Display) {
        val safe = value.copy(rows = value.rows.coerceIn(2, 10), focusRows = value.focusRows.coerceIn(1, 3))
        todoHudDisplay = safe
        preferences.edit().putString("todoHudMode", safe.mode.name).putInt("todoHudRows", safe.rows)
            .putBoolean("todoHudPushOnPage", safe.pushOnPage).putInt("todoHudFocusRows", safe.focusRows).apply()
    }

    // The checklist owns its reviewed pages; never overwrite a user's external text draft.
    fun sendTodoHudPage(page: Int, text: String, device: String, owner: CompanionContent,
                        revision: Long, reviewed: List<TodoHudItem>, display: TodoHudPages.Display = TodoHudPages.Display()) = attempt {
        check(!reviewedHudBusy) { "현재 HUD 전송 결과를 먼저 기다리세요." }
        todoHudTransfer = ExternalHudTransfer()
        require(ExternalHudText.validPage(text) && TodoHudPages.build(reviewed, display).getOrNull(page)?.text == text) { "검토한 할 일 페이지를 다시 확인하세요." }
        val current = service()
        check(current.authenticatedNavigationDevice == device) { "안경 연결이 변경되었습니다." }
        check(current.content === owner && owner.todoReviewRevision == revision && !owner.state.busy &&
            TodoHudItem.snapshot(owner.state.todos) == reviewed &&
            owner.state.todoCursor == TodoHudPages.Cursor(revision, reviewed, display.copy(pushOnPage = false), page)) { "할 일 목록 또는 페이지가 변경되었습니다. 다시 읽으세요." }
        current.checkExternalHudReady()
        todoHudTransfer = ExternalHudTransfer(page, ExternalHudTransfer.Phase.WRITING)
        try {
            current.sendExternalHudText(text) { result ->
                val sameDevice = runCatching { service() === current && current.authenticatedNavigationDevice == device && owner.todoReviewRevision == revision }.getOrDefault(false)
                todoHudTransfer = todoHudTransfer.complete(result.isSuccess && sameDevice)
            }
        } catch (failure: Exception) {
            todoHudTransfer = todoHudTransfer.complete(false)
            throw failure
        }
    }

    fun resetExternalHudTransfer() {
        check(!externalHudTransfer.busy) { "현재 텍스트 전송 결과를 먼저 기다리세요." }
        externalHudTransfer = ExternalHudTransfer()
    }

    fun changeExternalHudDensity(density: ExternalHudDensity) = attempt {
        check(externalHudIncoming == null && !reviewedHudBusy) { "현재 공유 또는 전송을 먼저 확인하세요." }
        if (density != externalHudDensity) {
            resetExternalHudTransfer()
            externalHudDensity = density
        }
    }

    fun sendExternalHudPage(review: ExternalHudPageReview) = attempt {
        check(externalHudIncoming == null && !reviewedHudBusy) { "현재 공유 또는 전송을 먼저 확인하세요." }
        val text = checkNotNull(review.verified(externalHudDraft, externalHudDensity)) {
            "텍스트 또는 페이지 분량이 변경되었습니다. 현재 미리보기를 다시 확인하세요."
        }
        val sequence = ++externalHudTransferSequence
        externalHudTransfer = ExternalHudTransfer(review.index, ExternalHudTransfer.Phase.WRITING)
        try {
            service().sendExternalHudText(text) { result ->
                if (sequence == externalHudTransferSequence) {
                    externalHudTransfer = externalHudTransfer.complete(result.isSuccess)
                }
            }
        } catch (failure: Exception) {
            if (sequence == externalHudTransferSequence) externalHudTransfer = externalHudTransfer.complete(false)
            throw failure
        }
    }
    var phoneDraft by mutableStateOf("")
    var selectedContact by mutableStateOf<SelectedContact?>(null)
    var computerDraft by mutableStateOf("")
    var phoneHistory by mutableStateOf<List<ChatRecord>>(emptyList())
        private set

    var computerHistory by mutableStateOf<List<ChatRecord>>(emptyList())
        private set

    // Form drafts survive activity recreation without writing secrets into saved instance state.
    val formDrafts = mutableStateMapOf<String, String>()
    val teleprompterDraft = TeleprompterDraft()
    val contentEditorDrafts = ContentEditorDrafts()
    private val formBaseline = mutableMapOf<String, String>()
    private var seenReplyCoachPreferenceRevision = -1L
    val recommendedPending get() = FeatureDefaults.recommendedChanges { config.optString(it) }.isNotEmpty()
    val activationChoices get() = FeatureDefaults.activationChanges { config.optString(it) }
    val recommendedEditable get() = state.available && state.recordingConflictRoute == null && !state.migration.busy
    fun applyRecommendedSettings(selected: Set<String>, expected: Map<String, String>) = attempt {
        check(recommendedEditable) { "다른 기능과 기록 이전을 종료한 후 권장 설정을 적용하세요" }
        require(selected.isNotEmpty() && selected.all { it in expected && it in FeatureDefaults.activationTargets })
        val changes = FeatureDefaults.activationTargets.filterKeys { it in selected }
        commitConfig(changes, expectedFeatureSettings = expected.filterKeys { it in selected })
    }
    fun saveVoiceDrafts(keys: List<String>) {
        val changes = FeatureDefaults.changedDrafts(keys, formBaseline, formDrafts)
        if (changes.isNotEmpty()) saveConfig(changes) else notice = "변경된 설정이 없습니다"
    }
    var wantsScan = false
    private val files = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    // Only the explicitly selected file's coordinates; no disk copy, network or GPS.
    var walkingCourse by mutableStateOf<NaverWalkingCourse.Course?>(null)
        private set
    var offlineWalkingRoute by mutableStateOf<OfflineWalkingRoute.Route?>(null)
        private set
    private val offlineRouteWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    var kakaoProviderCheckBusy by mutableStateOf(false); private set
    var kakaoProviderCheckStatus by mutableStateOf("카카오 API 독립 검증 미실행"); private set
    private var kakaoProviderCheckGeneration = 0L
    fun resetKakaoProviderCheck() {
        check(!kakaoProviderCheckBusy)
        kakaoProviderCheckStatus = "카카오 API 독립 검증 미실행 · 설정 변경"
    }
    // Explicit one-call check with the public documented example, not personal GPS.
    fun checkKakaoProvider() = attempt {
        check(!kakaoProviderCheckBusy) { "카카오 API 확인 진행 중" }
        val config = KakaoNativeRouteSettings.read(context)
        check(config.configured) { "카카오 API 키를 먼저 저장하세요." }
        val ticket = ++kakaoProviderCheckGeneration
        kakaoProviderCheckBusy = true
        kakaoProviderCheckStatus = "공식 예제 좌표로 실제 도보 경로 요청 중"
        offlineRouteWorker.execute {
            val result = runCatching {
                val route = KakaoWalkingRoute.calculate(config.key,
                    NaverWalkingCourse.Point(37.394776627382875, 127.11119669891646),
                    "37.4199323570413,127.12629039752096")
                val preview = runCatching { NativeCourseRaster.preview(route.course) }
                "카카오 실제 경로 성공 · 좌표 ${route.course.points.size}개 · 안내 ${route.turns.size}개 · PNG 생성 ${if (preview.isSuccess) "성공" else "실패"}"
            }
            main.post {
                if (ticket == kakaoProviderCheckGeneration) {
                    kakaoProviderCheckBusy = false
                    kakaoProviderCheckStatus = result.getOrElse {
                        "카카오 독립 검증 실패 · " + ((it as? KakaoWalkingRoute.Failure)?.message ?: "응답 처리 오류")
                    }
                }
            }
        }
    }
    var tmapProviderCheckBusy by mutableStateOf(false); private set
    var tmapProviderCheckStatus by mutableStateOf("TMAP API 독립 검증 미실행"); private set
    private var tmapProviderCheckGeneration = 0L
    var tmapSettingsRevision by mutableStateOf(0L); private set
    fun resetTmapProviderCheck() {
        check(!tmapProviderCheckBusy)
        ++tmapSettingsRevision
        tmapProviderCheckStatus = "TMAP API 독립 검증 미실행 · 설정 변경"
    }
    fun checkTmapProvider() = attempt {
        check(!tmapProviderCheckBusy)
        val config = TmapNativeRouteSettings.read(context)
        check(TmapWalkingRoute.validKey(config.key)) { "TMAP API 키를 먼저 저장하세요." }
        val ticket = ++tmapProviderCheckGeneration
        tmapProviderCheckBusy = true
        tmapProviderCheckStatus = "공개 장소 검색과 공식 예제 도보 경로 각각 1회 확인 중"
        offlineRouteWorker.execute {
            val poi = runCatching {
                val candidates = TmapWalkingRoute.searchCandidates(config.key,"홍대입구역")
                check(candidates.isNotEmpty()) { "목적지 결과 없음" }
                "장소 검색 성공 · 후보 ${candidates.size}개"
            }
            // Independent operations: a POI permission failure must not hide a usable coordinate route.
            val result = runCatching {
                val route = TmapWalkingRoute.calculate(config.key,
                    NaverWalkingCourse.Point(37.556770374096615,126.92365493654832),
                    NaverWalkingCourse.Point(37.55279861528311,126.92432158129688))
                val preview = runCatching { NativeCourseRaster.preview(route.course) }
                "실제 도보 경로 성공 · 좌표 ${route.course.points.size}개 · 안내 ${route.turns.size}개 · PNG 생성 ${if (preview.isSuccess) "성공" else "실패"}"
            }
            val poiStatus = poi.getOrElse { "장소 검색 실패 · " + ((it as? TmapWalkingRoute.Failure)?.message ?: "유효한 장소 결과 없음") }
            val routeStatus = result.getOrElse { "도보 경로 실패 · " + ((it as? TmapWalkingRoute.Failure)?.message ?: "응답 처리 오류") }
            main.post {
                if (ticket == tmapProviderCheckGeneration) {
                    tmapProviderCheckBusy = false
                    tmapProviderCheckStatus = "$poiStatus\n$routeStatus"
                }
            }
        }
    }
    var offlineProgress by mutableStateOf<OfflineRouteProgress.Progress?>(null)
        private set
    var offlineProgressBusy by mutableStateOf(false)
        private set
    private var offlineProgressGeneration = 0L
    var offlineTracking by mutableStateOf(false)
        private set
    var offlineLiveMini by mutableStateOf<ByteArray?>(null)
        private set
    private var offlineWatch: AutoCloseable? = null
    @Volatile private var offlineTrackingGeneration=0L
    private var previewRerouteBudget=0
    private val previewTerminal=OfflineRouteProgress.TerminalTracker()
    private var previewAnchor: OfflineRouteProgress.Anchor?=null
    private var lastPreviewFix=-1L
    var offlineRerouting by mutableStateOf(false); private set
    var offlineRerouteStatus by mutableStateOf(""); private set
    private var trackingWorkerBusy=false
    private var latestFix: OfflineRouteProgress.Fix?=null
    private var fixRevision=0L
    private var trackingExpiry: Runnable?=null
    fun stopOfflineTracking() {
        ++offlineTrackingGeneration
        runCatching { offlineWatch?.close() }
        offlineWatch=null
        offlineTracking=false
        latestFix=null
        ++fixRevision
        lastPreviewFix=-1L
        previewRerouteBudget=0
        previewTerminal.reset()
        previewAnchor=null
        offlineRerouting=false
        offlineRerouteStatus=""
        trackingExpiry?.let(main::removeCallbacks)
        trackingExpiry=null
        offlineLiveMini=null
        offlineProgress=null
    }
    fun startOfflineTracking(autoReroute: Boolean = false) = attempt {
        val route=checkNotNull(offlineWalkingRoute) { "먼저 오프라인 경로를 계산하세요." }
        check(hostVisible && !walkingCourseBusy && !offlineProgressBusy && !offlineTracking) { "현재 경로 상태를 확인하세요." }
        val ticket=++offlineTrackingGeneration
        offlineProgress=null
        offlineLiveMini=null
        offlineTracking=true
        previewRerouteBudget=if(autoReroute && route.provider=="brouter" && route.requestedEnd!=null) 1 else 0
        previewTerminal.reset()
        previewAnchor=null
        lastPreviewFix=-1L
        offlineRerouteStatus=""
        try {
            offlineWatch=OfflineRouteLocation.watch(context) { fix, sourceChanged ->
                if(ticket==offlineTrackingGeneration && offlineTracking && hostVisible) {
                    if(fix==null || sourceChanged) {
                        ++fixRevision
                        latestFix=null
                        previewAnchor=null
                        previewTerminal.reset()
                        offlineProgress=null
                        offlineLiveMini=null
                    }
                    if(fix!=null && fix.observedAtMs>lastPreviewFix) {
                        lastPreviewFix=fix.observedAtMs
                        latestFix=fix
                        offlineWalkingRoute?.let { processOfflineFix(it,ticket) }
                    }
                }
            }
        } catch(failure: Exception) {
            stopOfflineTracking()
            throw failure
        }
    }
    private fun processOfflineFix(route: OfflineWalkingRoute.Route,ticket: Long) {
        if(trackingWorkerBusy || !offlineTracking || ticket!=offlineTrackingGeneration) return
        val fix=latestFix ?: return
        val revision=fixRevision
        val anchor=previewAnchor
        latestFix=null
        trackingWorkerBusy=true
        offlineRouteWorker.execute {
            val result=runCatching {
                val assessment=OfflineRouteProgress.assess(route,fix,android.os.SystemClock.elapsedRealtime(),anchor)
                assessment to assessment.progress?.let { NativeCourseRaster.render(route.course,NativeRasterFrame.View.MINI,fix.point) }
            }.getOrNull()
            main.post {
                trackingWorkerBusy=false
                if(ticket==offlineTrackingGeneration && offlineTracking && hostVisible && offlineWalkingRoute===route) {
                    val age=android.os.SystemClock.elapsedRealtime()-fix.observedAtMs
                    val assessment=result?.first?.takeIf { revision==fixRevision && age in 0 until NativePhoneGuidance.VALID_FOR_MS }
                    val progress=assessment?.progress
                    if(progress!=null && assessment!=null && result!=null) {
                        previewAnchor=assessment.anchor
                        previewTerminal.observe(assessment,fix.observedAtMs,android.os.SystemClock.elapsedRealtime())
                        offlineProgress=progress
                        offlineLiveMini=result.second
                        if(!offlineRerouting) offlineRerouteStatus=""
                        trackingExpiry?.let(main::removeCallbacks)
                        val expiry=Runnable {
                            if(ticket==offlineTrackingGeneration && offlineProgress===progress) {
                                offlineProgress=null
                                offlineLiveMini=null
                            }
                        }
                        trackingExpiry=expiry
                        main.postDelayed(expiry,NativePhoneGuidance.VALID_FOR_MS-age)
                    } else {
                        offlineProgress=null
                        offlineLiveMini=null
                        if(assessment==null) { previewTerminal.reset(); previewAnchor=null }
                        else {
                            val terminal=previewTerminal.observe(assessment,fix.observedAtMs,android.os.SystemClock.elapsedRealtime())
                            offlineRerouteStatus=if(assessment.confidentlyOffRoute) "경로 이탈 확인 중 · 안내 보류"
                                else "경로 위 위치 미확인 · 안내 보류"
                            if(terminal==OfflineRouteProgress.Terminal.OFF_ROUTE && previewRerouteBudget>0)
                                reroutePreview(route,fix,ticket)
                        }
                    }
                }
                if(offlineTracking) offlineWalkingRoute?.let { processOfflineFix(it,offlineTrackingGeneration) }
            }
        }
    }
    /** Opt-in, foreground preview only; one replacement per preview session.
     * Never start a native session, switch provider or extend GPS freshness. */
    private fun reroutePreview(route: OfflineWalkingRoute.Route, fix: OfflineRouteProgress.Fix, ticket: Long) {
        val end=route.requestedEnd ?: return
        if(route.provider!="brouter" || previewRerouteBudget<=0 || trackingWorkerBusy ||
            !offlineTracking || !hostVisible || ticket!=offlineTrackingGeneration) return
        previewRerouteBudget--
        previewTerminal.reset()
        previewAnchor=null
        trackingWorkerBusy=true
        offlineRerouting=true
        offlineRerouteStatus="BRouter 미리보기 경로 재계산 중"
        offlineRouteWorker.execute {
            val result=runCatching {
                val age=android.os.SystemClock.elapsedRealtime()-fix.observedAtMs
                check(ticket==offlineTrackingGeneration && hostVisible && age in 0 until NativePhoneGuidance.VALID_FOR_MS)
                val updated=OfflineWalkingRoute.calculate(context,fix.point,end)
                updated to runCatching { NativeCourseRaster.preview(updated.course) }.getOrNull()
            }
            main.post {
                trackingWorkerBusy=false
                if(ticket==offlineTrackingGeneration && offlineTracking && hostVisible && offlineWalkingRoute===route) {
                    offlineRerouting=false
                    result.fold({ (updated,preview) ->
                        ++fixRevision
                        offlineWalkingRoute=updated
                        walkingCourse=updated.course
                        walkingCourseRaster=preview
                        offlineRerouteStatus="새 경로 확보 · 실제 GPS 위치 대기"
                    }, { offlineRerouteStatus="재탐색 실패 · 기존 경로 유지 · 안내 보류" })
                }
                if(offlineTracking) offlineWalkingRoute?.let { processOfflineFix(it,offlineTrackingGeneration) }
            }
        }
    }
    fun checkOfflineRoutePosition() = attempt {
        val route = checkNotNull(offlineWalkingRoute) { "먼저 오프라인 경로를 계산하세요." }
        check(hostVisible && !walkingCourseBusy && !offlineProgressBusy && !offlineTracking) { "앱 화면에서 경로 계산 종료 후 실행하세요." }
        val ticket = ++offlineProgressGeneration
        offlineProgress = null
        offlineProgressBusy = true
        offlineRouteWorker.execute {
            val progress = runCatching {
                OfflineRouteLocation.current(context)?.let {
                    OfflineRouteProgress.match(route,it,android.os.SystemClock.elapsedRealtime())
                }
            }.getOrNull()
            main.post {
                if(ticket == offlineProgressGeneration) {
                    offlineProgressBusy = false
                    if(hostVisible && offlineWalkingRoute === route && !walkingCourseBusy) {
                        offlineProgress = progress
                        if(progress == null) error = "경로 위 위치를 확인하지 못했습니다. 정확한 위치 권한, GPS 수신, 경로 이탈 여부를 확인하세요."
                    }
                }
            }
        }
    }
    var walkingCourseRaster by mutableStateOf<NativeCourseRaster.Preview?>(null)
        private set
    var walkingCourseBusy by mutableStateOf(false)
        private set
    private var walkingCourseGeneration = 0L
    var basemapAvailable by mutableStateOf(OfflineBasemap.available(context)); private set
    var basemapEnabled by mutableStateOf(OfflineBasemap.enabled(context)); private set
    var basemapBusy by mutableStateOf(false); private set
    fun selectBasemap(uri: android.net.Uri) = attempt {
        check(!basemapBusy && !state.nativeRoutePending) { "길 안내 종료 후 지도를 선택하세요." }
        basemapBusy = true
        files.execute {
            val result = runCatching { OfflineBasemap.importPack(context, uri) }
            main.post {
                basemapBusy = false
                basemapAvailable = OfflineBasemap.available(context)
                basemapEnabled = OfflineBasemap.enabled(context)
                if (result.isFailure) error = "지도 가져오기 실패 · 로컬 Mapsforge .map 파일과 저장 공간을 확인하세요."
            }
        }
    }
    fun enableBasemap(value: Boolean) = attempt {
        check(!basemapBusy && !state.nativeRoutePending) { "길 안내 종료 후 지도를 변경하세요." }
        OfflineBasemap.setEnabled(context, value)
        basemapEnabled = OfflineBasemap.enabled(context)
    }
    fun importWalkingCourse(uri: android.net.Uri) {
        if (walkingCourseBusy) return
        stopOfflineTracking()
        val generation = ++walkingCourseGeneration
        walkingCourseBusy = true
        files.execute {
            val result = runCatching {
                checkNotNull(context.contentResolver.openInputStream(uri)) { "GPX 파일을 열 수 없습니다." }
                    .use(NaverWalkingCourse::read)
                    .let { course -> course to runCatching { NativeCourseRaster.preview(course) }.getOrNull() }
            }
            main.post {
                if (generation == walkingCourseGeneration) {
                    walkingCourseBusy = false
                    result.fold({ (course, preview) ->
                        ++offlineProgressGeneration
                        offlineProgress = null
                        offlineProgressBusy = false
                        offlineWalkingRoute = GpxCourseRoute.from(course)
                        walkingCourse = course
                        walkingCourseRaster = preview
                    }, { error = "GPX를 가져오지 못했습니다. UTF-8, 1MB 이하의 연속 코스 파일을 확인하세요." })
                }
            }
        }
    }
    fun calculateOfflineWalkingRoute(startText: String, endText: String) = attempt {
        calculateOfflinePreview(OfflineWalkingRoute.coordinate(startText), OfflineWalkingRoute.coordinate(endText), false)
    }
    fun calculateOfflineFromCurrentPosition(endText: String, autoReroute: Boolean) = attempt {
        check(hostVisible) { "앱 화면에서 시작하세요." }
        calculateOfflinePreview(null, OfflineWalkingRoute.coordinate(endText), autoReroute)
    }
    private fun calculateOfflinePreview(start: NaverWalkingCourse.Point?, end: NaverWalkingCourse.Point, autoReroute: Boolean) {
        check(!walkingCourseBusy) { "경로 계산 또는 파일 가져오기 진행 중입니다." }
        stopOfflineTracking()
        val trackingTicket = offlineTrackingGeneration
        val generation = ++walkingCourseGeneration
        walkingCourseBusy = true
        offlineRouteWorker.execute {
            val result = runCatching {
                val origin = start ?: run {
                    check(hostVisible && trackingTicket==offlineTrackingGeneration) { "현재 위치 요청 취소" }
                    val fix = checkNotNull(OfflineRouteLocation.current(context)) { "현재 위치 미확인" }
                    check(hostVisible && trackingTicket==offlineTrackingGeneration) { "현재 위치 요청 취소" }
                    fix.point
                }
                val route = OfflineWalkingRoute.calculate(context, origin, end)
                route to runCatching { NativeCourseRaster.preview(route.course) }.getOrNull()
            }
            main.post {
                if (generation == walkingCourseGeneration) {
                    walkingCourseBusy = false
                    // An exited preview cannot publish a GPS-derived route or start tracking.
                    if(start!=null || (hostVisible && trackingTicket==offlineTrackingGeneration)) {
                        result.fold({ (route, preview) ->
                            ++offlineProgressGeneration
                            offlineProgress = null
                            offlineProgressBusy = false
                            offlineWalkingRoute = route
                            walkingCourse = route.course
                            walkingCourseRaster = preview
                            if(start==null) startOfflineTracking(autoReroute)
                        }, { failure ->
                            error = if(failure.message=="현재 위치 미확인")
                                "현재 위치를 확인하지 못했습니다. 정확한 위치 권한과 GPS를 확인하세요."
                            else "오프라인 경로를 계산하지 못했습니다. BRouter 설치, 지역 데이터, 도보 프로필 및 좌표를 확인하세요."
                        })
                    }
                }
            }
        }
    }
    /** Explicit coordinate-based TMAP trial. Keep the key and route in memory;
     * no automatic request, selected-provider change or paid-plan activation. */
    fun calculateTmapWalkingRoute(startText: String, endText: String) = attempt {
        val key = TmapNativeRouteSettings.read(context).key
        check(!walkingCourseBusy) { "경로 계산 또는 파일 가져오기 진행 중입니다." }
        check(TmapWalkingRoute.validKey(key)) { "TMAP App Key를 확인하세요." }
        val start = OfflineWalkingRoute.coordinate(startText)
        val end = OfflineWalkingRoute.coordinate(endText)
        stopOfflineTracking()
        val generation = ++walkingCourseGeneration
        walkingCourseBusy = true
        offlineRouteWorker.execute {
            val result = runCatching {
                val route = TmapWalkingRoute.calculate(key, start, end)
                route to runCatching { NativeCourseRaster.preview(route.course) }.getOrNull()
            }
            main.post {
                if (generation == walkingCourseGeneration) {
                    walkingCourseBusy = false
                    result.fold({ (route, preview) ->
                        if (route.usableAt(android.os.SystemClock.elapsedRealtime())) {
                            ++offlineProgressGeneration
                            offlineProgress = null
                            offlineProgressBusy = false
                            offlineWalkingRoute = route
                            walkingCourse = route.course
                            walkingCourseRaster = preview
                            val expiry = checkNotNull(route.expiresAtElapsedMs)
                            main.postDelayed({
                                if (offlineWalkingRoute === route) {
                                    stopOfflineTracking()
                                    ++offlineProgressGeneration
                                    offlineProgressBusy = false
                                    offlineWalkingRoute = null
                                    walkingCourse = null
                                    walkingCourseRaster = null
                                }
                            }, (expiry - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                        } else error = "TMAP 경로 사용시간 만료"
                    }, { error = (it as? TmapWalkingRoute.Failure)?.message ?: "TMAP 도보 경로 처리 실패" })
                }
            }
        }
    }
    fun clearWalkingCourse() {
        stopOfflineTracking()
        ++walkingCourseGeneration
        walkingCourseBusy = false
        walkingCourse = null
        walkingCourseRaster = null
        offlineWalkingRoute = null
        ++offlineProgressGeneration
        offlineProgress = null
        offlineProgressBusy = false
    }
    private var pendingWavExport: Pair<String, android.net.Uri>? = null
    private val pendingWavExportTimeout = Runnable {
        pendingWavExport = null
        error = "연결 서비스가 준비되지 않아 WAV를 저장하지 못했습니다. 다시 시도하세요."
    }

    fun exportRecording(id: String, uri: android.net.Uri) {
        // A restored CreateDocument result may arrive before the new model's service callback.
        // Keep only that explicitly chosen destination in memory, and only while binding.
        val s = bridge
        if (s == null) {
            check(bound) { "연결 서비스를 시작할 수 없어 WAV를 저장하지 못했습니다. 앱을 다시 열어 주세요." }
            check(pendingWavExport == null) { "앞서 선택한 WAV 저장 요청을 처리 중입니다." }
            pendingWavExport = id to uri
            main.postDelayed(pendingWavExportTimeout, 10_000L)
            return
        }
        val record = s.conversations.repository.records.first { it.id == id }
        files.execute {
            val result = runCatching {
                require(!record.transcriptOnly && !record.audioPending && record.audioSamples > 0L) { "내보낼 원본 음성이 없습니다" }
                context.contentResolver.openOutputStream(uri)!!.use { s.conversations.recordings.exportWav(record.audioId ?: id, record.audioSamples, it) }
            }
            main.post { result.fold({ notice = "회의 오디오를 선택한 위치로 내보냈습니다" }, { error = it.message ?: "내보내기 실패" }) }
        }
    }
    // Service state remains authoritative while playback captions run. Avoid
    // rebuilding the entire phone UI snapshot for every hidden subtitle update.
    private val observer: () -> Unit = {
        if (opticalArtworkVisible || bridge?.mediaCaptionState?.busy != true) refresh()
    }
    // READY subtitle content changes only: keep other UI fields on the normal
    // publication path, and do not rebuild an invisible phone screen.
    private val captionContentObserver: () -> Unit = {
        val s = bridge
        if (uiVisible && s != null) {
            if (state.available) state = state.copy(glasses = s.state)
            else refresh()
        }
    }
    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                bridge = (binder as BridgeService.LocalBinder).service
                pendingWavExport?.let { (id, uri) ->
                    pendingWavExport = null
                    main.removeCallbacks(pendingWavExportTimeout)
                    attempt { exportRecording(id, uri) }
                }
                seenReplyCoachPreferenceRevision = -1L
                bridge!!.observers.add(observer)
                bridge!!.captionContentObservers[observer] = captionContentObserver
                bridge!!.setHostVisible(hostVisible)
                refresh()
                if (bluetoothAllowed) runCatching { bridge!!.connection.showBonded() }
                if (wantsScan && bluetoothAllowed) {
                    wantsScan = false
                    scan()
                } else if (bluetoothAllowed) bridge?.restoreLastConnection()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                bridge = null
                replyCoachChoice = null
                state = CompanionState()
            }
        }

    init {
        // A silent self-update restarts the process on the new version; settle that request
        // (and any install session still running) before any screen asks about an update.
        attempt { AppUpdateInstall.restore(context) }
        attempt { ChatGptSubscription.initialize(context); subscriptionInfo = ChatGptSubscription.status() }
        // Free-model spend and a 429 cooldown must outlive the process (G1-A2).
        attempt { SelectedModelTransport.initialize(context) }
        attempt {
            config = settings.read()
            resetFormDrafts()
        }
        refreshPermissions()
        bound =
            context.bindService(
                Intent(context, BridgeService::class.java),
                connection,
                Context.BIND_AUTO_CREATE,
            )
        if (!bound) error = "연결 서비스를 시작할 수 없습니다. 앱을 다시 열어 주세요"
    }

    fun attempt(action: () -> Unit) {
        try {
            action()
        } catch (failure: Exception) {
            bridge?.diagnosticUiFailure(failure)
            error = failure.message ?: "작업이 완료되지 않았습니다. 다시 시도하세요"
        }
    }

    fun diagnosticReport(includeDetails: Boolean, includeAi: Boolean): String = buildString {
        val current = bridge
        if (current != null) appendLine(current.diagnosticReport(includeDetails, includeAi))
        else {
            appendLine("OpenRayneo diagnostic report v1 · service unavailable")
            appendLine("version=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) commit=${BuildConfig.GIT_COMMIT}")
            appendLine("Persisted metadata only; current service state unavailable.")
            val saved = DiagnosticTrace.readPersisted(context)
            appendLine("[Labelled link trials]"); appendLine(saved.linkTrials)
            appendLine(saved.timeline)
        }
        if (includeAi) {
            appendLine("[Optional visible phone and PC AI conversation, retained only]")
            val mobile = phoneHistory + if (!state.phoneEphemeral && !state.phoneMemoryBound && state.phoneQuestion.isNotBlank()) listOf(ChatRecord(state.phoneQuestion, state.phoneAnswer)) else emptyList()
            val computer = computerHistory + if (state.computerQuestion.isNotBlank()) listOf(ChatRecord(state.computerQuestion, state.computerAnswer)) else emptyList()
            listOf("phone" to mobile, "computer" to computer).forEach { (source, turns) ->
                turns.takeLast(30).forEach { turn -> appendLine("source=$source\nQ: ${turn.question.take(4000)}\nA: ${turn.answer.take(6000)}") }
            }
        }
        appendLine("[Kakao independent API check] $kakaoProviderCheckStatus")
        appendLine("[TMAP independent API check] $tmapProviderCheckStatus")
        if (includeDetails) appendLine("Last UI error: $error")
    }

    fun service(): BridgeService = checkNotNull(bridge) { "연결 서비스를 준비 중입니다. 잠시 후 다시 시도하세요" }

    // Do not use a captured Compose snapshot for an invalidated private answer.
    fun currentPhoneAnswer(): String = if (state.phoneMemoryBound)
        runCatching { bridge?.agent?.answer.orEmpty() }.getOrDefault("") else state.phoneAnswer
    fun currentPhoneStatus(): String = if (state.phoneMemoryBound)
        runCatching { bridge?.agent?.answerStatus ?: "기억 기반 임시 답변이 종료되었습니다" }
            .getOrDefault("기억 기반 임시 답변이 종료되었습니다") else state.phoneStatus

    private fun refresh() {
        subscriptionInfo = ChatGptSubscription.status()
        val s = bridge ?: return
        if (seenReplyCoachPreferenceRevision != s.replyCoachPreferenceRevision) {
            // Refresh only voice-controlled keys, preserving unrelated drafts
            // and any deliberately unsaved edit to the same setting.
            val saved = settings.read()
            val updated = JSONObject(config.toString())
            for (key in listOf(ReplyCoachPolicy.SCENE_KEY, ReplyCoachPolicy.COUNT_KEY)) {
                val value = saved.optString(key)
                updated.put(key, value)
                if (formDrafts[key] == formBaseline[key]) formDrafts[key] = value
                formBaseline[key] = value
            }
            config = updated
            seenReplyCoachPreferenceRevision = s.replyCoachPreferenceRevision
        }
        replyCoachChoice = s.replyCoachChoiceView()
        state =
            CompanionState(
                available = true,
                foregroundService = s.foregroundRunning,
                timerRunning = s.timerRunning,
                stopwatchRunning = s.stopwatchRunning,
                glasses = s.state,
                conversation = s.conversations.state,
                alwaysOnResumePending = s.alwaysOnResumePending,
                focusMode = s.focusMode,
                appNotificationsEnabled = s.appNotificationsEnabled,
                deviceSettings = s.deviceSettings.state,
                content = s.content.state,
                teleprompter = s.teleprompter.state,
                agentServer = s.agentServer.state,
                agentProbe = s.agentProbeState,
                recordSync = s.recordSync.state,
                migration = s.migration.state,
                phoneEphemeral = s.agent.ephemeral,
                phoneMemoryBound = s.agent.memoryBoundAnswer,
                phoneMemoryAttachment = s.agent.memoryAttachmentTrace,
                phoneSharedTurn = s.agent.sharedTurn,
                chatContinuity = s.chatContinuity.state,
                chatContinuityError = s.chatContinuity.error,
                chatContinuityBusy = s.chatContinuityBusy,
                developmentReportRequest = s.developmentReportRequest,
                outboxRecovery = s.agent.harness.recovery,
                nativeWakeAvailable = s.voiceTransport.nativeActive,
                nativeWakeObserved = s.voiceTransport.nativeWakeObserved,
                unclaimedPeerVoiceExitOffer = s.unclaimedPeerVoiceExitOffer,
                devices = s.devices.values.toList(),
                navigationEntries = s.navigation.entries.values.toList(),
                navigationEvidence = s.navigation.evidence,
                navigationSwitchPending = s.navigationSwitchPending,
                navigationSwitchStatus = s.navigationSwitchStatus,
                nativeNavigationReadiness = s.nativeNavigationReadiness,
                nativePresetStatus = s.nativePresetStatus,
                nativePresetPending = s.nativePresetPending,
                nativePresetHandoffEnabled = s.nativePresetHandoffEnabled,
                nativePresetCanSync = s.nativePresetCanSync,
                nativePresetConsentEpoch = s.nativePresetConsentEpoch,
                nativePresetSyncedRevision = s.nativePresetSyncedRevision,
                nativeStartTestStatus = s.nativeStartTestStatus,
                nativeStartTestCanRun = s.nativeStartTestCanRun,
                nativeRouteCanPrepare = s.nativeRouteCanPrepare,
                nativeStartTestPending = s.nativeStartTestPending,
                nativeRoutePending = s.nativeRoutePending,
                nativeCandidateProvider = s.nativeCandidateProvider,
                kakaoCandidateToken = s.kakaoCandidateToken,
                phoneNavigationCandidateToken = s.phoneNavigationCandidateToken,
                phoneNavigationCandidateTurn = s.phoneNavigationCandidateTurn,
                phoneNavigationPending = s.phoneNavigationPending,
                kakaoCandidates = s.kakaoCandidates,
                navigationStatus = s.navigation.status,
                notificationConnected = s.navigation.connected,
                phoneQuestion = s.agent.question,
                phoneAnswer = s.agent.answer,
                phoneRunning = s.agent.running,
                phoneToolTurnStatus = s.agent.displayedToolTurnId?.let { s.agentServer.selectedTurnStatus(it) },
                voiceAiPending = s.voiceAiPending,
                assistantQuestion = s.assistantQuestion,
                assistantToolBlock = s.assistantToolBlock,
                phoneStatus = s.agent.answerStatus,
                computerQuestion = s.codex.question,
                computerAnswer = s.codex.answer,
                computerRunning = s.codex.running,
                computerStatus = s.codex.status,
                computerConnected = s.codex.connected,
                approvals = s.codex.requests.toList(),
                agentReviews = s.agentServer.reviews,
                agentReceipts = s.agentServer.receipts,
                logs = s.logs.toList(),
                activeLinkTrial = s.activeLinkTrial,
                audioLevels = s.audioLevels,
                captureTimingStatus = s.captureTimingStatus,
                offlineReady = s.translator.offline.ready,
                offlinePreparing = s.translator.offline.preparing,
                offlineStatus = s.translator.offline.status,
                speechPlaying = s.speechOutput.speaking,
                speechEngineStarted = s.speechOutput.enginePlaybackStarted,
                speechStatus = s.speechOutput.status,
                mediaCaption = s.mediaCaptionState,
                mediaAsrStatus = listOf(s.translator.status, s.translator.mediaTimingSummary()).filter { it.isNotBlank() }.joinToString("\n"),
                mediaFinalCount = s.translator.mediaFinalCount,
                mediaTranslation = s.translator.mediaTranslation.state,
                translationActive = s.translator.active || (s.mediaCaptionState.busy && !s.unifiedPlaybackAttempt),
                unifiedCaptionActive = s.unifiedCaptionActive,
                unifiedCaptionDetail = s.unifiedCaptionDetail,
                wakeActive = s.translator.wakeActive,
                wakePending = s.wakePending,
                wakeResult = if (!s.translator.wakeActive && !s.wakePending && s.wakeResult.startsWith("호출 대기 ·")) s.translator.status else s.wakeResult,
                ambientWakeStatus = s.ambientWakeStatus,
                nativeWakeStatus = s.nativeWakeStatus,
                hostVisibilityStatus = s.hostVisibilityStatus,
                recordingVisibilityStatus = s.recordingVisibilityStatus,
                capabilityStatus = s.capabilityStatus,
                automaticKoreanCaptions = s.translator.automaticKoreanCaptions,
                captionActive = s.translator.active && s.translator.captionOnly && !s.translator.wakeActive && (!s.mediaCaptionState.busy || s.unifiedCaptionActive),
                captionStatus = if (s.mediaCaptionState.busy && !s.unifiedCaptionActive) "미디어 자막 사용 중" else if (s.translator.captionOnly) s.translator.status else "실시간 자막 꺼짐",
                translationStatus = if (s.translator.captionOnly) "실시간 번역 꺼짐" else s.translator.status,
                notificationReadStatus = s.navigation.listenerState.detail,
                notificationSnapshotAt = s.navigation.lastSnapshotAt,
                notificationReadPhase = s.navigation.listenerState.phase,
            )
    }

    fun refreshPermissions() {
        installedMaps = NavigationFeed.sources.keys.filter { context.packageManager.getLaunchIntentForPackage(it) != null }.toSet()
        bluetoothAllowed =
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT).all {
                context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
            }
        notificationAllowed =
            context
                .getSystemService(NotificationManager::class.java)
                .isNotificationListenerAccessGranted(
                    ComponentName(context, NavigationNotifications::class.java)
                )
        backgroundNotifications =
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        bridge?.refreshConnectionPermissions()
        if (bluetoothAllowed && !wantsScan) bridge?.restoreLastConnection()
        NavigationNotifications.refresh(context, foreground = true)
    }

    fun scan() = attempt {
        if (bridge == null) {
            wantsScan = true
            return@attempt
        }
        service().scan()
        service().connection.showBonded()
    }

    fun connect(device: RayneoConnection.Device, diagnostic: Boolean) = attempt {
        service().connect(device, diagnostic)
        deviceName = device.name
        preferences.edit().putString("deviceName", deviceName).apply()
    }

    fun saveConfig(values: Map<String, String>) = attempt { commitConfig(values) }

    private fun commitConfig(values: Map<String, String>, expectedAiSettings: Pair<String, String>? = null,
                             expectedFeatureSettings: Map<String, String> = emptyMap()) {
        check(!state.migration.busy || !values.containsKey("memoryAutoSummary") || !SummaryDispatchPolicy.autoEnabled(values.getValue("memoryAutoSummary"))) { "기록 이전 중에는 자동 요약을 켤 수 없습니다" }
        val baseline = settings.readStored()
        val stored = JSONObject(baseline.toString())
        val old = settings.effective(baseline)
        check(expectedFeatureSettings.all { (key, value) -> old.optString(key) == value }) { "기능 설정이 변경되었습니다. 다시 확인하세요." }
        check(expectedAiSettings == null || AiModelSelection.settingsSnapshot(old) == expectedAiSettings) { "AI 설정이 변경되었습니다. 다시 확인하세요." }
        values.forEach { (key, value) -> stored.put(key, value.trim()) }
        val updated = settings.effective(stored)
        listOf("nativeSeparateChannels", "nativeMultiClassic").forEach { key -> values[key]?.let { require(it in setOf("true", "false")) } }
        if (values.keys.any { it in setOf("wakePhrases", "wakeSeconds", "wakeFollowSeconds") }) {
            KoreanWakeOptions.parse(updated.optString("wakePhrases", KoreanWakeOptions.DEFAULT_PHRASES),
                updated.optString("wakeSeconds", "120").toIntOrNull() ?: 0,
                updated.optString("wakeFollowSeconds", "12").toIntOrNull() ?: 0)
            check(!state.wakeActive && !state.wakePending) { "호출을 중지한 후 설정을 변경하세요" }
        }
        listOf("nativeAutoAnswer", "ambientWakeEnabled", "ambientWakeContext", "fastRealtimeHints", ReplyCoachPolicy.KEY, "nativeDualCaptions", NativeLiveRewind.CONSENT_KEY).forEach { key -> values[key]?.let { require(it in setOf("true", "false")) } }
        values[ReplyCoachPolicy.SCENE_KEY]?.let { require(ReplyCoachPolicy.Scene.entries.any { scene -> scene.id == it }) { "대화 상황을 선택하세요." } }
        values[ReplyCoachPolicy.COUNT_KEY]?.let { require(it in setOf("2", "3")) { "응답 초안 수를 선택하세요." } }
        values[SpeechEnginePolicy.NATIVE_ENGINE_KEY]?.let {
            require(it.isBlank() || SpeechEnginePolicy.nativeOverride(it) != null) { "안경 AI 호출용 한국어 모델을 선택하세요" }
        }
        values[SpeechEnginePolicy.NATIVE_VOCABULARY_KEY]?.let { SpeechEnginePolicy.parseNativeVocabulary(it) }
        values["answerLanguage"]?.let { require(KoreanLanguage.answerOptions.any { option -> option.first == it }) { "지원하는 답변 언어를 선택하세요" } }
        values["memorySuggestOnSend"]?.let { require(it in setOf("true", "false")) }
        values["memorySuggestionDays"]?.let { require(it.toIntOrNull() in AutomaticMemoryPolicy.days) }
        values["memorySuggestionLimit"]?.let { require(it.toIntOrNull() in AutomaticMemoryPolicy.limits) }
        values["ttsOutput"]?.let { require(it in setOf("headphones", "media")) { "지원하는 음성 출력 방식을 선택하세요" } }
        values["ttsRate"]?.let { require(it.toFloatOrNull()?.let { n -> n.isFinite() && n in 0.75f..1.5f } == true) { "음성 속도는 0.75~1.5배로 설정하세요" } }
        values["ttsPitch"]?.let { require(it.toFloatOrNull()?.let { n -> n.isFinite() && n in 0.75f..1.25f } == true) { "음성 높이는 0.75~1.25배로 설정하세요" } }
        // The summary/translation endpoint is independent of the DSH conversation.
        // Changing it must not erase explicit chat history or cancel an unrelated task.
        val selectionChanged = AiModelSelection.selected(old) != AiModelSelection.selected(updated) ||
            AiModelSelection.direct(old) != AiModelSelection.direct(updated)
        if (selectionChanged) {
            check(aiSwitchAllowed && bridge?.canSwitchAiModel() == true) { "진행 중인 작업이 있어 모델을 변경하지 않았습니다" }
            require(AiModelSelection.legacy(updated) || AiModelSelection.disabled(updated) || AiModelSelection.direct(updated) != null)
        }
        val mobileChanged = old.optString("mobileAgentBackend") != updated.optString("mobileAgentBackend")
        // Keep the existing archive intact until the user explicitly starts a
        // new conversation. There must be no in-flight reply or second storage
        // commit needed after the backend setting has been saved.
        if (mobileChanged) {
            check(bridge?.chatContinuityBusy != true) { "현재 AI 질문을 마친 뒤 연결 방식을 변경하세요" }
            (bridge?.chatContinuity ?: ChatContinuityStore.open(context)).prepareBackendChange()
        }
        val computerChanged =
            listOf("codexUrl", "codexToken", "codexCwd").any {
                old.optString(it) != updated.optString(it)
            }
        if (computerChanged) { updated.remove("codexThread"); stored.remove("codexThread") }
        updated.remove("amapKey"); stored.remove("amapKey")
        updated.remove("amapConsent"); stored.remove("amapConsent")
        // Validation can consult service state, so keep it outside the settings lock.
        // Commit just the requested keys against the latest stored document, never a stale
        // whole snapshot. Refuse a concurrent change to the fields used by validation.
        val checkedKeys = values.keys.toMutableSet()
        if (checkedKeys.any { it in setOf("wakePhrases", "wakeSeconds", "wakeFollowSeconds") })
            checkedKeys.addAll(setOf("wakePhrases", "wakeSeconds", "wakeFollowSeconds"))
        if (checkedKeys.any { it in setOf(AiModelSelection.KEY, AiModelSelection.PROFILES) })
            checkedKeys.addAll(setOf(AiModelSelection.KEY, AiModelSelection.PROFILES))
        if (checkedKeys.any { it in setOf("codexUrl", "codexToken", "codexCwd") })
            checkedKeys.addAll(setOf("codexUrl", "codexToken", "codexCwd"))
        val committed = settings.effective(settings.editStored { current ->
            check(checkedKeys.all { key ->
                current.has(key) == baseline.has(key) &&
                    current.opt(key)?.toString() == baseline.opt(key)?.toString()
            }) { "설정이 다른 작업에서 변경되었습니다 · 다시 열어 확인하세요" }
            values.forEach { (key, value) -> current.put(key, value.trim()) }
            if (computerChanged) current.remove("codexThread")
            current.remove("amapKey"); current.remove("amapConsent")
        })
        config = committed
        if (listOf(NativeLiveRewind.CONSENT_KEY, "asrEngine", "asrLanguage")
                .any { old.optString(it) != committed.optString(it) }) bridge?.cancelNativeLiveRewind()
        // Persistent context was already confirmed empty, and old tickets
        // retired before the commit. Reset only transient session state here.
        if (mobileChanged) {
            bridge?.clearReplyCoachContext()
            bridge?.clearAgent(resetContext = false)
        }
        if (listOf("ambientWakeEnabled", "ambientWakeContext", "wakePhrases", "wakeSeconds", "wakeFollowSeconds", "fastRealtimeHints", "nativeAutoAnswer", "mobileAgentBackend", "answerLanguage").any { old.optString(it) != updated.optString(it) }) bridge?.resetAmbientWake()
        if (listOf("voiceAlwaysOnStart", "nativeAutoAnswer", "audioRetention", "asrEngine", "asrKey", "asrUrl", "asrModel", "asrLanguage", "geminiKey").any { old.optString(it) != updated.optString(it) }) bridge?.cancelVoiceAlwaysOnStart()
        if (listOf("fastRealtimeHints", ReplyCoachPolicy.KEY, ReplyCoachPolicy.SCENE_KEY, ReplyCoachPolicy.COUNT_KEY, "answerLanguage", "answerMaxChars")
                .any { old.optString(it) != updated.optString(it) }) bridge?.clearReplyCoachContext()
        if (listOf("audioRetention", "asrEngine").any { old.optString(it) != updated.optString(it) }) bridge?.cancelAlwaysOnRecovery()
        if (mobileChanged) phoneHistory = emptyList()
        if (computerChanged) {
            bridge?.closeCodex()
            computerHistory = emptyList()
        }
        if (selectionChanged) bridge?.aiModelChanged()
        bridge?.conversations?.configurationChanged()
        bridge?.let { LocalModels.keepResident(it, committed) }
        resetFormDrafts()
        notice = "설정이 암호화되어 저장됨"
    }

    private fun resetFormDrafts() {
        (configurationKeys + SpeechEnginePolicy.NATIVE_VOCABULARY_KEY).forEach {
            formDrafts[it] = when (it) {
                "asrEngine" -> SpeechRounds.engine(config)
                "asrLanguage" -> SpeechRounds.languageHints(config)
                "phoneSpeechLanguage" -> KoreanLanguage.phoneInput(config.optString(it))
                "answerLanguage" -> KoreanLanguage.answerLanguage(config.optString(it))
                "memorySuggestOnSend" -> config.optBoolean(it).toString()
                "memorySuggestionDays" -> config.optString(it).toIntOrNull()?.takeIf { n -> n in AutomaticMemoryPolicy.days }?.toString() ?: "30"
                "memorySuggestionLimit" -> config.optString(it).toIntOrNull()?.takeIf { n -> n in AutomaticMemoryPolicy.limits }?.toString() ?: "3"
                "ttsOutput" -> config.optString(it).takeIf { value -> value in setOf("headphones", "media") } ?: "headphones"
                "ttsRate", "ttsPitch" -> config.optString(it).ifBlank { "1.0" }
                ReplyCoachPolicy.SCENE_KEY -> ReplyCoachPolicy.scene(config.optString(it)).id
                ReplyCoachPolicy.COUNT_KEY -> ReplyCoachPolicy.optionCount(config.optString(it)).toString()
                else -> config.optString(it)
            }
        }
        formBaseline.clear(); formBaseline.putAll(formDrafts)
    }

    fun importConfig(data: JSONObject) {
        val keys = configurationKeys
        saveConfig(keys.filter { data.has(it) }.associateWith { data.getString(it) })
    }
    companion object {
        val configurationKeys = listOf("modelUrl", "modelName", "modelKey", "mobileAgentBackend", "localAgentPort", "codexUrl", "codexCwd", "codexToken",
            "asrEngine", SpeechEnginePolicy.NATIVE_ENGINE_KEY, "asrKey", "asrUrl", "asrModel", "asrLanguage", "geminiKey", "nativeDualCaptions", "nativeSeparateChannels", "nativeMultiClassic", "phoneSpeechLanguage", "answerLanguage", "ttsRate", "ttsPitch", "ttsOutput", "memorySuggestOnSend", "memorySuggestionDays", "memorySuggestionLimit", "wakePhrases", "wakeSeconds", "wakeFollowSeconds", "ambientWakeEnabled", "ambientWakeContext", "offlineTranslationUrl", "offlineTranslationModel", "offlineTranslationKey", "decisionKey", "decisionUrl", "decisionModel", "nativeAutoAnswer", "voiceAlwaysOnStart", "fastRealtimeHints", ReplyCoachPolicy.KEY, ReplyCoachPolicy.SCENE_KEY, ReplyCoachPolicy.COUNT_KEY, "audioChannel",
            "speakerThreshold", "voiceRoutingPrompt", "memoryPrompt", "memoryAutoSummary", "answerClearSeconds", CaptionDisplayTimeout.KEY, "answerMaxChars", "saveMeetingAudio", "audioRetention", "glassesVoiceGate", "selfVoiceMarginDb", "selfVoiceFloorDb", "selfVoiceHoldMs", "bargeInLevelDb", "bargeInMinMs", "asrKeepLoaded")
    }

    fun send(source: AnswerSource, executeTask: Boolean = false, questionOnly: Boolean = false) = attempt {
        val mobile = source == AnswerSource.MOBILE_AGENT
        val text = (if (mobile) phoneDraft else computerDraft).trim()
        require(text.isNotBlank()) { "먼저 질문을 입력하세요" }
        val old =
            if (mobile) ChatRecord(state.phoneQuestion, state.phoneAnswer)
            else ChatRecord(state.computerQuestion, state.computerAnswer)
        val oldWasEphemeral = state.phoneEphemeral || state.phoneMemoryBound || bridge?.agent?.ephemeral == true
        service().submitAnswer(source, text, allowTools = !mobile || (!questionOnly && (executeTask || !aiLegacy)))
        if (mobile) {
            if (old.question.isNotBlank() && !oldWasEphemeral) phoneHistory = (phoneHistory + old).takeLast(30)
            phoneDraft = ""
        } else {
            if (old.question.isNotBlank()) computerHistory = (computerHistory + old).takeLast(30)
            computerDraft = ""
        }
    }

    fun sendMemoryQuestion(question: String, selected: MemoryReferencePolicy.Result, profile: Map<String, String>,
        topicId: String?, consent: MemoryConsentPolicy.Consent): Boolean {
        var submitted = false
        attempt {
            val old = ChatRecord(state.phoneQuestion, state.phoneAnswer)
            val oldWasEphemeral = state.phoneEphemeral || state.phoneMemoryBound || bridge?.agent?.ephemeral == true
            service().submitMemoryQuestion(question.trim(), selected, profile, topicId, consent)
            if (old.question.isNotBlank() && !oldWasEphemeral) phoneHistory = (phoneHistory + old).takeLast(30)
            phoneDraft = ""
            submitted = true
        }
        return submitted
    }

    fun newConversation(source: AnswerSource) = attempt {
        if (source == AnswerSource.MOBILE_AGENT) {
            service().newMobileConversation()
            phoneHistory = emptyList()
        } else {
            service().newCodexConversation()
            computerHistory = emptyList()
        }
    }

    fun step(value: Int) {
        onboardingStep = value.coerceIn(0, 4)
        preferences.edit().putInt("onboardingStep", onboardingStep).apply()
    }

    fun finishSetup() {
        onboarding = false
        preferences.edit().putBoolean("onboardingComplete", true).apply()
    }

    fun replaySetup() {
        step(0)
        onboarding = true
    }

    fun changeAppearance(value: String) {
        appearance = value
        preferences.edit().putString("appearance", value).apply()
    }

    override fun onCleared() {
        main.removeCallbacks(pendingWavExportTimeout)
        pendingWavExport = null
        ++kakaoProviderCheckGeneration
        ++tmapProviderCheckGeneration
        clearWalkingCourse()
        cancelSubscription()
        subscriptionWorker.shutdown()
        updateCheck.close()
        bridge?.captionContentObservers?.remove(observer)
        bridge?.observers?.remove(observer)
        if (bound) context.unbindService(connection)
        files.shutdown()
        offlineRouteWorker.shutdown()
        bridge = null
        bound = false
    }
}
