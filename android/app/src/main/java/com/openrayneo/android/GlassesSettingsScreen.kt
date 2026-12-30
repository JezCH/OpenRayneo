// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.border
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GlassesSettingsScreen(model: AppModel, connect: () -> Unit) {
    val snapshot = model.state.deviceSettings
    val connected = model.state.available && model.state.glasses.link.phase == LinkPhase.FULL && !model.state.glasses.disconnecting
    val editable = connected && snapshot.loaded && !snapshot.busy
    val status = snapshot.status
    val settings = snapshot.settings
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        OpticalHeroPanel {
            val connection = deviceConnectionStatus(model.state)
            OpticalStateLine(connection.label, statusTone(connection.phase))
            if (connected) {
                Note(snapshot.notice)
                ToolButton(onClick = { model.attempt { model.service().deviceSettings.refresh() } },
                    enabled = !snapshot.busy, modifier = Modifier.fillMaxWidth()) {
                    Text(if (snapshot.busy) "기기 응답 대기 중…" else "안경 설정 다시 읽기")
                }
            } else {
                Note("현재 안경 설정을 확인할 수 없습니다.")
                ToolButton(onClick = connect, modifier = Modifier.fillMaxWidth()) {
                    Text("안경 연결 확인")
                }
            }
            if (snapshot.loaded && (!connected || snapshot.readback != DeviceReadback.VERIFIED))
                OpticalStateLine("이전 보고값 · 현재 기기 상태 미확인", OpticalStatusTone.ACTION)
            if (snapshot.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        SettingsSection("자동 재연결") { CompanionRecoveryControls(model, connected) }
        if (model.config.optBoolean(NativeLiveRewind.CONSENT_KEY)) {
            SettingsSection("최근 음성 전사 허용") {
                Note("다이얼로 다시 보기를 실행할 때 기존 음성을 휴대폰 내장 모델로 전사하도록 허용되어 있습니다. 연결 여부와 관계없이 철회할 수 있습니다.")
                ToolOutlinedButton(onClick = {
                    model.saveConfig(mapOf(NativeLiveRewind.CONSENT_KEY to "false"))
                }, modifier = Modifier.fillMaxWidth()) { Text("최근 음성 전사 허용 철회") }
            }
        }
        // Device-specific consent stays accessible even when glasses are
        // disconnected. It is not a promise of automatic reception yet.
        var consentRevision by remember { mutableStateOf(0) }
        val consentTarget = if (connected) model.service().nativeRecorderConsentTarget() else null
        val consentDevices = remember(model.state.available, consentTarget, consentRevision) {
            if (model.state.available) runCatching { model.service().nativeRecorderConsentDevices() }.getOrDefault(emptySet())
            else emptySet()
        }
        if (connected || consentDevices.isNotEmpty() || snapshot.offlineImportBusy || snapshot.offlineImportNotice.isNotBlank() ||
            snapshot.nativeLive.attached || snapshot.nativeLive.notice.isNotBlank()) {
            SettingsSection("안경 자체 녹음") {
                OpticalStateLine(snapshot.initialization.recorder.label,
                    if (snapshot.initialization.recorder == NativeRecorderState.IDLE) OpticalStatusTone.READY else OpticalStatusTone.ACTION)
                val live = snapshot.nativeLive
                val liveEnabled = connected && !live.busy && !live.armed && !snapshot.offlineImportBusy && !snapshot.busy
                var startMode by remember { mutableStateOf<Int?>(null) }
                var confirmArm by remember { mutableStateOf(false) }
                var confirmAutoConsent by remember { mutableStateOf<Pair<String, Long>?>(null) }
                Text("안경 직접 녹음 자동 수신 동의", style = MaterialTheme.typography.titleMedium)
                Note("기기별 기본 미동의 · 정상적인 안경 시작 요청만 자동 수신합니다. 종료 후 같은 녹음의 전체 음원을 확인합니다.")
                consentTarget?.let { target ->
                    if (target.first !in consentDevices) {
                        ToolOutlinedButton(onClick = { confirmAutoConsent = target },
                            modifier = Modifier.fillMaxWidth()) { Text("현재 안경 자동 수신 동의") }
                    } else Note("현재 안경 자동 수신 동의 저장됨")
                }
                consentDevices.sorted().forEach { device ->
                    val label = if (device == consentTarget?.first) "현재 안경" else "안경 …" + device.takeLast(5)
                    ToolOutlinedButton(onClick = { model.attempt {
                        model.service().revokeNativeRecorderConsent(device)
                        consentRevision++
                    } }, modifier = Modifier.fillMaxWidth()) { Text("$label 동의 철회") }
                }
                confirmAutoConsent?.let { target ->
                    AlertDialog(onDismissRequest = { confirmAutoConsent = null },
                        title = { Text("현재 안경의 자동 녹음 수신에 동의") },
                        text = { Text("안경에서 직접 시작한 정상 녹음을 화면이 꺼져 있어도 휴대폰에 암호화해 수신하도록 허용합니다. 종료 후 같은 녹음의 전체 음원을 확인해 보관합니다. 휴대폰이 자동으로 마이크를 시작하거나 AI로 전송하지 않습니다. 주변 사람의 녹음 동의를 확인하고 언제든 철회할 수 있습니다. 연결·기기 상태에 따라 수동 복구가 필요할 수 있습니다.") },
                        confirmButton = { TextButton(onClick = { confirmAutoConsent = null
                            model.attempt { model.service().grantNativeRecorderConsent(target); consentRevision++ }
                        }) { Text("동의") } },
                        dismissButton = { TextButton(onClick = { confirmAutoConsent = null }) { Text("취소") } })
                }
                if (live.armed) {
                    ToolOutlinedButton(onClick = { model.attempt { model.service().cancelNativeLiveArm() } },
                        modifier = Modifier.fillMaxWidth()) { Text("안경 녹음 수신 대기 취소") }
                } else if (!live.attached) {
                    ToolOutlinedButton(onClick = { startMode = 1 }, enabled = liveEnabled &&
                        snapshot.initialization.recorder == NativeRecorderState.IDLE, modifier = Modifier.fillMaxWidth()) {
                        Text("안경 자체 녹음 시작")
                    }
                    ToolOutlinedButton(onClick = { confirmArm = true }, enabled = liveEnabled &&
                        snapshot.initialization.recorder == NativeRecorderState.IDLE, modifier = Modifier.fillMaxWidth()) {
                        Text("안경에서 직접 녹음 시작 대기")
                    }
                    ToolOutlinedButton(onClick = { model.attempt { model.service().recoverNativeLiveRecording() } },
                        enabled = liveEnabled, modifier = Modifier.fillMaxWidth()) { Text("이전 녹음 세션 복구") }
                } else {
                    Text("수신 데이터 ${java.text.NumberFormat.getIntegerInstance().format(live.receivedBytes)}바이트")
                    if (live.storageFailed) Note("수신 저장 오류 · 안경에서 종료 후 목록으로 복구하세요.")
                    if (live.completionSeen) Note("안경 완료 신호 수신 · 전체 길이 미확인")
                    ToolOutlinedButton(onClick = { model.attempt { model.service().controlNativeLiveRecording(5) } },
                        enabled = liveEnabled && live.prepared, modifier = Modifier.fillMaxWidth()) { Text("녹음 상태 확인") }
                    if (live.confirmed.occupied) {
                        ToolOutlinedButton(onClick = { model.attempt { model.service().markNativeLiveRecording() } },
                            enabled = liveEnabled && !live.markerBusy, modifier = Modifier.fillMaxWidth()) {
                            Text("마커 추가 · ${live.markerCount}개")
                        }
                        ToolOutlinedButton(onClick = { model.attempt { model.service().controlNativeLiveRecording(4) } },
                            enabled = liveEnabled, modifier = Modifier.fillMaxWidth()) { Text("녹음 정지") }
                        ToolOutlinedButton(onClick = { model.attempt { model.service().controlNativeLiveRecording(
                            if (live.confirmed == NativeRecorderState.PAUSED) 9 else 8) } },
                            enabled = liveEnabled && (!live.storageFailed || live.confirmed == NativeRecorderState.RECORDING),
                            modifier = Modifier.fillMaxWidth()) {
                            Text(if (live.confirmed == NativeRecorderState.PAUSED) "녹음 재개" else "일시정지")
                        }
                        ToolOutlinedButton(onClick = { model.attempt { model.service().controlNativeLiveRecording(10,
                            if (live.mode == 2) 1 else 2) } }, enabled = liveEnabled && live.mode != null,
                            modifier = Modifier.fillMaxWidth()) { Text(if (live.mode == 2) "주변음 포함 모드" else "음성 분리 모드") }
                    }
                    if (live.confirmed == NativeRecorderState.IDLE) {
                        ToolOutlinedButton(onClick = { model.attempt { model.service().releaseNativeLiveRecording() } },
                            enabled = liveEnabled, modifier = Modifier.fillMaxWidth()) { Text("수신 세션 종료 · 데이터 보존") }
                    }
                }
                if (live.markerNotice.isNotBlank()) Note(live.markerNotice)
                if (live.notice.isNotBlank()) Note(live.notice)
                if (confirmArm) AlertDialog(onDismissRequest = { confirmArm = false },
                    title = { Text("안경에서 직접 녹음 시작") },
                    text = { Text("60초 동안 안경의 다음 녹음 시작 요청을 허용합니다. 안경에서 직접 시작하세요. 수신 음성은 휴대폰에 암호화 저장하며, 주변 사람의 녹음 동의를 확인하세요.") },
                    confirmButton = { TextButton(onClick = { confirmArm = false
                        model.attempt { model.service().armNativeLiveRecording() }
                    }) { Text("수신 대기") } },
                    dismissButton = { TextButton(onClick = { confirmArm = false }) { Text("취소") } })
                startMode?.let { mode ->
                    AlertDialog(onDismissRequest = { startMode = null },
                        title = { Text("안경 자체 녹음 시작") },
                        text = { Column {
                            Text("안경 마이크를 시작하고 수신 음성을 휴대폰에 암호화해 보존합니다. 완료된 기록은 오프라인 녹음 목록에서 전체 길이를 확인하여 가져옵니다. 주변 사람의 녹음 동의를 확인하세요.")
                            TextButton(onClick = { startMode = if (mode == 1) 2 else 1 }) {
                                Text(if (mode == 1) "주변음 포함 · 변경" else "음성 분리 · 변경")
                            }
                        } },
                        confirmButton = { TextButton(onClick = { startMode = null
                            model.attempt { model.service().startNativeLiveRecording(mode) }
                        }) { Text("녹음 시작") } },
                        dismissButton = { TextButton(onClick = { startMode = null }) { Text("취소") } })
                }
                ToolOutlinedButton(onClick = { model.attempt { model.service().refreshNativeOfflineRecordings() } },
                    enabled = connected && !snapshot.busy && !snapshot.offlineImportBusy && !live.attached && !live.armed, modifier = Modifier.fillMaxWidth()) {
                    Text("오프라인 녹음 목록 조회")
                }
                Note(snapshot.offlineRecordingNotice)
                if (snapshot.offlineImportNotice.isNotBlank()) Note(snapshot.offlineImportNotice)
                if (snapshot.offlineImportBusy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    ToolOutlinedButton(onClick = { model.attempt { model.service().cancelNativeOfflineImport() } },
                        modifier = Modifier.fillMaxWidth()) { Text("가져오기 중지") }
                }
                var selected by remember { mutableStateOf<NativeOfflineRecording?>(null) }
                snapshot.offlineRecordings?.let { inventory ->
                    Text("보고된 녹음 ${inventory.items.size}개", style = MaterialTheme.typography.titleMedium)
                    inventory.items.forEachIndexed { index, item ->
                        Text("${index + 1}. ${item.uuid}", style = MaterialTheme.typography.bodyMedium)
                        Note(item.reportedBytes?.let { "기기 보고 ${java.text.NumberFormat.getIntegerInstance().format(it)}바이트" }
                            ?: "크기 미확인")
                        if (NativeOfflineImport.supports(item)) {
                            ToolOutlinedButton(onClick = { selected = item },
                                enabled = connected && !snapshot.busy && !snapshot.offlineImportBusy && !live.attached && !live.armed,
                                modifier = Modifier.fillMaxWidth()) { Text("기억 보관함으로 가져오기") }
                        } else Note("크기 미확인 또는 64MiB 제한 초과 · 가져오기 불가")
                    }
                }
                selected?.let { item ->
                    AlertDialog(onDismissRequest = { selected = null },
                        title = { Text("안경 녹음 가져오기") },
                        text = { Text("선택한 녹음을 휴대폰에 암호화해 저장합니다. 중단해도 받은 데이터는 보존되며 같은 항목을 다시 선택하면 재사용합니다. 안경 원본은 유지하며 전사·AI 전송은 실행하지 않습니다. 녹음 시각은 미확인입니다.") },
                        confirmButton = { TextButton(onClick = {
                            selected = null
                            model.attempt { model.service().importNativeOfflineRecording(item) }
                        }) { Text("가져오기") } },
                        dismissButton = { TextButton(onClick = { selected = null }) { Text("취소") } })
                }
            }
        }
        if (snapshot.loaded) {
            SettingsSection("기기 정보") {
                val verified = connected && snapshot.readback == DeviceReadback.VERIFIED
                Text(status.optString("deviceName").ifBlank { model.deviceName }, style = MaterialTheme.typography.titleMedium)
                settings.optString("firmwareVersion").takeIf { it.isNotBlank() }?.let { Note("보고된 펌웨어 $it") }
                val battery = status.deviceInt("battery")?.takeIf { it in 0..100 }
                OpticalQuickPair(first = { field ->
                    Column(field, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Note(if (verified) "안경 배터리" else "이전 배터리 보고값")
                        Text(battery?.let { "$it%" } ?: "미확인", style = MaterialTheme.typography.headlineMedium)
                        status.deviceFlag("isCharging")?.let { Note(if (it) "충전 중으로 보고됨" else "충전 안 함으로 보고됨") }
                    }
                }, second = { field ->
                    Column(field, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Note("설정 조회")
                        Text(snapshot.readback.label, style = MaterialTheme.typography.titleMedium)
                        Note(if (verified) "현재 연결의 응답 확인" else "현재 기기 상태 미확인")
                    }
                })
            }
            status.deviceInt("brightness")?.let { current ->
                var value by remember(current) { mutableIntStateOf(current) }
                SettingsSection("표시 밝기") {
                    SettingsValue("밝기", value.toString(), current.toString())
                    SettingsRange("밝기", value, 1, 17, 15, editable) { value = it }
                    ToolButton(onClick = { model.attempt { model.service().deviceSettings.brightness(value) } }, enabled = editable, modifier = Modifier.fillMaxWidth()) { Text("밝기 적용") }
                    status.deviceFlag("automaticBrightness")?.let { Note("자동 밝기: ${if (it) "켜짐" else "꺼짐"}") }
                }
            }
            val display = settings.optJSONObject("displayConfig")
            val currentHeight = display?.deviceInt("height")
            val currentDistance = display?.deviceInt("distance")
            if (currentHeight != null && currentDistance != null) {
                val reviewed = DisplayPositionPolicy.Values(currentHeight, currentDistance)
                var height by remember(currentHeight) { mutableIntStateOf(currentHeight) }
                var distance by remember(currentDistance) { mutableIntStateOf(currentDistance) }
                val requested = DisplayPositionPolicy.Values(height, distance)
                SettingsSection("화면 위치") {
                    SettingsValue("높이", height.toString(), currentHeight.toString())
                    SettingsRange("높이", height, 1, 6, 4, editable) { height = it }
                    SettingsValue("거리", distance.toString(), currentDistance.toString())
                    SettingsRange("거리", distance, 1, 3, 1, editable) { distance = it }
                    Note("수정한 항목만 적용합니다. 다른 축은 기기의 최신값으로 유지합니다.")
                    ToolButton(onClick = { model.attempt { model.service().deviceSettings.display(reviewed, requested) } },
                        enabled = editable && reviewed.valid() && requested.valid() && reviewed != requested,
                        modifier = Modifier.fillMaxWidth()) { Text("화면 위치 적용") }
                }
            }
            settings.deviceInt("autoLockTime")?.let { current ->
                var value by remember(current) { mutableIntStateOf(current) }
                SettingsSection("자동 절전") {
                    SettingsChoice("절전 시간", value, listOf(5, 10, 15, 25, 40, 60, 120).map { it to "${it}초" }, editable, reported = current) { value = it }
                    ToolButton(onClick = { model.attempt { model.service().deviceSettings.autoLock(value) } },
                        enabled = editable && value in listOf(5, 10, 15, 25, 40, 60, 120), modifier = Modifier.fillMaxWidth()) { Text("절전 시간 적용") }
                }
            }
            settings.optJSONObject("wakeupConfig")?.let { wake ->
                val current = wake.deviceFlag("headupSwitch"); val currentAngle = wake.deviceInt("headupDegree"); val currentCrown = wake.deviceInt("crownSwitch")
                if (current != null && currentAngle != null && currentCrown != null) {
                    val reviewed = HeadControlSettingsPolicy.Wakeup(current, currentAngle, currentCrown)
                    var enabled by remember(reviewed) { mutableStateOf(current) }; var angle by remember(reviewed) { mutableIntStateOf(currentAngle) }
                    var crown by remember(reviewed) { mutableIntStateOf(currentCrown) }
                    val requested = HeadControlSettingsPolicy.Wakeup(enabled, angle, crown)
                    SettingsSection("깨우기 방식") {
                        SettingsToggle("고개 들면 화면 켜기", enabled, editable, reported = current) { enabled = it }
                        SettingsValue("고개 드는 각도", "$angle°", "$currentAngle°")
                        SettingsRange("고개 드는 각도", angle, 0, 90, 0, editable, unit = "°") { angle = it }
                        val firmware = snapshot.initialization.firmwareVersion
                        val localContext = LocalContext.current
                        val rewindAllowed = model.config.optBoolean(NativeLiveRewind.CONSENT_KEY)
                        val localReady = NativeLiveRewind.localConfig(localContext, model.config) != null
                        val rewindReady = rewindAllowed && localReady && firmware == "1.0.7.15"
                        SettingsChoice("화면이 꺼졌을 때 다이얼 돌리기", crown,
                            CrownWakePolicy.choices(currentCrown, firmware, rewindReady), editable, reported = currentCrown) { crown = it }
                        UiDetails("다이얼 동작 지원 범위", "순정 1.0.7.15의 내장 프로그램 기준입니다. 최근 대화 다시 보기는 별도 허용·내장 음성 모델·종일 기록이 필요하며 실제 안경 표시와 다른 펌웨어는 미검증입니다.")
                        Note("수정한 항목만 적용합니다. 다른 기기 설정은 최신 재조회 값으로 유지합니다.")
                        ToolButton(onClick = { model.attempt { model.service().deviceSettings.wakeup(reviewed, requested) } },
                            enabled = editable && reviewed.valid() && requested.valid() && requested != reviewed &&
                                CrownWakePolicy.canSelect(crown, currentCrown, firmware, rewindReady),
                            modifier = Modifier.fillMaxWidth()) { Text("깨우기 설정 적용") }
                        if (firmware == "1.0.7.15" || rewindAllowed || currentCrown == 6) {
                            Note("최근 대화 다시 보기: 다이얼 실행 시 안경의 기존 음성 묶음을 휴대폰으로 받아 내장 모델로 전사합니다. 파일·기억 저장이나 외부 서버 전송은 하지 않습니다. 종일 기록을 자동으로 켜지 않습니다.")
                            if (!rewindAllowed) {
                                ToolOutlinedButton(onClick = {
                                    model.saveConfig(mapOf(NativeLiveRewind.CONSENT_KEY to "true"))
                                }, enabled = editable && firmware == "1.0.7.15",
                                    modifier = Modifier.fillMaxWidth()) { Text("최근 음성 전사 허용 (실험)") }
                            }
                            Note(when {
                                !rewindAllowed -> "휴대폰 처리 허용 안 됨"
                                firmware != "1.0.7.15" -> "현재 펌웨어 지원 미확인"
                                !localReady -> "내장 음성 모델 준비 필요"
                                else -> "휴대폰 내장 전사 준비 · 안경 실행 미검증"
                            })
                        }
                    }
                }
            }
            settings.optJSONObject("headGestures")?.let { head ->
                val enabledNow = head.deviceFlag("enabled"); val modeNow = head.deviceInt("mode")
                if (enabledNow != null && modeNow != null) {
                    val reviewed = HeadControlSettingsPolicy.Gestures(enabledNow, modeNow)
                    var enabled by remember(reviewed) { mutableStateOf(enabledNow) }; var mode by remember(reviewed) { mutableIntStateOf(modeNow) }
                    val requested = HeadControlSettingsPolicy.Gestures(enabled, mode)
                    SettingsSection("머리 제스처 제어") {
                        SettingsToggle("머리 제스처 허용", enabled, editable, reported = enabledNow) { enabled = it }
                        SettingsChoice("승인·거절 동작", mode, listOf(0 to "끄덕임 승인 · 좌우 흔들기 거절", 1 to "좌우 흔들기 승인 · 끄덕임 거절"), editable, reported = modeNow) { mode = it }
                        Note("수정한 항목만 적용합니다. 이 설정은 안경 자체 동작에 대한 것으로, EDITH의 업무 승인에는 사용하지 않습니다.")
                        ToolButton(onClick = { model.attempt { model.service().deviceSettings.headGestures(reviewed, requested) } },
                            enabled = editable && reviewed.valid() && requested.valid() && requested != reviewed,
                            modifier = Modifier.fillMaxWidth()) { Text("머리 제스처 적용") }
                    }
                }
            }
            settings.optJSONObject("crownConfig")?.let { crown ->
                val d = crown.deviceInt("direction"); val c = crown.deviceInt("double"); val l = crown.deviceInt("longPress")
                if (d != null && c != null && l != null) {
                    var direction by remember(d) { mutableIntStateOf(d) }; var double by remember(c) { mutableIntStateOf(c) }; var long by remember(l) { mutableIntStateOf(l) }
                    val reviewed = CrownShortcutPolicy.Values(d, c, l)
                    val requested = CrownShortcutPolicy.Values(direction, double, long)
                    SettingsSection("다이얼 조작") {
                        SettingsChoice("방향", direction, listOf(0 to "방향 0", 1 to "방향 1"), editable, reported = d) { direction = it }
                        SettingsChoice("두 번 누르기", double, CrownShortcutPolicy.choices(c, false), editable, reported = c) { double = it }
                        SettingsChoice("길게 누르기", long, CrownShortcutPolicy.choices(l, true), editable, reported = l) { long = it }
                        if (c !in 0..9 || l !in 0..9 || l == 6)
                            Note("현재 기기의 추가 단축 동작을 유지할 수 있습니다. 새 동작으로 지정하는 기능은 검증 전이며, 수정한 항목만 적용합니다.")
                        ToolButton(onClick = { model.attempt { model.service().deviceSettings.crown(reviewed, requested) } },
                            enabled = editable && reviewed.validReported() && requested != reviewed &&
                                CrownShortcutPolicy.target(reviewed, requested, reviewed) != null,
                            modifier = Modifier.fillMaxWidth()) { Text("다이얼 조작 적용") }
                    }
                }
            }
            settings.optJSONArray("supportedLanguages")?.let { languages ->
                val choices = (0 until languages.length()).map { languages.getString(it) }
                var language by remember(settings.optString("currentLang")) { mutableStateOf(settings.optString("currentLang")) }
                if (choices.isNotEmpty() && language.isNotBlank()) SettingsSection("안경 자체 시스템 언어") {
                    Note(if (choices.any(KoreanLanguage::isKoreanTag)) "안경이 한국어를 지원 언어로 보고했습니다. 적용 후 실제 표시를 확인하세요."
                    else "현재 안경이 보고한 시스템 언어에 한국어가 없습니다. 앱 화면·한국어 자막·질문과는 별개입니다. 미지원 언어를 강제 전송하지 않습니다.")
                    SettingsValue("시스템 언어", KoreanLanguage.deviceLanguageLabel(language),
                        KoreanLanguage.deviceLanguageLabel(settings.optString("currentLang")))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        choices.forEach { option -> FilterChip(language == option, { language = option },
                            label = { Text(KoreanLanguage.deviceLanguageLabel(option)) },
                            enabled = editable, modifier = Modifier.heightIn(min = 48.dp)) }
                    }
                    ToolButton(onClick = { model.attempt { model.service().deviceSettings.language(language) } }, enabled = editable, modifier = Modifier.fillMaxWidth()) { Text("언어 적용") }
                }
            }
            settings.optJSONObject("privacyConfig")?.let { privacy ->
                val labels = linkedMapOf("mic_switch" to "안경 마이크", "led_auto_light" to "표시등 자동 밝기", "log_switch" to "기기 로그")
                val values = remember(privacy.toString()) { mutableStateMapOf<String, Boolean>().apply { labels.keys.forEach { key -> privacy.deviceFlag(key)?.let { put(key, it) } } } }
                val currentLevel = exactDeviceInt(privacy.opt("led_light"))?.takeIf { it in 1..6 }
                var ledLevel by remember(currentLevel) { mutableStateOf(currentLevel) }
                val ledEditable = snapshot.initialization.firmwareVersion == "1.0.7.15"
                if (values.isNotEmpty() || currentLevel != null) SettingsSection("개인정보 및 하드웨어") {
                    labels.forEach { (key, label) -> values[key]?.let { SettingsToggle(label, it, editable, reported = privacy.deviceFlag(key)) { values[key] = it } } }
                    currentLevel?.let { reported ->
                        if (ledEditable) SettingsChoice("표시등 밝기", ledLevel ?: reported, (1..6).map { it to "${it}단계" },
                            editable, reported = reported) { ledLevel = it }
                        else Note("표시등 밝기: ${reported}단계 · 현재 펌웨어에서 변경 규격 미확인")
                    }
                    val changes = values.filter { (key, value) -> privacy.deviceFlag(key) != value }
                    val levelChange = ledLevel.takeIf { ledEditable && it != currentLevel }
                    ToolButton(onClick = { model.attempt { model.service().deviceSettings.privacy(changes, levelChange) } },
                        enabled = editable && (changes.isNotEmpty() || levelChange != null),
                        modifier = Modifier.fillMaxWidth()) { Text("개인정보 설정 적용") }
                }
            }
            settings.optJSONObject("voiceAssistantConfig")?.deviceFlag("enabled")?.let { current ->
                var enabled by remember(current) { mutableStateOf(current) }
                SettingsSection("안경 AI 자체 활성화") {
                    SettingsToggle("펌웨어 AI 허용", enabled, editable, reported = current) { enabled = it }
                    Note("기본 호출 조건: 펌웨어 AI · 음성 깨우기 · 앱 자동 응답")
                    Note("계정 연결·실제 호출 성공 미확인")
                    ToolButton(onClick = { model.attempt { model.service().deviceSettings.assistantEnabled(enabled) } }, enabled = editable && model.recommendedEditable, modifier = Modifier.fillMaxWidth()) { Text("안경 AI 활성화 적용") }
                }
            }
            settings.optJSONObject("voiceAssistantConfig")?.deviceFlag("voiceWakeup")?.let { current ->
                var enabled by remember(current) { mutableStateOf(current) }
                SettingsSection("음성 깨우기") {
                    SettingsToggle("안경 어시스턴트 깨우기 허용", enabled, editable, reported = current) { enabled = it }
                    ToolButton(onClick = { model.attempt { model.service().deviceSettings.voiceWake(enabled) } }, enabled = editable, modifier = Modifier.fillMaxWidth()) { Text("음성 깨우기 적용") }
                }
            }
            settings.optJSONObject("voiceAssistantConfig")?.deviceFlag("workMode")?.let { current ->
                var enabled by remember(current) { mutableStateOf(current) }
                SettingsSection("대화 끊기") {
                    SettingsToggle("AI가 말하는 중에 말로 끊기", enabled, editable, reported = current) { enabled = it }
                    ToolButton(onClick = { model.attempt { model.service().deviceSettings.interrupt(enabled) } }, enabled = editable, modifier = Modifier.fillMaxWidth()) { Text("대화 끊기 적용") }
                }
            }
            settings.optJSONObject("voiceAssistantConfig")?.deviceInt("wakeupWord")?.let { current ->
                var word by remember(current) { mutableStateOf(current) }
                SettingsSection("깨우기 명령어") {
                    SettingsChoice("명령어", word, listOf(2 to "Hey RayNeo (영어)", 1 to "샤오레이 샤오레이 (중국어)"), editable, reported = current) { word = it }
                    UiDetails("깨우기 언어 상세", "안경 펌웨어는 현재 확인된 프로토콜에서 영어·중국어 깨우기만 허용합니다. 한국어 깨우기 값은 확인되지 않았습니다. 영어로 깨우거나 다이얼의 어시스턴트 동작을 사용한 뒤 한국어로 질문할 수 있습니다. 실제 한국어 수신에는 안경 ASR 준비가 필요합니다.")
                    ToolButton(onClick = { model.attempt { model.service().deviceSettings.wakeWord(word) } }, enabled = editable, modifier = Modifier.fillMaxWidth()) { Text("깨우기 명령어 적용") }
                }
            }
            val units = settings.optJSONObject("systemUnitsConfig")
            val currentTime = units?.deviceInt("time_format")
            val currentTemp = units?.deviceInt("temp_unit")
            val currentMeasure = units?.deviceInt("measurement")
            if (currentTime != null && currentTemp != null && currentMeasure != null) {
                var time by remember(currentTime) { mutableIntStateOf(currentTime) }
                var temperature by remember(currentTemp) { mutableIntStateOf(currentTemp) }
                var measurement by remember(currentMeasure) { mutableIntStateOf(currentMeasure) }
                SettingsSection("시간 및 단위") {
                    SettingsChoice("시간", time, listOf(1 to "24시간제", 2 to "12시간제"), editable, reported = currentTime) { time = it }
                    SettingsChoice("온도", temperature, listOf(1 to "섭씨 °C", 2 to "화씨 °F"), editable, reported = currentTemp) { temperature = it }
                    SettingsChoice("측정 단위", measurement, listOf(1 to "미터법", 2 to "야드파운드법"), editable, reported = currentMeasure) { measurement = it }
                    ToolButton(onClick = { model.attempt { model.service().deviceSettings.units(time, temperature, measurement) } },
                        enabled = editable && listOf(time, temperature, measurement).all { it in 1..2 }, modifier = Modifier.fillMaxWidth()) { Text("시간 및 단위 적용") }
                }
            }
        }
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SectionLabel(title)
        content()
    }
}

/** A changed draft is not a device setting until the normal apply/readback flow. */
@Composable
private fun SettingsValue(title: String, draft: String, reported: String) {
    Text(title, style = MaterialTheme.typography.titleSmall)
    Text(draft, style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"),
        color = if (draft != reported) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
    if (draft != reported) {
        Note("편집값 · 미적용 / 기기 보고값: $reported")
    } else {
        Note("기기 보고값")
    }
}

@Composable
private fun SettingsToggle(title: String, value: Boolean, enabled: Boolean, reported: Boolean?, update: (Boolean) -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(OpticalControlShape)
        .then(if (focused) Modifier.border(2.dp, colors.primary, OpticalControlShape) else Modifier)
        .toggleable(value = value, enabled = enabled, role = Role.Switch,
            interactionSource = interaction, indication = LocalIndication.current, onValueChange = update)
        .padding(vertical = 8.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (reported == null) Note("기기 보고값 미확인")
            else if (value != reported) {
                Note("미적용 · 기기 보고값: " + if (reported) "켜짐" else "꺼짐")
            }
        }
        Switch(value, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun SettingsChoice(title: String, value: Int, choices: List<Pair<Int, String>>, enabled: Boolean, reported: Int, update: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) expanded = false }
    fun label(id: Int) = choices.firstOrNull { it.first == id }?.second ?: "기기 값 $id"
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Box {
            ToolOutlinedButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                Text(label(value), modifier = Modifier.weight(1f))
                Icon(Icons.Outlined.ExpandMore, contentDescription = null, modifier = Modifier.size(20.dp))
            }
            DropdownMenu(expanded && enabled, { expanded = false }) {
                choices.forEach { (id, label) ->
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = { update(id); expanded = false },
                        modifier = Modifier.semantics { selected = id == value },
                        trailingIcon = { if (id == value) Icon(Icons.Outlined.Check, null, tint = MaterialTheme.colorScheme.primary) },
                    )
                }
            }
        }
        if (value != reported) Note("미적용 · 기기 보고값: ${label(reported)}")
    }
}

/** Display physical command bounds without changing the existing slider mapping. */
@Composable
private fun SettingsRange(title: String, value: Int, min: Int, max: Int, steps: Int, enabled: Boolean,
                          unit: String = "", update: (Int) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
        Slider(value.toFloat(), { update(it.toInt()) }, valueRange = min.toFloat()..max.toFloat(),
            modifier = Modifier.semantics { contentDescription = title }, steps = steps, enabled = enabled)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("$min$unit", style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("$max$unit", style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // Keep the full-width slider for fast movement; step controls edit only the local draft.
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ToolOutlinedButton(
                onClick = { if (value in (min + 1)..max) update(value - 1) },
                enabled = enabled && value in (min + 1)..max,
                modifier = Modifier.weight(1f).semantics { contentDescription = "$title 1${unit} 감소" },
            ) { Text("−1$unit") }
            ToolOutlinedButton(
                onClick = { if (value in min until max) update(value + 1) },
                enabled = enabled && value in min until max,
                modifier = Modifier.weight(1f).semantics { contentDescription = "$title 1${unit} 증가" },
            ) { Text("+1$unit") }
        }
    }
}
