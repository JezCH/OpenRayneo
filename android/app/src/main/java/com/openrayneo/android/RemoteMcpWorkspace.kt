// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.os.Handler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import org.json.JSONArray
import java.util.UUID
import java.util.concurrent.Executors

/** Resident connections are independent. Default is the selected catalog;
 * explicit multi-catalog consent permits only individually granted tools. */
internal class RemoteMcpWorkspace(private val main: Handler, private val changed: () -> Unit) {
    companion object {
        const val TASK = "remote_mcp_call"
        const val MAX_CONNECTIONS = 4
    }
    data class State(val id: String = "", val endpoint: String = "", val tools: List<RemoteMcpClient.Tool> = emptyList(),
                     val busy: Boolean = false, val status: String = "외부 MCP 미연결", val webhook: Boolean = false)
    data class ConnectionRow(val key: String, val number: Int, val state: State)
    private class Slot(val key: String, val number: Int, val connection: RemoteMcpConnection)
    private data class Target(val owner: RemoteMcpConnection, val childOfferId: String,
                              val connectionId: String, val name: String, val number: Int)
    private data class CombinedOffer(val id: String, val targets: Map<String, Target>)
    private val combinedOffers = linkedMapOf<SelectedTurnWork.Origin, CombinedOffer>()
    var multiCatalog by mutableStateOf(false); private set
    @Volatile private var eligibleOwners: List<RemoteMcpConnection> = emptyList()
    private fun updateScope() {
        combinedOffers.clear()
        eligibleOwners = (if (multiCatalog) slots.map { it.connection } else listOfNotNull(selectedOwner))
            .filterNot { it.state.webhook }
    }
    private var slots by mutableStateOf(emptyList<Slot>())
    private var selected by mutableStateOf<Slot?>(null)
    // Worker-side authorization never reads the Compose selection snapshot.
    @Volatile private var selectedOwner: RemoteMcpConnection? = null
    private var emptyState by mutableStateOf(State())
    val state: State get() = selected?.connection?.state ?: emptyState
    val connections: List<ConnectionRow> get() = slots.map { ConnectionRow(it.key, it.number, it.connection.state) }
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
        updateScope()
        changed()
    }

    fun setMultiCatalog(expectedId: String, enabled: Boolean) {
        check(state.id == expectedId && slots.none { it.connection.state.busy }) { "현재 MCP 연결 상태를 확인하세요." }
        if (multiCatalog == enabled) return
        require(!enabled || slots.count { !it.connection.state.webhook } >= 2) { "두 MCP 서버 이상 연결하세요." }
        eligibleOwners = emptyList()
        combinedOffers.clear()
        // Changing the disclosure scope never carries old tool consent forward.
        slots.forEach { it.connection.retireSelection() }
        multiCatalog = enabled
        updateScope()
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
        previous?.retireSelection(preserveConsent = multiCatalog && !previous.state.webhook)
        selected = next
        selectedOwner = next?.connection
        emptyState = State(status = if (slots.isEmpty()) "외부 MCP 미연결" else "서버를 선택하거나 새 연결을 추가하세요.")
        updateScope()
        changed()
    }

    fun connect(address: String, token: String) = addConnection(address) { it.connect(address, token) }

    fun registerWebhook(draft: RemoteMcpClient.WebhookDraft) =
        addConnection(draft.url) { it.registerWebhook(draft) }

    private fun addConnection(address: String, initialize: (RemoteMcpConnection) -> Unit) {
        check(selected == null && slots.size < MAX_CONNECTIONS) { "새 서버를 선택하거나 기존 연결을 종료하세요." }
        val endpoint = RemoteMcpClient.endpoint(address)
        check(slots.none { it.connection.state.endpoint == endpoint }) { "이미 연결한 주소입니다. 기존 서버를 선택하세요." }
        lateinit var slot: Slot
        val connection = RemoteMcpConnection(main) { childChanged(slot) }
        val number = (1..MAX_CONNECTIONS).first { candidate -> slots.none { it.number == candidate } }
        slot = Slot(UUID.randomUUID().toString(), number, connection)
        slots = slots + slot
        selected = slot
        selectedOwner = connection
        updateScope()
        try {
            initialize(connection)
        } catch (e: Exception) {
            slots = slots - slot
            selectedOwner = null
            selected = null
            connection.close()
            updateScope()
            changed()
            throw e
        }
    }

    fun owns(id: String): Boolean = selectedOwner?.owns(id) == true
    private fun grantedOwners(args: JSONObject): List<RemoteMcpConnection> =
        when {
            !args.has("transport") -> eligibleOwners
            args.optString("transport") == "webhook-post" -> listOfNotNull(selectedOwner)
            else -> emptyList()
        }
    fun ownsGrant(args: JSONObject, profile: AiModelSelection.Profile?): Boolean =
        grantedOwners(args).any { it.ownsGrant(args, profile) }
    fun aiToolsFor(profile: AiModelSelection.Profile?): Set<String> =
        selectedOwner?.aiToolsFor(profile).orEmpty()
    fun approvedToolsFor(key: String, profile: AiModelSelection.Profile?): Set<String> =
        slots.singleOrNull { it.key == key }?.connection?.takeIf { it in eligibleOwners || it === selectedOwner }
            ?.aiToolsFor(profile).orEmpty()
    fun approvedCount(profile: AiModelSelection.Profile?): Int =
        (eligibleOwners + listOfNotNull(selectedOwner)).distinct().sumOf { it.aiToolsFor(profile).size }
    fun setAiTool(expectedId: String, name: String, enabled: Boolean, profile: AiModelSelection.Profile?) {
        val owner = active()
        check(owner.state.webhook || owner in eligibleOwners) { "외부 도구 연결 상태를 확인하세요." }
        if (enabled && name !in owner.aiToolsFor(profile))
            require(approvedCount(profile) < 4) { "선택 AI에 허용할 외부 도구는 전체 최대 4개입니다." }
        owner.setAiTool(expectedId, name, enabled, profile)
    }
    fun aiOffer(profile: AiModelSelection.Profile?, origin: SelectedTurnWork.Origin,
                transport: RemoteMcpTurn.Transport = RemoteMcpTurn.Transport.MCP): JSONObject {
        combinedOffers.remove(origin)
        slots.forEach { it.connection.forgetOffer(origin) }
        if (transport == RemoteMcpTurn.Transport.WEBHOOK) {
            val owner = active()
            check(owner.state.webhook) { "현재 선택된 웹훅을 확인하고 AI 사용을 허용하세요." }
            return owner.aiOffer(profile, origin, transport)
        }
        if (!multiCatalog) {
            val owner = active()
            check(owner in eligibleOwners && !owner.state.webhook) { "MCP 서버를 선택하세요. 웹훅 요청과 MCP 요청은 구분됩니다." }
            return owner.aiOffer(profile, origin, transport)
        }
        check(slots.none { it.connection.state.busy }) { "외부 MCP 연결 상태를 확인하세요." }
        val catalog = JSONArray()
        val targets = linkedMapOf<String, Target>()
        for (slot in slots.sortedBy { it.number }) {
            val owner = slot.connection
            if (owner !in eligibleOwners || owner.state.webhook || owner.aiToolsFor(profile).isEmpty()) continue
            val child = owner.aiOffer(profile, origin)
            val tools = child.getJSONArray("tools")
            for (i in 0 until tools.length()) {
                val tool = tools.getJSONObject(i)
                val alias = "mcp_${slot.number}_${i + 1}"
                val name = tool.getString("name")
                check(alias !in targets)
                targets[alias] = Target(owner, child.getString("offer_id"), owner.state.id, name, slot.number)
                // Deliberately share only a numbered server label and the consented schema,
                // never endpoint, credentials or the connection ID.
                catalog.put(JSONObject().put("name", alias).put("server", "서버 ${slot.number}")
                    .put("remoteName", name).put("description", tool.getString("description"))
                    .put("inputSchema", tool.getJSONObject("inputSchema")))
            }
        }
        require(targets.size in 1..4 && catalog.toString().length <= 16_384) {
            "허용된 외부 MCP 도구가 없거나 규격이 너무 큽니다. 도구 수를 줄이세요."
        }
        val id = UUID.randomUUID().toString()
        combinedOffers[origin] = CombinedOffer(id, targets.toMap())
        while (combinedOffers.size > 8) combinedOffers.remove(combinedOffers.keys.first())
        return JSONObject().put("offer_id", id).put("tools", catalog).put("transport", transport.wire)
    }
    fun aiProposal(args: JSONObject, profile: AiModelSelection.Profile?, origin: SelectedTurnWork.Origin,
                   transport: RemoteMcpTurn.Transport = RemoteMcpTurn.Transport.MCP): JSONObject {
        if (transport == RemoteMcpTurn.Transport.WEBHOOK) {
            val owner = active()
            check(owner.state.webhook) { "현재 선택된 웹훅이 변경되었습니다." }
            return owner.aiProposal(args, profile, origin, transport)
        }
        if (!multiCatalog) {
            val owner = active()
            check(owner in eligibleOwners && !owner.state.webhook) { "MCP 서버를 선택하세요." }
            return owner.aiProposal(args, profile, origin, transport)
        }
        val expected = combinedOffers[origin]
        check(expected != null && expected.id == args.getString("offer_id")) { "현재 대화의 외부 MCP 제안이 만료되었습니다." }
        // One proposal from the combined offer, even if the selected target rejects.
        combinedOffers.remove(origin)
        val target = expected.targets[args.getString("tool")] ?: error("현재 허용하지 않은 외부 MCP 도구입니다.")
        check(target.owner in eligibleOwners && target.owner.owns(target.connectionId)) { "MCP 연결 또는 허용이 변경되었습니다." }
        val local = JSONObject().put("offer_id", target.childOfferId).put("tool", target.name)
            .put("arguments", args.getJSONObject("arguments"))
        return target.owner.aiProposal(local, profile, origin, transport).put("server_number", target.number)
    }
    fun proposal(toolName: String, arguments: JSONObject): JSONObject = active().proposal(toolName, arguments)
    fun refreshCatalog(expectedId: String) = active().refreshCatalog(expectedId)
    fun rememberTask(id: String) { taskId = id }
    fun execute(args: JSONObject, allowed: () -> Boolean, finish: (Result<JSONObject>) -> Unit,
                watchCheckpoint: ((JSONObject) -> Boolean)? = null) {
        val id = args.getString("connection_id")
        val candidates = if (args.has("grant_id")) grantedOwners(args) else listOfNotNull(selectedOwner)
        val owner = candidates.singleOrNull { it.owns(id) } ?: error("승인된 MCP 연결이 종료되었거나 변경되었습니다.")
        owner.execute(args, allowed, { result ->
            finish(result.map { value ->
                if (args.has("server_number")) value.put("server_number", args.getInt("server_number"))
                else value
            })
        }, watchCheckpoint)
    }
    fun cancel(requestId: String) { slots.toList().forEach { it.connection.cancel(requestId) } }
    fun disconnect(expectedId: String) {
        check(owns(expectedId)) { "현재 MCP 연결이 변경되었습니다." }
        active().disconnect()
    }
    fun disconnectAll() {
        val previous = slots
        eligibleOwners = emptyList(); combinedOffers.clear()
        selectedOwner = null; selected = null; slots = emptyList(); multiCatalog = false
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
    private data class Offer(val id: String, val grantId: String, val connectionId: String,
                             val transport: RemoteMcpTurn.Transport)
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

    fun forgetOffer(origin: SelectedTurnWork.Origin) { offers.remove(origin) }
    private fun matchesTransport(transport: RemoteMcpTurn.Transport): Boolean =
        client?.let { it.isWebhook == (transport == RemoteMcpTurn.Transport.WEBHOOK) } == true

    fun aiOffer(profile: AiModelSelection.Profile?, origin: SelectedTurnWork.Origin,
                transport: RemoteMcpTurn.Transport = RemoteMcpTurn.Transport.MCP): JSONObject {
        check(matchesTransport(transport)) { "외부 도구 전송 방식 불일치" }
        val approved = grant?.takeIf { it.profile == profile } ?: error("외부 도구 화면에서 현재 AI에 사용할 도구를 허용하세요.")
        check(!state.busy && owns(state.id)) { "외부 MCP 연결 상태를 확인하세요." }
        val tools = state.tools.filter { it.name in approved.names }.map {
            JSONObject().put("name", it.name).put("description", it.description).put("inputSchema", JSONObject(it.schema))
        }
        val catalog = org.json.JSONArray(tools)
        require(tools.size == approved.names.size && catalog.toString().length <= 16_384) { "허용된 도구 규격이 너무 큽니다. 도구 수를 줄이세요." }
        val id = UUID.randomUUID().toString()
        offers.remove(origin)
        offers[origin] = Offer(id, approved.id, state.id, transport)
        while (offers.size > 8) offers.remove(offers.keys.first())
        return JSONObject().put("offer_id", id).put("tools", catalog).put("transport", transport.wire)
    }

    fun aiProposal(args: JSONObject, profile: AiModelSelection.Profile?, origin: SelectedTurnWork.Origin,
                   transport: RemoteMcpTurn.Transport): JSONObject {
        val approved = grant?.takeIf { it.profile == profile } ?: error("외부 MCP 도구 허용 또는 선택 AI가 변경되었습니다.")
        val expected = offers[origin]
        check(expected != null && expected.id == args.getString("offer_id") && expected.grantId == approved.id &&
            expected.transport == transport && matchesTransport(transport) && owns(expected.connectionId)) {
            "현재 대화의 외부 도구 제안이 아니거나 만료되었습니다."
        }
        val name = args.getString("tool")
        check(name in approved.names) { "현재 허용되지 않은 외부 MCP 도구입니다." }
        // The offer is single-use even if admission subsequently fails.
        offers.remove(origin)
        return proposal(name, args.getJSONObject("arguments")).put("grant_id", approved.id)
    }
    private fun matchesProposalTransport(args: JSONObject): Boolean =
        client?.let { if (it.isWebhook) args.optString("transport") == "webhook-post" else !args.has("transport") } == true
    private fun ownsGrantedTool(args: JSONObject): Boolean =
        owns(args.optString("connection_id")) && matchesProposalTransport(args) &&
            grant?.let { it.id == args.optString("grant_id") && args.optString("tool") in it.names } == true
    fun ownsGrant(args: JSONObject, profile: AiModelSelection.Profile?): Boolean =
        ownsGrantedTool(args) && grant?.profile == profile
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
    fun registerWebhook(draft: RemoteMcpClient.WebhookDraft) {
        check(client == null && !state.busy)
        val owner = RemoteMcpClient(draft.url, draft.token, draft.tool)
        val id = UUID.randomUUID().toString()
        client = owner; connectionId = id
        state = RemoteMcpWorkspace.State(id, owner.url, listOf(draft.tool),
            status = "웹훅 등록됨 · 아직 전송하지 않음", webhook = true)
        changed()
    }

    /** A refreshed catalog is a new reviewed identity, even with identical names.
     * Retire all grants and offers before any server request. */
    fun refreshCatalog(expectedId: String) {
        val owner = checkNotNull(client) { "MCP 서버를 먼저 연결하세요." }
        check(!state.webhook && !state.busy && state.id == expectedId && owns(expectedId)) { "현재 MCP 연결을 확인하세요." }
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
            .apply { if (state.webhook) put("transport", "webhook-post") }
            .put("request_id", "remote-mcp:" + UUID.randomUUID())
    }
    fun execute(args: JSONObject, allowed: () -> Boolean, finish: (Result<JSONObject>) -> Unit,
                watchCheckpoint: ((JSONObject) -> Boolean)? = null) {
        val owner = checkNotNull(client) { "MCP 연결 종료 · 실행하지 않음" }
        val id = args.getString("connection_id")
        check(allowed() && owns(id) && args.getString("endpoint") == state.endpoint && !state.busy) { "MCP 연결 또는 승인 변경 · 실행하지 않음" }
        check(matchesProposalTransport(args) && (!args.has("grant_id") || ownsGrantedTool(args))) {
            "검토한 외부 도구 전송 방식 또는 허용이 변경되었습니다."
        }
        val tool = state.tools.singleOrNull { it.name == args.getString("tool") } ?: error("검토한 외부 도구가 없습니다.")
        val arguments = JSONObject(args.getJSONObject("arguments").toString())
        owner.validate(tool, arguments)
        val requestId = args.getString("request_id")
        runningTask = requestId
        state = state.copy(busy = true, status = "승인된 외부 도구 호출 중")
        changed()
        worker.execute {
            val result = runCatching {
                check(allowed() && owns(id) && client === owner &&
                    (!args.has("grant_id") || ownsGrantedTool(args)))
                fun wrap(response: JSONObject): JSONObject {
                    require(response.optJSONArray("content") != null || response.optJSONObject("structuredContent") != null) { "MCP 결과 형식 미확인" }
                    require(!response.has("isError") || response.opt("isError") is Boolean) { "MCP 오류 상태 형식 미확인" }
                    // Remote claims are data, never trusted verification flags at the receipt root.
                    return JSONObject().put("remoteResponse", response).put("remoteToolError", response.optBoolean("isError"))
                        .put("readBack", false)
                }
                val current = { allowed() && owns(id) && client === owner && (!args.has("grant_id") || ownsGrantedTool(args)) }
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
    private fun clearConsent() {
        grant = null; offers.clear(); aiTools = emptySet()
    }
    // A/B/A must not revive an old screen callback or approved proposal.
    // Rotate only the local reviewed identity, not the negotiated server session.
    fun retireSelection(preserveConsent: Boolean = false) {
        check(!state.busy)
        if (preserveConsent) offers.clear() else clearConsent()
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
