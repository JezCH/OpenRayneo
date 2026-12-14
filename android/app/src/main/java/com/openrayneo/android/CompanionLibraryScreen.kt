// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardOptions

@Composable
internal fun AgentServerScreen(model: AppModel, requestBluetoothPermission: () -> Unit) {
    val context = LocalContext.current
    val state = model.state.agentServer
    var confirmAgentToken by remember { mutableStateOf(false) }
    var confirmSyncToken by remember { mutableStateOf(false) }
    var confirmLanExposure by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        OpticalPanel {
            SectionLabel("외부 AI 연결")
            Text(if (state.enabled) "Agent 사용 허용" else "Agent 사용 안 함", style = MaterialTheme.typography.headlineSmall)
            Note(state.receiverStatus)
            Note(state.notice)
        }
        SectionLabel("로컬 Agent 설정")
        Note("토큰을 가진 로컬 앱은 기록 조회·안경 콘텐츠 수정 가능")
        var port by remember(model.config.optString("localAgentPort")) { mutableStateOf(model.config.optString("localAgentPort", "8766")) }
        if (!state.enabled) {
            OutlinedTextField(port, { port = it.filter(Char::isDigit) }, label = { Text("로컬 포트") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
            TextButton(onClick = { model.saveConfig(mapOf("localAgentPort" to port)) }, enabled = port.toIntOrNull() in 1024..65535) { Text("포트 저장") }
        }
        if (!model.bluetoothAllowed) {
            Note("근처 기기 권한이 필요합니다. 권한 허용만 진행합니다.")
            ToolButton(onClick = requestBluetoothPermission) { Text("근처 기기 권한 허용") }
        } else ToolButton(onClick = { model.attempt { model.service().enableAgentServer(!state.enabled) } }) { Text(if (state.enabled) "Agent 엔드포인트 끄기" else "로컬 Agent 엔드포인트 켜기") }
        if (state.enabled) {
            Text("http://127.0.0.1:${state.port}")
            ToolOutlinedButton(onClick = { model.attempt {
                val token = model.service().agentServer.tokenForUser()
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("OpenRayneo Agent", "http://127.0.0.1:${state.port}\nAuthorization: Bearer $token"))
                model.notice = "주소와 토큰이 복사됨"
            } }) { Text("주소와 액세스 토큰 복사") }
            TextButton(onClick = { confirmAgentToken = true }) { Text("토큰 재설정 (이전 토큰 무효화)") }
            UiDetails("MCP 연결", "기존 로컬 Agent와 같은 토큰을 사용하는 Streamable HTTP 주소: http://127.0.0.1:${state.port}/v1/mcp. MCP 클라이언트에서 이 주소와 Authorization: Bearer 헤더를 직접 설정하세요. 도구 호출은 기존 업무 대기열에 접수되며, 실행 및 기기 결과는 작업 ID로 edith_task_status를 조회하세요. 토큰은 신뢰할 수 있는 로컬 클라이언트에만 전달하세요.")
            ToolOutlinedButton(onClick = {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(
                    ClipData.newPlainText("EDITH MCP URL", "http://127.0.0.1:${state.port}/v1/mcp"))
                model.notice = "MCP 주소 복사됨 · 토큰은 별도"
            }) { Text("MCP 주소 복사") }
            UiDetails("DSH Go 연결 방법", "DSH Go: openrayneo-dsh 플러그인을 설치하고, 여기서 주소와 액세스 토큰을 복사한 뒤 DSH 채팅 화면에서 '안경 연결'을 누르고 클립보드 읽기를 허용해 자격 증명을 저장하세요. 포트를 바꿨다면 플러그인의 Service URL도 먼저 수정하세요. 두 앱 모두 백그라운드 실행 권한을 유지하세요.")
            UiDetails("USB 연결 방법", "컴퓨터에서 USB로 접근: adb forward tcp:8766 tcp:${state.port}. 이후 컴퓨터의 127.0.0.1:8766으로 요청하세요. 서비스는 휴대폰 로컬 주소에서만 수신하며 LAN에 직접 노출되지 않습니다.")
        }
        HorizontalDivider()
        if (model.state.available) RemoteMcpPanel(model)
        HorizontalDivider()
        SectionLabel("휴대폰-컴퓨터 근거리 동기화")
        UiDetails("동기화 범위", "USB 포워딩 상태에서 컴퓨터가 기록, 전사, 인물, 요약을 보충하고 분석과 메모는 휴대폰으로 돌아옵니다. 원본 오디오는 필요할 때만 가져옵니다. 오프라인 동안 각 기기는 데이터와 동기화 대기 변경을 보관합니다.")
        if (model.state.available) {
            val sync = model.service().recordSync
            val syncState = model.state.recordSync
            Note(syncState.notice)
            ToolButton(onClick = { model.attempt { if (syncState.enabled) sync.stop() else sync.start() } }) {
                Text(if (syncState.enabled) "기록 동기화 끄기" else "기록 동기화 켜기 (USB·로컬 전용)")
            }
            if (syncState.enabled) {
                if (syncState.lanExposed) {
                    Note("지금 같은 Wi-Fi의 다른 기기가 이 휴대폰의 동기화 주소에 접근할 수 있습니다. 전송 구간은 암호화되지 않습니다.")
                    ToolOutlinedButton(onClick = { model.attempt { sync.dropLan() } }) { Text("LAN 노출 지금 끄기") }
                } else {
                    ToolOutlinedButton(onClick = { confirmLanExposure = true }) { Text("같은 Wi-Fi에 30분간 평문으로 열기") }
                }
                val addresses = sync.addresses()
                addresses.forEach { Note(it) }
                if (addresses.isEmpty()) Note("주소 없음 · USB 연결 가능")
                ToolOutlinedButton(onClick = {
                    val address = addresses.firstOrNull() ?: "http://127.0.0.1:${syncState.port}"
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("OpenRayneo 기록 동기화", "$address\nAuthorization: Bearer ${sync.tokenForUser()}"))
                    model.notice = "동기화 주소와 전용 토큰이 복사됨"
                }) { Text("동기화 주소와 전용 토큰 복사") }
                TextButton(onClick = { confirmSyncToken = true }) { Text("동기화 토큰 재설정") }
                UiDetails("동기화 연결 방법", "Mac의 기록 동기화 설정에 주소와 토큰을 입력하세요. USB 연결 시 adb forward tcp:8767 tcp:${syncState.port} 실행 후 Mac에 입력: http://127.0.0.1:8767. 동기화는 앱을 다시 켜도 USB·로컬 전용으로만 복구되며, LAN은 이 화면에서 매번 직접 열어야 합니다.")
            }
        } else Note("기기 서비스가 준비되면 기록 동기화를 켤 수 있습니다.")
    }
    if (confirmAgentToken) AlertDialog(
        onDismissRequest = { confirmAgentToken = false },
        title = { Text("Agent 토큰을 재설정할까요?") },
        text = { Text("이전 토큰은 무효화됩니다. 연결된 외부 Agent에는 새 토큰을 입력해야 합니다.") },
        confirmButton = { TextButton(enabled = model.state.available && state.enabled, onClick = {
            confirmAgentToken = false
            model.attempt { model.service().agentServer.rotate() }
        }) { Text("재설정") } },
        dismissButton = { TextButton(onClick = { confirmAgentToken = false }) { Text("취소") } },
    )
    if (confirmLanExposure) AlertDialog(
        onDismissRequest = { confirmLanExposure = false },
        title = { Text("같은 Wi-Fi에 동기화를 열까요?") },
        text = { Text("기록·전사·원본 오디오가 암호화 없이 같은 네트워크의 다른 기기에 전송될 수 있습니다. 30분 뒤 자동으로 닫히고, 닫힐 때 동기화 토큰이 새로 발급되어 컴퓨터에 다시 입력해야 합니다. 카페·공용 Wi-Fi에서는 열지 마세요.") },
        confirmButton = { TextButton(enabled = model.state.available && model.state.recordSync.enabled, onClick = {
            confirmLanExposure = false
            model.attempt { model.service().recordSync.allowLan() }
        }) { Text("30분 열기") } },
        dismissButton = { TextButton(onClick = { confirmLanExposure = false }) { Text("취소") } },
    )
    if (confirmSyncToken) AlertDialog(
        onDismissRequest = { confirmSyncToken = false },
        title = { Text("기록 동기화 토큰을 재설정할까요?") },
        text = { Text("이전 토큰은 사용할 수 없게 됩니다. 컴퓨터의 동기화 설정에 새 토큰을 입력하세요.") },
        confirmButton = { TextButton(enabled = model.state.available && model.state.recordSync.enabled, onClick = {
            confirmSyncToken = false
            model.attempt { model.service().recordSync.rotate() }
        }) { Text("재설정") } },
        dismissButton = { TextButton(onClick = { confirmSyncToken = false }) { Text("취소") } },
    )
}

/** Ephemeral editing state shared across routes. Never saved through rememberSaveable. */
internal class TeleprompterDraft {
    var selected by mutableStateOf<String?>(null)
        private set
    var title by mutableStateOf("")
    var text by mutableStateOf("")
    var playback by mutableStateOf(TeleprompterPlaybackPreferences())
    private var newId: String? = null

    fun documentId(): String = selected ?: newId ?: java.util.UUID.randomUUID().toString().also { newId = it }
    fun reset(id: String? = null, name: String = "", body: String = "", preferences: TeleprompterPlaybackPreferences = TeleprompterPlaybackPreferences()) {
        selected = id; newId = null; title = name; text = body; playback = preferences
    }
    fun saved(id: String) { selected = id; newId = null }
    fun currentId(): String? = selected ?: newId
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun TeleprompterScreen(model: AppModel, draft: TeleprompterDraft) {
    val state = model.state.teleprompter
    val selected = draft.currentId()
    val title = draft.title
    val text = draft.text
    val saved = state.documents.firstOrNull { it.optString("did") == selected }
    val activeTitle = state.active?.let { id ->
        state.documents.firstOrNull { it.optString("did") == id }?.optString("title")?.takeIf { it.isNotBlank() }
    }
    val dirty = if (saved == null) title.isNotBlank() || text.isNotBlank()
        else title.trim() != saved.optString("title") || text != saved.optString("text") ||
            draft.playback != TeleprompterLibrary.playbackPreferences(saved)
    var replacement by remember { mutableStateOf<Triple<String?, String, String>?>(null) }
    val speed = draft.playback.speed
    val smartFollow = draft.playback.smartFollow
    val savedPosition = remember(saved, text, smartFollow) {
        if (smartFollow && saved?.optString("text") == text) TeleprompterLibrary.resumePosition(saved) else null
    }
    var search by rememberSaveable { mutableStateOf("") }
    val linked = model.state.available && model.state.glasses.link.phase == LinkPhase.FULL && !model.state.glasses.disconnecting
    val query = search.trim()
    val documents = state.documents.filter { it.getString("title").contains(query, ignoreCase = true) ||
        it.getString("text").contains(query, ignoreCase = true) }
    var workspace by rememberSaveable { mutableStateOf(if (dirty) "edit" else if (saved != null) "play" else "library") }
    var fullPreview by rememberSaveable { mutableStateOf(false) }
    val scroll = rememberScrollState()
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val titleField = remember { BringIntoViewRequester() }
    val bodyField = remember { BringIntoViewRequester() }
    val bodyFocus = remember { FocusRequester() }
    var focusedField by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val compact = LocalConfiguration.current.screenWidthDp <= OpticalMetrics.compactScreenWidthDp ||
        density.fontScale > OpticalMetrics.expandedFontScale
    val imeBottom = WindowInsets.ime.getBottom(density)
    fun finishEditingInput() {
        focusManager.clearFocus()
        keyboard?.hide()
        focusedField = 0
    }
    fun openDocument(id: String?, name: String, body: String) {
        draft.reset(id, name, body, TeleprompterLibrary.playbackPreferences(state.documents.firstOrNull { it.optString("did") == id }))
        fullPreview = false
        workspace = if (id == null) "edit" else "play"
    }
    fun choose(id: String? = null, name: String = "", body: String = "") {
        if (id != null && id == selected) {
            workspace = if (dirty) "edit" else "play"
        } else if (dirty) replacement = Triple(id, name, body)
        else openDocument(id, name, body)
    }
    replacement?.let { next ->
        OpticalDecisionDialog(onDismissRequest = { replacement = null },
            title = { Text("저장하지 않은 원고가 있습니다") },
            text = { Text("현재 편집 내용을 버리고 다른 원고를 열까요? 저장된 원고는 삭제하지 않습니다.") },
            confirmButton = { OpticalDialogConfirm(destructive = true, onClick = {
                finishEditingInput()
                openDocument(next.first, next.second, next.third); replacement = null
            }) { Text("편집 내용 버리기") } },
            dismissButton = { OpticalDialogDismiss(onClick = { replacement = null }) { Text("계속 편집") } })
    }
    val context = LocalContext.current
    val importScope = rememberCoroutineScope()
    var importing by remember { mutableStateOf(false) }
    var importError by remember { mutableStateOf("") }
    var importOrigin by remember { mutableStateOf<List<Any?>?>(null) }
    fun draftSnapshot(): List<Any?> = listOf(draft.currentId(), draft.title, draft.text, draft.playback)
    val importText = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val original = importOrigin
        importOrigin = null
        if (uri != null && original != null && !importing) {
            importing = true
            importError = ""
            importScope.launch {
                try {
                    val imported = withContext(Dispatchers.IO) {
                        val resolver = context.contentResolver
                        val displayName = runCatching {
                            resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                        }.getOrNull()
                        val body = checkNotNull(resolver.openInputStream(uri)) { "파일을 열 수 없습니다." }
                            .use(TeleprompterTextImport::read)
                        TeleprompterTextImport.title(displayName) to body
                    }
                    if (original != draftSnapshot() || workspace != "library" || replacement != null) {
                        importError = "편집 내용이 변경되어 가져오지 않았습니다. 파일을 다시 선택하세요."
                    } else {
                        finishEditingInput()
                        val current = model.state.teleprompter.documents.firstOrNull { it.optString("did") == draft.currentId() }
                        val changed = if (current == null) draft.title.isNotBlank() || draft.text.isNotBlank()
                            else draft.title.trim() != current.optString("title") || draft.text != current.optString("text") ||
                                draft.playback != TeleprompterLibrary.playbackPreferences(current)
                        if (changed) replacement = Triple(null, imported.first, imported.second)
                        else openDocument(null, imported.first, imported.second)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    importError = error.message?.takeIf { error is IllegalArgumentException } ?: "텍스트 파일을 읽지 못했습니다. 다시 선택하세요."
                } finally { importing = false }
            }
        }
    }
    val scriptReady = title.isNotBlank() && text.isNotBlank()
    // Only the view selection is saveable. After process death the in-memory draft is gone.
    LaunchedEffect(workspace, scriptReady) {
        if (workspace == "play" && !scriptReady) workspace = "library"
    }
    LaunchedEffect(workspace) { scroll.scrollTo(0) }
    // Follow the actual focused editor when IME changes its visible viewport.
    LaunchedEffect(workspace, focusedField, imeBottom) {
        if (workspace == "edit" && focusedField != 0 && imeBottom > 0) {
            withFrameNanos {}
            if (focusedField == 1) titleField.bringIntoView() else bodyField.bringIntoView()
        }
    }
    Column(Modifier.fillMaxSize().imePadding()) {
      Column(Modifier.weight(1f).verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(deviceConnectionStatus(model.state).label, style = MaterialTheme.typography.labelLarge)
            if (state.active == null) {
                OpticalStateLine(
                    if (state.busy) "원고 처리 중" else "재생 세션 없음",
                    if (state.busy) OpticalStatusTone.WAITING else OpticalStatusTone.NEUTRAL,
                )
            }
            if (state.notice.isNotBlank()) Note(state.notice)
        }
        if (state.active != null) OpticalPanel {
            Text("현재 재생", style = MaterialTheme.typography.labelLarge, modifier = Modifier.semantics { heading() })
            Text(activeTitle ?: "재생 원고 제목 미확인", style = MaterialTheme.typography.titleMedium)
            OpticalStateLine(
                when { state.busy -> "제어 응답 대기"; state.paused -> "일시정지 상태"; else -> "재생 세션 진행 중" },
                when { state.busy -> OpticalStatusTone.WAITING; state.paused -> OpticalStatusTone.NEUTRAL; else -> OpticalStatusTone.ACTIVE },
            )
            Note("안경 표시 미확인")
            if (selected != state.active || dirty) Note("현재 편집하거나 선택한 원고와 재생 세션은 별개입니다.")
        }
        if (state.smartFollow) {
            if (state.followStatus.isNotBlank()) Note(state.followStatus)
            if (state.followTotal > 0) {
                LinearProgressIndicator(progress = { state.followOffset.toFloat().div(state.followTotal).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                Note("원고 위치 전송 ${state.followOffset} / ${state.followTotal} 바이트 (안경 표시 미확인)")
            }
        }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(workspace == "library", { finishEditingInput(); workspace = "library" }, label = { Text("원고함") }, modifier = Modifier.heightIn(min = 48.dp))
            FilterChip(workspace == "edit", { if (workspace != "edit") { finishEditingInput(); workspace = "edit" } }, label = { Text("편집") }, modifier = Modifier.heightIn(min = 48.dp))
            FilterChip(workspace == "play", { finishEditingInput(); workspace = "play" }, label = { Text("재생 준비") }, enabled = scriptReady, modifier = Modifier.heightIn(min = 48.dp))
            FilterChip(workspace == "read", { finishEditingInput(); workspace = "read" }, label = { Text("직접 읽기") },
                enabled = saved != null && !dirty, modifier = Modifier.heightIn(min = 48.dp))
        }
        if (workspace == "library") {
        SectionLabel("저장된 원고")
        if (dirty) OpticalPanel {
            Text("미저장 원고", style = MaterialTheme.typography.titleMedium)
            Note("앱을 종료하기 전에 원고를 저장하세요.")
            ToolOutlinedButton(onClick = { workspace = "edit" }, modifier = Modifier.fillMaxWidth()) { Text("편집 중인 원고로 이동") }
        }
        ToolOutlinedButton(onClick = { choose() }, modifier = Modifier.fillMaxWidth()) { Text("새 원고 작성") }
        ToolOutlinedButton(onClick = {
            importError = ""
            importOrigin = draftSnapshot()
            try {
                importText.launch(arrayOf("text/plain", "text/markdown"))
            } catch (_: android.content.ActivityNotFoundException) {
                importOrigin = null
                importError = "텍스트 파일 선택기를 열 수 없습니다."
            }
        }, enabled = !importing && importOrigin == null && replacement == null, modifier = Modifier.fillMaxWidth()) {
            Text(if (importing) "텍스트 읽는 중…" else "텍스트 파일 가져오기")
        }
        if (importError.isNotBlank()) Text(importError, color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall)
        UiDetails("텍스트 파일 형식", "UTF-8 또는 BOM이 있는 UTF-16 TXT·Markdown. 100,000 UTF-8 바이트 이하. 가져온 내용은 편집 후 직접 저장하며 자동으로 안경이나 AI에 전송하지 않습니다.")
        OpticalSearchField(search, { search = it }, "제목·본문 검색")
        Note("${documents.size}개 원고 · 휴대폰에 저장")
        UiDetails("원고 고정 안내", "고정한 원고는 원고함 위에 표시합니다. 최근 원고는 수정 시각순입니다. 고정 상태는 휴대폰에 저장하고 해당 원고 재생 전송 시 안경에 전달합니다.")
        if (documents.isEmpty()) Note(if (search.isBlank()) "저장된 원고가 없습니다. 새 원고를 작성하세요." else "일치하는 원고가 없습니다.")
        documents.forEachIndexed { index, document ->
            val pinned = document.optBoolean("pinned")
            if (index == 0 || pinned != documents[index - 1].optBoolean("pinned"))
                SectionLabel(if (pinned) "고정 원고" else "최근 원고")
            val id = document.getString("did")
            val name = document.getString("title")
            val body = document.getString("text")
            OpticalArchiveEntry(onClick = { choose(id, name, body) }) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(name, style = MaterialTheme.typography.titleMedium)
                    Note("${body.length}자")
                    if (id == selected) Note(if (dirty) "선택됨 · 미저장 편집" else "선택됨")
                    if (id == state.active) Note(if (state.paused) "재생 세션 · 일시정지" else "현재 재생 세션")
                }
            }
        }
        }
        if (workspace == "edit") {
        SectionLabel(if (saved == null) "새 원고 작성" else "선택한 원고 편집")
        Note(if (dirty) "저장하지 않은 편집 내용 · 앱 종료 전 저장하세요." else if (saved != null) "저장된 원고와 일치합니다." else "원고는 휴대폰에 저장됩니다.")
        OpticalOutlinedField(title, { draft.title = it }, "원고 제목",
            modifier = Modifier.fillMaxWidth().bringIntoViewRequester(titleField)
                .onFocusChanged { if (it.isFocused) focusedField = 1 else if (focusedField == 1) focusedField = 0 },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            keyboardActions = KeyboardActions(onNext = { bodyFocus.requestFocus() }))
        OutlinedTextField(text, { draft.text = it }, Modifier.fillMaxWidth().focusRequester(bodyFocus)
            .bringIntoViewRequester(bodyField)
            .onFocusChanged { if (it.isFocused) focusedField = 2 else if (focusedField == 2) focusedField = 0 },
            label = { Text("본문") }, minLines = if (compact) 2 else 6, maxLines = if (compact) 5 else 16,
            shape = OpticalControlShape,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = MaterialTheme.colorScheme.outline,
            ))
        ToolButton(onClick = { finishEditingInput(); model.attempt { draft.saved(model.service().teleprompter.save(title.trim(), text, draft.documentId(), draft.playback)); model.notice = "원고가 휴대폰에 저장됨" } },
            enabled = scriptReady && model.state.available && !state.busy, modifier = Modifier.fillMaxWidth()) { Text("원고 저장") }
        if (!model.state.available) Note("휴대폰 서비스 연결 후 저장할 수 있습니다. 입력 내용은 유지됩니다.")
        ToolOutlinedButton(onClick = { finishEditingInput(); workspace = "play" }, enabled = scriptReady, modifier = Modifier.fillMaxWidth()) { Text("재생 방식 선택") }
        }
        if (workspace == "read") {
            val result = remember(selected, text) { runCatching { ExternalHudText.readerPages(text) } }
            val pages = result.getOrDefault(emptyList())
            val page = TeleprompterLibrary.readerPage(saved, pages.size)
            SectionLabel("직접 읽기")
            if (saved == null || dirty) {
                Note("저장된 원고를 선택하세요.")
            } else if (pages.isEmpty()) {
                Note(result.exceptionOrNull()?.message ?: "표시할 수 있는 내용이 없습니다.")
            } else {
                OpticalHeroPanel {
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    Note("${page + 1} / ${pages.size} 페이지 · 휴대폰 읽기 위치")
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text(pages[page], style = opticalReadingStyle())
                }
                val canMove = model.state.available && !state.busy && state.active == null && !model.reviewedHudBusy
                fun move(to: Int) {
                    model.attempt { model.service().teleprompter.saveReaderPage(checkNotNull(selected), text, to) }
                }
                OpticalQuickPair(first = { modifier ->
                    ToolOutlinedButton(onClick = { move(page - 1) }, enabled = canMove && page > 0, modifier = modifier) { Text("이전 페이지") }
                }, second = { modifier ->
                    ToolOutlinedButton(onClick = { move(page + 1) }, enabled = canMove && page < pages.lastIndex, modifier = modifier) { Text("다음 페이지") }
                })
                val problem = if (!linked) "안경을 연결하세요." else runCatching {
                    model.service().checkExternalHudReady()
                }.fold({ null }, { it.message ?: "안경 전송 조건을 확인하세요." })
                if (problem != null) Note(problem)
                ToolButton(onClick = { model.sendReaderHudPage(checkNotNull(selected), text, page) },
                    enabled = canMove && problem == null, modifier = Modifier.fillMaxWidth()) { Text("이 페이지 안경에 표시") }
                if (model.readerHudMatches(selected, text, page) &&
                    model.readerHudTransfer.phase != ExternalHudTransfer.Phase.IDLE) Note(model.readerHudTransfer.label)
                Note("페이지 이동 시 원고별 휴대폰 위치를 저장합니다. 실제 안경 읽기 위치와는 별개이며 자동 전송하지 않습니다.")
            }
        }
        if (workspace == "play") {
        SectionLabel("재생할 원고")
        OpticalPanel {
            Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            Note(if (dirty) "미저장 원고 · 재생 요청 시 저장" else "저장된 원고")
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text(if (fullPreview || text.length <= 220) text else text.take(220) + "…",
                style = MaterialTheme.typography.bodyLarge)
            if (text.length > 220) TextButton(onClick = { fullPreview = !fullPreview },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (fullPreview) "원고 미리보기 접기" else "전체 원고 미리보기")
            }
            Note("미리보기 · 실제 안경과 다를 수 있음")
            OpticalQuickPair(first = { modifier ->
                ToolOutlinedButton(onClick = { workspace = "edit" }, modifier = modifier) { Text("원고 수정") }
            }, second = { modifier ->
                ToolOutlinedButton(onClick = {
                    model.attempt { model.service().teleprompter.togglePin(checkNotNull(saved).getString("did")) }
                }, enabled = saved != null && model.state.available && !state.busy && state.active == null,
                    modifier = modifier) { Text(if (saved?.optBoolean("pinned") == true) "고정 해제" else "원고 고정") }
            })
        }
        SectionLabel("재생 방식")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!smartFollow, { draft.playback = draft.playback.copy(smartFollow = false) }, enabled = !state.busy && state.active == null,
                label = { Text("고정 속도") }, modifier = Modifier.heightIn(min = 48.dp))
            FilterChip(smartFollow, { draft.playback = draft.playback.copy(smartFollow = true) }, enabled = !state.busy && state.active == null,
                label = { Text("음성 따라 읽기 · 실험") }, modifier = Modifier.heightIn(min = 48.dp))
        }
        if (smartFollow) {
            Note("로컬 ASR 필요 · 외부 전송 및 음성 저장 없음")
            UiDetails("음성 따라 읽기 상세", "설치된 기기 내장 ASR을 선택해야 합니다. 원고와 음성은 외부 AI로 보내지 않으며 음성 기록을 저장하지 않습니다. 다른 화면과 녹음 기능을 먼저 종료하세요. 읽은 내용에 맞춰 원고 위치를 전송합니다. 실패 또는 오디오 중단 시 멈추며 일시정지 후 재개할 수 있습니다. 한국어 전사 정확도와 안경 줄바꿈은 실기기 확인이 필요합니다.")
        } else {
            Text("스크롤 속도 $speed / 10", style = MaterialTheme.typography.titleSmall)
            Slider(speed.toFloat(), { draft.playback = draft.playback.copy(speed = it.toInt()) }, valueRange = 1f..10f, steps = 8, enabled = !state.busy && state.active == null)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Note("느리게")
                Note("빠르게")
            }
        }
        ToolOutlinedButton(onClick = {
            model.attempt {
                draft.saved(model.service().teleprompter.save(title.trim(), text, draft.documentId(), draft.playback))
                model.notice = "원고와 재생 설정을 휴대폰에 저장했습니다"
            }
        }, enabled = scriptReady && dirty && model.state.available && !state.busy && state.active == null,
            modifier = Modifier.fillMaxWidth()) { Text("원고·재생 설정 저장") }
        if (state.active != null) Note("현재 재생을 종료한 뒤 다른 원고를 시작하세요.")
        Note("전송 시 현재 표시와 음성 수신을 중지한 뒤 안경으로 전송합니다. 원고는 공식 클라우드를 사용하지 않습니다.")
        val canPlay = scriptReady && !state.busy && !state.smartFollow && state.active == null && linked
        fun playFrom(resumeSaved: Boolean) {
            model.attempt {
                model.service().startTeleprompter(title.trim(), text, speed, draft.documentId(), smartFollow, resumeSaved) { result ->
                    result.onFailure { model.notice = it.message ?: "프롬프터 시작 실패" }
                }
            }
        }
        ToolButton(onClick = { playFrom(false) }, enabled = canPlay, modifier = Modifier.fillMaxWidth()) {
            Text(if (smartFollow && savedPosition != null) "처음부터 음성 따라 읽기" else if (smartFollow) "저장 후 음성 따라 읽기" else "저장 후 안경에서 재생")
        }
        if (savedPosition != null) {
            ToolOutlinedButton(onClick = { playFrom(true) }, enabled = canPlay, modifier = Modifier.fillMaxWidth()) {
                Text("마지막 확인 위치에서 이어 읽기")
            }
            UiDetails("읽기 위치 안내", "휴대폰에서 일시정지한 뒤 안경이 응답한 위치만 저장합니다. 원고 본문을 변경하면 이전 위치는 무효화됩니다. 연결이 끊어지거나 종료된 순간의 정확한 위치는 보장하지 않습니다.")
        }
        if (!linked) Note("재생하려면 안경을 연결하세요.")
        }
      }
      if (state.active != null) {
          HorizontalDivider()
          Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
              Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                  verticalArrangement = Arrangement.spacedBy(4.dp)) {
                  OpticalQuickPair(first = { modifier ->
                      ToolOutlinedButton(onClick = { model.attempt { model.service().teleprompter.control(if (state.paused) "resume" else "pause") {} } },
                          enabled = !state.busy, modifier = modifier.heightIn(min = 48.dp)) { Text(if (state.paused) "계속" else "일시정지") }
                  }, second = { modifier ->
                      ToolButton(onClick = { model.attempt { model.service().teleprompter.control("stop") {} } },
                          enabled = !state.busy, modifier = modifier.heightIn(min = 48.dp)) { Text("프롬프터 중지") }
                  })
              }
          }
      }
    }
}
