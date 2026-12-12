// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * What the phone may say about one AI request when the user exports the explicit AI task records.
 *
 * A phone-side (direct) turn and an external Agent task end in the same row: the caller got the
 * answer, and the row is the only thing the export can read. The direct branch never wrote its
 * answer into the row, so a question the user had already heard was exported with an empty `A:`
 * line — the same shape as a request whose answer was never kept, or one that failed. The export
 * therefore could not tell "answered", "not kept on purpose" and "failed" apart.
 *
 * These helpers keep that difference textual and decide which rows may carry text at all. They are
 * pure so the contract can be pinned by tests: no Android import, no relay state, no I/O.
 */
internal object RelayDiagnosticExport {
    /** Marks a row whose answer text is deliberately absent, as opposed to a layout accident. */
    const val UNKEPT = "(답 미보존)"
    const val QUESTION_CHARS = 4000
    const val ANSWER_CHARS = 6000

    /**
     * Which rows the explicit export may show: a native task, or an explicit question
     * with a history envelope and a permitted local entry path. The history envelope
     * alone is not consent: native mixed/unknown speech also uses an empty history.
     * Passive/ambient hints, no-retention questions and backfill stay metadata-only.
     */
    fun exportable(kind: String, hasInput: Boolean, source: String, backfill: Boolean,
                   purpose: String, hasHistory: Boolean, textAllowed: Boolean = true): Boolean =
        textAllowed && !backfill && ((kind == "task" && (!hasInput || source == "NATIVE")) ||
            (purpose == "explicit_question" && hasHistory && source in setOf("", "NATIVE")))

    /** Labels describe the actual entry path, not inferred speakers or provider identity. */
    enum class WakeEntry(val label: String) {
        DEDICATED("glasses-korean-wake"), AMBIENT("ambient-explicit-wake")
    }
    fun source(kind: String, hasInput: Boolean, source: String, purpose: String, wakeEntry: WakeEntry? = null): String = when {
        purpose == "korean_wake" -> wakeEntry?.label ?: "korean-wake-entry-unknown"
        source == "NATIVE" -> "glasses-native"
        purpose == "explicit_question" && source.isEmpty() -> "phone-explicit"
        kind == "task" && !hasInput -> "task-no-source"
        source == "ALWAYS_ON" || source == "REALTIME" -> "passive"
        else -> "other"
    }

    /** Keep the existing failure taxonomy; never retain the exception message or server body. */
    fun failureCategory(error: Throwable): String {
        if (error is SubscriptionResponseException) return error.reason.category
        val message = error.message.orEmpty()
        val status = Regex("HTTP ([1-5][0-9]{2})").find(message)?.groupValues?.get(1)
        return when {
            status != null -> "http-$status"
            error is java.net.SocketTimeoutException -> "timeout"
            error is java.io.IOException -> "transport"
            message.contains("구독 사용량 한도") -> "subscription-limit"
            message.contains("구독 추론") -> "subscription-unavailable"
            message.contains("만료") || message.contains("취소") -> "expired-or-cancelled"
            message.contains("도보 목적지") -> "navigation-validation"
            message.contains("도구") -> "tool-contract-or-execution"
            message.contains("미완료") || message.contains("빈 AI") -> "incomplete-response"
            else -> "other"
        }
    }

    /** Per admitted relay request; monotonic observations, never provider text.
     * Worker updates and relay export can run concurrently. No reverse relay lock acquisition. */
    class ModelTiming(private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
        class Attempt internal constructor(internal val started: Long) {
            internal var headers: Long? = null
            internal var firstOutput: Long? = null
            internal var outputKind = "none"
            internal var total: Long? = null
            internal var outcome = "pending"
        }
        private val attempts = mutableListOf<Attempt>()
        private var omitted = 0
        private var turnMs: Long? = null

        @Synchronized fun begin(): Attempt? {
            if (turnMs != null) return null
            if (attempts.size >= 12) { omitted++; return null }
            return Attempt(clockMs()).also { attempts.add(it) }
        }
        private fun elapsed(attempt: Attempt): Long = (clockMs() - attempt.started).coerceAtLeast(0L)
        @Synchronized fun headers(attempt: Attempt?) {
            if (attempt == null || attempt !in attempts || attempt.total != null || attempt.headers != null) return
            attempt.headers = elapsed(attempt)
        }
        @Synchronized fun output(attempt: Attempt?, delta: Boolean) {
            if (attempt == null || attempt !in attempts || attempt.total != null || attempt.firstOutput != null) return
            attempt.firstOutput = elapsed(attempt)
            attempt.outputKind = if (delta) "delta" else "validated-final"
        }
        @Synchronized fun end(attempt: Attempt?, success: Boolean, cancelled: Boolean) {
            if (attempt == null || attempt !in attempts || attempt.total != null) return
            attempt.total = elapsed(attempt)
            attempt.outcome = if (cancelled) "cancelled" else if (success) "response-validated" else "failed"
        }
        @Synchronized fun endTurn(elapsedMs: Long) {
            if (turnMs == null) turnMs = elapsedMs.coerceAtLeast(0L)
        }
        @Synchronized fun render(): String = buildString {
            if (attempts.isEmpty() && omitted == 0 && turnMs == null) return@buildString
            append(" modelCalls=").append(attempts.size).append(" modelCallsOmitted=").append(omitted)
            append(" directTurnMs=").append(turnMs ?: "unobserved")
            attempts.forEachIndexed { i, a ->
                append(" modelCall").append(i + 1).append("=").append(a.outcome)
                append("(headersMs=").append(a.headers ?: "unobserved")
                append(",firstOutputMs=").append(a.firstOutput ?: "unobserved")
                append(",outputKind=").append(a.outputKind)
                append(",totalMs=").append(a.total ?: "unobserved").append(")")
            }
        }
    }

    /** Per-request, live-memory metadata only. Owned by DshRelay's existing lock.
     * No request IDs, raw arguments/results, free-text errors or persistent new journal.
     * A returned callback is not proof of execution, readback or physical HUD output. */
    class Evidence(private val restored: Boolean = false,
                   private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
        // Local monotonic offsets only. No wall-clock subtraction or fabricated
        // timings for a recovered prior-process row.
        val modelTiming = ModelTiming(clockMs)
        private val origin = clockMs()
        private fun offset(): Long = (clockMs() - origin).coerceAtLeast(0L)
        enum class Boundary(val label: String) {
            DIRECT_SUBMIT("directSubmit"), DIRECT_RETURN("directReturn"),
            DIRECT_SETTLED("directSettled"), CALLBACK_RETURN("callbackReturn")
        }
        private val boundaries = linkedMapOf<Boundary, Long>()
        fun mark(boundary: Boundary) {
            if (!restored && boundary !in boundaries) boundaries[boundary] = offset()
        }
        class Step internal constructor(internal val name: String, internal val startMs: Long?) {
            internal var callback = "pending-or-unobserved"
            internal var flags = ""
            internal var returnMs: Long? = null
        }
        private val steps = mutableListOf<Step>()
        private var omitted = 0
        private var failure = "unobserved"
        fun startTool(name: String, known: Boolean): Step? {
            if (steps.size >= 12) { omitted++; return null }
            val label = if (known && name.matches(Regex("[a-z_]{1,64}"))) name else "other"
            return Step(label, if (restored) null else offset()).also { steps.add(it) }
        }
        fun toolReturned(step: Step?, success: Boolean, flags: Map<String, Boolean>) {
            if (step == null || step !in steps || step.callback != "pending-or-unobserved") return
            step.callback = if (success) "returned" else "failure-or-rejected"
            if (!restored) step.returnMs = offset()
            step.flags = FLAG_NAMES.mapNotNull { key -> flags[key]?.let { "$key=$it" } }.joinToString(",")
        }
        fun failed(error: Throwable) { failure = failureCategory(error) }

        /** Local triage of a retained row. It says what was observed, not why a
         * provider, device or user behaved that way. Never recommends replaying work. */
        fun finding(state: String, delivered: Boolean): String = when {
            state == "queued" -> "queued; admission to executor not established"
            state == "running" -> "running; terminal outcome not observed"
            state == "unknown" -> "execution outcome unknown; inspect existing receipt before any retry"
            state == "cancelled" -> "cancelled; previously approved work may still have executed"
            state == "failed" -> when {
                failure == "http-429" || failure == "subscription-limit" ->
                    "AI request reported a limit; inspect selected service quota"
                failure == "timeout" || failure == "transport" ->
                    "AI transport failure observed; inspect connectivity and existing work results"
                steps.any { it.callback == "failure-or-rejected" } ->
                    "tool failure or rejection observed; inspect existing work result, do not replay automatically"
                else -> "request failed; inspect recorded failure category; cause unconfirmed"
            }
            state == "completed" && !delivered -> "request completed; callback delivery not observed"
            state == "completed" && steps.any { it.callback == "failure-or-rejected" } ->
                "reply completed but at least one tool failed or was rejected; inspect existing work result"
            state == "completed" && steps.any { it.callback == "pending-or-unobserved" } ->
                "reply completed; tool callback evidence incomplete"
            state == "completed" -> "reply callback returned; physical HUD and tool effects not established"
            else -> "request outcome unconfirmed"
        }
        fun render(source: String): String = buildString {
            append("source=").append(source)
            append(" trace=").append(if (restored) "restored-no-live-trace" else "live-retained")
            append(" directFailure=").append(failure)
            if (!restored) {
                append(" timing=monotonic-offset-ms")
                Boundary.entries.forEach { boundary ->
                    append(' ').append(boundary.label).append("Ms=").append(boundaries[boundary]?.toString() ?: "unobserved")
                }
                append(modelTiming.render())
            } else append(" timing=unavailable-after-restart")
            append(" toolSteps=").append(steps.size).append(" toolStepsOmitted=").append(omitted)
            steps.forEachIndexed { index, step ->
                append(" step").append(index + 1).append('=').append(step.name).append(':').append(step.callback)
                if (step.flags.isNotEmpty()) append('(').append(step.flags).append(')')
                val start = step.startMs
                if (start != null) {
                    append(" step").append(index + 1).append("StartMs=").append(start)
                    append(" step").append(index + 1).append("ReturnMs=").append(step.returnMs?.toString() ?: "unobserved")
                    step.returnMs?.let { append(" step").append(index + 1).append("ElapsedMs=").append((it - start).coerceAtLeast(0L)) }
                }
            }
        }
    }

    val FLAG_NAMES = listOf("started", "pending", "acceptedNewRoute", "queued", "persisted", "following", "readBack", "isError")

    /** The one-line stage record; fixed vocabulary, never the text of a request. */
    fun stage(createdAt: Long, kind: String, state: String, direct: Boolean, delivered: Boolean, metadata: String = ""): String =
        "at=$createdAt kind=$kind state=$state direct=$direct delivered=$delivered" + if (metadata.isEmpty()) "" else " $metadata"

    /**
     * The answer line. Text is shown only when the caller kept it and may export it; every other
     * case says why the answer is not there instead of printing nothing.
     */
    fun answer(state: String, text: String?, retained: Boolean): String = when {
        !retained -> "$UNKEPT · 기억 첨부 또는 기록 제외 요청"
        !text.isNullOrBlank() -> text
        state == "failed" -> "$UNKEPT · 요청 실패"
        state == RelayOutboxPolicy.COMPLETED -> "$UNKEPT · 빈 답변"
        else -> "$UNKEPT · $state"
    }

    /** One exported row: stage line, question, answer. */
    fun turn(createdAt: Long, kind: String, state: String, direct: Boolean, delivered: Boolean,
             question: String, answer: String?, retained: Boolean, metadata: String = ""): String = buildString {
        append(stage(createdAt, kind, state, direct, delivered, metadata)); append('\n')
        append("Q: ").append(question.take(QUESTION_CHARS)); append('\n')
        append("A: ").append(answer(state, answer, retained).take(ANSWER_CHARS))
    }
}
