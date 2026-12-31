// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/** Separate ephemeral drafts; neither is persisted into saved instance state. */
internal data class ContentEditDraft(
    val title: String = "", val start: String = "", val end: String = "",
    val id: Long? = null, val device: String? = null,
    val originalTitle: String = "", val originalStart: String = "", val originalEnd: String = "",
    val requestId: String? = null, val submittedDevice: String? = null,
    val submittedStart: Long? = null, val submittedEnd: Long? = null,
) {
    val dirty: Boolean get() = title != originalTitle || start != originalStart || end != originalEnd
    val unresolved: Boolean get() = requestId != null
}
internal class ContentEditorDrafts {
    var todo by mutableStateOf(ContentEditDraft())
    var schedule by mutableStateOf(ContentEditDraft())
}
private data class ContentDeleteReview(val page: Int, val id: Long, val title: String, val row: String, val device: String)

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
internal fun CompanionContentScreen(model: AppModel, drafts: ContentEditorDrafts, initialPage: Int = 0, locationPermission: () -> Unit, phoneInputActive: Boolean = false) {
    val state = model.state.content
    val connected = model.state.available && model.state.glasses.link.phase == LinkPhase.FULL && !model.state.glasses.disconnecting
    val editable = connected && !state.busy
    var page by rememberSaveable { mutableIntStateOf(initialPage) }
    var todoEditor by rememberSaveable { mutableStateOf(drafts.todo.dirty || drafts.todo.unresolved || drafts.todo.id != null) }
    var scheduleEditor by rememberSaveable { mutableStateOf(drafts.schedule.dirty || drafts.schedule.unresolved || drafts.schedule.id != null) }
    var showCompleted by rememberSaveable { mutableStateOf(false) }
    val draft = if (page == 2) drafts.schedule else drafts.todo
    val title = draft.title
    val start = draft.start
    val end = draft.end
    val editId = draft.id
    val device = if (connected) runCatching { model.service().authenticatedNavigationDevice }.getOrNull() else null
    val editReady = editable && device != null && (editId == null || draft.device == device) &&
        (draft.submittedDevice == null || draft.submittedDevice == device)
    val inputsEnabled = !state.busy && !draft.unresolved
    fun setDraft(value: ContentEditDraft, targetPage: Int = page) {
        if (targetPage == 2) drafts.schedule = value else drafts.todo = value
    }
    fun currentDraft(targetPage: Int) = if (targetPage == 2) drafts.schedule else drafts.todo
    fun showEditor(visible: Boolean) {
        if (page == 2) scheduleEditor = visible else if (page == 1) todoEditor = visible
    }
    var replaceDraft by remember { mutableStateOf<ContentEditDraft?>(null) }
    var deleteReview by remember { mutableStateOf<ContentDeleteReview?>(null) }
    LaunchedEffect(device) { deleteReview = null; replaceDraft = null }
    val formatter = remember { DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(ResolverStyle.STRICT) }
    val scheduleStart = remember(start) { runCatching { LocalDateTime.parse(start, formatter) }.getOrNull() }
    val scheduleEnd = remember(end) { runCatching { LocalDateTime.parse(end, formatter) }.getOrNull() }
    val validSchedule = if (draft.unresolved) {
        draft.submittedStart != null && draft.submittedEnd != null && draft.submittedEnd > draft.submittedStart
    } else scheduleStart != null && scheduleEnd != null && scheduleEnd.isAfter(scheduleStart)
    // A title requester belongs to the selected workspace, not a disposed sibling tab.
    val editor = remember(page) { BringIntoViewRequester() }
    val todoHudTarget = remember { BringIntoViewRequester() }
    val calendarTarget = remember { BringIntoViewRequester() }
    val scrollScope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val startField = remember { BringIntoViewRequester() }
    val endField = remember { BringIntoViewRequester() }
    val startFocus = remember { FocusRequester() }
    val endFocus = remember { FocusRequester() }
    var focusedField by remember { mutableIntStateOf(0) }
    fun finishEditingInput() {
        focusManager.clearFocus()
        keyboard?.hide()
        focusedField = 0
    }
    val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    var editRequest by remember { mutableIntStateOf(0) }
    fun chooseDraft(next: ContentEditDraft) {
        if (draft.dirty || draft.unresolved) replaceDraft = next
        else { setDraft(next); showEditor(true); editRequest++ }
    }
    fun reviewDelete(row: JSONObject) {
        if (editable && device != null) deleteReview = ContentDeleteReview(page, row.getLong("eventID"), row.optString("title"), row.toString(), device)
    }
    replaceDraft?.let { next ->
        OpticalDecisionDialog(onDismissRequest = { replaceDraft = null },
            title = { Text("저장하지 않은 편집 내용") },
            text = { Text(if (draft.unresolved) "이전 요청의 결과가 아직 확인되지 않았습니다. 먼저 기기 목록을 읽어 중복 여부를 확인하세요. 현재 입력을 닫아도 이미 전송한 요청은 취소되지 않습니다."
                else "현재 입력을 버리고 다른 항목을 편집할까요? 저장된 안경 콘텐츠는 삭제하지 않습니다.") },
            confirmButton = { OpticalDialogConfirm(enabled = !state.busy, destructive = true, onClick = { setDraft(next); replaceDraft = null; showEditor(true); editRequest++ }) { Text("편집 종료") } },
            dismissButton = { OpticalDialogDismiss(onClick = { replaceDraft = null }) { Text("계속 편집") } })
    }
    deleteReview?.let { review ->
        val current = (if (review.page == 1) state.todos else state.schedules).firstOrNull { it.optLong("eventID") == review.id }
        val valid = editable && page == review.page && device == review.device && current?.toString() == review.row
        OpticalDecisionDialog(onDismissRequest = { deleteReview = null },
            title = { Text(if (review.page == 1) "할 일을 삭제할까요?" else "일정을 삭제할까요?") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(review.title, style = opticalReadingStyle())
                Note("현재 연결된 안경에 삭제 요청을 보냅니다. 재조회 결과를 확인하세요.")
                if (!valid) OpticalStateLine("기기 또는 항목 상태가 변경되었습니다. 취소 후 목록에서 다시 선택하세요.", OpticalStatusTone.ACTION)
            } },
            confirmButton = { OpticalDialogConfirm(enabled = valid, destructive = true, onClick = {
                deleteReview = null
                model.attempt {
                    check(model.service().authenticatedNavigationDevice == review.device) { "안경 연결이 변경되었습니다" }
                    val content = model.service().content
                    content.run {
                        val actual = if (review.page == 1) content.events(1) else content.events(0)
                        check(actual.any { it.optLong("eventID") == review.id && it.toString() == review.row } ||
                            review.page == 1 && content.state.todos.any { it.optLong("eventID") == review.id && it.toString() == review.row }) {
                            "기기 목록이 변경되었습니다. 다시 확인하세요"
                        }
                        check(model.service().authenticatedNavigationDevice == review.device) { "안경 연결이 변경되었습니다" }
                        val args = JSONObject().put("event_id", review.id)
                        if (review.page == 1) content.todo("delete", args) else content.schedule("delete", args)
                    }
                }
            }) { Text("삭제 요청") } },
            dismissButton = { OpticalDialogDismiss(onClick = { deleteReview = null }) { Text("취소") } })
    }
    // Retrying a submission uses the same mutation ID and same payload.
    // Only a verified readback clears the unresolved state automatically.
    fun submitDraft() {
        val targetPage = page
        val targetDevice = device ?: return
        if (!editReady) return
        // Freeze the actual epoch values once; a timezone change cannot alter a retry.
        val zone = ZoneId.systemDefault()
        val submitted = draft.copy(title = title.trim(),
            requestId = draft.requestId ?: java.util.UUID.randomUUID().toString(),
            submittedDevice = targetDevice,
            submittedStart = if (targetPage == 2) draft.submittedStart ?: LocalDateTime.parse(start, formatter).atZone(zone).toEpochSecond() else null,
            submittedEnd = if (targetPage == 2) draft.submittedEnd ?: LocalDateTime.parse(end, formatter).atZone(zone).toEpochSecond() else null)
        val args = JSONObject().put("title", submitted.title).put("request_id", submitted.requestId)
        submitted.id?.let { args.put("event_id", it) }
        if (targetPage == 2) {
            val from = checkNotNull(submitted.submittedStart)
            val to = checkNotNull(submitted.submittedEnd)
            require(to > from) { "실제 종료 시간은 시작 시간보다 뒤여야 합니다." }
            args.put("start_time", from).put("end_time", to)
        }
        val service = model.service()
        check(service.authenticatedNavigationDevice == targetDevice) { "안경 연결이 변경되었습니다" }
        val content = service.content
        setDraft(submitted, targetPage)
        content.runWithResult({
            val action = if (submitted.id == null) "add" else "update"
            if (targetPage == 1) content.todo(action, args) else content.schedule(action, args)
        }) { result ->
            if (currentDraft(targetPage) != submitted) return@runWithResult
            result.onSuccess { response ->
                val sameDevice = runCatching { model.service() === service && service.authenticatedNavigationDevice == targetDevice }.getOrDefault(false)
                val verifiedId = if (sameDevice) ContentDraftReadback.verifiedId(
                    response, submitted.id, submitted.title, submitted.submittedStart, submitted.submittedEnd
                ) else null
                if (verifiedId != null) {
                    setDraft(submitted.copy(id = verifiedId, device = targetDevice,
                        originalTitle = submitted.title, originalStart = submitted.start, originalEnd = submitted.end,
                        requestId = null, submittedDevice = null, submittedStart = null, submittedEnd = null), targetPage)
                    if (response.optBoolean("duplicate")) model.notice = "기존 요청의 항목을 기기 재조회로 확인했습니다. 새로 전송하지 않았습니다."
                }
            }
        }
    }
    LaunchedEffect(page, editRequest) {
        if (editRequest > 0 && page in 1..2 && (if (page == 2) scheduleEditor else todoEditor)) {
            withFrameNanos {}
            editor.bringIntoView()
        }
    }
    // When IME insets change, scroll the actual focused field into the visible
    // area, not the enclosing editor heading or an obsolete pre-IME viewport.
    LaunchedEffect(page, focusedField, imeBottom) {
        if (imeBottom > 0 && page in 1..2 && focusedField != 0) {
            withFrameNanos {}
            when (focusedField) {
                1 -> editor.bringIntoView()
                2 -> if (page == 2) startField.bringIntoView()
                3 -> if (page == 2) endField.bringIntoView()
            }
        }
    }
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Device readback is shared context, not the primary task on every page.
        // Preserve the warning and the actual refresh operation.
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp)) {
            Box(Modifier.heightIn(min = OpticalMetrics.touchTarget), contentAlignment = Alignment.CenterStart) {
                OpticalStateLine(deviceConnectionStatus(model.state).label, when {
                    !connected -> OpticalStatusTone.ACTION
                    state.busy -> OpticalStatusTone.WAITING
                    else -> OpticalStatusTone.READY
                })
            }
            TextButton(onClick = { model.attempt { model.service().content.refresh() } }, enabled = editable,
                modifier = Modifier.heightIn(min = OpticalMetrics.touchTarget)) {
                Text(if (state.busy) "기기 응답 대기 중…" else "안경 콘텐츠 다시 읽기")
            }
        }
        if (!connected) Note("안경 연결 후 현재 콘텐츠를 확인하세요. 아래 데이터는 현재 기기 값으로 확인되지 않았습니다.")
        else if (state.notice.isNotBlank()) Note(state.notice)
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf("레이아웃", "할 일", "일정", "날씨").forEachIndexed { i, name ->
                val pending = (i == 1 && drafts.todo.unresolved) || (i == 2 && drafts.schedule.unresolved)
                val dirty = (i == 1 && drafts.todo.dirty) || (i == 2 && drafts.schedule.dirty)
                FilterChip(page == i, {
                    if (page != i) { focusManager.clearFocus(); focusedField = 0 }
                    page = i; replaceDraft = null; deleteReview = null
                }, label = { Text(name + if (pending) " · 확인 대기" else if (dirty) " · 편집 중" else "") },
                    modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape)
            }
        }
        when (page) {
            0 -> {
                HudHomeEditor(model)
                DashboardLayoutEditor(model)
                DashboardWorkStatusPanel(model)
            }
            1 -> {
                // Keep the editing surface independent from the list. Unknown outcomes
                // retain the list because readback is part of recovery.
                if (!todoEditor || draft.unresolved) {
                    Text("할 일 목록 · ${state.todos.size}개", style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() })
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ToolButton(onClick = { chooseDraft(ContentEditDraft()) }, enabled = !state.busy) { Text("새 할 일 작성") }
                        if (AppUpdate.supported) TextButton(onClick = { scrollScope.launch { todoHudTarget.bringIntoView() } },
                            modifier = Modifier.heightIn(min = OpticalMetrics.touchTarget)) { Text("안경 표시") }
                    }
                    if (!draft.unresolved && (draft.dirty || editId != null)) TextButton(onClick = { showEditor(true); editRequest++ },
                        modifier = Modifier.heightIn(min = OpticalMetrics.touchTarget)) {
                        Text("편집 중인 할 일로 이동")
                    }
                    if (state.todos.isEmpty()) Note("할 일 없음")
                    val completedCount = state.todos.count { it.optInt("status") == 1 && it.optString("syncState") != "outcome_unknown" }
                    if (completedCount > 0) FilterChip(showCompleted, { showCompleted = !showCompleted }, label = { Text("완료 항목 ${completedCount}개 포함") })
                    val visibleTodos = state.todos.filter { showCompleted || it.optInt("status") != 1 || it.optString("syncState") == "outcome_unknown" }
                    if (visibleTodos.isEmpty() && state.todos.isNotEmpty()) Note("미완료 할 일이 없습니다.")
                    visibleTodos.forEach { row ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            val unknown = row.optString("syncState") == "outcome_unknown"
                            val completed = row.optInt("status") == 1
                            Text(row.optString("title"), style = MaterialTheme.typography.titleMedium)
                            OpticalStateLine(if (unknown) "변경 결과 확인 대기" else if (completed) "완료됨" else "미완료",
                                if (unknown) OpticalStatusTone.WAITING else OpticalStatusTone.NEUTRAL)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(onClick = {
                                    val name = row.getString("title")
                                    chooseDraft(ContentEditDraft(title = name, id = row.getLong("eventID"), device = device, originalTitle = name))
                                }, enabled = editable && device != null, modifier = Modifier.heightIn(min = 48.dp)) { Text("편집") }
                                TextButton(onClick = { model.attempt { model.service().content.run {
                                    model.service().content.todo("update", JSONObject().put("event_id", row.getLong("eventID")).put("completed", row.optInt("status") != 1))
                                } } }, enabled = editable, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (row.optInt("status") == 1) "완료 취소" else "완료") }
                                TextButton(onClick = { reviewDelete(row) }, enabled = editable && device != null, modifier = Modifier.heightIn(min = 48.dp)) { Text("삭제") }
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                    if (AppUpdate.supported) Column(Modifier.fillMaxWidth()) {
                        Spacer(Modifier.height(1.dp).bringIntoViewRequester(todoHudTarget))
                        TodoHudPanel(model, device, editable, phoneInputActive)
                    }
                }
                if (todoEditor || draft.unresolved) OpticalPanel {
                        SectionLabel(if (editId == null) "새 할 일" else "할 일 편집")
                        if (editId != null && draft.device != device) Note("이 편집은 다른 연결의 항목입니다. 원래 안경을 연결하거나 새 항목을 작성하세요.")
                        if (draft.unresolved) Note("이전 요청 결과 미확인. 같은 요청 확인을 재시도하면 기기 목록에서 기존 항목을 확인합니다. 새 항목을 만들기 전 중복 여부를 확인하세요.")
                        OutlinedTextField(title, { setDraft(drafts.todo.copy(title = it), 1) },
                            Modifier.fillMaxWidth().bringIntoViewRequester(editor).onFocusChanged {
                                if (it.isFocused) focusedField = 1 else if (focusedField == 1) focusedField = 0
                            }, label = { Text("할 일 제목") }, enabled = inputsEnabled, singleLine = true,
                            shape = OpticalControlShape,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { finishEditingInput() }))
                        if (!draft.unresolved) Note("저장 후 기기 확인 필요")
                ToolButton(onClick = { model.attempt { submitDraft() } }, enabled = editReady && title.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                    Text(if (draft.unresolved) "같은 요청 확인 재시도" else if (editId == null) "안경에 추가" else "할 일 저장")
                }
                TextButton(onClick = { focusManager.clearFocus(); focusedField = 0; showEditor(false) }, enabled = !state.busy && !draft.unresolved) { Text("편집 접기 · 입력 유지") }
                if (editId != null || draft.dirty || draft.unresolved) TextButton(onClick = { chooseDraft(ContentEditDraft()) }, enabled = !state.busy) { Text("새 할 일로 전환") }
                }
            }
            2 -> {
                // Keep the editing surface independent from the list. Unknown outcomes
                // retain the list because readback is part of recovery.
                if (!scheduleEditor || draft.unresolved) {
                    Text("안경 일정 · ${state.schedules.size}개", style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() })
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ToolButton(onClick = { chooseDraft(ContentEditDraft()) }, enabled = !state.busy) { Text("새 일정 작성") }
                        TextButton(onClick = { scrollScope.launch { calendarTarget.bringIntoView() } },
                            modifier = Modifier.heightIn(min = OpticalMetrics.touchTarget)) { Text("동기화 설정") }
                    }
                    if (!draft.unresolved && (draft.dirty || editId != null)) TextButton(onClick = { showEditor(true); editRequest++ },
                        modifier = Modifier.heightIn(min = OpticalMetrics.touchTarget)) {
                        Text("편집 중인 일정으로 이동")
                    }
                    if (state.schedules.isEmpty()) Note("일정 없음")
                    state.schedules.sortedBy { it.getLong("startTime") }.forEach { row ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(row.optString("title"), style = MaterialTheme.typography.titleMedium)
                            Note(java.time.Instant.ofEpochSecond(row.getLong("startTime")).atZone(ZoneId.systemDefault()).format(formatter) + " — " +
                                java.time.Instant.ofEpochSecond(row.getLong("endTime")).atZone(ZoneId.systemDefault()).format(formatter))
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(onClick = {
                                    val name = row.getString("title")
                                    val from = java.time.Instant.ofEpochSecond(row.getLong("startTime")).atZone(ZoneId.systemDefault()).format(formatter)
                                    val to = java.time.Instant.ofEpochSecond(row.getLong("endTime")).atZone(ZoneId.systemDefault()).format(formatter)
                                    chooseDraft(ContentEditDraft(name, from, to, row.getLong("eventID"), device, name, from, to))
                                }, enabled = editable && device != null && row.getLong("eventID") !in state.phoneCalendarManaged, modifier = Modifier.heightIn(min = 48.dp)) { Text("편집") }
                                TextButton(onClick = { reviewDelete(row) }, enabled = editable && device != null && row.getLong("eventID") !in state.phoneCalendarManaged, modifier = Modifier.heightIn(min = 48.dp)) { Text("삭제") }
                                if (row.getLong("eventID") in state.phoneCalendarManaged) Note("휴대폰 캘린더에서 수정")
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
                if (scheduleEditor || draft.unresolved) OpticalPanel {
                        SectionLabel(if (editId == null) "새 일정" else "일정 편집")
                        if (editId != null && draft.device != device) Note("이 편집은 다른 연결의 항목입니다. 원래 안경을 연결하거나 새 항목을 작성하세요.")
                        if (draft.unresolved) Note("이전 요청 결과 미확인. 같은 요청 확인을 재시도하면 기기 목록에서 기존 항목을 확인합니다. 새 항목을 만들기 전 중복 여부를 확인하세요.")
                        OutlinedTextField(title, { setDraft(drafts.schedule.copy(title = it), 2) },
                            Modifier.fillMaxWidth().bringIntoViewRequester(editor).onFocusChanged {
                                if (it.isFocused) focusedField = 1 else if (focusedField == 1) focusedField = 0
                            }, label = { Text("일정 제목") }, enabled = inputsEnabled, singleLine = true,
                            shape = OpticalControlShape,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                            keyboardActions = KeyboardActions(onNext = { startFocus.requestFocus() }))
                // Keep the return-to-list action near the title, before date fields.
                ToolOutlinedButton(onClick = { finishEditingInput(); showEditor(false) },
                    enabled = !state.busy && !draft.unresolved, modifier = Modifier.fillMaxWidth()) {
                    Text("편집 접기 · 입력 유지")
                }
                // Keep the format visible without crowding the floating labels.
                Note("날짜·시간 형식: yyyy-MM-dd HH:mm")
                val hasTimeInput = start.isNotBlank() || end.isNotBlank()
                val startError = if (!draft.unresolved && hasTimeInput && scheduleStart == null)
                    if (start.isBlank()) "시작 시간을 입력하세요." else "날짜와 시간 형식을 확인하세요."
                    else null
                val endError = if (draft.unresolved || !hasTimeInput) null else when {
                    end.isBlank() -> "종료 시간을 입력하세요."
                    scheduleEnd == null -> "날짜와 시간 형식을 확인하세요."
                    scheduleStart != null && !validSchedule -> "종료 시간은 시작 시간보다 뒤여야 합니다."
                    else -> null
                }
                OutlinedTextField(start, { setDraft(drafts.schedule.copy(start = it), 2) },
                    Modifier.fillMaxWidth().focusRequester(startFocus).bringIntoViewRequester(startField).onFocusChanged {
                        if (it.isFocused) focusedField = 2 else if (focusedField == 2) focusedField = 0
                    }, label = { Text("시작") }, singleLine = true, enabled = inputsEnabled,
                    shape = OpticalControlShape, isError = startError != null,
                    supportingText = if (startError != null) ({ Text(startError) }) else null,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { endFocus.requestFocus() }))
                OutlinedTextField(end, { setDraft(drafts.schedule.copy(end = it), 2) },
                    Modifier.fillMaxWidth().focusRequester(endFocus).bringIntoViewRequester(endField).onFocusChanged {
                        if (it.isFocused) focusedField = 3 else if (focusedField == 3) focusedField = 0
                    }, label = { Text("종료") }, singleLine = true, enabled = inputsEnabled,
                    shape = OpticalControlShape, isError = endError != null,
                    supportingText = if (endError != null) ({ Text(endError) }) else null,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { finishEditingInput() }))
                if (!draft.unresolved) Note("저장 후 기기 확인 필요")
                ToolButton(onClick = { model.attempt { submitDraft() } }, enabled = editReady && title.isNotBlank() && validSchedule, modifier = Modifier.fillMaxWidth()) {
                    Text(if (draft.unresolved) "같은 요청 확인 재시도" else if (editId == null) "안경에 추가" else "일정 저장")
                }
                if (editId != null || draft.dirty || draft.unresolved) TextButton(onClick = { chooseDraft(ContentEditDraft()) }, enabled = !state.busy) { Text("새 일정으로 전환") }
                }
                Column(Modifier.fillMaxWidth()) {
                    Spacer(Modifier.height(1.dp).bringIntoViewRequester(calendarTarget))
                    PhoneCalendarPanel(model, device, editable)
                }
            }
            3 -> {
                SectionLabel("현재 위치 날씨")
                OpticalPanel {
                    Note(state.weatherStatus)
                    if (!connected) Note("안경 연결 후 동기화할 수 있습니다.")
                    else if (state.busy) Note("동기화 중")
                    val home = state.homeWeather
                    if (home == null) Note("홈 날씨 데이터 없음")
                    else {
                        SectionLabel("홈 날씨 · 최근 보존 데이터")
                        WeatherReading(home.location, home.temp, home.description, home.fetchedAt)
                    }
                    Note("안경 표시 미확인")
                    ToolButton(onClick = { model.attempt { val service = model.service()
                        service.enableLocationWhileVisible()
                        service.content.syncWeather()
                    } }, enabled = editable, modifier = Modifier.fillMaxWidth()) { Text(if (state.busy) "기기 작업 진행 중…" else "현재 위치 날씨 동기화") }
                    TextButton(onClick = locationPermission, modifier = Modifier.heightIn(min = 48.dp)) { Text("위치 접근 허용") }
                }
                SectionLabel("상세 날씨 카드")
                val detail = state.weather
                if (detail == null) Note("저장된 상세 날씨 없음")
                else OpticalPanel {
                    WeatherReading(detail.location, detail.temp, detail.description, detail.fetchedAt, detail.tempRange)
                    if (detail.hourly.isNotEmpty()) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        SectionLabel("시간별 기온")
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            detail.hourly.forEach { hour ->
                                Column(Modifier.widthIn(min = 56.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(hour.label, style = MaterialTheme.typography.labelMedium)
                                    Text("${hour.temp}°", style = MaterialTheme.typography.titleMedium)
                                }
                            }
                        }
                    }
                }
                SectionLabel("동기화 설정")
                OpticalCheckRow(state.automaticWeather, enabled = editable,
                    onCheckedChange = { model.attempt { model.service().content.setAutomaticWeather(it) } }) {
                    Text("연결 시 및 30분마다 자동 갱신")
                }
                Note("현재 위치 기준 · Open-Meteo · 위치 권한 필요")
            }
        }
    }
}

/** Display only the cached reading and its own observation time, not a live HUD claim. */
@Composable
private fun WeatherReading(location: String, temp: Int, description: String, fetchedAt: Long, range: String = "") {
    Text(location, style = MaterialTheme.typography.titleMedium)
    Text("$temp°", style = MaterialTheme.typography.headlineLarge)
    Text(description, style = MaterialTheme.typography.bodyLarge)
    if (range.isNotBlank()) Note(range)
    Note("조회 시각: " + java.time.Instant.ofEpochMilli(fetchedAt).atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("MM/dd HH:mm")))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DashboardLayoutEditor(model: AppModel) {
    val state = model.state.content
    val config = state.dashboard
    if (config == null) { Note("안경 콘텐츠를 읽은 뒤 홈 스타일과 위젯 순서를 설정할 수 있습니다."); return }
    val exactFirmware = model.state.deviceSettings.initialization.firmwareVersion == "1.0.7.15"
    val reviewed = if (exactFirmware) StockDashboardLayout.read(config) else null
    val reportedMode = config.optInt("simple_mode", -1)
    val reportedWidgets = config.optJSONArray("widgets").ints()
    var mode by remember(config.toString()) { mutableIntStateOf(reportedMode) }
    var widgets by remember(config.toString()) { mutableStateOf(reportedWidgets) }
    var style by remember(config.toString(), exactFirmware) { mutableStateOf(reviewed?.style) }
    val names = mapOf(1 to "날씨", 2 to "할 일", 3 to "일정", 4 to "주식", 5 to "메일", 6 to "세계 시계") +
        if (exactFirmware) mapOf(7 to "WorkPal", 8 to "건강", 9 to "뉴스") else emptyMap()
    val styles = if (exactFirmware) listOf("모드 0", "모드 1", "모드 2") else listOf("표준", "간결", "대각 분할")
    val service = if (model.state.available) runCatching { model.service() }.getOrNull() else null
    val target = service?.content?.receiptTarget()
    val enabled = !state.busy && model.state.available && model.state.glasses.link.phase == LinkPhase.FULL &&
        !model.state.glasses.disconnecting && (!exactFirmware || (reviewed != null && target != null))
    val changed = mode != reportedMode || widgets != reportedWidgets || style != reviewed?.style
    fun widgetName(id: Int) = names[id] ?: "기기 위젯$id"
    OpticalHeroPanel {
        Text("홈 레이아웃 편집", style = MaterialTheme.typography.titleMedium)
        OpticalStateLine(if (changed) "편집값 · 최근 읽은 설정과 다름" else "최근 읽은 설정과 동일 · 실제 표시 미확인",
            if (changed) OpticalStatusTone.ACTION else OpticalStatusTone.NEUTRAL)
        Note("최근 읽은 모드: " + (styles.getOrNull(reportedMode) ?: "미확인"))
        if (exactFirmware) {
            Note("최근 읽은 화면 스타일: " + (reviewed?.style?.let { "스타일 $it" } ?: "미확인"))
            if (reviewed == null) OpticalStateLine("홈 설정 전체를 다시 읽어야 편집할 수 있습니다.", OpticalStatusTone.ACTION)
        }
        if (changed) {
            Note("최근 읽은 순서: " + if (config.optJSONArray("widgets") == null) "미확인" else reportedWidgets.joinToString(" → ") { widgetName(it) }.ifBlank { "없음" })
            ToolOutlinedButton(onClick = { mode = reportedMode; widgets = reportedWidgets; style = reviewed?.style },
                enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("최근 읽은 설정으로 되돌리기") }
        }
    }
    SectionLabel(if (exactFirmware) "홈 모드" else "홈 스타일")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        styles.forEachIndexed { index, title -> FilterChip(mode == index, { mode = index }, label = { Text(title) },
            enabled = !exactFirmware || reviewed != null,
            modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape) }
    }
    if (exactFirmware && reviewed != null) {
        SectionLabel("화면 스타일")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            (1..4).forEach { id ->
                FilterChip(style == id, { style = id }, label = { Text("스타일 $id") },
                    modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape)
            }
        }
        Note("순정 스타일 번호입니다. 각 번호의 실제 안경 모양은 아직 확인되지 않았습니다.")
    }
    SectionLabel("위젯 순서 · ${widgets.size}개")
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        widgets.forEachIndexed { index, id ->
            val name = widgetName(id)
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text((index + 1).toString().padStart(2, '0'),
                        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.primary)
                    Text(name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { widgets = widgets.toMutableList().apply { add(index - 1, removeAt(index)) } },
                        enabled = index > 0, shape = OpticalControlShape,
                        modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "$name ${index + 1}번 위로" }) { Text("위로") }
                    TextButton(onClick = { widgets = widgets.toMutableList().apply { add(index + 1, removeAt(index)) } },
                        enabled = index < widgets.lastIndex, shape = OpticalControlShape,
                        modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "$name ${index + 1}번 아래로" }) { Text("아래로") }
                    TextButton(onClick = { widgets = widgets.filter { it != id } }, enabled = widgets.size > 1,
                        shape = OpticalControlShape, modifier = Modifier.heightIn(min = 48.dp)
                            .semantics { contentDescription = "$name ${index + 1}번 제거" }) { Text("제거") }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
    val availableWidgets = listOf(1,2,3,6).filter { it !in widgets }
    if (availableWidgets.isNotEmpty()) {
        SectionLabel("위젯 추가")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            availableWidgets.forEach { id ->
                TextButton(onClick = { widgets = widgets + id }, enabled = widgets.size < 5,
                    shape = OpticalControlShape, modifier = Modifier.heightIn(min = 48.dp)) { Text("추가: ${names[id]}") }
            }
        }
    }
    UiDetails("위젯 데이터 상세", "날씨는 휴대폰 현재 위치로 채웁니다. 세계 시계는 휴대폰의 현재 시간대를 사용합니다. 기존 주식·메일 위젯은 유지되며 데이터 소스는 원래 설정을 따릅니다.")
    ToolButton(onClick = { model.attempt {
        val owner = model.service()
        val content = owner.content
        val addedWeather = 1 in widgets && 1 !in config.optJSONArray("widgets").ints()
        val selectedMode = mode
        val selectedWidgets = widgets.toList()
        val selectedStyle = style
        if (exactFirmware) {
            check(owner === service && owner.deviceSettings.state.initialization.firmwareVersion == "1.0.7.15" &&
                content.receiptTarget() == target && target != null) { "안경 연결 또는 펌웨어가 변경되었습니다." }
        }
        content.runWithResult({
            content.layout(selectedMode, selectedWidgets, if (exactFirmware) checkNotNull(selectedStyle) else null,
                reviewed, if (exactFirmware) target else null)
        }) { result ->
            if (addedWeather && result.getOrNull()?.optBoolean("readBack") == true) content.syncWeather(home = false)
        }
    } }, enabled = enabled && mode in 0..2 && widgets.size in 1..5 &&
        (!exactFirmware || (style != null && widgets.all { it in 1..9 })), modifier = Modifier.fillMaxWidth()) { Text("홈 레이아웃 적용") }
}


/** The stock recommendation slot replaces a full snapshot, not one independent widget. */
@Composable
private fun DashboardWorkStatusPanel(model: AppModel) {
    val s = model.state
    val supported = s.deviceSettings.initialization.firmwareVersion == "1.0.7.15"
    val rows = DashboardWorkSnapshot.rows(s.agentReviews, s.agentReceipts)
    val service = if (s.available) runCatching { model.service() }.getOrNull() else null
    val target = if (s.glasses.link.phase == LinkPhase.FULL) service?.content?.receiptTarget() else null
    val enabled = supported && target != null && !s.content.busy && !s.glasses.disconnecting
    var review by remember(target, service) { mutableStateOf<Pair<Boolean, List<DashboardWorkSnapshot.Entry>>?>(null) }
    var outcome by remember(target, service) { mutableStateOf("") }
    OpticalPanel {
        SectionLabel("안경 추천 · 작업 상태")
        if (!supported) Note("현재 검증 대상은 펌웨어 1.0.7.15입니다.")
        else Note("현재 대기·실행·재확인 작업 최대 5건의 조회 시점 상태를 표시합니다. 실시간 동기화가 아닙니다.")
        ToolOutlinedButton(onClick = { review = true to rows }, enabled = enabled && rows.isNotEmpty(),
            modifier = Modifier.fillMaxWidth()) { Text("작업 상태 스냅샷 검토") }
        ToolOutlinedButton(onClick = { review = false to emptyList() }, enabled = enabled,
            modifier = Modifier.fillMaxWidth()) { Text("추천 표시 데이터 비우기") }
        if (outcome.isNotBlank()) Note(outcome)
    }
    review?.let { (publish, selected) ->
        val unchanged = !publish || rows == selected
        OpticalDecisionDialog(onDismissRequest = { review = null },
            title = { Text(if (publish) "안경 추천 표시를 교체할까요?" else "안경 추천 표시를 비울까요?") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("안경의 추천 표시 데이터 전체를 교체합니다. 기존 항공편·택시 추천 표시가 사라질 수 있습니다. 실제 일정·할 일·작업은 변경하지 않습니다.")
                if (publish) selected.forEach { Text(it.name) }
                if (!unchanged) Note("작업 상태가 변경되었습니다. 다시 검토하세요.")
            } },
            confirmButton = { OpticalDialogConfirm(enabled = enabled && unchanged, onClick = {
                review = null
                model.attempt {
                    val owner = checkNotNull(service)
                    check(model.service() === owner) { "안경 연결이 변경되었습니다." }
                    owner.updateWorkDashboard(checkNotNull(target), if (publish) selected else null) { result ->
                        outcome = result.fold({ it.optString("message") }, { it.message ?: "추천 데이터 결과 미확인" })
                    }
                }
            }) { Text(if (publish) "추천 표시 교체" else "추천 표시 비우기") } },
            dismissButton = { OpticalDialogDismiss(onClick = { review = null }) { Text("취소") } })
    }
}

/** Existing schedule workspace: explicit calendar permission and selected-source consent. */
@Composable
private fun PhoneCalendarPanel(model: AppModel, device: String?, editable: Boolean) {
    val state = model.state.content
    val context = LocalContext.current
    var selected by remember(device, state.phoneCalendarSelected) { mutableStateOf(state.phoneCalendarSelected) }
    var permissionNotice by remember { mutableStateOf("") }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            permissionNotice = ""
            model.attempt { model.service().content.readPhoneCalendars() }
        } else permissionNotice = "일정 읽기 권한이 필요합니다. 휴대폰 설정에서도 허용할 수 있습니다."
    }
    OpticalPanel {
        SectionLabel("휴대폰 일정 동기화")
        Note(state.phoneCalendarStatus)
        Note("선택한 캘린더의 오늘부터 7일간 일정을 안경으로 동기화합니다. 휴대폰 원본은 변경하지 않습니다.")
        ToolOutlinedButton(onClick = {
            if (context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED) {
                permissionNotice = ""
                model.attempt { model.service().content.readPhoneCalendars() }
            } else permission.launch(Manifest.permission.READ_CALENDAR)
        }, enabled = editable, modifier = Modifier.fillMaxWidth()) { Text("휴대폰 캘린더 선택") }
        if (permissionNotice.isNotBlank()) Note(permissionNotice)
        state.phoneCalendars.forEach { source ->
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = source.id in selected, enabled = editable, onCheckedChange = {
                    selected = if (it) selected + source.id else selected - source.id
                })
                Column(Modifier.weight(1f)) {
                    Text(source.label)
                    if (source.account.isNotBlank()) Note(source.account)
                }
            }
        }
        if (state.phoneCalendars.isNotEmpty()) {
            ToolButton(onClick = { model.attempt { model.service().content.configurePhoneCalendar(selected, true) } },
                enabled = editable && selected.isNotEmpty() && state.phoneCalendars.map { it.id }.containsAll(selected),
                modifier = Modifier.fillMaxWidth()) { Text("선택 일정 동기화 및 자동 갱신") }
        }
        if (state.phoneCalendarEnabled) {
            ToolOutlinedButton(onClick = { model.attempt { model.service().content.retryPhoneCalendar() } },
                enabled = editable, modifier = Modifier.fillMaxWidth()) { Text("지금 동기화") }
            TextButton(onClick = { model.attempt { model.service().content.configurePhoneCalendar(state.phoneCalendarSelected, false) } },
                enabled = editable, modifier = Modifier.heightIn(min = 48.dp)) { Text("자동 동기화 중지") }
        }
    }
}
