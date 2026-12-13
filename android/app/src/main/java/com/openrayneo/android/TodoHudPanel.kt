// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.util.UUID

/** Explicit phone review of the native todo list; no AI, separate data store,
 * official companion dependency, or automatic mutation from an old HUD page. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun TodoHudPanel(model: AppModel, device: String?, editable: Boolean, phoneInputActive: Boolean) {
    val owner = if (device != null) runCatching { model.service().content }.getOrNull() else null
    val revision = owner?.todoReviewRevision
    val display = model.todoHudDisplay
    val cursor = model.state.content.todoCursor?.takeIf { device != null && it.revision == revision }
    val snapshot = cursor?.items
    val page = cursor?.takeIf { it.display == display.copy(pushOnPage = false) }?.index ?: 0
    var message by remember(device, owner, revision) { mutableStateOf("") }
    var review by remember(device, owner, revision, display.mode, display.rows, display.focusRows) { mutableStateOf<TodoHudItem?>(null) }
    var lastSent by remember(device, owner, revision, display.mode, display.rows, display.focusRows) { mutableStateOf<Pair<TodoHudPages.Cursor, TodoHudPages.Page>?>(null) }
    var exportReview by remember(device, owner, revision) { mutableStateOf<TodoHudPages.Manuscript?>(null) }
    var followChanges by remember(device, owner, revision) { mutableStateOf(false) }
    var completionPreview by remember(device, owner, revision, display) {
        mutableStateOf<TodoHudPages.CompletedReview?>(null)
    }
    var refreshGeneration by remember(device, owner, revision) { mutableStateOf(0L) }
    val panelActive = remember(device, owner, revision) { mutableStateOf(true) }
    DisposableEffect(panelActive) { onDispose { panelActive.value = false } }
    var fileSnapshot by remember { mutableStateOf<TodoHudPages.Manuscript?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var exportNotice by remember { mutableStateOf("") }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val exportFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val captured = fileSnapshot
        fileSnapshot = null
        if (uri == null || captured == null) {
            exporting = false
            exportNotice = if (uri == null) "TXT 저장 취소" else "저장할 목록이 없습니다. 다시 읽으세요."
        } else {
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        checkNotNull(context.contentResolver.openOutputStream(uri, "wt")) { "선택한 파일을 열 수 없습니다." }
                            .use { it.write(captured.text.toByteArray(Charsets.UTF_8)) }
                    }
                    exportNotice = "검토한 할 일 목록 TXT 저장 완료"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    exportNotice = "TXT 저장 실패 · 선택한 파일의 내용이 불완전할 수 있습니다."
                } finally { exporting = false }
            }
        }
    }
    val currentRows = model.state.content.todos
    val currentPending = runCatching { TodoHudItem.snapshot(currentRows) }.getOrNull()
    val unknown = currentRows.count { it.optString("syncState") == "outcome_unknown" }
    val fresh = snapshot != null && snapshot == currentPending && device != null && cursor?.display == display.copy(pushOnPage = false)
    val pages = remember(snapshot, display.mode, display.rows, display.focusRows) { runCatching { snapshot?.let { TodoHudPages.build(it, display) }.orEmpty() } }
    val frame = pages.getOrNull()?.getOrNull(page)
    val canAct = editable && !phoneInputActive && !model.reviewedHudBusy && device != null && owner != null && revision != null
    val hudReady = canAct && runCatching { model.service().checkExternalHudReady() }.isSuccess
    val transfer = model.todoHudTransfer
    val autoAllowed by rememberUpdatedState(!phoneInputActive && review == null && exportReview == null && !exporting)

    // A phone write only arms this screen-local opt-in. Never claim a physical HUD
    // receipt, push a stale list, or retry a failed/uncertain mutation or transfer.
    LaunchedEffect(followChanges, lastSent, currentPending, unknown, model.state.content.busy,
        transfer.phase, hudReady, autoAllowed) {
        val previous = lastSent?.first ?: return@LaunchedEffect
        if (!followChanges || model.state.content.busy || transfer.busy) return@LaunchedEffect
        if (transfer.phase != ExternalHudTransfer.Phase.WRITTEN) {
            lastSent = null
            return@LaunchedEffect
        }
        if (unknown == 0 && currentPending == previous.items) return@LaunchedEffect
        lastSent = null
        if (unknown > 0 || currentPending == null || !hudReady || !autoAllowed) {
            message = "자동 표시 중단 · 목록과 화면 상태를 다시 확인하세요."
            return@LaunchedEffect
        }
        val expected = device ?: return@LaunchedEffect
        val content = owner ?: return@LaunchedEffect
        val expectedRevision = revision ?: return@LaunchedEffect
        val token = ++refreshGeneration
        model.attempt {
            val service = model.service()
            check(service.authenticatedNavigationDevice == expected && service.content === content &&
                content.todoReviewRevision == expectedRevision && !content.state.busy)
            service.checkExternalHudReady()
            content.runWithResult({ content.readTodoPage(display, LocalTodoPolicy.PageAction.RESET, voice = false) }) { result ->
                if (!panelActive.value || !followChanges || token != refreshGeneration) return@runWithResult
                if (result.isFailure || !autoAllowed) {
                    message = result.exceptionOrNull()?.message ?: "자동 표시 중단 · 목록을 다시 읽으세요."
                    return@runWithResult
                }
                model.attempt {
                    check(model.service() === service && service.authenticatedNavigationDevice == expected &&
                        service.content === content && content.todoReviewRevision == expectedRevision &&
                        !content.state.busy && !model.reviewedHudBusy && model.todoHudDisplay == display &&
                        content.state.todos.none { it.optString("syncState") == "outcome_unknown" }) {
                        "자동 표시 조건이 변경되었습니다. 목록을 다시 읽으세요."
                    }
                    val next = checkNotNull(content.state.todoCursor)
                    check(next.revision == expectedRevision && next.index == 0 &&
                        next.display == display.copy(pushOnPage = false) &&
                        next.items == TodoHudItem.snapshot(content.state.todos))
                    val frame = TodoHudPages.build(next.items, display).first()
                    service.checkExternalHudReady()
                    model.sendTodoHudPage(0, frame.text, expected, content, expectedRevision, next.items, display)
                    val admitted = model.todoHudTransfer.phase in setOf(ExternalHudTransfer.Phase.WRITING, ExternalHudTransfer.Phase.WRITTEN)
                    lastSent = if (admitted) next to frame else null
                    message = if (admitted) "변경 목록 재조회 · 첫 페이지 전송 요청" else "자동 표시 실패 · 다시 표시하세요."
                }
            }
        }
    }

    fun sendPage(target: Int) {
        val expected = device ?: return
        val reviewed = snapshot ?: return
        val reviewedOwner = owner ?: return
        val reviewedRevision = revision ?: return
        val targetFrame = pages.getOrNull()?.getOrNull(target) ?: return
        if (!hudReady || !fresh) return
        val currentCursor = reviewedOwner.state.todoCursor ?: return
        if (currentCursor.index != target || currentCursor.items != reviewed || currentCursor.display != display.copy(pushOnPage = false)) return
        model.sendTodoHudPage(target, targetFrame.text, expected, reviewedOwner, reviewedRevision, reviewed, display)
        lastSent = if (model.todoHudTransfer.phase in setOf(ExternalHudTransfer.Phase.WRITING, ExternalHudTransfer.Phase.WRITTEN))
            currentCursor to targetFrame else null
    }
    fun movePage(target: Int) {
        if (!canAct || !fresh || target !in pages.getOrNull().orEmpty().indices) return
        if (display.pushOnPage && !hudReady) return
        val expected = cursor ?: return
        model.attempt {
            val service = model.service()
            check(service.authenticatedNavigationDevice == device && service.content === owner)
            service.content.selectTodoPage(expected, display, target)
            review = null
            if (display.pushOnPage) sendPage(target)
        }
    }
    fun changeDisplay(next: TodoHudPages.Display) {
        val expected = cursor ?: return
        model.attempt {
            check(canAct && fresh)
            val service = model.service()
            check(service.authenticatedNavigationDevice == device && service.content === owner)
            if (expected.display != next.copy(pushOnPage = false)) {
                service.content.selectTodoPage(expected, next, 0)
                lastSent = null
                review = null
            }
            model.updateTodoHudDisplay(next)
        }
    }
    fun read() {
        val expected = device ?: return
        model.attempt {
            val service = model.service()
            check(service.authenticatedNavigationDevice == expected && service.content === owner &&
                owner?.todoReviewRevision == revision) { "안경 연결이 변경되었습니다." }
            lastSent = null
            review = null
            message = ""
            val content = service.content
            val resume = completionPreview
            completionPreview = null
            content.runWithResult({
                content.readTodoPage(display, LocalTodoPolicy.PageAction.RESET, voice = false)
            }) { result ->
                if (!panelActive.value) return@runWithResult
                result.onFailure { message = it.message ?: "할 일 조회 실패" }
                if (resume != null && result.getOrNull()?.optBoolean("readBack") == true &&
                    !followChanges && autoAllowed && model.todoHudDisplay == display) {
                    model.attempt {
                        check(model.service() === service && service.authenticatedNavigationDevice == expected &&
                            service.content === content && content.todoReviewRevision == revision)
                        val reread = content.state.todoCursor ?: return@attempt
                        val next = TodoHudPages.nextPreviewAfterCompletion(
                            resume, reread, content.state.todos.any { it.optString("syncState") == "outcome_unknown" }
                        ) ?: return@attempt
                        // Only move the reviewed preview; never use movePage() (which may transmit).
                        content.selectTodoPage(reread, display, next)
                    }
                }
            }
        }
    }
    fun checkedManuscript(includeCompleted: Boolean = false): TodoHudPages.Manuscript {
        val expected = checkNotNull(device)
        val service = model.service()
        check(canAct && fresh && service.authenticatedNavigationDevice == expected &&
            service.content === owner && service.content.todoReviewRevision == revision &&
            !service.content.state.busy && TodoHudItem.snapshot(service.content.state.todos) == snapshot) {
            "할 일 또는 연결 상태가 변경되었습니다. 다시 읽으세요."
        }
        val rows = service.content.state.todos
        return TodoHudPages.manuscript(checkNotNull(snapshot),
            rows.count { it.optString("syncState") == "outcome_unknown" },
            if (includeCompleted) TodoHudItem.completedHistory(rows) else null)
    }
    exportReview?.let { script ->
        val valid = canAct && fresh && !exporting &&
            runCatching { checkedManuscript(script.includesCompleted) == script }.getOrDefault(false)
        OpticalDecisionDialog(onDismissRequest = { exportReview = null },
            title = { Text("할 일 목록 내보내기") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = script.includesCompleted,
                        onClick = { model.attempt { exportReview = checkedManuscript(!script.includesCompleted) } },
                        enabled = canAct && fresh && !exporting,
                        label = { Text("휴대폰 완료 기록 포함") }, modifier = Modifier.heightIn(min = 48.dp))
                    Note(if (script.includesCompleted)
                        "완료 기록은 휴대폰 보관 이력이며 현재 안경 목록과 같다는 의미가 아닙니다. 변경 결과 미확인 항목은 제외합니다."
                    else "기기에서 읽은 미완료 목록만 내보냅니다. 변경 결과 미확인 항목은 제외합니다.")
                    Text(script.text, style = opticalReadingStyle())
                    if (!valid) OpticalStateLine("목록 변경 · 다시 읽으세요.", OpticalStatusTone.ACTION)
                    ToolOutlinedButton(onClick = {
                        model.attempt {
                            check(checkedManuscript(script.includesCompleted) == script && !exporting)
                            fileSnapshot = script
                            exporting = true
                            exportNotice = ""
                            try { exportFile.launch("할 일 목록.txt") }
                            catch (error: Exception) { fileSnapshot = null; exporting = false; throw error }
                            exportReview = null
                        }
                    }, enabled = valid, modifier = Modifier.fillMaxWidth()) { Text("TXT 파일 저장") }
                }
            }, confirmButton = { OpticalDialogConfirm(enabled = valid && !model.state.teleprompter.busy &&
                model.state.teleprompter.active == null, onClick = {
                model.attempt {
                    check(checkedManuscript(script.includesCompleted) == script)
                    val library = model.service().teleprompter
                    check(!library.state.busy && library.state.active == null) { "프롬프터 재생 또는 전송을 먼저 종료하세요." }
                    library.save(script.title, script.text)
                    exportReview = null
                    exportNotice = "새 원고가 휴대폰 원고함에 저장되었습니다. 안경 재생은 원고함에서 직접 시작하세요."
                }
            }) { Text("원고함에 저장") } },
            dismissButton = { OpticalDialogDismiss(onClick = { exportReview = null }) { Text("취소") } })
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
                        check(!content.state.busy && content.state.todoCursor == cursor && TodoHudItem.snapshot(content.state.todos) == snapshot) {
                            "할 일 목록이 변경되었습니다. 다시 읽으세요."
                        }
                        if (!followChanges) lastSent = null
                        completionPreview = null
                        message = ""
                        val args = JSONObject().put("event_id", item.id).put("completed", true)
                            .put("request_id", UUID.randomUUID().toString())
                        content.runWithResult({ content.todo("update", args, reviewed = item) }) { result ->
                            if (!panelActive.value) return@runWithResult
                            if (result.getOrNull()?.optBoolean("readBack") != true) lastSent = null
                            if (!followChanges && model.todoHudDisplay == display) {
                                completionPreview = result.getOrNull()?.let {
                                    TodoHudPages.verifiedCompletion(cursor, item.id,
                                        it.optLong("eventID", Long.MIN_VALUE), it.optBoolean("readBack"))
                                }
                            }
                            message = result.fold({
                                if (it.optBoolean("readBack")) "완료 변경이 기기 재조회로 확인되었습니다." +
                                    (if (followChanges && lastSent != null) " 변경 목록 자동 표시 대기." else " 목록을 다시 읽으세요.")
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
        if (device != null) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("목록 변경 시 자동 표시", modifier = Modifier.weight(1f))
                Switch(checked = followChanges, onCheckedChange = {
                    refreshGeneration++
                    completionPreview = null
                    if (!it) lastSent = null
                    followChanges = it
                }, enabled = followChanges || canAct)
            }
            if (followChanges) Note("이 화면에서 직접 표시한 목록만 갱신 · 화면을 닫으면 해제됩니다.")
        }
        if (exportNotice.isNotBlank()) Text(exportNotice, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (fresh) ToolOutlinedButton(onClick = { model.attempt { exportReview = checkedManuscript() } },
            enabled = canAct && !exporting, modifier = Modifier.fillMaxWidth()) { Text("할 일 목록 내보내기") }
        if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (unknown > 0) OpticalStateLine("변경 결과 미확인 ${unknown}개 · 아래 목록에서 확인하세요.", OpticalStatusTone.WAITING)
        pages.exceptionOrNull()?.let { OpticalStateLine(it.message ?: "HUD 페이지 구성 실패", OpticalStatusTone.ERROR) }
        if (fresh && frame != null) {
            val pageCount = pages.getOrThrow().size
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TodoHudPages.Mode.entries.forEach { mode ->
                    FilterChip(selected = display.mode == mode,
                        onClick = { changeDisplay(display.copy(mode = mode)) },
                        enabled = canAct, label = { Text(mode.label) },
                        modifier = Modifier.heightIn(min = 48.dp))
                }
            }
            if (display.mode != TodoHudPages.Mode.FULL) {
                val focus = display.mode == TodoHudPages.Mode.FOCUS
                val count = if (focus) display.focusRows else display.rows
                fun resize(next: Int) = changeDisplay(
                    if (focus) display.copy(focusRows = next) else display.copy(rows = next))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    ToolOutlinedButton(onClick = { resize(count - 1) },
                        modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "표시 항목 수 줄이기" },
                        enabled = canAct && count > (if (focus) 1 else 2)) { Text("−") }
                    Text("페이지당 최대 ${count}개", modifier = Modifier.weight(1f))
                    ToolOutlinedButton(onClick = { resize(count + 1) },
                        modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "표시 항목 수 늘리기" },
                        enabled = canAct && count < (if (focus) 3 else 10)) { Text("+") }
                }
            }
            if (display.mode == TodoHudPages.Mode.FULL) Note("전체 미완료 항목 · 안경 전송 길이에 맞춰 자동 분할합니다.")
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("페이지 이동 시 바로 전송", modifier = Modifier.weight(1f))
                Switch(checked = display.pushOnPage,
                    onCheckedChange = { changeDisplay(display.copy(pushOnPage = it)) }, enabled = canAct)
            }
            val currentTransfer = lastSent == (cursor to frame) && transfer.page == page &&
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
                    ToolOutlinedButton(onClick = { movePage(page - 1) }, enabled = canAct && page > 0 && (!display.pushOnPage || hudReady),
                        modifier = modifier.heightIn(min = 48.dp)) { Text(if (display.pushOnPage) "이전 표시" else "이전 페이지") }
                },
                second = { modifier ->
                    ToolOutlinedButton(onClick = { movePage(page + 1) }, enabled = canAct && page < pageCount - 1 && (!display.pushOnPage || hudReady),
                        modifier = modifier.heightIn(min = 48.dp)) { Text(if (display.pushOnPage) "다음 표시" else "다음 페이지") }
                },
            )
            ToolButton(onClick = { sendPage(page) }, enabled = hudReady, modifier = Modifier.fillMaxWidth()) { Text("이 페이지 안경에 표시") }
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
