// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.BluetoothSearching
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.collect

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CompanionApp(model: AppModel, actions: UiActions, phoneInput: String? = null, statusOpenRequest: Int = 0) {
    var tab by rememberSaveable { mutableIntStateOf(CompanionRoutePolicy.HOME) }
    // Retain the old flag only to migrate restored pre-split navigation.
    var assistantChat by rememberSaveable { mutableStateOf(false) }
    // One-shot foreground submission: never save/replay an execution request.
    var homeQuestionRequested by remember { mutableStateOf(false) }
    var routeStack by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var workspaceLayoutMigrated by rememberSaveable { mutableStateOf(false) }
    var homeSubmitDraft by remember { mutableStateOf<String?>(null) }
    val pages = rememberSaveableStateHolder()
    val route = routeStack.lastOrNull().orEmpty()
    var voiceFocusTarget by rememberSaveable { mutableStateOf("") }
    var voiceFocusRequest by rememberSaveable { mutableIntStateOf(0) }
    var voiceSection by remember(route) { mutableStateOf(CompanionRoutePolicy.voiceCategory(route)) }
    fun changeRoutes(next: List<String>) {
        // Preserve existing rememberSaveable scroll/selection state only while
        // a detail remains on the back stack. Popped routes start fresh.
        CompanionRoutePolicy.removed(routeStack, next).filterNot(CompanionRoutePolicy::retainDetailState)
            .forEach { pages.removeState(CompanionRoutePolicy.detailStateKey(it)) }
        routeStack = ArrayList(next)
    }
    fun openRoute(target: String) {
        if (CompanionRoutePolicy.title(target, AppUpdate.supported) == null) {
            model.notice = "지원되지 않는 화면입니다."
            return
        }
        // Leaving the foreground composer cancels an unconsumed Home request.
        // The ViewModel draft remains available, but it cannot auto-send later.
        homeQuestionRequested = false
        homeSubmitDraft = null
        if (CompanionRoutePolicy.isVoiceEntry(target)) {
            voiceFocusTarget = target
            voiceFocusRequest++
        }
        changeRoutes(CompanionRoutePolicy.open(routeStack, target, AppUpdate.supported))
    }
    fun backRoute() { changeRoutes(CompanionRoutePolicy.back(routeStack)) }
    fun closeRoutes() { changeRoutes(emptyList()) }
    fun selectWorkspace(destination: Int) {
        if (destination == CompanionRoutePolicy.SYSTEM) {
            openRoute("settings")
            return
        }
        if (destination == CompanionRoutePolicy.WORK) {
            openRoute("work")
            return
        }
        if (destination == CompanionRoutePolicy.NEXUS && tab != destination)
            pages.removeState(CompanionRoutePolicy.NEXUS)
        tab = destination
        if (destination != CompanionRoutePolicy.ASSISTANT) {
            homeQuestionRequested = false
            homeSubmitDraft = null
        }
        closeRoutes()
    }
    // Keep the original detail stack when restoring an older app version.
    LaunchedEffect(Unit) {
        val oldTab = tab
        tab = CompanionRoutePolicy.restoredWorkspace(oldTab, assistantChat, workspaceLayoutMigrated)
        workspaceLayoutMigrated = true
        assistantChat = false
        if (routeStack.isEmpty()) when (oldTab) {
            CompanionRoutePolicy.SYSTEM -> openRoute("settings")
            CompanionRoutePolicy.WORK -> openRoute("work")
        }
    }
    fun openAssistant() {
        selectWorkspace(CompanionRoutePolicy.ASSISTANT)
    }
    // Existing feature and recovery callbacks use 1 for AI, not the new work tab.
    fun navigateLegacy(destination: Int) {
        if (destination == 1) {
            if (model.aiWorkOpenRequested) {
                model.aiWorkOpenRequested = false
                selectWorkspace(CompanionRoutePolicy.WORK)
            } else openAssistant()
        } else if (destination == CompanionRoutePolicy.ASSISTANT) {
            // Legacy numeric zero meant Home, not the new standalone chat tab.
            selectWorkspace(CompanionRoutePolicy.HOME)
        } else selectWorkspace(destination)
    }
    // Consent is deliberately not saveable: it belongs to one live service/capture.
    var pendingNavigation by remember { mutableStateOf<NavigationEntryPolicy.Consent?>(null) }
    var devices by rememberSaveable { mutableStateOf(false) }
    var sources by rememberSaveable { mutableStateOf(false) }
    fun selectNavigation(key: String?) {
        model.attempt {
            pendingNavigation = model.service().prepareNavigationSelection(key)
            sources = false
        }
    }
    LaunchedEffect(statusOpenRequest) {
        if (statusOpenRequest > 0) {
            devices = false
            sources = false
            pendingNavigation = null
            openRoute("system-status")
        }
    }
    LaunchedEffect(model.externalHudOpen) {
        if (AppUpdate.supported && model.externalHudOpen) {
            model.externalHudOpen = false
            devices = false
            sources = false
            pendingNavigation = null
            openRoute("external-hud")
        }
    }
    val snackbars = remember { SnackbarHostState() }
    // ViewModel-owned drafts survive configuration changes, not process death.
    val manuscript = model.teleprompterDraft
    val contentDrafts = model.contentEditorDrafts
    val s = model.state
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    BackHandler(
        enabled =
            !devices &&
                !sources &&
                (route.isNotEmpty() || model.onboarding && model.onboardingStep > 0 || tab != CompanionRoutePolicy.HOME)
    ) {
        if (route.isNotEmpty())
            backRoute()
        else if (model.onboarding) model.step(model.onboardingStep - 1)
        else selectWorkspace(CompanionRoutePolicy.HOME)
    }
    // Clearing the notice must not cancel the coroutine displaying its snackbar.
    LaunchedEffect(Unit) {
        snapshotFlow { model.notice }.filterNotNull().collect { message ->
            model.notice = null
            snackbars.showSnackbar(message)
        }
    }
    Scaffold(
        topBar = {
            if (!model.onboarding || route.isNotEmpty())
                Column {
                val compactFrame = keyboardVisible || LocalConfiguration.current.screenWidthDp <= 360 ||
                    LocalDensity.current.fontScale > 1.3f
                OpticalFrameHeader(
                    title = (if (CompanionRoutePolicy.isVoiceEntry(route)) CompanionRoutePolicy.voiceCategoryTitle(voiceSection) else null)
                        ?: CompanionRoutePolicy.title(route, AppUpdate.supported)
                        ?: CompanionRoutePolicy.workspaceTitle(tab),
                    isDetail = route.isNotEmpty(), compact = compactFrame,
                    back = { if (route.isNotEmpty()) backRoute() else selectWorkspace(CompanionRoutePolicy.HOME) }, settings = { openRoute("settings") },
                    status = if (route == "system-status" || route == "nexus" ||
                        (route.isEmpty() && tab == CompanionRoutePolicy.NEXUS)) null else ({
                        SystemStatusIndicator(model, phoneInput, compact = compactFrame) { openRoute("system-status") }
                    })
                )
                if (route != "system-status" && route != "nexus" &&
                    !(route.isEmpty() && tab == CompanionRoutePolicy.NEXUS)) SystemStatusStrip(model, phoneInput)
                }
        },
        bottomBar = {
            if (route.isEmpty() && !model.onboarding && !keyboardVisible)
                OpticalFrameNavigation(tab, s.approvals.size + s.agentReviews.size) { selectWorkspace(it) }
        },
        snackbarHost = { SnackbarHost(snackbars) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            if (route.isNotEmpty()) pages.SaveableStateProvider(CompanionRoutePolicy.detailStateKey(route)) {
                when (route) {
                "settings" ->
                    SettingsScreen(
                        model,
                        actions,
                        { openRoute(it) },
                        { destination ->
                            val detail = CompanionRoutePolicy.searchTabRoute(destination)
                            if (detail != null) openRoute(detail)
                            else navigateLegacy(destination)
                        },
                        {
                            model.replaySetup()
                            closeRoutes()
                        },
                    )
                "work" -> WorkWorkspace(model, { openRoute(it) }, { openAssistant() })
                "memory-library" -> ConversationScreen(model, actions, { openRoute(it) })
                "device-overview" -> DeviceOverview(model, { devices = true }, { openRoute(it) })
                "follow-up-inbox" -> ConversationScreen(model, actions, { openRoute(it) },
                    initialFollowUp = true, closeFollowUp = { backRoute() })
                "system-status", "nexus" -> SystemStatusScreen(model, phoneInput,
                    { navigateLegacy(it) }, { openRoute(it) }, { devices = true },
                    directNexus = route == "nexus")
                "feature-controls" -> LazyColumn(contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (model.recommendedPending) item { RecommendedSettingsCard(model) }
                    item { HomeFeatureDashboard(model, { navigateLegacy(it) }, { openRoute(it) }, { devices = true }) }
                }
                "model",
                "computer" -> ConfigurationScreen(model, route == "model", actions.importConfig)
                "app-update" -> if (AppUpdate.supported) AppUpdateScreen(model) else Text("이 앱은 자체 업데이트 대상이 아닙니다.")
                "external-hud" -> if (AppUpdate.supported) ExternalHudScreen(model, phoneInput != null)
                    else Text("검증 앱에서만 사용할 수 있습니다.")
                "local-clock" -> LocalClockScreen(model)
                "about-you" -> PersonalizationScreen()
                "diagnostics" -> DiagnosticsScreen(model, actions, phoneInput)
                "voice-settings", "voice-asr", "voice-alerts", "voice-recording", "voice-memory", "voice-summary", "voice-focus", "voice-output" ->
                    VoiceSettingsScreen(model, actions, initialCategory = CompanionRoutePolicy.voiceCategory(route),
                        focusRequest = if (voiceFocusTarget == route) voiceFocusRequest else 0,
                        onCategoryChanged = { voiceSection = it }) { openRoute("about-you") }
                "voice-profiles" -> VoiceProfilesScreen(model)
                "device-settings" -> GlassesSettingsScreen(model) { devices = true }
                "content", "content-tasks", "content-schedule", "content-weather" -> CompanionContentScreen(model, contentDrafts, initialPage = CompanionRoutePolicy.contentPage(route), locationPermission = actions.locationPermission, phoneInputActive = phoneInput != null)
                "teleprompter" -> TeleprompterScreen(model, manuscript)
                "agent-api" -> AgentServerScreen(model, actions.bluetoothPermission)
                "navigation" -> NavigationScreen(model, actions, { sources = true }, { selectNavigation(it) }, { devices = true })
                "translation", "media-captions", "captions", "caption-media-start", "caption-ambient-start", "caption-bilingual-start" -> RealtimeCaptionScreen(
                    model, actions.mediaCaption, { openRoute("voice-asr") }, { devices = true },
                    initialInput = if (route == "caption-media-start") "media" else "ambient",
                    initialOutput = if (route == "caption-bilingual-start") "translated" else "korean")
                "korean-wake" -> KoreanWakeScreen(model, { openRoute("voice-asr") }, { openRoute("device-settings") })
                "korean-glyphs" -> KoreanGlyphScreen(model)
                "phone-notifications" -> PhoneNotificationScreen(model, actions)
                "phone-media" -> PhoneMediaScreen(model, actions)
                "record-migration" -> RecordMigrationScreen(model)
                "connection" -> ConnectionManagementScreen(model, { devices = true }, { openRoute("diagnostics") })
                "display-controls" -> GlassesScreen(model, { navigateLegacy(it) }, { openRoute(it) })
                    else -> Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("지원되지 않는 화면입니다.", style = MaterialTheme.typography.titleMedium)
                        ToolButton(onClick = { closeRoutes() }) { Text("기본 화면으로 돌아가기") }
                    }
                }
            } else if (model.onboarding) {
                OnboardingScreen(model, actions, { devices = true }, { openRoute(it) })
            } else {
                val workspaceStateKey = CompanionRoutePolicy.workspaceStateKey(tab)
                pages.SaveableStateProvider(workspaceStateKey) {
                    when (tab) {
                        CompanionRoutePolicy.ASSISTANT ->
                            AssistantScreen(model, actions, keyboardVisible, homeQuestionRequested = homeQuestionRequested,
                                onHomeQuestionOpened = { homeQuestionRequested = false; homeSubmitDraft = null },
                                homeSubmitDraft = homeSubmitDraft, openMemory = { source ->
                                model.memorySourceOpenRequested = source
                                selectWorkspace(CompanionRoutePolicy.KNOWLEDGE)
                            }) { openRoute(it) }
                        CompanionRoutePolicy.HOME ->
                            HomeScreen(model, { navigateLegacy(it) }, { openRoute(it) }, { devices = true }) { submit ->
                                homeSubmitDraft = model.phoneDraft.takeIf { submit && it.isNotBlank() }
                                homeQuestionRequested = true
                                openAssistant()
                            }
                        CompanionRoutePolicy.KNOWLEDGE -> ConversationScreen(model, actions, { openRoute(it) })
                        CompanionRoutePolicy.TOOLS -> ToolsScreen(model, { openRoute(it) }, { navigateLegacy(it) })
                        CompanionRoutePolicy.NEXUS -> SystemStatusScreen(model, phoneInput,
                            { navigateLegacy(it) }, { openRoute(it) }, { devices = true }, directNexus = true)
                        else -> SettingsScreen(model, actions, { openRoute(it) }, { destination ->
                            val detail = CompanionRoutePolicy.searchTabRoute(destination)
                            if (detail != null) openRoute(detail) else navigateLegacy(destination)
                        }, { model.replaySetup(); closeRoutes() })
                    }
                }
            }
        }
    }
    if (devices)
        ModalBottomSheet(onDismissRequest = { devices = false }) { DevicePicker(model, actions) }
    if (sources)
        ModalBottomSheet(onDismissRequest = { sources = false }) {
            var sourceTime by remember { mutableLongStateOf(System.currentTimeMillis()) }
            LaunchedEffect(Unit) {
                while (true) {
                    sourceTime = System.currentTimeMillis()
                    delay(1_000)
                }
            }
            Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
                Text("네이버지도 안내 선택", style = MaterialTheme.typography.headlineSmall)
                Note("회전 방향과 거리가 포함된 알림을 선택하세요. '내비게이션 중' 메시지만으로는 방향을 알 수 없습니다.", Modifier.padding(vertical = 12.dp))
                if (s.navigationEntries.isEmpty()) Note("아직 길 안내 알림을 받지 못했습니다")
                LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(s.navigationEntries, key = { it.key }) { entry ->
                        val current = entry.safeInstruction != null && entry.freshAt(sourceTime)
                        OutlinedCard(
                            enabled = current && s.notificationConnected,
                            onClick = { selectNavigation(entry.key) }
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    entry.sourceName + " · " + entry.title.ifBlank { "길 안내" },
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Note(entry.texts.filter { it != entry.title }.joinToString("\n"))
                                Text(
                                    if (
                                        entry.key == s.glasses.navigation.key &&
                                            s.glasses.navigation.enabled
                                    )
                                        "따라가는 중"
                                    else if (!current) "최신 갱신 대기" else "이 알림 따라가기",
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }
        }
    pendingNavigation?.let { consent ->
        AlertDialog(
            onDismissRequest = { pendingNavigation = null },
            title = { Text(if (consent.snapshot.recording) "기록을 종료하고 길 안내를 시작할까요?" else "자동 기록 재개를 취소하고 길 안내를 시작할까요?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("선택한 안내: " + consent.title)
                    Text(if (consent.snapshot.recording)
                        "확인 당시의 기록과 자동 재개를 중단합니다. 기록을 마친 뒤 같은 알림의 최신 방향·거리가 확인될 때만 30초 이내에 전환합니다."
                    else "대기 중인 자동 기록 재개를 취소하고 최신 방향·거리가 확인된 안내를 시작합니다.")
                    Note("연결이나 기록이 바뀌면 다시 선택해야 합니다. 실패하더라도 종료한 기록은 자동 재시작하지 않습니다.")
                }
            },
            confirmButton = { TextButton(onClick = {
                pendingNavigation = null
                model.attempt { model.service().requestNavigationSwitch(consent) }
            }) { Text(if (consent.snapshot.recording) "기록 종료 및 전환" else "자동 재개 취소 및 전환") } },
            dismissButton = { TextButton(onClick = { pendingNavigation = null }) { Text("취소") } }
        )
    }
    model.error?.let { message ->
        AlertDialog(
            onDismissRequest = { model.error = null },
            title = { Text("안내") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { model.error = null }) { Text("확인") } },
        )
    }
}

@Composable
private fun ConnectionManagementScreen(
    model: AppModel,
    connect: () -> Unit,
    diagnostics: () -> Unit,
) {
    val snapshot = model.state
    val state = snapshot.glasses
    val linked = state.link.phase == LinkPhase.FULL
    // A disconnected transport can still have an armed reconnect.
    val released = snapshot.available && state.link.phase == LinkPhase.DISCONNECTED &&
        !state.disconnecting && !state.link.reconnectWaiting
    val canRequestRelease = snapshot.available && !state.disconnecting && state.link.phase != LinkPhase.CLOSING
    var handoff by rememberSaveable { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val busy =
        state.link.phase in
            setOf(LinkPhase.CONNECTING, LinkPhase.SCANNING, LinkPhase.RETRY_WAIT, LinkPhase.CLOSING)
    LazyColumn(
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            OpticalPanel {
                Text(model.deviceName, style = MaterialTheme.typography.headlineSmall)
                Note(if (linked) "BLE·SPP 연결 · " + model.state.deviceSettings.readback.label else state.link.detail)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToolOutlinedButton(
                        onClick =
                            if (linked || state.link.phase == LinkPhase.BLE_ONLY) diagnostics
                            else connect,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            if (linked || state.link.phase == LinkPhase.BLE_ONLY) "연결 진단"
                            else if (busy) "연결 진행 상황" else "연결"
                        )
                    }
                }
                if (linked || state.link.phase == LinkPhase.BLE_ONLY) {
                    ToolOutlinedButton(onClick = connect, modifier = Modifier.fillMaxWidth()) {
                        Text("안경 선택 및 연결 상태")
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (!linked && state.link.phase != LinkPhase.BLE_ONLY) {
                    ToolOutlinedButton(onClick = diagnostics, modifier = Modifier.fillMaxWidth()) {
                        Text("연결 문제 해결")
                    }
                }
                if (linked || state.link.phase == LinkPhase.BLE_ONLY || busy || state.link.reconnectWaiting) {
                    ToolOutlinedButton(
                        onClick = { model.attempt { model.service().disconnect() } },
                        enabled = canRequestRelease,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(when {
                            state.disconnecting || state.link.phase == LinkPhase.CLOSING -> "연결 해제 중…"
                            state.link.reconnectWaiting -> "자동 재연결 중지"
                            else -> "연결 해제"
                        })
                    }
                    Note("연결을 해제하면 표시와 음성 수신이 끝나고 자동 재연결이 중지되며 페어링 기록은 유지됩니다. 이후 다른 기기로 연결을 전환할 수 있습니다.")
                }
            }
        }
        item {
            ContentCard {
                Text("공식 앱 / OpenRayneo 전환", style = MaterialTheme.typography.titleMedium)
                Note("계정 바인딩, 블루투스 페어링, 앱 기록을 삭제하지 마세요. 한 번에 한 앱만 안경에 연결합니다.")
                ToolOutlinedButton(
                    onClick = {
                        handoff = true
                        // disconnect() also forgets any pending recovery.
                        if (!released) model.attempt { model.service().disconnect() }
                    },
                    enabled = canRequestRelease,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("공식 앱으로 전환 준비") }
                if (handoff) {
                    if (released) {
                        Note("OpenRayneo 연결 및 자동 재연결 종료 상태입니다. 공식 앱의 근처 기기 권한을 허용한 뒤 공식 앱을 직접 열어 연결하세요.")
                        ToolOutlinedButton(onClick = {
                            context.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_SETTINGS))
                        }) { Text("휴대폰 앱 설정 열기") }
                    } else Note(when {
                        !snapshot.available -> "휴대폰 서비스 상태 미확인 · 연결 종료를 확인하세요."
                        state.link.reconnectWaiting -> "자동 재연결 대기 중 · 재연결 중지 후 전환하세요."
                        else -> "연결 종료를 확인한 후 공식 앱을 여세요."
                    })
                }
                ToolOutlinedButton(
                    onClick = {
                        handoff = false
                        context.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_SETTINGS))
                    },
                    enabled = released,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("OpenRayneo로 돌아오기 준비") }
                Note("돌아올 때는 공식 앱(기존 검증 앱 포함)의 시스템 앱 정보에서 강제 종료하고, 필요하면 근처 기기 권한을 일시적으로 끄세요. 이후 이 앱으로 돌아와 연결 버튼을 누르세요. 공식 앱 내부의 기기 삭제·바인딩 해제는 하지 마세요.")
            }
        }
    }
}

@Composable
private fun GlassesScreen(
    model: AppModel,
    navigate: (Int) -> Unit,
    configure: (String) -> Unit,
) {
    val state = model.state.glasses
    val linked = state.link.phase == LinkPhase.FULL
    LazyColumn(
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            OpticalPanel {
                Text(model.deviceName, style = MaterialTheme.typography.headlineSmall)
                Note(if (linked) "BLE·SPP 연결 · " + model.state.deviceSettings.readback.label else state.link.detail)
                ToolOutlinedButton(onClick = { configure("connection") }, modifier = Modifier.fillMaxWidth()) {
                    Text("안경 연결 관리")
                }
            }
        }
        item {
            OpticalPanel {
                SectionLabel("현재 화면 및 음성 제어")
                Note(if (linked) state.displayDescription else "현재 안경 표시 상태 미확인 · 통신 연결 후 확인하세요.")
                if (linked) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ToolOutlinedButton(onClick = { configure("navigation") }) { Text("길 안내") }
                        ToolOutlinedButton(onClick = { navigate(0) }) { Text("홈으로") }
                    }
                    if (model.state.wakeActive || model.state.wakePending)
                        TextButton(onClick = { model.attempt { model.service().cancelKoreanWake() } }) { Text("한국어 호출 중지") }
                    if (model.state.realtimeCaptionActive) {
                        Note(model.state.realtimeCaptionLabel)
                        TextButton(onClick = { model.attempt { model.service().stopRealtimeCaption() } }) { Text("실시간 자막 종료") }
                    } else ToolOutlinedButton(onClick = { configure("captions") }) { Text("실시간 자막") }
                    if (!model.state.realtimeCaptionActive && state.session?.mode == PageMode.PROMPT && state.session.phase == PagePhase.READY)
                        TextButton(onClick = { model.attempt { model.service().clearDisplay() } }) {
                            Text("화면 지우기 (음성 수신 유지)")
                        }
                    if (state.intent is DisplayIntent.Answer)
                        TextButton(
                            onClick = { model.attempt { model.service().dismissAnswer() } }
                        ) {
                            Text("안경 답변 종료")
                        }
                    if (state.session != null)
                        TextButton(onClick = { model.attempt { model.service().pausePrompt() } }) {
                            Text("표시 및 음성 수신 일시정지")
                        }
                }
            }
        }
        item { SectionLabel("안경 화면") }
        item { GlassesOutputPreview(state) }
        item {
            OpticalPanel {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Outlined.GraphicEq, null, tint = MaterialTheme.colorScheme.primary)
                    Column {
                        Text("안경 오디오", style = MaterialTheme.typography.titleSmall)
                        Note(state.audio.detail)
                    }
                }
                if (state.audio.phase == AudioPhase.RECEIVING) {
                    val levels = model.state.audioLevels
                    val channels =
                        if (levels.channels == 1) listOf("모노" to levels.left)
                        else listOf("채널 1" to levels.left, "채널 2" to levels.right)
                    channels.forEach { (label, rms) ->
                        Text(label, style = MaterialTheme.typography.labelSmall)
                        LinearProgressIndicator(
                            progress = {
                                ((20 * kotlin.math.log10(rms.coerceAtLeast(.00001)) + 60) / 60)
                                    .toFloat()
                                    .coerceIn(0f, 1f)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                Note("음량은 휴대폰에서만 계산하며 오디오를 저장하거나 업로드하지 않습니다.")
            }
        }


    }
}

@Composable
internal fun FeatureTile(
    title: String,
    subtitle: String,
    icon: ImageVector,
    modifier: Modifier,
    click: () -> Unit,
) {
    Card(
        onClick = click,
        modifier = modifier.heightIn(min = 124.dp),
        colors =
            CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            Text(title, style = MaterialTheme.typography.titleMedium)
            Note(subtitle)
        }
    }
}

/** Compact action with a readable label, purpose and navigation affordance. */
@Composable
internal fun FeatureLink(title: String, subtitle: String, icon: ImageVector, click: () -> Unit) {
    OutlinedCard(onClick = click, modifier = Modifier.fillMaxWidth()) {
        ListItem(headlineContent = { Text(title, style = MaterialTheme.typography.titleMedium) },
            supportingContent = { Text(subtitle) },
            leadingContent = { Icon(icon, null, tint = MaterialTheme.colorScheme.primary) },
            trailingContent = { Icon(Icons.Outlined.ChevronRight, null) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent))
    }
}

/** Optional background or setup detail; never use for required consent or warnings. */
@Composable
internal fun UiDetails(label: String, detail: String) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column {
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "$label 접기" else label)
        }
        if (expanded) Note(detail)
    }
}

@Composable
private fun DevicePicker(model: AppModel, actions: UiActions) {
    val s = model.state
    val ready = s.glasses.link.phase in setOf(LinkPhase.FULL, LinkPhase.BLE_ONLY)
    val connecting =
        s.glasses.link.phase in setOf(LinkPhase.CONNECTING, LinkPhase.RETRY_WAIT, LinkPhase.CLOSING)
    val scanning = s.glasses.link.phase == LinkPhase.SCANNING
    val releasing = s.glasses.disconnecting || s.glasses.link.phase == LinkPhase.CLOSING
    val canScan = !ready && !connecting && !scanning && !releasing
    // Scanning can discover selectable devices before it completes. Only the
    // repeated scan action is blocked; the existing selection flow stays open.
    val canSelect = s.available && model.bluetoothAllowed && !ready && !connecting && !releasing
    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            OpticalPanel {
                Text(if (ready) "현재 안경 연결" else "안경 연결하기", style = MaterialTheme.typography.headlineSmall)
                Text(deviceConnectionStatus(s).label, style = MaterialTheme.typography.titleSmall)
        Note("안경을 깨워 가까이 두세요. 기존 페어링은 유지됩니다.")
        if (s.glasses.link.lastFailure != null) Note("다른 앱이 연결을 점유한 경우에만 해당 앱의 안경 연결을 종료하고 다시 시도하세요. 페어링·계정·앱 데이터를 삭제하거나 안경을 초기화하지 마세요.")
        Text(s.glasses.link.detail, color = MaterialTheme.colorScheme.primary)
        s.glasses.link.lastFailure?.let { Note("최근 연결 원인: $it") }
        if (s.glasses.link.reconnectWaiting) Note("현재 안경은 미연결 상태입니다. 자동 재연결을 기다리거나 아래에서 다시 스캔하세요.")
                if (ready || connecting || scanning || releasing || s.glasses.link.reconnectWaiting)
                    ToolOutlinedButton(onClick = { model.attempt { model.service().disconnect() } },
                        enabled = s.available && !releasing, modifier = Modifier.fillMaxWidth()) {
                        Text(when {
                            releasing -> "연결 해제 중…"
                            s.glasses.link.reconnectWaiting -> "자동 재연결 중지"
                            scanning -> "스캔 취소"
                            ready -> "안경 연결 해제"
                            else -> "연결 취소"
                        })
                    }
            }
        }
        item {
        if (!model.bluetoothAllowed) {
            ToolButton(onClick = actions.scan, enabled = canScan, modifier = Modifier.fillMaxWidth()) {
                Text("근처 기기 허용 후 스캔")
            }
            TextButton(onClick = actions.appSettings) { Text("앱 권한 설정으로 이동") }
        } else {
            ToolButton(
                onClick = actions.scan,
                enabled = canScan && s.available,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.AutoMirrored.Outlined.BluetoothSearching, null)
                Spacer(Modifier.width(8.dp))
                Text(if (scanning) "안경 검색 중…" else "안경 스캔")
            }
        }
        if (connecting || scanning || releasing)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (!ready && !connecting) {
            item { SectionLabel("찾은 안경") }
            items(s.devices, key = { it.bluetooth.address }) { device ->
                OutlinedCard(
                    onClick = { model.connect(device, false) },
                    enabled = canSelect,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    ListItem(
                        headlineContent = { Text(device.name) },
                        supportingContent = { Text("탭하여 연결") },
                        leadingContent = { Icon(Icons.Outlined.Visibility, null) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                }
            }
        }
        if (s.devices.isEmpty() && model.bluetoothAllowed && canScan)
            item { Note("안경이 보이지 않으면 안경을 깨운 뒤 다시 스캔하세요.") }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun NavigationScreen(
    model: AppModel,
    actions: UiActions,
    sources: () -> Unit,
    follow: (String?) -> Unit,
    connect: () -> Unit,
) {
    val s = model.state
    val nav = s.glasses.navigation
    val entry = s.navigationEntries.firstOrNull { it.key == nav.key }
    var time by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val instruction = entry?.safeInstruction?.takeIf { nav.enabled && s.notificationConnected && entry.freshAt(time) }
    val candidates = s.navigationEntries.filter { it.safeInstruction != null && it.freshAt(time) }
    LaunchedEffect(entry?.updatedAt, nav.enabled, s.navigationEntries.isNotEmpty()) {
        if (nav.enabled || s.navigationEntries.isNotEmpty()) while (true) {
            time = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val scope = rememberCoroutineScope()
    val naverSection = remember { BringIntoViewRequester() }
    val kakaoSection = remember { BringIntoViewRequester() }
    val tmapSection = remember { BringIntoViewRequester() }
    val courseSection = remember { BringIntoViewRequester() }
    val setupSection = remember { BringIntoViewRequester() }
    val diagnosticsSection = remember { BringIntoViewRequester() }
    var setupExpanded by rememberSaveable { mutableStateOf(false) }
    var diagnosticsExpanded by rememberSaveable { mutableStateOf(false) }
    // Route forms stay composed while scrolling. Leaving the screen retains the
    // original GPS preview cleanup; scrolling to another section does not.
    Column(Modifier.fillMaxSize().imePadding()) {
      Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("안내 방식", style = MaterialTheme.typography.titleMedium)
            if (nav.enabled || s.navigationSwitchPending) {
                OpticalStateLine("네이버 안내 · " + s.navigationStatus,
                    if (s.navigationSwitchPending || instruction == null) OpticalStatusTone.WAITING else OpticalStatusTone.ACTIVE)
            }
            if (s.nativeStartTestPending) {
                Note(s.nativeStartTestStatus.ifBlank { "순정 내비 요청 처리 중" })
                ToolButton(onClick = { model.attempt { model.service().cancelNativeStartTest() } },
                    modifier = Modifier.fillMaxWidth()) { Text("순정 내비·시험 종료") }
            }
            if (model.offlineTracking) ToolOutlinedButton(onClick = { model.stopOfflineTracking() },
                modifier = Modifier.fillMaxWidth()) { Text("휴대폰 위치 갱신 종료") }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ToolOutlinedButton(onClick = { scope.launch { naverSection.bringIntoView() } }, modifier = Modifier.heightIn(min = 48.dp)) { Text("네이버지도 안내") }
                ToolOutlinedButton(onClick = { scope.launch { kakaoSection.bringIntoView() } }, modifier = Modifier.heightIn(min = 48.dp)) { Text("카카오 도보") }
                ToolOutlinedButton(onClick = { scope.launch { tmapSection.bringIntoView() } }, modifier = Modifier.heightIn(min = 48.dp)) { Text("TMAP 도보") }
                ToolOutlinedButton(onClick = { scope.launch { courseSection.bringIntoView() } }, modifier = Modifier.heightIn(min = 48.dp)) { Text("GPX · 오프라인 경로") }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { setupExpanded = true; scope.launch { setupSection.bringIntoView() } }) { Text("목적지·공급자 설정") }
                TextButton(onClick = { diagnosticsExpanded = true; scope.launch { diagnosticsSection.bringIntoView() } }) { Text("문제 해결") }
            }
        }
        Column(Modifier.bringIntoViewRequester(naverSection), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionLabel("네이버지도 안내")
            OpticalPanel {
                Text("네이버지도 실시간 안내", style = MaterialTheme.typography.titleMedium)
                if (instruction != null) {
                    OpticalStateLine("최신 방향·거리 알림 확인", OpticalStatusTone.READY)
                    Text(instruction.direction, style = MaterialTheme.typography.headlineSmall)
                    Text("${instruction.meters} m", style = MaterialTheme.typography.headlineMedium)
                    Note(entry!!.title)
                } else {
                    OpticalStateLine(if (nav.enabled) "유효한 안내 갱신 대기" else "안내 시작 전",
                        if (nav.enabled) OpticalStatusTone.WAITING else OpticalStatusTone.NEUTRAL)
                    Note(s.navigationStatus)
                    if (nav.enabled) Note("현재 방향·거리는 표시하지 않습니다. 휴대폰 지도 앱을 확인하세요.")
                }
                val frame = nav.frame
                if (
                    instruction != null && frame != null &&
                        (s.glasses.session?.mode != PageMode.NAVIGATION ||
                            s.glasses.session?.writtenContent?.text != frame)
                ) {
                    GridPreview(frame, "내비게이션 레이아웃 전송 대기")
                }
                Note("방향·거리 · 지도 없음")
            }
            if (nav.enabled) {
                SectionLabel("안경 화면")
                GlassesOutputPreview(s.glasses)
            }
            ContentCard {
                Text(
                    if (nav.enabled) "네이버지도 안내 연동" else "네이버지도 연결",
                    style = MaterialTheme.typography.titleMedium,
                )
                if (nav.enabled) {
                    Note("중지: 안경 안내만 종료")
                    UiDetails("음성 종료 명령", "기본 호출 후 '안경 알림 안내 종료해 줘'라고 요청할 수 있습니다. 실제 펌웨어 동작은 미검증입니다.")
                }
                Note(s.notificationReadStatus)
                if (model.notificationAllowed && (!s.notificationConnected || s.notificationReadPhase == NotificationReadPhase.FAILED)) {
                    ToolOutlinedButton(onClick = { model.attempt { NavigationNotifications.requestConnection(model.getApplication()) } },
                        modifier = Modifier.fillMaxWidth()) { Text("알림 연결 복구") }
                }
                if (
                    s.notificationReadPhase == NotificationReadPhase.FAILED &&
                        android.os.Build.MANUFACTURER.equals("xiaomi", true)
                ) {
                    Note("Xiaomi / HyperOS의 백그라운드 자동 시작 제한이 리스너 연결을 막을 수 있습니다. OpenRayneo의 '백그라운드 자동 시작'을 허용한 뒤 알림 읽기를 복구하세요.")
                    TextButton(onClick = actions.appSettings) { Text("앱 설정 확인") }
                }
                Note(s.navigationStatus)
                if (s.navigationSwitchStatus.isNotBlank()) Note(s.navigationSwitchStatus)
                if (s.navigationSwitchPending) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    ToolOutlinedButton(onClick = { model.attempt { model.service().cancelNavigationSwitch() } }) { Text("길 안내 전환 취소") }
                }
                if (entry != null && nav.enabled) {
                    val age = ((time - entry.updatedAt).coerceAtLeast(0) / 1000)
                    Note("최근 알림 수신: ${if (age < 60) "${age}초 전" else "${age / 60}분 전"} · 휴대폰 지도 앱의 실시간 안내를 기준으로 하세요")
                }
                if (!model.notificationAllowed)
                    ToolButton(
                        onClick = actions.notificationAccess,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("알림 접근 허용")
                    }
                else if (!nav.enabled && !s.navigationSwitchPending)
                    Column {
                        Note("네이버지도 안내 시작 필요")
                        if (NavigationFeed.PACKAGE !in model.installedMaps) Note("네이버지도 앱 설치가 필요합니다.")
                        else ToolButton(onClick = actions.openNaverMap, modifier = Modifier.fillMaxWidth()) { Text("네이버지도 열기") }
                        if (candidates.isNotEmpty() && s.notificationConnected) {
                            if (s.glasses.link.phase != LinkPhase.FULL || s.glasses.disconnecting)
                                ToolButton(onClick = connect, modifier = Modifier.fillMaxWidth()) { Text("안경 먼저 연결") }
                            else ToolButton(onClick = { if (candidates.size == 1) follow(candidates.single().key) else sources() },
                                modifier = Modifier.fillMaxWidth()) { Text("안경 방향·거리 안내 시작") }
                        } else Note("최신 방향·거리 안내 수신 대기")
                    }
                if (nav.enabled) {
                    if (s.glasses.link.phase != LinkPhase.FULL)
                        ToolButton(onClick = connect, modifier = Modifier.fillMaxWidth()) {
                            Text("안경 연결")
                        }
                    else {
                        Note(s.glasses.displayDescription)
                        if (
                            s.glasses.intent != DisplayIntent.Navigation ||
                                s.glasses.ownership != DisplayOwnership.APP ||
                                s.glasses.error != null
                        )
                            ToolButton(
                                onClick = { follow(null) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("안경 내비게이션 재개")
                            }
                    }

                }
            }
        if (candidates.size > 1 || nav.enabled && candidates.any { it.key != nav.key } && instruction == null) {
            OutlinedCard(onClick = sources) {
                ListItem(
                    headlineContent = { Text("네이버지도 안내 선택") },
                    supportingContent = {
                        Text(
                            if (s.navigationEntries.isEmpty()) "길 안내 알림 대기 중"
                            else "${candidates.size}개 최신 안내 · 탭하여 선택"
                        )
                    },
                    leadingContent = { Icon(Icons.Outlined.NotificationsNone, null) },
                    trailingContent = { Icon(Icons.Outlined.ChevronRight, null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
            }
        }
        }
        Column(Modifier.bringIntoViewRequester(kakaoSection), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel("카카오 도보 안내")
            KakaoNativeRoutingSettings(model, actions)
        }
        Column(Modifier.bringIntoViewRequester(tmapSection), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel("TMAP 도보 안내")
            TmapNativeRoutingSettings(model, actions)
        }
        Column(Modifier.bringIntoViewRequester(courseSection), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel("저장 경로 및 오프라인 계산")
            NaverWalkingCourseSettings(model)
        }
        if (!nav.enabled) {
            SectionLabel("안경 화면")
            GlassesOutputPreview(s.glasses)
        }
        ToolOutlinedButton(onClick = { setupExpanded = !setupExpanded },
            modifier = Modifier.fillMaxWidth().bringIntoViewRequester(setupSection)) {
            Text(if (setupExpanded) "길 안내 설정 접기" else "길 안내 설정 · 집/회사·경로 공급자")
        }
        val showSetup = setupExpanded || s.nativePresetPending
        if (showSetup) Note("변경 후 저장 필요")
        NativeNavigationPresetSettings(model, visible = showSetup)
        OfflineNativeRoutingSettings(model, actions, visible = showSetup)
        NaverPlaceLookupSettings(model, visible = showSetup)
        if (showSetup) {
            ContentCard {
                Text("안경으로 지도 자동 실행 (선택)", style = MaterialTheme.typography.titleMedium)
                val address = runCatching { model.service().authenticatedNavigationDevice }.getOrNull()
                val associated = NaverCompanionAccess.allowed(model.getApplication(), address)
                Note(if (associated) "자동 실행 등록됨" else "자동 실행 미등록")
                UiDetails("자동 실행 상세", "한 번 시스템 등록을 승인하면 안경의 명시적 길찾기 요청으로 네이버지도 백그라운드 실행을 시도합니다. 잠금 화면을 해제하거나 우회하지 않습니다. 등록은 기존 블루투스 연결과 별개입니다.")
                ToolButton(onClick = actions.registerNaverCompanion, enabled = address != null && !associated,
                    modifier = Modifier.fillMaxWidth()) { Text("현재 안경 시스템 등록 및 사용") }
                ToolOutlinedButton(onClick = actions.revokeNaverCompanion,
                    modifier = Modifier.fillMaxWidth()) { Text("자동 실행 사용 중지 및 등록 해제") }
                Note("신규 안내 알림만 표시 · 자동 실행 제한 시 휴대폰 알림")
            }
        }
        ToolOutlinedButton(onClick = { diagnosticsExpanded = !diagnosticsExpanded },
            modifier = Modifier.fillMaxWidth().bringIntoViewRequester(diagnosticsSection)) {
            Text(if (diagnosticsExpanded) "고급 진단 접기" else "고급 진단 · 연결 확인 및 시작 시험")
        }
        if (diagnosticsExpanded) {
            ContentCard {
                Text("네이버지도 수신 상태", style = MaterialTheme.typography.titleMedium)
                Note("방향·거리만 확인하며 해석할 수 없는 알림 원문은 저장하지 않습니다.")
                NavigationFeed.sources.filterKeys { it in model.installedMaps }.forEach { (pkg, label) ->
                    val evidence = s.navigationEvidence.firstOrNull { it.packageName == pkg }
                    val recent = candidates.any { it.packageName == pkg }
                    Text(label, style = MaterialTheme.typography.labelLarge)
                    Note(when {
                        !model.notificationAllowed -> "알림 접근 권한 필요"
                        !s.notificationConnected -> "알림 리스너 연결 대기"
                        recent -> "최신 방향·거리 인식 · 안경 안내 시작 가능"
                        (evidence?.recognized ?: 0) > 0 -> "방향·거리 인식했으나 최근 갱신 없음"
                        (evidence?.nowBarSteps ?: 0) > 0 -> "네이버 Now Bar 방향·거리 인식 · 전체 경로/지도는 미확보"
                        (evidence?.walkSteps ?: 0) > 0 -> "순정 도보 방향·거리 인식 · 전체 경로/지도는 미확보"
                        (evidence?.unrecognized ?: 0) > 0 -> "길 안내 상태 수신 · 방향/거리 또는 전체 경로 미확보"
                        (evidence?.observed ?: 0) > 0 -> "일반 알림만 확인 · 시스템 길 안내 알림 없음"
                        else -> "현재 수신된 알림 없음 · 지도 앱에서 안내 시작 확인"
                    })
                    evidence?.nowBarProgress?.let { Note("네이버 최신 경로 진행률: ${it}%") }
                }
                ToolOutlinedButton(onClick = { model.attempt { NavigationNotifications.refresh(model.getApplication(), foreground = true) } }, enabled = model.notificationAllowed) { Text("현재 알림 다시 확인") }
            }
            ContentCard {
                Text("순정 내비 연결 상태 · 먼저 확인", style = MaterialTheme.typography.titleMedium)
                Note("안경의 업데이트 경고가 실제 펌웨어 업데이트 필요를 뜻하지 않을 수 있습니다. 아래 지원 등록, 기기 회신, 위치 상태를 확인하세요.")
                Note(s.nativeNavigationReadiness.ifBlank { "연결 서비스 준비 대기" })
                ToolOutlinedButton(onClick = { model.attempt { model.service().refreshNativeNavigationSetup(requery = true) } },
                    enabled = s.available && !s.nativeStartTestPending,
                    modifier = Modifier.fillMaxWidth()) { Text("지원 등록 및 기능 조회 다시 확인") }
                TextButton(onClick = actions.locationPermission) { Text("정확한 위치 권한 허용") }
            }
            NativeNavigationStartTest(model)
            Note("네이버지도의 시스템 길 안내 알림에서 명확한 방향·거리가 확인될 때만 안경에 표시합니다. 실제 알림 형식은 아직 실기기 검증 전이며, 안내가 없거나 오래되면 휴대폰 네이버지도를 확인하세요.")
            ToolOutlinedButton(
                onClick = {
                    model.attempt {
                        NavigationNotifications.requestConnection(model.getApplication())
                    }
                },
                enabled = model.notificationAllowed,
            ) {
                Text("알림 읽기 복구")
            }
            Note("알림 권한과 추종 선택을 유지한 채 리스너를 다시 연결하고 현재 알림을 읽습니다.")
            Note("위의 안경 화면은 전송 결과에 따라서만 갱신되며 지도 앱 알림은 따로 표시됩니다. 종료되거나 연결이 끊기면 이전 화면을 현재 화면으로 간주하지 않습니다.")
        }
      }
      if (nav.enabled) Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
          Column(Modifier.fillMaxWidth()) {
              HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
              Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                  ToolButton(onClick = { model.attempt { model.service().stopNavigation() } },
                      modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("안경 안내 중지") }
                  Note("휴대폰 지도 앱의 길 안내는 계속됩니다.")
              }
          }
      }
    }
}

@Composable
private fun NativeNavigationStartTest(model: AppModel) {
    val s = model.state
    var consentEpoch by remember { mutableStateOf<String?>(null) }
    ContentCard {
        Text("순정 내비 상태 · 시작 시험", style = MaterialTheme.typography.titleMedium)
        Note("정지 상태 전용 · 실제 경로 안내 아님")
        Note(s.nativeStartTestStatus.ifBlank { "안경 연결 및 순정 PNG 프로파일 회신 필요" })
        ToolOutlinedButton(onClick = { consentEpoch = s.nativePresetConsentEpoch },
            enabled = s.nativeStartTestCanRun && !s.nativeStartTestPending,
            modifier = Modifier.fillMaxWidth()) { Text("순정 내비 시작 시험") }
        if (s.nativeStartTestPending) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            ToolOutlinedButton(onClick = { model.attempt { model.service().cancelNativeStartTest() } },
                modifier = Modifier.fillMaxWidth()) { Text("순정 내비/시험 종료") }
        }
        Note("시작 시험만 자동 종료")
    }
    consentEpoch?.let { epoch -> AlertDialog(
        onDismissRequest = { consentEpoch = null },
        title = { Text("정지 상태에서 순정 시작 시험을 실행할까요?") },
        text = { Text("이동 중에는 실행하지 마세요. 지도·길 안내를 시작하지 않으며 안경 화면만 잠시 예약합니다. 자동으로 종료 요청을 보내지만 실제 화면 종료는 직접 확인해야 합니다.") },
        confirmButton = { TextButton(onClick = {
            consentEpoch = null
            model.attempt { model.service().runNativeStartTest(epoch) }
        }) { Text("정지 상태에서 시험") } },
        dismissButton = { TextButton(onClick = { consentEpoch = null }) { Text("취소") } }
    ) }
}

@Composable
private fun KakaoNativeRoutingSettings(model: AppModel, actions: UiActions) {
    val context = model.getApplication<android.app.Application>()
    var saved by remember { mutableStateOf(runCatching { KakaoNativeRouteSettings.read(context) }.getOrNull()) }
    var enabled by remember { mutableStateOf(saved?.enabled == true) }
    var key by remember { mutableStateOf(saved?.key.orEmpty()) }
    var destination by remember { mutableStateOf("") }
    val s = model.state
    val idle = s.available && !s.nativeStartTestPending && !model.kakaoProviderCheckBusy
    val unchanged = saved?.let { it.enabled == enabled && it.key == key.trim() } == true
    // Provider credentials are optional setup, not a task-start prerequisite
    // for every navigation method. Explicit button remains visible when missing.
    var providerExpanded by rememberSaveable { mutableStateOf(false) }
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    ContentCard {
        Text("카카오맵 순정 도보 내비", style = MaterialTheme.typography.titleMedium)
        Note("도보 경로선 안내 · 배경지도 없음")
        Note(when {
            saved == null -> "설정을 읽지 못했습니다. 기존 값은 변경하지 않습니다."
            saved?.configured == true -> "카카오 공급자 설정됨 · 실제 경로 요청 결과는 별도"
            else -> "먼저 카카오 API 설정이 필요합니다."
        })
        ToolOutlinedButton(onClick = { providerExpanded = !providerExpanded },
            modifier = Modifier.fillMaxWidth()) {
            Text(if (providerExpanded) "카카오 API 설정 접기" else "카카오 API 설정")
        }
        if (providerExpanded || model.kakaoProviderCheckBusy || (saved != null && !unchanged)) {
        UiDetails("공급자 우선순위", "TMAP 선택을 해제한 상태에서 카카오를 선택하면 일반 순정 도보 및 집·회사 요청에 우선 사용합니다. 명시한 네이버 요청은 바꾸지 않으며 실패 시 다른 공급자로 자동 전환하지 않습니다.")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("카카오맵 선택", modifier = Modifier.weight(1f))
            Switch(enabled, { enabled = it }, enabled = saved != null && idle)
        }
        OutlinedTextField(key, { key = it }, label = { Text("카카오 REST API 키") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), enabled = saved != null && idle)
        Note("카카오디벨로퍼스 앱에서 카카오맵 API를 활성화한 뒤 REST API 키를 입력하세요. 키는 이 휴대폰의 암호화 저장소에만 저장합니다. 유료 API 사용 설정은 하지 않습니다.")
        ToolOutlinedButton(onClick = { model.attempt { uriHandler.openUri("https://developers.kakao.com/console/app") } },
            modifier = Modifier.fillMaxWidth()) { Text("카카오 개발자 앱 관리 열기") }
        Note("첫 활성화 앱의 무료 쿼터 여부와 도보 API 사용 권한을 확인하세요. 앱 키를 이 채팅이나 진단 보고서에 공유할 필요는 없습니다.")
        ToolButton(onClick = { model.attempt {
            check(!model.state.nativeStartTestPending)
            check(!model.kakaoProviderCheckBusy)
            val next = KakaoNativeRouteSettings.Config(enabled, key.trim())
            KakaoNativeRouteSettings.save(context, next)
            if (saved != next) model.resetKakaoProviderCheck()
            saved = KakaoNativeRouteSettings.read(context)
            model.service().refreshNativeNavigationSetup()
        } }, enabled = saved != null && idle && (!enabled || key.isNotBlank()),
            modifier = Modifier.fillMaxWidth()) { Text("선택 및 API 키 저장") }
        }
        TextButton(onClick = actions.locationPermission) { Text("정확한 위치 권한 허용") }
        OutlinedTextField(destination, { destination = it }, label = { Text("목적지 이름 또는 위도, 경도") },
            singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = idle)
        Note("경로 요청 시 현재 위치와 목적지를 카카오에 전송합니다.")
        ToolButton(onClick = { model.attempt { model.service().startKakaoNativeNavigation(destination) } },
            enabled = idle && unchanged && saved?.configured == true && destination.isNotBlank(),
            modifier = Modifier.fillMaxWidth()) { Text("카카오 도보 안내 시작") }
        if (s.nativeCandidateProvider == "kakao" && s.kakaoCandidates.isNotEmpty()) {
            Text("목적지 후보", style = MaterialTheme.typography.titleMedium)
            Note("목적지를 선택하세요. 음성 선택 가능 · 2분 후 만료")
            s.kakaoCandidates.forEachIndexed { index, candidate ->
                ToolOutlinedButton(onClick = { model.attempt { model.service().chooseKakaoCandidate(s.kakaoCandidateToken, candidate.id) } },
                    enabled = idle && unchanged, modifier = Modifier.fillMaxWidth()) {
                    Column {
                        Text("${index+1}. ${candidate.name}")
                        if (candidate.address.isNotBlank()) Text(candidate.address, style = MaterialTheme.typography.bodySmall)
                        candidate.distanceMeters?.let { Text("검색 기준 거리 ${it}m", style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
            TextButton(onClick = { model.attempt { model.service().cancelKakaoChoice() } }) { Text("목적지 선택 취소") }
        }
        if (s.nativeStartTestPending) ToolOutlinedButton(onClick = { model.attempt { model.service().cancelNativeStartTest() } }) { Text("순정 내비 종료·취소") }
        Note(s.nativeStartTestStatus.ifBlank { "연결 및 경로 준비 대기" })
        var verificationExpanded by rememberSaveable { mutableStateOf(false) }
        TextButton(onClick = { verificationExpanded = !verificationExpanded }) {
            Text(if (verificationExpanded) "카카오 API 검증 접기" else "카카오 API 검증")
        }
        if (verificationExpanded || model.kakaoProviderCheckBusy) {
            Note("도보 요청 1회 · API 쿼터 소모")
            UiDetails("검증 범위", "안경이나 GPS 없이 카카오 공식 예제 좌표로 실제 도보 API 1회 호출 및 PNG 생성을 확인합니다. API 쿼터가 소모됩니다.")
            ToolOutlinedButton(onClick = model::checkKakaoProvider,
                enabled = unchanged && saved?.configured == true && !model.kakaoProviderCheckBusy && !s.nativeStartTestPending,
                modifier = Modifier.fillMaxWidth()) { Text("카카오 API 독립 검증") }
            if (model.kakaoProviderCheckBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Note(model.kakaoProviderCheckStatus)
        } else if (!model.kakaoProviderCheckStatus.startsWith("카카오 API 독립 검증 미실행")) {
            Note(model.kakaoProviderCheckStatus)
        }
    }
}

@Composable
private fun TmapNativeRoutingSettings(model: AppModel, actions: UiActions) {
    val context = model.getApplication<android.app.Application>()
    var saved by remember { mutableStateOf(runCatching { TmapNativeRouteSettings.read(context) }.getOrNull()) }
    var enabled by remember { mutableStateOf(saved?.enabled == true) }
    var key by remember { mutableStateOf(saved?.key.orEmpty()) }
    var destination by remember { mutableStateOf("") }
    val s = model.state
    val configIdle = !s.nativeStartTestPending && !model.tmapProviderCheckBusy
    val idle = s.available && configIdle
    val unchanged = saved?.let { it.enabled == enabled && it.key == key.trim() } == true
    // Provider credentials are optional setup, not a task-start prerequisite
    // for every navigation method. Explicit button remains visible when missing.
    var providerExpanded by rememberSaveable { mutableStateOf(false) }
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    ContentCard {
        Text("TMAP 순정 도보 내비", style = MaterialTheme.typography.titleMedium)
        Note("도보 경로선 안내 · 배경지도 없음")
        Note(when {
            saved == null -> "설정을 읽지 못했습니다. 기존 값은 변경하지 않습니다."
            saved?.configured == true -> "TMAP 공급자 설정됨 · 실제 경로 요청 결과는 별도"
            else -> "먼저 TMAP API 설정이 필요합니다."
        })
        ToolOutlinedButton(onClick = { providerExpanded = !providerExpanded },
            modifier = Modifier.fillMaxWidth()) {
            Text(if (providerExpanded) "TMAP API 설정 접기" else "TMAP API 설정")
        }
        if (providerExpanded || model.tmapProviderCheckBusy || (saved != null && !unchanged)) {
        UiDetails("공급자 우선순위", "TMAP을 선택하면 기존 카카오/BRouter 설정을 유지하면서 일반 순정 도보 및 집·회사 요청에 우선 사용합니다. 명시한 네이버 요청은 바꾸지 않으며 실패 시 다른 공급자로 자동 전환하지 않습니다.")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("TMAP 선택", modifier = Modifier.weight(1f))
            Switch(enabled, { enabled = it }, enabled = saved != null && configIdle)
        }
        OutlinedTextField(key, { key = it }, label = { Text("TMAP App Key") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), enabled = saved != null && configIdle)
        Note("TMAP Free 상품에서 발급받은 App Key를 입력하세요. 키는 이 휴대폰의 암호화 저장소에만 저장합니다. 유료 API 사용 설정은 하지 않습니다.")
        ToolOutlinedButton(onClick = { model.attempt { uriHandler.openUri("https://openapi.sk.com/") } },
            modifier = Modifier.fillMaxWidth()) { Text("TMAP 개발자 앱 관리 열기") }
        Note("Free 상품과 남은 무료 한도를 먼저 확인하세요. 자동 재탐색은 하지 않습니다. 앱 키를 이 채팅이나 진단 보고서에 공유할 필요는 없습니다.")
        ToolButton(onClick = { model.attempt {
            check(!model.state.nativeStartTestPending)
            check(!model.tmapProviderCheckBusy)
            val next = TmapNativeRouteSettings.Config(enabled, key.trim())
            TmapNativeRouteSettings.save(context, next)
            if (saved != next) model.resetTmapProviderCheck()
            saved = TmapNativeRouteSettings.read(context)
            if (s.available) model.service().refreshNativeNavigationSetup()
        } }, enabled = saved != null && configIdle && (!enabled || key.isNotBlank()),
            modifier = Modifier.fillMaxWidth()) { Text("선택 및 API 키 저장") }
        }
        TextButton(onClick = actions.locationPermission) { Text("정확한 위치 권한 허용") }
        OutlinedTextField(destination, { destination = it }, label = { Text("목적지 이름 또는 위도, 경도") },
            singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = idle)
        Note("현재 위치·목적지 TMAP 전송 · 경로 사용 1시간 이내")
        ToolButton(onClick = { model.attempt { model.service().startTmapNativeNavigation(destination) } },
            enabled = idle && unchanged && saved?.configured == true && destination.isNotBlank(),
            modifier = Modifier.fillMaxWidth()) { Text("TMAP 도보 안내 시작") }
        if (s.nativeCandidateProvider == "tmap" && s.kakaoCandidates.isNotEmpty()) {
            Text("목적지 후보", style = MaterialTheme.typography.titleMedium)
            Note("목적지를 선택하세요. 음성 선택 가능 · 2분 후 만료")
            s.kakaoCandidates.forEachIndexed { index, candidate ->
                ToolOutlinedButton(onClick = { model.attempt { model.service().chooseKakaoCandidate(s.kakaoCandidateToken, candidate.id) } },
                    enabled = idle && unchanged, modifier = Modifier.fillMaxWidth()) {
                    Column {
                        Text("${index+1}. ${candidate.name}")
                        if (candidate.address.isNotBlank()) Text(candidate.address, style = MaterialTheme.typography.bodySmall)
                        candidate.distanceMeters?.let { Text("검색 기준 거리 ${it}m", style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
            TextButton(onClick = { model.attempt { model.service().cancelKakaoChoice() } }) { Text("목적지 선택 취소") }
        }
        if (s.nativeStartTestPending) ToolOutlinedButton(onClick = { model.attempt { model.service().cancelNativeStartTest() } }) { Text("순정 내비 종료·취소") }
        Note(s.nativeStartTestStatus.ifBlank { "연결 및 경로 준비 대기" })
        var verificationExpanded by rememberSaveable { mutableStateOf(false) }
        TextButton(onClick = { verificationExpanded = !verificationExpanded }) {
            Text(if (verificationExpanded) "TMAP API 검증 접기" else "TMAP API 검증")
        }
        if (verificationExpanded || model.tmapProviderCheckBusy) {
            Note("장소 검색·도보 요청 각 1회 · API 쿼터 소모")
            UiDetails("검증 범위", "안경이나 GPS 없이 공개 장소 검색 1회, 공식 예제 도보 경로 1회 및 PNG 생성을 각각 확인합니다. API 쿼터가 소모됩니다.")
            ToolOutlinedButton(onClick = model::checkTmapProvider,
                enabled = unchanged && saved?.key?.let(TmapWalkingRoute::validKey) == true && !model.tmapProviderCheckBusy && !s.nativeStartTestPending,
                modifier = Modifier.fillMaxWidth()) { Text("TMAP API 독립 검증") }
            if (model.tmapProviderCheckBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Note(model.tmapProviderCheckStatus)
        } else if (!model.tmapProviderCheckStatus.startsWith("TMAP API 독립 검증 미실행")) {
            Note(model.tmapProviderCheckStatus)
        }
    }
}

@Composable
private fun OfflineNativeRoutingSettings(model: AppModel, actions: UiActions, visible: Boolean = true) {
    val context = model.getApplication<android.app.Application>()
    var saved by remember { mutableStateOf(runCatching { OfflineNativeRouteSettings.read(context) }.getOrNull()) }
    var enabled by remember { mutableStateOf(saved?.enabled == true) }
    var home by remember { mutableStateOf(saved?.home.orEmpty()) }
    var company by remember { mutableStateOf(saved?.company.orEmpty()) }
    var destination by remember { mutableStateOf("") }
    if (!visible) return
    val wireReady = runCatching { model.service().nativeOfflineWireAvailable }.getOrDefault(false)
    ContentCard {
        Text("BRouter 순정 도보 내비 (별도 선택)", style = MaterialTheme.typography.titleMedium)
        Note("네이버가 아닌 오픈스트리트맵 기반 로컬 계산입니다. BRouter 및 지역 데이터를 직접 준비해야 합니다. 사용자가 이 공급자를 선택한 경우에만 목적지 좌표와 실측 GPS를 BRouter에 전달합니다. 네이버 요청은 자동 전환하지 않습니다.")
        if (saved == null) Note("기존 설정 읽기 실패 · 덮어쓰지 않음")
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text("오프라인 도보 경로 선택", modifier = Modifier.weight(1f))
            Switch(checked = enabled, onCheckedChange = { enabled = it }, enabled = saved != null && wireReady)
        }
        OutlinedTextField(home, { home = it }, singleLine = true, label = { Text("집 위도, 경도") },
            modifier = Modifier.fillMaxWidth(), enabled = saved != null && wireReady)
        OutlinedTextField(company, { company = it }, singleLine = true, label = { Text("회사 위도, 경도") },
            modifier = Modifier.fillMaxWidth(), enabled = saved != null && wireReady)
        ToolButton(onClick = { model.attempt {
            check(!model.state.nativeStartTestPending)
            val next = OfflineNativeRouteSettings.Config(enabled, home, company)
            OfflineNativeRouteSettings.save(context, next)
            saved = OfflineNativeRouteSettings.read(context)
            model.service().refreshNativeNavigationSetup()
        } }, enabled = saved != null && wireReady && !model.state.nativeStartTestPending,
            modifier = Modifier.fillMaxWidth()) { Text("선택 및 좌표 저장") }
        Note(if (wireReady)
            "안경의 집·회사 메뉴를 사용하려면 위의 순정 목적지 동기화도 완료해야 합니다. 도보 경로만 계산하며 기존 네이버 목적지와 설정은 그대로 유지됩니다."
            else "순정 이동수단·안내 상태의 정확한 통신값이 확인되기 전에는 활성화할 수 없습니다.")
        val unchanged = saved?.let { it.enabled == enabled && it.home == home.trim() && it.company == company.trim() } == true
        val s = model.state
        val canResolve = saved?.resolve(destination.trim()) != null
        TextButton(onClick = actions.locationPermission) { Text("정확한 위치 권한 허용") }
        OutlinedTextField(destination, { destination = it }, label = { Text("집·회사 또는 도착 위도, 경도") },
            singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = !s.nativeStartTestPending)
        Note("현재 GPS 위치에서 출발합니다. TMAP 또는 카카오가 선택되어 있으면 먼저 해당 선택을 해제하세요.")
        ToolButton(onClick = { model.attempt { model.service().startBRouterNativeNavigation(destination) } },
            enabled = wireReady && s.available && unchanged && canResolve && !s.nativeStartTestPending,
            modifier = Modifier.fillMaxWidth()) { Text("BRouter 도보 안내 시작") }
        Note(s.nativeStartTestStatus.ifBlank { "연결 및 경로 준비 대기" })
    }
}

@Composable
private fun NaverWalkingCourseSettings(model: AppModel) {
    // Also invalidate a pending current-position calculation before a route exists.
    DisposableEffect(model) { onDispose { model.stopOfflineTracking() } }
    var autoPreviewReroute by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) model.importWalkingCourse(uri)
    }
    val mapPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) model.selectBasemap(uri)
    }
    val course = model.walkingCourse
    val offline = model.offlineWalkingRoute
    var offlineExpanded by remember { mutableStateOf(false) }
    var tmapExpanded by remember { mutableStateOf(false) }
    // Manual test reuses the encrypted provider credential; no second key field.
    val tmapConfig = remember(model.tmapSettingsRevision) {
        runCatching { TmapNativeRouteSettings.read(model.getApplication<android.app.Application>()) }.getOrNull()
    }
    // Coordinates are not rememberSaveable or stored in app settings.
    var start by remember { mutableStateOf("") }
    var end by remember { mutableStateOf("") }
    ContentCard {
        Text("도보 경로 데이터", style = MaterialTheme.typography.titleMedium)
        Text("오프라인 도로 배경지도", style = MaterialTheme.typography.titleSmall)
        ToolOutlinedButton(onClick = { mapPicker.launch("*/*") },
            enabled = !model.basemapBusy && !model.state.nativeRoutePending,
            modifier = Modifier.fillMaxWidth()) {
            Text(if (model.basemapAvailable) "오프라인 지도 교체" else "오프라인 .map 파일 가져오기")
        }
        if (model.basemapBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        OpticalCheckRow(model.basemapEnabled, enabled = model.basemapAvailable &&
            !model.basemapBusy && !model.state.nativeRoutePending,
            onCheckedChange = { model.enableBasemap(it) }) {
            Text("새 BRouter·GPX 안경 안내에서 배경지도 사용")
        }
        Note("로컬 .map 파일만 사용 · 최대 1GiB · 원본 보존 · 카카오/TMAP 제외")
        Note("© OpenStreetMap contributors · ODbL · openstreetmap.org/copyright")
        var mapDetails by remember { mutableStateOf(false) }
        ToolOutlinedButton(onClick = { mapDetails = !mapDetails }, modifier = Modifier.fillMaxWidth()) {
            Text(if (mapDetails) "지도 상세 접기" else "지도 형식 및 라이선스")
        }
        if (mapDetails) Note("Mapsforge 0.25.0 · LGPL v3 (제4(d)/(e) 예외) · github.com/mapsforge/mapsforge/tree/0.25.0 · 앱 내 assets/licenses/mapsforge 라이선스 원문. 지도 없음·범위 밖·로딩 중에는 ROUTE ONLY 표시와 실제 경로선을 유지합니다.")
        Note("네이버지도 저장 코스 등 실제 GPX를 선택하세요. 좌표가 충분히 촘촘한 연속 코스는 실측 GPS로 따라갈 수 있습니다. 회전 지시·ETA·자동 재탐색은 없으며 출처와 보행 가능 여부를 직접 확인해야 합니다.")
        ToolButton(onClick = { picker.launch("*/*") }, enabled = !model.walkingCourseBusy, modifier = Modifier.fillMaxWidth()) { Text("GPX 코스 가져오기") }
        ToolOutlinedButton(onClick = { offlineExpanded = !offlineExpanded }, enabled = !model.walkingCourseBusy,
            modifier = Modifier.fillMaxWidth()) { Text(if (offlineExpanded) "오프라인 계산 접기" else "BRouter 오프라인 경로 계산 (선택형)") }
        if (offlineExpanded) {
            Note("네이버 기본 연동은 변경하지 않습니다. BRouter를 별도로 설치하고 지역 데이터 및 도보 프로필을 준비한 경우에만 선택할 수 있습니다. 입력한 두 좌표는 기기의 BRouter 앱에 전달되며 해당 앱이 로컬 계산 자료를 보관할 수 있습니다. 실시간 안내가 아닌 실제 계산 경로 확보 단계입니다.")
            OutlinedTextField(start, { start = it }, label = { Text("출발 위도, 경도") }, singleLine = true, enabled = !model.walkingCourseBusy, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(end, { end = it }, label = { Text("도착 위도, 경도") }, singleLine = true, enabled = !model.walkingCourseBusy, modifier = Modifier.fillMaxWidth())
            ToolButton(onClick = { model.calculateOfflineWalkingRoute(start, end) },
                enabled = !model.walkingCourseBusy && start.isNotBlank() && end.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("입력 좌표로 오프라인 경로 계산") }
            OpticalCheckRow(autoPreviewReroute, enabled = !model.offlineTracking && !model.walkingCourseBusy,
                onCheckedChange = { autoPreviewReroute = it }) {
                Text("실제 경로 이탈 시 1회 미리보기 재탐색")
                Note("같은 BRouter 공급자·원래 도착 좌표만 사용합니다.")
            }
            ToolOutlinedButton(onClick = { model.calculateOfflineFromCurrentPosition(end, autoPreviewReroute) },
                enabled = !model.walkingCourseBusy && end.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("현재 위치에서 경로 계산 및 미리보기") }
            Note("이 버튼은 기존 정확한 위치 권한과 실측 GPS를 사용합니다. 화면을 떠나면 미리보기 추적을 종료합니다. 안경 내비를 자동 시작하지 않습니다.")
        }
        ToolOutlinedButton(onClick = { tmapExpanded = !tmapExpanded },
            enabled = !model.walkingCourseBusy, modifier = Modifier.fillMaxWidth()) {
            Text(if (tmapExpanded) "TMAP 시험 접기" else "TMAP 실제 도보 경로 (선택형)")
        }
        if (tmapExpanded) {
            Note("위 TMAP API 설정에 저장한 키로 좌표 기반 경로를 한 번 요청합니다. 공급자 선택과 무관하며, 입력 좌표를 TMAP에 전송합니다. 자동 재요청이나 유료 상품 가입은 하지 않습니다.")
            if (tmapConfig?.key?.let(TmapWalkingRoute::validKey) != true) Note("TMAP API 설정에서 App Key를 먼저 저장하세요.")
            OutlinedTextField(start, { start = it }, label = { Text("출발 위도, 경도") }, singleLine = true,
                enabled = !model.walkingCourseBusy, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(end, { end = it }, label = { Text("도착 위도, 경도") }, singleLine = true,
                enabled = !model.walkingCourseBusy, modifier = Modifier.fillMaxWidth())
            ToolButton(onClick = { model.calculateTmapWalkingRoute(start, end) },
                enabled = !model.walkingCourseBusy && tmapConfig?.key?.let(TmapWalkingRoute::validKey) == true &&
                    start.isNotBlank() && end.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                Text("TMAP 실제 경로 요청 (1회)")
            }
        }
        if (model.walkingCourseBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        if (course != null) {
            if (offline != null) {
                Note(when (offline.provider) {
                    "gpx" -> "사용자가 가져온 GPX · 실제 코스 좌표 · 지도 공급사 미검증"
                    "tmap" -> "TMAP 도보 경로 · 시험용 1시간 이내 사용 · TMAP 제공 경로 데이터"
                    else -> "BRouter / © OpenStreetMap contributors · 네이버 경로가 아닙니다."
                })
                Note(if (offline.provider == "gpx") "코스 추종 전용 · 회전 지시 및 ETA 없음" else
                    "실제 계산된 회전 지점 ${offline.turns.size}개 · " +
                    (offline.estimatedSeconds?.let { "엔진 예상 소요 시간 ${kotlin.math.ceil(it / 60).toInt()}분" } ?: "예상 시간 미제공"))
                ToolOutlinedButton(onClick = { model.checkOfflineRoutePosition() },
                    enabled = !model.walkingCourseBusy && !model.offlineProgressBusy && !model.offlineTracking,
                    modifier = Modifier.fillMaxWidth()) { Text("현재 위치로 경로 진행 확인 (1회)") }
                ToolButton(onClick = { if(model.offlineTracking) model.stopOfflineTracking() else model.startOfflineTracking(autoPreviewReroute) },
                    enabled = !model.walkingCourseBusy && !model.offlineProgressBusy,
                    modifier = Modifier.fillMaxWidth()) { Text(if(model.offlineTracking) "실시간 위치 갱신 종료" else "실시간 위치 갱신 시작") }
                Note("위 위치 갱신은 휴대폰 미리보기입니다. 순정 내비는 별도로 시작합니다.")
                if(model.offlineRerouting) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                if(model.offlineRerouteStatus.isNotBlank()) Note(model.offlineRerouteStatus)
                val wireReady = runCatching { model.service().nativeOfflineWireAvailable }.getOrDefault(false)
                ToolButton(onClick = { model.attempt {
                    model.stopOfflineTracking()
                    model.service().startCalculatedOfflineNativeRoute(offline)
                } }, enabled = wireReady && model.state.nativeRouteCanPrepare &&
                    !model.state.nativeStartTestPending && !model.walkingCourseBusy && !model.offlineProgressBusy,
                    modifier = Modifier.fillMaxWidth()) {
                    Text(if (offline.provider == "gpx") "GPX 코스 따라가기 · 안경 시작" else "계산한 경로로 안경 순정 도보 내비 시작")
                }
                Note(if (wireReady)
                    "선택한 실제 경로와 실측 GPS를 사용합니다. 전경 위치 서비스가 필요합니다. 수동 시험에서는 자동 재탐색을 제공하지 않습니다. 배경지도는 BRouter·GPX 안경 화면에만 표시됩니다. GPX는 회전 지시·ETA가 없습니다."
                    else "순정 도보 이동수단·안내 상태의 정확한 통신값 확인 전에는 안경 전송을 차단합니다.")
                if(model.offlineTracking && model.offlineLiveMini==null) Note("유효한 경로상 GPS 위치 대기 중")
                model.offlineLiveMini?.let { bytes ->
                    val live = remember(bytes) { android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size)?.asImageBitmap() }
                    live?.let { Image(it, contentDescription="실측 위치 중심 경로", modifier=Modifier.width(184.dp).aspectRatio(184f/90f)) }
                    Note("실측 위치 중심 · 북쪽 위 · 배경지도 없음")
                }
                if(model.offlineProgressBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                model.offlineProgress?.let { progress ->
                    var current by remember(progress) { mutableStateOf(true) }
                    LaunchedEffect(progress) {
                        val remaining = NativePhoneGuidance.VALID_FOR_MS -
                            (android.os.SystemClock.elapsedRealtime()-progress.observedAtMs)
                        if(remaining>0) delay(remaining)
                        current=false
                    }
                    Note("측정 결과${if(current) "" else " (이전 위치)"} · 경로 남은 거리 ${progress.remainingMeters}m")
                    progress.nextTurnMeters?.let { Note("다음 엔진 회전 지점까지 ${it}m") }
                    progress.remainingEstimateSeconds?.let { Note("경로 시간 자료 기준 남은 예상 시간 ${kotlin.math.ceil(it / 60.0).toInt()}분") }
                }
            } else Note("사용자가 가져온 GPX 파일 · 미리보기 전용 (경로 길이 또는 좌표 간격 확인 필요)")
            Text("${course.points.size}개 좌표 · ${"%.2f".format(java.util.Locale.KOREA, course.lengthMeters / 1000.0)} km", style = MaterialTheme.typography.titleLarge)
            val preview = model.walkingCourseRaster
            if (preview != null) {
                // Display the actual bytes prepared for the stock view sizes.
                // The phone preview is not a claim of device acceptance.
                val overview = remember(preview) {
                    android.graphics.BitmapFactory.decodeByteArray(preview.overview, 0, preview.overview.size)?.asImageBitmap()
                }
                val mini = remember(preview) {
                    android.graphics.BitmapFactory.decodeByteArray(preview.mini, 0, preview.mini.size)?.asImageBitmap()
                }
                Text("전체 코스 PNG · 540 × 220", style = MaterialTheme.typography.titleSmall)
                overview?.let {
                    Image(it, contentDescription = "불러온 코스 전체 경로", modifier = Modifier.fillMaxWidth().aspectRatio(540f / 220f))
                }
                Text("소형 화면 크기 PNG · 184 × 90", style = MaterialTheme.typography.titleSmall)
                mini?.let {
                    Image(it, contentDescription = "불러온 코스 소형 화면 미리보기", modifier = Modifier.width(184.dp).aspectRatio(184f / 90f))
                }
                Note("원형은 시작점, 사각형은 끝점. 전체 코스의 실제 좌표 연결선만 그렸습니다. 소형 화면은 실시간 이동 지도나 현재 위치 표시가 아닙니다.")
            } else Note("순정 크기 PNG를 생성하지 못했습니다. 원본 코스 좌표는 유지됩니다.")
            val geometry = remember(course) { course.nativeGeometry() }
            Note(if (geometry == null) "순정 장면 규격에 맞지 않는 좌표 수 또는 범위 · 원본 코스는 보존됩니다." else "순정 장면용 경로 형상 준비 · 세션 및 실제 안내 연동 필요")
            Note("정적 코스 이미지에는 배경지도와 실시간 위치가 없습니다. 실제 좌표가 확보되고 명시적으로 시작한 경로만 안경 전송 대상으로 사용합니다.")
            ToolOutlinedButton(onClick = model::clearWalkingCourse, modifier = Modifier.fillMaxWidth()) { Text("불러온 코스 지우기") }
        }
    }
}

@Composable
private fun NativeNavigationPresetSettings(model: AppModel, visible: Boolean = true) {
    val context = model.getApplication<android.app.Application>()
    var saved by remember { mutableStateOf(runCatching { NativeNavigationPresets.read(context) }.getOrNull()) }
    var home by remember { mutableStateOf(saved?.home?.destination.orEmpty()) }
    var company by remember { mutableStateOf(saved?.company?.destination.orEmpty()) }
    var confirmEpoch by remember { mutableStateOf<String?>(null) }
    val s = model.state
    val unchanged = saved != null && home.trim() == saved?.home?.destination.orEmpty() &&
        company.trim() == saved?.company?.destination.orEmpty()
    if (!visible) return
    ContentCard {
        Text("집 · 회사 목적지", style = MaterialTheme.typography.titleMedium)
        Note("실제 장소 이름 또는 주소를 저장하면 안경 음성 호출에서 '집까지 길찾기 해 줘' 또는 '회사까지 길찾기 해 줘'를 사용할 수 있습니다. 선택한 실제 도보 경로 공급자가 필요합니다.")
        if (saved == null) Note("기존 목적지 설정을 읽지 못했습니다. 덮어쓰지 않았습니다.")
        OutlinedTextField(home, { home = it }, modifier = Modifier.fillMaxWidth(), label = { Text("집 목적지") }, singleLine = true, enabled = saved != null && !s.nativePresetPending)
        OutlinedTextField(company, { company = it }, modifier = Modifier.fillMaxWidth(), label = { Text("회사 목적지") }, singleLine = true, enabled = saved != null && !s.nativePresetPending)
        ToolButton(onClick = { model.attempt {
            check(!s.nativePresetPending)
            val next = NativeNavigationPresets.save(context, home, company)
            saved = next
            home = next.home?.destination.orEmpty()
            company = next.company?.destination.orEmpty()
            runCatching { model.service().cancelVoiceNavigationRequest() }
        } }, enabled = saved != null && !s.nativePresetPending && !unchanged, modifier = Modifier.fillMaxWidth()) { Text("휴대폰에 목적지 저장") }
        Note("빈 칸을 저장하면 휴대폰에서만 해당 목적지를 지웁니다. 안경 저장값은 자동 변경하지 않습니다.")
        HorizontalDivider()
        Text("순정 목적지 동기화 (개발 검증)", style = MaterialTheme.typography.titleMedium)
        Note("안경의 집·회사 슬롯을 모두 교체합니다. 주소 대신 목적지 ID만 보냅니다. 저장 실패 시 일부 값이 변경되었을 수 있으므로 자동 재전송하지 않습니다. 순정 경로 공급과 안경 내비 화면 실행은 아직 미완성입니다.")
        Note(if (s.nativePresetSyncedRevision != null && s.nativePresetSyncedRevision != saved?.revision)
            "휴대폰 목적지 변경 · 다시 동기화 필요" else s.nativePresetStatus.ifBlank { "안경 연결 후 동기화 가능" })
        ToolOutlinedButton(onClick = { confirmEpoch = s.nativePresetConsentEpoch },
            enabled = s.nativePresetCanSync && !s.nativePresetPending && unchanged && saved?.complete == true,
            modifier = Modifier.fillMaxWidth()) { Text("두 목적지 안경 동기화") }
        if (s.nativePresetPending) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        HorizontalDivider()
        Note("안경 집·회사 선택은 순정 내비 요청으로 처리합니다. 실제 경로 공급이 준비되지 않은 경우 휴대폰 지도 앱으로 자동 전환하지 않습니다.")
    }
    confirmEpoch?.let { epoch -> AlertDialog(
        onDismissRequest = { confirmEpoch = null },
        title = { Text("안경의 두 목적지를 교체할까요?") },
        text = { Text("집: " + saved?.home?.destination.orEmpty() + "\n회사: " + saved?.company?.destination.orEmpty() +
            "\n\n기존 안경의 집·회사 저장값을 교체하는 개발 검증입니다. 순정 화면 길 안내가 아직 작동한다는 뜻은 아닙니다.") },
        confirmButton = { TextButton(onClick = {
            confirmEpoch = null
            model.attempt { model.service().syncNativeNavigationPresets(checkNotNull(saved).revision, epoch) }
        }) { Text("교체 및 동기화") } },
        dismissButton = { TextButton(onClick = { confirmEpoch = null }) { Text("취소") } }
    ) }
}

@Composable
private fun NaverPlaceLookupSettings(model: AppModel, visible: Boolean = true) {
    val context = model.getApplication<android.app.Application>()
    var saved by remember { mutableStateOf(runCatching { NaverPlaceLookup.read(context) }.getOrDefault(NaverPlaceLookup.Config())) }
    var id by remember { mutableStateOf(saved.id) }
    var secret by remember { mutableStateOf(saved.secret) }
    var mode by remember { mutableStateOf(saved.defaultMode) }
    if (!visible) return
    ContentCard {
        Text("음성 길찾기 목적지 자동 확인 (선택)", style = MaterialTheme.typography.titleMedium)
        Note(if (saved.enabled) "지역 검색 API 설정됨 · 실제 인증 및 응답은 호출 시 확인합니다." else "기본값: 별도 API 없이 네이버지도 검색을 사용합니다.")
        Note("NAVER API HUB 인증 정보를 저장하면 명시적 길찾기 요청의 장소 이름만 네이버 지역 검색에 전달합니다. 서비스는 한시적 무료이며 향후 유료화될 수 있습니다. 직접 요금 조건을 확인하고 사용하세요. 현재 위치·대화 기록은 보내지 않습니다.")
        OutlinedTextField(id, { id = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Client ID") }, singleLine = true)
        OutlinedTextField(secret, { secret = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Client Secret") },
            singleLine = true, visualTransformation = PasswordVisualTransformation())
        Text("이동 수단을 말하지 않았을 때", fontWeight = FontWeight.Medium)
        for ((option, label) in listOf(NaverVoiceCommand.Mode.UNSPECIFIED to "지도 검색 화면", NaverVoiceCommand.Mode.WALK to "도보",
            NaverVoiceCommand.Mode.CAR to "자동차", NaverVoiceCommand.Mode.PUBLIC to "대중교통")) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = mode == option, onClick = { mode = option })
                Text(label, modifier = Modifier.clickable { mode = option })
            }
        }
        ToolButton(onClick = { model.attempt {
            require(id.isNotBlank() && secret.isNotBlank()) { "인증 정보를 모두 입력하세요." }
            val next = NaverPlaceLookup.Config(id.trim(), secret.trim(), mode)
            NaverPlaceLookup.save(context, next)
            runCatching { model.service().cancelVoiceNavigationRequest() }
            saved = next
        } }, modifier = Modifier.fillMaxWidth()) { Text("인증 정보 저장 및 사용") }
        ToolOutlinedButton(onClick = { model.attempt {
            NaverPlaceLookup.save(context, NaverPlaceLookup.Config())
            runCatching { model.service().cancelVoiceNavigationRequest() }
            saved = NaverPlaceLookup.Config(); id = ""; secret = ""; mode = saved.defaultMode
        } }, modifier = Modifier.fillMaxWidth()) { Text("지역 검색 사용 중지 및 인증 정보 삭제") }
        Note("복수·불일치 결과는 임의 선택하지 않고 네이버지도 검색 화면으로 전환합니다. 앱 호출은 실제 길 안내 시작과 다릅니다.")
    }
}
