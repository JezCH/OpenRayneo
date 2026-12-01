// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject

/**
 * B4 / D08 for the encrypted Agent outbox: the tasks the phone hands to an external Agent,
 * as opposed to the tool calls the Agent hands back ([ToolTaskReceipts]).
 *
 * The outbox is already durable, and it stays the authority for this direction: a claimed task
 * is offered once and never again. What it could not express was a claim without an answer —
 * a task the Agent had taken and the phone never heard back on was restored as `running` and,
 * ten minutes after the claim, reported as `failed`. It may have run. This facade records the
 * same task in the shared three-axis receipt so the outcome is `OUTCOME_UNKNOWN`, is never
 * retried, and can still be settled when the Agent finally reports the end of that task id.
 *
 * The receipt is an audit layer here, not a gate: the outbox row is written before an Agent can
 * claim it, so an unreadable receipt file must not stop the phone from talking to its Agent.
 * Every call is therefore safe to ignore when a receipt is missing.
 *
 * Nothing private is stored. The question enters only as a SHA-256 digest; the receipt keeps the
 * task kind, the executor and the three axes.
 */
internal class RelayTaskReceipts(
    private val book: TaskReceiptBook,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    sealed class Admission {
        data class New(val id: String) : Admission()
        data class Existing(val execution: TaskReceiptBook.Execution) : Admission()
        data class Rejected(val code: String, val message: String) : Admission()
    }

    /**
     * Records the intent to hand [text] to an Agent once under [id]. The same id with the same
     * request is [Admission.Existing]; the caller never hands that request over again.
     */
    fun admit(id: String, kind: String, text: String, input: JSONObject?): Admission {
        val fingerprint = TaskReceiptBook.fingerprint(kind, text, input?.let { ToolTaskReceipts.canonical(it) } ?: "")
        return when (val admission = book.open(id, "relay:" + kind, EXECUTOR, fingerprint)) {
            is TaskReceiptBook.Admission.New -> Admission.New(admission.receipt.taskId)
            is TaskReceiptBook.Admission.Existing -> Admission.Existing(admission.receipt.execution)
            is TaskReceiptBook.Admission.Rejected -> Admission.Rejected(admission.code, admission.message)
        }
    }

    /** An Agent took the task. A receipt that already ended refuses the move with a fixed code. */
    fun claimed(id: String): String? {
        val current = book.receipt(id) ?: return "unknown-task"
        if (current.execution == TaskReceiptBook.Execution.RUNNING) return null
        return book.transition(id, execution = TaskReceiptBook.Execution.RUNNING)
    }

    /** The Agent reported that it finished. An unknown outcome is settled, never re-run. */
    fun completed(id: String) {
        val current = book.receipt(id) ?: return
        when (current.execution) {
            TaskReceiptBook.Execution.OUTCOME_UNKNOWN -> {
                if (book.resolveOutcomeUnknown(id, completed = true, resultRef = null))
                    book.transition(id, delivery = TaskReceiptBook.Delivery.ACCEPTED)
            }
            TaskReceiptBook.Execution.QUEUED, TaskReceiptBook.Execution.RUNNING -> {
                // A claim that reached the outbox but not the receipt is moved through it first.
                if (current.execution == TaskReceiptBook.Execution.QUEUED)
                    book.transition(id, execution = TaskReceiptBook.Execution.RUNNING)
                book.transition(id, execution = TaskReceiptBook.Execution.COMPLETED,
                    delivery = TaskReceiptBook.Delivery.ACCEPTED)
            }
            else -> Unit
        }
    }

    /** The Agent reported that it could not finish. */
    fun failed(id: String) {
        val current = book.receipt(id) ?: return
        when (current.execution) {
            TaskReceiptBook.Execution.OUTCOME_UNKNOWN ->
                book.resolveOutcomeUnknown(id, completed = false, resultRef = null)
            TaskReceiptBook.Execution.QUEUED, TaskReceiptBook.Execution.RUNNING -> {
                if (current.execution == TaskReceiptBook.Execution.QUEUED)
                    book.transition(id, execution = TaskReceiptBook.Execution.RUNNING)
                book.transition(id, execution = TaskReceiptBook.Execution.FAILED)
            }
            else -> Unit
        }
    }

    /**
     * The phone stopped waiting. [executed] is true only for a task an Agent had taken: it may
     * have changed something, so it is unknown rather than cancelled.
     */
    fun ended(id: String, executed: Boolean) {
        val current = book.receipt(id) ?: return
        if (current.execution.terminal || current.execution == TaskReceiptBook.Execution.OUTCOME_UNKNOWN) return
        book.transition(id, execution = if (executed) TaskReceiptBook.Execution.OUTCOME_UNKNOWN
        else TaskReceiptBook.Execution.CANCELLED)
    }

    /**
     * The phone died while the Agent held the task. The outbox row already says `running`, so the
     * receipt only has to say the same: unknown, not failed. A receipt still marked queued (the
     * crash landed between the two writes) is moved through the claim it missed.
     */
    fun settleClaimedBeforeRestart(id: String): String? {
        val current = book.receipt(id) ?: return "unknown-task"
        if (current.execution == TaskReceiptBook.Execution.OUTCOME_UNKNOWN) return null
        if (current.execution == TaskReceiptBook.Execution.QUEUED) {
            book.transition(id, execution = TaskReceiptBook.Execution.RUNNING)?.let { return it }
        }
        return book.transition(id, execution = TaskReceiptBook.Execution.OUTCOME_UNKNOWN)
    }

    /** The answer reached the caller. */
    fun noteDelivered(id: String) {
        book.transition(id, delivery = TaskReceiptBook.Delivery.DELIVERED)
    }

    /**
     * Restart sweep, run once before the outbox is restored. A task the Agent had taken becomes
     * unknown; a task still queued stays queued because nothing has run yet and the outbox may
     * still offer it inside its short window. A finished or unknown receipt is left alone.
     */
    fun reconcileAfterRestart(): Int {
        var changed = 0
        for (current in book.receipts()) {
            if (current.executor != EXECUTOR) continue
            if (current.execution != TaskReceiptBook.Execution.RUNNING &&
                current.execution != TaskReceiptBook.Execution.LEASED) continue
            if (book.transition(current.taskId, execution = TaskReceiptBook.Execution.OUTCOME_UNKNOWN) == null) changed++
        }
        return changed
    }

    fun execution(id: String): TaskReceiptBook.Execution? = book.receipt(id)?.execution

    fun rows(limit: Int = 12): List<TaskReceiptBook.Receipt> =
        book.receipts().filter { it.executor == EXECUTOR }.sortedByDescending { it.createdAt }.take(limit)

    companion object {
        const val EXECUTOR = "dsh-relay"
    }
}

/**
 * One relay receipt book for the process, in its own file next to the phone-tool book. It is a
 * separate book on purpose: an unknown outcome is never dropped to make room, so a run of lost
 * claims must not be able to fill the book that every phone tool call depends on.
 */
internal object AgentRelayReceipts {
    private const val RECEIPTS_FILE = "relay_receipts.txt"

    @Volatile private var receipts = RelayTaskReceipts(TaskReceiptBook())
    @Volatile private var durable = false

    /**
     * Gives the relay receipts a durable home and settles whatever the previous process left
     * claimed. Runs once per process, before the Agent outbox is restored.
     */
    @Synchronized
    fun initialize(filesDir: java.io.File): RelayTaskReceipts {
        if (!durable) {
            receipts = RelayTaskReceipts(TaskReceiptBook(
                FileDurableTextStore(java.io.File(filesDir, RECEIPTS_FILE))))
            receipts.reconcileAfterRestart()
            durable = true
        }
        return receipts
    }

    fun current(): RelayTaskReceipts = receipts
}
