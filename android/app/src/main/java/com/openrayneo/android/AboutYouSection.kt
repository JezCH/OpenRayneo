// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AboutYouSection() {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { AboutYouStore(context) }
    val initial = remember(store) { runCatching { store.readSnapshot() } }
    SectionLabel("나에 대한 정보")
    Note("기기 내 암호화 저장")
    if (initial.isFailure) {
        OpticalStateLine("개인화 정보 읽기 오류", OpticalStatusTone.ERROR)
        Note("기존 정보는 덮어쓰지 않습니다.")
        return
    }
    var savedSnapshot by remember(store) { mutableStateOf(initial.getOrThrow()) }
    val saved = savedSnapshot.profile
    var draft by remember(store) { mutableStateOf(saved) }
    var status by remember(store) { mutableStateOf("") }
    var failed by remember(store) { mutableStateOf(false) }
    var confirmClear by remember(store) { mutableStateOf(false) }
    val limit = AboutYouPolicy.MAX_FIELD_LENGTH
    val valid = listOf(draft.about, draft.interests, draft.preferences).all { it.trim().length <= limit }
    OpticalPanel {
        OpticalStateLine(
            if (draft != saved) "저장되지 않은 변경" else if (saved.hasContent) "저장된 개인화 정보" else "개인화 정보 없음",
            if (draft != saved) OpticalStatusTone.ACTION else if (saved.hasContent) OpticalStatusTone.READY else OpticalStatusTone.NEUTRAL,
        )
        Note("저장된 Agent 읽기 허용: " + if (saved.shareWithAgent) "허용" else "허용 안 함")
        if (draft.shareWithAgent != saved.shareWithAgent)
            Note("읽기 권한 변경은 저장 후 적용됩니다.")
    }
    OpticalOutlinedField(draft.about, { draft = draft.copy(about = it); status = "" },
        label = "나에 대한 소개", modifier = Modifier.fillMaxWidth(),
        helperText = "${draft.about.trim().length}/$limit",
        errorText = if (draft.about.trim().length > limit) "최대 ${limit}자 · ${draft.about.trim().length}자 입력됨" else null)
    OpticalOutlinedField(draft.interests, { draft = draft.copy(interests = it); status = "" },
        label = "관심 주제 및 프로젝트", modifier = Modifier.fillMaxWidth(),
        helperText = "${draft.interests.trim().length}/$limit",
        errorText = if (draft.interests.trim().length > limit) "최대 ${limit}자 · ${draft.interests.trim().length}자 입력됨" else null)
    OpticalOutlinedField(draft.preferences, { draft = draft.copy(preferences = it); status = "" },
        label = "답변·업무 방식·교정 기준", modifier = Modifier.fillMaxWidth(),
        helperText = "${draft.preferences.trim().length}/$limit",
        errorText = if (draft.preferences.trim().length > limit) "최대 ${limit}자 · ${draft.preferences.trim().length}자 입력됨" else null)
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    SectionLabel("AI 읽기 권한")
    OpticalCheckRow(checked = draft.shareWithAgent, onCheckedChange = { draft = draft.copy(shareWithAgent = it); status = "" }) {
        Text("연결한 Agent가 개인화 정보를 필요할 때 읽도록 허용", style = MaterialTheme.typography.titleSmall)
        Note("저장한 내용에만 적용")
    }
    Note("초기값은 읽기 허용 안 함입니다. 허용해도 모든 발화에 자동 첨부하지 않습니다. 연결한 Agent가 읽으면 사용하는 모델에 전달될 수 있습니다. 업무 기밀이나 비밀번호는 입력하지 마세요. 아래 개인화 정보 저장 버튼을 눌러야 적용되며, 이미 전달된 정보는 철회되지 않습니다.")
    Note("자동 기억 참조를 사용 중이라면 수정한 항목은 다시 동의해야 자동 첨부됩니다. 기존 업무 승인 권한은 바뀌지 않습니다.")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ToolButton(onClick = {
            runCatching { store.saveIfCurrent(draft, savedSnapshot) }.fold({
                savedSnapshot = it; draft = it.profile; failed = false; status = "개인화 정보 저장 완료"
            }, { failed = true; status = "저장하지 못했습니다. 화면을 다시 열어 최신 정보를 확인하세요." })
        }, enabled = valid && draft != saved) { Text("개인화 정보 저장") }
        TextButton(onClick = { confirmClear = true }, enabled = saved.hasContent || draft.hasContent) { Text("정보 비우기") }
    }
    if (status.isNotBlank()) OpticalStateLine(status, if (failed) OpticalStatusTone.ERROR else OpticalStatusTone.READY)
    if (confirmClear) OpticalDecisionDialog(onDismissRequest = { confirmClear = false },
        title = { Text("개인화 정보를 비울까요?") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("직접 입력한 소개·관심 주제·선호를 지우고 Agent 읽기 허용을 끕니다. 기존 대화 기록과 별도 업무 기준은 유지됩니다.")
        } },
        confirmButton = { OpticalDialogConfirm(destructive = true, onClick = {
            runCatching { store.saveIfCurrent(AboutYouPolicy.Profile(), savedSnapshot) }.fold({
                savedSnapshot = it; draft = it.profile; failed = false; status = "개인화 정보를 비웠습니다."
            }, { failed = true; status = "개인화 정보를 비우지 못했습니다." })
            confirmClear = false
        }) { Text("비우기") } },
        dismissButton = { OpticalDialogDismiss(onClick = { confirmClear = false }) { Text("취소") } })
}

// Opened explicitly from the chat composer. Neither a model reply nor a draft is
// persisted automatically. Existing profile fields and the separate scope grant
// remain under the user's control.
@Composable
internal fun PreferenceCorrectionDialog(candidate: String, onDismiss: () -> Unit,
    onSaved: (AboutYouPolicy.Profile) -> Unit) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { AboutYouStore(context) }
    val loaded = remember(store) { runCatching { store.readSnapshot() } }
    if (loaded.isFailure) {
        OpticalDecisionDialog(onDismissRequest = onDismiss,
            title = { Text("교정 기준") },
            text = { Text("저장된 기준을 읽지 못했습니다. 기존 정보는 유지됩니다.") },
            confirmButton = { OpticalDialogConfirm(onClick = onDismiss) { Text("닫기") } },
            dismissButton = {})
        return
    }
    val original = loaded.getOrThrow()
    var rules by remember(original) { mutableStateOf(original.profile.preferences) }
    var share by remember(original) { mutableStateOf(original.profile.shareWithAgent) }
    var error by remember(original) { mutableStateOf("") }
    val limit = AboutYouPolicy.MAX_FIELD_LENGTH
    val appended = AboutYouPolicy.appendCorrection(rules, candidate)
    val next = original.profile.copy(preferences = rules, shareWithAgent = share)
    val valid = rules.trim().length <= limit
    OpticalDecisionDialog(onDismissRequest = onDismiss,
        title = { Text("교정 기준 저장") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (candidate.isNotBlank()) {
                    ToolOutlinedButton(onClick = {
                        if (appended == null) error = "입력문을 추가하면 저장 한도를 넘습니다. 필요한 기준만 직접 입력하세요."
                        else { rules = appended; error = "" }
                    }, enabled = appended != rules.trim()) { Text("현재 입력문 추가") }
                }
                OutlinedTextField(rules, { rules = it; error = "" }, Modifier.fillMaxWidth(),
                    label = { Text("확정된 기준") },
                    supportingText = { Text("${rules.trim().length}/$limit") },
                    isError = !valid, minLines = 3, maxLines = 7)
                Note("업무·조건·처리 방법을 구체적으로 적으세요. 예: 보고서 작성 시 금액은 원 단위로 표시. 일회성 요청과 기밀은 저장하지 마세요.")
                OpticalCheckRow(checked = share, onCheckedChange = { share = it; error = "" }) {
                    Text("연결 Agent에 개인화 정보 읽기 허용")
                    Note("교정 기준뿐 아니라 기존 소개와 관심 주제도 읽을 수 있습니다. 외부 모델에 전달될 수 있습니다.")
                }
                Note("이 화면은 로컬 저장만 수행합니다. 일반 질문 자동 첨부는 저장 후 별도로 동의하며 업무 실행 권한은 바뀌지 않습니다.")
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            OpticalDialogConfirm(enabled = valid && next != original.profile, onClick = {
                runCatching { store.saveIfCurrent(next, original) }.fold(
                    { onSaved(it.profile) },
                    { error = "저장하지 못했습니다. 화면을 다시 열어 최신 기준을 확인하세요." })
            }) { Text("기준 저장") }
        },
        dismissButton = { OpticalDialogDismiss(onClick = onDismiss) { Text("취소") } })
}

@Composable
internal fun ScopedRuleDialog(candidate: String, onDismiss: () -> Unit, onSaved: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { AboutYouStore(context) }
    val loaded = remember(store) { runCatching { store.readRules() } }
    if (loaded.isFailure) {
        OpticalDecisionDialog(onDismissRequest = onDismiss, title = { Text("업무별 기준") },
            text = { Text("업무 기준을 읽지 못했습니다. 기존 정보는 유지됩니다.") },
            confirmButton = { OpticalDialogConfirm(onClick = onDismiss) { Text("닫기") } }, dismissButton = {})
        return
    }
    val original = loaded.getOrThrow()
    var selected by remember { mutableStateOf<String?>(null) }
    var trigger by remember { mutableStateOf("") }
    var instruction by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var removing by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var importJson by remember { mutableStateOf("") }
    var imported by remember { mutableStateOf<ScopedRuleImport.Preview?>(null) }
    var importedName by remember { mutableStateOf("") }
    fun clearImport() {
        importing = false; importJson = ""; imported = null
    }
    val current = original.firstOrNull { it.id == selected }
    val valid = ScopedRulePolicy.validDraft(trigger, instruction)
    if (removing && current != null) {
        OpticalDecisionDialog(onDismissRequest = { removing = false }, title = { Text("업무 기준 삭제") },
            text = { Text(current.trigger + " 기준을 삭제합니다. 이후 자동 참조에서 제외됩니다.") },
            confirmButton = { OpticalDialogConfirm(destructive = true, onClick = {
                runCatching { store.removeRule(original, current.id) }.fold({ onSaved() }, {
                    removing = false; error = "삭제 실패 · 최신 기준을 다시 확인하세요"
                })
            }) { Text("삭제") } },
            dismissButton = { OpticalDialogDismiss(onClick = { removing = false }) { Text("취소") } })
        return
    }
    OpticalDecisionDialog(onDismissRequest = onDismiss, title = { Text("업무별 기준") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("저장된 기준 ${original.size}/${ScopedRulePolicy.MAX_RULES}", style = MaterialTheme.typography.labelMedium)
                OpticalRadioRow(selected = selected == null, label = "새 기준", onClick = {
                    selected = null; trigger = ""; instruction = ""; error = ""; importedName = ""; clearImport()
                })
                original.forEach { rule ->
                    OpticalRadioRow(selected = selected == rule.id, label = rule.trigger, onClick = {
                        selected = rule.id; trigger = rule.trigger; instruction = rule.instruction; error = ""; importedName = ""; clearImport()
                    })
                }
                if (selected == null && trigger.isBlank() && instruction.isBlank() && original.size < ScopedRulePolicy.MAX_RULES) {
                    ToolOutlinedButton(onClick = {
                        if (importing) clearImport() else { importing = true; error = "" }
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (importing) "가져오기 닫기" else "지침형 스킬 JSON 가져오기")
                    }
                    if (importing) {
                        OutlinedTextField(importJson, {
                            importJson = it.take(ScopedRuleImport.MAX_CHARS + 1); imported = null; error = ""
                        }, Modifier.fillMaxWidth(), label = { Text("스킬 JSON") },
                            visualTransformation = PasswordVisualTransformation(), minLines = 2, maxLines = 4)
                        ToolOutlinedButton(onClick = {
                            runCatching { ScopedRuleImport.parse(importJson) }.fold({
                                imported = it; importJson = ""; error = ""
                            }, { error = it.message ?: "스킬 설정 오류" })
                        }, enabled = importJson.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("가져올 지침 확인") }
                        imported?.let { preview ->
                            Text("가져올 수 있는 지침 ${preview.drafts.size}개 · 제외 ${preview.skipped}개",
                                style = MaterialTheme.typography.labelMedium)
                            preview.drafts.forEach { draft ->
                                ToolOutlinedButton(onClick = {
                                    if (selected == null && trigger.isBlank() && instruction.isBlank() &&
                                        imported?.drafts?.contains(draft) == true) {
                                        importedName = draft.name; instruction = draft.instruction
                                        clearImport(); error = ""
                                    }
                                }, modifier = Modifier.fillMaxWidth()) {
                                    Column {
                                        Text(draft.name)
                                        if (draft.description.isNotBlank()) Text(draft.description, style = MaterialTheme.typography.bodySmall)
                                        Text(draft.instruction, style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                            Note("비활성·외부 실행 설정은 제외됩니다. 하나를 선택한 뒤 적용 키워드를 직접 입력하세요.")
                        }
                    }
                }
                if (importedName.isNotBlank()) Note("가져온 지침: $importedName · 적용 키워드를 직접 지정하세요.")
                OutlinedTextField(trigger, { trigger = it; error = "" }, Modifier.fillMaxWidth(),
                    enabled = !importing, label = { Text("적용 키워드 (예: 보고서)") }, singleLine = true)
                if (candidate.isNotBlank()) ToolOutlinedButton(onClick = { instruction = candidate; error = ""; importedName = "" },
                    enabled = !importing) { Text("현재 입력문 사용") }
                OutlinedTextField(instruction, { instruction = it; error = "" }, Modifier.fillMaxWidth(),
                    enabled = !importing, label = { Text("처리 기준") }, minLines = 3, maxLines = 6,
                    supportingText = { Text("${instruction.trim().length}/${ScopedRulePolicy.MAX_INSTRUCTION}") },
                    isError = instruction.trim().length > ScopedRulePolicy.MAX_INSTRUCTION)
                Note("질문에 적용 키워드가 일치할 때만 참조합니다. 저장 후 외부 AI 전송에 별도 동의하세요. 업무 실행 권한은 변경되지 않습니다.")
                if (current != null) TextButton(onClick = { removing = true }) { Text("선택 기준 삭제") }
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { OpticalDialogConfirm(enabled = !importing && valid && (current != null || original.size < ScopedRulePolicy.MAX_RULES)
            && (current == null || current.trigger != trigger.trim() || current.instruction != instruction.trim()), onClick = {
            runCatching { store.editRule(original, selected, trigger, instruction) }.fold({ onSaved() }, {
                error = "저장 실패 · 중복 키워드, 저장 한도 또는 최신 기준을 확인하세요"
            })
        }) { Text("기준 저장") } },
        dismissButton = { OpticalDialogDismiss(onClick = onDismiss) { Text("취소") } })
}
