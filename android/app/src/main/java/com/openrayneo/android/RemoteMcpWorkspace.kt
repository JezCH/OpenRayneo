// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.os.Handler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors

/** The phone owns one reviewed external MCP connection. Tokens and tool results never enter
 * model prompts or settings automatically. Existing LocalAgentServer owns task approval/receipts. */
internal class RemoteMcpWorkspace(private val main: Handler, private val changed: () -> Unit) {
    companion object { const val TASK = "remote_mcp_call" }
    data class State(val id: String = "", val endpoint: String = "", val tools: List<RemoteMcpClient.Tool> = emptyList(),
                     val busy: Boolean = false, val status: String = "외부 MCP 미연결")
    var state by mutableStateOf(State()); private set
    @Volatile private var client: RemoteMcpClient? = null
    @Volatile private var connectionId = ""
    private val worker = Executors.newSingleThreadExecutor()
    private var runningTask = ""
    var taskId by mutableStateOf(""); private set

    fun owns(id: String): Boolean = id.isNotEmpty() && id == connectionId && client != null
    fun connect(address: String, token: String) {
        check(client == null && !state.busy) { "기존 MCP 연결을 먼저 종료하세요." }
        val owner = RemoteMcpClient(address, token)
        val id = UUID.randomUUID().toString()
        client = owner; connectionId = id
        state = State(id, owner.url, busy = true, status = "서버·도구 목록 확인 중")
        changed()
        worker.execute {
            val result = runCatching { owner.discover() }
            main.post {
                if (client !== owner) return@post
                result.fold({
                    state = State(id, owner.url, it, false, "도구 ${it.size}개 조회됨 · 실행하지 않음")
                }, {
                    disconnect("MCP 연결 또는 목록 조회 실패 · 주소·인증·지원 버전을 확인하세요.")
                })
                changed()
            }
        }
    }
    fun proposal(toolName: String, arguments: JSONObject): JSONObject {
        val owner = checkNotNull(client) { "MCP 서버를 먼저 연결하세요." }
        check(!state.busy && state.id == connectionId && owns(state.id)) { "MCP 연결 상태를 확인하세요." }
        val tool = state.tools.singleOrNull { it.name == toolName } ?: error("현재 목록의 도구를 선택하세요.")
        owner.validate(tool, arguments)
        return JSONObject().put("connection_id", state.id).put("endpoint", state.endpoint)
            .put("tool", tool.name).put("arguments", JSONObject(arguments.toString()))
            .put("request_id", "remote-mcp:" + UUID.randomUUID())
    }
    fun rememberTask(id: String) { taskId = id }
    fun execute(args: JSONObject, allowed: () -> Boolean, finish: (Result<JSONObject>) -> Unit) {
        val owner = checkNotNull(client) { "MCP 연결 종료 · 실행하지 않음" }
        val id = args.getString("connection_id")
        check(allowed() && owns(id) && args.getString("endpoint") == state.endpoint && !state.busy) { "MCP 연결 또는 승인 변경 · 실행하지 않음" }
        val tool = state.tools.singleOrNull { it.name == args.getString("tool") } ?: error("검토한 MCP 도구가 없습니다.")
        val arguments = JSONObject(args.getJSONObject("arguments").toString())
        owner.validate(tool, arguments)
        val requestId = args.getString("request_id")
        runningTask = requestId
        state = state.copy(busy = true, status = "승인된 외부 도구 호출 중")
        changed()
        worker.execute {
            val result = runCatching {
                check(allowed() && owns(id) && client === owner)
                val response = owner.call(tool, arguments)
                require(response.optJSONArray("content") != null || response.optJSONObject("structuredContent") != null) { "MCP 결과 형식 미확인" }
                require(!response.has("isError") || response.opt("isError") is Boolean) { "MCP 오류 상태 형식 미확인" }
                // Remote claims are data, never trusted verification flags at the receipt root.
                JSONObject().put("remoteResponse", response).put("remoteToolError", response.optBoolean("isError"))
                    .put("readBack", false)
            }
            main.post {
                if (client !== owner || runningTask != requestId) return@post
                runningTask = ""
                if (result.isFailure) disconnect("외부 작업 결과 미확인 · 자동 재호출하지 않습니다.")
                else state = state.copy(busy = false, status = if (result.getOrThrow().optBoolean("remoteToolError"))
                    "외부 서버 오류 응답 · 실제 효과 별도 확인" else "외부 서버 응답 수신 · 실제 효과 별도 확인")
                finish(result.fold({ Result.success(it) }, { Result.failure(IllegalStateException("외부 MCP 작업 결과 미확인 · 자동 재호출하지 않습니다.")) }))
                changed()
            }
        }
    }
    fun cancel(requestId: String) { if (runningTask == requestId) disconnect("외부 작업 중지 · 이미 실행된 변경은 남을 수 있습니다.") }
    fun disconnect(message: String = "외부 MCP 연결 종료") {
        val owner = client
        client = null; connectionId = ""; runningTask = ""
        owner?.close()
        state = State(status = message)
        changed()
    }
    fun close() { disconnect(); worker.shutdownNow() }
}
