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
    var address by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var importing by remember(state.id) { mutableStateOf(false) }
    var importJson by remember(state.id) { mutableStateOf("") }
    var imported by remember(state.id) { mutableStateOf(emptyList<RemoteMcpClient.ImportedServer>()) }
    var importMenu by remember(state.id) { mutableStateOf(false) }
    var webhookImport by remember(state.id) { mutableStateOf(false) }
    var webhookJson by remember(state.id) { mutableStateOf("") }
    var toolName by remember(state.id) { mutableStateOf("") }
    var arguments by remember(state.id, toolName) { mutableStateOf("{}") }
    var menu by remember(state.id) { mutableStateOf(false) }
    var savedMenu by remember(state.id, toolName) { mutableStateOf(false) }
    // Observe the shared queue too; the receipt and review remain owned by the service.
    val reviews = model.state.agentReviews
    val receipts = model.state.agentReceipts
    val task = remember(state, workspace.taskId, reviews, receipts) { agent.remoteMcpTask() }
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
                Note("배열 또는 mcpServers 형식 · HTTPS/로컬 HTTP 및 Bearer 인증만 지원. 설정은 저장하거나 자동 연결하지 않습니다.")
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
                        imported.forEach { server -> DropdownMenuItem(text = { Text(server.name) }, onClick = {
                            address = server.url; token = server.token
                            imported = emptyList(); importJson = ""; importMenu = false; importing = false
                        }) }
                    }
                }
            }
            ToolOutlinedButton(onClick = {
                webhookImport = !webhookImport; webhookJson = ""
                importing = false; importJson = ""; imported = emptyList(); importMenu = false
            }, enabled = !taskRunning, modifier = Modifier.fillMaxWidth()) {
                Text(if (webhookImport) "웹훅 설정 닫기" else "Webhook Skill 등록")
            }
            if (webhookImport) {
                OutlinedTextField(webhookJson, { webhookJson = it.take(RemoteMcpClient.MAX_IMPORT_CHARS + 1) },
                    label = { Text("웹훅 스킬 JSON (1개)") }, visualTransformation = PasswordVisualTransformation(),
                    minLines = 2, maxLines = 5, modifier = Modifier.fillMaxWidth())
                Note("POST 전용 · 등록만으로 전송하지 않습니다. 서버 주소는 승인 화면에 표시되므로 주소에 비밀값을 넣지 마세요. Bearer 인증은 현재 연결에만 보관합니다.")
                ToolButton(onClick = {
                    model.attempt {
                        workspace.registerWebhook(RemoteMcpClient.importWebhook(webhookJson))
                        webhookJson = ""; webhookImport = false; token = ""
                    }
                }, enabled = webhookJson.isNotBlank() && !taskRunning, modifier = Modifier.fillMaxWidth()) { Text("검토용 등록") }
            }
            OutlinedTextField(address, {
                val next = it.take(2048)
                if (next != address) token = ""
                address = next
            }, label = { Text("MCP 또는 피클 브리지 주소") },
                placeholder = { Text("https://server.example/mcp") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(token, { token = it.take(4096) }, label = { Text(if (pickle) "피클 브리지 토큰" else "Bearer 토큰 (필요할 때)") },
                visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
            Note("지정한 서버에 인증 정보와 도구 목록 요청을 보냅니다. 주소를 수정하면 토큰을 지우며, 설정은 저장하지 않습니다. 비용과 외부 변경은 서버 정책을 따릅니다.")
            if (pickle) Note("피클 Apps Script /exec 주소와 토큰이 필요합니다. 접수·명시 조회·한정 추적·ID 복구를 지원합니다. 요청과 답변은 Google Sheets에 남고, 접수 ID와 주소·원문 지문은 기존 휴대폰 영수증에 보관됩니다.")
            ToolButton(onClick = {
                model.attempt {
                    workspace.connect(address, token)
                    token = ""; importJson = ""; imported = emptyList(); importing = false; importMenu = false
                }
            }, enabled = address.isNotBlank() && !taskRunning && !importing && !webhookImport && (!pickle || token.isNotBlank()), modifier = Modifier.fillMaxWidth()) { Text("연결 및 도구 확인") }
        } else {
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
                if (pickle && tool.name in setOf("pickle_status", PickleBridgeProtocol.WATCH)) {
                    if (trackedPickle.isNotEmpty()) {
                        Box {
                            ToolOutlinedButton(onClick = { savedMenu = true }, enabled = !state.busy && !taskRunning,
                                modifier = Modifier.fillMaxWidth()) {
                                Text("저장된 피클 업무 선택 (${trackedPickle.size}개)")
                            }
                            DropdownMenu(expanded = savedMenu, onDismissRequest = { savedMenu = false }) {
                                trackedPickle.forEach { item ->
                                    DropdownMenuItem(text = {
                                        val format = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,
                                            java.text.DateFormat.SHORT)
                                        val time = format.format(java.util.Date(item.reportedAt ?: item.createdAt))
                                        val label = item.lastReported?.label ?: "상태 미조회"
                                        val timeLabel = when {
                                            item.observationUnsettled -> "추적 중간 기록 · 마지막 조회"
                                            item.reportedAt != null -> "마지막 조회"
                                            else -> "접수 기록"
                                        }
                                        Column {
                                            Text("${item.reference.id} · $label")
                                            Text("$timeLabel $time", style = MaterialTheme.typography.bodySmall)
                                        }
                                    }, onClick = {
                                        arguments = (if (tool.name == PickleBridgeProtocol.WATCH)
                                            item.reference.watchArguments() else item.reference.statusArguments()).toString()
                                        savedMenu = false
                                    })
                                }
                            }
                        }
                    } else Note("현재 연결 대상에 보관된 업무가 없습니다. 알고 있는 ID 또는 복구 도구를 사용하세요.")
                    Note(if (tool.name == PickleBridgeProtocol.WATCH)
                        "한 번 승인하면 선택한 업무만 최대 3회, 응답 간 10초 간격으로 조회합니다. 확인된 관측을 저장한 뒤 대기·진행 중에만 계속합니다. 연결 종료·취소·오류·저장 실패·시간 한도에서 중단합니다."
                        else "선택한 업무는 다시 승인한 뒤 조회합니다.")
                    Note("표시 상태는 마지막 서버 보고이며 실시간 상태나 효과 확인이 아닙니다. 기존 영수증 보존 한도가 적용됩니다.")
                }
                if (pickle && tool.name == "pickle_submit") Note("접수 ID를 기존 영수증에 보관합니다. 오류 또는 시간 초과 시 작업함을 먼저 확인하세요. 자동 재접수하지 않습니다.")
                if (pickle && tool.name == "pickle_recover") Note("승인하면 최근 10개 행의 원문이 휴대폰에 수신됩니다. 일치하는 후보만 표시하며 자동 선택하지 않습니다.")
                UiDetails("입력 규격", tool.schema)
                if (state.webhook) Note("POST · 등록된 주소에 JSON을 전송합니다.")
                val profile = AiModelSelection.direct(model.config)
                val allowedTools = workspace.aiToolsFor(profile)
                val enabledForAi = tool.name in allowedTools
                OpticalSwitchRow(checked = enabledForAi, enabled = !state.busy && !taskRunning && (profile != null || enabledForAi),
                    onCheckedChange = { value -> model.attempt { workspace.setAiTool(state.id, tool.name, value, profile) } }) {
                    Text("선택 AI에 이 도구 허용")
                }
                Note("대상 AI: ${profile?.let { it.label + " · " + it.model } ?: "모델 설정 필요"}")
                val command = if (state.webhook) "웹훅으로 …" else "외부 MCP로 …"
                Note("허용한 도구 ${allowedTools.size}/4개 · 현재 연결 및 선택 AI에만 유효. 명시 요청 \"$command\" 시 도구 이름·설명·입력 규격을 선택 AI에 보냅니다. 매번 실행 승인 필요. 응답은 모델에 자동 전송하지 않습니다.")
                OutlinedTextField(arguments, { arguments = it.take(8193) }, label = { Text(if (pickle) "입력 인자 (일부는 휴대폰에서 대조)" else "전송할 JSON 인자") },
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
            ToolOutlinedButton(onClick = { model.attempt { agent.disconnectRemoteMcp() } }, modifier = Modifier.fillMaxWidth()) {
                Text(if (taskRunning) "연결 및 남은 작업 중지" else if (state.webhook) "웹훅 등록 해제" else "외부 MCP 연결 종료")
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
                    SelectionContainer {
                        Text(text.take(8192), style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
                    }
                    if (text.length > 8192) Note("응답이 길어 화면에는 처음 8,192자만 표시합니다.")
                }
                if (taskRunning && !approval) ToolOutlinedButton(onClick = {
                    model.attempt { agent.cancelReviewExecution(id) }
                }) { Text("남은 실행 중지") }
            }
            }
        }
    }
}
