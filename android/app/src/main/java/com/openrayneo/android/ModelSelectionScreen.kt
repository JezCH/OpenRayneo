// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private class PendingModelChoice(val profile: AiModelSelection.Profile, val modelIds: List<String>?,
                                 val expectedSettings: Pair<String, String>) {
    override fun toString() = "Pending model choice"
}

private class PendingProviderRemoval(val id: String, val label: String, val active: Boolean,
                                     val expectedSettings: Pair<String, String>) {
    override fun toString() = "Pending provider removal"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ModelSelectionScreen(model: AppModel) {
    val config = model.config
    val selected = AiModelSelection.selected(config)
    val profiles = AiModelSelection.profiles(config)
    var editId by remember { mutableStateOf<String?>(null) }
    var label by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var protocol by remember { mutableStateOf(AiModelSelection.ApiProtocol.CHAT) }
    var effort by remember { mutableStateOf(AiModelSelection.ReasoningEffort.DEFAULT) }
    var coachModel by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<PendingModelChoice?>(null) }
    var draftModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var editSettings by remember { mutableStateOf<Pair<String, String>?>(null) }
    fun choose(profile: AiModelSelection.Profile) {
        pending = PendingModelChoice(profile, null, AiModelSelection.settingsSnapshot(config))
    }
    var legacy by remember { mutableStateOf<Pair<String, String>?>(null) }
    var pauseSelection by remember { mutableStateOf<Pair<String, String>?>(null) }
    var removal by remember { mutableStateOf<PendingProviderRemoval?>(null) }
    fun remove(profile: AiModelSelection.Profile) {
        removal = PendingProviderRemoval(profile.id, profile.label, selected == profile.id,
            AiModelSelection.settingsSnapshot(config))
    }
    var revoke by remember { mutableStateOf(false) }
    // Browsing a connection category must not select a different model.
    var category by rememberSaveable {
        mutableStateOf(when (selected) {
            AiModelSelection.CHATGPT_PLAN -> "subscription"
            AiModelSelection.LEGACY, AiModelSelection.RAYNEO -> "compatibility"
            else -> "api"
        })
    }
    var showScope by rememberSaveable { mutableStateOf(false) }
    var showAccountModels by rememberSaveable { mutableStateOf(false) }
    fun edit(id: String) {
        val profile = profiles.firstOrNull { it.id == id }
        label = profile?.label ?: if (id == AiModelSelection.GPT) "GPT" else ""
        url = profile?.url ?: if (id == AiModelSelection.GPT) AiModelSelection.GPT_URL else ""
        name = profile?.model ?: if (id == AiModelSelection.GPT) AiModelSelection.GPT_DEFAULT else ""
        key = profile?.key.orEmpty()
        protocol = profile?.apiProtocol ?: AiModelSelection.ApiProtocol.CHAT
        effort = profile?.reasoningEffort ?: AiModelSelection.ReasoningEffort.DEFAULT
        coachModel = profile?.replyCoachModel.orEmpty()
        draftModels = AiModelSelection.savedModels(config, id)
        editSettings = AiModelSelection.settingsSnapshot(config)
        editId = id
    }
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState())
        .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OpticalHeroPanel {
            Text("현재 선택한 모델", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(AiModelSelection.label(config), style = MaterialTheme.typography.headlineSmall)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            // Use the actual model status, not a simulated readiness lamp.
            Text(if (AiModelSelection.disabled(config)) "중지됨" else selectedAiStatus(model).label,
                style = MaterialTheme.typography.titleSmall)
            AiModelSelection.direct(config)?.let {
                Text(it.model, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (it.replyCoachModel.isNotEmpty()) Note("실시간 응답 제안: " + it.replyCoachModel)
            }
            Note(model.aiStatus)
            Note(if (AiModelSelection.disabled(config)) "다른 모델로 자동 전환하지 않음"
                else if (model.aiLegacy) "기존 DSH Go·요약 연결 · PC Codex 호환"
                else "질문·요약·온라인 번역·앱 도구에 적용")
            TextButton(onClick = { showScope = !showScope }, modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape) {
                Text(if (showScope) "모델 적용 범위 접기" else "모델 적용 범위 보기")
            }
            if (showScope) {
                Note("안경·휴대폰 질문, AI 힌트, 기록 요약, 온라인 번역 및 후속 조치 분석에 기본 모델을 적용합니다. 별도로 지정한 응답 제안 모델은 실시간 대화 코치에만 사용합니다. 내장 음성 인식·오프라인 번역은 그대로 유지합니다. 선택한 무료 모델이 한도에 걸리면 저장한 다른 무료 모델로 이어서 시도하며, 유료 모델로는 대체하지 않습니다.")
                Note("직접 연결 모델은 명시적 대화의 앱 도구를 지원합니다. 쓰기·민감 정보 조회는 기존 승인 절차를 따릅니다. PC Codex는 기존 연결 방식에서만 사용할 수 있습니다.")
            }
            if (!model.aiSwitchAllowed) Note("진행 중인 작업을 마친 뒤 모델을 변경하세요.")
            if (selected != AiModelSelection.DISABLED) ToolOutlinedButton(onClick = {
                pauseSelection = AiModelSelection.settingsSnapshot(config)
            }, enabled = model.aiSwitchAllowed, modifier = Modifier.fillMaxWidth()) { Text("선택 AI 중지") }
        }
        AgentProbeCard(model, initiallyExpanded = true)
        SectionLabel("연결 방식")
        ModelCategorySelector(category = category, onCategory = { category = it })
        val info = model.subscriptionInfo
        val plan = profiles.firstOrNull { it.id == AiModelSelection.CHATGPT_PLAN }
        if (model.subscriptionBusy && category != "subscription") {
            Note("ChatGPT 인증 변경 진행 중")
            if (model.subscriptionSigningIn) ToolOutlinedButton(onClick = { model.cancelSubscription() }) { Text("로그인 대기 취소") }
        }
        if (category == "subscription") ContentCard {
            Text("ChatGPT 구독 (별도 API Key 없음)", style = MaterialTheme.typography.titleMedium)
            if (selected == AiModelSelection.CHATGPT_PLAN) StatusPill("현재 선택한 연결 방식")
            Note("공식 ChatGPT 구독 추론 프리뷰입니다. 일반 채팅방·기억과 별개이며 공유 사용량 한도가 적용될 수 있습니다. 자동 유료 API 전환은 하지 않습니다.")
            if (model.subscriptionBusy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                if (model.subscriptionSigningIn) ToolOutlinedButton(onClick = { model.cancelSubscription() }) { Text("로그인 대기 취소") }
            } else {
                if (info.connected) {
                    Note("인증 저장됨 · 실제 모델 응답 확인 별도")
                    info.email?.let { Note("계정: " + it) }
                    if (plan != null) Note("저장된 모델: " + plan.model)
                    if (plan != null && info.models.isNotEmpty()) {
                        ToolOutlinedButton(onClick = { showAccountModels = !showAccountModels }, modifier = Modifier.fillMaxWidth()) {
                            Text(if (showAccountModels) "모델 목록 접기" else "계정 모델 선택 · ${info.models.size}개")
                        }
                    }
                    if (showAccountModels || info.models.isEmpty() || plan == null) {
                    ToolOutlinedButton(onClick = { model.refreshSubscriptionModels() }, enabled = model.aiSwitchAllowed) { Text("계정 모델 목록 갱신") }
                    info.models.forEach { option ->
                        val chosen = selected == AiModelSelection.CHATGPT_PLAN && plan?.model == option.id
                        ToolOutlinedButton(onClick = {
                            choose(AiModelSelection.Profile(AiModelSelection.CHATGPT_PLAN, "ChatGPT 구독",
                                AiModelSelection.GPT_URL, option.id, ""))
                        }, enabled = model.aiSwitchAllowed && !chosen) { Text(option.name + if (chosen) " · 선택됨" else "") }
                    }
                    if (info.models.isEmpty()) Note("사용 가능한 모델 목록이 없습니다. 계정 권한을 확인하세요.")
                    }
                    ToolOutlinedButton(onClick = { revoke = true }, enabled = model.aiSwitchAllowed) { Text("구독 연결 해제") }
                } else {
                    ToolButton(onClick = { model.connectSubscription() }, enabled = model.aiSwitchAllowed) { Text("Continue with ChatGPT") }
                    if (info.registered) Note("기존 등록 계정" + (info.email?.let { ": " + it } ?: "") + "으로 다시 로그인합니다.")
                }
            }
        }
        if (category == "api") {
        val gpt = profiles.firstOrNull { it.id == AiModelSelection.GPT }
        ContentCard {
            Text("GPT API (별도 요금)", style = MaterialTheme.typography.titleMedium)
            if (selected == AiModelSelection.GPT) StatusPill("현재 선택한 연결 방식")
            Note(gpt?.let { it.model + " · " + it.apiProtocol.label + if (selected == it.id) " · 선택됨" else " · 저장됨" }
                ?: "첫 연결에 사용자 API 인증 필요")
            Note("OpenAI API 연결입니다. ChatGPT 앱 로그인이나 구독이 자동으로 연결되지 않으며 API 이용료가 발생할 수 있습니다.")
            ToolButton(onClick = { if (gpt?.configured == true) choose(gpt) else edit(AiModelSelection.GPT) },
                enabled = model.aiSwitchAllowed && (selected != AiModelSelection.GPT || gpt?.configured != true),
                modifier = Modifier.fillMaxWidth()) {
                Text(if (gpt?.configured != true) "GPT 연결 설정" else if (selected == AiModelSelection.GPT) "선택됨" else "GPT 선택")
            }
            if (gpt != null) {
                TextButton(onClick = { edit(gpt.id) }, enabled = model.aiSwitchAllowed, modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape) { Text("GPT 모델 관리 · ${AiModelSelection.savedModels(config, gpt.id).size}개") }
                TextButton(onClick = { remove(gpt) }, enabled = model.aiSwitchAllowed,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("연결 삭제") }
            }
        }
        SectionLabel("추가 API 모델")
        profiles.filter { it.id != AiModelSelection.GPT && it.id != AiModelSelection.CHATGPT_PLAN }.forEach { profile ->
            ContentCard {
                Text(profile.label, style = MaterialTheme.typography.titleMedium)
                Note(profile.model + " · " + profile.apiProtocol.label +
                    (if (profile.reasoningEffort != AiModelSelection.ReasoningEffort.DEFAULT) " · 추론 " + profile.reasoningEffort.label else "") +
                    if (selected == profile.id) " · 선택됨" else " · 저장됨")
                ToolButton(onClick = { choose(profile) }, enabled = model.aiSwitchAllowed && profile.configured && selected != profile.id, modifier = Modifier.fillMaxWidth()) {
                    Text(if (selected == profile.id) "선택됨" else "이 모델 선택")
                }
                TextButton(onClick = { edit(profile.id) }, enabled = model.aiSwitchAllowed, modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape) { Text("모델 관리 · ${AiModelSelection.savedModels(config, profile.id).size}개") }
                TextButton(onClick = { remove(profile) }, enabled = model.aiSwitchAllowed,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("연결 삭제") }
            }
        }
        ToolOutlinedButton(onClick = { edit("custom-" + java.util.UUID.randomUUID()) }, enabled = model.aiSwitchAllowed && profiles.size < 32) { Text("다른 AI 모델 추가") }
        }
        if (category == "compatibility") {
        SectionLabel("기존 연결 호환")
        ContentCard {
            Text("기존 연결 방식", style = MaterialTheme.typography.titleMedium)
            if (selected == AiModelSelection.LEGACY) StatusPill("현재 선택한 연결 방식")
            Note("기존 DSH Go 및 요약 설정 사용")
            ToolOutlinedButton(onClick = { legacy = AiModelSelection.settingsSnapshot(config) }, enabled = model.aiSwitchAllowed && selected != AiModelSelection.LEGACY) { Text(if (selected == AiModelSelection.LEGACY) "선택됨" else "기존 방식 선택") }
        }
        ContentCard {
            Text("RayNeo AI", style = MaterialTheme.typography.titleMedium)
            StatusPill("선택 불가 · 독립 연결 검증 필요")
            Note("RayNeo AI · 현재 연결할 수 없음 · 자동 대체 없음")
        }
        MuseManualHandoffCard(model.phoneDraft)
        }
    }
    editId?.let { id ->
        val candidate = AiModelSelection.Profile(id, label.trim(), url.trim(), name.trim(), key.trim(), protocol, effort, coachModel)
        val reasoningOptions = AiModelSelection.reasoningOptions(candidate)
        val reasoningError = !AiModelSelection.reasoningValid(candidate)
        var showErrors by remember(id) { mutableStateOf(false) }
        var importOpen by remember(id) { mutableStateOf(false) }
        var importRaw by remember(id) { mutableStateOf("") }
        var importNotice by remember(id) { mutableStateOf("") }
        var catalog by remember(id, candidate.url, candidate.key) { mutableStateOf<List<String>>(emptyList()) }
        var catalogFilter by remember(id, candidate.url, candidate.key) { mutableStateOf("") }
        var catalogNotice by remember(id, candidate.url, candidate.key) { mutableStateOf("") }
        var catalogPage by remember(id, candidate.url, candidate.key, catalogFilter) { mutableIntStateOf(0) }
        var keyCheckNotice by remember(id, candidate.url, candidate.key) { mutableStateOf("") }
        var keyCheckBusy by remember(id) { mutableStateOf(false) }
        var catalogBusy by remember(id) { mutableStateOf(false) }
        var catalogJob by remember(id) { mutableStateOf<Job?>(null) }
        val catalogScope = rememberCoroutineScope()
        fun closeEditor() {
            catalogJob?.cancel()
            importRaw = ""; key = ""; coachModel = ""; draftModels = emptyList(); editSettings = null; editId = null
        }
        fun chooseDraft(modelId: String) {
            if (catalogBusy || !AiModelSelection.validModelId(modelId)) return
            val next = (draftModels + listOf(name.trim(), modelId).filter(AiModelSelection::validModelId)).distinct()
            if (next.size > AiModelSelection.MAX_SAVED_MODELS) return
            draftModels = next
            if (name.trim() != modelId) {
                effort = AiModelSelection.ReasoningEffort.DEFAULT
                coachModel = ""
            }
            name = modelId
        }
        val savedDraft = (listOf(candidate.model).filter(AiModelSelection::validModelId) + draftModels).distinct()
        val listValid = savedDraft.size <= AiModelSelection.MAX_SAVED_MODELS
        val initialProfile = remember(id) { candidate }
        val initialModels = remember(id) { savedDraft.toSet() }
        var discardDraft by remember(id) { mutableStateOf(false) }
        val dirty = candidate != initialProfile || savedDraft.toSet() != initialModels || importRaw.isNotEmpty()
        fun requestClose() {
            if (dirty) discardDraft = true else closeEditor()
        }
        val labelError = when {
            candidate.label.isBlank() -> "표시 이름을 입력하세요."
            candidate.label.length > 60 -> "표시 이름은 60자 이내로 입력하세요."
            else -> null
        }
        val urlError = when {
            candidate.url.isBlank() -> "서비스 주소를 입력하세요."
            candidate.url.length > 2048 -> "서비스 주소는 2048자 이내로 입력하세요."
            candidate.usesResponses && runCatching { MobileModelEndpoint.resolveResponses(candidate.url, "validation-only") }.isFailure ->
                "Responses API의 기본 서비스 주소를 입력하세요."
            runCatching { MobileModelEndpoint.resolve(candidate.url, "validation-only") }.isFailure ->
                "원격 HTTPS 또는 휴대폰 로컬 HTTP 주소를 입력하세요. 주소에 인증 정보·쿼리를 넣지 마세요."
            else -> null
        }
        val modelError = when {
            candidate.model.isBlank() -> "모델 이름을 입력하세요."
            candidate.model.length > 256 -> "모델 이름은 256자 이내로 입력하세요."
            !AiModelSelection.validModelId(candidate.model) -> "공백·제어 문자 없는 모델 ID를 입력하세요."
            else -> null
        }
        val keyError = if (candidate.key.isBlank() && !MobileModelEndpoint.isLocalAddress(candidate.url))
            "원격 서비스의 API Key를 입력하세요." else null
        val protocolError = if (candidate.usesResponses && urlError == null && modelError == null &&
            SelectedModelTransport.routeOf(candidate).kind != FreeModelAdmission.Kind.UNMANAGED)
            "현재 공급자의 Responses API 이용 조건을 확인할 수 없습니다." else null
        val coachValid = coachModel.isEmpty() || (coachModel in savedDraft &&
            runCatching { AiModelSelection.coachRouteCompatible(candidate) }.getOrDefault(false))
        val valid = labelError == null && urlError == null && modelError == null && keyError == null &&
            protocolError == null && !reasoningError && listValid && coachValid && candidate.configured
        if (discardDraft) OpticalDecisionDialog(onDismissRequest = { discardDraft = false },
            title = { Text("저장하지 않은 변경사항") },
            text = { Text("변경사항을 저장하지 않고 닫을까요? 기존 연결 설정은 유지됩니다.") },
            confirmButton = { OpticalDialogConfirm(onClick = { closeEditor() }, destructive = true) { Text("변경 폐기") } },
            dismissButton = { OpticalDialogDismiss(onClick = { discardDraft = false }) { Text("계속 편집") } })
        else if (pending == null) OpticalDecisionDialog(onDismissRequest = { requestClose() },
            title = { Text(if (id == AiModelSelection.GPT) "GPT 연결" else "AI 모델 추가·수정") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (id != AiModelSelection.GPT && profiles.none { it.id == id }) {
                        ToolOutlinedButton(onClick = {
                            importOpen = !importOpen; importRaw = ""; importNotice = ""
                        }, enabled = !catalogBusy, modifier = Modifier.fillMaxWidth()) {
                            Text(if (importOpen) "Lovely 연결 가져오기 닫기" else "LovelyRayNeoio 연결 JSON 가져오기")
                        }
                        if (importOpen) {
                            Note("API 주소·모델·키·요청 형식만 가져옵니다. 원본 JSON에는 비밀키가 포함될 수 있습니다. 프롬프트·MCP·스킬·자동 실행·생성 옵션은 적용하지 않습니다.")
                            OutlinedTextField(importRaw, { importRaw = it.take(AiModelSelection.LOVELY_IMPORT_MAX_CHARS + 1) },
                                modifier = Modifier.fillMaxWidth(), label = { Text("Lovely 설정 JSON") },
                                visualTransformation = PasswordVisualTransformation(), minLines = 2, maxLines = 5,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
                            ToolOutlinedButton(onClick = {
                                try {
                                    val draft = AiModelSelection.importLovelyConnection(importRaw)
                                    label = label.ifBlank { "Lovely API" }
                                    draftModels = emptyList()
                                    coachModel = ""
                                    url = draft.address; name = draft.model; key = draft.key; protocol = draft.protocol
                                    effort = AiModelSelection.ReasoningEffort.DEFAULT
                                    importOpen = false; importRaw = ""
                                    importNotice = "연결 초안만 가져옴 · 나머지 ${draft.ignoredCount}개 필드 미적용 · 저장/전송하지 않음"
                                } catch (_: Exception) {
                                    importNotice = "가져오기 실패 · 주소, 모델, 키, API 형식, 추가 인증 헤더를 확인하세요."
                                }
                            }, enabled = importRaw.isNotBlank() && !catalogBusy, modifier = Modifier.fillMaxWidth()) {
                                Text("연결 초안으로 가져오기")
                            }
                        }
                    }
                    if (importNotice.isNotBlank()) Note(importNotice)
                    if (id != AiModelSelection.GPT) {
                        OpticalOutlinedField(label, { label = it }, "표시 이름",
                            modifier = Modifier.fillMaxWidth(), singleLine = true,
                            helperText = "최대 60자", errorText = labelError.takeIf { showErrors })
                        OpticalOutlinedField(url, {
                            if (!catalogBusy && it.trim() != url.trim()) {
                                key = ""
                                draftModels = emptyList()
                                coachModel = ""
                                effort = AiModelSelection.ReasoningEffort.DEFAULT
                                importNotice = "주소 변경 · 기존 키를 제거했습니다. 새 주소의 인증 정보를 직접 입력하세요."
                            }
                            if (!catalogBusy) url = it
                        }, "API 기본 서비스 주소",
                            modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !catalogBusy,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                            errorText = urlError.takeIf { showErrors })
                    }
                    SectionLabel("API 요청 형식")
                    AiModelSelection.ApiProtocol.entries.forEach { option ->
                        OpticalCheckRow(checked = protocol == option, enabled = !catalogBusy, onCheckedChange = {
                            if (it && !catalogBusy && protocol != option) {
                                draftModels = emptyList()
                                coachModel = ""
                                effort = AiModelSelection.ReasoningEffort.DEFAULT
                                protocol = option
                            }
                        }) {
                            Text(option.label)
                        }
                    }
                    if (candidate.usesResponses) Note("일반 API 연결이며 구독과 별개입니다. 이용료가 발생할 수 있습니다.")
                    if (candidate.streamsResponses) Note("SSE로 수신하되 완료된 답변만 표시하고 실행합니다.")
                    protocolError?.let { OpticalStateLine(it, OpticalStatusTone.ERROR) }
                    OpticalOutlinedField(name, {
                        if (name.trim() != it.trim()) {
                            effort = AiModelSelection.ReasoningEffort.DEFAULT
                            coachModel = ""
                        }
                        name = it
                    }, "모델 이름",
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                        helperText = "제공자가 지정한 모델 ID · 최대 256자", errorText = modelError.takeIf { showErrors })
                    if (reasoningOptions.isNotEmpty() || reasoningError) {
                        SectionLabel("추론 단계")
                        (reasoningOptions.ifEmpty { listOf(AiModelSelection.ReasoningEffort.DEFAULT) }).forEach { option ->
                            OpticalCheckRow(checked = effort == option, onCheckedChange = { if (it) effort = option }) {
                                Text(option.label)
                            }
                        }
                        if (reasoningError) OpticalStateLine("현재 연결은 저장된 추론 단계를 지원하지 않습니다. 기본값으로 변경하세요.", OpticalStatusTone.ERROR)
                        Note("높은 추론 단계는 응답 시간과 토큰 사용량이 늘 수 있습니다. 기존 출력 상한은 유지되며 긴 추론은 답변을 짧게 하거나 중단시킬 수 있습니다.")
                    }
                    OpticalOutlinedField(key, {
                        if (!catalogBusy) {
                            if (key.trim() != it.trim()) {
                                draftModels = emptyList()
                                coachModel = ""
                                effort = AiModelSelection.ReasoningEffort.DEFAULT
                            }
                            key = it
                        }
                    }, "개인 API Key",
                        modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !catalogBusy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                        visualTransformation = PasswordVisualTransformation(),
                        helperText = if (MobileModelEndpoint.isLocalAddress(candidate.url)) "인증 없는 휴대폰 로컬 서비스는 비워 둘 수 있습니다." else "원격 서비스는 API Key가 필요합니다.",
                        errorText = keyError.takeIf { showErrors })
                    SectionLabel("저장 모델 · ${savedDraft.size}/${AiModelSelection.MAX_SAVED_MODELS}")
                    Note("목록에 추가하는 것만으로 자동 실행 또는 자동 대체가 허용되지 않습니다.")
                    if (!listValid) OpticalStateLine("저장 모델을 32개 이하로 줄이세요.", OpticalStatusTone.ERROR)
                    savedDraft.forEach { modelId ->
                        TextButton(onClick = { chooseDraft(modelId) }, enabled = !catalogBusy && modelId != candidate.model,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(modelId + if (modelId == candidate.model) " · 사용 모델" else "")
                        }
                        if (modelId != candidate.model) ToolOutlinedButton(onClick = {
                            draftModels = draftModels.filterNot { it == modelId }
                            if (coachModel == modelId) coachModel = ""
                        }, enabled = !catalogBusy) { Text("목록에서 제거 · $modelId") }
                    }
                    if (candidate.supportsCoachModel) {
                        SectionLabel("실시간 응답 제안 모델")
                        Note("현재 대화의 발화와 승인된 상황 메모를 같은 API 주소의 지정 모델에 보냅니다. 실제 속도와 요금은 공급자에 따라 다르며, 실패 시 다른 모델로 자동 전환하지 않습니다.")
                        OpticalCheckRow(checked = coachModel.isEmpty(), enabled = !catalogBusy,
                            onCheckedChange = { if (it) coachModel = "" }) { Text("기본 모델 사용") }
                        savedDraft.filter { it != candidate.model }.forEach { modelId ->
                            val allowed = runCatching {
                                AiModelSelection.coachRouteCompatible(candidate.copy(replyCoachModel = modelId))
                            }.getOrDefault(false)
                            OpticalCheckRow(checked = coachModel == modelId,
                                enabled = !catalogBusy && allowed,
                                onCheckedChange = { if (it && allowed) coachModel = modelId }) { Text(modelId) }
                        }
                        if (!coachValid) OpticalStateLine("응답 제안 모델의 이용 조건을 확인하거나 기본 모델을 선택하세요.", OpticalStatusTone.ERROR)
                    }
                    val catalogEndpoint = if (urlError == null && keyError == null)
                        runCatching { ApiModelCatalog.endpoint(candidate.url, candidate.key) }.getOrNull() else null
                    if (catalogEndpoint != null) {
                        Text("목록 조회 주소: $catalogEndpoint", style = MaterialTheme.typography.bodySmall)
                        Text("조회 시 이 주소로 API Key를 전송합니다. 질문·기록·추론 요청은 보내지 않습니다.", style = MaterialTheme.typography.bodySmall)
                    }
                    ToolOutlinedButton(onClick = {
                        if (catalogBusy || editId != id || importOpen || !model.aiSwitchAllowed ||
                            url.trim() != candidate.url || key.trim() != candidate.key) return@ToolOutlinedButton
                        val address = candidate.url
                        val token = candidate.key
                        catalogBusy = true; catalog = emptyList(); catalogNotice = ""; catalogPage = 0
                        catalogJob = catalogScope.launch {
                            try {
                                val ids = ApiModelCatalog.list(address, token)
                                if (editId == id && url.trim() == address && key.trim() == token) {
                                    catalog = ids
                                    catalogNotice = if (ids.isEmpty()) "제공자가 반환한 모델이 없습니다."
                                        else "모델 ${ids.size}개 조회 · 실제 추론 가능 여부는 별도 확인"
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                if (editId == id && url.trim() == address && key.trim() == token)
                                    catalogNotice = "목록 조회 실패 · 주소, 인증, GET /models 지원 여부를 확인하세요."
                            } finally { catalogBusy = false }
                        }
                    }, enabled = model.aiSwitchAllowed && !catalogBusy && !importOpen && catalogEndpoint != null,
                        modifier = Modifier.fillMaxWidth()) {
                        Text(if (catalogBusy && !keyCheckBusy) "모델 목록 조회 중…" else "공급자 모델 목록 조회")
                    }
                    if (catalogNotice.isNotBlank()) Text(catalogNotice, style = MaterialTheme.typography.bodySmall)
                    val keyEndpoint = if (urlError == null && keyError == null)
                        ApiModelCatalog.openRouterKeyEndpoint(candidate.url, candidate.key) else null
                    if (keyEndpoint != null) {
                        Text("계정 확인 시 공식 /api/v1/key로 API Key만 전송합니다. 질문이나 추론 요청은 보내지 않습니다.",
                            style = MaterialTheme.typography.bodySmall)
                        ToolOutlinedButton(onClick = {
                            if (catalogBusy || editId != id || importOpen || !model.aiSwitchAllowed ||
                                url.trim() != candidate.url || key.trim() != candidate.key) return@ToolOutlinedButton
                            val address = candidate.url
                            val token = candidate.key
                            catalogBusy = true; keyCheckBusy = true; keyCheckNotice = ""
                            catalogJob = catalogScope.launch {
                                try {
                                    val state = ApiModelCatalog.openRouterKey(address, token)
                                    if (editId == id && url.trim() == address && key.trim() == token)
                                        keyCheckNotice = state.summary() + " · 계정 응답 기준, 무과금·실제 추론 가능 여부 별도 확인"
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    if (editId == id && url.trim() == address && key.trim() == token)
                                        keyCheckNotice = "계정 상태 조회 실패 · 주소와 인증을 확인하세요."
                                } finally { keyCheckBusy = false; catalogBusy = false }
                            }
                        }, enabled = model.aiSwitchAllowed && !catalogBusy && !importOpen,
                            modifier = Modifier.fillMaxWidth()) {
                            Text(if (keyCheckBusy) "계정 상태 조회 중…" else "OpenRouter 계정 상태 확인")
                        }
                        if (keyCheckNotice.isNotBlank()) Text(keyCheckNotice, style = MaterialTheme.typography.bodySmall)
                    }
                    if (catalog.isNotEmpty()) {
                        OpticalSearchField(catalogFilter, { catalogFilter = it }, "모델 ID 검색")
                        val matching = catalog.filter { it.contains(catalogFilter.trim(), ignoreCase = true) }
                        val pageCount = (matching.size + 29) / 30
                        val page = catalogPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
                        Note("체크하여 저장 목록에 추가한 뒤 위 목록에서 사용할 모델을 고르세요.")
                        matching.drop(page * 30).take(30).forEach { modelId ->
                            val checked = modelId in savedDraft
                            OpticalCheckRow(checked = checked,
                                enabled = !catalogBusy && modelId != candidate.model &&
                                    (checked || savedDraft.size < AiModelSelection.MAX_SAVED_MODELS),
                                onCheckedChange = { add ->
                                    if (!catalogBusy && modelId != name.trim()) {
                                        if (add && savedDraft.size < AiModelSelection.MAX_SAVED_MODELS)
                                            draftModels = (draftModels + modelId).distinct()
                                        else if (!add) {
                                            draftModels = draftModels.filterNot { it == modelId }
                                            if (coachModel == modelId) coachModel = ""
                                        }
                                    }
                                }) { Text(modelId) }
                        }
                        if (matching.isEmpty()) Text("검색 결과 없음", style = MaterialTheme.typography.bodySmall)
                        if (pageCount > 1) Row(verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            ToolOutlinedButton(onClick = { catalogPage = page - 1 }, enabled = page > 0) { Text("이전") }
                            Text("${page + 1}/$pageCount")
                            ToolOutlinedButton(onClick = { catalogPage = page + 1 }, enabled = page + 1 < pageCount) { Text("다음") }
                        }
                    }
                    if (showErrors && !valid) OpticalStateLine("입력한 연결 정보를 확인하세요. 아직 저장하지 않았습니다.", OpticalStatusTone.ERROR)
                    Note("키는 휴대폰에 암호화 저장합니다. 원격 서비스는 HTTPS, 휴대폰 로컬 서버만 HTTP를 허용합니다. 저장 시 연결 테스트나 결제가 자동 실행되지는 않습니다.")
                }
            },
            confirmButton = { OpticalDialogConfirm(enabled = model.aiSwitchAllowed && !importOpen && !catalogBusy,
                onClick = {
                    if (!valid) showErrors = true
                    else editSettings?.let { pending = PendingModelChoice(candidate, savedDraft, it) }
                }) { Text("저장하고 선택") } },
            dismissButton = { OpticalDialogDismiss(onClick = { requestClose() }) { Text("취소") } })
    }
    pending?.let { choice ->
        val profile = choice.profile
        OpticalDecisionDialog(onDismissRequest = { pending = null }, title = { Text(profile.label + "로 변경") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("모델: " + profile.model, style = MaterialTheme.typography.titleSmall)
                    if (profile.id != AiModelSelection.CHATGPT_PLAN) {
                        Text("API 형식: " + profile.apiProtocol.label)
                        Text("전송 주소: " + profile.requestUrl(), style = MaterialTheme.typography.bodySmall)
                        choice.modelIds?.let { Text("저장 모델 ${it.size}개", style = MaterialTheme.typography.bodySmall) }
                        if (profile.replyCoachModel.isNotEmpty()) Text("실시간 응답 제안 전용: " + profile.replyCoachModel +
                            " · 같은 연결로 대화 발화 및 상황 메모 전송 · 이용료 발생 가능", style = MaterialTheme.typography.bodySmall)
                    }
                    if (profile.reasoningEffort != AiModelSelection.ReasoningEffort.DEFAULT)
                        Text("추론 단계: " + profile.reasoningEffort.label)
                    Text(if (profile.id == AiModelSelection.CHATGPT_PLAN) "이후 승인한 AI 요청은 ChatGPT 구독 사용량을 소비할 수 있습니다. 일반 채팅방·기억은 공유되지 않으며 별도 유료 API로 자동 전환하지 않습니다. 기존 기록과 자동 녹음 설정은 유지합니다." else "이후 앱에서 승인하여 사용하는 AI 기능의 질문·전사·참조 자료가 선택한 서비스에 전달될 수 있고 이용료가 발생할 수 있습니다. 무료 한도에 걸리면 저장한 다른 무료 모델로도 전달될 수 있으며, 유료 모델로는 전환하지 않습니다. 기존 기록은 유지되며 자동 녹음이나 자동 AI 요청은 켜지지 않습니다.")
                }
            },
            confirmButton = { OpticalDialogConfirm(onClick = {
                if (model.selectAiModel(profile.id, profile, choice.modelIds, choice.expectedSettings)) {
                    editId = null; key = ""; coachModel = ""; draftModels = emptyList(); editSettings = null
                }
                pending = null
            }, enabled = model.aiSwitchAllowed) { Text("동의하고 선택") } },
            dismissButton = { OpticalDialogDismiss(onClick = { pending = null }) { Text("취소") } })
    }
    pauseSelection?.let { expected ->
        OpticalDecisionDialog(onDismissRequest = { pauseSelection = null }, title = { Text("선택 AI 중지") },
            text = { Text("EDITH의 선택 모델을 사용하지 않습니다. 다른 모델로 자동 전환하지 않으며 저장된 연결 정보와 기록은 유지됩니다. 독립 음성 인식·오프라인 기능과 순정 앱은 별도입니다. 다시 사용하려면 모델을 직접 선택하세요.") },
            confirmButton = { OpticalDialogConfirm(onClick = {
                model.selectAiModel(AiModelSelection.DISABLED, expectedSettings = expected)
                pauseSelection = null
            }, enabled = model.aiSwitchAllowed) { Text("중지") } },
            dismissButton = { OpticalDialogDismiss(onClick = { pauseSelection = null }) { Text("취소") } })
    }
    removal?.let { target ->
        OpticalDecisionDialog(onDismissRequest = { removal = null }, title = { Text(target.label + " 연결 삭제") },
            text = { Text("이 앱에 저장된 API 주소·키·모델 목록을 삭제합니다. 공급자 계정이나 기록은 삭제하지 않습니다." +
                if (target.active) "\n선택 AI를 중지합니다. 다른 공급자로 자동 전환하지 않습니다." else "\n현재 선택 모델은 유지합니다.") },
            confirmButton = { OpticalDialogConfirm(onClick = {
                model.removeApiProvider(target.id, target.expectedSettings)
                removal = null
            }, enabled = model.aiSwitchAllowed, destructive = true) { Text("연결 삭제") } },
            dismissButton = { OpticalDialogDismiss(onClick = { removal = null }) { Text("취소") } })
    }
    if (revoke) OpticalDecisionDialog(onDismissRequest = { revoke = false }, title = { Text("ChatGPT 구독 연결 해제") },
        text = { Text("이 앱의 구독 인증을 종료합니다. ChatGPT 구독이나 기존 기록은 삭제하지 않습니다. 선택된 구독 모델은 재로그인 또는 다른 모델 선택 전까지 사용할 수 없습니다.") },
        confirmButton = { OpticalDialogConfirm(onClick = { revoke = false; model.disconnectSubscription() }, enabled = model.aiSwitchAllowed, destructive = true) { Text("연결 해제") } },
        dismissButton = { OpticalDialogDismiss(onClick = { revoke = false }) { Text("취소") } })
    legacy?.let { expected ->
        OpticalDecisionDialog(onDismissRequest = { legacy = null }, title = { Text("기존 연결 방식으로 변경") },
            text = { Text("저장된 기존 DSH Go 및 요약 모델 설정을 사용합니다. 두 경로가 동일한 모델이라는 보장은 없습니다.") },
            confirmButton = { OpticalDialogConfirm(onClick = {
                model.selectAiModel(AiModelSelection.LEGACY, expectedSettings = expected)
                legacy = null
            }, enabled = model.aiSwitchAllowed) { Text("변경") } },
            dismissButton = { OpticalDialogDismiss(onClick = { legacy = null }) { Text("취소") } })
    }
}

/** A single instrument selector: browsing is not authentication or model selection. */
@Composable
private fun ModelCategorySelector(category: String, onCategory: (String) -> Unit) {
    val categories = listOf("subscription" to "ChatGPT 구독", "api" to "API 모델", "compatibility" to "기존·제조사")
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 320.dp || LocalDensity.current.fontScale > 1.3f
        if (stacked) {
            Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                categories.forEach { (id, title) ->
                    ModelCategorySegment(title, category == id, Modifier.fillMaxWidth()) { onCategory(id) }
                }
            }
        } else {
            Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                categories.forEach { (id, title) ->
                    ModelCategorySegment(title, category == id, Modifier.weight(1f)) { onCategory(id) }
                }
            }
        }
    }
}

@Composable
private fun ModelCategorySegment(title: String, selected: Boolean, modifier: Modifier, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val boundary = if (focused || selected) colors.primary else colors.outline
    val face = opticalPressFill(pressed, if (selected) colors.surfaceContainerHigh else colors.surfaceContainerLowest, colors.surfaceContainerHighest)
    Column(
        modifier.heightIn(min = 56.dp).clip(OpticalControlShape)
            .background(face)
            .border(if (focused) 2.dp else 1.dp, boundary, OpticalControlShape)
            .selectable(selected = selected, interactionSource = interaction,
                indication = androidx.compose.foundation.LocalIndication.current, role = Role.Tab, onClick = click)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(Modifier.width(20.dp).height(2.dp)
            .background(if (selected) colors.primary else Color.Transparent))
        Spacer(Modifier.height(5.dp))
        Text(title, color = if (selected) colors.primary else colors.onSurface,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}
