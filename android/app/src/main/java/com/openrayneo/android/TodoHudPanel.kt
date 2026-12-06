// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Explicit phone review of the native todo list; no AI, separate data store,
 * official companion dependency, or automatic mutation from an old HUD page. */
@Composable
internal fun TodoHudPanel(model: AppModel, device: String?, editable: Boolean, phoneInputActive: Boolean) {
    val owner = if (device != null) runCatching { model.service().content }.getOrNull() else null
    val revision = owner?.todoReviewRevision
    var snapshot by remember(device, owner, revision) { mutableStateOf<List<TodoHudItem>?>(null) }
    var page by remember(device, owner, revision) { mutableIntStateOf(0) }
    var message by remember(device, owner, revision) { mutableStateOf("") }
    var review by remember(device, owner, revision) { mutableStateOf<TodoHudItem?>(null) }
    var lastSent by remember(device, owner, revision) { mutableStateOf<TodoHudPages.Page?>(null) }
    val currentRows = model.state.content.todos
    val currentPending = runCatching { TodoHudItem.snapshot(currentRows) }.getOrNull()
    val unknown = currentRows.count { it.optString("syncState") == "outcome_unknown" }
    val fresh = snapshot != null && snapshot == currentPending && device != null
    val pages = remember(snapshot) { runCatching { snapshot?.let(TodoHudPages::build).orEmpty() } }
    val frame = pages.getOrNull()?.getOrNull(page)
    val canAct = editable && !phoneInputActive && !model.reviewedHudBusy && device != null && owner != null && revision != null
    val hudReady = canAct && runCatching { model.service().checkExternalHudReady() }.isSuccess
    fun read() {
        val expected = device ?: return
        model.attempt {
            val service = model.service()
            check(service.authenticatedNavigationDevice == expected && service.content === owner &&
                owner?.todoReviewRevision == revision) { "안경 연결이 변경되었습니다." }
            snapshot = null
            lastSent = null
            review = null
            message = ""
            val content = service.content
            content.runWithResult({
                JSONObject().put("items", JSONArray(content.events(1))).put("readBack", true)
            }) { result ->
                result.mapCatching { TodoHudItem.snapshot(it.getJSONArray("items").objects()) }.onSuccess {
                    if (runCatching { model.service() === service && service.authenticatedNavigationDevice == expected &&
                            service.content.todoReviewRevision == revision }.getOrDefault(false)) {
                        snapshot = it
                        page = 0
                    }
                }.onFailure { message = it.message ?: "할 일 조회 실패" }
            }
        }
    }
    review?.let { item ->
        val valid = canAct && fresh && frame?.items?.firstOrNull() == item
        OpticalDecisionDialog(onDismissRequest = { review = null },
            title = { Text("이 할 일을 완료할까요?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(item.title, style = opticalReadingStyle())
                    if (!valid) OpticalStateLine("현재 목록 또는 실행 조건을 다시 확인하세요.", OpticalStatusTone.ACTION)
                }
            },
            confirmButton = {
                OpticalDialogConfirm(enabled = valid, onClick = {
                    val expected = device ?: return@OpticalDialogConfirm
                    review = null
                    model.attempt {
                        val service = model.service()
                        check(service.authenticatedNavigationDevice == expected && service.content === owner &&
                            service.content.todoReviewRevision == revision) { "안경 연결이 변경되었습니다." }
                        val content = service.content
                        check(!content.state.busy && TodoHudItem.snapshot(content.state.todos) == snapshot) {
                            "할 일 목록이 변경되었습니다. 다시 읽으세요."
                        }
                        snapshot = null
                        lastSent = null
                        message = ""
                        val args = JSONObject().put("event_id", item.id).put("completed", true)
                            .put("request_id", UUID.randomUUID().toString())
                        content.runWithResult({ content.todo("update", args, reviewed = item) }) { result ->
                            message = result.fold({
                                if (it.optBoolean("readBack")) "완료 변경이 기기 재조회로 확인되었습니다. 목록을 다시 읽으세요."
                                else "완료 요청 결과 미확인 · 목록을 다시 읽어 확인하세요. 자동 재전송하지 않습니다."
                            }, { it.message ?: "완료 결과 확인 실패 · 다시 읽으세요." })
                        }
                    }
                }) { Text("완료 요청") }
            },
            dismissButton = { OpticalDialogDismiss(onClick = { review = null }) { Text("취소") } })
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionLabel("할 일 HUD")
        when {
            snapshot != null && !fresh -> OpticalStateLine(
                "목록 또는 연결 상태 변경 · 다시 읽기 필요", OpticalStatusTone.ACTION)
            fresh && frame != null -> OpticalStateLine("기기 목록 확인 · 미완료 ${snapshot?.size ?: 0}개", OpticalStatusTone.READY)
            else -> OpticalStateLine("기기 목록 읽기 필요", OpticalStatusTone.NEUTRAL)
        }
        ToolOutlinedButton(onClick = { read() }, enabled = canAct, modifier = Modifier.fillMaxWidth()) {
            Text(if (snapshot == null) "기기 할 일 읽기" else "목록 다시 읽기")
        }
        if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (unknown > 0) OpticalStateLine("변경 결과 미확인 ${unknown}개 · 아래 목록에서 확인하세요.", OpticalStatusTone.WAITING)
        pages.exceptionOrNull()?.let { OpticalStateLine(it.message ?: "HUD 페이지 구성 실패", OpticalStatusTone.ERROR) }
        if (fresh && frame != null) {
            val pageCount = pages.getOrThrow().size
            val transfer = model.todoHudTransfer
            val currentTransfer = lastSent == frame && transfer.page == page &&
                transfer.phase != ExternalHudTransfer.Phase.IDLE
            OpticalHeroPanel {
                Text("${page + 1} / $pageCount 페이지",
                    style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                Note("휴대폰 미리보기 · 안경 실표시 미확인")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text(frame.text, style = opticalReadingStyle(),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
            }
            if (pageCount > 1) OpticalQuickPair(
                first = { modifier ->
                    ToolOutlinedButton(onClick = { page-- }, enabled = canAct && page > 0,
                        modifier = modifier.heightIn(min = 48.dp)) { Text("이전 페이지") }
                },
                second = { modifier ->
                    ToolOutlinedButton(onClick = { page++ }, enabled = canAct && page < pageCount - 1,
                        modifier = modifier.heightIn(min = 48.dp)) { Text("다음 페이지") }
                },
            )
            ToolButton(onClick = {
                val expected = device ?: return@ToolButton
                if (!canAct || !fresh) return@ToolButton
                val reviewed = snapshot ?: return@ToolButton
                val reviewedOwner = owner ?: return@ToolButton
                val reviewedRevision = revision ?: return@ToolButton
                lastSent = frame
                model.sendTodoHudPage(page, frame.text, expected, reviewedOwner, reviewedRevision, reviewed)
            }, enabled = hudReady, modifier = Modifier.fillMaxWidth()) { Text("이 페이지 안경에 표시") }
            if (!hudReady) OpticalStateLine(
                if (phoneInputActive) "휴대폰 음성 입력을 먼저 종료하세요." else "안경 연결·화면 제어·집중 모드를 확인하세요.",
                OpticalStatusTone.ACTION)
            if (currentTransfer) OpticalStateLine(transfer.label, when (transfer.phase) {
                ExternalHudTransfer.Phase.WRITING -> OpticalStatusTone.WAITING
                ExternalHudTransfer.Phase.FAILED -> OpticalStatusTone.ERROR
                else -> OpticalStatusTone.NEUTRAL
            }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            frame.items.firstOrNull()?.let { item ->
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text("완료 요청 대상", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(item.title, style = MaterialTheme.typography.titleSmall)
                ToolOutlinedButton(onClick = { review = item }, enabled = canAct, modifier = Modifier.fillMaxWidth()) {
                    Text("첫 항목 완료 요청")
                }
            }
        }
    }
}
