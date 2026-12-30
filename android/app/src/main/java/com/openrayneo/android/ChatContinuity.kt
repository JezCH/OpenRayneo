// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Ordinary explicit chat only. Owned by the service main thread; no provider or Android dependency. */
internal class ChatContinuity(private val load: () -> State, private val save: (State) -> Unit) {
    companion object {
        const val MAX_TURNS = 30
        const val CONTEXT_TURNS = 4
        const val SEPARATE_TOOL_REQUEST = "기억을 참조한 답변에서는 도구를 추가 실행하지 않습니다. 실행할 작업은 '기억 없이 작업 내용'으로 별도 요청하세요."
        // Explicit, leading per-turn opt-out; neither a model proposal nor a
        // remembered sentence can grant this permission.
        fun withoutMemoryQuestion(text: String): String? =
            Regex("^\\s*기억\\s*없이(?:\\s*[,，:：]\\s*|\\s+)(.+)$", RegexOption.DOT_MATCHES_ALL)
                .matchEntire(text)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
        // Display history and reusable AI context are distinct. A reply
        // materialized with automatic memory may quote that memory verbatim.
        fun reusable(ordinary: Boolean, usedTools: Boolean, automaticMemory: Boolean): Boolean =
            ordinary && !usedTools && !automaticMemory

        // Preserve full admitted input provenance even if the model budget
        // drops some of it. Null is unverifiable memory, not no memory.
        fun memoryUse(ticket: Ticket?, automatic: OrdinaryContextPolicy.Turn<*>?, wearable: Boolean): MemoryUse {
            val direct = if (automatic == null) emptySet() else automatic.dependencies()
            return MemoryUse(ticket, direct?.let { ticket?.dependencies.orEmpty() + it }, wearable)
        }

        private fun clip(value: String, max: Int): String {
            val end = minOf(value.length, max)
            return value.substring(0, if (end > 0 && value[end - 1].isHighSurrogate()) end - 1 else end)
        }
        fun turn(source: String, question: String, answer: String): Turn? {
            if (source !in setOf("phone", "glasses") || question.isBlank() || answer.isBlank() || answer.trim() == "[PASS]") return null
            return Turn(source, clip(question.trim(), 1000).trimEnd(), clip(answer.trim(), 1800).trimEnd())
        }
    }
    /** One gate per conversation namespace for the lifetime of the process.
     * A failed SharedPreferences commit may already have changed its memory cache.
     * A newly opened store must not treat that cache as settled disk state. */
    internal class PersistenceGate {
        private var uncertain = false
        @Synchronized fun <T> read(load: () -> T): T {
            check(!uncertain) { "대화 저장 결과를 확인할 수 없습니다." }
            return load()
        }
        @Synchronized fun write(save: () -> Unit) {
            try {
                save()
            } catch (failure: Exception) {
                uncertain = true
                throw failure
            }
            uncertain = false
        }
    }
    data class Turn(val source: String, val question: String, val answer: String,
                    val dependencies: Set<OrdinaryContextPolicy.Dependency> = emptySet())
    // Dedicated wake archive is local-only, separately opted in and never part of ticket().
    data class State(val enabled: Boolean = false, val turns: List<Turn> = emptyList(),
        val wakeArchiveEnabled: Boolean = false, val wakeTurns: List<Turn> = emptyList()) {
        init {
            require(turns.size <= MAX_TURNS && (enabled || turns.isEmpty()))
            require(turns.all { turn(it.source, it.question, it.answer) == it })
            require(!wakeArchiveEnabled || enabled)
            require(wakeTurns.size <= MAX_TURNS && (wakeArchiveEnabled || wakeTurns.isEmpty()))
            require(wakeTurns.all { it.source == "glasses" && turn(it.source, it.question, it.answer) == it })
        }
    }
    // Completion authority belongs to the originating store and one request,
    // not to matching text or the current epoch alone. Independent concurrent
    // requests can still complete once each within the same consent epoch.
    class Ticket internal constructor(internal val owner: Any, internal val epoch: Long,
        internal val question: String, val turns: List<Turn>, internal val memoryEnabled: Boolean,
        internal val wearable: Boolean, private val consentCurrent: () -> Boolean) {
        internal var consumed = false
        val dependencies = turns.flatMap { it.dependencies }.toSet()
        val hasMemory: Boolean get() = dependencies.isNotEmpty()
        // Safe to invoke at model-send and response boundaries, not only at ticket creation.
        fun current(): Boolean = consentCurrent() && dependencies.all { it.isCurrent(wearable) } && consentCurrent()
    }
    class MemoryUse internal constructor(private val ticket: Ticket?,
        val dependencies: Set<OrdinaryContextPolicy.Dependency>?, private val wearable: Boolean) {
        val included: Boolean get() = dependencies == null || dependencies.isNotEmpty()
        fun current(): Boolean = !included || (dependencies != null &&
            ticket?.current() != false && dependencies.all { it.isCurrent(wearable) } &&
            ticket?.current() != false)
    }
    data class Replay(val text: String, val allowed: (() -> Boolean)? = null)

    class WakeArchiveTicket internal constructor(internal val owner: Any, internal val epoch: Long) {
        internal var consumed = false
    }
    private val owner = Any()
    @Volatile private var epoch = 0L
    @Volatile private var recipientEpoch = 0L
    @Volatile var error = ""; private set
    private var readFailed = false
    var state: State = try { load() } catch (_: Exception) {
        readFailed = true
        error = "저장된 대화를 읽지 못했습니다. 원본을 보존하며 자동 공유·변경을 중지합니다. 앱을 완전히 종료한 뒤 다시 실행해 확인하세요."
        State()
    }; private set
    // Sensitive derived turns are deliberately process-local. State remains the
    // existing v1 plain-turn format, so neither old readers nor a restart can
    // reinterpret a derived answer as ordinary persisted dialogue.
    private var sessionTurns = state.turns
    // An unreadable store is not an empty store. Never replace its only copy.
    // A new service instance can retry the read; a failed write is not a read failure.
    fun requireReadable() { check(!readFailed) { error } }

    // The settings and conversation stores cannot commit atomically together.
    // A backend switch must not delete retained rows or leave old context
    // behind a successfully changed setting. Require an explicitly empty
    // conversation, then retire outstanding tickets without another disk write.
    fun prepareBackendChange() {
        requireReadable()
        // A failed persistence attempt may have an uncertain on-disk outcome.
        // Require a successful explicit reset before changing recipients.
        check(error.isEmpty()) { "대화 저장 상태를 확인할 수 없습니다. 새 대화를 다시 시작한 뒤 연결 방식을 변경하세요." }
        check(sessionTurns.isEmpty() && state.turns.isEmpty() && state.wakeTurns.isEmpty()) {
            "보존된 대화가 있습니다. 필요한 기록을 내보낸 뒤 새 대화를 시작하고 연결 방식을 변경하세요."
        }
        epoch++
    }

    // Consent changes are committed before they affect any subsequent request.
    fun configure(enabled: Boolean) {
        requireReadable()
        if (state.enabled == enabled && error.isEmpty()) return
        replace(State(enabled))
    }
    fun clear() {
        requireReadable()
        if (sessionTurns.isEmpty() && state.turns.isEmpty() && state.wakeTurns.isEmpty() && error.isEmpty()) { epoch++; return }
        replace(State(state.enabled, wakeArchiveEnabled = state.wakeArchiveEnabled))
    }
    fun configureWakeArchive(enabled: Boolean) {
        requireReadable()
        // A local-only archive toggle must not settle an uncertain shared-chat
        // consent or restore previously retained external context.
        check(error.isEmpty()) { "공유 대화 저장 상태를 먼저 해결하세요." }
        require(!enabled || state.enabled) { "먼저 대화 이어가기를 켜 주세요." }
        if (state.wakeArchiveEnabled == enabled && error.isEmpty()) return
        replace(state.copy(wakeArchiveEnabled = enabled, wakeTurns = emptyList()), preserveSession = true)
    }
    /** A committed model/recipient selection change retires sensitive session
     * history even if the user returns to the original model before a read.
     * Plain v1 history and the separately approved wake archive are unchanged. */
    fun recipientGeneration(): Long = recipientEpoch
    fun retireMemoryContextForRecipientChange() {
        recipientEpoch++
        sessionTurns = state.turns
        epoch++
    }

    fun wakeArchiveTicket(): WakeArchiveTicket? =
        if (error.isEmpty() && state.enabled && state.wakeArchiveEnabled) WakeArchiveTicket(owner, epoch) else null

    // No context ticket is ever constructed from these rows. A clear, revoke or
    // consent change invalidates late callbacks, including OFF→ON.
    fun rememberWake(ticket: WakeArchiveTicket?, question: String, answer: String): Turn? {
        if (ticket == null || ticket.owner !== owner || ticket.epoch != epoch || ticket.consumed ||
            error.isNotEmpty() || !state.enabled || !state.wakeArchiveEnabled) return null
        ticket.consumed = true
        val item = turn("glasses", question, answer) ?: return null
        return rememberState(state.copy(wakeTurns = (state.wakeTurns + item).takeLast(MAX_TURNS)), item)
    }

    private fun replace(next: State, preserveSession: Boolean = false) {
        try {
            save(next)
        } catch (failure: Exception) {
            epoch++
            error = "대화 설정 저장 실패 · 공유 문맥 사용 중지 · 다시 설정하거나 새 대화를 시작하세요."
            throw failure
        }
        state = next
        if (!preserveSession) sessionTurns = next.turns
        epoch++
        error = ""
    }
    // Existing callers must explicitly opt in only after their complete send,
    // response and replay routes can enforce Ticket.current().
    fun ticket(question: String, wearable: Boolean = false, includeMemory: Boolean = false): Ticket? {
        if (!state.enabled || error.isNotEmpty()) return null
        val issuedEpoch = epoch
        val turns = if (!includeMemory) state.turns else sessionTurns.filter { turn ->
            turn.dependencies.all { it.isCurrent(wearable) }
        }
        val recent = turns.takeLast(CONTEXT_TURNS - 1)
        val older = turns.dropLast(recent.size)
        // Preserve contiguous recent context for generic continuations. For a
        // named topic without equally strong recent evidence, retain both the strongest
        // older evidence and the newest other matching turn (possible correction),
        // but only when the recent turn displaced by it has no topic match.
        // Never expand the four-turn budget or the consent-filtered input.
        fun score(item: Turn) = AutomaticMemoryPolicy.continuityScore(question, item.question, item.answer)
        val matches = older.indices.reversed().map { index -> index to score(older[index]) }
            .filter { it.second > 0 }
        val strongest = matches.maxByOrNull { it.second }
        val correction = if (strongest != null && strongest.second >= 2 &&
            recent.size == CONTEXT_TURNS - 1 && score(recent.first()) == 0 &&
            recent.none { score(it) >= strongest.second })
            matches.firstOrNull { it.first > strongest.first } else null
        val selected = if (correction != null && strongest != null) {
            listOf(older[strongest.first], older[correction.first]) + recent.takeLast(CONTEXT_TURNS - 2)
        } else {
            listOfNotNull(strongest?.let { older[it.first] } ?: older.lastOrNull()) + recent
        }
        return Ticket(owner, issuedEpoch, question, selected, includeMemory, wearable) {
            epoch == issuedEpoch && error.isEmpty()
        }
    }
    /** Explicit replay of retained ordinary chat, not a new inference or context turn.
     * Never fall back to private per-device history, PC receipts, or attached memory. */
    fun latestAnswer(maxChars: Int = 1900): String {
        require(maxChars >= 64)
        if (error.isNotEmpty()) return clip(error, maxChars)
        if (!state.enabled) return "대화 이어가기를 먼저 켜 주세요."
        // The string-only API also serves an unguarded notification path.
        if (sessionTurns.lastOrNull()?.dependencies?.isNotEmpty() == true)
            return "최근 기억 기반 답변은 일반 알림으로 재표시하지 않습니다 · 명시적 안경 질문 또는 휴대폰에서 확인하세요."
        val latest = state.turns.lastOrNull() ?: return "저장된 공유 대화 답변이 없습니다."
        return formatReplay(latest, maxChars, stored = true)
    }

    /** Sensitive replay is available only to callers carrying the guard to
     * the actual output boundary. Never fall back to another recipient. */
    fun latestReplay(wearable: Boolean, maxChars: Int = 1900): Replay {
        require(maxChars >= 64)
        if (!state.enabled || error.isNotEmpty()) return Replay(latestAnswer(maxChars))
        val latest = sessionTurns.lastOrNull() ?: return Replay(latestAnswer(maxChars))
        if (latest.dependencies.isEmpty()) return Replay(formatReplay(latest, maxChars, stored = true))
        val issuedEpoch = epoch
        val allowed = {
            epoch == issuedEpoch && error.isEmpty() &&
                latest.dependencies.all { it.isCurrent(wearable) } && epoch == issuedEpoch
        }
        if (!allowed()) return Replay("최근 기억 기반 답변의 동의 또는 원본이 변경되었거나 이 기기에 허용되지 않았습니다.")
        return Replay(formatReplay(latest, maxChars, stored = false), allowed)
    }

    private fun formatReplay(latest: Turn, maxChars: Int, stored: Boolean): String {
        val header = (if (latest.source == "glasses") "안경" else "휴대폰") +
            (if (stored) " 공유 답변 · 저장본\n" else " 공유 답변 · 이번 실행 중\n")
        val full = header + latest.answer
        if (full.length <= maxChars) return full
        val suffix = if (stored) "\n… 전체 저장본: 휴대폰 공유 대화" else "\n… 기억 기반 임시 답변"
        return header + clip(latest.answer, maxChars - header.length - suffix.length) + suffix
    }

    // Return the actual saved turn for the current UI session, not a text-based match.
    fun remember(ticket: Ticket?, source: String, question: String, answer: String,
                 directDependencies: Set<OrdinaryContextPolicy.Dependency>? = emptySet()): Turn? {
        if (ticket == null || ticket.owner !== owner || ticket.epoch != epoch || ticket.consumed ||
            ticket.question != question || error.isNotEmpty() || !state.enabled) return null
        ticket.consumed = true
        // Null is an unverifiable materialization, not an empty dependency set.
        if (directDependencies == null) return null
        val dependencies = ticket.dependencies + directDependencies
        val item = turn(source, question, answer)?.copy(dependencies = dependencies) ?: return null
        if (dependencies.isNotEmpty()) {
            if (!ticket.memoryEnabled || (source == "glasses") != ticket.wearable ||
                !ticket.current() || !dependencies.all { it.isCurrent(ticket.wearable) } ||
                !ticket.current()) return null
            sessionTurns = (sessionTurns + item).takeLast(MAX_TURNS)
            return item
        }
        val next = state.copy(turns = (state.turns + item).takeLast(MAX_TURNS))
        return rememberState(next, item)?.also {
            sessionTurns = (sessionTurns + it).takeLast(MAX_TURNS)
        }
    }

    private fun rememberState(next: State, turn: Turn): Turn? {
        try {
            save(next)
            state = next
            error = ""
            return turn
        } catch (_: Exception) {
            epoch++
            error = "대화 저장 실패 · 공유 문맥 사용 중지 · 새 대화를 시작하거나 다시 설정하세요."
            return null
        }
    }
}
