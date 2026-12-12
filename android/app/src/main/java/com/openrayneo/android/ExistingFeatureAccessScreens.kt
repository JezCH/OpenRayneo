// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@Composable
internal fun PersonalizationScreen() {
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OpticalHeroPanel {
            Text("개인화와 자동 참조", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            OrdinaryContextButton(prominent = true)
            Note("직접 입력한 개인화 정보와 자동 추출된 기억은 별개입니다. AI에 자동 첨부할 범위는 따로 지정합니다.")
        }
        AboutYouSection()
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
@Composable
internal fun LocalClockScreen(model: AppModel) {
    val s = model.state
    val connected = s.available && s.glasses.link.phase == LinkPhase.FULL && !s.glasses.disconnecting
    var minutes by rememberSaveable { mutableStateOf("5") }
    var seconds by rememberSaveable { mutableStateOf("0") }
    val minuteField = remember { BringIntoViewRequester() }
    val secondField = remember { BringIntoViewRequester() }
    val secondFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var focusedField by remember { mutableIntStateOf(0) }
    val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(focusedField, imeBottom) {
        if (imeBottom > 0 && focusedField != 0) {
            // Wait for the compact header and IME-adjusted viewport to be laid out.
            withFrameNanos {}
            when (focusedField) {
                1 -> minuteField.bringIntoView()
                2 -> secondField.bringIntoView()
            }
        }
    }
    val duration = minutes.toLongOrNull()?.takeIf { it in 0..1440 }?.let { m ->
        seconds.toLongOrNull()?.takeIf { it in 0..59 }?.let { sec -> (m * 60 + sec) * 1000 }
    }?.takeIf { it in 1000..LocalClockPolicy.MAX_TIMER_MS }
    var readout by remember { mutableStateOf<LocalClockPolicy.Readout?>(null) }
    var timerResult by remember { mutableStateOf("") }
    var watchResult by remember { mutableStateOf("") }
    LaunchedEffect(connected) {
        if (!connected) { readout = null; timerResult = ""; watchResult = ""; return@LaunchedEffect }
        while (true) {
            readout = runCatching { model.service().clockReadout() }.getOrNull()
            delay(1000)
        }
    }
    fun command(kind: LocalClockPolicy.Kind, ms: Long? = null) {
        model.attempt {
            val result = model.service().controlLocalClock(LocalClockPolicy.Command(kind, ms))
            when (kind) {
                LocalClockPolicy.Kind.TIMER_START, LocalClockPolicy.Kind.TIMER_CANCEL, LocalClockPolicy.Kind.TIMER_READ,
                LocalClockPolicy.Kind.TIMER_PAUSE, LocalClockPolicy.Kind.TIMER_RESUME -> timerResult = result
                LocalClockPolicy.Kind.WATCH_START, LocalClockPolicy.Kind.WATCH_STOP, LocalClockPolicy.Kind.WATCH_RESET, LocalClockPolicy.Kind.WATCH_READ -> watchResult = result
            }
            readout = model.service().clockReadout()
        }
    }
    Column(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }
        .imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (imeBottom == 0) {
            OpticalStateLine(deviceConnectionStatus(s).label, if (connected) OpticalStatusTone.READY else OpticalStatusTone.ACTION)
            if (!connected) Note("안경 연결 후 시작할 수 있습니다.")
        }
        OpticalHeroPanel {
            if (imeBottom == 0) {
                ClockInstrumentHeading("타이머", OpticalCommand.CLOCK)
                // Draft duration is deliberately not presented as a countdown.
                Text("설정할 시간", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val compact = maxWidth < 260.dp || LocalDensity.current.fontScale > 1.3f
                    val style = if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.displaySmall
                    Text(duration?.let { ms ->
                        val total = ms / 1000
                        if (total >= 3600) String.format(java.util.Locale.ROOT, "%02d:%02d:%02d", total / 3600, total % 3600 / 60, total % 60)
                        else String.format(java.util.Locale.ROOT, "%02d:%02d", total / 60, total % 60)
                    } ?: "—", style = style.copy(fontFeatureSettings = "tnum"),
                        modifier = Modifier.semantics {
                            stateDescription = duration?.let { ms ->
                                val total = ms / 1000
                                "${total / 60}분 ${total % 60}초"
                            } ?: "유효한 시간 없음"
                        },
                        color = MaterialTheme.colorScheme.onSurface)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(1, 3, 5, 10, 25).forEach { preset ->
                        FilterChip(selected = minutes.toIntOrNull() == preset && seconds.toIntOrNull() == 0,
                            onClick = { minutes = preset.toString(); seconds = "0" },
                            label = { Text("${preset}분") }, modifier = Modifier.heightIn(min = 48.dp))
                    }
                }
            }
            // The fields stay at the same composition position during IME changes.
            // Presets and the non-editing readout do not consume the editing viewport.
            OpticalQuickPair(first = { modifier ->
                OutlinedTextField(minutes, { minutes = it.filter(Char::isDigit).take(4) },
                    modifier.testTag("local-clock-minutes").bringIntoViewRequester(minuteField).onFocusChanged {
                        if (it.isFocused) focusedField = 1 else if (focusedField == 1) focusedField = 0
                    }, label = { Text("분") }, singleLine = true,
                    isError = minutes.toLongOrNull()?.let { it !in 0..1440 } ?: minutes.isNotEmpty(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { secondFocus.requestFocus() }))
            }, second = { modifier ->
                OutlinedTextField(seconds, { seconds = it.filter(Char::isDigit).take(2) },
                    modifier.testTag("local-clock-seconds").focusRequester(secondFocus)
                        .bringIntoViewRequester(secondField).onFocusChanged {
                        if (it.isFocused) focusedField = 2 else if (focusedField == 2) focusedField = 0
                    }, label = { Text("초") }, singleLine = true,
                    isError = seconds.toLongOrNull()?.let { it !in 0..59 } ?: seconds.isNotEmpty(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus(); keyboard?.hide() }))
            })
            if (duration == null) Note("분 0~1440, 초 0~59 · 총 1초~24시간으로 입력하세요.")
            if (imeBottom == 0) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ClockReadout(readout?.timer)
            }
            val phase = readout?.timerPhase
            val action = when (phase) {
                LocalClockPolicy.TimerPhase.RUNNING -> LocalClockPolicy.Kind.TIMER_PAUSE
                LocalClockPolicy.TimerPhase.PAUSED -> LocalClockPolicy.Kind.TIMER_RESUME
                else -> LocalClockPolicy.Kind.TIMER_START
            }
            OpticalQuickPair(first = { modifier ->
                ToolButton(onClick = { command(action, if (action == LocalClockPolicy.Kind.TIMER_START) duration else null) },
                    enabled = connected && phase != null && (action != LocalClockPolicy.Kind.TIMER_START || duration != null),
                    modifier = modifier) { Text(when (action) {
                        LocalClockPolicy.Kind.TIMER_PAUSE -> "일시정지"
                        LocalClockPolicy.Kind.TIMER_RESUME -> "재개"
                        else -> "타이머 시작"
                    }) }
            }, second = { modifier ->
                ToolOutlinedButton(onClick = { command(LocalClockPolicy.Kind.TIMER_CANCEL) },
                    enabled = connected && (phase == LocalClockPolicy.TimerPhase.RUNNING || phase == LocalClockPolicy.TimerPhase.PAUSED),
                    modifier = modifier) { Text("타이머 취소") }
            })
            if (timerResult.isNotBlank() && phase != LocalClockPolicy.TimerPhase.COMPLETED) Note(timerResult)
        }
        OpticalPanel {
            ClockInstrumentHeading("스톱워치", OpticalCommand.CLOCK)
            ClockReadout(readout?.stopwatch)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            OpticalQuickPair(first = { modifier ->
                ToolButton(onClick = { command(LocalClockPolicy.Kind.WATCH_START) },
                    enabled = connected, modifier = modifier) { Text("스톱워치 시작") }
            }, second = { modifier ->
                ToolOutlinedButton(onClick = { command(LocalClockPolicy.Kind.WATCH_STOP) },
                    enabled = connected, modifier = modifier) { Text("스톱워치 정지") }
            })
            TextButton(onClick = { command(LocalClockPolicy.Kind.WATCH_RESET) }, enabled = connected,
                modifier = Modifier.heightIn(min = 48.dp)) { Text("스톱워치 초기화") }
            if (watchResult.isNotBlank()) Note(watchResult)
        }
        Note("타이머 완료 알림은 기존 휴대폰/안경 알림 설정을 따릅니다. 서비스 종료·수동 연결 해제·기기 변경 시 초기화됩니다. 절전 중 알림이 늦어질 수 있으므로 중요 안전 알람으로 사용하지 마세요.")
    }
}

@Composable
private fun ClockInstrumentHeading(title: String, symbol: OpticalCommand) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OpticalCommandGlyph(symbol, MaterialTheme.colorScheme.primary, Modifier.size(24.dp))
        Text(title, modifier = Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun ClockReadout(readout: String?) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("휴대폰 실행 상태", style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(readout ?: "상태 확인 대기", style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"))
    }
}
