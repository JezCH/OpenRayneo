// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
internal fun RemoteMcpPanel(model: AppModel) {
    val agent = model.service().agentServer
    val workspace = agent.remoteMcp
    val state = workspace.state
    var address by remember(state.id) { mutableStateOf("") }
    var token by remember(state.id) { mutableStateOf("") }
    var importing by remember(state.id) { mutableStateOf(false) }
    var importJson by remember(state.id) { mutableStateOf("") }
    var imported by remember(state.id) { mutableStateOf(emptyList<RemoteMcpClient.ImportedServer>()) }
    var importMenu by remember(state.id) { mutableStateOf(false) }
    var webhookImport by remember(state.id) { mutableStateOf(false) }
    var webhookJson by remember(state.id) { mutableStateOf("") }
    var toolName by remember(state.id) { mutableStateOf("") }
    var arguments by remember(state.id, toolName) { mutableStateOf("{}") }
    var menu by remember(state.id) { mutableStateOf(false) }
    var savedMenu by remember(state.id) { mutableStateOf(false) }
    // Observe the shared queue too; the receipt and review remain owned by the service.
    val reviews = model.state.agentReviews
    val receipts = model.state.agentReceipts
    val task = remember(state, workspace.taskId, reviews, receipts) { agent.remoteMcpTask() }
    var recoveryMenu by remember(state.id, task?.optString("id")) { mutableStateOf(false) }
    val taskRunning = task?.optString("state") == "running"
    val approval = task?.optString("phase") == SelectedWorkAuthority.AWAITING_APPROVAL
    val selected = state.tools.firstOrNull { it.name == toolName }
    val pickle = !state.webhook && PickleBridgeProtocol.matches(if (state.id.isEmpty()) address else state.endpoint)
    val trackedPickle = remember(state, receipts, pickle) {
        if (pickle && state.id.isNotEmpty()) agent.trackedPickleTasks() else emptyList()
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OpticalHeroPanel {
            Text(if (pickle) "피클 작업함" else "외부 도구 · MCP / 웹훅", style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { heading() })
            OpticalStateLine(state.status,
                if (state.busy) OpticalStatusTone.WAITING else OpticalStatusTone.NEUTRAL)
            if (state.id.isNotEmpty()) {
                SelectionContainer { Text(state.endpoint, style = MaterialTheme.typography.bodySmall) }
            }
        }
        OpticalPanel {
            val connections = workspace.connections
            Text("등록된 외부 연결 ${connections.size}/${RemoteMcpWorkspace.MAX_CONNECTIONS}", style = MaterialTheme.typography.titleMedium)
            val profile = AiModelSelection.direct(model.config)
            OpticalSwitchRow(checked = workspace.multiCatalog,
                enabled = !taskRunning && connections.none { it.state.busy } && (connections.count { !it.state.webhook } >= 2 || workspace.multiCatalog),
                onCheckedChange = { value -> model.attempt { agent.setRemoteMcpMultiCatalog(state.id, value) } }) {
                Text("여러 서버 도구를 선택 AI에 허용")
            }
            Note("켜거나 끄면 이전 허용이 해제됩니다. 켠 상태에서 서버별 도구를 다시 허용하세요. 명시적인 MCP 요청에 허용된 도구 규격만 보내며, 전체 최대 4개입니다.")
            connections.forEach { connection ->
                val current = connection.key == workspace.selectedKey
                val granted = workspace.approvedToolsFor(connection.key, profile)
                ToolOutlinedButton(onClick = {
                    model.attempt { agent.selectRemoteMcp(state.id, connection.key, connection.state.id) }
                }, enabled = !current && !state.busy && !connection.state.busy && !taskRunning,
                    modifier = Modifier.fillMaxWidth()) {
                    Column {
                        Text("${if (connection.state.webhook) "웹훅" else "서버"} ${connection.number} · ${connection.state.endpoint}")
                        Text(if (current) "현재 선택" else "연결 유지 · 선택 가능", style = MaterialTheme.typography.bodySmall)
                        if (granted.isNotEmpty()) Text("AI 허용: ${granted.sorted().joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (state.id.isNotEmpty() && connections.size < RemoteMcpWorkspace.MAX_CONNECTIONS) {
                ToolOutlinedButton(onClick = { model.attempt { agent.selectRemoteMcp(state.id, null) } },
                    enabled = !state.busy && !taskRunning, modifier = Modifier.fillMaxWidth()) { Text("외부 연결 추가") }
            }
            Note(if (workspace.multiCatalog) "서버를 전환해도 개별 허용은 유지됩니다. AI 요청에는 허용한 서버 번호와 도구만 전달됩니다."
                else "서버를 전환하면 이전 AI 허용과 제안을 해제합니다. AI는 현재 선택한 서버만 사용합니다.")
        if (state.id.isEmpty()) {
            ToolOutlinedButton(onClick = {
                importing = !importing; importJson = ""; imported = emptyList(); importMenu = false
                webhookImport = false; webhookJson = ""
            }, enabled = !taskRunning, modifier = Modifier.fillMaxWidth()) {
                Text(if (importing) "설정 가져오기 닫기" else "MCP JSON 설정 가져오기")
            }
            if (importing) {
                OutlinedTextField(importJson, {
                    importJson = it.take(RemoteMcpClient.MAX_IMPORT_CHARS + 1); imported = emptyList(); importMenu = false
                }, label = { Text("MCP 서버 설정 JSON") }, visualTransformation = PasswordVisualTransformation(),
                    minLines = 2, maxLines = 4, modifier = Modifier.fillMaxWidth())
                Note("배열 또는 mcpServers 형식 · HTTPS/로컬 HTTP, Bearer 인증 및 Tavily 무료 모드 지원. 설정은 저장하거나 자동 연결하지 않습니다. 주소에 비밀값을 넣지 마세요.")
                ToolButton(onClick = {
                    model.attempt {
                        imported = RemoteMcpClient.importServers(importJson)
                        importJson = ""
                        importMenu = true
                    }
                }, enabled = importJson.isNotBlank() && !taskRunning, modifier = Modifier.fillMaxWidth()) { Text("설정 확인") }
                if (imported.isNotEmpty()) Box {
                    ToolOutlinedButton(onClick = { importMenu = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("서버 ${imported.size}개 중 선택")
                    }
                    DropdownMenu(expanded = importMenu, onDismissRequest = { importMenu = false }) {
                        imported.forEach { server -> DropdownMenuItem(text = {
                            Column {
                                Text(server.name)
                                Text(server.url, style = MaterialTheme.typography.bodySmall)
                            }
                        }, onClick = {
                            if (workspace.state.id.isEmpty() && imported.any { it === server }) {
                                address = server.url; token = server.token
                                imported = emptyList(); importJson = ""; importMenu = false; importing = false
                            }
                        }) }
                    }
                }
            }
            ToolOutlinedButton(onClick = {
                webhookImport = !webhookImport; webhookJson = ""
                importing = false; importJson = ""; imported = emptyList(); importMenu = false
            }, enabled = !taskRunning && connections.size < RemoteMcpWorkspace.MAX_CONNECTIONS,
                modifier = Modifier.fillMaxWidth()) {
                Text(if (webhookImport) "웹훅 설정 닫기" else "POST 웹훅 등록")
            }
            if (webhookImport) {
                OutlinedTextField(webhookJson, { webhookJson = it.take(RemoteMcpClient.MAX_IMPORT_CHARS + 1) },
                    label = { Text("웹훅 스킬 JSON (1개)") }, visualTransformation = PasswordVisualTransformation(),
                    minLines = 2, maxLines = 5, modifier = Modifier.fillMaxWidth())
                Note("등록만으로 전송하지 않습니다. 주소에 비밀값을 넣지 마세요. 실행할 때 인자와 주소를 확인하고 승인해야 합니다.")
                ToolButton(onClick = {
                    model.attempt {
                        agent.registerRemoteWebhook(RemoteMcpClient.importWebhook(webhookJson))
                        webhookJson = ""; webhookImport = false; token = ""
                    }
                }, enabled = webhookJson.isNotBlank() && !taskRunning, modifier = Modifier.fillMaxWidth()) { Text("검토용 등록") }
            }
            if (!importing && !webhookImport) {
                ToolOutlinedButton(onClick = {
                    address = RemoteMcpClient.TAVILY_KEYLESS_URL; token = ""
                }, enabled = !taskRunning && connections.size < RemoteMcpWorkspace.MAX_CONNECTIONS,
                    modifier = Modifier.fillMaxWidth()) { Text("Tavily 무료 웹 검색 선택") }
            }
            OutlinedTextField(address, {
                val next = it.take(2048)
                if (next != address) token = ""
                address = next
            }, label = { Text("MCP 또는 피클 브리지 주소") },
                placeholder = { Text("https://server.example/mcp") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(token, { token = it.take(4096) }, label = { Text(if (pickle) "피클 브리지 토큰" else "Bearer 토큰 (필요할 때)") },
                visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
            Note("연결 시 지정한 서버에 인증 정보와 도구 목록 요청을 보냅니다. 주소를 수정하면 토큰을 지우며 설정은 저장하지 않습니다. 비용과 외부 변경은 서버 정책을 따릅니다.")
            if (runCatching { RemoteMcpClient.endpoint(address) }.getOrNull() == RemoteMcpClient.TAVILY_KEYLESS_URL) {
                Note(if (token.isEmpty()) "무료 모드 · API 키 불필요. 공개 검색어와 공개 URL만 보내세요. 한도 초과 시 중지합니다."
                    else "Bearer 계정 모드 · 계정 사용량 및 요금 정책이 적용됩니다. 무료 모드는 토큰을 비우세요.")
            }
            if (pickle) Note("별도 피클 브리지 작업함의 Apps Script /exec 주소와 토큰이 필요합니다. 접수·상태 조회·ID 복구를 지원하며 자동 조회하지 않습니다. 요청·답변은 Google Sheets에 남고, 접수 ID와 주소·원문 지문은 기존 휴대폰 영수증에 보관됩니다.")
            ToolButton(onClick = {
                model.attempt {
                    workspace.connect(address, token)
                    token = ""; importJson = ""; imported = emptyList(); importing = false; importMenu = false
                }
            }, enabled = address.isNotBlank() && !taskRunning && !importing && !webhookImport && (!pickle || token.isNotBlank()) &&
                connections.size < RemoteMcpWorkspace.MAX_CONNECTIONS, modifier = Modifier.fillMaxWidth()) { Text("연결 및 도구 확인") }
        } else {
            if (pickle && state.tools.any { it.name == "pickle_status" }) {
                Text("저장된 피클 업무", style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { heading() })
                if (trackedPickle.isEmpty()) {
                    Note("현재 연결 대상에 보관된 업무가 없습니다. 알고 있는 ID 또는 복구 도구를 사용하세요.")
                } else {
                    val watch = selected?.name == PickleBridgeProtocol.WATCH
                    if (watch) Note("승인 후 선택한 업무만 최대 3회, 응답 간 10초 간격으로 조회합니다. 관측 저장 실패·연결 종료·취소 시 중지합니다.")
                    Box {
                        ToolOutlinedButton(onClick = { savedMenu = true },
                            enabled = !state.busy && !taskRunning, modifier = Modifier.fillMaxWidth()) {
                            Text("저장된 업무 조회 (${trackedPickle.size}개)")
                        }
                        DropdownMenu(expanded = savedMenu, onDismissRequest = { savedMenu = false }) {
                            trackedPickle.forEach { item ->
                                DropdownMenuItem(text = {
                                    val time = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,
                                        java.text.DateFormat.SHORT).format(java.util.Date(item.reportedAt ?: item.createdAt))
                                    Column {
                                        Text("${item.reference.id} · $time")
                                        Text(item.lastReported?.label ?: "상태 미조회")
                                        if (item.observationUnsettled) Text("추적 중간 기록")
                                        Text(if (watch) "최대 3회 추적 승인 요청" else "상태 조회 승인 요청", style = MaterialTheme.typography.bodySmall)
                                    }
                                }, enabled = !state.busy && !taskRunning, onClick = {
                                    savedMenu = false
                                    model.attempt {
                                        check(workspace.state.id == state.id &&
                                            !workspace.state.busy &&
                                            agent.trackedPickleTasks().any { it.reference == item.reference }) {
                                            "연결 또는 저장된 업무가 변경되었습니다. 다시 선택하세요."
                                        }
                                        if (watch) agent.submitRemoteMcp(state.id, PickleBridgeProtocol.WATCH, item.reference.watchArguments())
                                        else agent.submitRemoteMcp(state.id, "pickle_status", item.reference.statusArguments())
                                    }
                                })
                            }
                        }
                    }
                    Note("업무를 선택하면 조회 승인 요청을 만듭니다. 승인 전에는 전송하지 않으며 자동 재접수하지 않습니다.")
                }
            }
            if (state.tools.isNotEmpty()) {
                Box {
                    ToolOutlinedButton(onClick = { menu = true }, enabled = !state.busy && !taskRunning, modifier = Modifier.fillMaxWidth()) {
                        Text(selected?.name ?: "도구 선택")
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        state.tools.forEach { tool -> DropdownMenuItem(text = { Text(tool.name) }, onClick = {
                            toolName = tool.name; menu = false
                        }) }
                    }
                }
            }
            selected?.let { tool ->
                if (tool.description.isNotBlank()) Text(tool.description, style = MaterialTheme.typography.bodySmall)
                if (pickle && tool.name == "pickle_status") Note("직접 ID를 입력하거나 위 저장된 업무를 선택하세요. 저장 기간과 용량은 기존 작업 영수증을 따릅니다.")
                if (pickle && tool.name == "pickle_submit") Note("접수 ID를 기존 영수증에 보관합니다. 오류 또는 시간 초과 시 작업함을 먼저 확인하세요. 자동 재접수하지 않습니다.")
                if (pickle && tool.name == "pickle_recover") Note("승인하면 최근 10개 행의 원문이 휴대폰에 수신됩니다. 일치하는 후보만 표시하며 자동 선택하지 않습니다.")
                UiDetails("입력 규격", tool.schema)
                val allowedTools = workspace.aiToolsFor(profile)
                val enabledForAi = tool.name in allowedTools
                OpticalSwitchRow(checked = enabledForAi, enabled = !state.busy && !taskRunning && (profile != null || enabledForAi),
                    onCheckedChange = { value -> model.attempt { workspace.setAiTool(state.id, tool.name, value, profile) } }) {
                    Text(if (state.webhook) "선택 AI에 이 웹훅 제안 허용" else "선택 AI에 이 도구 허용")
                }
                Note("대상 AI: ${profile?.let { it.label + " · " + it.model } ?: "모델 설정 필요"}")
                Note(if (state.webhook) "POST 웹훅 · \"웹훅으로 …\" 명시 요청에만 이름·설명·입력 규격을 선택 AI에 보냅니다. 다른 서버를 선택하면 이 허용은 해제됩니다. 매번 실행 승인 필요."
                    else "현재 서버 ${allowedTools.size}개 · 전체 ${workspace.approvedCount(profile)}/4개. 명시 요청 \"외부 MCP로 …\"에만 도구 이름·설명·입력 규격을 선택 AI에 보냅니다. 매번 실행 승인 필요. 응답은 모델에 자동 전송하지 않습니다.")
                OutlinedTextField(arguments, { arguments = it.take(8192) }, label = { Text(if (pickle) "입력 인자 (일부는 휴대폰에서 대조)" else "전송할 JSON 인자") },
                    enabled = !state.busy && !taskRunning, minLines = 2, maxLines = 5, modifier = Modifier.fillMaxWidth())
                Note("외부 도구는 데이터를 보내거나 변경·결제할 수 있습니다. 전송 대상과 인자를 확인하고 승인해야 실행합니다.")
                ToolButton(onClick = {
                    model.attempt { agent.submitRemoteMcp(state.id, tool.name, RemoteMcpClient.objectJson(arguments)) }
                }, enabled = !state.busy && !taskRunning, modifier = Modifier.fillMaxWidth()) {
                    Text(if (pickle && tool.name == PickleBridgeProtocol.WATCH) "최대 3회 추적 승인 요청" else "업무 승인 요청")
                }
            }
            if (!state.webhook) {
            ToolOutlinedButton(onClick = { model.attempt { agent.refreshRemoteMcp(state.id) } },
                enabled = !state.busy && !taskRunning, modifier = Modifier.fillMaxWidth()) {
                Text("도구 목록 새로고침")
            }
            Note("새로고침하면 기존 AI 도구 허용과 입력이 초기화됩니다. 도구를 다시 선택하고 허용하세요.")
            }
            ToolOutlinedButton(onClick = { model.attempt { agent.disconnectRemoteMcp(state.id) } }, modifier = Modifier.fillMaxWidth()) {
                Text(if (taskRunning) "연결 및 남은 작업 중지" else if (state.webhook) "웹훅 등록 해제" else "선택 서버 연결 종료")
            }
        }
        }
        task?.let { row ->
            OpticalHeroPanel {
            val id = row.optString("id")
            val review = reviews.firstOrNull { it.id == id }
            if (approval && review != null) {
                OpticalStateLine("승인 대기", OpticalStatusTone.ACTION)
                Text("승인 대상 및 요청 인자", style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { heading() })
                SelectionContainer {
                    Text(review.arguments, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
                }
                Note("아래 승인은 표시된 요청에만 적용됩니다. 외부 변경·결제 가능성을 확인하세요.")
                OpticalQuickPair(
                    first = { modifier -> ToolOutlinedButton(onClick = { model.attempt { agent.review(id, false) } }, modifier = modifier) { Text("거절") } },
                    second = { modifier -> ToolButton(onClick = { model.attempt { agent.review(id, true) } }, modifier = modifier) { Text("승인 및 실행") } }
                )
            } else {
                val result = row.optJSONObject("result")
                val remote = result?.optJSONObject("remoteResponse")
                val targetEndpoint = row.optString("targetEndpoint")
                if (targetEndpoint.isNotBlank()) {
                    SelectionContainer { Text("실행 대상: $targetEndpoint · ${row.optString("targetTool")}",
                        style = MaterialTheme.typography.bodySmall) }
                }
                val label = when {
                    row.optString("phase") == "outcome_unknown" -> "실행 결과 미확인 · 자동 재호출하지 않음"
                    row.optString("phase") == "not_executed" -> "미실행"
                    taskRunning -> "실행 중"
                    result?.optBoolean("remoteToolError") == true -> "외부 서버 오류 응답"
                    remote != null -> "서버 응답 수신 · 실제 효과 미확인"
                    else -> receipts.firstOrNull { it.id == id }?.status ?: "작업 결과 확인 필요"
                }
                OpticalStateLine(label, when {
                    row.optString("phase") == "outcome_unknown" -> OpticalStatusTone.WAITING
                    row.optString("phase") == "not_executed" -> OpticalStatusTone.NEUTRAL
                    taskRunning -> OpticalStatusTone.ACTIVE
                    result?.optBoolean("remoteToolError") == true -> OpticalStatusTone.ERROR
                    else -> OpticalStatusTone.NEUTRAL
                })
                if (remote != null) {
                    val text = remote.toString(2)
                    val pickleSummary = if (PickleBridgeProtocol.matches(targetEndpoint) &&
                        row.optString("targetTool") in setOf("pickle_submit", "pickle_status", "pickle_recover", PickleBridgeProtocol.WATCH) &&
                        result?.optBoolean("remoteToolError") == false) {
                        val item = remote.optJSONArray("content")?.optJSONObject(0)
                        (item?.takeIf { it.optString("type") == "text" }?.opt("text") as? String)
                            ?.map { if (it.isISOControl() && it != '\n') ' ' else it }?.joinToString("")?.trim()
                            ?.takeIf { it.isNotEmpty() }
                    } else null
                    if (pickleSummary != null) {
                        val summary = pickleSummary.take(8192).let {
                            if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it
                        }
                        SelectionContainer { Text(summary, style = MaterialTheme.typography.bodyMedium) }
                        if (summary.length < pickleSummary.length) Note("요약이 길어 일부만 표시합니다.")
                        UiDetails("응답 원문 (JSON)", text.take(8192))
                    } else {
                        SelectionContainer {
                            Text(text.take(8192), style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
                        }
                    }
                    if (text.length > 8192) Note("응답 원문이 길어 화면에는 처음 8,192자만 표시합니다.")

                    val recoveryCandidates = agent.pickleRecoveryCandidates(state.id, id)
                    if (recoveryCandidates.isNotEmpty()) {
                        Box {
                            ToolOutlinedButton(onClick = { recoveryMenu = true },
                                enabled = !state.busy && !taskRunning, modifier = Modifier.fillMaxWidth()) {
                                Text("복구 후보 선택 및 조회 승인 요청 (${recoveryCandidates.size}개)")
                            }
                            DropdownMenu(expanded = recoveryMenu, onDismissRequest = { recoveryMenu = false }) {
                                recoveryCandidates.forEach { candidate ->
                                    DropdownMenuItem(text = {
                                        Column {
                                            Text(candidate.id)
                                            Text(candidate.status.label, style = MaterialTheme.typography.bodySmall)
                                            candidate.sheetTime?.let { Text("시트 시각 $it", style = MaterialTheme.typography.bodySmall) }
                                        }
                                    }, enabled = !state.busy && !taskRunning, onClick = {
                                        recoveryMenu = false
                                        model.attempt {
                                            check(model.service().agentServer === agent) { "외부 연결이 변경되었습니다." }
                                            agent.submitPickleRecoveryStatus(state.id, id, candidate.id)
                                        }
                                    })
                                }
                            }
                        }
                        Note("기존 복구 원문으로 선택한 후보만 조회합니다. 별도 승인 전에는 전송하지 않습니다.")
                    }

                    // Reuse the existing share-preview flow; never send a page or raw receipt here.
                    val hudPreview = if (AppUpdate.supported) museHudPreview(row) else null
                    if (hudPreview != null && !taskRunning) {
                        ToolOutlinedButton(onClick = {
                            model.attempt {
                                check(AppUpdate.supported && model.service().agentServer === agent) {
                                    "외부 업무 연결이 변경되었습니다."
                                }
                                check(model.externalHudIncoming == null && !model.reviewedHudBusy) {
                                    "이전 공유 또는 HUD 전송을 먼저 확인하세요."
                                }
                                val live = checkNotNull(agent.remoteMcpTask()) { "원래 업무가 만료되었습니다." }
                                check(live.optString("id") == id && museHudPreview(live) == hudPreview) {
                                    "업무 결과가 변경되었습니다. 다시 확인하세요."
                                }
                                require(ExternalHudText.pages(hudPreview).isNotEmpty())
                                model.externalHudIncoming = hudPreview
                                model.externalHudOpen = true
                            }
                        }, enabled = model.externalHudIncoming == null && !model.reviewedHudBusy,
                            modifier = Modifier.fillMaxWidth()) { Text("Muse 본문 안경 미리보기") }
                    }
                    val muse = museReadbackCandidate(row, workspace.connections)
                    if (muse != null && !taskRunning) {
                        ToolOutlinedButton(onClick = {
                            model.attempt {
                                check(workspace.state.id == state.id && !workspace.state.busy) {
                                    "외부 연결이 변경되었습니다. 다시 확인하세요."
                                }
                                val live = checkNotNull(agent.remoteMcpTask()) { "원래 업무가 만료되었습니다." }
                                check(live.optString("id") == id) { "원래 업무가 변경되었습니다." }
                                val fresh = checkNotNull(museReadbackCandidate(live, workspace.connections)) {
                                    "조회 티켓 또는 등록된 조회 도구를 다시 확인하세요."
                                }
                                check(fresh.target.key == muse.target.key && fresh.target.state.id == muse.target.state.id &&
                                    fresh.route == muse.route && fresh.ticket == muse.ticket) {
                                    "조회 대상이 변경되었습니다. 다시 선택하세요."
                                }
                                if (workspace.selectedKey != fresh.target.key)
                                    agent.selectRemoteMcp(state.id, fresh.target.key, fresh.target.state.id)
                                agent.submitRemoteMcp(fresh.target.state.id, fresh.route.tool,
                                    org.json.JSONObject().put("ticket", fresh.ticket))
                            }
                        }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text(muse.route.label) }
                        Note("승인 전에는 전송하지 않습니다. 아직 결과가 없다면 같은 연결에서 다시 조회할 수 있으며, 원래 업무는 다시 실행하지 않습니다. 앱 재시작 후에는 기존 조회 티켓을 직접 확인해야 합니다.")
                    }
                }
                if (taskRunning && !approval) ToolOutlinedButton(onClick = {
                    model.attempt { agent.cancelReviewExecution(id) }
                }) { Text("남은 실행 중지") }
            }
            }
        }
    }
}

private class MuseReadbackCandidate(
    val target: RemoteMcpWorkspace.ConnectionRow,
    val route: MuseReadbackPolicy.Route,
    val ticket: String
)

// The response is untrusted data. Only an existing reviewed local task and
// a matching registered webhook may prepare another explicit approval.
private fun museReadbackCandidate(row: org.json.JSONObject,
                                  connections: List<RemoteMcpWorkspace.ConnectionRow>): MuseReadbackCandidate? {
    if (row.opt("state") != "completed" || row.opt("phase") != "returned") return null
    val endpoint = row.opt("targetEndpoint") as? String ?: return null
    val name = row.opt("targetTool") as? String ?: return null
    val initial = MuseReadbackPolicy.route(endpoint, name)
    val route = initial ?: MuseReadbackPolicy.repeatRoute(endpoint, name) ?: return null
    if (connections.singleOrNull { it.state.webhook && it.state.endpoint == endpoint &&
            it.state.tools.singleOrNull()?.name == name } == null) return null
    val target = connections.singleOrNull { it.state.webhook && !it.state.busy &&
        it.state.id.isNotEmpty() && it.state.endpoint == route.endpoint &&
        it.state.tools.singleOrNull()?.name == route.tool } ?: return null
    val tool = target.state.tools.single()
    val schema = runCatching { RemoteMcpClient.objectJson(tool.schema) }.getOrNull() ?: return null
    val properties = schema.optJSONObject("properties") ?: return null
    val required = schema.optJSONArray("required") ?: return null
    if (schema.opt("type") != "object" || schema.opt("additionalProperties") != false ||
        properties.length() != 1 || properties.optJSONObject("ticket")?.opt("type") != "string" ||
        required.length() != 1 || required.opt(0) != "ticket") return null
    val result = row.optJSONObject("result") ?: return null
    if (result.opt("remoteToolError") != false || result.opt("readBack") != false) return null
    val response = result.optJSONObject("remoteResponse") ?: return null
    if (response.opt("isError") != false) return null
    val envelope = response.optJSONObject("structuredContent") ?: return null
    if (envelope.opt("isError") != false || envelope.opt("bodyTruncated") != false) return null
    val body = envelope.opt("body") as? String ?: return null
    val receipt = runCatching { RemoteMcpClient.objectJson(body) }.getOrNull() ?: return null
    val status = envelope.opt("httpStatus") as? Int
    val state = receipt.opt("state") as? String ?: return null
    val session = receipt.opt("session_id") as? String ?: return null
    val ticket = if (initial != null) receipt.opt(route.ticketField) as? String ?: return null
        else row.opt("approvedReadbackTicket") as? String ?: return null
    val accepted = if (initial != null) MuseReadbackPolicy.accepts(route, status, state, session,
        receipt.opt("effect_verified"), ticket, receipt.opt("report_path") as? String)
    else MuseReadbackPolicy.acceptsRepeat(route, status, state, session, receipt.opt("effect_verified"),
        ticket, row.optString("targetConnectionId"), target.state.id)
    if (!accepted) return null
    return MuseReadbackCandidate(target, route, ticket)
}

/** Only the selected local reviewed webhook result is eligible. Ignore all receipt
 * metadata except the typed state; never pass tickets, IDs or raw JSON into HUD. */
private fun museHudPreview(row: org.json.JSONObject): String? {
    if (row.opt("state") != "completed" || row.opt("phase") != "returned" ||
        row.opt("targetTransport") != "webhook-post") return null
    val endpoint = row.opt("targetEndpoint") as? String ?: return null
    val tool = row.opt("targetTool") as? String ?: return null
    val result = row.optJSONObject("result") ?: return null
    if (result.opt("remoteToolError") != false || result.opt("readBack") != false) return null
    val remote = result.optJSONObject("remoteResponse") ?: return null
    if (remote.opt("isError") != false) return null
    val envelope = remote.optJSONObject("structuredContent") ?: return null
    if (envelope.opt("isError") != false || envelope.opt("bodyTruncated") != false) return null
    val body = envelope.opt("body") as? String ?: return null
    val receipt = runCatching { RemoteMcpClient.objectJson(body) }.getOrNull() ?: return null
    val field = if (tool == "muse_report") "preview" else "reply"
    return MuseReadbackPolicy.hudPreview(endpoint, tool, envelope.opt("httpStatus") as? Int,
        receipt.opt("state") as? String ?: return null,
        receipt.opt("session_id") as? String ?: return null,
        receipt.opt("effect_verified"), receipt.opt(field) as? String,
        receipt.opt(field + "_truncated"))
}
