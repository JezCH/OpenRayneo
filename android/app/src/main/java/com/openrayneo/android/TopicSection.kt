// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.util.UUID

internal class TopicUiState(private val store: TopicStore) {
    var topics by mutableStateOf<List<TopicPolicy.Topic>>(emptyList())
        private set
    var ready by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
        private set
    init {
        runCatching { store.read() }.fold({
            topics = it; ready = true
        }, { error = "주제를 읽지 못했습니다. 기존 정보는 유지됩니다." })
    }
    fun update(change: (List<TopicPolicy.Topic>) -> List<TopicPolicy.Topic>): Boolean {
        if (!ready) return false
        return runCatching { store.update(change) }.fold({
            topics = it; error = ""; true
        }, {
            error = it.message ?: "주제를 저장하지 못했습니다"; false
        })
    }
}

@Composable
internal fun rememberTopicState(): TopicUiState {
    val context = LocalContext.current.applicationContext
    return remember(context) { TopicUiState(TopicStore(context)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TopicPanel(state: TopicUiState, selected: String?, select: (String?) -> Unit) {
    if (!state.ready) {
        SectionLabel("주제별 기록")
        Note(state.error)
        return
    }
    val current = state.topics.firstOrNull { it.id == selected }
    var edit by remember { mutableStateOf(false) }
    var editingId by remember { mutableStateOf<String?>(null) }
    var title by remember { mutableStateOf("") }
    var synonyms by remember { mutableStateOf("") }
    var topicQuery by remember { mutableStateOf("") }
    var delete by remember { mutableStateOf<TopicPolicy.Topic?>(null) }
    var choosing by remember { mutableStateOf(false) }
    // The selected scope must remain visible even with many saved topics.
    // The menu scrolls independently instead of pushing records below the viewport.
    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.weight(1f)) {
            ToolOutlinedButton(onClick = { topicQuery = ""; choosing = true }, modifier = Modifier.fillMaxWidth()) {
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text(current?.let { if (it.favourite) "★ ${it.title}" else it.title } ?: "날짜별 전체", modifier = Modifier.weight(1f))
                    Icon(Icons.Outlined.ArrowDropDown, "기록 주제 선택")
                }
            }
            DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false },
                modifier = Modifier.heightIn(max = 360.dp)) {
                DropdownMenuItem(text = { Text("날짜별 전체") },
                    onClick = { select(null); choosing = false })
                Box(Modifier.padding(horizontal = 8.dp)) {
                    OpticalSearchField(topicQuery, { topicQuery = it }, "주제 이름·별칭 검색")
                }
                val matches = TopicPolicy.displayOrder(state.topics).filter { TopicPolicy.matches(it, topicQuery) }
                if (matches.isEmpty()) DropdownMenuItem(text = { Text("일치하는 주제가 없습니다") }, onClick = {}, enabled = false)
                matches.forEach { topic ->
                    DropdownMenuItem(text = { Column {
                        Text(if (topic.favourite) "★ ${topic.title}" else topic.title)
                        if (topic.synonyms.isNotEmpty()) Text(topic.synonyms.joinToString(" · "), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    } },
                        onClick = { select(topic.id); choosing = false })
                }
            }
        }
        TextButton(onClick = { editingId = null; title = ""; synonyms = ""; edit = true },
            modifier = Modifier.heightIn(min = 48.dp),
            enabled = state.topics.size < TopicPolicy.MAX_TOPICS) { Text("새 주제") }
    }
    if (current != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = {
            state.update { TopicPolicy.setFavourite(it, current.id, !current.favourite) }
        }) { Text(if (current.favourite) "즐겨찾기 해제" else "즐겨찾기 추가") }
        TextButton(onClick = { editingId = current.id; title = current.title; synonyms = current.synonyms.joinToString("\n"); edit = true }) { Text("이름·별칭 변경") }
        TextButton(onClick = { delete = current }) { Text("주제 삭제") }
    }
    if (state.error.isNotBlank()) Note(state.error)
    if (edit) AlertDialog(onDismissRequest = { edit = false },
        title = { Text(if (editingId == null) "새 주제" else "주제 이름·별칭 변경") },
        text = {
            Column {
                UiDetails("주제 사용 방법", "한 기록을 여러 주제에 연결할 수 있습니다.")
                OutlinedTextField(title, { title = it }, label = { Text("주제 이름") }, singleLine = true)
                OutlinedTextField(synonyms, { synonyms = it }, label = { Text("별칭 (한 줄에 하나)") }, maxLines = 4,
                    supportingText = { Text("최대 16개 · 별칭으로도 주제를 찾을 수 있습니다") })
                if (state.error.isNotBlank()) Note(state.error)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val id = editingId ?: UUID.randomUUID().toString()
                val aliases = synonyms.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
                if (state.update { if (editingId == null) TopicPolicy.create(it, id, title, aliases) else TopicPolicy.edit(it, id, title, aliases) }) {
                    select(id); edit = false
                }
            }, enabled = title.trim().length in 1..TopicPolicy.MAX_TITLE) { Text("저장") }
        },
        dismissButton = { TextButton(onClick = { edit = false }) { Text("취소") } })
    delete?.let { topic ->
        AlertDialog(onDismissRequest = { delete = null },
            title = { Text("주제를 삭제할까요?") },
            text = { Text("'${topic.title}' 주제의 연결 ${topic.recordIds.size}개만 지웁니다. 원래 기록과 음성, 다른 주제는 유지됩니다.") },
            confirmButton = { TextButton(onClick = {
                if (state.update { TopicPolicy.remove(it, topic.id) }) { select(null); delete = null }
            }) { Text("주제 삭제") } },
            dismissButton = { TextButton(onClick = { delete = null }) { Text("취소") } })
    }
}

@Composable
internal fun TopicMembership(state: TopicUiState, recordId: String) {
    SectionLabel("연결된 주제")
    if (!state.ready) {
        Note(state.error)
        return
    }
    if (state.topics.isEmpty()) {
        Note("기록 목록에서 새 주제를 먼저 만들어 주세요.")
        return
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TopicPolicy.displayOrder(state.topics).forEach { topic ->
            val linked = recordId in topic.recordIds
            FilterChip(linked, { state.update { TopicPolicy.link(it, topic.id, recordId, !linked) } },
                label = { Text(if (topic.favourite) "★ ${topic.title}" else topic.title) })
        }
    }
    if (state.error.isNotBlank()) Note(state.error)
}
