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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private data class PendingModelChoice(val profile: AiModelSelection.Profile, val modelIds: List<String>? = null,
    val expectedSettings: Pair<String, String>)
private data class PendingProviderRemoval(val id: String, val label: String, val active: Boolean,
    val expectedSettings: Pair<String, String>)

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
    var chooseProfileId by remember { mutableStateOf<String?>(null) }
    var legacy by remember { mutableStateOf(false) }
    var revoke by remember { mutableStateOf(false) }
    var pauseSelection by remember { mutableStateOf<Pair<String, String>?>(null) }
    var removal by remember { mutableStateOf<PendingProviderRemoval?>(null) }
    val settingsSnapshot = AiModelSelection.settingsSnapshot(config)
    fun remove(profile: AiModelSelection.Profile) {
        removal = PendingProviderRemoval(profile.id, profile.label, selected == profile.id, settingsSnapshot)
    }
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
            Text(selectedAiStatus(model).label, style = MaterialTheme.typography.titleSmall)
            AiModelSelection.direct(config)?.let { Text(it.model, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Note(model.aiStatus)
            Note(if (model.aiLegacy) "기존 DSH Go·요약 연결 · PC Codex 호환"
                else "질문·요약·온라인 번역·앱 도구에 적용")
            TextButton(onClick = { showScope = !showScope }, modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape) {
                Text(if (showScope) "모델 적용 범위 접기" else "모델 적용 범위 보기")
            }
            if (showScope) {
                Note("안경·휴대폰 질문, AI 힌트, 기록 요약, 온라인 번역 및 후속 조치 분석에 같은 선택을 적용합니다. 내장 음성 인식·오프라인 번역은 그대로 유지합니다. 선택한 무료 모델이 한도에 걸리면 저장한 다른 무료 모델로 이어서 시도하며, 유료 모델로는 대체하지 않습니다.")
                Note("직접 연결 모델은 명시적 대화의 앱 도구를 지원합니다. 쓰기·민감 정보 조회는 기존 승인 절차를 따릅니다. PC Codex는 기존 연결 방식에서만 사용할 수 있습니다.")
            }
            if (!model.aiSwitchAllowed) Note("진행 중인 작업을 마친 뒤 모델을 변경하세요.")
            if (selected != AiModelSelection.DISABLED) ToolOutlinedButton(onClick = { pauseSelection = settingsSnapshot },
                enabled = model.aiSwitchAllowed, modifier = Modifier.fillMaxWidth()) { Text("선택 AI 중지") }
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
                            pending = PendingModelChoice(AiModelSelection.Profile(AiModelSelection.CHATGPT_PLAN, "ChatGPT 구독",
                                AiModelSelection.GPT_URL, option.id, ""), expectedSettings = settingsSnapshot)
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
            ToolButton(onClick = { if (gpt?.configured == true) pending = PendingModelChoice(gpt, expectedSettings = settingsSnapshot) else edit(AiModelSelection.GPT) },
                enabled = model.aiSwitchAllowed && (selected != AiModelSelection.GPT || gpt?.configured != true),
                modifier = Modifier.fillMaxWidth()) {
                Text(if (gpt?.configured != true) "GPT 연결 설정" else if (selected == AiModelSelection.GPT) "선택됨" else "GPT 선택")
            }
            if (gpt?.configured == true && AiModelSelection.savedModels(config, gpt.id).size > 1)
                ToolOutlinedButton(onClick = { chooseProfileId = gpt.id }, enabled = model.aiSwitchAllowed,
                    modifier = Modifier.fillMaxWidth()) { Text("저장한 모델 선택 · ${AiModelSelection.savedModels(config, gpt.id).size}개") }
            if (gpt?.configured == true) TextButton(onClick = { edit(gpt.id) }, enabled = model.aiSwitchAllowed, modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape) { Text("GPT 연결 수정") }
            if (gpt != null) TextButton(onClick = { remove(gpt) }, enabled = model.aiSwitchAllowed,
                modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape) { Text("연결 삭제") }
        }
        SectionLabel("추가 API 모델")
        profiles.filter { it.id != AiModelSelection.GPT && it.id != AiModelSelection.CHATGPT_PLAN }.forEach { profile ->
            ContentCard {
                Text(profile.label, style = MaterialTheme.typography.titleMedium)
                Note(profile.model + " · " + profile.apiProtocol.label + if (selected == profile.id) " · 선택됨" else " · 저장됨")
                ToolButton(onClick = { pending = PendingModelChoice(profile, expectedSettings = settingsSnapshot) }, enabled = model.aiSwitchAllowed && profile.configured && selected != profile.id, modifier = Modifier.fillMaxWidth()) {
                    Text(if (selected == profile.id) "선택됨" else "이 모델 선택")
                }
                if (AiModelSelection.savedModels(config, profile.id).size > 1)
                    ToolOutlinedButton(onClick = { chooseProfileId = profile.id }, enabled = model.aiSwitchAllowed && profile.configured,
                        modifier = Modifier.fillMaxWidth()) { Text("저장한 모델 선택 · ${AiModelSelection.savedModels(config, profile.id).size}개") }
                TextButton(onClick = { edit(profile.id) }, enabled = model.aiSwitchAllowed, modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape) { Text("연결 수정") }
                TextButton(onClick = { remove(profile) }, enabled = model.aiSwitchAllowed,
                    modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape) { Text("연결 삭제") }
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
            ToolOutlinedButton(onClick = { legacy = true }, enabled = model.aiSwitchAllowed && selected != AiModelSelection.LEGACY) { Text(if (selected == AiModelSelection.LEGACY) "선택됨" else "기존 방식 선택") }
        }
        ContentCard {
            Text("RayNeo AI", style = MaterialTheme.typography.titleMedium)
            StatusPill("선택 불가 · 독립 연결 검증 필요")
            Note("RayNeo AI · 현재 연결할 수 없음 · 자동 대체 없음")
        }
        }
    }
    chooseProfileId?.let { id ->
        val profile = profiles.firstOrNull { it.id == id }
        if (profile != null) {
            var filter by remember(id) { mutableStateOf("") }
            val choices = AiModelSelection.savedModels(config, id).filter { it.contains(filter.trim(), ignoreCase = true) }
            OpticalDecisionDialog(onDismissRequest = { chooseProfileId = null }, title = { Text(profile.label + " · 저장한 모델") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OpticalSearchField(filter, { filter = it }, "모델 ID 검색")
                        choices.forEach { modelId ->
                            val active = selected == id && modelId == profile.model
                            ToolOutlinedButton(onClick = {
                                pending = PendingModelChoice(profile.selectModel(modelId), expectedSettings = settingsSnapshot)
                                chooseProfileId = null
                            }, enabled = model.aiSwitchAllowed && !active, modifier = Modifier.fillMaxWidth()) {
                                Text(modelId + if (active) " · 사용 중" else if (modelId == profile.model) " · 마지막 선택" else "")
                            }
                        }
                        if (choices.isEmpty()) Note("검색 결과 없음")
                    }
                }, confirmButton = { OpticalDialogConfirm(onClick = { chooseProfileId = null }) { Text("닫기") } },
                dismissButton = {})
        }
    }
    editId?.let { id ->
        val candidate = AiModelSelection.Profile(id, label.trim(), url.trim(), name.trim(), key.trim(), protocol, effort, coachModel)
        var showErrors by remember(id) { mutableStateOf(false) }
        val initialProfile = remember(id) { candidate }
        val initialSettings = remember(id) { settingsSnapshot }
        val initialModels = remember(id) { AiModelSelection.savedModels(config, id).filter(AiModelSelection::validModelId).toSet() }
        var discardDraft by remember(id) { mutableStateOf(false) }
        var catalog by remember(id, candidate.url, candidate.key) { mutableStateOf<List<String>>(emptyList()) }
        var catalogFilter by remember(id, candidate.url, candidate.key) { mutableStateOf("") }
        var catalogNotice by remember(id, candidate.url, candidate.key) { mutableStateOf("") }
        var catalogBusy by remember(id) { mutableStateOf(false) }
        val previous = profiles.firstOrNull { it.id == id }
        val sameConnection = previous?.let { it.url == candidate.url && it.key == candidate.key && it.apiProtocol == candidate.apiProtocol } == true
        var draftModels by remember(id, candidate.url, candidate.key, candidate.apiProtocol) {
            mutableStateOf(if (sameConnection) AiModelSelection.savedModels(config, id).filter(AiModelSelection::validModelId) else emptyList())
        }
        var showSavedModels by remember(id) { mutableStateOf(false) }
        var importOpen by remember(id) { mutableStateOf(false) }
        var importRaw by remember(id) { mutableStateOf("") }
        var importNotice by remember(id) { mutableStateOf("") }
        var imported by remember(id) { mutableStateOf(false) }
        var catalogPage by remember(id, candidate.url, candidate.key, catalogFilter) { mutableStateOf(0) }
        val selectedModels = (listOf(candidate.model).filter(AiModelSelection::validModelId) + draftModels).distinct()
        fun toggleSaved(modelId: String) {
            if (modelId == candidate.model) return
            if (modelId in draftModels) {
                draftModels = draftModels - modelId
                if (coachModel == modelId) coachModel = ""
            }
            else if (selectedModels.size < AiModelSelection.MAX_SAVED_MODELS) draftModels = draftModels + modelId
        }
        fun chooseDraft(modelId: String) {
            val next = (selectedModels + modelId).distinct()
            if (next.size <= AiModelSelection.MAX_SAVED_MODELS) {
                draftModels = next
                if (name.trim() != modelId) { effort = AiModelSelection.ReasoningEffort.DEFAULT; coachModel = "" }
                name = modelId
            }
        }
        val catalogScope = rememberCoroutineScope()
        val latestAddress by rememberUpdatedState(candidate.url)
        val latestKey by rememberUpdatedState(candidate.key)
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
            !AiModelSelection.validModelId(candidate.model) -> "모델 ID 형식 또는 길이(최대 256자)를 확인하세요."
            selectedModels.size > AiModelSelection.MAX_SAVED_MODELS -> "저장 목록에서 모델을 제거하세요."
            else -> null
        }
        val keyError = when {
            candidate.key.isBlank() && !MobileModelEndpoint.isLocalAddress(candidate.url) -> "원격 서비스의 API Key를 입력하세요."
            candidate.key.length > 4096 || candidate.key.any { it.code !in 33..126 } -> "API Key 형식 또는 길이를 확인하세요."
            else -> null
        }
        val protocolError = if (candidate.usesResponses && urlError == null && modelError == null &&
            SelectedModelTransport.routeOf(candidate).kind != FreeModelAdmission.Kind.UNMANAGED)
            "현재 공급자의 Responses API 이용 조건을 확인할 수 없습니다." else null
        val coachError = if (coachModel.isNotEmpty() && (!candidate.validCoachModel ||
            coachModel !in selectedModels || runCatching {
                val primaryRoute = SelectedModelTransport.routeOf(candidate)
                val coachRoute = SelectedModelTransport.routeOf(candidate.selectModel(coachModel))
                primaryRoute.kind == FreeModelAdmission.Kind.BLOCKED || coachRoute.kind != primaryRoute.kind
            }.getOrDefault(true))) "응답 제안 모델의 저장 목록 및 이용 조건을 확인하세요." else null
        val valid = labelError == null && urlError == null && modelError == null && keyError == null &&
            protocolError == null && coachError == null && candidate.configured
        val dirty = candidate != initialProfile || (selectedModels.toSet() - initialProfile.model) != (initialModels - initialProfile.model)
        fun closeEditor() { editId = null; key = ""; importRaw = ""; discardDraft = false }
        fun requestClose() { if (dirty || importRaw.isNotEmpty()) discardDraft = true else closeEditor() }
        if (discardDraft) OpticalDecisionDialog(onDismissRequest = { discardDraft = false },
            title = { Text("저장하지 않은 변경") },
            text = { Text("입력한 연결 정보와 모델 목록을 저장하지 않았습니다. 변경을 폐기하거나 편집을 계속하세요.") },
            confirmButton = { OpticalDialogConfirm(onClick = { closeEditor() }, destructive = true) { Text("변경 폐기") } },
            dismissButton = { OpticalDialogDismiss(onClick = { discardDraft = false }) { Text("계속 편집") } })
        else if (pending == null) OpticalDecisionDialog(onDismissRequest = { requestClose() },
            title = { Text(if (id == AiModelSelection.GPT) "GPT 연결" else "AI 모델 추가·수정") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (id != AiModelSelection.GPT && previous == null) {
                        ToolOutlinedButton(onClick = {
                            importOpen = !importOpen; importRaw = ""; importNotice = ""
                        }, enabled = !catalogBusy, modifier = Modifier.fillMaxWidth()) {
                            Text(if (importOpen) "Lovely 연결 가져오기 닫기" else "LovelyRayNeoio 연결 JSON 가져오기")
                        }
                        if (importOpen) {
                            Note("API 주소·모델·키·요청 형식만 가져옵니다. 원본 JSON에는 비밀키가 포함될 수 있습니다. 다른 설정, 자동 실행 권한, 프롬프트, MCP·스킬, 생성 옵션은 적용하지 않습니다.")
                            OutlinedTextField(importRaw, { importRaw = it.take(AiModelSelection.LOVELY_IMPORT_MAX_CHARS + 1) },
                                modifier = Modifier.fillMaxWidth(), label = { Text("Lovely 설정 JSON") },
                                visualTransformation = PasswordVisualTransformation(), minLines = 2, maxLines = 5)
                            ToolOutlinedButton(onClick = {
                                try {
                                    val draft = AiModelSelection.importLovelyConnection(importRaw)
                                    label = label.ifBlank { "Lovely API" }
                                    url = draft.address; name = draft.model; key = draft.key; protocol = draft.protocol
                                    effort = AiModelSelection.ReasoningEffort.DEFAULT; coachModel = ""
                                    imported = true; importOpen = false; importRaw = ""
                                    importNotice = "연결 초안만 가져옴 · 나머지 ${draft.ignoredCount}개 필드 미적용 · 저장/전송하지 않음"
                                } catch (_: Exception) {
                                    importNotice = "가져오기 실패 · 주소, 모델, 키, API 형식, 추가 인증 헤더를 확인하세요."
                                }
                            }, enabled = importRaw.isNotBlank() && !catalogBusy, modifier = Modifier.fillMaxWidth()) {
                                Text("연결 초안으로 가져오기")
                            }
                        }
                        if (importNotice.isNotBlank()) Note(importNotice)
                    }
                    if (id != AiModelSelection.GPT) {
                        OpticalOutlinedField(label, { label = it }, "표시 이름",
                            modifier = Modifier.fillMaxWidth(), singleLine = true,
                            helperText = "최대 60자", errorText = labelError.takeIf { showErrors })
                        OpticalOutlinedField(url, {
                            if (it.trim() != url.trim()) { effort = AiModelSelection.ReasoningEffort.DEFAULT; coachModel = "" }
                            if (it.trim() != url.trim() && imported) {
                                key = ""; importNotice = "주소 변경 · 가져온 키를 제거했습니다. 새 주소의 인증 정보를 직접 입력하세요."
                            }
                            url = it
                        }, "API 기본 서비스 주소",
                            modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !catalogBusy,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                            errorText = urlError.takeIf { showErrors })
                    }
                    SectionLabel("API 요청 형식")
                    AiModelSelection.ApiProtocol.entries.forEach { option ->
                        OpticalCheckRow(checked = protocol == option, onCheckedChange = {
                            if (it && !catalogBusy && protocol != option) {
                                protocol = option; effort = AiModelSelection.ReasoningEffort.DEFAULT; coachModel = ""
                            }
                        }) {
                            Text(option.label)
                        }
                    }
                    if (candidate.usesResponses) Note("일반 API 연결이며 구독 인증과 별개입니다. 이용료가 발생할 수 있습니다. 기존 모델 전환·도구 승인 정책을 유지합니다.")
                    if (candidate.streamsResponses) Note("일반 SSE는 완료된 답변만 표시합니다. 실시간 미리보기는 별도 동의한 힌트에서만 사용합니다.")
                    protocolError?.let { OpticalStateLine(it, OpticalStatusTone.ERROR) }
                    OpticalOutlinedField(name, {
                        if (it.trim() != name.trim()) { effort = AiModelSelection.ReasoningEffort.DEFAULT; coachModel = "" }
                        name = it
                    }, "모델 이름",
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                        helperText = "제공자가 지정한 모델 ID · 최대 256자", errorText = modelError.takeIf { showErrors })
                    OpticalOutlinedField(key, {
                        if (it.trim() != key.trim()) { effort = AiModelSelection.ReasoningEffort.DEFAULT; coachModel = "" }
                        key = it
                    }, "개인 API Key",
                        modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !catalogBusy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                        visualTransformation = PasswordVisualTransformation(),
                        helperText = if (MobileModelEndpoint.isLocalAddress(candidate.url)) "인증 없는 휴대폰 로컬 서비스는 비워 둘 수 있습니다." else "원격 서비스는 API Key가 필요합니다.",
                        errorText = keyError.takeIf { showErrors })
                    if (candidate.supportsReasoningSetting && protocolError == null) {
                        SectionLabel("추론 강도 (선택)")
                        AiModelSelection.ReasoningEffort.entries.forEach { option ->
                            OpticalCheckRow(checked = effort == option, onCheckedChange = {
                                if (it && !catalogBusy) effort = option
                            }) { Text(option.label) }
                        }
                        Note("공급자 기본값은 추론 옵션을 보내지 않습니다. Low/Medium/High는 지원하는 모델에서만 선택하세요. 지연·비용이 증가하거나 기존 출력 한도에서 답변이 잘릴 수 있습니다. 한도·타임아웃을 늘리거나 오류 후 다른 모델로 재호출하지 않습니다. 선택 모델의 질문·요약 등 같은 API 요청에 적용됩니다.")
                    }
                    if (candidate.supportsCoachModel) {
                        SectionLabel("실시간 응답 제안 모델")
                        Text(coachModel.ifBlank { "기본 모델 사용" }, style = MaterialTheme.typography.bodyMedium)
                        if (coachModel.isNotEmpty()) ToolOutlinedButton(onClick = { coachModel = "" },
                            enabled = !catalogBusy) { Text("기본 모델로 복귀") }
                        Note("별도 모델은 아래 저장 목록에서 선택하세요. 같은 공급자에 실시간 대화·응답 제안 참고 정보가 전달되며 이용료가 발생할 수 있습니다. 일반 질문·기억·도구에는 적용하지 않습니다.")
                        coachError?.let { OpticalStateLine(it, OpticalStatusTone.ERROR) }
                    }
                    if (previous != null && !sameConnection) Note("주소·인증 정보가 달라 기존 저장 모델 목록을 다시 구성합니다.")
                    ToolOutlinedButton(onClick = { showSavedModels = !showSavedModels }, modifier = Modifier.fillMaxWidth()) {
                        Text("저장할 모델 ${selectedModels.size}/${AiModelSelection.MAX_SAVED_MODELS}개" + if (showSavedModels) " · 접기" else " · 관리")
                    }
                    if (showSavedModels) {
                        selectedModels.forEach { modelId ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = { chooseDraft(modelId) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                    Text(modelId + if (modelId == candidate.model) " · 선택" else "")
                                }
                                if (modelId != candidate.model) TextButton(onClick = { toggleSaved(modelId) },
                                    modifier = Modifier.heightIn(min = 48.dp)) { Text("제거") }
                            }
                            if (candidate.supportsCoachModel && modelId != candidate.model)
                                OpticalCheckRow(checked = coachModel == modelId, onCheckedChange = {
                                    if (!catalogBusy) coachModel = if (it) modelId else ""
                                }) { Text("이 모델을 응답 제안에 사용") }
                        }
                        if (selectedModels.isEmpty()) Note("직접 입력하거나 공급자 목록에서 추가하세요.")
                    }
                    Text("목록 조회는 입력한 공급자에게 API Key를 전송합니다. 질문이나 기록은 보내지 않습니다.", style = MaterialTheme.typography.bodySmall)
                    ToolOutlinedButton(onClick = {
                        val address = candidate.url
                        val token = candidate.key
                        catalogBusy = true
                        catalog = emptyList()
                        catalogNotice = ""
                        catalogPage = 0
                        catalogScope.launch {
                            try {
                                val ids = ApiModelCatalog.list(address, token)
                                if (latestAddress == address && latestKey == token) {
                                    catalog = ids
                                    catalogNotice = if (ids.isEmpty()) "제공자가 반환한 모델이 없습니다." else "모델 ${ids.size}개 조회 · 실제 추론 가능 여부는 별도 확인"
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                if (latestAddress == address && latestKey == token)
                                    catalogNotice = "모델 목록 조회 실패 · 주소, 인증, GET /models 지원 여부를 확인하세요."
                            } finally { catalogBusy = false }
                        }
                    }, enabled = model.aiSwitchAllowed && !catalogBusy && !importOpen && urlError == null && keyError == null,
                        modifier = Modifier.fillMaxWidth()) {
                        Text(if (catalogBusy) "모델 목록 조회 중…" else "공급자 모델 목록 조회")
                    }
                    if (catalogNotice.isNotBlank()) Text(catalogNotice, style = MaterialTheme.typography.bodySmall)
                    if (catalog.isNotEmpty()) {
                        OpticalSearchField(catalogFilter, { catalogFilter = it }, "모델 ID 검색")
                        val matching = catalog.filter { it.contains(catalogFilter.trim(), ignoreCase = true) }
                        val pageCount = (matching.size + 29) / 30
                        val page = catalogPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
                        Note("체크하여 여러 모델을 저장하고, 이름을 눌러 사용할 모델을 선택하세요.")
                        matching.drop(page * 30).take(30).forEach { modelId ->
                            val checked = modelId in selectedModels
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = checked, onCheckedChange = { toggleSaved(modelId) },
                                    modifier = Modifier.semantics { contentDescription = "$modelId 저장 목록" },
                                    enabled = !catalogBusy && modelId != candidate.model &&
                                        (checked || selectedModels.size < AiModelSelection.MAX_SAVED_MODELS))
                                TextButton(onClick = { chooseDraft(modelId) },
                                    enabled = !catalogBusy && (checked || selectedModels.size < AiModelSelection.MAX_SAVED_MODELS),
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                    Text(modelId + if (candidate.model == modelId) " · 선택" else "")
                                }
                            }
                        }
                        if (matching.isEmpty()) Text("검색 결과 없음", style = MaterialTheme.typography.bodySmall)
                        if (pageCount > 1) Row(verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            ToolOutlinedButton(onClick = { catalogPage = page - 1 }, enabled = page > 0) { Text("이전") }
                            Text("${page + 1}/$pageCount")
                            ToolOutlinedButton(onClick = { catalogPage = page + 1 }, enabled = page + 1 < pageCount) { Text("다음") }
                        }
                    }
                    UiDetails("모델 목록 조회", "입력한 주소와 API Key로 GET /models를 한 번 호출합니다. 질문·기록·AI 추론은 보내지 않습니다. 체크한 모델만 기존 암호화 설정에 저장됩니다. 목록 저장 자체로 다른 모델을 자동 사용하지 않습니다.")
                    if (showErrors && !valid) OpticalStateLine("입력한 연결 정보를 확인하세요. 아직 저장하지 않았습니다.", OpticalStatusTone.ERROR)
                    Note("키는 휴대폰에 암호화 저장합니다. 원격 서비스는 HTTPS, 휴대폰 로컬 서버만 HTTP를 허용합니다. 저장 시 연결 테스트나 결제가 자동 실행되지는 않습니다.")
                }
            },
            confirmButton = { OpticalDialogConfirm(enabled = model.aiSwitchAllowed && !catalogBusy && !importOpen,
                onClick = {
                    if (!valid) showErrors = true
                    else pending = PendingModelChoice(candidate, selectedModels, initialSettings)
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
                        if (profile.supportsReasoningSetting) Text("추론 강도: " + profile.reasoningEffort.label)
                        if (profile.reasoningEffort != AiModelSelection.ReasoningEffort.DEFAULT)
                            Note("선택한 모델의 API 요청에 추론 강도를 전달합니다. 비용·응답 시간 및 출력 한도에 영향을 줄 수 있습니다.")
                        Text("실제 요청 주소: " + profile.requestUrl(), style = MaterialTheme.typography.bodySmall)
                        if (profile.replyCoachModel.isNotEmpty()) {
                            Text("실시간 응답 제안: " + profile.replyCoachModel)
                            Note("이 모델에 실시간 대화·응답 제안 참고 정보를 보내는 데 동의합니다. 같은 주소와 키를 사용하며 별도 이용료가 발생할 수 있습니다. 추론 강도는 공급자 기본값, 실패 시 다른 모델로 다시 요청하지 않습니다.")
                        }
                    }
                    choice.modelIds?.let { Text("저장 모델 ${it.size}개 · 자동 사용 대상에 추가되지 않음", style = MaterialTheme.typography.bodySmall) }
                    Text(if (profile.id == AiModelSelection.CHATGPT_PLAN) "이후 승인한 AI 요청은 ChatGPT 구독 사용량을 소비할 수 있습니다. 일반 채팅방·기억은 공유되지 않으며 별도 유료 API로 자동 전환하지 않습니다. 기존 기록과 자동 녹음 설정은 유지합니다." else "이후 앱에서 승인하여 사용하는 AI 기능의 질문·전사·참조 자료가 선택한 서비스에 전달될 수 있고 이용료가 발생할 수 있습니다. 무료 한도에 걸리면 저장한 다른 무료 모델로도 전달될 수 있으며, 유료 모델로는 전환하지 않습니다. 기존 기록은 유지되며 자동 녹음이나 자동 AI 요청은 켜지지 않습니다.")
                }
            },
            confirmButton = { OpticalDialogConfirm(onClick = {
                if (model.selectAiModel(profile.id, profile, choice.modelIds, choice.expectedSettings)) {
                    editId = null; key = ""; pending = null
                } else pending = null
            }, enabled = model.aiSwitchAllowed) { Text("동의하고 선택") } },
            dismissButton = { OpticalDialogDismiss(onClick = { pending = null }) { Text("취소") } })
    }
    pauseSelection?.let { expected ->
        OpticalDecisionDialog(onDismissRequest = { pauseSelection = null }, title = { Text("선택 AI 중지") },
            text = { Text("EDITH의 선택 모델을 사용하지 않습니다. 다른 모델로 자동 전환하지 않으며 저장된 연결 정보와 기록은 유지됩니다. 다시 사용하려면 모델을 직접 선택하세요. 독립 음성 인식·오프라인 기능과 순정 앱은 별도입니다.") },
            confirmButton = { OpticalDialogConfirm(onClick = {
                if (model.selectAiModel(AiModelSelection.DISABLED, expectedSettings = expected)) pauseSelection = null
            }, enabled = model.aiSwitchAllowed) { Text("중지") } },
            dismissButton = { OpticalDialogDismiss(onClick = { pauseSelection = null }) { Text("취소") } })
    }
    removal?.let { target ->
        OpticalDecisionDialog(onDismissRequest = { removal = null }, title = { Text(target.label + " 연결 삭제") },
            text = { Text("이 앱에 저장된 API 주소·키·모델 목록을 삭제합니다. 공급자 계정이나 기록은 삭제하지 않습니다." +
                if (target.active) "\n선택 AI를 중지합니다. 다른 공급자로 자동 전환하지 않습니다." else "\n현재 선택 모델은 유지합니다.") },
            confirmButton = { OpticalDialogConfirm(onClick = {
                removal = null
                model.removeApiProvider(target.id, target.expectedSettings)
            }, enabled = model.aiSwitchAllowed, destructive = true) { Text("연결 삭제") } },
            dismissButton = { OpticalDialogDismiss(onClick = { removal = null }) { Text("취소") } })
    }
    if (revoke) OpticalDecisionDialog(onDismissRequest = { revoke = false }, title = { Text("ChatGPT 구독 연결 해제") },
        text = { Text("이 앱의 구독 인증을 종료합니다. ChatGPT 구독이나 기존 기록은 삭제하지 않습니다. 선택된 구독 모델은 재로그인 또는 다른 모델 선택 전까지 사용할 수 없습니다.") },
        confirmButton = { OpticalDialogConfirm(onClick = { revoke = false; model.disconnectSubscription() }, enabled = model.aiSwitchAllowed, destructive = true) { Text("연결 해제") } },
        dismissButton = { OpticalDialogDismiss(onClick = { revoke = false }) { Text("취소") } })
    if (legacy) OpticalDecisionDialog(onDismissRequest = { legacy = false }, title = { Text("기존 연결 방식으로 변경") },
        text = { Text("저장된 기존 DSH Go 및 요약 모델 설정을 사용합니다. 두 경로가 동일한 모델이라는 보장은 없습니다.") },
        confirmButton = { OpticalDialogConfirm(onClick = { legacy = false; model.selectAiModel(AiModelSelection.LEGACY) }, enabled = model.aiSwitchAllowed) { Text("변경") } },
        dismissButton = { OpticalDialogDismiss(onClick = { legacy = false }) { Text("취소") } })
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
