// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalWindowInfo
import android.view.KeyEvent
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ExternalHudScreen(model: AppModel, phoneInputActive: Boolean) {
    val draft = model.externalHudDraft
    val pages = remember(draft) { ExternalHudText.pages(draft) }
    var page by remember(draft) { mutableIntStateOf(0) }
    val transfer = model.externalHudTransfer
    val incoming = model.externalHudIncoming
    val s = model.state
    val problem = when {
        phoneInputActive -> "휴대폰 음성 입력을 먼저 종료하세요."
        !s.available -> "연결 서비스 준비 중"
        else -> runCatching { model.service().checkExternalHudReady() }.fold({ null }, { it.message ?: "안경 전송 조건 미확인" })
    }
    val ready = problem == null && incoming == null && !transfer.busy
    val canSend = ready && pages.getOrNull(page)?.let(ExternalHudText::validPage) == true
    fun previous() { if (!transfer.busy && page > 0) page-- }
    fun next() { if (!transfer.busy && page < pages.lastIndex) page++ }
    fun send() {
        if (canSend && !phoneInputActive) model.sendExternalHudPage(page)
    }
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OpticalPanel {
            Text("외부 AI 답변 · 일반 텍스트", style = MaterialTheme.typography.titleLarge)
            Text(deviceConnectionStatus(s).label, style = MaterialTheme.typography.labelLarge)
            Note("추가 AI 요청 없이 공유하거나 붙여넣은 텍스트를 페이지별로 표시합니다.")
            Note(problem ?: "전송 조건 확인됨 · 실제 안경 표시 미확인")
            if (transfer.phase != ExternalHudTransfer.Phase.IDLE) {
                Text("페이지 ${transfer.page + 1} · " + transfer.label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (transfer.phase == ExternalHudTransfer.Phase.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                if (transfer.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
        incoming?.let { text ->
            OpticalPanel {
                Text("공유받은 텍스트", style = MaterialTheme.typography.titleMedium)
                Note("${text.length}자 · ${ExternalHudText.pages(text).size}페이지 · 아직 전송하지 않음")
                Text(ExternalHudText.pages(text).firstOrNull().orEmpty())
                ToolButton(onClick = {
                    model.resetExternalHudTransfer()
                    model.externalHudDraft = text; model.externalHudIncoming = null
                }, enabled = !transfer.busy, modifier = Modifier.fillMaxWidth()) { Text(if (draft.isBlank()) "편집창에 넣기" else "현재 입력 대신 이 텍스트 사용") }
                TextButton(onClick = { model.externalHudIncoming = null }) { Text("공유 취소 · 기존 입력 유지") }
            }
        }
        SectionLabel("표시할 텍스트")
        OutlinedTextField(draft, { value ->
            if (value.length <= ExternalHudText.MAX_INPUT) {
                model.resetExternalHudTransfer(); model.externalHudDraft = value
            } else model.notice = "4000자 이하의 텍스트를 선택하세요."
        }, Modifier.fillMaxWidth(), label = { Text("복사한 답변 붙여넣기") }, minLines = 3, maxLines = 8, enabled = !transfer.busy)
        Note("${draft.length}/${ExternalHudText.MAX_INPUT}자 · 제어문자는 공백으로 표시, 공백뿐인 페이지 생략")
        if (pages.isNotEmpty()) OpticalPanel {
            Text("미리보기 ${page + 1}/${pages.size}", style = MaterialTheme.typography.titleMedium)
            Text(pages[page])
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ToolOutlinedButton(onClick = { previous() }, enabled = !transfer.busy && page > 0) { Text("이전") }
                ToolOutlinedButton(onClick = { next() }, enabled = !transfer.busy && page < pages.lastIndex) { Text("다음") }
            }
            ToolButton(onClick = { send() }, enabled = canSend, modifier = Modifier.fillMaxWidth()) {
                Text(if (transfer.busy) "전송 중…" else if (transfer.page == page && transfer.phase != ExternalHudTransfer.Phase.IDLE) "이 페이지 다시 전송" else "이 페이지 안경에 표시")
            }
            // Scope arming to the reviewed draft and current connection eligibility.
            // A new shared text, edit or lost readiness requires explicit reactivation.
            ExternalHudKeyControls(draft, incoming, problem, transfer.busy, canSend,
                page > 0, page < pages.lastIndex, { previous() }, { next() }, { send() })
        }
        TextButton(onClick = { model.resetExternalHudTransfer(); model.externalHudDraft = "" }, enabled = draft.isNotEmpty() && !transfer.busy) { Text("편집창 비우기") }
        Note("일반 텍스트만 사용합니다. 링크를 열거나 첨부 파일을 읽지 않습니다. AI 요청, 장기 기억 저장, 자동 페이지 전환을 하지 않습니다. 공유받은 내용은 직접 확인하고 전송하세요.")
    }
}

/** No global key listener, automatic page sending, or implicit permission. */
@Composable
private fun ExternalHudKeyControls(
    draft: String, incoming: String?, problem: String?, busy: Boolean, canSend: Boolean,
    hasPrevious: Boolean, hasNext: Boolean, previous: () -> Unit, next: () -> Unit, show: () -> Unit,
) {
    val requester = remember { FocusRequester() }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    var focused by remember { mutableStateOf(false) }
    var armed by remember(draft, incoming, problem) { mutableStateOf(false) }
    LaunchedEffect(windowFocused) { if (!windowFocused) armed = false }
    Text("무음 키 조작", style = MaterialTheme.typography.labelLarge)
    Note("물리 키보드·HID: 왼쪽/오른쪽은 미리보기 이전/다음, Enter/가운데는 현재 페이지 전송, Esc는 해제. 페이지 이동만으로 전송하지 않습니다.")
    Column(Modifier.fillMaxWidth().focusRequester(requester)
        .onFocusChanged { focused = it.isFocused; if (!focused) armed = false }
        .onPreviewKeyEvent { event ->
            val key = event.nativeKeyEvent
            val command = when (key.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> ScopedHudKeys.Command.PREVIOUS
                KeyEvent.KEYCODE_DPAD_RIGHT -> ScopedHudKeys.Command.NEXT
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_BUTTON_A -> ScopedHudKeys.Command.SHOW
                KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BUTTON_B -> ScopedHudKeys.Command.DISARM
                else -> null
            }
            when (ScopedHudKeys.decide(command, ScopedHudKeys.Scope(
                armed && incoming == null && problem == null, focused, windowFocused,
                busy, canSend, hasPrevious, hasNext),
                physical = key.device?.isVirtual == false, unmodified = key.hasNoModifiers(),
                down = key.action == KeyEvent.ACTION_DOWN, repeated = key.repeatCount != 0,
                cancelled = key.isCanceled)) {
                ScopedHudKeys.Result.IGNORE -> false
                ScopedHudKeys.Result.CONSUME -> true
                ScopedHudKeys.Result.PREVIOUS -> { previous(); true }
                ScopedHudKeys.Result.NEXT -> { next(); true }
                ScopedHudKeys.Result.SHOW -> { show(); true }
                ScopedHudKeys.Result.DISARM -> { armed = false; true }
            }
        }.focusable().padding(vertical = 8.dp)) {
        Text(if (armed && focused && windowFocused) "키 입력 대기 중" else "키 입력 비활성",
            style = MaterialTheme.typography.bodyMedium)
    }
    ToolOutlinedButton(onClick = {
        if (armed) armed = false
        else { requester.requestFocus(); armed = focused && windowFocused }
    }, enabled = armed || (problem == null && incoming == null && !busy && windowFocused)) {
        Text(if (armed && focused && windowFocused) "키 조작 해제" else "키 조작 활성화")
    }
    Note("다른 입력창·화면으로 이동하거나 연결 조건 또는 텍스트가 바뀌면 해제됩니다. 안경 자체 다이얼의 키 매핑은 확인되지 않았습니다.")
}
