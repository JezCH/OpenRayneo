// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RecordMigrationScreen(model: AppModel) {
    val state = model.state.migration
    var port by remember { mutableStateOf("8767") }
    var token by remember { mutableStateOf("") }
    var includeAudio by remember { mutableStateOf(true) }
    var confirm by remember { mutableStateOf(false) }
    var showInstructions by remember { mutableStateOf(false) }
    val portField = remember { BringIntoViewRequester() }
    val tokenField = remember { BringIntoViewRequester() }
    val tokenFocus = remember { FocusRequester() }
    var focusedField by remember { mutableIntStateOf(0) }
    val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(focusedField, imeBottom) {
        if (imeBottom > 0 && focusedField != 0) {
            withFrameNanos { }
            when (focusedField) {
                1 -> portField.bringIntoView()
                2 -> tokenField.bringIntoView()
            }
        }
    }
    val autoSummary = SummaryDispatchPolicy.autoEnabled(model.config.optString("memoryAutoSummary"))
    val validPort = port.toIntOrNull()?.takeIf { it in 1024..65535 }
    val credential = token.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("Authorization: Bearer ", true) }
        ?.drop("Authorization: Bearer ".length)?.trim() ?: token.trim()
    val validCredential = credential.length in 16..256 && credential.all { it.code in 33..126 }
    val ready = validPort != null && validCredential
    val available = model.state.available
    val targetSync = model.state.recordSync.enabled
    val sourcePanel: @Composable () -> Unit = {
        OpticalPanel {
            Text("1. 원본 앱 연결", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            Note("기존 앱을 삭제하거나 초기화하지 마세요. 같은 휴대폰에 서로 다른 패키지로 설치된 OpenRayneo 사이에서만 사용할 수 있습니다.")
            Note("기존 앱의 녹음·편집을 종료하고 기록 동기화를 켠 뒤 전용 토큰을 복사하세요.")
            Note("신뢰할 수 있는 네트워크에서만 진행하고, 이전 후 기존 앱의 동기화를 끄세요. 새 앱은 내부 주소 127.0.0.1로만 연결합니다.")
            ToolOutlinedButton(onClick = { showInstructions = !showInstructions }, modifier = Modifier.fillMaxWidth()) {
                Text(if (showInstructions) "원본 앱 연결 방법 접기" else "원본 앱 연결 방법")
            }
            if (showInstructions) {
                Note("기존 OpenRayneo에서 설정 → DSH Go 및 외부 Agent → 기록 동기화를 여세요. 포트와 전용 토큰 또는 복사한 연결 정보를 아래에 입력하세요.")
            }
            if (!available) OpticalStateLine("서비스 상태 확인 대기", OpticalStatusTone.NEUTRAL)
            if (targetSync) {
                Note("이전하려면 새 앱의 기록 동기화를 먼저 꺼야 합니다.")
                ToolOutlinedButton(onClick = { model.attempt { model.service().recordSync.stop() } },
                    modifier = Modifier.fillMaxWidth()) { Text("새 앱 동기화 끄기") }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) },
                Modifier.fillMaxWidth().bringIntoViewRequester(portField).onFocusChanged {
                    if (it.isFocused) focusedField = 1 else if (focusedField == 1) focusedField = 0
                },
                enabled = !state.busy, label = { Text("기존 앱 동기화 포트") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { tokenFocus.requestFocus() }),
                isError = port.isNotEmpty() && validPort == null,
                shape = OpticalControlShape,
                supportingText = { if (port.isNotEmpty() && validPort == null) Text("1024~65535 사이의 포트를 입력하세요.") })
            OutlinedTextField(token, { token = it.take(1024) },
                Modifier.fillMaxWidth().focusRequester(tokenFocus).bringIntoViewRequester(tokenField).onFocusChanged {
                    if (it.isFocused) focusedField = 2 else if (focusedField == 2) focusedField = 0
                }, enabled = !state.busy,
                label = { Text("기록 동기화 전용 토큰 또는 복사한 정보") }, shape = OpticalControlShape,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = PasswordVisualTransformation(),
                isError = token.isNotBlank() && !validCredential,
                supportingText = { Text(if (token.isNotBlank() && !validCredential)
                    "전용 토큰을 다시 복사하세요. 공백 없는 ASCII 문자 16~256자가 필요합니다."
                    else "기존 앱에서 복사한 전용 토큰을 붙여넣으세요.") })
            Note("토큰은 이전에만 사용하며 저장하지 않습니다.")
            ToolButton(onClick = {
                val p = validPort ?: return@ToolButton
                model.attempt { model.service().previewMigration(p, credential) }
                token = ""
            }, enabled = available && !state.busy && ready && !targetSync, modifier = Modifier.fillMaxWidth()) { Text("이전 가능 항목 확인") }
            if (!state.busy && !ready) Note("포트와 전용 토큰을 확인하세요.")
        }
    }
    val resultsPanel: @Composable () -> Unit = {
        OpticalPanel {
            Text("2. 이전 범위 및 결과", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            OpticalStateLine(state.status, when {
                state.busy -> OpticalStatusTone.ACTIVE
                state.failed > 0 -> OpticalStatusTone.ERROR
                else -> OpticalStatusTone.NEUTRAL
            })
            if (state.busy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Note("전체 진행률 미확인")
            }
            val hasCounts = state.records > 0 || state.people > 0 || state.importedRecords > 0 ||
                state.importedPeople > 0 || state.failed > 0
            if (state.prepared || hasCounts) {
                Text("이전 대상", style = MaterialTheme.typography.labelLarge)
                OpticalQuickPair(first = { modifier ->
                    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("대상 기록", style = MaterialTheme.typography.labelMedium)
                        Text("${state.records}개", style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"))
                    }
                }, second = { modifier ->
                    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("대상 인물", style = MaterialTheme.typography.labelMedium)
                        Text("${state.people}명", style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"))
                    }
                })
                Note("원본 음성 약 ${state.audioBytes / 1_048_576} MiB · 제외/중복 ${state.skipped}개")
                if (!state.prepared) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text("실제 저장 결과", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                    OpticalQuickPair(first = { modifier ->
                        Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("저장된 기록", style = MaterialTheme.typography.labelMedium)
                            Text("${state.importedRecords}개", style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"))
                        }
                    }, second = { modifier ->
                        Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("저장된 인물", style = MaterialTheme.typography.labelMedium)
                            Text("${state.importedPeople}명", style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"))
                        }
                    })
                    OpticalStateLine("실패 ${state.failed}개", if (state.failed > 0) OpticalStatusTone.ERROR else OpticalStatusTone.NEUTRAL)
                }
            }
            if (state.busy) {
                ToolOutlinedButton(onClick = { model.attempt { model.service().migration.cancel() } }, modifier = Modifier.fillMaxWidth()) { Text("이전 중지") }
            } else if (state.prepared) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text("가져오기 범위", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                OpticalCheckRow(checked = includeAudio, onCheckedChange = { includeAudio = it }) {
                    Text("원본 음성도 함께 가져오기", style = MaterialTheme.typography.titleSmall)
                    Note("끄면 전사·기억·요약만 이전합니다.")
                }
                Note("동일 ID의 기록과 인물은 덮어쓰지 않습니다. 미완료 기록은 제외합니다.")
                if (!available) OpticalStateLine("서비스 상태 확인 대기", OpticalStatusTone.NEUTRAL)
                if (targetSync) {
                    Note("이전하려면 새 앱의 기록 동기화를 먼저 꺼야 합니다.")
                    ToolOutlinedButton(onClick = { model.attempt { model.service().recordSync.stop() } },
                        modifier = Modifier.fillMaxWidth()) { Text("새 앱 동기화 끄기") }
                }
                if (autoSummary) {
                    Note("기록을 옮기는 동안 자동 AI 요약이 실행되지 않도록 먼저 끄세요. 이전이 끝나면 직접 다시 켤 수 있습니다.")
                    ToolOutlinedButton(onClick = { model.saveConfig(mapOf("memoryAutoSummary" to "false")) },
                        modifier = Modifier.fillMaxWidth()) { Text("자동 요약 끄기") }
                }
                ToolButton(onClick = { confirm = true }, enabled = available && !state.busy && !autoSummary && !targetSync, modifier = Modifier.fillMaxWidth()) { Text("선택 범위 가져오기") }
                TextButton(onClick = { model.attempt { model.service().migration.cancel() } },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = OpticalControlShape) { Text("이전 목록 지우기") }
            }
            Note("음성 지문(화자 학습 데이터), 개인 설정, 토픽/프로필, 연결 키, 외부 서비스 로그인은 이 이전 경로로 옮기지 않습니다. 일부 실패 시 원본은 그대로 두고 다시 시도하세요.")
        }
    }
    val showResultFirst = state.prepared || state.busy || state.records > 0 || state.people > 0
    val listState = rememberLazyListState()
    LaunchedEffect(showResultFirst) {
        // Key retention otherwise keeps the previous setup item visible after reordering.
        listState.scrollToItem(0)
    }
    LazyColumn(modifier = Modifier.fillMaxSize().imePadding(), state = listState, contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (showResultFirst) {
            item(key = "migration-results") { resultsPanel() }
            item(key = "migration-source") { sourcePanel() }
        } else {
            item(key = "migration-source") { sourcePanel() }
            item(key = "migration-results") { resultsPanel() }
        }
    }
    if (confirm) OpticalDecisionDialog(onDismissRequest = { confirm = false },
        title = { Text("기존 기록을 가져올까요?") },
        text = { Text("기존 앱에서 읽기만 하고 새 앱에 암호화하여 저장합니다. " +
            if (includeAudio) "원본 음성도 옮깁니다. 저장공간을 확인하세요." else "원본 음성을 제외하고 전사·기억·요약만 옮깁니다.") },
        confirmButton = { OpticalDialogConfirm(onClick = { confirm = false; model.attempt { model.service().transferMigration(includeAudio) } },
            enabled = available && state.prepared && !state.busy && !autoSummary && !targetSync) { Text("가져오기") } },
        dismissButton = { OpticalDialogDismiss(onClick = { confirm = false }) { Text("취소") } })
}
