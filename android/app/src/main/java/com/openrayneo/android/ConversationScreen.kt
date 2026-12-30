// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeParseException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
internal fun ConversationScreen(model: AppModel, actions: UiActions, open: (String) -> Unit,
    initialFollowUp: Boolean = false, closeFollowUp: (() -> Unit)? = null) {
    val state = model.state.conversation
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var followUpInbox by rememberSaveable { mutableStateOf(initialFollowUp) }
    var sourceFocus by remember { mutableStateOf<MemoryAttachmentTrace.Source?>(null) }
    LaunchedEffect(model.memorySourceOpenRequested) {
        val request = model.memorySourceOpenRequested ?: return@LaunchedEffect
        model.memorySourceOpenRequested = null
        val row = model.state.conversation.records.firstOrNull { it.id == request.recordId }
        if (model.state.available && !model.state.migration.busy &&
            request.state(row?.revision, row?.segments?.any { it.id == request.segmentId } == true) == MemoryAttachmentTrace.SourceState.CURRENT) {
            followUpInbox = false
            sourceFocus = request
            selected = request.recordId
        } else model.notice = "원본 기록이 변경되었거나 현재 확인할 수 없습니다."
    }
    val topicState = rememberTopicState()
    var topicId by rememberSaveable { mutableStateOf<String?>(null) }
    val chosenTopic = topicState.topics.firstOrNull { it.id == topicId }
    var liveSpeaker by remember { mutableStateOf<SpeechSegment?>(null) }
    LaunchedEffect(state.activeRecord?.id) { liveSpeaker = null }
    val recordListState = rememberLazyListState()
    var query by rememberSaveable { mutableStateOf("") }
    var searchAllDates by rememberSaveable { mutableStateOf(true) }
    var modeFilter by rememberSaveable { mutableStateOf<ConversationMode?>(null) }
    val searchQuery = query.trim()
    val recordSearch = remember(searchQuery, modeFilter) {
        RecordSearchPolicy.prepare(searchQuery, includeDailyAggregates = modeFilter == null)
    }
    var personFilterId by rememberSaveable { mutableStateOf<String?>(null) }
    var personMenu by remember { mutableStateOf(false) }
    var dateText by rememberSaveable { mutableStateOf(LocalDate.now().toString()) }
    var monthly by rememberSaveable { mutableStateOf(false) }
    var monthDistributionExpanded by rememberSaveable { mutableStateOf(false) }
    var undatedSummariesExpanded by rememberSaveable { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val openAudio = state.records.any { it.audioPending && it.endedAt == null }
    LaunchedEffect(state.running, openAudio) {
        now = System.currentTimeMillis()
        while (state.running || openAudio) {
            delay(60_000)
            now = System.currentTimeMillis()
        }
    }
    val date = LocalDate.parse(dateText)
    val record = state.records.firstOrNull { it.id == selected }
    if (record != null) {
        androidx.activity.compose.BackHandler { selected = null; sourceFocus = null }
        ConversationDetail(model, record, actions, topicState, sourceFocus?.takeIf { it.recordId == record.id }) {
            selected = null; sourceFocus = null
        }
        return
    }
    if (followUpInbox) {
        FollowUpInboxScreen(model, openRecord = { id -> selected = id; sourceFocus = null },
            back = { if (closeFollowUp != null) closeFollowUp() else followUpInbox = false })
        return
    }
    liveSpeaker?.let { segment -> state.activeRecord?.let { active ->
        SpeakerBindingDialog(model, active, segment, actions) { liveSpeaker = null }
    } }
    var source by rememberSaveable { mutableStateOf(ConversationSource.ALWAYS_ON) }
    var resumeOnReconnect by rememberSaveable { mutableStateOf(false) }
    val s = model.state
    val peopleById = remember(state.people) { state.people.associateBy { it.id } }
    val selectedPerson = personFilterId?.let { peopleById[it] }
    val selectedPersonId = selectedPerson?.id
    val searchActive = searchQuery.isNotBlank() || selectedPersonId != null || modeFilter != null
    // Use existing speaker links only: a textual name match is not identity evidence.
    val matchingRecords = remember(state.records, peopleById, searchQuery, selectedPersonId, modeFilter) {
        state.records.filter { row ->
            (modeFilter == null || row.mode == modeFilter) &&
                (searchQuery.isBlank() || recordSearch.matches(row, peopleById)) &&
                (selectedPersonId == null || row.segments.any { segment ->
                    (segment.personId ?: row.speakerPeople[segment.speaker]) == selectedPersonId
                })
        }
    }
    // The memory tab is a library first. Recording setup/live transcript is a separate
    // task, while the current session and emergency stop stay in the compact header.
    var recordingExpanded by rememberSaveable { mutableStateOf(false) }
    var knowledgeMode by rememberSaveable { mutableStateOf("records") }
    var memoryQuery by rememberSaveable { mutableStateOf("") }
    var libraryMenu by remember { mutableStateOf(false) }
    var filtersExpanded by rememberSaveable { mutableStateOf(false) }
    var topicsExpanded by rememberSaveable { mutableStateOf(false) }
    val memoryTerms = CompanionRoutePolicy.searchTerms(memoryQuery)
    androidx.activity.compose.BackHandler(enabled = knowledgeMode == "memories") {
        knowledgeMode = "records"
        recordListState.requestScrollToItem(0)
    }
    val liveRecording = state.running || state.stopping || s.alwaysOnResumePending
    val linked = s.available && s.glasses.link.phase == LinkPhase.FULL && !s.glasses.disconnecting
    val startReady = linked && state.modelReady && model.recommendedEditable &&
        !state.running && !state.stopping && !s.alwaysOnResumePending &&
        !s.captionActive && !s.mediaCaption.busy && !s.glasses.navigation.enabled && source != ConversationSource.NATIVE
    var pendingStart by remember { mutableStateOf<ConversationMode?>(null) }
    if (pendingStart != null) OpticalDecisionDialog(onDismissRequest = { pendingStart = null },
        title = { Text("기록을 시작할까요?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                pendingStart?.let { Text(it.title, style = MaterialTheme.typography.titleSmall) }
                OpticalStateLine("기록 시작 전 · 동의 필요", OpticalStatusTone.ACTION)
                Text("안경 마이크를 인식하고 기록합니다. 보존 설정에 따라 원본 음성이 저장될 수 있고 설정한 AI 서비스에 전사가 전달될 수 있습니다. 참여자 동의와 장소 보안 규칙을 확인하세요.")
            }
        },
        confirmButton = { OpticalDialogConfirm(enabled = startReady, onClick = {
            val mode = pendingStart
            pendingStart = null
            if (mode != null) model.attempt {
                model.service().startConversation(mode, source, resumeOnReconnect = mode == ConversationMode.DAILY &&
                    source == ConversationSource.ALWAYS_ON && resumeOnReconnect)
                resumeOnReconnect = false
            }
        }) { Text("동의하고 시작") } },
        dismissButton = { OpticalDialogDismiss(onClick = { pendingStart = null }) { Text("취소") } })
    LazyColumn(state = recordListState, modifier = Modifier.imePadding(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item(key = "memory-workspace") {
            val status = recording(s)
            if (liveRecording) {
                OpticalHeroPanel {
                    Text("현재 기록", style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() })
                    OpticalStateLine(status.label, when (status.phase) {
                        SystemStatusPolicy.Phase.ACTIVE -> OpticalStatusTone.ACTIVE
                        SystemStatusPolicy.Phase.ERROR -> OpticalStatusTone.ERROR
                        SystemStatusPolicy.Phase.BLOCKED -> OpticalStatusTone.ACTION
                        SystemStatusPolicy.Phase.WAITING, SystemStatusPolicy.Phase.BUSY -> OpticalStatusTone.WAITING
                        SystemStatusPolicy.Phase.READY -> OpticalStatusTone.READY
                        else -> OpticalStatusTone.NEUTRAL
                    })
                    ToolButton(onClick = { model.attempt { model.service().stopConversation() } },
                        enabled = !state.stopping && s.available, modifier = Modifier.fillMaxWidth()) {
                        Text(when {
                            state.stopping -> "마무리 중…"
                            s.alwaysOnResumePending -> "자동 재개 취소 및 기록 중지"
                            state.reprocessing -> "재전사 중지"
                            else -> "기록 및 음성 수신 중지"
                        })
                    }
                    TextButton(onClick = { recordingExpanded = !recordingExpanded }) {
                        Text(if (recordingExpanded) "현재 기록 접기" else "현재 대화 및 상세 보기")
                    }
                }
            } else Row(
                Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("기록 보관함", style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() })
                    Text("저장된 기록 ${state.records.size}개", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                ToolButton(onClick = { recordingExpanded = !recordingExpanded }) {
                    Text(if (recordingExpanded) "설정 닫기" else "새 기록")
                }
                Box {
                    IconButton(onClick = { libraryMenu = true }, modifier = Modifier.size(OpticalMetrics.touchTarget)) {
                        Icon(Icons.Outlined.MoreVert, "지식 메뉴")
                    }
                    DropdownMenu(expanded = libraryMenu, onDismissRequest = { libraryMenu = false }) {
                        DropdownMenuItem(text = { Text("추천 후보 · 일정과 할 일") },
                            onClick = { libraryMenu = false; followUpInbox = true })
                        DropdownMenuItem(text = { Text("인물 관리") },
                            onClick = { libraryMenu = false; open("voice-profiles") })
                        DropdownMenuItem(text = { Text("개인화") },
                            onClick = { libraryMenu = false; open("about-you") })
                        DropdownMenuItem(text = { Text("기억 활용 설정") },
                            onClick = { libraryMenu = false; open("voice-memory") })
                    }
                }
            }
        }
        if (recordingExpanded) item(key = "recording-workspace") {
            OpticalPanel {
                Text(if (liveRecording) "현재 기록 상세" else "새 기록 설정", style = MaterialTheme.typography.titleMedium)
                if (!s.available) Note("서비스 상태를 확인하고 있습니다.")
                if (!liveRecording) Note("참여자 동의 및 장소 보안 규칙 확인")
                if (model.state.alwaysOnResumePending) {
                    Note("안경 연결이 끊겼습니다. 이번에 허용한 종일 일상 기록은 이전 기록 저장이 끝나고 같은 안경에 자동 재연결되면 이탈 시간과 관계없이 다시 시작합니다. 직접 중지하거나 서비스가 종료되면 재개하지 않습니다.")
                } else if (!state.running && !state.stopping) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ConversationSource.entries.forEach { option -> FilterChip(source == option, { source = option }, label = { Text(when (option) { ConversationSource.ALWAYS_ON -> "종일 기록"; ConversationSource.REALTIME -> "실시간 힌트"; ConversationSource.NATIVE -> "음성 깨우기" }) }) }
                    }
                    if (source == ConversationSource.ALWAYS_ON) {
                        Row {
                            Checkbox(resumeOnReconnect, { resumeOnReconnect = it })
                            Text("이번 종일 일상 기록은 연결 복구 시 자동 재개")
                        }
                        Note("이 동의는 이번 일상 기록과 자동 재연결에만 적용됩니다. 원본 음성이 저장될 수 있으므로 참여자의 동의 및 장소의 보안 정책을 확인하세요. 앱 서비스 중지 또는 재부팅 후에는 자동으로 시작하지 않습니다.")
                    }
                    if (source == ConversationSource.NATIVE) {
                        Note("안경 호출로 시작")
                        TextButton(onClick = { open("korean-wake") }) { Text("기본 호출 설정 및 진단") }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            ToolButton(onClick = { pendingStart = ConversationMode.DAILY }, enabled = startReady, modifier = Modifier.fillMaxWidth()) { Text("일상 기록 시작") }
                            ToolOutlinedButton(onClick = { pendingStart = ConversationMode.MEETING }, enabled = startReady, modifier = Modifier.fillMaxWidth()) { Text("회의 기록 시작") }
                        }
                        if (!startReady) Note(when {
                            !linked -> "안경을 완전히 연결하세요."
                            !state.modelReady -> "내장 음성 모델 상태를 확인하세요."
                            else -> "현재 연결된 화면·음성·AI 또는 기록 이전 작업을 종료하세요."
                        })
                        if (!linked) TextButton(onClick = { open("connection") }) { Text("안경 연결 관리") }
                        else if (!state.modelReady) TextButton(onClick = { open("voice-asr") }) { Text("음성 상태 확인") }
                    }
                } else {
                    Text(if (state.reprocessing) "저장된 원본 재전사 중 · 새 녹음 아님" else recording(s).label + " · " + state.mode.title + " · 오디오 ${state.decodedSeconds.toInt()}초 수신")
                    val coachRecord = state.activeRecord?.id
                    if (s.available && state.running && !state.stopping && !state.reprocessing &&
                        state.source == ConversationSource.REALTIME && coachRecord != null &&
                        model.config.optBoolean(ReplyCoachPolicy.KEY) && !AiModelSelection.legacy(model.config) &&
                        AiModelSelection.direct(model.config) != null) {
                        ReplyCoachChoicePanel(model, coachRecord)
                        ReplyCoachContextEditor(model, coachRecord)
                    }
                    if (state.activeRecord?.transcriptOnly == true) Note("기기 내장 전사 · 원본 음성 미보존")
                    if (state.voiceGate.isNotEmpty()) Text(state.voiceGate)
                }
                Note(state.status)
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (!state.modelReady) Note("기록·화자 처리 엔진 초기화 대기 중입니다. 오류가 있으면 위 내용을 확인하세요.")
                else if (!model.speechConfigured) Note("선택한 음성 인식 설정이 완료되지 않았습니다. 원본 보존 모드에서만 전사 보충이 가능할 수 있습니다.")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { open("voice-settings") }) { Text("음성 설정") }
                    TextButton(onClick = { open("voice-profiles") }) { Text("인물 관리") }
                }
            }
        }
        if (recordingExpanded && state.lastHint.isNotBlank()) item {
            ContentCard { Text("최근 짧은 힌트", style = MaterialTheme.typography.titleMedium); Text(state.lastHint) }
        }
        if (recordingExpanded && state.running && state.segments.isNotEmpty()) {
            item { SectionLabel("현재 대화") }
            items(state.segments.takeLast(12), key = { it.id }) { segment -> SpeechRow(segment, state.people, state.activeRecord) { liveSpeaker = segment } }
        }
        if (liveRecording) item(key = "followup-inbox-entry") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { followUpInbox = true }) { Text("추천 후보") }
                TextButton(onClick = { open("voice-profiles") }) { Text("인물 관리") }
                TextButton(onClick = { open("about-you") }) { Text("개인화") }
            }
        }
        item(key = "record-search") {
            if (liveRecording) SectionLabel("저장된 기록 ${state.records.size}개")
            if (knowledgeMode == "records") OpticalSearchField(query, { query = it }, "원문, 인물, 기억 검색")
            else OpticalSearchField(memoryQuery, { memoryQuery = it }, "기억 내용·인물 검색")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf("records" to "기록", "memories" to "기억").forEach { (id, label) ->
                    FilterChip(selected = knowledgeMode == id, onClick = { knowledgeMode = id },
                        label = { Text(label) }, modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape)
                }
                if (knowledgeMode == "records") TextButton(
                    onClick = { filtersExpanded = !filtersExpanded },
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    val count = (if (modeFilter != null) 1 else 0) + (if (personFilterId != null) 1 else 0)
                    Text(if (filtersExpanded) "필터 닫기" else if (count > 0) "필터 ${count}개 적용" else "필터")
                    Icon(if (filtersExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
                }
            }
            if (knowledgeMode == "records") {
            if (filtersExpanded) {
            // Filter the recorded mode, not words in a title or the microphone source.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(null to "모든 유형", ConversationMode.DAILY to "일상 기록",
                    ConversationMode.MEETING to "회의 기록").forEach { (mode, title) ->
                    FilterChip(selected = modeFilter == mode, onClick = { modeFilter = mode },
                        label = { Text(title) }, modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape)
                }
            }
            // Do not devote a separate row to an unavailable person filter.
            // Preserve a stale selection and its explicit reset; management remains discoverable below.
            if (state.people.isNotEmpty() || personFilterId != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box {
                    ToolOutlinedButton(onClick = { personMenu = true }, enabled = state.people.isNotEmpty()) {
                        Text(selectedPerson?.let { "인물 · " + it.name } ?: "인물로 찾기")
                    }
                    DropdownMenu(expanded = personMenu, onDismissRequest = { personMenu = false },
                        modifier = Modifier.heightIn(max = 360.dp)) {
                        DropdownMenuItem(text = { Text("모든 인물") }, onClick = { personFilterId = null; personMenu = false })
                        state.people.sortedBy { it.name }.forEach { person ->
                            DropdownMenuItem(text = { Text(person.name) },
                                onClick = { personFilterId = person.id; personMenu = false })
                        }
                    }
                }
                if (personFilterId != null) TextButton(onClick = { personFilterId = null }) { Text("인물 선택 해제") }
            }
            if (selectedPerson != null) UiDetails("인물 검색 범위", "해당 인물이 말한 기록만 표시합니다. 이름 언급은 원문 검색을 이용하세요.")
            }
            if (personFilterId != null && selectedPerson == null) Note("선택한 인물 정보가 현재 없습니다. 필터에서 선택을 해제하거나 다시 선택하세요.")
            if (searchActive && chosenTopic == null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(searchAllDates, { searchAllDates = true }, label = { Text("전체 기간") })
                FilterChip(!searchAllDates, { searchAllDates = false }, label = { Text("선택한 기간") })
            }
            }
        }
        if (knowledgeMode == "memories") {
            val memories = state.records.sortedByDescending { it.createdAt }.flatMap { row ->
                row.memories.filter { memory ->
                    CompanionRoutePolicy.matches(memoryTerms, memory.subject, memory.text, KoreanLanguage.memoryKind(memory.kind))
                }.map { memory -> row to memory }
            }
            item(key = "attributed-memory-heading") {
                SectionLabel("출처가 있는 기억 · ${memories.size}개")
                if (liveRecording) TextButton(onClick = { open("voice-memory") }) { Text("기억 활용 설정") }
                if (memories.isEmpty()) Note(if (memoryTerms.isEmpty()) "저장된 기록에서 추출된 기억이 없습니다." else "일치하는 기억 없음")
            }
            items(memories, key = { (row, memory) -> "memory:${row.id}:${memory.id}" }) { (row, memory) ->
                val sourceCount = memory.sourceIds.count { id -> row.segments.any { it.id == id } }
                OpticalArchiveEntry(onClick = { selected = row.id; sourceFocus = null }) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${memory.subject} · ${KoreanLanguage.memoryKind(memory.kind)}", style = MaterialTheme.typography.titleSmall)
                        Text(memory.text, style = opticalReadingStyle())
                        memory.userCorrectionRevision?.let { revision ->
                            Note(if (revision == row.revision) "사용자 정정" else "사용자 정정 · 원문 변경 확인 필요")
                        }
                        Note("${row.title} · ${localDate(row.createdAt)} · 연결 원문 $sourceCount/${memory.sourceIds.size}개")
                        if (sourceCount < memory.sourceIds.size || sourceCount == 0)
                            OpticalStateLine("원문 확인 필요", OpticalStatusTone.ACTION)
                        Text("원본 기록·기억 수정 열기", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            return@LazyColumn
        }
        item(key = "memory-topics") {
            TextButton(onClick = { topicsExpanded = !topicsExpanded }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (topicsExpanded) "주제 접기" else chosenTopic?.let { "주제 · ${it.title}" } ?: "주제로 찾기")
                Icon(if (topicsExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
            }
            if (topicsExpanded) TopicPanel(topicState, topicId) { topicId = it }
        }
        if (chosenTopic != null) {
            val linkedRecords = matchingRecords.filter { it.id in chosenTopic.recordIds }.sortedByDescending { it.createdAt }
            item {
                SectionLabel("${chosenTopic.title} · 전체 기간 · ${linkedRecords.size}개 기록")
                if (linkedRecords.isEmpty()) Note(if (!searchActive) "날짜별 전체에서 기록을 열어 이 주제를 연결하세요." else "이 주제에서 일치하는 기록이 없습니다.")
                if (state.records.count { it.id in chosenTopic.recordIds } < chosenTopic.recordIds.size) Note("현재 기기에 없는 기록 연결은 표시하지 않습니다.")
            }
            items(linkedRecords, key = { "topic:${it.id}" }) { row ->
                OpticalArchiveEntry(onClick = { selected = row.id }) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(row.title, style = MaterialTheme.typography.titleMedium)
                        Note("${row.mode.title} · ${row.source.title} · ${recordTime(row)} · ${row.segments.size}개 원문")
                        if (row.transcriptIncomplete) Note("전사 누락 구간 있음")
                        if (searchQuery.isNotBlank()) {
                            Note("검색 일치 내용")
                            Text(recordSearch.excerpt(row, peopleById), style = MaterialTheme.typography.bodyMedium)
                        } else if (selectedPersonId != null) {
                            val linkedSpeech = row.segments.firstOrNull { (it.personId ?: row.speakerPeople[it.speaker]) == selectedPersonId }
                            if (linkedSpeech != null) {
                                Note("선택한 인물의 연결된 원문")
                                Text(linkedSpeech.text.take(160), style = MaterialTheme.typography.bodyMedium)
                            } else MemoryRecordExcerpt(row)
                        } else MemoryRecordExcerpt(row)
                        if (row.summaryStale) Note("이전 요약 · 새로 고침 대기")
                        state.recordSummaryNotes[row.id]?.let { Note(it) }
                    }
                }
            }
            return@LazyColumn
        }
        if (searchActive && searchAllDates) {
            item {
                SectionLabel("전체 기간 검색 · ${matchingRecords.size}개 기록")
                if (matchingRecords.isEmpty()) Note("일치하는 기록 없음")
            }
            items(matchingRecords.sortedByDescending { it.createdAt }, key = { "search:${it.id}" }) { row ->
                OpticalArchiveEntry(onClick = { selected = row.id }) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(row.title, style = MaterialTheme.typography.titleMedium)
                        Note("${localDate(row.createdAt)} · ${row.mode.title} · ${row.source.title} · ${recordTime(row)}")
                        if (searchQuery.isNotBlank()) {
                            Note("검색 일치 내용")
                            Text(recordSearch.excerpt(row, peopleById), style = MaterialTheme.typography.bodyMedium)
                        } else if (selectedPersonId != null) {
                            val linkedSpeech = row.segments.firstOrNull { (it.personId ?: row.speakerPeople[it.speaker]) == selectedPersonId }
                            if (linkedSpeech != null) {
                                Note("선택한 인물의 연결된 원문")
                                Text(linkedSpeech.text.take(160), style = MaterialTheme.typography.bodyMedium)
                            } else MemoryRecordExcerpt(row)
                        } else MemoryRecordExcerpt(row)
                        if (row.summaryStale) Note("이전 요약 · 새로 고침 대기")
                        state.recordSummaryNotes[row.id]?.let { Note(it) }
                        if (row.transcriptIncomplete) Note("전사 누락 구간 있음")
                    }
                }
            }
            return@LazyColumn
        }
        val begin = (if (monthly) date.withDayOfMonth(1) else date).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val end = (if (monthly) date.withDayOfMonth(1).plusMonths(1) else date.plusDays(1)).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val records = matchingRecords.filter { row ->
            row.createdAt < end && calendarRecordEnd(row, now) > begin
        }.sortedBy { it.createdAt }
        val recordsByDay = records.flatMap { row -> calendarRecordDays(row, begin, end, now).map { it to row } }
            .groupBy({ it.first }, { it.second })
        // A day-end aggregate may span record modes. Never present it as a mode-specific summary.
        val dailySummaryRecords = if (modeFilter == null) matchingRecords else emptyList()
        val summariesByDay = dailySummaryRecords.flatMap { it.summaries }.filter { it.kind == "day_end" }
            .sortedBy { it.stale }.distinctBy { it.day to it.text }
            .mapNotNull { summary -> archiveSummaryDay(summary.day)?.let { it to summary } }
            .filter { (day, _) -> day >= localDate(begin) && day < localDate(end) }
            .groupBy({ it.first }, { it.second })
        // Legacy/imported summaries may lack a valid date. Keep the source record
        // reachable without assigning an invented day or counting it in the chart.
        val undatedSummaryRecords = dailySummaryRecords.mapNotNull { row ->
            val count = row.summaries.count { it.kind == "day_end" && archiveSummaryDay(it.day) == null }
            if (count > 0) row to count else null
        }
        val days = (recordsByDay.keys + summariesByDay.keys).sorted()
        val visibleRecordCount = archiveVisibleRecordCount(recordsByDay)
        item(key = "memory-period") {
          Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // Date navigation is a reading aid, not another card.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                IconButton(onClick = { dateText = (if (monthly) date.minusMonths(1) else date.minusDays(1)).toString() },
                    modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Outlined.ChevronLeft, if (monthly) "이전 달" else "이전 날")
                }
                Text(if (monthly) "${date.year}년 ${date.monthValue}월" else "${date.monthValue}월 ${date.dayOfMonth}일",
                    modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                IconButton(onClick = { dateText = (if (monthly) date.plusMonths(1) else date.plusDays(1)).toString() },
                    modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Outlined.ChevronRight, if (monthly) "다음 달" else "다음 날")
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { monthly = !monthly }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (monthly) "일별 보기" else "월별 보기")
                }
                TextButton(onClick = { dateText = LocalDate.now().toString() }, modifier = Modifier.heightIn(min = 48.dp)) { Text("오늘") }
            }
            // The count/empty result is part of the selected period, not a second card.
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (days.isNotEmpty()) Text(if (!searchActive) "기록 ${visibleRecordCount}개" else "검색 결과 ${visibleRecordCount}개",
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
            if (monthly && days.isNotEmpty()) {
                TextButton(onClick = { monthDistributionExpanded = !monthDistributionExpanded },
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (monthDistributionExpanded) "날짜별 기록 분포 닫기" else "날짜별 기록 분포")
                    Icon(if (monthDistributionExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
                }
                if (monthDistributionExpanded) {
                    // Use the exact existing day groups. One long record can
                    // overlap multiple dates; these are not counts of activity.
                    val maxDayCount = days.maxOf { recordsByDay[it].orEmpty().size }
                    val colors = MaterialTheme.colorScheme
                    Note("현재 검색 조건의 보존된 기록·요약 날짜만 표시합니다. 위 기록 수는 고유 기록 기준이며 여러 날에 걸친 기록은 날짜별로 중복될 수 있습니다.")
                    if (maxDayCount > 0) Note("막대: 이 달의 날짜별 최대 기록 수 대비 · 최대 ${maxDayCount}개")
                    // UIAutomator reads resource IDs, not Compose testTag extras.
                    FlowRow(modifier = Modifier.semantics { testTagsAsResourceId = true },
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        days.forEach { day ->
                            val count = recordsByDay[day].orEmpty().size
                            TextButton(
                                onClick = {
                                    dateText = day.toString()
                                    monthly = false
                                    recordListState.requestScrollToItem(0)
                                },
                                modifier = Modifier.widthIn(min = 72.dp).heightIn(min = 48.dp)
                                    .testTag("archive-month-day-$day"),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Column(horizontalAlignment = Alignment.Start,
                                    verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text("${day.dayOfMonth}일", style = MaterialTheme.typography.labelLarge)
                                    Text(if (count == 0) "요약만" else "${count}개 기록",
                                        style = MaterialTheme.typography.labelMedium)
                                    if (maxDayCount > 0) {
                                        Box(Modifier.width(48.dp).height(4.dp).background(colors.surfaceVariant)) {
                                            if (count > 0) Box(Modifier.fillMaxWidth(count.toFloat() / maxDayCount)
                                                .fillMaxHeight().background(colors.primary))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (undatedSummaryRecords.isNotEmpty()) {
                TextButton(onClick = { undatedSummariesExpanded = !undatedSummariesExpanded },
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("날짜 미확인 요약 · 원본 기록 ${undatedSummaryRecords.size}개")
                    Icon(if (undatedSummariesExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
                }
            }
            if (days.isEmpty()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OpticalFrameGlyph(2, MaterialTheme.colorScheme.onSurfaceVariant, Modifier.size(24.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(when {
                            undatedSummaryRecords.isNotEmpty() -> "이 기간에 날짜가 확인된 기록이 없습니다."
                            !searchActive -> "이 기간에 기록이 없습니다."
                            else -> "일치하는 기록이 없습니다."
                        }, style = MaterialTheme.typography.titleSmall)
                        if (searchActive) Note("검색어, 기록 유형, 인물 또는 기간을 바꿔 보세요.")
                    }
                }
                if (searchActive) TextButton(onClick = { query = ""; personFilterId = null; modeFilter = null }) { Text("검색 조건 해제") }
            }
          }
        }
        if (undatedSummariesExpanded && undatedSummaryRecords.isNotEmpty()) {
            item(key = "undated-summary-label") { Note("요약 날짜가 없거나 올바르지 않아 선택 기간의 집계에서 제외했습니다. 원본 기록에서 확인할 수 있습니다.") }
            items(undatedSummaryRecords, key = { "undated-summary:${it.first.id}" }) { (row, count) ->
                OpticalArchiveEntry(onClick = { selected = row.id }) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(row.title, style = MaterialTheme.typography.titleMedium)
                        Note("날짜 미확인 일일 요약 ${count}개 · 원본 기록 시작 ${localDate(row.createdAt)}")
                    }
                }
            }
        }
        days.forEach { day ->
            val dayRecords = recordsByDay[day].orEmpty()
            val dayBegin = day.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val dayEnd = day.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            item(key = "day:$day") { SectionLabel("${day.monthValue}월 ${day.dayOfMonth}일 · ${dayRecords.size}개 기록") }
            summariesByDay[day].orEmpty().forEach { summary -> item {
                ContentCard {
                    Text(if (summary.stale) "이전 일일 요약 · 새로 고침 대기" else "일일 요약", style = MaterialTheme.typography.titleMedium)
                    Text(summary.text, style = opticalReadingStyle())
                }
            } }
            dayRecords.groupBy { timePeriod(it.createdAt.coerceAtLeast(dayBegin)) }.forEach { (period, periodRecords) ->
                item(key = "period:$day:$period") { Note(period) }
                items(periodRecords, key = { "$day:${it.id}" }) { row ->
                    val daySegments = row.segments.filter { segment ->
                        row.timeOf(segment) < dayEnd && row.endTimeOf(segment) > dayBegin
                    }
                    OpticalArchiveEntry(onClick = { selected = row.id }) {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(row.title, style = MaterialTheme.typography.titleMedium)
                            Note("${row.mode.title} · ${row.source.title} · ${recordTime(row)} · 당일 ${daySegments.size}개 원문")
                            if (row.transcriptOnly) Note(if (row.transcriptIncomplete) "전사만 보존 · 누락 구간 복구 불가" else "전사만 보존 · 원본 음성 없음")
                            else if (row.audioPending) Note("원본 음성 저장 또는 복구 확인 중")
                            else if (row.processingPending) Note("음성 저장됨 · 전사 대기")
                            if (!row.transcriptOnly && row.transcriptIncomplete) Note("전사 누락 구간 있음")
                            if (row.audioIncomplete) Note("원본 음성 일부가 누락되었을 수 있음")
                            if (searchQuery.isNotBlank()) {
                                Note("검색 일치 내용")
                                Text(recordSearch.excerpt(row, peopleById), style = MaterialTheme.typography.bodyMedium)
                            } else if (selectedPersonId != null) {
                                val linkedSpeech = daySegments.firstOrNull { (it.personId ?: row.speakerPeople[it.speaker]) == selectedPersonId }
                                if (linkedSpeech != null) {
                                    Note("선택한 인물의 연결된 원문")
                                    Text(linkedSpeech.text.take(160), style = MaterialTheme.typography.bodyMedium)
                                } else Note("선택한 인물의 발화 연결은 이 기록의 다른 시각에 있습니다.")
                            } else if (row.source == ConversationSource.ALWAYS_ON) {
                                if (daySegments.isNotEmpty()) Note("당일 원문")
                                daySegments.take(3).forEach { segment ->
                                    Note("${SimpleDateFormat("HH:mm", Locale.KOREA).format(Date(row.timeOf(segment)))} · ${segment.text}")
                                }
                            } else MemoryRecordExcerpt(row, daySegments.firstOrNull()?.text)
                            if (row.summaryStale) Note("요약 갱신 필요")
                            state.recordSummaryNotes[row.id]?.let { Note(it) }
                            if (row.derived.any { it.stale }) Note("연결된 Agent 결과를 새로 고쳐야 함")
                        }
                    }
                }
            }
        }
    }
}

/** Do not present stale generated summaries as current original speech. */
@Composable
private fun MemoryRecordExcerpt(record: ConversationRecord, original: String? = record.segments.firstOrNull()?.text) {
    if (record.summary.isNotBlank() && !record.summaryStale) {
        Note("AI 요약")
        Text(record.summary.take(160), style = MaterialTheme.typography.bodyMedium)
    } else if (!original.isNullOrBlank()) {
        Note("원문 일부")
        Text(original.take(160), style = MaterialTheme.typography.bodyMedium)
    } else Note("표시할 원문 또는 최신 요약 없음")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpeechRow(segment: SpeechSegment, people: List<VoicePerson>, record: ConversationRecord? = null, action: (() -> Unit)? = null) {
    Column(Modifier.fillMaxWidth()
        .then(if (action != null) Modifier.heightIn(min = 48.dp).clickable(
            role = Role.Button, onClickLabel = "화자 수정 및 발화 상세", onClick = action) else Modifier)) {
        Column(Modifier.padding(horizontal = 4.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)) {
            val name = people.firstOrNull { it.id == segment.personId }?.name ?: if (segment.speaker == "未知") "알 수 없는 화자" else "화자 ${KoreanLanguage.speakerLabel(segment.speaker)}"
            val start = record?.timeOf(segment) ?: segment.timelineAt.takeIf { it > 0 }
            val end = record?.endTimeOf(segment) ?: segment.timelineEndAt.takeIf { it > 0 }
            val clock = SimpleDateFormat("HH:mm:ss", Locale.KOREA)
            val time = start?.let { clock.format(Date(it)) + (end?.let { until -> "–${clock.format(Date(until))}" } ?: "") } ?: formatOffset(segment.beginMS)
            // Reading surface: chronology, attribution, uncertainty and original speech.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(name, style = MaterialTheme.typography.titleSmall)
                    Text(time, style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (action != null) Icon(Icons.Outlined.Edit, null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp).size(16.dp))
            }
            if (segment.mixed) OpticalStateLine("겹침 또는 혼합", OpticalStatusTone.ACTION)
            if (!segment.stable) OpticalStateLine("잠정", OpticalStatusTone.WAITING)
            if (segment.identityBasis == "channel1_default_self") Note("채널 기반 본인 추정")
            else if (segment.identityBasis !in setOf("voiceprint", "manual", "mixed")) Note("화자 식별 대기")
            if (segment.timeBasis == "legacy-estimate" || segment.processingMode == "backfill")
                Note(listOfNotNull("시각 추정".takeIf { segment.timeBasis == "legacy-estimate" },
                    "오디오 보충".takeIf { segment.processingMode == "backfill" }).joinToString(" · "))
            Text(segment.text, style = if (segment.stable) opticalReadingStyle() else MaterialTheme.typography.bodyLarge)
            if (action == null) UiDetails("발화 상세", speechEvidence(segment, people))
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

/** Evidence stays available without repeating it under every utterance. */
private fun speechEvidence(segment: SpeechSegment, people: List<VoicePerson>): String = buildList {
    add((if (segment.timeBasis == "legacy-estimate") "과거 시각 추정" else "휴대폰 수신 시각") +
        if (segment.processingMode == "backfill") " · 과거 오디오 보충" else "")
    add("채널 ${segment.sourceChannel} · " + when (segment.identityBasis) {
        "channel1_default_self" -> "채널 1 기본 본인"
        "voiceprint" -> "음성 지문 일치"
        "manual" -> "수동 수정"
        "mixed" -> "혼합 식별"
        else -> "신원 식별 대기"
    })
    if (segment.candidates.isNotEmpty()) add("음성 지문 후보 · " + segment.candidates.joinToString(" · ") { match ->
        "${people.firstOrNull { it.id == match.personId }?.name ?: "삭제된 인물"} ${"%.2f".format(match.score)}"
    }) else segment.matchScore?.let { add("목소리 유사도 ${"%.2f".format(it)}") }
    if (segment.matchReason.isNotBlank()) add(KoreanLanguage.matchReason(segment.matchReason))
}.joinToString("\n")

@Composable
private fun ConversationDetail(model: AppModel, record: ConversationRecord, actions: UiActions, topicState: TopicUiState,
    sourceFocus: MemoryAttachmentTrace.Source? = null, back: () -> Unit) {
    val state = model.state.conversation
    var speakerEdit by remember { mutableStateOf<SpeechSegment?>(null) }
    var memoryEdit by remember(record.id) { mutableStateOf<Pair<Int, AttributedMemory>?>(null) }
    var memoryNotice by remember(record.id) { mutableStateOf("") }
    var markerEdit by remember { mutableStateOf<NativeRecordingMarker?>(null) }
    var filter by rememberSaveable(record.id) { mutableStateOf<String?>(null) }
    // Share/TXT-save state lives here, outside the LazyColumn items, so the SAF picker result survives item
    // disposal and Activity recreation. Only a small ticket (record id + text hash) is saved; the text is
    // regenerated from the stored record and written only if it still matches (see TranscriptExportGate).
    val shareContext = androidx.compose.ui.platform.LocalContext.current
    var shareNotes by rememberSaveable(record.id) { mutableStateOf(false) }
    val hasNotes = remember(record) { RecordTranscriptText.hasNotes(record) }
    val shareText = remember(record, state.people, shareNotes) { RecordTranscriptText.format(record, state.people, shareNotes) }
    val shareScope = rememberCoroutineScope()
    var shareNotice by rememberSaveable(record.id) { mutableStateOf("") }
    var exportTicket by rememberSaveable { mutableStateOf<String?>(null) }
    val currentShareText by rememberUpdatedState(shareText)
    val saveText = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val ticket = exportTicket; exportTicket = null
        when (TranscriptExportGate.decide(ticket, uri != null, record.id, currentShareText)) {
            TranscriptExportGate.Outcome.CANCELLED -> shareNotice = "TXT 저장 취소"
            TranscriptExportGate.Outcome.RETRY -> shareNotice = "화면이 다시 만들어졌거나 기록이 바뀌어 저장하지 않았습니다. 다시 공유를 눌러 주세요."
            TranscriptExportGate.Outcome.WRITE -> {
                val text = currentShareText
                shareScope.launch {
                    shareNotice = try {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            checkNotNull(shareContext.contentResolver.openOutputStream(uri!!, "wt")) { "선택한 파일을 열 수 없습니다." }
                                .use { it.write(text!!.toByteArray(Charsets.UTF_8)) }
                        }
                        "대화 기록 TXT 저장 완료"
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled
                    } catch (_: Exception) { "TXT 저장 실패 · 선택한 파일의 내용이 불완전할 수 있습니다." }
                }
            }
        }
    }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(sourceFocus) {
        if (sourceFocus != null) list.scrollToItem(0)
    }
    var memoEdit by remember(record.id) { mutableStateOf<Pair<Int, RecordDerived?>?>(null) }
    var memoNotice by remember(record.id) { mutableStateOf("") }
    val canMemo = model.state.available && !model.state.migration.busy && !state.running && !state.stopping &&
        record.endedAt != null && !record.audioPending && !record.processingPending && record.mode != ConversationMode.ENROLL
    val ordinaryDerived = record.derived.filterNot { it.id.startsWith(FollowUpPolicy.PREFIX) }
    // Four fixed items precede the optional sections.
    val timelineIndex = 4 + (if (ordinaryDerived.isNotEmpty()) 1 + ordinaryDerived.size else 0) +
        (if (record.speakerSamples.isNotEmpty()) 1 else 0) +
        (if (record.memories.isNotEmpty()) 1 + record.memories.size else 0)
    LazyColumn(state = list, contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            TextButton(back) { Text("기록으로 돌아가기") }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Note("${record.source.title} · ${recordTime(record)}")
                Text(record.title, style = MaterialTheme.typography.headlineMedium)
                TopicMembership(topicState, record.id)
            }
            sourceFocus?.let { source ->
                val segment = record.segments.firstOrNull { it.id == source.segmentId }
                OpticalPanel {
                    SectionLabel("AI 질문에 첨부했던 발화의 원문")
                    if (!model.state.available || model.state.migration.busy ||
                        source.state(record.revision, segment != null) != MemoryAttachmentTrace.SourceState.CURRENT) {
                        Note("원본 기록 상태가 변경되었거나 미확인입니다. 이전 답변과 동일한 출처로 간주하지 마세요.")
                    } else if (segment != null) {
                        Note("첨부는 이 발화의 일부일 수 있습니다. 아래는 현재 보관된 전체 발화입니다.")
                        SpeechRow(segment, state.people, record) { speakerEdit = segment }
                    }
                }
            }
            UiDetails("화자·기억 편집 방법", if (record.source == ConversationSource.ALWAYS_ON) "원문을 탭하면 인물을 수정할 수 있습니다." else "원문을 탭하면 화자를, 기억을 탭하면 서술 대상을 수정할 수 있습니다.")
            OpticalQuickPair(first = { control ->
                ToolOutlinedButton(onClick = { scope.launch { list.scrollToItem(1) } }, modifier = control) { Text("요약 보기") }
            }, second = { control ->
                ToolOutlinedButton(onClick = { scope.launch { list.scrollToItem(timelineIndex) } }, modifier = control) { Text("원문 ${record.segments.size}개 보기") }
            })
            TextButton(onClick = { scope.launch { list.scrollToItem(2) } }) { Text("기록 관리") }
            val firstMemo = ordinaryDerived.indexOfFirst { it.kind == "note" }
            if (firstMemo >= 0) {
                TextButton(onClick = { scope.launch { list.scrollToItem(5 + firstMemo) } }) { Text("메모 보기") }
            }
        }
        item(key = "record-summary") {
            if (record.summary.isBlank() && record.summaries.none { it.kind != "rolling" } && !record.summaryStale)
                Note("요약 없음")
            if (record.summary.isNotBlank()) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel(if (record.summaryStale) "이전 요약" else "AI 요약")
                    if (record.summaryStale) Note("요약 갱신 필요")
                    state.recordSummaryNotes[record.id]?.let { Note(it) }
                    Text(record.summary, style = opticalReadingStyle())
                }
            } else if (record.summaryStale) {
                Note("요약 갱신 필요")
                state.recordSummaryNotes[record.id]?.let { Note(it) }
            }
            record.summaries.filter { it.kind != "rolling" }.forEach { summary ->
                Text(if (summary.kind == "day_end") "${summary.day.ifBlank { "날짜 미기록" }} 일일 요약" else "기록 종료 요약", style = MaterialTheme.typography.titleSmall)
                if (summary.stale) Note("출처가 수정되어 새로 고침 대기 · 아래는 이전 요약")
                Text(summary.text, style = opticalReadingStyle())
            }
        }
        item(key = "record-actions") {
            SectionLabel("기록 관리")
            ToolOutlinedButton(onClick = { memoEdit = record.revision to null }, enabled = canMemo,
                modifier = Modifier.fillMaxWidth()) { Text("메모 추가") }
            if (memoNotice.isNotBlank()) Note(memoNotice)
            if (record.transcriptOnly) Note(if (record.transcriptIncomplete) "완료된 전사만 보존했습니다. 원본 음성이 없어 누락 구간을 복구할 수 없습니다." else "원본 음성을 저장하지 않은 기록입니다. WAV 내보내기와 보충 전사를 사용할 수 없습니다.")
            else if (record.audioPending) Note(if (record.endedAt != null) "원본 음성 복구 대기 중입니다. 저장된 분량이 확인될 때까지 내보내기와 보충 전사를 사용할 수 없습니다." else "원본 음성 저장 또는 복구 확인 중입니다.")
            else if (record.processingPending) Note("원본 오디오가 저장되었습니다. 전사와 화자 분석은 보충 대기 중이며 완료되면 함께 표시됩니다.")
            if (!record.transcriptOnly && record.transcriptIncomplete) Note("전사 누락 구간 있음")
            if (record.audioIncomplete) Note("수신·디코딩 또는 저장 오류로 원본 음성 일부가 누락되었을 수 있습니다. 확보되지 않은 음성은 보충 전사로 복구할 수 없습니다.")
            ToolButton(onClick = { model.service().conversations.summarize(record.id) }, enabled = !state.summarizing && record.segments.isNotEmpty()) {
                Text(if (state.summarizing) (state.summaryProgress?.label ?: "정리 중…") else "요약 및 기억 정리")
            }
            if (hasNotes) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { shareNotes = !shareNotes }) {
                Checkbox(checked = shareNotes, onCheckedChange = { shareNotes = it })
                Text("내 메모와 분석도 함께 공유 (기본: 제외)")
            }
            ToolOutlinedButton(onClick = {
                shareText?.let { text ->
                    if (RecordTranscriptText.fitsShareIntent(text)) {
                        val send = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(android.content.Intent.EXTRA_SUBJECT, record.title).putExtra(android.content.Intent.EXTRA_TEXT, text)
                        shareContext.startActivity(android.content.Intent.createChooser(send, "대화 기록 공유"))
                    } else {
                        if (exportTicket != null) return@let
                        exportTicket = TranscriptExportGate.ticket(record.id, text)
                        shareNotice = "기록이 길어 공유 시트 대신 TXT 파일로 저장합니다."
                        try {
                            saveText.launch(record.title.ifBlank { "대화 기록" }.replace(Regex("[/\\\\:*?\"<>|]"), "_") + ".txt")
                        } catch (_: android.content.ActivityNotFoundException) {
                            exportTicket = null
                            shareNotice = "이 기기에서 TXT 저장 화면을 열 수 없습니다."
                        } catch (_: SecurityException) {
                            exportTicket = null
                            shareNotice = "TXT 저장 화면 접근이 거부되었습니다. 다시 시도해 주세요."
                        }
                    }
                }
            }, enabled = shareText != null && exportTicket == null, modifier = Modifier.fillMaxWidth()) { Text("대화 기록 텍스트로 공유") }
            if (shareNotice.isNotBlank()) Note(shareNotice)
            if (!record.transcriptOnly && !record.audioPending && record.audioSamples > 0) {
                Note("${record.audioChannels}채널 원본 오디오 ${record.audioSamples / 16000}초 저장됨. 휴대폰에 암호화 저장되며 컴퓨터는 필요할 때 가져옵니다.")
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ToolOutlinedButton(onClick = { actions.exportRecording(record.id) }, modifier = Modifier.fillMaxWidth()) { Text("원본 음성 내보내기 (WAV)") }
                    TextButton(onClick = { model.attempt { model.service().retranscribe(record.id) } }, enabled = !state.running && !state.stopping) { Text("원본 오디오에서 누락 구간 보충") }
                }
            }
            if (record.nativeMarkers.isNotEmpty()) {
                SectionLabel("녹음 마커 ${record.nativeMarkers.size}개")
                record.nativeMarkers.forEach { marker ->
                    val seconds = marker.positionSeconds
                    val time = String.format(java.util.Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
                    Text("$time · " + if (marker.source == "glasses") "안경" else "휴대폰",
                        style = MaterialTheme.typography.bodyMedium)
                    if (marker.content.isNotBlank()) Text(marker.content)
                    TextButton(onClick = { markerEdit = marker }, enabled = !state.running && !state.stopping) {
                        Text(if (marker.content.isBlank()) "메모 추가" else "메모 수정")
                    }
                    Note(when {
                        seconds > record.audioSamples / 16000 -> "녹음 범위 밖 · 위치 미확인"
                        marker.timeBasis == "received_contiguous_opus" -> "수신된 연속 음성 기준 · 추정 위치"
                        marker.timeBasis == "glasses_status_time_extrapolated" -> "안경 보고 시간 보정 · 추정 위치"
                        else -> "안경 보고 시간 기준"
                    })
                }
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        item { FollowUpSection(model, record) }
        if (ordinaryDerived.isNotEmpty()) item { SectionLabel("연결된 분석 및 메모") }
        items(ordinaryDerived, key = { "derived:${it.id}" }) { derived ->
            OpticalPanel {
                val userMemo = derived.kind == "note" && derived.agent == "phone-user"
                Text(when { userMemo -> "내 메모"; derived.kind == "analysis" -> "분석"; derived.kind == "tags" -> "태그"; else -> "추가 메모" },
                    style = MaterialTheme.typography.titleSmall)
                if (derived.text.isNotBlank()) Text(derived.text)
                if (derived.tags.isNotEmpty()) Note(derived.tags.joinToString(" · "))
                if (derived.stale || derived.sourceRevision != record.revision)
                    Note(if (userMemo) "원본 기록이 변경되었습니다. 메모를 다시 검토하세요." else "출처가 수정되어 원래 Agent가 새로 고쳐야 함")
                if (userMemo) TextButton(onClick = { memoEdit = record.revision to derived }, enabled = canMemo) { Text("메모 수정") }
            }
        }
        if (record.speakerSamples.isNotEmpty()) item {
            SectionLabel("수집된 목소리 · 탭하여 이름 지정")
            record.speakerSamples.forEach { (label, samples) ->
                val segment = record.segments.firstOrNull { it.speaker == label }
                    ?: SpeechSegment("voice:$label", 0, 0, "이번 세션에서 자동 추출: ${samples.size}개 음성 특징", speaker = label, personId = record.speakerPeople[label])
                TextButton(onClick = { speakerEdit = segment }) {
                    Text("화자 ${KoreanLanguage.speakerLabel(label)} · ${state.people.firstOrNull { it.id == segment.personId }?.name ?: "라벨 대기"} · ${samples.size}개 샘플")
                }
            }
        }
        if (record.memories.isNotEmpty() || memoryNotice.isNotBlank()) item {
            SectionLabel("출처가 있는 기억")
            if (memoryNotice.isNotBlank()) Note(memoryNotice)
        }
        items(record.memories, key = { it.id }) { memory ->
            var sourcesExpanded by rememberSaveable(record.id, memory.id) { mutableStateOf(false) }
            val sources = memory.sourceIds.mapNotNull { id -> record.segments.firstOrNull { it.id == id } }
            Column {
                OpticalArchiveEntry(onClick = { memoryNotice = ""; memoryEdit = record.revision to memory }) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${memory.subject} · ${KoreanLanguage.memoryKind(memory.kind)}", style = MaterialTheme.typography.titleSmall)
                        Text(memory.text, style = opticalReadingStyle())
                        memory.userCorrectionRevision?.let { revision ->
                            Note(if (revision == record.revision) "사용자 정정" else "사용자 정정 · 원문 변경 확인 필요")
                        }
                        if (sources.size < memory.sourceIds.size)
                            OpticalStateLine("일부 원문 누락 · ${sources.size}/${memory.sourceIds.size}", OpticalStatusTone.ACTION)
                    }
                }
                if (sources.isNotEmpty()) {
                    TextButton(onClick = { sourcesExpanded = !sourcesExpanded }) {
                        Text(if (sourcesExpanded) "연결 원문 접기" else "연결 원문 ${sources.size}개")
                    }
                    if (sourcesExpanded) Column(Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        sources.forEach { source -> Note("원문: ${source.text}") }
                    }
                } else Note("연결 원문 0/${memory.sourceIds.size}개")
            }
        }
        item {
            SectionLabel("원문 타임라인")
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(filter == null, { filter = null }, label = { Text("전체") })
                record.segments.map { it.speaker }.distinct().forEach { name ->
                    FilterChip(filter == name, { filter = name }, label = { Text(KoreanLanguage.speakerLabel(name)) })
                }
            }
        }
        record.segments.filter { filter == null || it.speaker == filter }.groupBy { localDate(record.timeOf(it)) }.forEach { (day, segments) ->
            item(key = "timeline:$day") { SectionLabel("${day.monthValue}월 ${day.dayOfMonth}일") }
            items(segments, key = { it.id }) { segment ->
                SpeechRow(segment, state.people, record) { speakerEdit = segment }
            }
        }
    }
    memoEdit?.let { (sourceRevision, previous) ->
        var draft by remember(record.id, sourceRevision, previous?.id, previous?.revision) { mutableStateOf(previous?.text.orEmpty()) }
        var saving by remember { mutableStateOf(false) }
        var failure by remember { mutableStateOf("") }
        val changed = record.revision != sourceRevision ||
            (previous != null && record.derived.singleOrNull { it.id == previous.id } != previous)
        OpticalDecisionDialog(onDismissRequest = { if (!saving) memoEdit = null },
            title = { Text(if (previous == null) "메모 추가" else "메모 수정") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OpticalOutlinedField(value = draft, onValueChange = { draft = it; failure = "" },
                        label = "메모", modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 8, enabled = !saving,
                        errorText = if (draft.trim().length > 2000) "2000자 이하로 입력하세요." else null)
                    Note("AI에 질문하지 않고 이 기록에 저장합니다. 기존 기록 동기화가 켜져 있으면 메모도 동기화됩니다.")
                    if (changed) Note("원본 또는 메모가 변경되었습니다. 현재 내용을 다시 열어 확인하세요.")
                    if (failure.isNotBlank()) Text(failure, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                OpticalDialogConfirm(onClick = {
                    saving = true
                    try {
                        model.service().conversations.saveUserMemo(record.id, sourceRevision, previous, draft) { result ->
                            saving = false
                            result.fold(onSuccess = { memoNotice = "메모 저장 완료"; memoEdit = null },
                                onFailure = { failure = it.message ?: "메모 저장 실패" })
                        }
                    } catch (error: Exception) { saving = false; failure = error.message ?: "메모 저장 실패" }
                }, enabled = canMemo && !saving && !changed && draft.trim().length in 1..2000) {
                    Text(if (saving) "저장 중…" else "저장")
                }
            }, dismissButton = { OpticalDialogDismiss(onClick = { if (!saving) memoEdit = null }) { Text("취소") } })
    }
    markerEdit?.let { marker ->
        var text by remember(marker.id) { mutableStateOf(marker.content) }
        OpticalDecisionDialog(onDismissRequest = { markerEdit = null }, title = { Text("마커 메모") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(text, { text = it.take(MarkerNote.MAX_CHARS) }, Modifier.fillMaxWidth(),
                    label = { Text("이 지점에 대한 메모") }, shape = OpticalControlShape)
                Note("메모는 해당 마커 시점에 연결되며 AI 요약에 함께 전달됩니다. 저장 후 요약을 다시 정리해야 합니다.")
            }
        }, confirmButton = { OpticalDialogConfirm(onClick = {
            model.service().conversations.noteMarker(record.id, marker.id, text); markerEdit = null
        }) { Text("저장") } }, dismissButton = { OpticalDialogDismiss(onClick = { markerEdit = null }) { Text("취소") } })
    }
    speakerEdit?.let { segment -> SpeakerBindingDialog(model, record, segment, actions) { speakerEdit = null } }
    memoryEdit?.let { (sourceRevision, memory) ->
        var subject by remember(record.id, sourceRevision, memory) { mutableStateOf(memory.subject) }
        var text by remember(record.id, sourceRevision, memory) { mutableStateOf(memory.text) }
        var saving by remember(record.id, sourceRevision, memory) { mutableStateOf(false) }
        var failure by remember(record.id, sourceRevision, memory) { mutableStateOf("") }
        val changed = record.revision != sourceRevision ||
            record.memories.singleOrNull { it.id == memory.id } != memory
        OpticalDecisionDialog(onDismissRequest = { if (!saving) memoryEdit = null }, title = { Text("기억 귀속 수정") }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(subject, { subject = it; failure = "" }, Modifier.fillMaxWidth(), enabled = !saving,
                    label = { Text("이 일은 누구에 대한 것인가") }, shape = OpticalControlShape)
                OutlinedTextField(text, { text = it; failure = "" }, Modifier.fillMaxWidth(), enabled = !saving,
                    label = { Text("기억 내용") }, shape = OpticalControlShape)
                Note("화자와 원문 출처는 유지됩니다. 저장 후 요약을 다시 정리해야 합니다.")
                if (changed) Note("원본 또는 기억이 변경되었습니다. 현재 내용을 다시 열어 확인하세요.")
                if (failure.isNotBlank()) Text(failure, color = MaterialTheme.colorScheme.error)
            }
        }, confirmButton = { OpticalDialogConfirm(onClick = {
            saving = true
            try {
                model.service().conversations.correctMemory(record.id, sourceRevision, memory, subject.trim(), text.trim()) { result ->
                    saving = false
                    result.fold(onSuccess = { memoryNotice = "기억 수정 저장 완료"; memoryEdit = null },
                        onFailure = { failure = it.message ?: "기억 수정 저장 실패" })
                }
            } catch (error: Exception) { saving = false; failure = error.message ?: "기억 수정 저장 실패" }
        }, enabled = model.state.available && !saving && !changed && subject.isNotBlank() && text.isNotBlank()) {
            Text(if (saving) "저장 중…" else "수정 저장")
        } }, dismissButton = { OpticalDialogDismiss(onClick = { if (!saving) memoryEdit = null }) { Text("취소") } })
    }
}

@Composable
private fun SpeakerBindingDialog(model: AppModel, record: ConversationRecord, segment: SpeechSegment, actions: UiActions, dismiss: () -> Unit) {
    val people = model.state.conversation.people
    var history by remember { mutableStateOf(false) }
    if (history) {
        HistoricalSpeakerDialog(model, segment.personId, record.id, segment.id, dismiss = dismiss)
        return
    }
    var personId by remember { mutableStateOf(segment.personId ?: record.speakerPeople[segment.speaker]) }
    var name by remember { mutableStateOf("") }
    var all by remember { mutableStateOf(segment.speaker != "未知") }
    var rememberVoice by remember { mutableStateOf(record.speakerSamples[segment.speaker]?.isNotEmpty() == true) }
    val picked = model.selectedContact
    LaunchedEffect(picked) { if (picked != null) { name = picked.name; personId = null } }
    OpticalDecisionDialog(onDismissRequest = dismiss, title = { Text("화자 ${KoreanLanguage.speakerLabel(segment.speaker)}") }, text = {
        Column(Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(segment.text, style = MaterialTheme.typography.bodyLarge)
            UiDetails("발화 상세 · 식별 근거", speechEvidence(segment, people))
            TextButton(onClick = { history = true }) { Text("과거 발화를 선택해 일괄 수정") }
            OpticalCheckRow(checked = all, enabled = segment.speaker != "未知", onCheckedChange = { all = it }) {
                Text("이번 기록의 같은 화자에게 적용")
            }
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                people.forEach { person ->
                    OpticalRadioRow(selected = personId == person.id, onClick = { personId = person.id }, label = person.name)
                }
            }
            OutlinedTextField(name, { name = it; personId = null }, Modifier.fillMaxWidth(),
                label = { Text("또는 새 인물 이름") }, shape = OpticalControlShape)
            TextButton(onClick = { model.selectedContact = null; actions.contact() }) { Text("연락처에서 선택") }
            OpticalCheckRow(checked = rememberVoice, enabled = all && record.speakerSamples[segment.speaker]?.isNotEmpty() == true,
                onCheckedChange = { rememberVoice = it }) {
                Text("이 목소리를 기억해 다음에 식별")
            }
            Note("자동 수집됨: ${record.speakerSamples[segment.speaker].orEmpty().size}개 음성 지문. 체크하면 이름 붙인 목소리가 다음 세션 매칭에 사용되고, 끄면 이번 라벨만 변경됩니다. 유사도는 목소리 비교 점수입니다.")
        }
    }, confirmButton = { OpticalDialogConfirm(onClick = {
        val person = people.firstOrNull { it.id == personId } ?: VoicePerson(name = name.trim(), contactUri = picked?.uri)
        if (all) model.service().conversations.bind(record.id, segment.speaker, person, rememberVoice)
        else {
            model.service().conversations.correctSpeaker(record.id, setOf(segment.id), person.id, person)
        }
        model.selectedContact = null; dismiss()
    }, enabled = personId != null || name.isNotBlank()) { Text("저장") } }, dismissButton = {
        OpticalDialogDismiss(onClick = { model.selectedContact = null; dismiss() }) { Text("취소") }
    })
}

private fun formatOffset(milliseconds: Long): String = "%02d:%02d".format(milliseconds / 60000, milliseconds / 1000 % 60)

private fun localDate(time: Long): LocalDate = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate()
private fun calendarRecordEnd(record: ConversationRecord, now: Long): Long = record.endedAt
    ?: if (record.audioPending) now else record.segments.maxOfOrNull { record.endTimeOf(it) } ?: record.createdAt
internal fun calendarRecordDays(record: ConversationRecord, begin: Long, end: Long, now: Long): List<LocalDate> {
    val start = record.createdAt.coerceAtLeast(begin)
    val until = calendarRecordEnd(record, now).coerceAtMost(end)
    if (until <= start) return emptyList()
    val lastDay = localDate(until - 1)
    return generateSequence(localDate(start)) { day -> day.plusDays(1).takeIf { it <= lastDay } }.toList()
}
/** An untrusted/legacy summary day is not a reason to fail the whole archive. */
internal fun archiveSummaryDay(day: String): LocalDate? = try {
    LocalDate.parse(day)
} catch (_: DateTimeParseException) {
    null
}
/** Count only records that have a visible day row, once across the entire period. */
internal fun archiveVisibleRecordCount(recordsByDay: Map<LocalDate, List<ConversationRecord>>): Int =
    recordsByDay.values.asSequence().flatten().map { it.id }.distinct().count()

private fun timePeriod(time: Long): String = when (Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).hour) {
    in 0..5 -> "새벽 00:00–06:00"
    in 6..11 -> "오전 06:00–12:00"
    in 12..17 -> "오후 12:00–18:00"
    else -> "저녁 18:00–24:00"
}
private fun recordTime(record: ConversationRecord): String {
    val format = SimpleDateFormat("M월 d일 HH:mm", Locale.KOREA)
    return format.format(Date(record.createdAt)) + " → " + (record.endedAt?.let { format.format(Date(it)) } ?: "종료 시각 미기록")
}

/** Select exact historical turns before changing identity; original ASR and audio remain intact. */
@Composable
internal fun HistoricalSpeakerDialog(
    model: AppModel, personId: String?, initialRecordId: String? = null, initialSegmentId: String? = null,
    split: Boolean = false, dismiss: () -> Unit,
) {
    val state = model.state.conversation
    val rows = state.records.map { record -> record to record.segments.filter { segment ->
        if (personId != null) segment.personId == personId else initialRecordId == null || record.id == initialRecordId
    } }.filter { it.second.isNotEmpty() }.sortedByDescending { it.first.createdAt }
    val selection = remember(personId, initialRecordId, initialSegmentId, split) {
        mutableStateMapOf<String, Set<String>>().apply {
            if (initialRecordId != null && initialSegmentId != null) put(initialRecordId, setOf(initialSegmentId))
        }
    }
    var expanded by remember { mutableStateOf(setOfNotNull(initialRecordId)) }
    var targetId by remember { mutableStateOf(personId) }
    var name by remember { mutableStateOf("") }
    val selected = selection.filterValues { it.isNotEmpty() }
    val count = selected.values.sumOf { it.size }
    OpticalDecisionDialog(onDismissRequest = dismiss, title = { Text(if (split) "인물의 과거 발화 분리" else "과거 인물 귀속 일괄 수정") }, text = {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp).imePadding(),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item(key = "selection-summary") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("선택 범위", style = MaterialTheme.typography.labelLarge)
                    Text("기록 ${selected.size}개 · 발화 ${count}개", style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"))
                    Note("관련 요약과 Agent 결과는 새로 고침 필요로 표시되며 원문과 오디오는 유지됩니다.")
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text("1. 수정할 인물", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
                    if (split) OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("분리할 새 인물 이름") }, shape = OpticalControlShape)
                    else {
                        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            OpticalRadioRow(selected = targetId == null, onClick = { targetId = null }, label = "알 수 없는 화자")
                            state.people.filter { it.mergedInto == null }.forEach { person ->
                                OpticalRadioRow(selected = targetId == person.id, onClick = { targetId = person.id }, label = person.name)
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text("2. 수정할 발화", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
                    Note("기록 전체를 선택하거나 펼쳐서 개별 발화를 고르세요.")
                    if (rows.isEmpty()) Note("수정할 수 있는 연결 발화가 없습니다.")
                }
            }
            rows.forEach { (record, turns) ->
                item(key = "record:${record.id}") {
                    val ids = turns.map { it.id }.toSet()
                    val chosen = selection[record.id].orEmpty()
                    val allChosen = ids.isNotEmpty() && chosen.containsAll(ids)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        OpticalCheckRow(checked = allChosen, onCheckedChange = { checked ->
                            selection[record.id] = if (checked) ids else emptySet()
                        }) {
                            Text(record.title, style = MaterialTheme.typography.titleSmall)
                            Text(if (allChosen) "전체 선택 · ${turns.size}개" else if (chosen.isNotEmpty()) "일부 선택 · ${chosen.size}/${turns.size}개" else "선택 없음 · ${turns.size}개",
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                color = if (chosen.isNotEmpty()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                            Note(recordTime(record))
                        }
                        TextButton(onClick = { expanded = if (record.id in expanded) expanded - record.id else expanded + record.id },
                            modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape) {
                            Text(if (record.id in expanded) "발화 접기" else "발화 고르기")
                        }
                    }
                }
                if (record.id in expanded) {
                    items(turns, key = { turn -> "turn:${record.id}:${turn.id}" }) { turn ->
                        OpticalCheckRow(checked = turn.id in selection[record.id].orEmpty(), onCheckedChange = { checked ->
                            val old = selection[record.id].orEmpty()
                            selection[record.id] = if (checked) old + turn.id else old - turn.id
                        }) {
                            Text(formatOffset(turn.beginMS), style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"))
                            Text(turn.text)
                        }
                    }
                }
            }
        }
    }, confirmButton = { OpticalDialogConfirm(onClick = {
        model.attempt {
            if (split) model.service().conversations.splitPerson(requireNotNull(personId), name.trim(), selected)
            else model.service().conversations.correctSpeakers(selected, targetId)
        }
        dismiss()
    }, enabled = count > 0 && (!split || name.isNotBlank())) { Text("${count}개 ${if (split) "분리" else "수정"} 확인") } },
        dismissButton = { OpticalDialogDismiss(onClick = dismiss) { Text("취소") } })
}


/** A context note belongs to the live record, never to saved memory or a later session. */
@Composable
private fun ReplyCoachContextEditor(model: AppModel, recordId: String) {
    // Re-read the authoritative service after any explicit apply, even if the
    // live record's published state did not otherwise change.
    var refresh by remember(recordId) { mutableIntStateOf(0) }
    val active = remember(recordId, refresh, model.state, model.config) {
        runCatching { model.service().replyCoachContextFor(recordId) }.getOrDefault("")
    }
    var draft by remember(recordId, active) { mutableStateOf(active) }
    val valid = remember(draft) { runCatching { ReplyCoachPolicy.validateContext(draft) }.isSuccess }
    SectionLabel("이번 대화의 상황 메모")
    OutlinedTextField(draft, { draft = it }, modifier = Modifier.fillMaxWidth(),
        label = { Text("회의 목표·합의 범위 등") }, minLines = 2, maxLines = 4,
        isError = !valid, supportingText = { Text("${draft.length}/${ReplyCoachPolicy.CONTEXT_MAX_CHARS}자") },
        shape = OpticalControlShape)
    Note("적용하면 이후 응답 제안 요청에 현재 선택한 AI로 메모를 보냅니다. 다른 모델로 자동 전환하지 않습니다. 메모 자체는 앱에 저장하지 않지만 AI 서비스가 처리하며 생성된 응답 제안은 기존 기록 정책에 따라 남을 수 있습니다. 민감정보는 입력하지 마세요.")
    ToolButton(onClick = {
        model.attempt {
            model.service().setReplyCoachContext(recordId, draft)
            refresh++
            model.notice = if (draft.isBlank()) "상황 메모 해제" else "이번 대화에 상황 메모 적용"
        }
    }, enabled = valid && draft.trim() != active, modifier = Modifier.fillMaxWidth()) {
        Text(if (draft.isBlank()) "상황 메모 해제" else "이번 대화에 적용")
    }
}


@Composable
private fun ReplyCoachChoicePanel(model: AppModel, recordId: String) {
    val view = model.replyCoachChoice?.takeIf { it.recordId == recordId } ?: return
    SectionLabel("응답 초안 선택")
    val cardId = view.cardId
    if (cardId != null) {
        for (option in view.options) {
            ToolOutlinedButton(onClick = { model.attempt {
                model.service().selectReplyCoachOption(recordId, cardId, option.key)
            } }, enabled = view.selected == null, modifier = Modifier.fillMaxWidth()) {
                Text(option.key + ": " + option.text)
            }
        }
        Note("직접 선택한 초안은 60초 내 다음 응답 제안 한 번에 현재 선택한 AI로 전달됩니다. 다른 모델로 자동 전환하지 않고, 발화나 합의로 간주하지 않으며 음성 출력·업무 실행을 하지 않습니다.")
    }
    view.selected?.let { Note("직접 선택: $it") }
    view.observed?.let { Note("채널 1 전사 문구 일치: $it · 실제 화자·선택 여부 미확인") }
    Note("자동 문구 일치는 화면에서만 확인합니다. 현재 대화에만 표시되며 원본 전사·화자·저장 기록을 변경하지 않습니다.")
}
