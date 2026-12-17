// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

@Composable
internal fun OnboardingScreen(
    model: AppModel,
    actions: UiActions,
    connect: () -> Unit,
    configure: (String) -> Unit,
) {
    val step = model.onboardingStep
    val scroll = rememberScrollState()
    LaunchedEffect(step) { scroll.scrollTo(0) }
    val titles = listOf("OpenRayneo 시작하기", "안경 연결", "음성 인식 준비", "AI 연결 설정", "준비 상태 확인")
    val subtitles =
        listOf(
            "",
            "",
            "음성 모델 내장 · 직접 기록 시작",
            "",
            "",
        )
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("OpenRayneo", style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = model::finishSetup) { Text("나중에 설정") }
        }
        LinearProgressIndicator(
            progress = { (step + 1) / 5f },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        )
        Column(
            Modifier.weight(1f).verticalScroll(scroll).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                "설정 ${step + 1} / 5",
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelLarge,
            )
            Text(titles[step], style = MaterialTheme.typography.headlineLarge)
            if (subtitles[step].isNotBlank()) Note(subtitles[step])
            when (step) {
                0 -> {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        OpticalSignature(Modifier.size(120.dp))
                    }
                    SetupRow(Icons.Outlined.GraphicEq, "일상과 회의 기록", "안경 음성을 인식하고 필요한 정보를 찾아보기")
                    SetupRow(Icons.Outlined.AutoAwesome, "언제든 AI에게 질문", "연결한 AI 서비스 또는 컴퓨터에 작업 요청")
                    SetupRow(Icons.Outlined.Tune, "직접 제어", "표시와 음성 수신은 언제든 일시정지 가능")
                    RecommendedSettingsCard(model)
                }
                1 -> {
                    OpticalPanel {
                        GlassesArtwork(
                            Modifier.fillMaxWidth().height(110.dp),
                            MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            if (model.state.available && model.state.glasses.link.phase == LinkPhase.FULL && !model.state.glasses.disconnecting) "통신 연결됨"
                            else "연결 전 준비",
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Note("1. 안경을 깨워 휴대폰 가까이 두기\n2. 공식 앱이나 컴퓨터와의 안경 연결 끊기\n3. 휴대폰에서 시스템 페어링 안내 확인")
                        ToolButton(onClick = connect, modifier = Modifier.fillMaxWidth()) {
                            Text(
                                if (model.state.glasses.link.phase == LinkPhase.FULL) "연결 보기"
                                else "안경 연결"
                            )
                        }
                    }
                    Note("'근처 기기' 권한은 연결할 때만 요청합니다. 연결하지 않아도 어시스턴트를 먼저 설정할 수 있습니다.")
                }
                2 -> {
                    OpticalPanel {
                        Text(if (model.state.conversation.modelReady) "음성 인식 준비됨" else "음성 인식 설정 필요", style = MaterialTheme.typography.titleMedium)
                        Note("음성 모델 내장 · 추가 다운로드 불필요")
                        if (!model.state.conversation.modelReady)
                            ToolOutlinedButton(onClick = { configure("voice-asr") }, modifier = Modifier.fillMaxWidth()) { Text("음성 상태 확인") }
                        Note("원본 음성 보존 및 AI 전송 범위는 음성·기억 설정에서 확인할 수 있습니다.")
                    }
                }
                3 -> {
                    SetupOption(
                        "로컬 Agent",
                        "로컬 엔드포인트를 켜고 DSH Go 플러그인에서 안경을 연결하세요.",
                        model.state.agentServer.enabled,
                        Icons.Outlined.Smartphone,
                    ) {
                        configure("agent-api")
                    }
                    SetupOption(
                        "컴퓨터 Codex",
                        "컴퓨터가 생성한 설정 파일을 가져오거나 연결 매개변수를 입력하세요. USB 연동 시 컴퓨터에서 포워딩을 켜야 합니다.",
                        model.config.optString("codexToken").isNotBlank(),
                        Icons.Outlined.Computer,
                    ) {
                        configure("computer")
                    }
                    UiDetails("AI 연결 상세", "로컬 Agent의 의미 전략과 모델은 DSH Go에서 설정합니다. 기록 요약 모델은 '음성 및 요약' 설정에서 따로 설정할 수 있습니다. 휴대폰 음성 입력은 앱 내장 음성 인식 모델을 사용합니다.")
                }
                4 -> {
                    OpticalPanel {
                        CompletionRow(
                            "안경 연결",
                            model.state.glasses.link.phase == LinkPhase.FULL,
                            "연결됨",
                            "나중에 연결",
                        )
                        CompletionRow("음성 인식", model.speechConfigured, "선택한 모델 확보 또는 외부 설정됨", "음성 인식 설정 확인")
                        CompletionRow("기록 엔진", model.state.conversation.modelReady, "초기화 완료", "초기화 상태 확인")
                        CompletionRow(
                            "로컬 Agent",
                            model.state.agentServer.enabled && model.state.agentServer.pollRecent,
                            "최근 요청 수신 확인 · 모델 응답은 별도",
                            if (model.state.agentServer.enabled) "연결 켜짐 · 요청 수신 대기" else "선택 사항, 나중에 설정",
                        )
                        CompletionRow(
                            "컴퓨터 Codex",
                            model.config.optString("codexToken").isNotBlank(),
                            "설정 저장됨",
                            "선택 사항, 나중에 설정",
                        )
                    }
                    ContentCard {
                        Text("안경 표시 확인", style = MaterialTheme.typography.titleMedium)
                        UiDetails("진단 방법", "기기 진단의 테스트 알림을 안경에서 직접 확인하세요. AI 응답 진단은 AI 화면에서 별도로 실행합니다.")
                        ToolOutlinedButton(onClick = { configure("diagnostics") }) { Text("안경 출력 테스트") }
                    }
                    if (!model.backgroundNotifications)
                        ContentCard {
                            Text("백그라운드에서도 연결 상태 확인", style = MaterialTheme.typography.titleMedium)
                            Note("상태 알림을 허용하면 시스템 알림 표시줄에서 안경 연결을 확인하고 서비스를 중지할 수 있습니다.")
                            ToolOutlinedButton(onClick = actions.notificationPermission) {
                                Text("상태 알림 허용")
                            }
                        }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (step > 0) ToolOutlinedButton(onClick = { model.step(step - 1) }) { Text("이전") }
            ToolButton(
                onClick = { if (step == 4) model.finishSetup() else model.step(step + 1) },
                modifier = Modifier.weight(1f).heightIn(min = 52.dp),
            ) {
                Text(if (step == 0) "설정 시작" else if (step == 4) "OpenRayneo 시작" else "계속")
            }
        }
    }
}

@Composable
private fun SetupRow(icon: ImageVector, title: String, description: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Note(description)
        }
    }
}

@Composable
private fun SetupOption(
    title: String,
    description: String,
    saved: Boolean,
    icon: ImageVector,
    click: () -> Unit,
) {
    ContentCard {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
        Text(title, style = MaterialTheme.typography.titleLarge)
        Note(description)
        if (saved) StatusPill("설정 저장됨")
        ToolOutlinedButton(onClick = click, modifier = Modifier.fillMaxWidth()) {
            Text(if (saved) "설정 보기" else "설정: $title")
        }
    }
}

@Composable
private fun CompletionRow(title: String, done: Boolean, complete: String, incomplete: String) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            if (done) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
            null,
            tint =
                if (done) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Note(if (done) complete else incomplete)
        }
    }
}

@Composable
internal fun SettingsScreen(
    model: AppModel,
    actions: UiActions,
    open: (String) -> Unit,
    navigate: (Int) -> Unit,
    replay: () -> Unit,
) {
    // One visible entry definition owns its destination, aliases and live summary.
    // The search and ordinary menu use the very same actions.
    var query by rememberSaveable { mutableStateOf("") }
    val terms = CompanionRoutePolicy.searchTerms(query)
    fun row(feature: CompanionRoutePolicy.Feature): SettingsDestination {
        val entry = checkNotNull(feature.setting)
        val summary = when (feature.id) {
            "model" -> model.aiStatus
            "computer" -> if (model.state.computerConnected) "연결됨" else "연결 설정 필요"
            "agent-api" -> model.state.agentServer.receiverStatus
            "app-update" -> model.updateCheck.summary
            else -> entry.detail
        }
        val icon = when (feature.id) {
            "model" -> Icons.Outlined.Smartphone
            "computer" -> Icons.Outlined.Computer
            "agent-api" -> Icons.Outlined.Hub
            "voice-asr" -> Icons.Outlined.Mic
            "voice-settings" -> Icons.Outlined.Mic
            "korean-wake" -> Icons.Outlined.Mic
            "feature-controls" -> Icons.Outlined.Tune
            "voice-alerts" -> Icons.Outlined.Mic
            "voice-focus" -> Icons.Outlined.NotificationsNone
            "voice-output" -> Icons.Outlined.Visibility
            "phone-notifications" -> Icons.Outlined.NotificationsNone
            "voice-memory" -> Icons.Outlined.People
            "about-you" -> Icons.Outlined.People
            "voice-recording" -> Icons.Outlined.Mic
            "voice-summary" -> Icons.Outlined.Description
            "voice-profiles" -> Icons.Outlined.People
            "record-migration" -> Icons.Outlined.FolderOpen
            "connection" -> Icons.Outlined.Bluetooth
            "device-settings" -> Icons.Outlined.Settings
            "content" -> Icons.Outlined.Dashboard
            "teleprompter" -> Icons.Outlined.Description
            "diagnostics", "system-status" -> Icons.Outlined.Tune
            "korean-glyphs" -> Icons.Outlined.Visibility
            "app-update" -> Icons.Outlined.Settings
            else -> Icons.Outlined.Settings
        }
        // Match the same stable catalogue fields as settingShortcuts; never index live status.
        return SettingsDestination(entry.title, summary, icon, entry.aliases, id = feature.id, searchDetail = entry.detail,
            symbol = settingsDestinationSymbol(feature.id)) {
            open(checkNotNull(feature.route))
        }
    }
    val catalogGroups = (if (terms.isEmpty()) CompanionRoutePolicy.primarySettings else CompanionRoutePolicy.settings)
        .filter { it.id != "app-update" || AppUpdate.supported }
        .groupBy { checkNotNull(it.setting).group }
    val groupOrder = listOf("연결 기기", "AI 및 서비스", "입력 및 출력", "자동화 및 알림",
        "데이터 및 보안", "Nexus · 진단 및 복구")
    val groups = catalogGroups.filterKeys { it != "앱 환경" }.entries
        .sortedBy { (group, _) -> groupOrder.indexOf(group).let { if (it < 0) Int.MAX_VALUE else it } }
        .map { (group, entries) -> group to entries.map(::row) } + listOf(
        "권한 및 동의" to listOf(
            SettingsDestination("근처 기기", if (model.bluetoothAllowed) "허용됨" else "안경 연결 시 필요",
                Icons.Outlined.Bluetooth, "블루투스") { actions.appSettings() },
            SettingsDestination("위치 접근 권한", "현재 위치 · 날씨 · 길 안내",
                Icons.Outlined.NearMe, "GPS 현재 위치 날씨") { actions.locationPermission() },
            SettingsDestination("알림 접근 권한", if (model.notificationAllowed) "허용됨 · ${model.state.notificationReadStatus}" else "내비게이션 추종 시 필요",
                Icons.Outlined.NotificationsNone, "알림 읽기") { actions.notificationAccess() },
            SettingsDestination("백그라운드 상태 알림", if (model.backgroundNotifications) "허용됨" else "선택 사항 · 미허용",
                Icons.Outlined.NotificationsActive, "알림 권한") {
                if (model.backgroundNotifications) actions.appSettings() else actions.notificationPermission()
            },
        ),
        "앱 환경" to (catalogGroups["앱 환경"].orEmpty().map(::row) +
            SettingsDestination("사용 안내 다시 보기", "", Icons.Outlined.Explore, "온보딩 앱 정보", open = replay)),
    )
    val matches = groups.mapNotNull { (group, rows) ->
        val filtered = rows.filter { row ->
            CompanionRoutePolicy.matches(terms, group, row.title, row.aliases, row.searchDetail)
        }
        if (filtered.isEmpty()) null else group to filtered
    }
    val shortcuts = CompanionRoutePolicy.toolShortcuts(terms).map { feature ->
        val entry = checkNotNull(feature.tool)
        val icon = when (feature.id) {
            "navigation" -> Icons.Outlined.NearMe
            "content-tasks" -> Icons.Outlined.Checklist
            "content-schedule" -> Icons.Outlined.CalendarToday
            "content-weather" -> Icons.Outlined.WbSunny
            "phone-media" -> Icons.Outlined.PlayArrow
            "local-clock" -> Icons.Outlined.Timer
            "records" -> Icons.Outlined.Description
            "teleprompter" -> Icons.Outlined.Description
            "korean-wake" -> Icons.Outlined.Mic
            "display-controls" -> Icons.Outlined.Visibility
            else -> Icons.Outlined.GraphicEq
        }
        SettingsDestination(entry.title, listOf(entry.group, entry.detail).filter { it.isNotBlank() }.joinToString(" · "),
            icon, entry.aliases, id = feature.id, symbol = settingsDestinationSymbol(feature.id)) {
            feature.route?.let(open) ?: feature.tab?.let(navigate)
        }
    }
    val showAppearance = CompanionRoutePolicy.matches(terms, "시스템 화면 모드 테마 다크 라이트 색상")
    Column(
        Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OpticalSearchField(query, { query = it }, "설정 찾기")
        if (terms.isEmpty()) {
            SectionLabel("기기 및 시스템 상태")
            SettingsGroup {
                SettingsRow("기기 관리", "안경 연결 · 화면 · 오디오 · 컴퓨터", Icons.Outlined.Bluetooth) { open("device-overview") }
                SettingsRow("Nexus", "시스템 현황 · 기능 관계 · 진단 및 복구", Icons.Outlined.Hub) { open("nexus") }
            }
        }
        if (terms.isNotEmpty()) Note("검색 결과 ${matches.sumOf { it.second.size } + shortcuts.size + if (showAppearance) 1 else 0}개")
        matches.forEach { (group, rows) ->
            SectionLabel(group)
            SettingsGroup {
                rows.forEach { row -> key(row.id) { SettingsRow(row.title, row.summary, row.icon, symbol = row.symbol, click = row.open) } }
            }
        }
        if (shortcuts.isNotEmpty()) {
            SectionLabel("기능·지식 바로가기")
            SettingsGroup {
                shortcuts.forEach { row -> key(row.id) { SettingsRow(row.title, row.summary, row.icon, symbol = row.symbol, click = row.open) } }
            }
        }
        if (matches.isEmpty() && shortcuts.isEmpty() && !showAppearance) {
            Note("일치하는 설정이 없습니다.")
            ToolOutlinedButton(onClick = { query = "" }, modifier = Modifier.fillMaxWidth()) { Text("전체 설정 보기") }
        }
        if (showAppearance) {
        SectionLabel("화면 모드")
        OpticalPanel {
            Column(Modifier.fillMaxWidth().selectableGroup()) {
                listOf("system" to "시스템 설정 따르기", "light" to "라이트", "dark" to "다크").forEach { (key, title) ->
                    OpticalRadioRow(selected = model.appearance == key, onClick = { model.changeAppearance(key) },
                        label = title, labelStyle = MaterialTheme.typography.bodyLarge)
                }
            }
        }
        }
        if (terms.isEmpty()) Note(
            "OpenRayneo ${BuildConfig.VERSION_NAME} · 빌드 ${BuildConfig.GIT_COMMIT} (${BuildConfig.VERSION_CODE})",
            Modifier.padding(vertical = 12.dp),
        )
    }
}

// The same feature keeps its command glyph in the settings catalogue and tool search.
// Match the existing function screen vocabulary; labels remain the primary description.
private fun settingsDestinationSymbol(id: String): OpticalCommand? = when (id) {
    "captions" -> OpticalCommand.CAPTION
    "teleprompter" -> OpticalCommand.PROMPTER
    "navigation" -> OpticalCommand.ROUTE
    "local-clock" -> OpticalCommand.CLOCK
    "records" -> OpticalCommand.RECORD
    "korean-wake" -> OpticalCommand.WAKE
    "voice-output", "display-controls" -> OpticalCommand.DISPLAY
    else -> null
}

private data class SettingsDestination(
    val title: String,
    val summary: String,
    val icon: ImageVector,
    val aliases: String,
    val id: String = title,
    val searchDetail: String = "",
    val symbol: OpticalCommand? = null,
    val open: () -> Unit,
)

@Composable
private fun SettingsGroup(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = OpticalFrameShape,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(content = content)
    }
}

@Composable
private fun SettingsRow(title: String, summary: String, icon: ImageVector,
                        symbol: OpticalCommand? = null, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val compact = LocalConfiguration.current.screenWidthDp <= 360 || LocalDensity.current.fontScale > 1.3f
    val horizontalInset = if (compact) 8.dp else 12.dp
    val iconWidth = if (compact) 24.dp else 32.dp
    val rowGap = if (compact) 8.dp else 12.dp
    val frame = if (focused) Modifier.border(2.dp, colors.primary, OpticalControlShape) else Modifier
    // Keep the reading plane wide at large font scales; the row itself is the action.
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(OpticalControlShape)
            .background(opticalPressFill(pressed, colors.surfaceContainerLowest, colors.surfaceContainerHigh))
            .then(frame)
            .clickable(interactionSource = interaction, indication = androidx.compose.foundation.LocalIndication.current,
                role = Role.Button, onClick = click)
            .padding(horizontal = horizontalInset, vertical = 10.dp),
        verticalAlignment = if (compact) Alignment.Top else Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(rowGap),
    ) {
        Box(Modifier.size(iconWidth), contentAlignment = Alignment.Center) {
            if (symbol != null) OpticalCommandGlyph(symbol, colors.primary, Modifier.size(23.dp))
            else Icon(icon, null, tint = colors.primary, modifier = Modifier.size(23.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
            if (summary.isNotBlank()) Text(summary, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        if (!compact) Icon(Icons.Outlined.ChevronRight, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
    }
    HorizontalDivider(Modifier.padding(start = horizontalInset + iconWidth + rowGap, end = horizontalInset), color = colors.outlineVariant)
}

@Composable
internal fun ConfigurationScreen(model: AppModel, mobile: Boolean, importConfig: () -> Unit) {
    if (mobile) { ModelSelectionScreen(model); return }

    val urlKey = if (mobile) "modelUrl" else "codexUrl"
    val nameKey = if (mobile) "modelName" else "codexCwd"
    val secretKey = if (mobile) "modelKey" else "codexToken"
    val url = model.formDrafts[urlKey].orEmpty()
    val name = model.formDrafts[nameKey].orEmpty()
    val secret = model.formDrafts[secretKey].orEmpty()
    var showSecret by remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    val localModel = mobile && MobileModelEndpoint.isLocalAddress(url)
    val ready = url.isNotBlank() && (secret.isNotBlank() || localModel) && (!mobile || name.isNotBlank())
    Column(
        Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        OpticalPanel {
            Text("컴퓨터 연결", style = MaterialTheme.typography.headlineSmall)
            Note(when {
                !model.state.available -> "서비스 상태 미확인"
                model.state.computerConnected -> "컴퓨터 연결 확인"
                model.config.optString("codexUrl").isNotBlank() && model.config.optString("codexToken").isNotBlank() -> "설정 저장됨 · 연결 미확인"
                else -> "연결 설정 필요"
            })
            Note(if (url != model.config.optString(urlKey) || name != model.config.optString(nameKey) || secret != model.config.optString(secretKey)) "저장되지 않은 입력이 있습니다." else "저장된 설정")
        }
        Note(
            if (mobile) "앱 내 기록 요약에 사용되며 Chat Completions 호환 클라우드 또는 휴대폰 로컬 서비스를 지원합니다. 로컬 서비스에 인증이 없으면 API Key를 비워 둘 수 있습니다."
            else "먼저 컴퓨터에서 OpenRayneo의 Codex 연결 스크립트를 실행한 뒤 생성된 설정을 가져오세요. USB 모드는 포트 포워딩도 켜야 합니다."
        )
        if (!mobile) {
            ToolButton(onClick = importConfig, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Outlined.FileOpen, null)
                Spacer(Modifier.width(8.dp))
                Text("컴퓨터 설정 파일 가져오기")
            }
            Note("OpenRayneo-setup.json을 선택하세요. 액세스 자격 증명이 들어 있으므로 가져온 뒤 다운로드 폴더의 사본을 삭제하세요.")
            HorizontalDivider()
            Text("또는 직접 입력", style = MaterialTheme.typography.titleMedium)
        }
        OutlinedTextField(
            url,
            { model.formDrafts[urlKey] = it },
            Modifier.fillMaxWidth(),
            label = { Text(if (mobile) "서비스 주소" else "컴퓨터 서비스 주소") },
            keyboardOptions =
                KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
            placeholder = { Text(if (mobile) "https://서비스 제공자/v1" else "ws://127.0.0.1:4500") },
            singleLine = true,
            supportingText = {
                Text(if (mobile) "원격은 HTTPS 사용, 휴대폰 로컬은 HTTP 가능. 키를 주소에 넣지 마세요" else "USB: 로컬 주소, 무선 연결: 다음 사용 WSS")
            },
        )
        OutlinedTextField(
            name,
            { model.formDrafts[nameKey] = it },
            Modifier.fillMaxWidth(),
            label = { Text(if (mobile) "모델 이름" else "컴퓨터 작업 디렉터리 (선택)") },
            singleLine = true,
        )
        OutlinedTextField(
            secret,
            { model.formDrafts[secretKey] = it },
            Modifier.fillMaxWidth(),
            label = { Text(if (mobile && localModel) "API Key (로컬 서비스는 비워 둘 수 있음)" else if (mobile) "API Key" else "연결 토큰") },
            keyboardOptions =
                KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Done,
                ),
            keyboardActions = KeyboardActions(onDone = { keyboard?.hide() }),
            visualTransformation =
                if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
            singleLine = true,
            trailingIcon = {
                IconButton(onClick = { showSecret = !showSecret }) {
                    Icon(
                        if (showSecret) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                        if (showSecret) "키 숨기기" else "키 보기",
                    )
                }
            },
        )
        ToolButton(
            onClick = {
                model.saveConfig(
                    if (mobile) mapOf("modelUrl" to url, "modelName" to name, "modelKey" to secret)
                    else mapOf("codexUrl" to url, "codexCwd" to name, "codexToken" to secret)
                )
            },
            enabled = ready,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        ) {
            Text("설정 저장")
        }
        Note("자격 증명은 Android Keystore로 암호화 저장됩니다. 저장해도 모델 요청이나 컴퓨터 작업은 실행되지 않으며 연결 결과는 어시스턴트 탭에서 확인하세요.")
        if (!mobile)
            ContentCard {
                Text("USB 연결 단계", style = MaterialTheme.typography.titleMedium)
                Note(
                    "1. 컴퓨터에 Codex CLI 설치 및 로그인\n2. 저장소의 scripts/phone-codex.py 실행\n3. 컴퓨터에서 adb reverse tcp:4500 tcp:4500 실행\n4. 어시스턴트 탭에서 컴퓨터 Codex를 선택하고 연결 누르기"
                )
            }
    }
}

@Composable
internal fun DiagnosticsScreen(model: AppModel, actions: UiActions, phoneInput: String? = null) {
    val s = model.state
    var bleOnly by rememberSaveable { mutableStateOf(false) }
    var showLogs by rememberSaveable { mutableStateOf(false) }
    var showTechnical by rememberSaveable { mutableStateOf(false) }
    var showExport by rememberSaveable { mutableStateOf(false) }
    var showTrials by rememberSaveable { mutableStateOf(false) }
    val ready = s.glasses.link.phase in setOf(LinkPhase.FULL, LinkPhase.BLE_ONLY)
    val busyLink = s.glasses.disconnecting || s.glasses.link.reconnectWaiting ||
        s.glasses.link.phase in setOf(LinkPhase.CONNECTING, LinkPhase.SCANNING, LinkPhase.RETRY_WAIT, LinkPhase.CLOSING)
    val activeTrial = s.activeLinkTrial
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        OpticalPanel {
            Text("문제 진단", style = MaterialTheme.typography.titleMedium)
            UnifiedDiagnosticCopyButton(model, phoneInput)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text("현재 연결 상태", style = MaterialTheme.typography.titleMedium)
            Text(deviceConnectionStatus(s).label, style = MaterialTheme.typography.titleMedium)
            Note(if (s.available) "통신: " + s.glasses.link.detail else "서비스 상태 미확인")
            if (s.available) {
                Note("표시 세션: " + s.glasses.displayDescription)
                Note("음성: " + s.glasses.audio.detail)
            }
            Note("통신·기기 응답·실제 안경 표시와 음성 수신은 별개입니다.")
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (activeTrial != null) {
                Note("실기 비교 시험 진행 중")
                TextButton(onClick = { model.attempt { model.service().markLinkDiagnostic("trial-end"); model.notice = "실기 관찰 기록 완료" } }) {
                    Text("현재 비교 시험 종료")
                }
            }
            Text("다음 조치", style = MaterialTheme.typography.titleMedium)
            when {
                !model.bluetoothAllowed -> {
                    Note("안경 검색에 필요한 근처 기기 권한을 허용하세요.")
                    ToolButton(onClick = actions.scan, modifier = Modifier.fillMaxWidth()) { Text("근처 기기 허용 후 스캔") }
                    TextButton(onClick = actions.appSettings) { Text("앱 권한 설정 열기") }
                }
                !s.available -> Note("연결 서비스 준비 중입니다. 준비되면 안경을 검색할 수 있습니다.")
                busyLink -> Note("연결 또는 해제 진행 중입니다. 아래 연결 반환에서 중지할 수 있습니다.")
                s.glasses.link.phase == LinkPhase.BLE_ONLY -> Note("일부 통신만 연결되었습니다. 연결을 반환하고 일반 안경 연결로 다시 시도하세요.")
                ready -> Note("통신이 연결되었습니다. 표시나 음성 문제가 있으면 아래 기능 확인에서 시험하세요.")
                else -> {
                    Note("안경을 깨워 가까이 두세요. 다른 앱의 연결을 확인하세요.")
                    ToolButton(onClick = actions.scan, modifier = Modifier.fillMaxWidth()) { Text("안경 다시 찾기") }
                    s.devices.forEach { device ->
                        ToolOutlinedButton(onClick = { model.connect(device, false) },
                            modifier = Modifier.fillMaxWidth()) { Text("${device.name} 연결") }
                    }
                }
            }
            if (s.available) s.glasses.link.lastFailure?.let { Note("최근 연결 문제: $it") }
            ConnectionReleaseControls(model)
            OfficialAppConnectionControls()
        }
        ToolOutlinedButton(onClick = { showExport = !showExport }, modifier = Modifier.fillMaxWidth()) {
            Text(if (showExport) "고급 내보내기 접기" else "고급 내보내기 및 진단 이력 관리")
        }
        // Keep export drafts, launcher and confirmation composed across disclosure.
        DiagnosticExportPanel(model, visible = showExport, phoneInput = phoneInput)
        ContentCard {
            Text("알림 읽기", style = MaterialTheme.typography.titleMedium)
            Note(if (model.notificationAllowed) "시스템 권한 허용됨" else "시스템 권한 미허용")
            Note(s.notificationReadStatus)
            Note("현재 길 안내 후보: ${s.navigationEntries.size}개")
            if (s.notificationSnapshotAt > 0)
                Note(
                    "최근 스냅샷 동기화: " +
                        java.text
                            .SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
                            .format(java.util.Date(s.notificationSnapshotAt))
                )
            if (!model.notificationAllowed) ToolButton(onClick = actions.notificationAccess,
                modifier = Modifier.fillMaxWidth()) { Text("알림 접근 허용") }
            else ToolOutlinedButton(
                onClick = {
                    model.attempt {
                        NavigationNotifications.requestConnection(model.getApplication())
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("알림 읽기 복구") }
        }
        ContentCard {
            Text("기능 확인 및 복구", style = MaterialTheme.typography.titleMedium)
            Note("시험 명령을 보내도 실제 안경 출력은 직접 확인해야 합니다.")
            ToolOutlinedButton(
                onClick = { model.attempt { model.service().connection.sendTestNotification() } },
                enabled = s.available && ready && !s.glasses.disconnecting,
            ) {
                Text("테스트 알림 보내기")
            }
            ToolOutlinedButton(
                onClick = { model.attempt { model.service().retryAudio() } },
                enabled =
                    s.available && !s.glasses.disconnecting && s.glasses.session?.phase in
                        setOf(PagePhase.LAYOUT, PagePhase.SETTLING, PagePhase.READY),
            ) {
                Text("오디오 디코딩 재시작 (페이지 유지)")
            }
        }
        ContentCard {
            Text("실기 연결 비교 시험", style = MaterialTheme.typography.titleMedium)
            Note(if (activeTrial == null) "공식 앱/자체 앱 조건을 비교할 때만 사용합니다." else "진행 중인 실기 시험 있음")
            ToolOutlinedButton(onClick = { showTrials = !showTrials },
                enabled = activeTrial == null, modifier = Modifier.fillMaxWidth()) {
                Text(if (activeTrial != null) "시험 진행 중 · 아래에서 종료" else if (showTrials) "연결 비교 시험 접기" else "연결 비교 시험 열기")
            }
            if (s.available && (showTrials || activeTrial != null)) {
                Note("진행 중인 시험: " + when (activeTrial) { "official-only" -> "A 공식 앱만"; "own-only" -> "B 공식 등록 유지 · 자체 앱만"; "coexistence-observed" -> "C 두 앱 연결 관찰"; "reset-own-only" -> "D 이미 초기화된 안경 · 자체 앱만"; else -> "없음" })
                Note("B는 공식 등록을 유지한 상태의 자체 앱 연결, D는 이미 초기화된 안경의 자체 앱 연결을 기록합니다. 이 버튼들은 관찰 조건을 기록할 뿐 연결·등록·초기화를 변경하지 않습니다. 순정 기능 실행 전 항목, 실행 후 실제 안경 결과를 기록하고 시험을 종료하세요.")
                listOf(
                    "official-only" to "시험 A 시작: 공식 앱만",
                    "own-only" to "시험 B 시작: 공식 등록 유지 · 자체 앱만",
                    "coexistence-observed" to "시험 C 시작: 두 앱 연결 관찰",
                    "reset-own-only" to "시험 D 시작: 이미 초기화된 안경 (초기화 실행 안 함)",
                    "test-caption" to "시험 항목: 순정 자막",
                    "test-hint" to "시험 항목: 순정 AI 힌트",
                    "test-wake" to "시험 항목: 기본 음성 호출",
                    "test-nav" to "시험 항목: 순정 내비",
                    "official-app-required-on-hud" to "결과: 공식 앱 연결 안내가 나타남",
                    "native-feature-worked-on-hud" to "결과: 실제 순정 기능 작동",
                    "native-feature-no-result" to "결과: 무응답 또는 기능 미작동",
                    "trial-end" to "현재 시험 종료"
                ).forEach { (key, label) ->
                    val condition = key in setOf("official-only", "own-only", "coexistence-observed", "reset-own-only")
                    TextButton(enabled = if (condition) activeTrial == null else activeTrial != null, onClick = {
                        model.attempt { model.service().markLinkDiagnostic(key); model.notice = "실기 관찰 기록 완료" }
                    }) { Text(label) }
                }
            }
            Note("비교 시험 결과는 상단 통합 복사에 자동 포함됩니다.")
        }
        ContentCard {
            Text("통신 세부 정보", style = MaterialTheme.typography.titleMedium)
            ToolOutlinedButton(onClick = { showTechnical = !showTechnical }, modifier = Modifier.fillMaxWidth()) {
                Text(if (showTechnical) "통신 세부 정보 접기" else "통신 세부 정보 및 고급 진단 보기")
            }
            if (showTechnical) {
            val health = if (s.available) runCatching { model.service().connectionHealth }.getOrDefault("진단 준비 중") else "진단 준비 중"
            Note(health)
            if (s.available) {
                Note(model.service().connection.linkEvidence)
                Note(model.service().capabilityStatus)
                Note(model.service().peerCapabilityStatus)
                Note(model.service().nativeMenuDiagnostics)
                TextButton(enabled = s.glasses.link.phase == LinkPhase.FULL,
                    onClick = { model.service().probeNativeNavigation() }) {
                    Text("순정 내비 지원 조회 (실험)")
                }
            }
            Note("최근 연결 종료와 복구 기록입니다. 이전 서비스 종료 기록 누락은 앱 업데이트, 재부팅, 강제 종료 등으로 정상 종료 기록이 남지 않았음을 뜻합니다. 음성·대화·기기 주소는 저장하지 않습니다.")
            }
        }
        if (showTechnical) ContentCard {
            Text("고급 연결 진단", style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(bleOnly, { bleOnly = it }, enabled = !ready && !busyLink)
                Text("BLE 진단 전용", Modifier.padding(start = 12.dp))
            }
            Note("연결 문제 해결 전용입니다. 내비게이션과 어시스턴트 표시는 완전한 연결이 필요합니다.")
            if (bleOnly) {
                ToolOutlinedButton(onClick = actions.scan, enabled = !ready && !busyLink) { Text("기기 스캔") }
                s.devices.forEach { device ->
                    TextButton(onClick = { model.connect(device, true) }, enabled = s.available && model.bluetoothAllowed && !ready && !busyLink) {
                        Text("진단 연결 ${device.name}")
                    }
                }
            }
        }
        SectionLabel("연결 로그 · 고급 확인")
        TextButton(onClick = { showLogs = !showLogs }) {
            Text(if (showLogs) "연결 로그 접기" else "연결 로그 보기 · ${s.logs.size}개")
        }
        if (showLogs) OpticalPanel { Note(s.logs.joinToString("\n").ifBlank { "연결 로그 없음" }) }
    }
}

@Composable
internal fun UnifiedDiagnosticCopyButton(model: AppModel, phoneInput: String? = null) {
    val context = LocalContext.current
    ToolButton(onClick = {
        model.attempt {
            val report = unifiedDiagnosticReport(model, phoneInput)
            check(report.toByteArray(Charsets.UTF_8).size <= 180_000) { "통합 보고서 크기 제한 초과" }
            val clip = ClipData.newPlainText("OpenRayneo unified status", report)
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            model.notice = "통합 상태 복사 완료 · ChatGPT에 붙여넣으세요"
        }
    }, modifier = Modifier.fillMaxWidth()) {
        Icon(Icons.Outlined.ContentCopy, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text("통합 복사")
    }
    Note("현재 상태·최근 진단·연결 비교 결과를 한 번에 복사합니다. 대화 원문과 민감한 로그는 제외합니다.")
}

// User explicitly previews the exact export. No automatic transfer, storage
// permission, microphone recording, extra endpoint or new AI history retention.
@Composable
internal fun DiagnosticExportPanel(model: AppModel, visible: Boolean = true,
    directRequest: String? = null, phoneInput: String? = null) {
    val context = LocalContext.current
    var includeDetails by remember { mutableStateOf(false) }
    var includeAi by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<String?>(null) }
    var directPreview by remember { mutableStateOf(false) }
    var previewDetails by remember { mutableStateOf(false) }
    var previewAi by remember { mutableStateOf(false) }
    fun generatePreview() {
        val report = unifiedDiagnosticReport(model, phoneInput, includeDetails = includeDetails, includeAi = includeAi, compact = false)
        previewDetails = includeDetails
        previewAi = includeAi
        preview = report
    }
    // Do not replace an open preview or automatically select any original text.
    // A background wake can only request this local preview, never start an activity.
    LaunchedEffect(directRequest, preview == null) {
        if (directRequest != null && preview == null) model.attempt {
            if (model.service().consumeDevelopmentReportRequest(directRequest)) {
                includeDetails = false
                includeAi = false
                directPreview = true
                generatePreview()
            }
        }
    }
    var pendingFile by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    val launcher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        val report = pendingFile
        pendingFile = null
        if (uri != null && report != null) model.attempt {
            checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter(Charsets.UTF_8).use { it.write(report) }
            model.notice = "진단 파일 저장 완료 · ChatGPT에 첨부할 수 있습니다"
        }
    }
    if (visible) ContentCard {
        Text("고급 진단 파일 내보내기", style = MaterialTheme.typography.titleMedium)
        Note("일반 문제 전달에는 상단 통합 복사만 사용하세요. 추가 원문이나 전체 이력이 필요한 경우에만 파일을 저장합니다.")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(includeDetails, { includeDetails = it })
            Text("현재 오류 메시지와 기존 앱 로그 포함")
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(includeAi, { includeAi = it })
            Text("기존 AI 지시·답변 원문 포함")
        }
        Note("선택 항목에는 개인 정보가 있을 수 있으므로 미리보기를 확인한 뒤 직접 저장하세요. 기존 로그의 오류 내용에 민감 정보가 남아 있을 수 있습니다. 기록하지 않도록 설정한 질문과 원본 녹음은 새로 저장하지 않습니다.")
        ToolButton(onClick = {
            model.attempt { directPreview = false; generatePreview() }
        }) { Text("진단 보고서 미리보기") }
        TextButton(enabled = model.state.available, onClick = { confirmClear = true }) { Text("진단 이력만 초기화") }
    }
    if (confirmClear) AlertDialog(onDismissRequest = { confirmClear = false },
        title = { Text("진단 이력 초기화") },
        text = { Text("기능 진단 이벤트만 삭제합니다. AI 대화와 라이프로그 기록은 변경하지 않습니다.") },
        confirmButton = { TextButton(onClick = { model.attempt { model.service().clearDiagnosticTrace() }; confirmClear = false }) { Text("초기화") } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("취소") } })
    preview?.let { report ->
        AlertDialog(onDismissRequest = { preview = null },
            title = { Text(if (directPreview) "개발 리포트 확인" else "전송 전 보고서 확인") },
            text = {
                val parts = remember(report) { report.lines().flatMap { line -> if (line.isEmpty()) listOf("") else line.chunked(3000) } }
                androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    if (directPreview) item {
                        Column {
                            Note("휴대폰에서 읽은 현재 상태입니다. 요청 이후 상태가 바뀔 수 있습니다. AI 자동 전송 없음.")
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(includeDetails, { includeDetails = it })
                                Text("상세 오류·기존 로그 포함")
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(includeAi, { includeAi = it })
                                Text("기존 AI 대화 원문 포함")
                            }
                            Note("원문에는 개인정보가 있을 수 있습니다. 선택 변경 후 다시 생성하고 실제 미리보기를 확인하세요.")
                            if (previewDetails != includeDetails || previewAi != includeAi)
                                ToolOutlinedButton(onClick = { model.attempt { generatePreview() } }) { Text("선택 반영 · 다시 생성") }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                    items(parts.size) { index -> Text(parts[index], style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = { TextButton(enabled = previewDetails == includeDetails && previewAi == includeAi, onClick = {
                pendingFile = report
                launcher.launch("OpenRayneo-diagnostics-${System.currentTimeMillis()}.txt")
            }) { Text("파일 저장") } },
            dismissButton = { TextButton(onClick = { preview = null }) { Text("닫기") } }
        )
    }
}
