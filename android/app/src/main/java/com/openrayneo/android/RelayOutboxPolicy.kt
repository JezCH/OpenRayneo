// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * What the encrypted Agent outbox may say about a task, as pure rules (no Android, no storage).
 *
 * The outbox had two terminal words — `completed` and `failed` — and treated a claim that never
 * answered as a failure. A claim is not an outcome: the external Agent may have run the task
 * before the phone lost the answer, and the user must not be told nothing happened. These rules
 * keep that distinction in one place so [DshRelay] and its tests read one contract, in the same
 * words as [TaskReceiptBook].
 *
 * A2A 1.0.0 `TaskState` keeps the same position with `TASK_STATE_UNSPECIFIED` ("unknown or
 * indeterminate"), and the MCP Tasks extension answers a lost in-flight request with a re-query
 * rather than a retry. This outbox adds no third kind of outcome: `unknown` is resolved only by
 * the Agent reporting the end of the same task id.
 */
internal object RelayOutboxPolicy {
    const val QUEUED = "queued"
    const val RUNNING = "running"
    const val UNKNOWN = "unknown"
    const val COMPLETED = "completed"
    const val FAILED = "failed"
    const val CANCELLED = "cancelled"

    /**
     * The state a restored outbox row may keep. A row the Agent had taken (`running`) becomes
     * `unknown`: the claim itself is proof the Agent received the task, and no answer has been
     * heard, so the effect may already exist. Everything else keeps its recorded state.
     */
    fun afterRestart(state: String): String = if (state == RUNNING) UNKNOWN else state

    /** Only a task nobody has taken may be offered to an Agent again. */
    fun offerable(state: String): Boolean = state == QUEUED

    /**
     * Whether an Agent report is acceptable for [state]. A partial/running report is a heartbeat,
     * not an outcome: it may arrive for a claim that outlived the phone process, and the task
     * stays `unknown` because the end is still not known.
     */
    fun acceptsUpdate(state: String, reported: String): Boolean = when (reported) {
        "partial", RUNNING -> state == RUNNING || state == UNKNOWN
        COMPLETED, FAILED -> state == RUNNING || state == UNKNOWN
        else -> false
    }

    /**
     * The state to record when the phone stops waiting for a task. A claim that stopped being
     * waited for may already have changed something, so it becomes `unknown`; a task nobody took
     * was never executed and is `cancelled`.
     */
    fun stoppedState(claimed: Boolean): String = if (claimed) UNKNOWN else CANCELLED

    /** Work the phone is still waiting on. An unknown outcome is not outstanding work. */
    fun outstanding(state: String): Boolean = state == QUEUED || state == RUNNING

    /**
     * Whether a finished row may be forgotten to keep the outbox small.
     *
     * The outbox trims its oldest finished rows once it holds more than it keeps. A row whose
     * answer never reached the caller is the only copy of that answer, so it stays. A claim without
     * an outcome (`unknown`) always stays: the Agent can still report how it ended, and dropping the
     * row is what made a real completion arrive as "cancelled" once it was gone.
     */
    fun forgettable(state: String, delivered: Boolean): Boolean = when (state) {
        COMPLETED -> delivered
        FAILED, CANCELLED -> true
        else -> false
    }

    /**
     * Whether a row still holds something a later report or a pending delivery could use: an outcome
     * the phone does not know, or an answer the caller was never handed. Such a row is never
     * trimmed with the settled ones; it has its own, larger window ([KEEP_UNRESOLVED]).
     */
    fun unresolved(state: String, delivered: Boolean): Boolean =
        state == UNKNOWN || (state == COMPLETED && !delivered)

    /**
     * How many rows the file keeps, so a run of lost claims cannot grow it without end.
     *
     * A settled row is only the record of work whose answer was handed over.
     *
     * An unresolved row is kept well past the settled ones because a late report for it can still
     * put an answer in front of the user, and without the row that answer has nowhere to go: the
     * receipt would settle the outcome but the text would be lost. Past this many newer unresolved
     * rows that trade is taken deliberately — the receipt still settles the outcome, and nothing is
     * ever re-run or reported as cancelled.
     */
    const val KEEP_SETTLED = 64
    const val KEEP_UNRESOLVED = 128
    const val KEEP_HINT = 16
}
