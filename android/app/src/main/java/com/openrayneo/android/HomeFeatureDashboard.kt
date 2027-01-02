// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

@Composable
internal fun RecommendedSettingsCard(model: AppModel) {
    val choices = model.activationChoices
    if (choices.isEmpty()) return
    var snapshot by remember { mutableStateOf<Map<String, String>?>(null) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    val labels = mapOf(
        "nativeAutoAnswer" to "안경 기본 호출 자동 응답",
        "ambientWakeEnabled" to "기록 중 한국어 호출",
        "ambientWakeContext" to "한국어 호출 후속 대화 문맥",
        "fastRealtimeHints" to "실시간 힌트 빠른 표시",
        "memorySuggestOnSend" to "관련 기록 자동 추천 (기기 내 검색)",
        "asrKeepLoaded" to "음성 인식 모델 메모리 유지",
        "memoryAutoSummary" to "기록 자동 요약 (AI로 기록 텍스트 전송)",
        "voiceAlwaysOnStart" to "음성 명령으로 종일 기록 시작 허용"
    )
    ContentCard {
        Text("권장 AI 비서 설정", style = MaterialTheme.typography.titleMedium)
        Note("꺼져 있거나 아직 설정하지 않은 기능 ${choices.size}개 · 원하는 기능만 한 번에 켭니다.")
        ToolButton(onClick = {
            snapshot = choices.keys.associateWith { model.config.optString(it) }
            // Previously saved OFF is a choice, not a missing setup.
            selected = FeatureDefaults.recommendedChanges { model.config.optString(it) }.keys.intersect(choices.keys)
        }, enabled = model.recommendedEditable, modifier = Modifier.fillMaxWidth()) { Text("권장 기능 선택 및 적용") }
    }
    snapshot?.let { expected ->
        OpticalDecisionDialog(onDismissRequest = { snapshot = null },
            title = { Text("사용할 권장 기능 선택") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("호출·힌트·요약은 연결된 AI에 질문이나 기록을 보내며 이용량이 발생할 수 있습니다. 종일 기록은 참여자 동의가 있는 곳에서 직접 시작하세요. 업무 승인과 기존 공유 범위는 유지됩니다.")
                    TextButton(onClick = { selected = if (selected == expected.keys) emptySet() else expected.keys }) {
                        Text(if (selected == expected.keys) "모두 선택 해제" else "모두 선택")
                    }
                    expected.keys.forEach { key ->
                        OpticalCheckRow(checked = key in selected, onCheckedChange = { enabled ->
                            selected = if (enabled) selected + key else selected - key
                        }) { Text(labels.getValue(key)) }
                    }
                    Note("선택하지 않은 설정과 기존 명시적 선택은 변경하지 않습니다. 이 동의만으로 녹음을 시작하지 않습니다.")
                }
            },
            confirmButton = { OpticalDialogConfirm(enabled = model.recommendedEditable && selected.isNotEmpty(), onClick = {
                snapshot = null
                model.applyRecommendedSettings(selected, expected)
            }) { Text("동의하고 선택 기능 켜기") } },
            dismissButton = { OpticalDialogDismiss(onClick = { snapshot = null }) { Text("취소") } })
    }
}

@Composable
private fun FeatureStateRow(title: String, status: FeatureStatusPolicy.Status, action: String, onAction: () -> Unit,
                            checked: Boolean? = null, enabled: Boolean = true, change: ((Boolean) -> Unit)? = null) {
    val phase = status.phase
    val tone = when (phase) {
        FeatureStatusPolicy.Phase.ERROR -> OpticalStatusTone.ERROR
        FeatureStatusPolicy.Phase.BLOCKED, FeatureStatusPolicy.Phase.SETUP -> OpticalStatusTone.ACTION
        FeatureStatusPolicy.Phase.ACTIVE -> OpticalStatusTone.ACTIVE
        FeatureStatusPolicy.Phase.READY -> OpticalStatusTone.READY
        FeatureStatusPolicy.Phase.WAITING, FeatureStatusPolicy.Phase.STOPPING -> OpticalStatusTone.WAITING
        FeatureStatusPolicy.Phase.OFF -> OpticalStatusTone.NEUTRAL
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (checked != null && change != null) {
            OpticalSwitchRow(checked = checked, enabled = enabled, onCheckedChange = change) {
                Text("$title 허용", style = MaterialTheme.typography.titleSmall)
                // A switch is permission, not proof that a session is running.
            }
        } else {
            Text(title, style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(horizontal = 8.dp))
        }
        val detail = status.detail.trim()
        val duplicate = detail == phase.label || (phase == FeatureStatusPolicy.Phase.OFF && detail == "사용 허용 안 됨") ||
            (phase == FeatureStatusPolicy.Phase.ACTIVE && detail == "실행 중") ||
            (phase == FeatureStatusPolicy.Phase.READY && detail == "사용 가능")
        val label = if (duplicate || detail.isBlank()) phase.label else "${phase.label} · $detail"
        val recovery = phase in setOf(FeatureStatusPolicy.Phase.ERROR, FeatureStatusPolicy.Phase.BLOCKED, FeatureStatusPolicy.Phase.SETUP)
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
            val stack = recovery || maxWidth < 300.dp || LocalDensity.current.fontScale > 1.3f
            if (stack) Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                OpticalStateLine(label, tone)
                if (recovery) ToolOutlinedButton(onClick = onAction, modifier = Modifier.fillMaxWidth()) { Text(action) }
                else TextButton(onClick = onAction) { Text(action) }
            } else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { OpticalStateLine(label, tone) }
                TextButton(onClick = onAction, modifier = Modifier.weight(0.8f)) { Text(action) }
            }
        }
    }
}

@Composable
internal fun HomeFeatureDashboard(model: AppModel, navigate: (Int) -> Unit, open: (String) -> Unit, connect: () -> Unit) {
    val s = model.state
    val c = s.conversation
    val cfg = model.config
    val linked = s.hasFullLink
    // Do not present cached device flags from a disconnected or not-yet-read device.
    val mic = if (linked && s.deviceSettings.loaded) s.deviceSettings.settings.optJSONObject("privacyConfig")?.deviceFlag("mic_switch") else null
    val firmwareWake = if (linked && s.deviceSettings.loaded) s.deviceSettings.settings.optJSONObject("voiceAssistantConfig")?.deviceFlag("voiceWakeup") else null
    val speechReady = c.modelReady && model.speechConfigured
    val ai = model.aiConfigured
    val receiver = model.aiReady
    val aiSetup = model.aiStatus
    val aiRoute = if (model.aiLegacy) "agent-api" else "model"
    val connectionInProgress = s.linkRecoveryInProgress
    val connectionAction = if (connectionInProgress) "연결 상태·복구 확인" else "안경 연결"
    fun resolveConnection() { if (connectionInProgress) navigate(4) else connect() }
    val ambient = cfg.optBoolean("ambientWakeEnabled")
    val fast = cfg.optBoolean("fastRealtimeHints")
    val native = cfg.optBoolean("nativeAutoAnswer")
    val receiving = s.audioLevels.coordinatorState().phase == AudioPhase.RECEIVING
    val capturesAmbient = c.running && !c.reprocessing && !c.stopping && c.mode != ConversationMode.ENROLL &&
        (c.source == ConversationSource.ALWAYS_ON || (c.source == ConversationSource.REALTIME && fast))
    val captureBusy = s.recordingConflictRoute != null
    val editing = s.available && !captureBusy
    var pending by remember { mutableStateOf<Pair<String, String>?>(null) }
    fun toggle(key: String, label: String, value: Boolean, external: Boolean = false) {
        if (value && external) pending = key to label
        else model.saveConfig(mapOf(key to value.toString()))
    }
    val nativeStatus = FeatureStatusPolicy.resolve(native, linked && speechReady && ai && receiver && mic == true && firmwareWake == true,
        active = native && speechReady && receiver && s.nativeWakeAvailable && c.running && !c.stopping && c.source == ConversationSource.NATIVE,
        waiting = true, setupDetail = when {
            !linked -> "안경 연결 필요"
            mic != true || firmwareWake != true -> "안경 마이크·기본 호출 설정 확인"
            !speechReady -> "기록 엔진·음성 인식 설정 확인"
            else -> aiSetup
        }, activeDetail = "안경 기본 호출 음성 처리 · " + model.aiStatus, waitingDetail = "호출 대기")
    val ambientStatus = FeatureStatusPolicy.resolve(ambient, linked && speechReady && ai && receiver && mic != false,
        active = ambient && capturesAmbient && speechReady && ai && receiver && mic != false && c.error == null && receiving,
        waiting = true, blocker = if (mic == false) "안경 마이크 꺼짐" else null,
        error = if (ambient && capturesAmbient) c.error else null,
        setupDetail = when { !linked -> "안경 연결 필요"; !speechReady -> "기록 엔진·음성 인식 설정 확인"; else -> aiSetup },
        activeDetail = "기록 중 호출 검사 · " + s.ambientWakeStatus + " · " + model.aiStatus,
        waitingDetail = if (capturesAmbient) "전사/음성 수신 대기" else "종일 또는 빠른 실시간 기록 시작 필요")
    val hintStatus = FeatureStatusPolicy.resolve(fast, linked && speechReady && ai && receiver,
        active = fast && c.running && !c.reprocessing && c.mode != ConversationMode.ENROLL && c.source == ConversationSource.REALTIME && !c.stopping && !s.focusMode && s.appNotificationsEnabled && speechReady && ai && receiver && mic != false && c.error == null && s.glasses.audio.phase == AudioPhase.RECEIVING,
        waiting = true, blocker = when { s.focusMode -> "집중 모드"; !s.appNotificationsEnabled -> "앱 알림 꺼짐"; mic == false -> "안경 마이크 꺼짐"; else -> null },
        setupDetail = when { !linked -> "안경 연결 필요"; !speechReady -> "기록 엔진·음성 인식 설정 확인"; else -> aiSetup },
        activeDetail = "빠른 실시간 힌트 경로 · " + model.aiStatus, waitingDetail = "실시간 기록 시작 필요")
    OpticalPanel {
        Text("기능 제어판", style = MaterialTheme.typography.titleMedium)
        Note("선택 AI: " + AiModelSelection.label(cfg) + " · " + selectedAiStatus(model).label)
        if (!editing && captureBusy) Note("진행 중인 기능을 종료한 뒤 설정을 변경하세요.")
        FeatureStateRow("기본 AI 호출", nativeStatus,
            when { !linked -> connectionAction; mic != true || firmwareWake != true -> "안경 마이크·기본 호출 설정"; !speechReady -> "음성 설정"; !ai || !receiver -> "AI 연결 상태"; else -> "호출 설정" },
            { when { !linked -> resolveConnection(); mic != true || firmwareWake != true -> open("device-settings"); !speechReady -> open("voice-asr"); !ai || !receiver -> open(aiRoute); else -> open("korean-wake") } },
            native, editing) { toggle("nativeAutoAnswer", "기본 AI 호출", it, true) }
        HorizontalDivider()
        FeatureStateRow("한국어 호출", ambientStatus,
            when { !linked -> connectionAction; mic == false -> "안경 마이크 설정"; !speechReady -> "음성 설정"; !ai || !receiver -> "AI 연결 상태"; else -> "호출·기록 제어" },
            { when { !linked -> resolveConnection(); mic == false -> open("device-settings"); !speechReady -> open("voice-asr"); !ai || !receiver -> open(aiRoute); else -> open("korean-wake") } },
            ambient, editing) { toggle("ambientWakeEnabled", "기록 중 한국어 호출", it, true) }
        HorizontalDivider()
        FeatureStateRow("빠른 AI 힌트", hintStatus,
            when { !linked -> connectionAction; s.focusMode -> "집중 모드 확인"; !s.appNotificationsEnabled -> "알림 설정"; mic == false -> "안경 마이크 설정"; !speechReady -> "음성 설정"; !ai || !receiver -> "AI 연결 상태"; else -> "기록 제어" },
            { when { !linked -> resolveConnection(); s.focusMode -> navigate(0); !s.appNotificationsEnabled -> open("phone-notifications"); mic == false -> open("device-settings"); !speechReady -> open("voice-asr"); !ai || !receiver -> open(aiRoute); else -> navigate(2) } },
            fast, editing) { toggle("fastRealtimeHints", "빠른 AI 힌트", it, true) }
        HorizontalDivider()
        FeatureStateRow("기억 추천", FeatureStatusPolicy.resolve(cfg.optBoolean("memorySuggestOnSend"), s.available,
            blocker = if (s.migration.busy) "기록 이전 중" else null, readyDetail = "질문 작성 중 기기 내 검색"),
            "기억·AI 질문", { navigate(1) }, cfg.optBoolean("memorySuggestOnSend"), s.available) {
            toggle("memorySuggestOnSend", "기억 추천", it)
        }
        HorizontalDivider()
        FeatureStateRow("대화 이어가기", FeatureStatusPolicy.resolve(s.chatContinuity.enabled, s.available && receiver,
            error = s.chatContinuityError.takeIf { it.isNotBlank() }, readyDetail = "저장된 일반 대화 " + s.chatContinuity.turns.size + "턴",
            setupDetail = "AI 연결 필요"), "공유·기억 관리", { navigate(1) })
        HorizontalDivider()
        val recordStatus = recording(s)
        FeatureStateRow("일상·회의 기록", if (c.running || c.stopping || s.alwaysOnResumePending)
            FeatureStatusPolicy.Status(when (recordStatus.phase) {
                SystemStatusPolicy.Phase.ACTIVE -> FeatureStatusPolicy.Phase.ACTIVE
                SystemStatusPolicy.Phase.BUSY -> FeatureStatusPolicy.Phase.STOPPING
                SystemStatusPolicy.Phase.ERROR -> FeatureStatusPolicy.Phase.ERROR
                SystemStatusPolicy.Phase.BLOCKED -> FeatureStatusPolicy.Phase.BLOCKED
                else -> FeatureStatusPolicy.Phase.WAITING
            }, recordStatus.label)
        else FeatureStatusPolicy.resolve(true, linked && speechReady,
            blocker = if (captureBusy) "다른 기능 사용 중" else null, error = c.error,
            setupDetail = if (!linked) "안경 연결 필요" else "음성 설정 확인",
            readyDetail = "직접 시작할 때만 기록"), "기록 관리", { navigate(2) })
        HorizontalDivider()
        FeatureStateRow("휴대폰 알림", FeatureStatusPolicy.resolve(s.appNotificationsEnabled, linked && model.notificationAllowed && s.notificationConnected,
            blocker = if (s.focusMode) "집중 모드" else null,
            setupDetail = when { !linked -> "안경 연결 필요"; !model.notificationAllowed -> "알림 접근 권한 필요"; else -> "알림 리스너 연결 대기" },
            readyDetail = "허용된 앱의 알림 전달 대기"), "앱별 알림 설정", { open("phone-notifications") },
            s.appNotificationsEnabled, linked && s.available) { enabled ->
            model.attempt { model.service().applyFocusCommand(if (enabled) FocusPolicy.Command.NOTIFICATIONS_ON else FocusPolicy.Command.NOTIFICATIONS_OFF) }
        }
    }
    pending?.let { (key, label) ->
        OpticalDecisionDialog(onDismissRequest = { pending = null }, title = { Text(label + " 허용") },
            text = { Text("실제 사용 조건이 충족되면 설정한 AI에 질문 또는 힌트가 전송될 수 있습니다. 이용량이 발생할 수 있으며 녹음 시작과 업무 승인은 별도입니다.") },
            confirmButton = { OpticalDialogConfirm(enabled = editing, onClick = { pending = null; model.saveConfig(mapOf(key to "true")) }) { Text("동의하고 켜기") } },
            dismissButton = { OpticalDialogDismiss(onClick = { pending = null }) { Text("취소") } })
    }
}
