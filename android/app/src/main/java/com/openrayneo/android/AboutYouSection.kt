// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AboutYouSection() {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { AboutYouStore(context) }
    val initial = remember(store) { runCatching { store.read() } }
    SectionLabel("나에 대한 정보")
    Note("기기 내 암호화 저장")
    if (initial.isFailure) {
        OpticalStateLine("개인화 정보 읽기 오류", OpticalStatusTone.ERROR)
        Note("기존 정보는 덮어쓰지 않습니다.")
        return
    }
    var saved by remember(store) { mutableStateOf(initial.getOrThrow()) }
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
        label = "답변 및 지원 방식 선호", modifier = Modifier.fillMaxWidth(),
        helperText = "${draft.preferences.trim().length}/$limit",
        errorText = if (draft.preferences.trim().length > limit) "최대 ${limit}자 · ${draft.preferences.trim().length}자 입력됨" else null)
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    SectionLabel("AI 읽기 권한")
    OpticalCheckRow(checked = draft.shareWithAgent, onCheckedChange = { draft = draft.copy(shareWithAgent = it); status = "" }) {
        Text("연결한 Agent가 개인화 정보를 필요할 때 읽도록 허용", style = MaterialTheme.typography.titleSmall)
        Note("저장한 내용에만 적용")
    }
    Note("초기값은 읽기 허용 안 함입니다. 허용해도 모든 발화에 자동 첨부하지 않습니다. 연결한 Agent가 읽으면 사용하는 모델에 전달될 수 있습니다. 업무 기밀이나 비밀번호는 입력하지 마세요. 아래 개인화 정보 저장 버튼을 눌러야 적용되며, 이미 전달된 정보는 철회되지 않습니다.")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ToolButton(onClick = {
            runCatching { store.save(draft); AboutYouPolicy.validated(draft) }.fold({
                saved = it; draft = it; failed = false; status = "개인화 정보 저장 완료"
            }, { failed = true; status = "저장하지 못했습니다." })
        }, enabled = valid && draft != saved) { Text("개인화 정보 저장") }
        TextButton(onClick = { confirmClear = true }, enabled = saved.hasContent || draft.hasContent) { Text("정보 비우기") }
    }
    if (status.isNotBlank()) OpticalStateLine(status, if (failed) OpticalStatusTone.ERROR else OpticalStatusTone.READY)
    if (confirmClear) OpticalDecisionDialog(onDismissRequest = { confirmClear = false },
        title = { Text("개인화 정보를 비울까요?") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("직접 입력한 소개·관심 주제·선호를 지우고 Agent 읽기 허용을 끕니다. 기존 대화 기록은 유지됩니다.")
        } },
        confirmButton = { OpticalDialogConfirm(destructive = true, onClick = {
            runCatching { store.save(AboutYouPolicy.Profile()) }.fold({
                saved = AboutYouPolicy.Profile(); draft = saved; failed = false; status = "개인화 정보를 비웠습니다."
            }, { failed = true; status = "개인화 정보를 비우지 못했습니다." })
            confirmClear = false
        }) { Text("비우기") } },
        dismissButton = { OpticalDialogDismiss(onClick = { confirmClear = false }) { Text("취소") } })
}
