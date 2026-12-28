// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.os.Handler
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** A distinct interactive question is already admitted by this assistant, independent of its input device. */
internal class AssistantQuestionBusy : IllegalStateException("EDITH가 다른 질문에 응답 중입니다. 완료 후 다시 질문해 주세요.")
internal class AssistantQuestionCancelled : IllegalStateException("EDITH 질문을 중지했습니다. 이미 실행된 작업은 유지됩니다.")
/** Opaque transient request identity for UI status and targeted cancellation, never exported as conversation data. */
internal data class AssistantQuestionState(val id: String, val fromVoice: Boolean)

/** Bind inherited private dialogue to the exact originating ticket and wire
 * history. This is not the separately approved manual-reference path. */
internal fun bindInheritedMemoryHistory(ticket: ChatContinuity.Ticket?, text: String,
                                        kind: String, lifetime: Long, input: JSONObject?): (() -> Boolean)? {
    if (ticket == null) return null
    val payload = requireNotNull(input)
    require(ticket.memoryEnabled && ticket.hasMemory && !ticket.consumed && ticket.question == text &&
        kind == "hint" && lifetime > 0 && payload.optString("purpose") == "explicit_question" &&
        !payload.has("references") && !payload.optBoolean("backfill") &&
        payload.optString("source") == (if (ticket.wearable) "NATIVE" else "") &&
        payload.optString("question") == text)
    val exactHistory = OrdinaryContextPolicy.hash(ToolTaskReceipts.canonical(ChatContinuityStore.json(ticket.turns)))
    val current = {
        ticket.current() && runCatching {
            payload.optJSONArray("history")?.let { OrdinaryContextPolicy.hash(ToolTaskReceipts.canonical(it)) } == exactHistory &&
                payload.optString("question") == text && payload.optString("purpose") == "explicit_question" &&
                !payload.has("references") && !payload.optBoolean("backfill") &&
                payload.optString("source") == (if (ticket.wearable) "NATIVE" else "")
        }.getOrDefault(false) && ticket.current()
    }
    check(current()) { "공유 기억의 동의 또는 원본 대화가 변경되었습니다" }
    return current
}

/** Encrypted Agent outbox. Offline queued work survives phone/service restarts. */
internal class DshRelay(private val main: Handler, private val repository: ConversationRepository,
    private val restored: (String, String, JSONObject) -> Unit, private val selectedConfig: () -> JSONObject, private val selectedTool: SelectedToolExecutor,
    private val receipts: () -> RelayTaskReceipts = { AgentRelayReceipts.current() },
    private val profileCurrent: (JSONObject) -> Boolean = { false },
    private val profileRevision: () -> String? = { null }, private val progress: (String) -> Unit) {
    private val directInference = DirectModelInference(toolMemoryCurrent = { name, payload ->
        when (name) {
            "memory_reference" -> MemoryReferenceSearch.currentPayload(payload, repository.referenceSnapshot())
            "about_you_read" -> profileCurrent(payload)
            else -> false
        }
    }, toolMemoryRevision = { name -> if (name == "about_you_read") profileRevision() else null })
    private data class Request(val id: String, val text: String, val context: String,
        val complete: (Result<String>) -> Unit, val kind: String, val input: JSONObject?,
        var state: String = "queued", var session: String = "", var claimedAt: Long = 0L, var answer: String? = null, var delivered: Boolean = false, val createdAt: Long = System.currentTimeMillis(), val hintDeadline: Long = 0L,
        val preview: ((String) -> Unit)? = null, val previewGate: HintStreamPolicy.Gate = HintStreamPolicy.Gate(),
        var modelRoute: AgentProbePolicy.ModelRoute? = null,
        var automaticContext: (() -> OrdinaryContextPolicy.Prepared<JSONObject>?)? = null,
        var memoryAllowed: (() -> Boolean)? = null,
        var inheritedMemoryAllowed: (() -> Boolean)? = null,
        val queuedSinceElapsed: Long = SystemClock.elapsedRealtime(), val direct: Boolean = false,
        /** Whether an answer may be kept at all: memory-attached and no-history questions never are. */
        var answerRetained: Boolean = true, private val restoredRow: Boolean = false,
        private val wakeEntry: RelayDiagnosticExport.WakeEntry? = null,
        var diagnosticTextAllowed: Boolean = true) {
        val privateMemory: Boolean get() = memoryAllowed != null || inheritedMemoryAllowed != null
        fun memoryResponseCurrent(): Boolean =
            inheritedMemoryAllowed?.let { runCatching(it).getOrDefault(false) } != false &&
                memoryAllowed?.let { runCatching(it).getOrDefault(false) } != false &&
                inheritedMemoryAllowed?.let { runCatching(it).getOrDefault(false) } != false
        val evidence = RelayDiagnosticExport.Evidence(restoredRow)
        fun diagnosticMetadata() = evidence.render(RelayDiagnosticExport.source(kind, input != null,
            input?.optString("source").orEmpty(), input?.optString("purpose").orEmpty(), wakeEntry))
        val durableTask: Boolean get() = kind == "task" && hintDeadline == 0L && !direct
        val persistedRow: Boolean get() = hintDeadline == 0L && !direct
        val interactiveQuestion: Boolean get() = kind == "hint" && input?.optString("purpose") in setOf("korean_wake", "explicit_question", "draft_rewrite")
        val fromVoice: Boolean get() = input?.optString("source") == "NATIVE" || input?.optString("purpose") == "korean_wake"
        val explicitHint: Boolean get() = interactiveQuestion || (kind == "hint" && input?.optString("purpose") in setOf("record_followup", "agent_probe", "navigation_recovery"))
        fun json() = JSONObject().put("id", id).put("text", text).put("context", context).put("kind", kind).put("input", input)
            .put("state", state).put("sessionId", session).put("claimedAt", claimedAt).put("answer", answer).put("delivered", delivered).put("createdAt", createdAt)
    }
    private companion object {
        const val UNCLAIMED_TASK_MS = 120_000L
        const val MEMORY_RESPONSE_CHANGED = "기억 참조 범위가 변경되어 AI 응답을 표시하지 않습니다 · 이미 전송된 자료는 회수되지 않습니다"
    }
    private val lock = Object()
    private val requests = linkedMapOf<String, Request>()
    /** Rows the restore could not use; written back unchanged so no byte is lost. */
    private var carried: List<Any> = emptyList()
    /** What the last open of the outbox file had to set aside, retry or skip. */
    var recovery: RelayOutboxRecovery = RelayOutboxRecovery()
        private set
    @Volatile var diagnostic: (String) -> Unit = {}
    private val lastDiagnostic = mutableMapOf<String, String>()
    private val opened = repository.openAgentOutbox()
    @Volatile private var closed = false
    private fun current() = !closed && repository.ownsAgentOutbox(opened)
    init {
        val restoredRows = RelayOutboxRestore.rows(opened.items)
        carried = restoredRows.carried
        recovery = opened.recovery.copy(skippedRows = restoredRows.skipped)
        var historicalCancelled = false
        var claimsSettled = false
        restoredRows.rows.forEach { row ->
            val input = row.optJSONObject("input")
            val text = row.getString("text")
            val request = Request(row.getString("id"), text, row.getString("context"), { result ->
                result.onSuccess { restored(text, it, input ?: JSONObject()) }
            }, row.optString("kind", "task"), input, row.optString("state", "queued"), row.optString("sessionId"), row.optLong("claimedAt"), row.optString("answer").takeUnless { it == "null" }, row.optBoolean("delivered"), row.optLong("createdAt", row.optLong("claimedAt")), restoredRow = true)
            if (input?.optBoolean("backfill") == true && request.state in setOf("queued", "running")) {
                request.state = "cancelled"; historicalCancelled = true
            }
            requests[request.id] = request
            // A stale queued outbox snapshot may precede a durable receipt claim or cancellation.
            // Never offer a task again merely because the earlier snapshot says queued.
            if (request.durableTask && request.state == "queued") {
                val savedState = receipts().outboxState(request.id)
                if (savedState != null && savedState != RelayOutboxPolicy.QUEUED) {
                    request.state = savedState
                    claimsSettled = true
                }
            }
            if (request.state == "running") {
                // The Agent had taken this task and the phone never heard the answer: it may
                // already have run, so the outbox stops asserting an outcome instead of failing
                // it ten minutes after a claim it cannot observe. Never offered again.
                receipts().settleClaimedBeforeRestart(request.id)
                request.state = RelayOutboxPolicy.afterRestart(request.state)
                claimsSettled = true
            }
            // A terminal outbox row was committed before its receipt was settled. Repair
            // that crash window from the saved report, without claiming or running it again.
            if (request.durableTask && row.optString("state") == request.state) {
                when (request.state) {
                    RelayOutboxPolicy.COMPLETED -> if (request.answer != null) receipts().completed(request.id)
                    RelayOutboxPolicy.FAILED -> receipts().failed(request.id)
                }
                if (request.state == RelayOutboxPolicy.COMPLETED && request.delivered &&
                    receipts().execution(request.id) == TaskReceiptBook.Execution.COMPLETED)
                    receipts().noteDelivered(request.id)
            }
            if (request.state == "queued" && request.kind == "task") scheduleUnclaimed(request)
            if (row.optString("state") == "completed" && request.state == "completed" && !request.delivered && request.answer != null) deliver(request)
        }
        synchronized(lock) {
            expireUnclaimedTasks()
            // A file this open could not read is never replaced from the empty state it produced,
            // and a write that fails (no room) must not stop the service from starting either.
            if ((historicalCancelled || claimsSettled) && !recovery.writeBlocked) runCatching { persist() }
        }
    }
    private fun persist(writeOutbox: Boolean = true) {
        // The repository intentionally skips a write if its original bytes could not be read.
        // Do not trim the live map as if that skipped write had committed.
        check(current()) { "이전 AI 작업 세션이 종료되었습니다" }
        if (writeOutbox && recovery.writeBlocked) return
        // B4: only a row whose answer reached the caller and whose outcome is settled may be
        // forgotten; a claim without an outcome always stays, because the Agent can still report
        // how it ended. Both windows are sized here, and a row that still holds an outcome or an
        // undelivered answer is trimmed from the larger one only (RelayOutboxPolicy).
        val retained = requests.values.filter { writeOutbox || !it.persistedRow }
        val settled = retained.filter { RelayOutboxPolicy.forgettable(it.state, it.delivered) }
            .sortedBy { it.createdAt }
        val unresolved = retained.filter { RelayOutboxPolicy.unresolved(it.state, it.delivered) }
            .sortedBy { it.createdAt }
        val prune = (settled.filter { it.hintDeadline == 0L }.dropLast(RelayOutboxPolicy.KEEP_SETTLED) +
            settled.filter { it.hintDeadline > 0L }.dropLast(RelayOutboxPolicy.KEEP_HINT) +
            unresolved.dropLast(RelayOutboxPolicy.KEEP_UNRESOLVED))
        // Commit the retained snapshot before forgetting any live-map entry. A failed
        // save must leave the old answers and outcomes available for retry.
        if (writeOutbox) {
            val prunedIds = prune.mapTo(mutableSetOf()) { it.id }
            val items = JSONArray()
            requests.values.filter { it.persistedRow && it.id !in prunedIds }.forEach { items.put(it.json()) }
            carried.forEach { items.put(it) }
            repository.saveAgentOutbox(items, opened)
        }
        prune.forEach { requests.remove(it.id); lastDiagnostic.remove(it.id) }
        requests.values.forEach { r ->
            val stage = "createdAt=${r.createdAt} kind=${r.kind} state=${r.state} direct=${r.direct} delivered=${r.delivered}"
            if (lastDiagnostic.put(r.id, stage) != stage) runCatching { diagnostic(stage) }
        }
    }
    /** Publish a terminal report only after its outbox snapshot is saved. Retain the
     * prior state on failure so the same Agent report can be accepted again, not the task. */
    private fun commitTerminalReport(request: Request, state: String, answer: String? = request.answer, session: String = request.session) {
        check(!request.persistedRow || !recovery.writeBlocked) { "AI 작업 대기열을 저장할 수 없습니다 · 완료 보고를 다시 전달하세요" }
        val beforeState = request.state
        val beforeAnswer = request.answer
        val beforeSession = request.session
        request.state = state
        request.answer = answer
        request.session = session
        try {
            persist(writeOutbox = request.persistedRow)
        } catch (error: Exception) {
            request.state = beforeState
            request.answer = beforeAnswer
            request.session = beforeSession
            throw error
        }
    }
    fun submit(text: String, context: String, kind: String = "task", input: JSONObject? = null,
               hintLifetimeMs: Long = 0L, preview: ((String) -> Unit)? = null,
               automaticContext: (() -> OrdinaryContextPolicy.Prepared<JSONObject>?)? = null, toolPermission: (() -> Boolean)? = null,
               memoryAllowed: (() -> Boolean)? = null,
               observeToolResult: ((String, Result<JSONObject>) -> Unit)? = null,
               diagnosticWakeEntry: RelayDiagnosticExport.WakeEntry? = null,
               diagnosticTextAllowed: Boolean = true,
               replyCoachRecipient: AiModelSelection.Profile? = null,
               inheritedHistory: ChatContinuity.Ticket? = null,
               onResponseMemory: ((() -> Boolean) -> Unit)? = null,
               complete: (Result<String>) -> Unit): String {
        require(input?.optBoolean("backfill") != true) { "과거 보충 전사는 새 AI 업무 요청으로 실행하지 않습니다" }
        // This exclusion is a live-only policy; never admit an excluded row to durable storage.
        require(diagnosticTextAllowed || (kind == "hint" && hintLifetimeMs > 0L))
        // Ordinary explicit chat may need a longer reasoning window; passive hints still expire in 60s.
        val ordinaryChat = kind == "hint" && input?.optString("purpose") == "explicit_question" && input.optJSONArray("history") != null
        require(automaticContext == null || OrdinaryContextPolicy.eligible(kind, input?.optString("purpose").orEmpty(),
            input?.optJSONArray("history") != null, input?.has("references") == true, input?.optBoolean("backfill") == true, hintLifetimeMs))
        require(memoryAllowed == null || (kind == "hint" && hintLifetimeMs > 0L && input?.has("references") == true && toolPermission == null))
        check(memoryAllowed == null || memoryAllowed()) { "기억 전송 동의 또는 원본 상태가 변경되었습니다" }
        val inheritedMemoryAllowed = bindInheritedMemoryHistory(inheritedHistory, text, kind, hintLifetimeMs, input)
        val maxLifetime = if (ordinaryChat) MobileAgent.CHAT_TIMEOUT_MS else ProactiveHintPolicy.MAX_AGE_MS
        require(hintLifetimeMs in 0L..maxLifetime && (hintLifetimeMs == 0L || kind == "hint"))
        require(preview == null || (hintLifetimeMs > 0L && input?.optBoolean("streamHint") == true))
        require(observeToolResult == null || toolPermission != null) { "도구 결과 관찰은 명시적 도구 요청에만 허용됩니다" }
        val id = UUID.randomUUID().toString()
        if (input?.optString("recordId")?.isNotBlank() == true) input.put("derivedId", id)
        val config = selectedConfig()
        val useDirect = !AiModelSelection.legacy(config)
        val hasCoachReference = ReplyCoachPolicy.REFERENCE_FIELDS.any { (field, _) -> input?.has(field) == true }
        require(hasCoachReference == (replyCoachRecipient != null)) { "대화 참고 정보의 수신 모델 확인이 필요합니다." }
        if (input != null) for ((field, revision) in ReplyCoachPolicy.REFERENCE_FIELDS) {
            if (!input.has(field)) continue
            require(!diagnosticTextAllowed && input.optString("recordId").isNotBlank() &&
                input.optString("purpose").isBlank() && !input.has("references") && !input.has("history") &&
                useDirect && kind == "hint" && hintLifetimeMs > 0L &&
                ReplyCoachPolicy.contextAdmitted(input.optBoolean("realtimeHint"), input.optBoolean("replyCoach"),
                    input.optString("source"), input.optLong(revision), input.optBoolean("backfill"), toolPermission != null) &&
                automaticContext == null && memoryAllowed == null) { "대화 참고 정보는 현재 선택 모델의 실시간 응답 제안에만 사용할 수 있습니다." }
            val value = input.get(field) as? String ?: error("대화 참고 정보 형식 오류")
            ReplyCoachPolicy.validateReference(field, value)
        }
        val selectedProfile = if (useDirect) checkNotNull(AiModelSelection.direct(config)) {
            "선택 모델 연결 설정이 필요합니다."
        } else null
        val profile = selectedProfile?.let { primary ->
            AiModelSelection.forReplyCoach(primary, input, kind == "hint" && hintLifetimeMs > 0,
                tools = toolPermission != null, memory = automaticContext != null || memoryAllowed != null || inheritedMemoryAllowed != null)
        }
        val coachOverride = profile != selectedProfile
        if (coachOverride) check(AiModelSelection.coachRouteCompatible(checkNotNull(selectedProfile))) {
            "응답 제안 모델의 이용 조건을 확인하세요."
        }
        check(replyCoachRecipient == null || profile == replyCoachRecipient) { "상황 메모의 수신 모델이 변경되었습니다." }
        check(!useDirect || (kind == "hint" && hintLifetimeMs > 0)) {
            "선택 모델은 현재 대화 기반 앱 도구를 지원합니다. 별도 외부 Agent 작업은 기존 연결 방식에서 실행하세요."
        }
        require(input?.optString("purpose") != "draft_rewrite" ||
            (useDirect && kind == "hint" && hintLifetimeMs > 0L && !diagnosticTextAllowed &&
                toolPermission == null && automaticContext == null && memoryAllowed == null &&
                input?.keys()?.asSequence()?.toSet() == setOf("purpose"))) {
            "문장 편집은 선택 모델에만 원문을 전달하는 도구 없는 일회성 요청입니다."
        }
        require(input?.optString("purpose") != "navigation_recovery" ||
            (useDirect && profile != null && (profile.id == AiModelSelection.CHATGPT_PLAN ||
                SelectedModelTransport.routeOf(profile).kind == FreeModelAdmission.Kind.FREE) &&
                kind == "hint" && hintLifetimeMs > 0L && toolPermission == null &&
                automaticContext == null && memoryAllowed == null &&
                input?.keys()?.asSequence()?.toSet() == setOf("purpose"))) {
            "목적지 복구는 선택된 AI의 일회성 조회 제안만 허용합니다"
        }
        require(toolPermission == null || (useDirect && ordinaryChat && input?.has("references") != true &&
            (input?.optString("source").orEmpty() in setOf("", "NATIVE")) && input?.optBoolean("backfill") != true)) { "명시적인 현재 대화만 도구를 사용할 수 있습니다" }
        // The explicit AI task export reads the same row the turn ends in. A direct turn keeps its
        // answer only when the caller kept nothing sensitive out of it: memory-attached, no-history
        // and passive turns stay unkept, so the export says so instead of looking unanswered.
        val answerRetained = inheritedMemoryAllowed == null && memoryAllowed == null &&
            (!useDirect || (automaticContext == null && input?.has("references") != true &&
                input?.optString("purpose") == "explicit_question"))
        val request = Request(id, text, context, complete, kind, input,
            hintDeadline = if (hintLifetimeMs > 0L) SystemClock.elapsedRealtime() + hintLifetimeMs else 0L, preview = preview,
            automaticContext = automaticContext, memoryAllowed = memoryAllowed, inheritedMemoryAllowed = inheritedMemoryAllowed, direct = useDirect,
            state = if (useDirect) "running" else "queued", answerRetained = answerRetained && diagnosticTextAllowed,
            wakeEntry = diagnosticWakeEntry, diagnosticTextAllowed = diagnosticTextAllowed &&
                inheritedMemoryAllowed == null && automaticContext == null && memoryAllowed == null)
        synchronized(lock) {
            check(current()) { "이전 AI 작업 세션이 종료되었습니다" }
            expireHints()
            // Phone, native wake and Korean wake share this admission boundary.
            // Do not cancel or serialize durable tasks, passive hints, summaries or probes here.
            if (request.interactiveQuestion && interactiveQuestionActiveLocked()) throw AssistantQuestionBusy()
            if (request.hintDeadline > 0L && !request.explicitHint) {
                // Ambient updates may coalesce, but must never replace an explicit review or diagnostic.
                requests.values.filter { it.hintDeadline > 0L && !it.explicitHint && (it.state == "queued" || (it.direct && it.state == "running")) }.forEach { cancelHint(it) }
            }
            if (request.durableTask) {
                check(!recovery.writeBlocked) { "AI 작업 대기열을 저장할 수 없어 업무를 시작하지 않습니다 · 기존 파일 보존" }
                check(receipts().durable) { "AI 업무 영수증 저장소가 준비되지 않아 업무를 시작하지 않습니다" }
                when (val admission = receipts().admit(id, kind, text, input)) {
                    is RelayTaskReceipts.Admission.New -> Unit
                    is RelayTaskReceipts.Admission.Existing -> error("이미 기록된 AI 업무 ID · 다시 실행하지 않음")
                    is RelayTaskReceipts.Admission.Rejected -> error(admission.message)
                }
            }
            requests[request.id] = request
            try {
                persist(writeOutbox = request.persistedRow)
            } catch (error: Exception) {
                // No request may remain pollable after the submitting caller was refused.
                requests.remove(request.id); lastDiagnostic.remove(request.id)
                if (request.durableTask) receipts().ended(request.id, executed = false)
                throw error
            }
            lock.notifyAll()
        }
        if (request.hintDeadline > 0L) main.postDelayed({
            synchronized(lock) { expireHints(); lock.notifyAll() }
        }, hintLifetimeMs)
        if (profile != null) {
            // Never hand a direct request to the DSH poller. The selected profile
            // is immutable for this request, and replies from a previous selection are discarded.
            val accountEpoch = if (profile.id == AiModelSelection.CHATGPT_PLAN)
                ChatGptSubscription.memoryConsentEpoch() else null
            // The recipient guard is independent of the relay's running state:
            // a private reply can outlive the request, but not its account.
            val recipientCurrent = {
                runCatching { current() && AiModelSelection.direct(selectedConfig()) == selectedProfile &&
                    (!coachOverride || AiModelSelection.coachRouteCompatible(checkNotNull(selectedProfile))) &&
                    (accountEpoch == null || accountEpoch == ChatGptSubscription.memoryConsentEpoch()) }.getOrDefault(false)
            }
            val valid = {
                synchronized(lock) { current() && requests[id] === request && request.state == "running" &&
                    SystemClock.elapsedRealtime() < request.hintDeadline } &&
                    recipientCurrent() && runCatching {
                        (inheritedMemoryAllowed == null || inheritedMemoryAllowed()) &&
                        (memoryAllowed == null || memoryAllowed()) &&
                        (inheritedMemoryAllowed == null || inheritedMemoryAllowed()) && recipientCurrent()
                    }.getOrDefault(false)
            }
            val executor: SelectedToolExecutor? = toolPermission?.let { owner ->
                { name, args, allowed, completion ->
                    // This origin is minted by the admitted relay request, never the model.
                    // The server strips it before approval, execution and receipt fingerprinting.
                    val origin = SelectedTurnWork.Origin(id,
                        if (request.fromVoice) SelectedTurnWork.Channel.GLASSES else SelectedTurnWork.Channel.PHONE)
                    val step = synchronized(lock) {
                        if (!current() || requests[id] !== request) null
                        else request.evidence.startTool(name, name in ToolSchemaScope.ALL ||
                            name in setOf(PcDelegation.TASK, RemoteMcpTurn.OFFER, RemoteMcpTurn.CALL))
                    }
                    val returned = java.util.concurrent.atomic.AtomicBoolean(false)
                    selectedTool(name, origin.attach(args), { allowed() && owner() }, callback@{ result ->
                        // A duplicate callback must not revive a result observer or replace
                        // the first settled tool answer. The receipt owner settles separately.
                        if (!returned.compareAndSet(false, true)) return@callback
                        synchronized(lock) {
                            if (current() && requests[id] === request) {
                                val flags = RelayDiagnosticExport.FLAG_NAMES.mapNotNull { key ->
                                    (result.getOrNull()?.opt(key) as? Boolean)?.let { key to it }
                                }.toMap()
                                request.evidence.toolReturned(step, result.isSuccess, flags)
                            }
                        }
                        // The selected tool server completes on the main thread. Report the
                        // actual settled tool value before a later model synthesis can race it.
                        if (observeToolResult != null && result.isSuccess) {
                            runCatching {
                                if (allowed() && owner()) observeToolResult(name, result)
                            }.onFailure { diagnostic("selected-tool-observer-failed") }
                        }
                        completion(result)
                    })
                }
            }
            // Only connections the user saved can take over a free turn whose provider ran out of
            // quota. The selected profile itself is never replaced while it still has room.
            val alternates = if (coachOverride || input?.optString("purpose") in setOf("navigation_recovery", "draft_rewrite") ||
                input?.has(ReplyCoachPolicy.CONTEXT_FIELD) == true ||
                input?.has(ReplyCoachPolicy.CHOICE_FIELD) == true) emptyList()
                else runCatching { AiModelSelection.profiles(selectedConfig()).filter { it.configured } }
                    .getOrDefault(emptyList<AiModelSelection.Profile>())
            val directPreview: ((String) -> Unit)? =
                if (preview != null && executor == null && automaticContext == null && memoryAllowed == null &&
                    input?.optString("source") == "REALTIME" && input.optBoolean("realtimeHint") &&
                    input.optBoolean("streamHint") && !input.optBoolean("replyCoach")) { text ->
                    val accepted = synchronized(lock) {
                        if (requests[id] !== request || request.state != "running") null
                        else request.previewGate.accept(text, SystemClock.elapsedRealtime())
                    }
                    if (accepted != null) main.post {
                        // Recheck exact request, expiry, selected model and UI ownership.
                        if (valid()) request.preview?.invoke(accepted)
                    }
                } else null
            synchronized(lock) {
                if (current() && requests[id] === request && request.state == "running")
                    request.evidence.mark(RelayDiagnosticExport.Evidence.Boundary.DIRECT_SUBMIT)
            }
            directInference.submit(id, profile, text, context, input, automaticContext, valid, executor,
                alternates = alternates, timing = request.evidence.modelTiming, preview = directPreview,
                inheritedMemoryCurrent = inheritedMemoryAllowed) { rawResult ->
                synchronized(lock) {
                    if (current() && requests[id] === request && request.state == "running")
                        request.evidence.mark(RelayDiagnosticExport.Evidence.Boundary.DIRECT_RETURN)
                }
                main.post {
                    // The repository/consent can change after the inference worker finishes
                    // but before this posted callback delivers a reply to the phone or HUD.
                    val result = rawResult.mapCatching { it.verifyMemory() }
                    val accepted = synchronized(lock) {
                        if (!current() || requests[id] !== request || request.state != "running") false
                        else if (!valid()) {
                            cancelHint(request, if (memoryAllowed != null || inheritedMemoryAllowed != null)
                                "기억 전송 동의 또는 원본 상태가 변경되었거나 요청이 만료되었습니다 · 이미 전송한 자료는 회수되지 않습니다"
                                else "선제 힌트 만료 또는 대체")
                            false
                        }
                        else {
                            val completed = result.getOrNull()
                            request.state = if (result.isSuccess) "completed" else "failed"
                            request.evidence.mark(RelayDiagnosticExport.Evidence.Boundary.DIRECT_SETTLED)
                            request.evidence.modelTiming.endTurn(SystemClock.elapsedRealtime() - request.queuedSinceElapsed)
                            result.exceptionOrNull()?.let(request.evidence::failed)
                            // Link the answer to the row exactly where the external-Agent branch
                            // keeps it. A direct row is never persisted, so this stays in memory
                            // and the ephemeral/no-outbox policy is unchanged.
                            if (completed?.containsMemory == true) {
                                request.answerRetained = false
                                request.diagnosticTextAllowed = false
                            }
                            if (request.answerRetained)
                                request.answer = completed?.text?.trim()?.takeIf { it.isNotEmpty() }
                            if (completed != null && toolPermission != null)
                                input?.put("directUsedTools", completed.usedTools)?.put("nativeNavPending", completed.navigationPending)
                            if (input?.optString("purpose") == "agent_probe") {
                                result.getOrNull()?.reportedModel?.let { actual ->
                                    request.modelRoute = AgentProbePolicy.ModelRoute.from(profile.label, actual,
                                        if (input.optString("probeRoute") == "ambient") "ambient_default" else "default")
                                }
                            }
                            request.automaticContext = null
                            request.memoryAllowed = null
                            request.inheritedMemoryAllowed = null
                            persist(writeOutbox = false)
                            true
                        }
                    }
                    if (accepted) {
                        // Why this provider answered (and which free candidates were refused) stays
                        // in the diagnostics line as fixed vocabulary: no text, URL or key.
                        result.getOrNull()?.route?.let { route -> runCatching { diagnostic("route=" + route) } }
                        result.exceptionOrNull()?.let { error ->
                            // Fixed categories only: never copy a server body, URL,
                            // credentials, or conversation content into diagnostics.
                            val category = RelayDiagnosticExport.failureCategory(error)
                            runCatching { diagnostic("createdAt=${request.createdAt} direct-failure=$category class=${error.javaClass.simpleName}") }
                        }
                        val deliveryResult = result.mapCatching { answer ->
                            answer.verifyMemory()
                            val guard = answer.responseMemoryGuard()
                            if (guard != null || memoryAllowed != null) {
                                val responseCurrent = {
                                    recipientCurrent() &&
                                        guard?.let { runCatching(it).getOrDefault(false) } != false &&
                                        memoryAllowed?.let { runCatching(it).getOrDefault(false) } != false &&
                                        recipientCurrent()
                                }
                                OrdinaryContextPolicy.requireResponseCurrent(responseCurrent, answer.usedTools)
                                onResponseMemory?.invoke(responseCurrent)
                            }
                            answer.text
                        }
                        complete(deliveryResult)
                        // Match the relay path: delivered means the completion callback
                        // returned, not that a physical HUD displayed the answer.
                        synchronized(lock) {
                            if (current() && requests[id] === request)
                                request.evidence.mark(RelayDiagnosticExport.Evidence.Boundary.CALLBACK_RETURN)
                            if (current() && deliveryResult.isSuccess) { request.delivered = true; persist(writeOutbox = false) }
                        }
                    }
                }
            }
        } else if (kind == "task") scheduleUnclaimed(request)
        return id
    }
    private fun deliver(request: Request, ephemeralAnswer: String? = null) { main.post {
        if (!current()) return@post
        val result = synchronized(lock) {
            val allowed = request.memoryResponseCurrent()
            request.memoryAllowed = null
            request.inheritedMemoryAllowed = null
            if (!allowed) {
                request.state = RelayOutboxPolicy.CANCELLED
                request.answer = null
                Result.failure<String>(IllegalStateException(MEMORY_RESPONSE_CHANGED))
            } else Result.success(ephemeralAnswer ?: request.answer.orEmpty())
        }
        request.complete(result)
        if (result.isFailure) return@post
        synchronized(lock) {
            if (!current()) return@synchronized
            request.delivered = true
            if (requests[request.id] === request)
                request.evidence.mark(RelayDiagnosticExport.Evidence.Boundary.CALLBACK_RETURN)
            receipts().noteDelivered(request.id)
            // The callback already returned; do not crash the service or execute it again
            // in this process merely because the delivery marker could not be saved.
            runCatching {
                check(!request.persistedRow || !recovery.writeBlocked)
                persist(writeOutbox = request.persistedRow)
            }.onFailure {
                runCatching { diagnostic("outbox-delivery-save-failed") }
            }
        }
    } }
    // Call only under lock. Transient hints never survive a service restart.
    private fun cancelHint(request: Request, reason: String = "선제 힌트 만료 또는 대체") {
        if (request.direct) {
            request.evidence.modelTiming.endTurn(SystemClock.elapsedRealtime() - request.queuedSinceElapsed)
            directInference.cancel(request.id)
        }
        request.state = "cancelled"
        request.automaticContext = null
        request.memoryAllowed = null
        request.inheritedMemoryAllowed = null
        main.post { request.complete(Result.failure(if (request.input?.optBoolean("realtimeHint") == true)
            RealtimeHintCancelled(reason) else IllegalStateException(reason))) }
    }
    // Do not replay a durable task that was never claimed in a reasonable time. A task that was
    // claimed is not replayed either; its claim is followed by the timeout below, which records
    // an unknown outcome rather than a failure.
    private fun remainingUnclaimed(request: Request): Long {
        val wallAge = System.currentTimeMillis() - request.createdAt
        val elapsedAge = SystemClock.elapsedRealtime() - request.queuedSinceElapsed
        if (wallAge < 0L || elapsedAge < 0L) return 0L
        return (UNCLAIMED_TASK_MS - maxOf(wallAge, elapsedAge)).coerceAtLeast(0L)
    }
    private fun expireUnclaimedTasks() {
        if (!current()) return
        val expired = requests.values.filter { it.kind == "task" && it.state == "queued" && remainingUnclaimed(it) == 0L }
        if (expired.isEmpty()) return
        expired.forEach { request ->
            if (request.direct) directInference.cancel(request.id)
            if (request.hintDeadline == 0L) receipts().ended(request.id, executed = false)
            request.state = "cancelled"; request.automaticContext = null
            main.post { request.complete(Result.failure(IllegalStateException("외부 Agent가 2분 안에 업무를 수신하지 않아 취소했습니다. 다시 요청하세요."))) }
        }
        // A failed cancellation save must not terminate the service during startup/timer
        // processing. The receipt's cancellation still prevents re-offering a stale row.
        runCatching { persist() }.onFailure { runCatching { diagnostic("outbox-expiry-save-failed") } }
        lock.notifyAll()
    }
    private fun scheduleUnclaimed(request: Request) {
        main.postDelayed({ synchronized(lock) { expireUnclaimedTasks() } }, remainingUnclaimed(request))
    }
    private fun expireHints() {
        if (!current()) return
        expireUnclaimedTasks()
        val now = SystemClock.elapsedRealtime()
        requests.values.filter { it.hintDeadline > 0L && it.state in setOf("queued", "running") &&
            ProactiveHintPolicy.remaining(now, it.hintDeadline) == 0L }.forEach { cancelHint(it) }
    }
    private fun scheduleTimeout(request: Request) {
        val timeout = if (request.kind == "task") 600_000L else 90_000L
        val remaining = (request.claimedAt + timeout - System.currentTimeMillis()).coerceAtLeast(0)
        main.postDelayed({
            val expired = synchronized(lock) {
                if (current() && requests[request.id] === request && request.state == "running") {
                    // The Agent took the task and never reported the end. That is not a failure:
                    // the task may have run, so it becomes an unknown outcome and is not retried.
                    if (request.hintDeadline == 0L) receipts().ended(request.id, executed = true)
                    request.state = RelayOutboxPolicy.stoppedState(claimed = true)
                    persist(writeOutbox = request.persistedRow); true
                } else false
            }
            if (expired) request.complete(Result.failure(IllegalStateException(
                "외부 Agent 처리 결과를 확인할 수 없습니다 · DSH에서 이번 작업을 확인하세요 · 자동으로 다시 실행하지 않습니다")))
        }, remaining)
    }
    // A refused durable request must not sit at the front of every poll and starve
    // unrelated questions. No payload was handed over. Keep a recorded claim unknown
    // if the receipt could not be cancelled; otherwise close the unclaimed request.
    private fun refuseHandoff(request: Request, reason: String, cancelReceipt: Boolean): JSONObject {
        if (cancelReceipt) receipts().ended(request.id, executed = false)
        request.state = if (cancelReceipt)
            receipts().outboxState(request.id)?.takeUnless { it == RelayOutboxPolicy.QUEUED }
                ?: RelayOutboxPolicy.CANCELLED
        else RelayOutboxPolicy.CANCELLED
        val saved = !recovery.writeBlocked && runCatching { persist() }.isSuccess
        if (!saved) runCatching { diagnostic("outbox-handoff-refusal-save-failed") }
        main.post { request.complete(Result.failure(IllegalStateException(reason +
            if (saved) " · 외부 Agent에 전달하지 않았습니다" else " · 외부 Agent에 전달하지 않았습니다 · 저장 상태를 확인하세요"))) }
        lock.notifyAll()
        return JSONObject().put("request", JSONObject.NULL)
    }

    fun next(memoryFenceClient: Boolean = false, authorized: () -> Boolean): JSONObject {
        if (!current() || !AiModelSelection.legacy(selectedConfig())) return JSONObject().put("request", JSONObject.NULL)
        val deadline = System.currentTimeMillis() + 20_000
        val selected = synchronized(lock) {
            expireHints()
            while (current() && authorized() && requests.values.none { RelayOutboxPolicy.offerable(it.state) }) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) return JSONObject().put("request", JSONObject.NULL)
                lock.wait(minOf(remaining, 1_000))
                expireHints()
            }
            check(current() && authorized()) { "Agent 엔드포인트가 닫혔거나 토큰이 변경됨" }
            if (!AiModelSelection.legacy(selectedConfig())) return JSONObject().put("request", JSONObject.NULL)
            expireHints()
            // Explicit/durable tasks take precedence over suggestions.
            val request = requests.values.firstOrNull { RelayOutboxPolicy.offerable(it.state) && it.hintDeadline == 0L }
                ?: requests.values.firstOrNull { RelayOutboxPolicy.offerable(it.state) && it.explicitHint }
                ?: requests.values.firstOrNull { RelayOutboxPolicy.offerable(it.state) }
                ?: return JSONObject().put("request", JSONObject.NULL)
            val hintRemaining = if (request.hintDeadline > 0L)
                ProactiveHintPolicy.remaining(SystemClock.elapsedRealtime(), request.hintDeadline) else 0L
            if (request.hintDeadline > 0L && hintRemaining == 0L) {
                cancelHint(request)
                return JSONObject().put("request", JSONObject.NULL)
            }
            if (!request.memoryResponseCurrent()) {
                cancelHint(request, "기억 전송 대상 또는 원본이 변경되어 전달하지 않았습니다")
                return JSONObject().put("request", JSONObject.NULL)
            }
            if (request.durableTask) {
                if (recovery.writeBlocked) return refuseHandoff(request,
                    "AI 작업 대기열을 저장할 수 없습니다", cancelReceipt = false)
                if (!receipts().durable) return refuseHandoff(request,
                    "AI 업무 영수증 저장소가 준비되지 않았습니다", cancelReceipt = false)
                // Legacy queued rows may not have receipts. Admit the same stored request,
                // then commit its claim BEFORE any payload can leave the phone.
                when (val admission = receipts().admit(request.id, request.kind, request.text, request.input)) {
                    is RelayTaskReceipts.Admission.New -> Unit
                    is RelayTaskReceipts.Admission.Existing -> {
                        if (admission.execution != TaskReceiptBook.Execution.QUEUED) {
                            request.state = receipts().outboxState(request.id) ?: RelayOutboxPolicy.UNKNOWN
                            main.post { request.complete(Result.failure(IllegalStateException("이미 인수되었거나 종료된 AI 업무 · 다시 실행하지 않음"))) }
                            runCatching { persist() }
                            return JSONObject().put("request", JSONObject.NULL)
                        }
                    }
                    is RelayTaskReceipts.Admission.Rejected -> return refuseHandoff(request,
                        admission.message, cancelReceipt = false)
                }
                if (receipts().claimed(request.id) != null) return refuseHandoff(request,
                    "AI 업무 인수 상태를 저장할 수 없습니다", cancelReceipt = true)
            }
            request.state = "running"; request.claimedAt = System.currentTimeMillis()
            try {
                persist(writeOutbox = request.persistedRow)
            } catch (error: Exception) {
                // A receipt claim is durable but the payload has NOT been returned. Fail
                // closed; after restart even an older queued snapshot cannot be replayed.
                if (request.durableTask) return refuseHandoff(request,
                    "AI 업무 인수를 저장하지 못했습니다", cancelReceipt = true)
                else {
                    request.state = RelayOutboxPolicy.CANCELLED
                    main.post { request.complete(Result.failure(error)) }
                }
                throw error
            }
            if (request.hintDeadline == 0L) {
                scheduleTimeout(request)
                main.post { if (current()) progress("로컬 외부 Agent가 수신함. 휴대폰 작업과 승인은 Agent 앱에서 확인하세요") }
            }
            val provider = request.automaticContext
            request.automaticContext = null
            if (provider == null) {
                if ((request.memoryAllowed != null || request.inheritedMemoryAllowed != null) && (!request.memoryResponseCurrent() || !authorized())) {
                    cancelHint(request, "기억 전송 동의 또는 연결이 변경되어 전달하지 않았습니다")
                    return JSONObject().put("request", JSONObject.NULL)
                }
                // Keep the exact manual grant until the answer reaches the caller.
                if (request.memoryAllowed != null || request.inheritedMemoryAllowed != null) request.answerRetained = false
                return response(request, hintRemaining, memoryFenceClient = memoryFenceClient)
            }
            request to provider
        }
        // Search only after an authenticated client claims the explicit question. No expensive
        // repository traversal under the lock, and no attachment to the durable outbox.
        val (request, provider) = selected
        val prepared = runCatching { provider() }.getOrNull()
        return synchronized(lock) {
            if (!current()) return@synchronized JSONObject().put("request", JSONObject.NULL)
            expireHints()
            if (!authorized()) {
                if (request.state == "running") cancelHint(request)
                error("Agent 엔드포인트가 닫혔거나 토큰이 변경됨")
            }
            if (requests[request.id] !== request || request.state != "running")
                return@synchronized JSONObject().put("request", JSONObject.NULL)
            val remaining = ProactiveHintPolicy.remaining(SystemClock.elapsedRealtime(), request.hintDeadline)
            if (remaining == 0L) {
                cancelHint(request)
                return@synchronized JSONObject().put("request", JSONObject.NULL)
            }
            // Only the already prepared, still permitted bounded payload may
            // leave the phone. If permission changed, continue the question alone.
            val automatic = prepared?.current()
            if (!current()) return@synchronized JSONObject().put("request", JSONObject.NULL)
            if (!authorized() || !AiModelSelection.legacy(selectedConfig()) || !request.memoryResponseCurrent()) {
                cancelHint(request)
                return@synchronized JSONObject().put("request", JSONObject.NULL)
            }
            val finalRemaining = ProactiveHintPolicy.remaining(SystemClock.elapsedRealtime(), request.hintDeadline)
            if (finalRemaining == 0L) {
                cancelHint(request)
                return@synchronized JSONObject().put("request", JSONObject.NULL)
            }
            if (automatic != null) {
                // The transient reply can quote approved source text. Keep only the
                // per-request validity guard, not a reusable answer or outbox row.
                request.memoryAllowed = checkNotNull(prepared)::isCurrent
                request.answerRetained = false
            }
            response(request, finalRemaining, automatic, memoryFenceClient)
        }
    }
    private fun response(request: Request, hintRemaining: Long, automatic: JSONObject? = null,
                         memoryFenceClient: Boolean): JSONObject {
        // The authenticated local receiver must implement the pre-model-send
        // check. A capability flag is not proof of its external account.
        if (request.hintDeadline > 0L && (request.privateMemory || request.input?.has("references") == true)) {
            if (!request.privateMemory || !memoryFenceClient) {
                cancelHint(request, "기억 참조 자료를 전달하지 않았습니다 · DSH 플러그인의 기억 전송 검증 지원을 확인하거나 기억 없이 요청하세요")
                return JSONObject().put("request", JSONObject.NULL)
            }
        }
        val seconds = if (request.hintDeadline > 0L) (hintRemaining + 999L) / 1000L else if (request.kind == "task") 600L else 90L
        val payload = request.json().put("createdFor", "openrayneo").put("expiresInSeconds", seconds)
        if (request.privateMemory) payload.put("memoryFenceRequired", true)
        if (automatic != null) {
            val input = JSONObject(checkNotNull(request.input).toString()).put("automaticContext", automatic)
            payload.put("input", input)
        }
        if (!request.memoryResponseCurrent()) {
            cancelHint(request, MEMORY_RESPONSE_CHANGED)
            return JSONObject().put("request", JSONObject.NULL)
        }
        return JSONObject().put("request", payload)
    }
    /** Recheck at the HTTP writer, not just when constructing its response. */
    fun authorizeHandoff(payload: JSONObject, authorized: () -> Boolean): Boolean = synchronized(lock) {
        val id = payload.optJSONObject("request")?.optString("id") ?: return@synchronized true
        val request = requests[id] ?: return@synchronized false
        if (request.hintDeadline == 0L) return@synchronized true
        val allowed = runCatching {
            current() && authorized() && AiModelSelection.legacy(selectedConfig()) &&
                (!request.privateMemory || payload.optJSONObject("request")?.optBoolean("memoryFenceRequired") == true) &&
                !request.direct && request.state == "running" &&
                ProactiveHintPolicy.remaining(SystemClock.elapsedRealtime(), request.hintDeadline) > 0L &&
                request.memoryResponseCurrent()
        }.getOrDefault(false)
        if (!allowed && request.state == "running") cancelHint(request, MEMORY_RESPONSE_CHANGED)
        allowed
    }
    fun list(): JSONArray = synchronized(lock) { expireUnclaimedTasks(); JSONArray(requests.values.map { request ->
        JSONObject().put("id", request.id).put("state", request.state).put("kind", request.kind).put("sessionId", request.session)
            .put("claimedAt", request.claimedAt).put("createdAt", request.createdAt).put("recordId", request.input?.optString("recordId"))
            .put("backfill", request.input?.optBoolean("backfill") ?: false)
    }) }
    fun probeModelRoute(id: String?): AgentProbePolicy.ModelRoute? = synchronized(lock) { id?.let { requests[it]?.modelRoute } }
    fun status(id: String): JSONObject = synchronized(lock) {
        expireHints()
        val request = requests[id]
        // A private hint can already be in the local client's hands but not
        // yet at its provider. Existing authenticated status readback is the
        // last cooperative pre-send fence and also stops the existing monitor.
        val privateRunning = request != null && !request.direct && request.hintDeadline > 0L &&
            request.state == "running" && request.privateMemory
        val memorySendAllowed = if (privateRunning) {
            val pending = checkNotNull(request)
            runCatching {
                current() && AiModelSelection.legacy(selectedConfig()) &&
                    ProactiveHintPolicy.remaining(SystemClock.elapsedRealtime(), pending.hintDeadline) > 0L &&
                    pending.memoryResponseCurrent()
            }.getOrDefault(false)
        } else false
        if (privateRunning && !memorySendAllowed) cancelHint(checkNotNull(request), MEMORY_RESPONSE_CHANGED)
        // B4: a row this process no longer holds is answered from its durable receipt. The task may
        // have finished after the outbox forgot it, so "cancelled" would claim the phone knows it
        // never ran; an id with no record at all is unknown, not cancelled either.
        val state = request?.state ?: receipts().outboxState(id) ?: RelayOutboxPolicy.UNKNOWN
        JSONObject().put("id", id).put("state", state).put("sessionId", request?.session.orEmpty())
            .apply { if (memorySendAllowed) put("memorySendAllowed", true) }
    }
    fun update(id: String, body: JSONObject): JSONObject = synchronized(lock) {
        check(current()) { "이전 AI 작업 세션이 종료되었습니다" }
        expireHints()
        val request = requests[id] ?: return lateReport(id, body)
        check(!request.direct) { "직접 모델 요청은 외부 Agent가 갱신할 수 없습니다" }
        if (request.hintDeadline > 0L && request.state == "cancelled") return status(id)
        if (request.state == "running" && body.optString("state") in setOf("partial", "completed") &&
            !request.memoryResponseCurrent()) {
            cancelHint(request, MEMORY_RESPONSE_CHANGED)
            return status(id)
        }
        if (body.optString("state") == "partial") {
            if (request.state == "running" && request.hintDeadline > 0L && request.preview != null) {
                request.previewGate.accept(body.optString("answer"), SystemClock.elapsedRealtime())?.let { text ->
                    main.post {
                        val valid = synchronized(lock) {
                            requests[id] === request && request.state == "running" &&
                                ProactiveHintPolicy.remaining(SystemClock.elapsedRealtime(), request.hintDeadline) > 0L &&
                                request.memoryResponseCurrent()
                        }
                        if (valid) request.preview.invoke(text)
                    }
                }
            }
            return status(id) // Preview is never stored or a terminal update.
        }
        val reported = body.optString("state")
        // An unknown claim cannot be revived by a heartbeat.
        if (request.state == RelayOutboxPolicy.UNKNOWN && reported == "running") return status(id)
        // Once a task has a session, require the same session at the receiving write
        // boundary, not only in the sender's earlier GET. Unbound legacy reports remain valid.
        val session = if (request.kind == "task")
            relayReportSession(request.session, body.has("sessionId"), body.opt("sessionId"))
        else if (body.has("sessionId")) body.getString("sessionId") else request.session
        if (request.state == "completed" && reported == "completed") return status(id)
        check(RelayOutboxPolicy.acceptsUpdate(request.state, reported)) { "DSH 요청이 종료되었거나 취소됨" }
        if (request.kind == "hint" && request.input?.optString("purpose") == "agent_probe" &&
            body.optString("state") in setOf("completed", "failed")) {
            body.optJSONObject("modelRoute")?.let {
                request.modelRoute = AgentProbePolicy.ModelRoute.from(it.optString("provider"), it.optString("model"), it.optString("selection"))
            }
        }
        when (body.getString("state")) {
            "running" -> {
                check(!request.persistedRow || !recovery.writeBlocked) { "AI 작업 대기열을 저장할 수 없습니다" }
                val beforeSession = request.session
                request.session = session
                try {
                    persist(writeOutbox = request.persistedRow)
                } catch (error: Exception) {
                    request.session = beforeSession
                    throw error
                }
                main.post { progress(body.optString("message", "DSH Go 작업 처리 중")) }
            }
            "completed" -> {
                val answer = body.getString("answer").trim()
                commitTerminalReport(request, RelayOutboxPolicy.COMPLETED, if (request.answerRetained) answer else null, session)
                // Durable answers remain recoverable. A memory-bearing hint is
                // delivered once without retaining its response in the relay row.
                receipts().completed(request.id)
                deliver(request, if (request.answerRetained) null else answer)
            }
            "failed" -> {
                commitTerminalReport(request, RelayOutboxPolicy.FAILED, session = session)
                request.memoryAllowed = null
                request.inheritedMemoryAllowed = null
                receipts().failed(request.id)
                main.post { request.complete(Result.failure(IllegalStateException(body.optString("error", "DSH 작업이 완료되지 않았습니다. DSH Go를 열어 확인하세요")))) }
            }
            else -> error("알 수 없는 DSH 작업 상태")
        }
        status(id)
    }
    /**
     * The Agent reported on a task whose outbox row this process no longer holds: the row was
     * written by an earlier process and trimmed, or the finished-64 trim of an older build forgot
     * it. The report can still be true and the durable receipt can still hold the claim, so an end
     * report settles it there. Nothing is created, re-queued or executed: this is the end of the
     * same task, recorded where the claim was recorded.
     */
    private fun lateReport(id: String, body: JSONObject): JSONObject {
        val reported = body.optString("state")
        // A heartbeat or a preview says nothing about the end: there is no row to update.
        if (reported == "partial" || reported == "running") return status(id)
        check(reported == "completed" || reported == "failed") { "알 수 없는 DSH 작업 상태" }
        // The same contract as a live report: a completion carries the answer it produced.
        if (reported == "completed") require(body.has("answer")) { "완료 보고에 답이 없습니다" }
        // Ownership: only a claim this relay recorded, on this device, with no outcome yet.
        check(receipts().settleLate(id, completed = reported == "completed") == null) {
            "DSH 요청이 종료되었거나 취소됨"
        }
        return status(id)
    }
    /** Explicit export only. Never include input/context, IDs, references,
     * automatic/passive hints or no-retention questions. Does not mutate outbox. */
    fun latestInteractiveFinding(): String = synchronized(lock) {
        val row = requests.values.lastOrNull { it.interactiveQuestion }
            ?: return@synchronized "No retained interactive request; past outcome unavailable."
        "at=${row.createdAt} state=${row.state} direct=${row.direct} delivered=${row.delivered} " +
            row.diagnosticMetadata() + "\nFinding: " + row.evidence.finding(row.state, row.delivered)
    }

    fun diagnosticRequests(includeText: Boolean): String = synchronized(lock) {
        val rows = requests.values.toList().takeLast(40)
        val selected = if (!includeText) rows else rows.filter { r ->
            val input = r.input
            RelayDiagnosticExport.exportable(r.kind, input != null, input?.optString("source").orEmpty(),
                input?.optBoolean("backfill") == true, input?.optString("purpose").orEmpty(),
                input?.optJSONArray("history") != null, r.diagnosticTextAllowed)
        }
        buildString {
            appendLine("[AI request evidence] retained=${requests.size} window=${rows.size} exported=${selected.size} " +
                "outsideWindow=${requests.size - rows.size}; older pruned requests unavailable; " +
                "tool callbacks and delivered do not prove device execution or physical HUD; live tool and model timing traces are not persisted")
            selected.forEach { r ->
                val metadata = r.diagnosticMetadata()
                if (includeText) appendLine(RelayDiagnosticExport.turn(r.createdAt, r.kind, r.state, r.direct, r.delivered,
                    r.text, r.answer, r.answerRetained, metadata))
                else appendLine(RelayDiagnosticExport.stage(r.createdAt, r.kind, r.state, r.direct, r.delivered, metadata))
            }
        }.trimEnd()
    }
    // The relay already owns the actual request IDs and terminal states; no second busy registry.
    private fun activeInteractiveQuestionLocked(): Request? {
        val now = SystemClock.elapsedRealtime()
        return requests.values.firstOrNull {
            it.interactiveQuestion && it.state in setOf("queued", "running") &&
                (it.hintDeadline == 0L || now < it.hintDeadline)
        }
    }
    private fun interactiveQuestionActiveLocked(): Boolean = activeInteractiveQuestionLocked() != null
    fun activeInteractiveQuestion(): AssistantQuestionState? = synchronized(lock) {
        if (!current()) null else activeInteractiveQuestionLocked()?.let { AssistantQuestionState(it.id, it.fromVoice) }
    }
    fun hasInteractiveQuestion(): Boolean = activeInteractiveQuestion() != null
    // An old stop button must not cancel a newer turn or unrelated tool work.
    fun cancelInteractiveQuestion(id: String): Boolean = synchronized(lock) {
        if (!current()) return@synchronized false
        val request = activeInteractiveQuestionLocked()?.takeIf { it.id == id } ?: return@synchronized false
        stop(request, AssistantQuestionCancelled())
        persist(writeOutbox = request.persistedRow)
        lock.notifyAll()
        true
    }
    // UI callers can check before acquiring HUD permits. submit() repeats atomically.
    fun requireInteractiveQuestionAvailable() {
        if (hasInteractiveQuestion()) throw AssistantQuestionBusy()
    }
    fun hasOutstanding(): Boolean = synchronized(lock) { expireHints(); requests.values.any { RelayOutboxPolicy.outstanding(it.state) } }
    fun closeDirect() {
        synchronized(lock) { closed = true; lock.notifyAll() }
        directInference.close()
    }
    fun cancelRequest(id: String) = cancelMatching { it.id == id }
    fun cancelPassiveHints() = cancelMatching { it.kind == "hint" && it.input?.optString("source") == "ALWAYS_ON" && it.input?.has("hintDeadline") == true }
    fun cancelConversation(key: String) = cancelMatching { it.input?.optString("conversationKey") == key }
    // Call only under lock. A task an Agent already took may have run, so it is stopped as an
    // unknown outcome instead of being reported as cancelled.
    private fun stop(request: Request, failure: IllegalStateException) {
        val claimed = request.state == RelayOutboxPolicy.RUNNING
        if (request.direct) {
            request.evidence.modelTiming.endTurn(SystemClock.elapsedRealtime() - request.queuedSinceElapsed)
            directInference.cancel(request.id)
        }
        if (request.hintDeadline == 0L && request.kind == "task")
            receipts().ended(request.id, executed = claimed)
        // A transient hint has no durable task outcome to reconcile. Once stopped,
        // ignore all late Agent answers; otherwise a cancelled question can revive its UI/history.
        // Durable claimed tasks retain UNKNOWN so their actual outcomes can still be reconciled.
        request.state = if (request.hintDeadline > 0L) RelayOutboxPolicy.CANCELLED
            else RelayOutboxPolicy.stoppedState(claimed)
        request.automaticContext = null
        request.memoryAllowed = null
        request.inheritedMemoryAllowed = null
        main.post { request.complete(Result.failure(if (request.hintDeadline > 0L && request.input?.optBoolean("realtimeHint") == true)
            RealtimeHintCancelled(failure.message.orEmpty()) else failure)) }
    }
    private fun cancelMatching(matches: (Request) -> Boolean) = synchronized(lock) {
        if (!current()) return@synchronized
        val stopped = requests.values.filter { it.state in setOf("queued", "running") && matches(it) }
        stopped.forEach { stop(it, IllegalStateException("DSH 이번 요청이 취소됨. 이미 실행된 작업은 유지됨")) }
        persist(writeOutbox = stopped.any { it.persistedRow }); lock.notifyAll()
    }
    fun cancel(kind: String? = null) = synchronized(lock) {
        if (!current()) return@synchronized
        val stopped = requests.values.filter { it.state in setOf("queued", "running") && (kind == null || kind == it.kind) }
        stopped.forEach { stop(it, IllegalStateException("DSH 작업이 취소됨. 이미 실행된 작업은 유지됨")) }
        persist(writeOutbox = stopped.any { it.persistedRow }); lock.notifyAll()
    }
}

private fun relayReportSession(bound: String, present: Boolean, value: Any?): String {
    if (!present) {
        check(bound.isBlank()) { "이미 연결된 DSH 업무의 세션 ID가 필요합니다" }
        return bound
    }
    require(value is String && value.isNotBlank()) { "DSH 세션 ID가 올바르지 않습니다" }
    check(bound.isBlank() || value == bound) { "다른 DSH 실행 세션의 업무 보고입니다" }
    return value
}
