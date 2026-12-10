// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.os.Handler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors

/** Resident connections are independent. Only the explicitly selected catalog can
 * enter the existing AI/approval path; switching never sends a network request. */
internal class RemoteMcpWorkspace(private val main: Handler, private val changed: () -> Unit) {
    companion object {
        const val TASK = "remote_mcp_call"
        const val MAX_CONNECTIONS = 4
    }
    data class State(val id: String = "", val endpoint: String = "", val tools: List<RemoteMcpClient.Tool> = emptyList(),
                     val busy: Boolean = false, val status: String = "외부 MCP 미연결")
    data class ConnectionRow(val key: String, val state: State)
    private class Slot(val key: String, val connection: RemoteMcpConnection)
    private var slots by mutableStateOf(emptyList<Slot>())
    private var selected by mutableStateOf<Slot?>(null)
    // Worker-side authorization never reads the Compose selection snapshot.
    @Volatile private var selectedOwner: RemoteMcpConnection? = null
    private var emptyState by mutableStateOf(State())
    val state: State get() = selected?.connection?.state ?: emptyState
    val connections: List<ConnectionRow> get() = slots.map { ConnectionRow(it.key, it.connection.state) }
    val selectedKey: String? get() = selected?.key
    var taskId by mutableStateOf(""); private set

    private fun active(): RemoteMcpConnection =
        checkNotNull(selectedOwner) { "MCP 서버를 선택하세요." }

    private fun childChanged(slot: Slot) {
        if (slot !in slots) return
        if (slot.connection.state.id.isEmpty()) {
            slots = slots - slot
            if (selected === slot) {
                selectedOwner = null
                selected = null
                emptyState = slot.connection.state
            }
            slot.connection.close()
        }
        changed()
    }

    fun select(expectedId: String, key: String?, targetId: String? = null) {
        check(state.id == expectedId && !state.busy) { "현재 MCP 연결 상태를 확인하세요." }
        val next = if (key == null) null else {
            slots.singleOrNull { it.key == key && it.connection.state.id == targetId && !it.connection.state.busy }
                ?: error("선택한 MCP 연결이 변경되었습니다.")
        }
        if (next === selected) return
        val previous = selectedOwner
        selectedOwner = null
        previous?.retireSelection()
        selected = next
        selectedOwner = next?.connection
        emptyState = State(status = if (slots.isEmpty()) "외부 MCP 미연결" else "서버를 선택하거나 새 연결을 추가하세요.")
        changed()
    }

    fun connect(address: String, token: String) {
        check(selected == null && slots.size < MAX_CONNECTIONS) { "새 서버를 선택하거나 기존 연결을 종료하세요." }
        val endpoint = RemoteMcpClient.endpoint(address)
        check(slots.none { it.connection.state.endpoint == endpoint }) { "이미 연결한 주소입니다. 기존 서버를 선택하세요." }
        lateinit var slot: Slot
        val connection = RemoteMcpConnection(main) { childChanged(slot) }
        slot = Slot(UUID.randomUUID().toString(), connection)
        slots = slots + slot
        selected = slot
        selectedOwner = connection
        try {
            connection.connect(endpoint, token)
        } catch (e: Exception) {
            slots = slots - slot
            selectedOwner = null
            selected = null
            connection.close()
            changed()
            throw e
        }
    }

    fun owns(id: String): Boolean = selectedOwner?.owns(id) == true
    fun ownsGrant(args: JSONObject, profile: AiModelSelection.Profile?): Boolean =
        selectedOwner?.ownsGrant(args, profile) == true
    fun aiToolsFor(profile: AiModelSelection.Profile?): Set<String> =
        selectedOwner?.aiToolsFor(profile).orEmpty()
    fun setAiTool(expectedId: String, name: String, enabled: Boolean, profile: AiModelSelection.Profile?) =
        active().setAiTool(expectedId, name, enabled, profile)
    fun aiOffer(profile: AiModelSelection.Profile?, origin: SelectedTurnWork.Origin): JSONObject =
        active().aiOffer(profile, origin)
    fun aiProposal(args: JSONObject, profile: AiModelSelection.Profile?, origin: SelectedTurnWork.Origin): JSONObject =
        active().aiProposal(args, profile, origin)
    fun proposal(toolName: String, arguments: JSONObject): JSONObject = active().proposal(toolName, arguments)
    fun refreshCatalog(expectedId: String) = active().refreshCatalog(expectedId)
    fun rememberTask(id: String) { taskId = id }
    fun execute(args: JSONObject, allowed: () -> Boolean, finish: (Result<JSONObject>) -> Unit) =
        active().execute(args, allowed, finish)
    fun cancel(requestId: String) { selectedOwner?.cancel(requestId) }
    fun disconnect(expectedId: String) {
        check(owns(expectedId)) { "현재 MCP 연결이 변경되었습니다." }
        active().disconnect()
    }
    fun disconnectAll() {
        val previous = slots
        selectedOwner = null; selected = null; slots = emptyList()
        emptyState = State()
        previous.forEach { it.connection.close() }
        changed()
    }
    fun close() = disconnectAll()
}

/** One endpoint owns its client, catalog generation, grants, offers and worker. */
private class RemoteMcpConnection(private val main: Handler, private val changed: () -> Unit) {
    var state by mutableStateOf(RemoteMcpWorkspace.State()); private set
    private data class Grant(val id: String, val profile: AiModelSelection.Profile, val names: Set<String>)
    @Volatile private var grant: Grant? = null
    // Catalog offers belong to the admitted phone/glasses turn, not the model or global session.
    // Main-thread only; bounded and invalidated with the grant or connection.
    private data class Offer(val id: String, val grantId: String, val connectionId: String)
    private val offers = linkedMapOf<SelectedTurnWork.Origin, Offer>()
    var aiTools by mutableStateOf(emptySet<String>()); private set
    fun aiToolsFor(profile: AiModelSelection.Profile?): Set<String> {
        val current = aiTools
        return if (grant?.profile == profile) current else emptySet()
    }

    fun setAiTool(expectedId: String, name: String, enabled: Boolean, profile: AiModelSelection.Profile?) {
        check(!state.busy && state.id == expectedId && owns(expectedId) && state.tools.any { it.name == name }) { "현재 MCP 도구를 확인하세요." }
        val selected = if (enabled) checkNotNull(profile) { "선택 AI 모델을 먼저 설정하세요." } else profile
        val previous = grant?.takeIf { it.profile == selected }?.names.orEmpty()
        val names = if (enabled) previous + name else previous - name
        require(names.size <= 4) { "외부 AI 도구는 연결당 최대 4개까지 허용하세요." }
        grant = if (names.isEmpty() || selected == null) null else Grant(UUID.randomUUID().toString(), selected, names)
        offers.clear()
        aiTools = names
        changed()
    }

    fun aiOffer(profile: AiModelSelection.Profile?, origin: SelectedTurnWork.Origin): JSONObject {
        val approved = grant?.takeIf { it.profile == profile } ?: error("외부 MCP 화면에서 현재 AI에 사용할 도구를 허용하세요.")
        check(!state.busy && owns(state.id)) { "외부 MCP 연결 상태를 확인하세요." }
        val tools = state.tools.filter { it.name in approved.names }.map {
            JSONObject().put("name", it.name).put("description", it.description).put("inputSchema", JSONObject(it.schema))
        }
        val catalog = org.json.JSONArray(tools)
        require(tools.size == approved.names.size && catalog.toString().length <= 16_384) { "허용된 도구 규격이 너무 큽니다. 도구 수를 줄이세요." }
        val id = UUID.randomUUID().toString()
        offers.remove(origin)
        offers[origin] = Offer(id, approved.id, state.id)
        while (offers.size > 8) offers.remove(offers.keys.first())
        return JSONObject().put("offer_id", id).put("tools", catalog)
    }

    fun aiProposal(args: JSONObject, profile: AiModelSelection.Profile?, origin: SelectedTurnWork.Origin): JSONObject {
        val approved = grant?.takeIf { it.profile == profile } ?: error("외부 MCP 도구 허용 또는 선택 AI가 변경되었습니다.")
        val expected = offers[origin]
        check(expected != null && expected.id == args.getString("offer_id") && expected.grantId == approved.id &&
            owns(expected.connectionId)) { "현재 대화의 외부 MCP 제안이 아니거나 만료되었습니다." }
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
    fun owns(id: String): Boolean = id.isNotEmpty() && id == connectionId && client != null
    fun connect(address: String, token: String) {
        check(client == null && !state.busy) { "기존 MCP 연결을 먼저 종료하세요." }
        val owner = RemoteMcpClient(address, token)
        val id = UUID.randomUUID().toString()
        client = owner; connectionId = id
        state = RemoteMcpWorkspace.State(id, owner.url, busy = true, status = "서버·도구 목록 확인 중")
        changed()
        worker.execute {
            val result = runCatching { owner.discover() }
            main.post {
                if (client !== owner) return@post
                result.fold({
                    state = RemoteMcpWorkspace.State(id, owner.url, it, false, "도구 ${it.size}개 조회됨 · 실행하지 않음")
                }, {
                    disconnect("MCP 연결 또는 목록 조회 실패 · 주소·인증·지원 버전을 확인하세요.")
                })
                changed()
            }
        }
    }
    /** A refreshed catalog is a new reviewed identity, even with identical names.
     * Retire all grants and offers before any server request. */
    fun refreshCatalog(expectedId: String) {
        val owner = checkNotNull(client) { "MCP 서버를 먼저 연결하세요." }
        check(!state.busy && state.id == expectedId && owns(expectedId)) { "현재 MCP 연결을 확인하세요." }
        val id = UUID.randomUUID().toString()
        connectionId = id
        grant = null; offers.clear(); aiTools = emptySet()
        state = RemoteMcpWorkspace.State(id, owner.url, busy = true, status = "도구 목록 갱신 중 · 기존 허용 해제")
        changed()
        worker.execute {
            val result = runCatching { owner.refreshCatalog() }
            main.post {
                if (client !== owner || connectionId != id) return@post
                result.fold({
                    state = RemoteMcpWorkspace.State(id, owner.url, it, false, "도구 ${it.size}개 갱신됨 · 다시 선택 및 허용하세요.")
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
            .put("request_id", "remote-mcp:" + UUID.randomUUID())
    }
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
    private fun clearConsent() {
        grant = null; offers.clear(); aiTools = emptySet()
    }
    // A/B/A must not revive an old screen callback or approved proposal.
    // Rotate only the local reviewed identity, not the negotiated server session.
    fun retireSelection() {
        check(!state.busy)
        clearConsent()
        val id = UUID.randomUUID().toString()
        connectionId = id
        state = state.copy(id = id)
    }
    fun disconnect(message: String = "외부 MCP 연결 종료") {
        val owner = client
        client = null; connectionId = ""; runningTask = ""
        clearConsent()
        owner?.close()
        state = RemoteMcpWorkspace.State(status = message)
        changed()
    }
    fun close() { disconnect(); worker.shutdownNow() }
}
