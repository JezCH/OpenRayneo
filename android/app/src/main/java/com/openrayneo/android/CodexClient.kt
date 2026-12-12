// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.os.Handler
import android.os.Looper
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.TimeUnit

internal class CodexClient(private val settings: AppSettings, private val changed: () -> Unit,
    private val bindPcTurn: (String, String) -> Boolean,
    private val recoverPcTurn: (String, String) -> Unit,
    private val hasCompletedPcTurn: (String) -> Boolean,
    private val finalAnswer: (String, String) -> Unit) {
    data class Request(val id: Any, val method: String, val params: JSONObject, val details: String)
    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().pingInterval(25, TimeUnit.SECONDS).build()
    private var socket: WebSocket? = null
    private var generation = 0
    private var nextID = 0
    private class PendingRpc(val complete: (JSONObject) -> Unit, val failed: (String) -> Unit)
    private val pending = mutableMapOf<Int, PendingRpc>()
    private var threadID: String? = null
    private var connectionScope: String? = null
    private var delegationContract: PcDelegation.WorkerContract? = null
    private fun scope(config: JSONObject): String = TaskReceiptBook.fingerprint("pc-connection-v1",
        config.optString("codexUrl"), config.optString("codexToken"), config.optString("codexCwd"))
    private fun resultReference(turn: String): String? {
        val scope = connectionScope ?: return null
        val thread = threadID ?: return null
        if (turn.isBlank()) return null
        return TaskReceiptBook.fingerprint("pc-turn-v1", scope, thread, turn)
    }
    private fun observeTerminal(turn: JSONObject) {
        val status = turn.optString("status")
        if (status !in setOf("completed", "failed", "interrupted")) return
        resultReference(turn.optString("id"))?.let { recoverPcTurn(it, status) }
    }
    private var turnID: String? = null
    // A server notification can precede the local turn/start response. Only
    // the exact RPC-accepted turn owns this phone request's answer permit.
    private class LocalStart(val delegationId: String? = null, val done: ((Result<JSONObject>) -> Unit)? = null,
                             val contract: PcDelegation.WorkerContract? = null) {
        var accepted: String? = null; var terminal: JSONObject? = null; var stopRequested = false
    }
    private class Preflight(val id: String, val done: (Result<JSONObject>) -> Unit)
    private var preflight: Preflight? = null
    private var localStart: LocalStart? = null
    private val retiredTurns = linkedSetOf<String>()
    private fun ownsTurn(params: JSONObject): Boolean = connected && running &&
        threadID != null && params.optString("threadId") == threadID &&
        turnID != null && params.optString("turnId") == turnID && localStart?.terminal == null
    private val messages = linkedMapOf<String, String>()
    private val items = linkedMapOf<String, JSONObject>()
    val requests = mutableListOf<Request>()
    var connected = false; private set
    var running = false; private set
    var status = "컴퓨터가 아직 연결되지 않음"; private set
    var answer = ""; private set
    var question = ""; private set

    // Phone-side evidence for the currently selected PC thread. A queued
    // WebSocket write or a lost connection is not a remote completion.
    private enum class WorkEvidence { NONE, SUBMITTED, ACTIVE, COMPLETED, INTERRUPTED, FAILED, UNKNOWN }
    private var workEvidence = WorkEvidence.NONE
    private var latestCompletedReference: String? = null
    // Only the current thread's last completed EDITH delegation. Do not fall
    // back to a different task, incomplete output, or an old connection.
    fun delegationAnswer(maxChars: Int = 1000): String {
        val config = settings.read()
        if (!connected || connectionScope != scope(config) || threadID != config.optString("codexThread"))
            return "PC 실행기를 다시 연결해 현재 세션을 확인하세요."
        if (running || preflight != null) return "현재 PC 작업 결과가 아직 확정되지 않았습니다."
        val reference = latestCompletedReference
        if (workEvidence != WorkEvidence.COMPLETED || reference == null || !hasCompletedPcTurn(reference))
            return "현재 PC 세션의 마지막 완료 작업이 EDITH 위임 기록과 일치하지 않습니다. PC 실행기에서 확인하세요."
        if (answer.isBlank()) return "PC 서버 완료 보고 · 답변 원문 미확인. PC 실행기에서 확인하세요."
        val limit = maxChars.coerceIn(60, 1000)
        val heading = "PC 위임 결과(서버 보고) · 효과 별도 확인\n"
        val suffix = "\n전체: PC 실행기"
        val room = (limit - heading.length - suffix.length - 1).coerceAtLeast(1)
        val excerpt = answer.take(room).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
        return heading + excerpt + (if (answer.length > excerpt.length) "…" + suffix else "")
    }
    fun workStatus(): String {
        val observed = when (workEvidence) {
            WorkEvidence.NONE -> if (connected) "확인된 최근 PC 작업 없음" else "PC 작업 상태 미조회"
            WorkEvidence.SUBMITTED -> "요청 전송 대기열 등록 · 서버 접수 미확인"
            WorkEvidence.ACTIVE -> if (connected) "서버 작업 접수 · 완료 미확인" else "연결 끊김 · 결과 미확인"
            WorkEvidence.COMPLETED -> "서버 완료 보고 · 실제 효과 별도 확인"
            WorkEvidence.INTERRUPTED -> "서버 중지 보고 · 이미 실행된 변경은 별도 확인"
            WorkEvidence.FAILED -> "서버 실패 보고 · 실제 효과 별도 확인"
            WorkEvidence.UNKNOWN -> "결과 미확인 · 재연결하여 기존 스레드 확인"
        }
        return "PC: " + (if (connected) "연결됨" else "미연결") + " · " + observed +
            (if (connected) " · 승인·응답 대기 ${requests.size}건" else " · 현재 승인 상태 미확인")
    }
    private fun terminalEvidence(status: String): WorkEvidence = when (status) {
        "completed" -> WorkEvidence.COMPLETED
        "interrupted" -> WorkEvidence.INTERRUPTED
        "failed" -> WorkEvidence.FAILED
        else -> WorkEvidence.UNKNOWN
    }
    private fun loseWorkEvidence() {
        if (workEvidence == WorkEvidence.SUBMITTED || workEvidence == WorkEvidence.ACTIVE)
            workEvidence = WorkEvidence.UNKNOWN
    }

    fun connect() {
        close()
        val config = settings.read()
        val endpoint = config.optString("codexUrl").trim()
        val uri = URI(endpoint)
        require(uri.scheme == "wss" || (uri.scheme == "ws" && uri.host in setOf("127.0.0.1", "localhost", "::1"))) {
            "컴퓨터 주소는 wss://를 사용하세요. USB 포워딩은 ws://127.0.0.1:4500"
        }
        require(uri.userInfo == null && uri.query == null && uri.fragment == null) { "주소에 토큰을 넣지 마세요" }
        val token = config.optString("codexToken")
        check(token.isNotBlank()) { "먼저 컴퓨터 연결 토큰을 설정하세요" }
        val session = generation
        status = "컴퓨터에 연결 중…"; changed()
        socket = http.newWebSocket(okhttp3.Request.Builder().url(endpoint).header("Authorization", "Bearer $token").build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { main.post {
                    if (session != generation) return@post
                    rpc("initialize", JSONObject().put("clientInfo", JSONObject().put("name", "openrayneo_android")
                        .put("title", "OpenRayneo Android").put("version", BuildConfig.VERSION_NAME))) {
                        send(JSONObject().put("method", "initialized"))
                        openThread(config)
                    }
                } }
                override fun onMessage(webSocket: WebSocket, text: String) { main.post {
                    if (session != generation) return@post
                    try { receive(JSONObject(text)) } catch (_: Exception) { status = "컴퓨터 메시지 파싱 실패"; changed() }
                } }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { main.post {
                    if (session == generation) disconnected("컴퓨터 연결 실패. 서비스, 네트워크, 토큰을 확인하세요${response?.let { " (HTTP ${it.code})" } ?: ""}")
                } }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { main.post {
                    if (session == generation) disconnected("컴퓨터 연결이 닫혔습니다. 다시 연결하면 세션이 복구되며 작업은 자동으로 재전송되지 않습니다")
                } }
            })
    }

    private fun openThread(config: JSONObject) {
        val saved = config.optString("codexThread").takeIf { it.isNotBlank() }
        val params = JSONObject().put("approvalPolicy", "on-request").put("approvalsReviewer", "user").put("sandbox", "workspace-write")
        val cwd = config.optString("codexCwd").trim()
        if (cwd.isNotEmpty()) params.put("cwd", cwd)
        if (saved != null) params.put("threadId", saved)
        rpc(if (saved == null) "thread/start" else "thread/resume", params) { result ->
            val thread = result.getJSONObject("thread")
            val id = thread.getString("id")
            if (saved != null && saved != id) {
                disconnected("PC 복구 스레드가 일치하지 않습니다 · 결과 미확인")
                return@rpc
            }
            var accepted = false
            settings.editStored { current ->
                // Do not attach a reply from an earlier endpoint/token/workspace to a new one.
                if (listOf("codexUrl", "codexToken", "codexCwd").all { current.optString(it) == config.optString(it) }) {
                    current.put("codexThread", id)
                    accepted = true
                }
            }
            if (!accepted) {
                close()
                status = "컴퓨터 연결 설정이 변경되었습니다 · 다시 연결하세요"
                changed()
                return@rpc
            }
            threadID = id
            connectionScope = scope(config)
            delegationContract = PcDelegation.workerContract(result, cwd)
            connected = true
            val turns = thread.optJSONArray("turns")
            if (saved != null && turns != null) for (index in 0 until turns.length())
                turns.optJSONObject(index)?.let(::observeTerminal)
            val last = turns?.optJSONObject(turns.length() - 1)
            running = last?.optString("status") == "inProgress" || thread.optJSONObject("status")?.optString("type") == "active"
            turnID = if (running) last?.optString("id")?.takeIf { it.isNotBlank() } else null
            workEvidence = when {
                running -> if (turnID != null) WorkEvidence.ACTIVE else WorkEvidence.UNKNOWN
                last == null -> WorkEvidence.NONE
                else -> terminalEvidence(last.optString("status"))
            }
            latestCompletedReference = if (workEvidence == WorkEvidence.COMPLETED && last != null)
                resultReference(last.optString("id")) else null
            messages.clear(); answer = ""; question = ""
            last?.optJSONArray("items")?.let { items -> for (i in 0 until items.length()) acceptItem(items.getJSONObject(i)) }
            status = if (running) "컴퓨터에서 실행 중인 작업을 복구함" else "Codex 연결됨, 작업 전송 가능"
            changed()
        }
    }

    fun prepareDelegation(text: String, requestId: String): JSONObject {
        check(connected && !running && preflight == null && localStart == null) { "PC 실행기를 연결하고 기존 작업을 확인하세요." }
        require(text.length in 1..2000 && requestId.isNotBlank())
        val config = settings.read()
        check(connectionScope == scope(config)) { "PC 연결 설정이 변경되었습니다 · 다시 연결하세요." }
        val contract = checkNotNull(delegationContract) {
            "PC 작업 폴더·OpenAI 공급자·사용자 승인·샌드박스가 확인되지 않았습니다. PC 설정을 확인하고 다시 연결하세요."
        }
        return JSONObject().put("request_id", requestId).put("text", text)
            .put("connection_generation", generation).put("thread_id", checkNotNull(threadID))
            .put("endpoint", config.optString("codexUrl")).put("workspace", contract.workspace)
            .put("review_notice", "PC의 별도 Codex 계정과 작업 공간에 이 요청만 전달합니다. 추가 결제·자동 충전이 꺼져 있는지 확인하세요. 구독 포함 사용량과 추가 크레딧 상태 미확인 시 실행하지 않습니다. PC는 확인된 작업 폴더와 사용자 승인 정책, 일반 처리 등급을 사용합니다.")
    }
    fun executeDelegation(args: JSONObject, allowed: () -> Boolean, submitted: () -> Unit, done: (Result<JSONObject>) -> Unit) {
        val id = args.getString("request_id")
        val contract = checkNotNull(delegationContract) { "PC 작업 정책 미확인 · 실행하지 않았습니다." }
        fun targetCurrent(): Boolean {
            val config = settings.read()
            return allowed() && connected && !running && localStart == null && delegationContract === contract &&
                connectionScope == scope(config) && generation == args.optInt("connection_generation", -1) && threadID == args.optString("thread_id") &&
                config.optString("codexThread") == threadID && config.optString("codexUrl") == args.optString("endpoint") &&
                config.optString("codexCwd") == args.optString("workspace")
        }
        check(preflight == null && targetCurrent()) { "PC 연결 또는 승인 대상이 변경되었습니다 · 실행하지 않았습니다." }
        val ticket = Preflight(id, done)
        preflight = ticket
        fun fail(message: String) {
            if (preflight !== ticket) return
            preflight = null
            done(Result.failure(IllegalStateException(message)))
            changed()
        }
        val unavailable = "PC 구독 포함 사용량을 확인하지 못했습니다 · 실행하지 않았습니다."
        rpc("account/read", JSONObject().put("refreshToken", false), onFailure = { fail(unavailable) }) account@{ account ->
            if (preflight !== ticket) return@account
            if (!targetCurrent() || account.optJSONObject("account")?.optString("type") != "chatgpt") {
                fail(unavailable); return@account
            }
            rpc("account/rateLimits/read", JSONObject().put("threadId", threadID).put("supportsLunaReserve", false),
                onFailure = { fail(unavailable) }) limits@{ limits ->
                if (preflight !== ticket) return@limits
                if (!targetCurrent() || !PcDelegation.includedUsageOnly(limits)) { fail(unavailable); return@limits }
                preflight = null
                try { startTurn(args.getString("text"), LocalStart(id, done, contract), submitted) }
                catch (error: Exception) { done(Result.failure(error)) }
            }
        }
    }
    fun cancelDelegation(requestId: String) {
        preflight?.takeIf { it.id == requestId }?.let { preflight = null; changed() }
        if (localStart?.delegationId == requestId) cancel()
    }
    fun submit(text: String) = startTurn(text, LocalStart())
    private fun startTurn(text: String, start: LocalStart, submitted: () -> Unit = {}) {
        check(connected && !running && preflight == null) { "컴퓨터를 연결하고 현재 작업이 끝날 때까지 기다리세요" }
        val id = checkNotNull(threadID)
        check(localStart == null) { "이전 PC 요청의 서버 접수 확인을 기다리세요" }
        localStart = start
        latestCompletedReference = null
        turnID = null; items.clear(); requests.clear()
        question = text; answer = ""; messages.clear(); running = true; workEvidence = WorkEvidence.SUBMITTED
        status = "컴퓨터에서 처리 중…"; changed()
        val params = JSONObject().put("threadId", id).put("input", JSONArray().put(JSONObject().put("type", "text")
            .put("text", KoreanLanguage.withAnswerPolicy(text, settings.read().optString("answerLanguage")))))
        start.contract?.applyTo(params)
        val sent = rpc("turn/start", params) {
            if (localStart !== start || !connected) return@rpc
            val accepted = it.getJSONObject("turn").getString("id")
            if (accepted.isBlank() || accepted in retiredTurns || (turnID != null && turnID != accepted)) {
                disconnected("PC 요청과 서버 턴이 일치하지 않습니다 · 재연결하여 결과를 확인하세요")
                return@rpc
            }
            start.accepted = accepted
            // The RPC reply, not a guessed latest turn or a queued write, authorizes this binding.
            start.delegationId?.let { delegation ->
                val reference = resultReference(accepted)
                if (reference == null || !bindPcTurn(delegation, reference))
                    status = "PC 작업 접수 · 재연결 결과 참조 저장 미확인"
            }
            turnID = accepted
            workEvidence = WorkEvidence.ACTIVE
            val terminal = start.terminal
            if (terminal != null) finishTurn(terminal)
            else if (start.stopRequested) cancel()
            changed()
        }
        if (sent) submitted()
    }
    fun cancel() {
        if (!connected || !running || localStart?.terminal != null) return
        val start = localStart
        if (start != null && start.accepted == null) { start.stopRequested = true; return }
        val turn = turnID ?: return
        rpc("turn/interrupt", JSONObject().put("threadId", threadID).put("turnId", turn),
            onFailure = { message -> if (turnID == turn && running) { status = message; changed() } }) {
            if (turnID == turn && running) { status = "컴퓨터 작업 중지를 요청함"; changed() }
        }
    }
    fun newConversation() {
        check(!running) { "먼저 현재 컴퓨터 작업을 종료하세요" }
        close(); settings.editStored { it.remove("codexThread") }; connect()
    }
    fun reply(request: Request, result: JSONObject) {
        check(ownsTurn(request.params) && requests.any { it === request }) { "해당 요청은 만료되었습니다" }
        send(JSONObject().put("id", request.id).put("result", result))
        requests.remove(request); changed()
    }

    private fun receive(message: JSONObject) {
        if (message.has("id") && !message.has("method")) {
            val callback = pending.remove(message.getInt("id")) ?: return
            if (message.has("error")) callback.failed("Codex：${message.getJSONObject("error").optString("message")}")
            else callback.complete(message.optJSONObject("result") ?: JSONObject())
            return
        }
        val method = message.optString("method")
        val params = message.optJSONObject("params") ?: JSONObject()
        if (!message.has("id") && method == "account/updated" && preflight != null) {
            val ticket = preflight; preflight = null
            ticket?.done?.invoke(Result.failure(IllegalStateException("PC 계정이 변경되었습니다 · 실행하지 않았습니다.")))
            changed(); return
        }
        if (message.has("id")) {
            if (method in setOf("item/commandExecution/requestApproval", "item/fileChange/requestApproval", "item/tool/requestUserInput")) {
                if (!ownsTurn(params)) {
                    send(JSONObject().put("id", message.get("id")).put("error", JSONObject().put("code", -32602)
                        .put("message", "Approval is not for the current confirmed thread/turn")))
                    return
                }
                if (requests.any { it.id == message.get("id") }) return
                val item = items[params.optString("itemId")]
                val details = listOfNotNull(params.optString("reason").takeIf { it.isNotBlank() && it != "null" },
                    params.optString("cwd").takeIf { it.isNotBlank() && it != "null" }?.let { "디렉터리: $it" },
                    params.optString("command").takeIf { it.isNotBlank() && it != "null" },
                    item?.optJSONArray("changes")?.toString(2),
                    params.optString("grantRoot").takeIf { it.isNotBlank() && it != "null" }?.let { "파일 접근 범위: $it" })
                    .joinToString("\n\n").ifBlank { "컴퓨터에서 이 작업의 세부 내용을 확인한 뒤 허용 여부를 결정하세요." }
                requests += Request(message.get("id"), method, params, details); status = "컴퓨터 작업이 응답을 기다립니다"; changed()
            } else send(JSONObject().put("id", message.get("id")).put("error", JSONObject().put("code", -32601).put("message", "Unsupported client request")))
            return
        }
        if (!connected || threadID == null || params.optString("threadId") != threadID) return
        when (method) {
            "turn/started" -> {
                val id = params.getJSONObject("turn").getString("id")
                if (id.isBlank() || id in retiredTurns || localStart?.terminal != null ||
                    (turnID != null && turnID != id)) return
                if (turnID == null && localStart == null) {
                    // A turn started by another client is visible, but it has
                    // no locally submitted answer permit or previous output.
                    messages.clear(); items.clear(); requests.clear(); question = ""; answer = ""
                }
                latestCompletedReference = null
                running = true; turnID = id; workEvidence = WorkEvidence.ACTIVE; status = "컴퓨터에서 처리 중…"
            }
            "item/agentMessage/delta" -> {
                if (!ownsTurn(params)) return
                val id = params.optString("itemId")
                messages[id] = (messages[id].orEmpty() + params.optString("delta")).takeLast(24000)
                answer = messages.values.joinToString("\n\n").takeLast(24000)
            }
            "item/started", "item/completed" -> {
                if (!ownsTurn(params)) return
                val item = params.getJSONObject("item")
                if (item.optString("type") in setOf("fileChange", "commandExecution")) {
                    items[item.optString("id")] = item
                    while (items.size > 32) items.remove(items.keys.first())
                }
                if (method == "item/completed") acceptItem(item)
            }
            "turn/completed" -> {
                val turn = params.getJSONObject("turn")
                // Do not apply an old terminal notification to a newer turn.
                if (turnID == null || turn.optString("id") != turnID) {
                    // A historical terminal notification may reconcile only a previously bound receipt.
                    observeTerminal(turn)
                    return
                }
                val start = localStart
                if (start != null && start.accepted == null) {
                    // Keep submission closed to new requests until the exact
                    // RPC response correlates this terminal event.
                    if (start.terminal == null) start.terminal = JSONObject(turn.toString())
                    requests.clear()
                    status = "PC 종료 회신 수신 · 원래 요청 ID 대조 중"
                } else finishTurn(turn)
            }
            "error" -> status = "Codex：${params.optJSONObject("error")?.optString("message").orEmpty()}"
        }
        changed()
    }
    private fun finishTurn(turn: JSONObject) {
        val id = turn.optString("id")
        if (id != turnID) return
        val start = localStart?.takeIf { it.accepted == id }
        // Terminal items may provide the final text when deltas were absent.
        turn.optJSONArray("items")?.let { values ->
            for (i in 0 until values.length()) values.optJSONObject(i)?.takeIf { it.optString("type") == "agentMessage" }?.let(::acceptItem)
        }
        retiredTurns.add(id)
        while (retiredTurns.size > 16) retiredTurns.remove(retiredTurns.first())
        running = false; turnID = null; localStart = null; requests.clear(); items.clear()
        workEvidence = terminalEvidence(turn.optString("status"))
        latestCompletedReference = if (workEvidence == WorkEvidence.COMPLETED) resultReference(id) else null
        status = when (workEvidence) {
            WorkEvidence.COMPLETED -> "컴퓨터 작업 완료 보고"
            WorkEvidence.INTERRUPTED -> "컴퓨터 작업 중지 보고"
            WorkEvidence.FAILED -> "컴퓨터 작업 실패 보고"
            else -> "컴퓨터 작업 결과 미확인"
        }
        if (start?.done != null) start.done.invoke(Result.success(JSONObject().put("pcStatus", turn.optString("status"))
            .put("pcTurnId", id).put("readBack", false).put("answer", if (workEvidence == WorkEvidence.COMPLETED) answer else "")))
        else if (start != null) finalAnswer(question, if (workEvidence == WorkEvidence.COMPLETED) answer else "")
        observeTerminal(turn)
    }
    private fun acceptItem(item: JSONObject) {
        if (item.optString("type") == "userMessage") {
            val content = item.optJSONArray("content")
            if (content != null) question = (0 until content.length()).mapNotNull { index ->
                content.optJSONObject(index)?.takeIf { it.optString("type") == "text" }?.optString("text")
            }.joinToString("\n")
        }
        if (item.optString("type") == "agentMessage") {
            messages[item.optString("id")] = item.optString("text").takeLast(24000)
            answer = messages.values.joinToString("\n\n").takeLast(24000)
        }
    }
    private fun rpc(method: String, params: JSONObject, onFailure: ((String) -> Unit)? = null,
                    complete: (JSONObject) -> Unit): Boolean {
        val id = ++nextID
        pending[id] = PendingRpc(complete, onFailure ?: ::disconnected)
        if (socket?.send(JSONObject().put("id", id).put("method", method).put("params", params).toString()) != true) {
            pending.remove(id); disconnected("컴퓨터 연결을 사용할 수 없습니다. 다시 연결해 상태를 확인하세요"); return false
        }
        main.postDelayed({ pending.remove(id)?.failed?.invoke("컴퓨터 요청 시간 초과: $method. 다시 연결해 상태를 확인하세요") }, 30_000)
        return true
    }
    private fun send(message: JSONObject) { check(socket?.send(message.toString()) == true) { "컴퓨터 연결을 사용할 수 없음" } }
    private fun disconnected(message: String) {
        val start = localStart
        val checking = preflight
        preflight = null
        loseWorkEvidence()
        generation++; socket?.cancel(); socket = null; connected = false; running = false
        pending.clear(); requests.clear(); items.clear(); retiredTurns.clear()
        threadID = null; connectionScope = null; delegationContract = null; latestCompletedReference = null; turnID = null; localStart = null; status = message
        checking?.done?.invoke(Result.failure(IllegalStateException("PC 연결이 끊겼습니다 · 실행하지 않았습니다.")))
        if (start?.done != null) start.done.invoke(Result.failure(IllegalStateException("PC 실행 결과 미확인 · 기존 스레드를 확인하세요. 자동 재실행하지 않습니다.")))
        else if (start != null) finalAnswer(question, "") // revoke only the outstanding local answer permit
        changed()
    }
    fun close() = disconnected("컴퓨터 미연결")
}
