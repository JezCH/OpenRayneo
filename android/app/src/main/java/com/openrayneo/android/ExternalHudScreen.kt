// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun ExternalHudScreen(model: AppModel, phoneInputActive: Boolean) {
    val draft = model.externalHudDraft
    val pages = remember(draft) { ExternalHudText.pages(draft) }
    var page by remember(draft) { mutableIntStateOf(0) }
    var inputRejected by remember(draft) { mutableStateOf(false) }
    val transfer = model.externalHudTransfer
    var previewRequested by remember { mutableStateOf(transfer.phase != ExternalHudTransfer.Phase.IDLE) }
    val showingPreview = (previewRequested || transfer.busy) && pages.isNotEmpty()
    val scroll = rememberScrollState()
    val focusManager = LocalFocusManager.current
    LaunchedEffect(showingPreview) { scroll.scrollTo(0) }
    val incoming = model.externalHudIncoming
    val s = model.state
    val problem = when {
        phoneInputActive -> "휴대폰 음성 입력을 먼저 종료하세요."
        !s.available -> "연결 서비스 준비 중"
        else -> runCatching { model.service().checkExternalHudReady() }.fold({ null }, { it.message ?: "안경 전송 조건 미확인" })
    }
    val ready = problem == null && incoming == null && !transfer.busy
    val canSend = showingPreview && ready && pages.getOrNull(page)?.let(ExternalHudText::validPage) == true
    fun previous() { if (!transfer.busy && page > 0) page-- }
    fun next() { if (!transfer.busy && page < pages.lastIndex) page++ }
    fun send() {
        if (canSend && !phoneInputActive) model.sendExternalHudPage(page)
    }
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(if (showingPreview) "전송 미리보기" else "표시할 텍스트", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() })
            Note("일반 텍스트 · 추가 AI 요청 없음")
            Text(deviceConnectionStatus(s).label, style = MaterialTheme.typography.labelLarge)
            OpticalStateLine(problem ?: "전송 조건 확인됨 · 실제 안경 표시 미확인",
                if (problem == null) OpticalStatusTone.READY else OpticalStatusTone.ACTION)
        }
        incoming?.let { text ->
            OpticalPanel {
                Text("공유받은 텍스트", style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { heading() })
                val sharedPages = remember(text) { ExternalHudText.pages(text) }
                Note("${text.length}자 · ${sharedPages.size}페이지 · 아직 전송하지 않음")
                if (sharedPages.isNotEmpty()) {
                    Text(sharedPages.first(), style = opticalReadingStyle())
                    if (sharedPages.size > 1) Note("첫 페이지 미리보기 · 편집창에서 전체 내용 확인")
                }
                if (draft.isNotBlank()) Note("현재 편집 내용은 아래 사용 버튼을 누를 때만 교체됩니다.")
                ToolButton(onClick = {
                    model.resetExternalHudTransfer()
                    model.externalHudDraft = text; model.externalHudIncoming = null
                    previewRequested = false
                }, enabled = !transfer.busy, modifier = Modifier.fillMaxWidth()) { Text(if (draft.isBlank()) "편집창에 넣기" else "현재 입력 대신 이 텍스트 사용") }
                TextButton(onClick = { model.externalHudIncoming = null }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("공유 취소 · 기존 입력 유지")
                }
            }
        }
        if (!showingPreview) {
            OutlinedTextField(draft, { value ->
                if (value.length <= ExternalHudText.MAX_INPUT) {
                    inputRejected = false
                    model.resetExternalHudTransfer(); model.externalHudDraft = value
                } else {
                    inputRejected = true
                    model.notice = "4000자 이하의 텍스트를 선택하세요."
                }
            }, Modifier.fillMaxWidth(), label = { Text("복사한 답변 붙여넣기") }, minLines = 3, maxLines = 8,
                enabled = !transfer.busy, shape = OpticalControlShape,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                ),
                isError = inputRejected,
                supportingText = {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (inputRejected) Text("4000자 이하로 줄여 다시 붙여넣으세요. 기존 입력은 유지했습니다.")
                        Text("${draft.length}/${ExternalHudText.MAX_INPUT}자 · ${pages.size}페이지")
                    }
                })
            ToolButton(onClick = {
                focusManager.clearFocus()
                previewRequested = true
            }, enabled = pages.isNotEmpty() && incoming == null && !transfer.busy, modifier = Modifier.fillMaxWidth()) {
                Text("전송 미리보기")
            }
            if (draft.isNotEmpty()) TextButton(onClick = {
                model.resetExternalHudTransfer(); model.externalHudDraft = ""; inputRejected = false
            }, enabled = !transfer.busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("편집창 비우기") }
            if (draft.isNotBlank() && pages.isEmpty()) Note("표시할 수 있는 텍스트가 없습니다.")
        } else {
            ToolOutlinedButton(onClick = { previewRequested = false }, enabled = !transfer.busy,
                modifier = Modifier.fillMaxWidth()) { Text("텍스트 편집") }
            OpticalPanel {
                Text("${page + 1} / ${pages.size} 페이지",
                    style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                Surface(shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    contentColor = MaterialTheme.colorScheme.onSurface) {
                    Text(pages[page], style = opticalReadingStyle(),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 14.dp))
                }
                Note("휴대폰 미리보기 · 안경 실표시 미확인")
                OpticalQuickPair(
                    first = { modifier -> ToolOutlinedButton(onClick = { previous() },
                        enabled = !transfer.busy && page > 0, modifier = modifier.heightIn(min = 48.dp)) { Text("이전 페이지") } },
                    second = { modifier -> ToolOutlinedButton(onClick = { next() },
                        enabled = !transfer.busy && page < pages.lastIndex, modifier = modifier.heightIn(min = 48.dp)) { Text("다음 페이지") } },
                )
                ToolButton(onClick = { send() }, enabled = canSend, modifier = Modifier.fillMaxWidth()) {
                    Text(if (transfer.busy) "전송 중…" else if (transfer.page == page && transfer.phase != ExternalHudTransfer.Phase.IDLE) "이 페이지 다시 전송" else "이 페이지 안경에 표시")
                }
                if (incoming != null) Note("공유받은 텍스트를 사용하거나 취소한 뒤 전송하세요.")
                if (transfer.phase != ExternalHudTransfer.Phase.IDLE) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text("최근 전송 결과", style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.semantics { heading() })
                    OpticalStateLine("페이지 ${transfer.page + 1} · " + transfer.label,
                        when (transfer.phase) {
                            ExternalHudTransfer.Phase.WRITING -> OpticalStatusTone.WAITING
                            ExternalHudTransfer.Phase.FAILED -> OpticalStatusTone.ERROR
                            else -> OpticalStatusTone.NEUTRAL
                        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    if (transfer.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                // Scope arming to the reviewed draft and current connection eligibility.
                // A new shared text, edit or lost readiness requires explicit reactivation.
                ScopedHudKeyControls(
                    scopeKey = listOf(draft, incoming, problem), mode = HudKeyMode.PAGES,
                    eligible = incoming == null && problem == null, busy = transfer.busy,
                    canShow = canSend, hasPrevious = page > 0, hasNext = page < pages.lastIndex,
                    previous = { previous() }, next = { next() }, show = { send() },
                )
            }
        }
        Note("공유받은 내용은 직접 확인하고 전송하세요. 장기 기억에는 저장하지 않습니다.")
        UiDetails("텍스트 표시 방식", "제어문자는 공백으로 표시하고 공백뿐인 페이지는 생략합니다. 링크·첨부 파일 열기, 추가 AI 요청 및 자동 페이지 전환은 하지 않습니다.")
    }
}
