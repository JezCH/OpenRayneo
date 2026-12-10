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
                     val busy: Boolean = false, val status: String = "외부 도구 미연결", val webhook: Boolean = false)
    var state by mutableStateOf(State()); private set
    private data class Grant(val id: String, val profile: AiModelSelection.Profile, val names: Set<String>)
    @Volatile private var grant: Grant? = null
    // Each phone/glasses inference turn owns its own single-use offer. A second turn
    // must not overwrite the first turn's catalog or redeem its offer. Main-thread only.
    private data class Offer(val id: String, val grantId: String, val connectionId: String,
                             val transport: RemoteMcpTurn.Transport)
    private fun transport() = if (state.webhook) RemoteMcpTurn.Transport.WEBHOOK else RemoteMcpTurn.Transport.MCP
    private val offers = linkedMapOf<SelectedTurnWork.Origin, Offer>()
    var aiTools by mutableStateOf(emptySet<String>()); private set
    fun aiToolsFor(profile: AiModelSelection.Profile?): Set<String> {
        val current = aiTools
        return if (grant?.profile == profile) current else emptySet()
    }

    fun setAiTool(expectedId: String, name: String, enabled: Boolean, profile: AiModelSelection.Profile?) {
        check(!state.busy && state.id == expectedId && owns(expectedId) && state.tools.any { it.name == name }) { "현재 외부 도구를 확인하세요." }
        val selected = if (enabled) checkNotNull(profile) { "선택 AI 모델을 먼저 설정하세요." } else profile
        val previous = grant?.takeIf { it.profile == selected }?.names.orEmpty()
        val names = if (enabled) previous + name else previous - name
        require(names.size <= 4) { "외부 AI 도구는 연결당 최대 4개까지 허용하세요." }
        grant = if (names.isEmpty() || selected == null) null else Grant(UUID.randomUUID().toString(), selected, names)
        offers.clear()
        aiTools = names
        changed()
    }

    fun aiOffer(profile: AiModelSelection.Profile?, origin: SelectedTurnWork.Origin,
                expected: RemoteMcpTurn.Transport): JSONObject {
        check(!state.busy && owns(state.id) && transport() == expected) {
            "요청한 외부 ${expected.label} 연결 또는 등록 상태를 확인하세요."
        }
        val approved = grant?.takeIf { it.profile == profile } ?: error("외부 도구 화면에서 현재 AI에 사용할 도구를 허용하세요.")
        val tools = state.tools.filter { it.name in approved.names }.map {
            JSONObject().put("name", it.name).put("description", it.description).put("inputSchema", JSONObject(it.schema))
        }
        val catalog = org.json.JSONArray(tools)
        require(tools.size == approved.names.size && catalog.toString().length <= 16_384) { "허용된 도구 규격이 너무 큽니다. 도구 수를 줄이세요." }
        val id = UUID.randomUUID().toString()
        offers.remove(origin)
        offers[origin] = Offer(id, approved.id, state.id, expected)
        while (offers.size > 8) offers.remove(offers.keys.first())
        return JSONObject().put("offer_id", id).put("tools", catalog).put("transport", expected.wire)
    }

    fun aiProposal(args: JSONObject, profile: AiModelSelection.Profile?, origin: SelectedTurnWork.Origin): JSONObject {
        val approved = grant?.takeIf { it.profile == profile } ?: error("외부 MCP 도구 허용 또는 선택 AI가 변경되었습니다.")
        val expected = offers[origin]
        val requested = RemoteMcpTurn.Transport.decode(args.opt("transport"))
        check(expected != null && expected.id == args.getString("offer_id") && expected.grantId == approved.id &&
            expected.transport == requested && transport() == requested && owns(expected.connectionId)) { "현재 대화의 외부 MCP 제안이 아니거나 만료되었습니다." }
        val name = args.getString("tool")
        check(name in approved.names) { "현재 허용되지 않은 외부 MCP 도구입니다." }
        // The offer is single-use even if admission subsequently fails.
        offers.remove(origin)
        return proposal(name, args.getJSONObject("arguments")).put("grant_id", approved.id)
    }
    fun ownsGrant(args: JSONObject, profile: AiModelSelection.Profile?): Boolean =
        owns(args.optString("connection_id")) && grant?.let { it.id == args.optString("grant_id") && it.profile == profile && args.optString("tool") in it.names } == true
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
    /** Register a local reviewed definition only. No network until the normal task approval. */
    fun registerWebhook(draft: RemoteMcpClient.WebhookDraft) {
        check(client == null && !state.busy) { "기존 외부 도구 연결을 먼저 종료하세요." }
        val owner = RemoteMcpClient(draft.url, draft.token, draft.tool)
        val id = UUID.randomUUID().toString()
        client = owner; connectionId = id
        state = State(id, owner.url, listOf(draft.tool), status = "웹훅 등록됨 · 아직 전송하지 않음", webhook = true)
        changed()
    }

    /** New catalog identity even if the server returns identical names. Previous
     * offers, consent and manual drafts cannot authorize a refreshed schema. */
    fun refreshCatalog(expectedId: String) {
        val owner = checkNotNull(client) { "MCP 서버를 먼저 연결하세요." }
        check(!state.webhook && !state.busy && state.id == expectedId && owns(expectedId)) { "현재 MCP 연결을 확인하세요." }
        val id = UUID.randomUUID().toString()
        connectionId = id
        grant = null; offers.clear(); aiTools = emptySet()
        state = State(id, owner.url, busy = true, status = "도구 목록 갱신 중 · 기존 허용 해제")
        changed()
        worker.execute {
            val result = runCatching { owner.refreshCatalog() }
            main.post {
                if (client !== owner || connectionId != id) return@post
                result.fold({
                    state = State(id, owner.url, it, false, "도구 ${it.size}개 갱신됨 · 다시 선택 및 허용하세요.")
                    changed()
                }, {
                    disconnect("도구 목록 갱신 실패 · 이전 목록 폐기 · 다시 연결하세요.")
                })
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
            .apply { if (state.webhook) put("transport", "webhook-post") }
            .put("request_id", "remote-mcp:" + UUID.randomUUID())
    }
    fun rememberTask(id: String) { taskId = id }
    fun execute(args: JSONObject, allowed: () -> Boolean, finish: (Result<JSONObject>) -> Unit,
                watchCheckpoint: ((JSONObject) -> Boolean)? = null) {
        val owner = checkNotNull(client) { "MCP 연결 종료 · 실행하지 않음" }
        val id = args.getString("connection_id")
        check(allowed() && owns(id) && args.getString("endpoint") == state.endpoint && !state.busy) { "MCP 연결 또는 승인 변경 · 실행하지 않음" }
        check(owner.isWebhook == (args.optString("transport") == "webhook-post")) { "외부 도구 전송 방식이 변경되었습니다." }
        val tool = state.tools.singleOrNull { it.name == args.getString("tool") } ?: error("검토한 외부 도구가 없습니다.")
        val arguments = JSONObject(args.getJSONObject("arguments").toString())
        owner.validate(tool, arguments)
        val requestId = args.getString("request_id")
        runningTask = requestId
        state = state.copy(busy = true, status = if (!owner.isWebhook &&
            PickleBridgeProtocol.matches(owner.url) && tool.name == PickleBridgeProtocol.WATCH)
            "승인된 피클 업무 추적 중 · 최대 3회" else "승인된 외부 도구 호출 중")
        changed()
        worker.execute {
            val result = runCatching {
                check(allowed() && owns(id) && client === owner)
                fun wrap(response: JSONObject): JSONObject {
                    require(response.optJSONArray("content") != null || response.optJSONObject("structuredContent") != null) { "MCP 결과 형식 미확인" }
                    require(!response.has("isError") || response.opt("isError") is Boolean) { "MCP 오류 상태 형식 미확인" }
                    // Remote claims are data, never trusted verification flags at the receipt root.
                    return JSONObject().put("remoteResponse", response).put("remoteToolError", response.optBoolean("isError"))
                        .put("readBack", false)
                }
                val current = { allowed() && owns(id) && client === owner }
                var savedCount = 0
                val response = owner.call(tool, arguments, watchAllowed = current, watchCheckpoint = { observed ->
                    check(current()) { "피클 추적이 종료되었습니다." }
                    check(watchCheckpoint?.invoke(wrap(observed)) == true) { "피클 관측 저장 실패 · 추적 중단" }
                    val count = ++savedCount
                    main.post {
                        if (client === owner && runningTask == requestId && current()) {
                            state = state.copy(status = "피클 추적 중 · 관측 $count/${PickleBridgeProtocol.WATCH_LIMIT}회 저장")
                            changed()
                        }
                    }
                })
                wrap(response)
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
        grant = null; offers.clear(); aiTools = emptySet()
        owner?.close()
        state = State(status = message)
        changed()
    }
    fun close() { disconnect(); worker.shutdownNow() }
}
