// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Ordinary explicit chat only. Owned by the service main thread; no provider or Android dependency. */
internal class ChatContinuity(private val load: () -> State, private val save: (State) -> Unit) {
    companion object {
        const val MAX_TURNS = 30
        const val CONTEXT_TURNS = 4
        // Display history and reusable AI context are distinct. A reply
        // materialized with automatic memory may quote that memory verbatim.
        fun reusable(ordinary: Boolean, usedTools: Boolean, automaticMemory: Boolean): Boolean =
            ordinary && !usedTools && !automaticMemory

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
    data class Turn(val source: String, val question: String, val answer: String)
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
        internal val question: String, val turns: List<Turn>) {
        internal var consumed = false
    }
    class WakeArchiveTicket internal constructor(internal val owner: Any, internal val epoch: Long) {
        internal var consumed = false
    }
    private val owner = Any()
    private var epoch = 0L
    var error = ""; private set
    private var readFailed = false
    var state: State = try { load() } catch (_: Exception) {
        readFailed = true
        error = "저장된 대화를 읽지 못했습니다. 원본을 보존하며 자동 공유·변경을 중지합니다. 앱을 완전히 종료한 뒤 다시 실행해 확인하세요."
        State()
    }; private set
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
        check(state.turns.isEmpty() && state.wakeTurns.isEmpty()) {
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
        if (state.turns.isEmpty() && state.wakeTurns.isEmpty() && error.isEmpty()) { epoch++; return }
        replace(State(state.enabled, wakeArchiveEnabled = state.wakeArchiveEnabled))
    }
    fun configureWakeArchive(enabled: Boolean) {
        requireReadable()
        // A local-only archive toggle must not settle an uncertain shared-chat
        // consent or restore previously retained external context.
        check(error.isEmpty()) { "공유 대화 저장 상태를 먼저 해결하세요." }
        require(!enabled || state.enabled) { "먼저 대화 이어가기를 켜 주세요." }
        if (state.wakeArchiveEnabled == enabled && error.isEmpty()) return
        replace(state.copy(wakeArchiveEnabled = enabled, wakeTurns = emptyList()))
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

    private fun replace(next: State) {
        try {
            save(next)
        } catch (failure: Exception) {
            epoch++
            error = "대화 설정 저장 실패 · 공유 문맥 사용 중지 · 다시 설정하거나 새 대화를 시작하세요."
            throw failure
        }
        state = next
        epoch++
        error = ""
    }
    fun ticket(question: String): Ticket? {
        if (!state.enabled || error.isNotEmpty()) return null
        val turns = state.turns
        val recent = turns.takeLast(CONTEXT_TURNS - 1)
        val older = turns.dropLast(recent.size)
        // At most one older lexical match replaces the oldest of the four recent turns.
        val keys = AutomaticMemoryPolicy.keywords(question).filter { it.length >= 3 }
        val relevant = older.asReversed().map { item ->
            item to keys.count { key -> item.question.contains(key, ignoreCase = true) || item.answer.contains(key, ignoreCase = true) }
        }.filter { it.second > 0 }.maxByOrNull { it.second }?.first ?: older.lastOrNull()
        return Ticket(owner, epoch, question, listOfNotNull(relevant) + recent)
    }
    /** Explicit replay of retained ordinary chat, not a new inference or context turn.
     * Never fall back to private per-device history, PC receipts, or attached memory. */
    fun latestAnswer(maxChars: Int = 1900): String {
        require(maxChars >= 64)
        if (error.isNotEmpty()) return clip(error, maxChars)
        if (!state.enabled) return "대화 이어가기를 먼저 켜 주세요."
        val latest = state.turns.lastOrNull() ?: return "저장된 공유 대화 답변이 없습니다."
        val header = (if (latest.source == "glasses") "안경" else "휴대폰") + " 공유 답변 · 저장본\n"
        val full = header + latest.answer
        if (full.length <= maxChars) return full
        val suffix = "\n… 전체 저장본: 휴대폰 공유 대화"
        return header + clip(latest.answer, maxChars - header.length - suffix.length) + suffix
    }

    // Return the actual saved turn for the current UI session, not a text-based match.
    fun remember(ticket: Ticket?, source: String, question: String, answer: String): Turn? {
        if (ticket == null || ticket.owner !== owner || ticket.epoch != epoch || ticket.consumed ||
            ticket.question != question || error.isNotEmpty() || !state.enabled) return null
        ticket.consumed = true
        val turn = turn(source, question, answer) ?: return null
        val next = state.copy(turns = (state.turns + turn).takeLast(MAX_TURNS))
        return rememberState(next, turn)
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
