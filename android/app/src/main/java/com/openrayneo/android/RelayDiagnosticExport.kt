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
     * Which rows the explicit export may show. Kept identical to the previous inline predicate:
     * a native task, or an explicit question the caller chose to keep history for. Passive and
     * ambient hints, no-retention questions and backfill never appear with their text.
     */
    fun exportable(kind: String, hasInput: Boolean, source: String, backfill: Boolean,
                   purpose: String, hasHistory: Boolean): Boolean =
        (kind == "task" && (!hasInput || source == "NATIVE") && !backfill) ||
            (purpose == "explicit_question" && hasHistory)

    /** The one-line stage record; fixed vocabulary, never the text of a request. */
    fun stage(createdAt: Long, kind: String, state: String, direct: Boolean, delivered: Boolean): String =
        "at=$createdAt kind=$kind state=$state direct=$direct delivered=$delivered"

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
             question: String, answer: String?, retained: Boolean): String = buildString {
        append(stage(createdAt, kind, state, direct, delivered)); append('\n')
        append("Q: ").append(question.take(QUESTION_CHARS)); append('\n')
        append("A: ").append(answer(state, answer, retained).take(ANSWER_CHARS))
    }
}
