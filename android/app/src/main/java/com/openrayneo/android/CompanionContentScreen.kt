// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import org.json.JSONArray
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

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun CompanionContentScreen(model: AppModel, drafts: ContentEditorDrafts, initialPage: Int = 0, locationPermission: () -> Unit) {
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
    var cityQuery by rememberSaveable { mutableStateOf("") }
    val formatter = remember { DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(ResolverStyle.STRICT) }
    val scheduleStart = remember(start) { runCatching { LocalDateTime.parse(start, formatter) }.getOrNull() }
    val scheduleEnd = remember(end) { runCatching { LocalDateTime.parse(end, formatter) }.getOrNull() }
    val validSchedule = if (draft.unresolved) {
        draft.submittedStart != null && draft.submittedEnd != null && draft.submittedEnd > draft.submittedStart
    } else scheduleStart != null && scheduleEnd != null && scheduleEnd.isAfter(scheduleStart)
    val editor = remember { BringIntoViewRequester() }
    val startField = remember { BringIntoViewRequester() }
    val endField = remember { BringIntoViewRequester() }
    var focusedField by remember { mutableIntStateOf(0) }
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
        AlertDialog(onDismissRequest = { replaceDraft = null },
            title = { Text("저장하지 않은 편집 내용") },
            text = { Text(if (draft.unresolved) "이전 요청의 결과가 아직 확인되지 않았습니다. 먼저 기기 목록을 읽어 중복 여부를 확인하세요. 현재 입력을 닫아도 이미 전송한 요청은 취소되지 않습니다."
                else "현재 입력을 버리고 다른 항목을 편집할까요? 저장된 안경 콘텐츠는 삭제하지 않습니다.") },
            confirmButton = { TextButton(enabled = !state.busy, onClick = { setDraft(next); replaceDraft = null; showEditor(true); editRequest++ }) { Text("편집 종료") } },
            dismissButton = { TextButton(onClick = { replaceDraft = null }) { Text("계속 편집") } })
    }
    deleteReview?.let { review ->
        val current = (if (review.page == 1) state.todos else state.schedules).firstOrNull { it.optLong("eventID") == review.id }
        val valid = editable && page == review.page && device == review.device && current?.toString() == review.row
        AlertDialog(onDismissRequest = { deleteReview = null },
            title = { Text(if (review.page == 1) "할 일을 삭제할까요?" else "일정을 삭제할까요?") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(review.title)
                Note("현재 연결된 안경에 삭제 요청을 보냅니다. 재조회 결과를 확인하세요.")
                if (!valid) Note("기기 또는 항목 상태가 변경되었습니다. 취소 후 목록에서 다시 선택하세요.")
            } },
            confirmButton = { TextButton(enabled = valid, onClick = {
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
            dismissButton = { TextButton(onClick = { deleteReview = null }) { Text("취소") } })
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
    LaunchedEffect(editRequest) {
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
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        OpticalPanel {
            Text("안경 콘텐츠 상태", style = MaterialTheme.typography.titleLarge)
            Text(deviceConnectionStatus(model.state).label, style = MaterialTheme.typography.labelLarge)
            Note(if (connected) state.notice else "안경 연결 후 현재 콘텐츠를 확인하세요. 아래 데이터는 현재 기기 값으로 확인되지 않았습니다.")
            ToolButton(onClick = { model.attempt { model.service().content.refresh() } }, enabled = editable, modifier = Modifier.fillMaxWidth()) { Text(if (state.busy) "기기 응답 대기 중…" else "안경 콘텐츠 다시 읽기") }
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("레이아웃", "할 일", "일정", "날씨").forEachIndexed { i, name ->
                val pending = (i == 1 && drafts.todo.unresolved) || (i == 2 && drafts.schedule.unresolved)
                val dirty = (i == 1 && drafts.todo.dirty) || (i == 2 && drafts.schedule.dirty)
                FilterChip(page == i, { if (page != i) focusedField = 0; page = i; replaceDraft = null; deleteReview = null }, label = { Text(name + if (pending) " · 확인 대기" else if (dirty) " · 편집 중" else "") }, modifier = Modifier.heightIn(min = 48.dp))
            }
        }
        when (page) {
            0 -> DashboardLayoutEditor(model)
            1 -> {
                SectionLabel("할 일 목록 · ${state.todos.size}개")
                ToolOutlinedButton(onClick = { chooseDraft(ContentEditDraft()) }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("새 할 일 작성") }
                if (!todoEditor && !draft.unresolved && (draft.dirty || editId != null)) ToolOutlinedButton(onClick = { showEditor(true); editRequest++ }, modifier = Modifier.fillMaxWidth()) {
                    Text("편집 중인 할 일로 이동")
                }
                if (state.todos.isEmpty()) Note("표시할 할 일이 없습니다. 연결 후 콘텐츠를 읽거나 새 할 일을 추가하세요.")
                val completedCount = state.todos.count { it.optInt("status") == 1 && it.optString("syncState") != "outcome_unknown" }
                if (completedCount > 0) FilterChip(showCompleted, { showCompleted = !showCompleted }, label = { Text("완료 항목 ${completedCount}개 포함") })
                val visibleTodos = state.todos.filter { showCompleted || it.optInt("status") != 1 || it.optString("syncState") == "outcome_unknown" }
                if (visibleTodos.isEmpty() && state.todos.isNotEmpty()) Note("미완료 할 일이 없습니다.")
                visibleTodos.forEach { row ->
                    OutlinedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
                        Text(row.optString("title"), style = MaterialTheme.typography.titleMedium)
                        Note(if (row.optString("syncState") == "outcome_unknown") "변경 결과 확인 대기" else if (row.optInt("status") == 1) "완료됨" else "미완료")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = {
                                val name = row.getString("title")
                                chooseDraft(ContentEditDraft(title = name, id = row.getLong("eventID"), device = device, originalTitle = name))
                            }, enabled = editable && device != null) { Text("편집") }
                            TextButton(onClick = { model.attempt { model.service().content.run {
                                model.service().content.todo("update", JSONObject().put("event_id", row.getLong("eventID")).put("completed", row.optInt("status") != 1))
                            } } }, enabled = editable) { Text(if (row.optInt("status") == 1) "완료 취소" else "완료") }
                            TextButton(onClick = { reviewDelete(row) }, enabled = editable && device != null) { Text("삭제") }
                        }
                    } }
                }
                if (todoEditor || draft.unresolved) OpticalPanel {
                        SectionLabel(if (editId == null) "새 할 일" else "할 일 편집")
                        if (editId != null && draft.device != device) Note("이 편집은 다른 연결의 항목입니다. 원래 안경을 연결하거나 새 항목을 작성하세요.")
                        if (draft.unresolved) Note("이전 요청 결과 미확인. 같은 요청 확인을 재시도하면 기기 목록에서 기존 항목을 확인합니다. 새 항목을 만들기 전 중복 여부를 확인하세요.")
                        OutlinedTextField(title, { setDraft(drafts.todo.copy(title = it), 1) },
                            Modifier.fillMaxWidth().bringIntoViewRequester(editor).onFocusChanged {
                                if (it.isFocused) focusedField = 1 else if (focusedField == 1) focusedField = 0
                            }, label = { Text("할 일 제목") }, enabled = inputsEnabled, singleLine = true)
                        if (!draft.unresolved) Note("편집값은 앱 실행 중 유지됩니다. 저장 후 기기 재조회 결과를 확인하세요.")
                ToolButton(onClick = { model.attempt { submitDraft() } }, enabled = editReady && title.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                    Text(if (draft.unresolved) "같은 요청 확인 재시도" else if (editId == null) "안경에 추가" else "할 일 저장")
                }
                TextButton(onClick = { focusedField = 0; showEditor(false) }, enabled = !state.busy && !draft.unresolved) { Text("편집 접기 · 입력 유지") }
                if (editId != null || draft.dirty || draft.unresolved) TextButton(onClick = { chooseDraft(ContentEditDraft()) }, enabled = !state.busy) { Text("새 할 일로 전환") }
                }
            }
            2 -> {
                SectionLabel("일정 목록 · ${state.schedules.size}개")
                ToolOutlinedButton(onClick = { chooseDraft(ContentEditDraft()) }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("새 일정 작성") }
                if (!scheduleEditor && !draft.unresolved && (draft.dirty || editId != null)) ToolOutlinedButton(onClick = { showEditor(true); editRequest++ }, modifier = Modifier.fillMaxWidth()) {
                    Text("편집 중인 일정으로 이동")
                }
                if (state.schedules.isEmpty()) Note("표시할 일정이 없습니다. 연결 후 콘텐츠를 읽거나 새 일정을 추가하세요.")
                state.schedules.forEach { row ->
                    OutlinedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
                        Text(row.optString("title"), style = MaterialTheme.typography.titleMedium)
                        Note(java.time.Instant.ofEpochSecond(row.getLong("startTime")).atZone(ZoneId.systemDefault()).format(formatter) + " — " +
                            java.time.Instant.ofEpochSecond(row.getLong("endTime")).atZone(ZoneId.systemDefault()).format(formatter))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = {
                                val name = row.getString("title")
                                val from = java.time.Instant.ofEpochSecond(row.getLong("startTime")).atZone(ZoneId.systemDefault()).format(formatter)
                                val to = java.time.Instant.ofEpochSecond(row.getLong("endTime")).atZone(ZoneId.systemDefault()).format(formatter)
                                chooseDraft(ContentEditDraft(name, from, to, row.getLong("eventID"), device, name, from, to))
                            }, enabled = editable && device != null) { Text("편집") }
                            TextButton(onClick = { reviewDelete(row) }, enabled = editable && device != null) { Text("삭제") }
                        }
                    } }
                }
                if (scheduleEditor || draft.unresolved) OpticalPanel {
                        SectionLabel(if (editId == null) "새 일정" else "일정 편집")
                        if (editId != null && draft.device != device) Note("이 편집은 다른 연결의 항목입니다. 원래 안경을 연결하거나 새 항목을 작성하세요.")
                        if (draft.unresolved) Note("이전 요청 결과 미확인. 같은 요청 확인을 재시도하면 기기 목록에서 기존 항목을 확인합니다. 새 항목을 만들기 전 중복 여부를 확인하세요.")
                        OutlinedTextField(title, { setDraft(drafts.schedule.copy(title = it), 2) },
                            Modifier.fillMaxWidth().bringIntoViewRequester(editor).onFocusChanged {
                                if (it.isFocused) focusedField = 1 else if (focusedField == 1) focusedField = 0
                            }, label = { Text("일정 제목") }, enabled = inputsEnabled, singleLine = true)
                OutlinedTextField(start, { setDraft(drafts.schedule.copy(start = it), 2) },
                    Modifier.fillMaxWidth().bringIntoViewRequester(startField).onFocusChanged {
                        if (it.isFocused) focusedField = 2 else if (focusedField == 2) focusedField = 0
                    }, label = { Text("시작: yyyy-MM-dd HH:mm") }, singleLine = true, enabled = inputsEnabled, isError = start.isNotBlank() && scheduleStart == null)
                OutlinedTextField(end, { setDraft(drafts.schedule.copy(end = it), 2) },
                    Modifier.fillMaxWidth().bringIntoViewRequester(endField).onFocusChanged {
                        if (it.isFocused) focusedField = 3 else if (focusedField == 3) focusedField = 0
                    }, label = { Text("종료: yyyy-MM-dd HH:mm") }, singleLine = true, enabled = inputsEnabled, isError = end.isNotBlank() && (scheduleEnd == null || scheduleStart != null && !validSchedule))
                if (!draft.unresolved) Note("편집값은 앱 실행 중 유지됩니다. 저장 후 기기 재조회 결과를 확인하세요.")
                if (start.isNotBlank() || end.isNotBlank()) {
                    if (scheduleStart == null || scheduleEnd == null) Note("날짜와 시간을 yyyy-MM-dd HH:mm 형식으로 정확히 입력하세요.")
                    else if (!validSchedule) Note("종료 시간은 시작 시간보다 뒤여야 합니다.")
                }
                ToolButton(onClick = { model.attempt { submitDraft() } }, enabled = editReady && title.isNotBlank() && validSchedule, modifier = Modifier.fillMaxWidth()) {
                    Text(if (draft.unresolved) "같은 요청 확인 재시도" else if (editId == null) "안경에 추가" else "일정 저장")
                }
                TextButton(onClick = { focusedField = 0; showEditor(false) }, enabled = !state.busy && !draft.unresolved) { Text("편집 접기 · 입력 유지") }
                if (editId != null || draft.dirty || draft.unresolved) TextButton(onClick = { chooseDraft(ContentEditDraft()) }, enabled = !state.busy) { Text("새 일정으로 전환") }
                }
            }
            3 -> {
                TextButton(onClick = locationPermission) { Text("위치 접근 허용") }
                ToolButton(onClick = { model.attempt { val service = model.service()
                    service.enableLocationWhileVisible()
                    service.content.syncWeather(home = true, cities = false)
                } }, enabled = editable) { Text("현재 위치 홈 날씨 갱신") }
                state.homeWeather?.let { card ->
                    Text("홈: ${card.getString("location")} · ${card.getInt("temp")}° · ${card.getString("des")}")
                }
                Note("홈은 휴대폰 위치, 상세 카드는 지정 도시를 사용합니다. 위치 권한 없이도 상세 카드를 갱신할 수 있습니다.")
                OutlinedTextField(cityQuery, { cityQuery = it }, Modifier.fillMaxWidth(), label = { Text("도시 검색") })
                ToolButton(onClick = { model.attempt { model.service().content.run { model.service().content.searchCities(cityQuery) } } }, enabled = !state.busy && cityQuery.isNotBlank()) { Text("도시 찾기") }
                val configured = state.dashboard?.optJSONObject("widgets_data")?.optJSONObject("weather")?.optJSONArray("location_ids")
                val existing = if (configured == null) emptyList() else List(configured.length()) { configured.optString(it) }.filter { it.isNotBlank() }
                val unbound = existing.filter { id -> state.weatherBindings.none { it.optString("slot") == id } }
                var selectedSlot by remember(existing, unbound) { mutableStateOf("") }
                if (existing.isNotEmpty()) {
                    Note(if (unbound.isNotEmpty()) "기존 도시 ${unbound.size}개가 연결되지 않았습니다. 먼저 기존 도시를 선택하고 검색 결과에서 해당 지역을 지정하세요. 기존 도시 연결 전에는 새 도시를 추가할 수 없습니다." else "기존 도시를 선택해 변경하거나 새 도시를 추가하세요.")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selectedSlot.isEmpty() && unbound.isEmpty(), { selectedSlot = "" },
                            enabled = unbound.isEmpty() && editable, label = { Text("새 도시") })
                        existing.forEachIndexed { index, id ->
                            val binding = state.weatherBindings.firstOrNull { it.optString("slot") == id }
                            FilterChip(selectedSlot == id, { selectedSlot = id }, label = { Text(binding?.optString("name") ?: "기존 도시 ${index + 1}") })
                        }
                    }
                }
                state.weatherCities.forEach { city -> TextButton(onClick = { model.attempt {
                    model.service().content.selectWeatherCity(city, selectedSlot.takeIf { it.isNotBlank() })
                } }, enabled = editable && (unbound.isEmpty() || selectedSlot in unbound)) {
                    Text(listOf(city.optString("name"), city.optString("admin1"), city.optString("country")).filter { it.isNotBlank() }.joinToString(" · "))
                } }
                state.weatherBindings.forEach { binding ->
                    val card = state.weatherCards.firstOrNull { it.optString("location_id") == binding.optString("slot") }
                    val slot = binding.optString("slot")
                    val registration = when {
                        slot in existing -> "안경 등록"
                        binding.optBoolean("pendingAdd") -> "등록 대기"
                        configured != null || state.dashboard?.optJSONObject("widgets_data")?.let { !it.has("weather") } == true -> "기기 미등록"
                        else -> "기기 등록 미확인"
                    }
                    Text("상세: " + binding.optString("name") + (card?.let { " · ${it.optInt("temp")}° · ${it.optString("des")}" } ?: " · 조회 대기") + " · " + registration)
                    val fetched = card?.optLong("fetchedAt", 0) ?: 0L
                    if (fetched > 0) Text("조회 시각: " + java.time.Instant.ofEpochMilli(fetched).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MM/dd HH:mm")), style = MaterialTheme.typography.bodySmall)
                }
                ToolButton(onClick = { model.attempt { val service = model.service()
                    service.enableLocationWhileVisible()
                    service.content.syncWeather()
                } }, enabled = editable) { Text("최신 날씨 전체 동기화") }
                Row {
                    Checkbox(state.automaticWeather, { model.attempt { model.service().content.setAutomaticWeather(it) } }, enabled = editable)
                    Text("연결 시 및 30분마다 자동 갱신")
                }
                Note(state.weatherStatus)
                Note("Open-Meteo 제공 · 자동 갱신은 안경에 등록된 도시만 갱신합니다. 새 도시는 검색 결과에서 직접 선택한 뒤 등록하며, 실패한 등록은 전체 동기화로 다시 시도할 수 있습니다. 기존 도시 목록을 읽지 못하면 상세 카드 변경을 보류합니다.")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DashboardLayoutEditor(model: AppModel) {
    val state = model.state.content
    val config = state.dashboard
    if (config == null) { Note("안경 콘텐츠를 읽은 뒤 홈 스타일과 위젯 순서를 설정할 수 있습니다."); return }
    var mode by remember(config.toString()) { mutableIntStateOf(config.optInt("simple_mode")) }
    var widgets by remember(config.toString()) { mutableStateOf(config.optJSONArray("widgets").ints()) }
    val names = mapOf(1 to "날씨", 2 to "할 일", 3 to "일정", 4 to "주식", 5 to "메일", 6 to "세계 시계")
    val enabled = !state.busy && model.state.available && model.state.glasses.link.phase == LinkPhase.FULL && !model.state.glasses.disconnecting
    SectionLabel("홈 스타일")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("표준", "간결", "대각 분할").forEachIndexed { index, title -> FilterChip(mode == index, { mode = index }, label = { Text(title) }) }
    }
    SectionLabel("위젯 순서")
    widgets.forEachIndexed { index, id ->
        OpticalPanel {
            Text("${index + 1}. " + (names[id] ?: "기기 위젯$id"), style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { widgets = widgets.toMutableList().apply { add(index - 1, removeAt(index)) } }, enabled = index > 0) { Text("위로") }
            TextButton(onClick = { widgets = widgets.toMutableList().apply { add(index + 1, removeAt(index)) } }, enabled = index < widgets.lastIndex) { Text("아래로") }
            TextButton(onClick = { widgets = widgets.filter { it != id } }, enabled = widgets.size > 1) { Text("제거") }
            }
        }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(1,2,3,6).filter { it !in widgets }.forEach { id ->
            TextButton(onClick = { widgets = widgets + id }, enabled = widgets.size < 5 && (id != 1 || state.weatherBindings.isNotEmpty())) { Text("추가: ${names[id]}") }
        }
    }
    Note("날씨는 먼저 날씨 탭에서 도시를 설정하세요. 세계 시계는 휴대폰의 현재 시간대를 사용합니다. 기존 주식·메일 위젯은 유지되며 데이터 소스는 원래 설정을 따릅니다.")
    ToolButton(onClick = { model.attempt {
        val content = model.service().content
        val addedWeather = 1 in widgets && 1 !in config.optJSONArray("widgets").ints()
        content.runWithResult({ content.layout(mode, widgets) }) { result ->
            if (addedWeather && result.getOrNull()?.optBoolean("readBack") == true && content.state.weatherBindings.isNotEmpty())
                content.syncWeather(home = false)
        }
    } }, enabled = enabled) { Text("홈 레이아웃 적용") }
}
