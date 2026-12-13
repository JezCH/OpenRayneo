// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Local search first; only explicitly checked excerpts travel with a single question. */
@Composable
internal fun MemoryQuestionDialog(model: AppModel, initialQuestion: String, autoSuggest: Boolean = false, dismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var question by remember { mutableStateOf(initialQuestion.take(2000)) }
    var result by remember { mutableStateOf<MemoryReferencePolicy.Result?>(null) }
    var selected by remember { mutableStateOf(setOf<Int>()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var consent by remember { mutableStateOf<MemoryConsentPolicy.Consent?>(null) }
    var suggested by remember { mutableStateOf(autoSuggest) }
    var topicExpanded by remember { mutableStateOf(false) }
    val context = LocalContext.current.applicationContext
    val topics = remember(context) { runCatching { TopicStore(context).read() } }
    val profile = remember(context) { runCatching { AboutYouPolicy.shareableFields(AboutYouStore(context).read()) } }
    var topicId by remember { mutableStateOf<String?>(null) }
    var profileKeys by remember { mutableStateOf(setOf<String>()) }
    val pickedProfile = profile.getOrDefault(emptyMap()).filterKeys { it in profileKeys }
    val config = model.config
    val target = remember(config, model.subscriptionInfo, model.subscriptionBusy, model.state.available, model.state.agentServer) {
        if (model.state.available && !model.subscriptionBusy) runCatching { model.service().memoryConsentTarget() }.getOrNull() else null
    }
    val days = config.optString("memorySuggestionDays").toIntOrNull()?.takeIf { it in AutomaticMemoryPolicy.days } ?: 30
    val limit = config.optString("memorySuggestionLimit").toIntOrNull()?.takeIf { it in AutomaticMemoryPolicy.limits } ?: 3
    fun suggest() {
        busy = true; error = ""; result = null; selected = emptySet(); consent = null; suggested = true; topicExpanded = false
        try {
            model.service().suggestQuestionMemory(question, topicId) { value ->
                busy = false
                value.fold({ result = it }, { error = "기억 추천 실패 · 직접 검색할 수 있습니다" })
            }
        } catch (_: Exception) { busy = false; error = "기억 추천을 시작하지 못했습니다" }
    }
    LaunchedEffect(autoSuggest) { if (autoSuggest && question.isNotBlank()) suggest() }
    val current = result
    val hits = current?.hits.orEmpty()
    val chosen = MemoryReferencePolicy.Result(hits.filterIndexed { index, _ -> index in selected }, false)
    val anchor = selected.singleOrNull()?.let { hits.getOrNull(it) }
    val expansionTopic = topicId
    val confirmed = consent?.target == target && consent != null && target != null
    val enabled = !busy && model.state.available && !model.state.phoneRunning && !model.state.migration.busy && model.aiReady
    AlertDialog(onDismissRequest = dismiss, title = { Text("기억을 참고한 질문") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("이번 질문", style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { heading() })
                Text(target?.label ?: "연결 대상 확인 필요", style = MaterialTheme.typography.titleSmall)
                Note("전송 대상 · " + selectedAiStatus(model).label)
                OutlinedTextField(question, { question = it.take(2000); consent = null; if (suggested) { result = null; selected = emptySet() } }, Modifier.fillMaxWidth(),
                    label = { Text("AI에게 할 질문") }, enabled = !busy, minLines = 2, maxLines = 5)
                if (autoSuggest) {
                    TextButton(enabled = enabled && question.isNotBlank(), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = {
                        model.phoneDraft = question
                        model.send(AnswerSource.MOBILE_AGENT)
                        dismiss()
                    }) { Text("이번 수동 첨부 없이 일반 AI로 보내기") }
                    Note("일반 질문의 자동 기억 참조·대화 이어가기 설정은 별도로 적용될 수 있습니다.")
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text("참조할 기억", style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { heading() })
                Note("과거 기록을 휴대폰에서 먼저 검색합니다. 선택한 전사 일부와 질문만 연결된 AI로 전송합니다. 일반 AI 작업과 달리 도구를 사용하지 않습니다.")
                Note("자동 추천: 최근 ${days}일 · 최대 ${limit}개 · 기기 내 키워드 검색")
                if (topics.isFailure) Note("주제 목록을 읽지 못했습니다. 전체 기록 검색만 가능합니다.")
                if (topics.getOrDefault(emptyList()).isNotEmpty()) {
                    Text("검색할 주제", style = MaterialTheme.typography.labelMedium)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        (listOf(null to "전체") + topics.getOrDefault(emptyList()).map { it.id to it.title }).forEach { (id, title) ->
                            FilterChip(selected = topicId == id, onClick = {
                                topicId = id; result = null; selected = emptySet(); consent = null; topicExpanded = false
                            }, label = { Text(title) }, enabled = !busy)
                        }
                    }
                    Note("선택한 주제의 기록만 검색합니다. 주제 이름은 전송하지 않습니다.")
                }
                ToolOutlinedButton(onClick = { suggest() }, enabled = !busy && question.isNotBlank() && !model.state.migration.busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("질문에 맞는 기억 추천") }
                OutlinedTextField(query, { query = it.take(160); result = null; selected = emptySet(); consent = null; error = ""; topicExpanded = false },
                    Modifier.fillMaxWidth(), enabled = !busy, singleLine = true, label = { Text("기억 검색어") })
                ToolOutlinedButton(onClick = {
                    busy = true; error = ""; result = null; selected = emptySet(); consent = null; suggested = false; topicExpanded = false
                    try {
                        model.service().searchQuestionMemory(query, topicId) { value ->
                            busy = false
                            value.fold({ result = it }, { error = "기록 검색 실패 · 검색어를 확인하세요" })
                        }
                    } catch (_: Exception) { busy = false; error = "기록 검색을 시작하지 못했습니다" }
                }, enabled = !busy && query.isNotBlank() && !model.state.migration.busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("관련 기록 검색") }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                if (current != null && hits.isEmpty()) Note("일치하는 전사 없음")
                if (hits.isNotEmpty()) Text("검색 후보 ${hits.size}개 · 선택 ${selected.size}개", style = MaterialTheme.typography.titleSmall)
                hits.forEachIndexed { index, hit ->
                    OpticalCheckRow(checked = index in selected, enabled = !busy, onCheckedChange = { checked ->
                        selected = if (checked) selected + index else selected - index
                        consent = null
                    }) {
                        Text(java.text.SimpleDateFormat("yyyy.MM.dd HH:mm", java.util.Locale.KOREA).format(java.util.Date(hit.source.start)),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(hit.excerpt, style = MaterialTheme.typography.bodyLarge)
                        if (hit.clipped) Note("원문 일부 · 전체 발화가 아닙니다.")
                        Note(if (hit.personLink != null) "같은 화자 ID · " + (if (hit.score > 0) "검색어 일치" else "연결만 일치") + " · 인물과 내용은 원문 확인"
                            else if (hit.topicLink != null) "같은 주제 · " + (if (hit.score > 0) "검색어 일치" else "연결만 일치") + " · 내용은 원문 확인"
                            else if (topicExpanded) "기준 기록" else "관련 후보 · 선택하기 전에 원문을 확인하세요")
                        Note(if (hit.source.incomplete || hit.source.mixed || !hit.source.stable) "전사 또는 화자 정보가 불확실할 수 있음" else "원본 전사 · 사실 여부는 별도 확인")
                    }
                    HorizontalDivider()
                }
                if (topicExpanded && hits.none { it.topicLink != null || it.personLink != null })
                    Note("연결된 다른 기록이 없습니다.")
                if (!suggested && anchor != null && anchor.topicLink == null && anchor.personLink == null &&
                    anchor.source.stable && !anchor.source.mixed && !anchor.source.incomplete &&
                    (expansionTopic != null || MemoryTopicLinks.personEligible(anchor.source))) {
                    ToolOutlinedButton(onClick = {
                        busy = true; error = ""; consent = null
                        try {
                            model.service().expandQuestionMemory(anchor, query, expansionTopic) { value ->
                                busy = false
                                value.fold({ found ->
                                    result = found; selected = setOf(0); topicExpanded = true
                                }, { error = "연결 기록을 찾지 못했습니다. 기준 기록을 다시 검색하세요" })
                            }
                        } catch (_: Exception) { busy = false; error = "기록 연결을 확인할 수 없습니다. 다시 검색하세요" }
                    }, enabled = !busy && !model.state.migration.busy && model.state.available,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(if (expansionTopic == null) "같은 화자의 다른 기록 찾기" else "같은 주제의 다른 기록 찾기") }
                    Note(if (expansionTopic == null) "기존 날짜 범위의 등록된 화자 연결만 찾습니다. 새 후보는 직접 선택하세요."
                        else "기준 기록 1개를 유지하고, 기존 날짜 범위에서 검색어가 없는 연결 기록도 찾습니다. 새 후보는 직접 선택하세요.")
                }
                if (current?.more == true) Note(if (topicExpanded) "연결 기록이 더 있습니다. 날짜 범위를 좁혀 다시 검색하세요."
                    else "추가 결과가 있습니다. 검색어를 구체화하면 더 정확히 선택할 수 있습니다.")
                if (profile.isFailure) Note("개인화 정보를 읽지 못했습니다. 첨부하지 않습니다.")
                if (profile.getOrDefault(emptyMap()).isNotEmpty()) {
                    Text("나에 대해 · 이번 질문에만 첨부", style = MaterialTheme.typography.labelMedium)
                    profile.getOrDefault(emptyMap()).forEach { (key, value) ->
                        OpticalCheckRow(checked = key in profileKeys, enabled = !busy, onCheckedChange = { checked ->
                            profileKeys = if (checked) profileKeys + key else profileKeys - key
                            consent = null
                        }) {
                            Text(when (key) { "about" -> "소개"; "interests" -> "관심 주제"; else -> "답변 선호" }, style = MaterialTheme.typography.titleSmall)
                            Text(value, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                if (selected.isNotEmpty() || pickedProfile.isNotEmpty()) {
                    OpticalPanel {
                        Text("전송 전 확인", style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.semantics { heading() })
                        Text("전사 ${selected.size}개 · 개인화 ${pickedProfile.size}개", style = MaterialTheme.typography.titleSmall)
                        Note("선택한 AI의 이용량 또는 비용이 발생할 수 있습니다. 기억 첨부는 다른 저장된 모델로 자동 전환하지 않습니다. 휴대폰 일반 대화 목록에는 남기지 않지만 연결 서비스의 기록 정책은 별도입니다.")
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        OpticalCheckRow(checked = confirmed, enabled = enabled && target != null && question.isNotBlank(), onCheckedChange = { checked ->
                            consent = null
                            if (checked && target != null) model.attempt {
                                consent = model.service().prepareMemoryConsent(question.trim(), chosen, pickedProfile, topicId, target)
                            }
                        }) {
                            Text("이번 질문과 선택한 자료 전송에 동의", style = MaterialTheme.typography.titleSmall)
                            Note("선택한 자료 및 질문을 " + (target?.label ?: "확인되지 않은 대상") + "에만 보내는 데 동의합니다.")
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = enabled && confirmed && (selected.isNotEmpty() || pickedProfile.isNotEmpty()) && question.isNotBlank(),
                onClick = {
                    val approved = consent
                    if (approved != null && model.sendMemoryQuestion(question, chosen, pickedProfile, topicId, approved)) dismiss()
                    else consent = null
                }) { Text("선택한 기억으로 질문") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("취소") } })
}
