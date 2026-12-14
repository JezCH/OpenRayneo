// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * A read-only projection: active and unresolved tasks cannot be evicted by the recent history
 * limit. Only a live executing task exposes a cancel action.
 *
 * The history part of the list is not a screen preference. It reaches exactly as far back as the
 * receipt book still keeps a row — [TaskReceiptBook.RETENTION_MS] after the row ended — and holds
 * at most one full book ([TaskReceiptCodec.MAX_RECEIPTS]). If the list kept less, a receipt the
 * book still holds (and that the user may still have to re-query) would silently vanish from the
 * only place they can see it; if it kept more, it would show rows the book already dropped and
 * promise a record that no longer exists. Both numbers therefore come from the book, and each row
 * carries its own end ([TaskReceiptBook.expiresAt]) instead of the list guessing one from
 * [createdAt]: a task created six weeks ago and finished today is still inside the book's window.
 */
internal object AiWorkQueuePolicy {
    enum class Kind { ACTIVE, ATTENTION, HISTORY }

    /** How many history rows the list shows at most: everything one receipt book can hold. */
    const val HISTORY_LIMIT: Int = TaskReceiptCodec.MAX_RECEIPTS

    /**
     * Active first, then everything that still needs the user, then the newest history whose row
     * has not expired. [expiresAt] is the row's own end as the book computed it; a live row that
     * has no end yet answers [Long.MAX_VALUE] and is never trimmed. Every group stays newest first.
     */
    fun <T> visible(rows: List<T>, kind: (T) -> Kind, createdAt: (T) -> Long,
                    expiresAt: (T) -> Long = { Long.MAX_VALUE },
                    now: Long = System.currentTimeMillis()): List<T> {
        val ordered = rows.sortedByDescending(createdAt)
        return ordered.filter { kind(it) == Kind.ACTIVE } +
            ordered.filter { kind(it) == Kind.ATTENTION } +
            ordered.filter { kind(it) == Kind.HISTORY && expiresAt(it) > now }.take(HISTORY_LIMIT)
    }

    // Being active is not the same as exposing a cancel action. In particular
    // a read or a directly authorized write is still running without a review.
    fun liveKind(executing: Boolean, attention: Boolean): Kind = when {
        executing -> Kind.ACTIVE
        attention -> Kind.ATTENTION
        else -> Kind.HISTORY
    }

    fun statusText(approvals: Int, active: Int, attention: Int,
                   current: List<String>, latestHistory: String?, remoteSummary: String? = null): String = buildString {
        append("앱 도구 작업: 승인 대기 ").append(approvals).append("건, 실행 중 ").append(active)
            .append("건, 대기·재확인 ").append(attention).append("건.")
        remoteSummary?.let { append("\n").append(it) }
        current.take(3).forEach { append("\n").append(it) }
        if (approvals + active + attention == 0) {
            append("\n현재 대기하거나 실행 중인 도구가 없습니다.")
            latestHistory?.let { append("\n최근 기록(현재 실행 아님): ").append(it) }
        }
        if (attention > 0) append("\n미확인 결과는 자동 재실행하지 않습니다.")
    }

    fun canCancel(approved: Boolean, running: Boolean, executing: Boolean): Boolean =
        approved && running && executing
}

/**
 * Which group a receipt row belongs to. Only a row nothing can still need from the user is put in
 * [AiWorkQueuePolicy.Kind.HISTORY]; anything unresolved, unverified or undelivered stays in the
 * group that is never trimmed. Kept pure so the projection's rule is exercised without Android.
 */
internal object AiReceiptKind {
    private val UNRESOLVED = setOf(TaskReceiptBook.Screen.SUBMITTED, TaskReceiptBook.Screen.WORKING,
        TaskReceiptBook.Screen.NEEDS_INPUT, TaskReceiptBook.Screen.APPROVAL_REQUIRED)

    fun unresolved(screen: TaskReceiptBook.Screen): Boolean = screen in UNRESOLVED

    fun toolRow(screen: TaskReceiptBook.Screen, name: String,
                needsAttention: Boolean): AiWorkQueuePolicy.Kind {
        // A completed start-call receipt cannot prove or track the later navigation session.
        val navigationReceipt = name == "native_navigation_start" && screen == TaskReceiptBook.Screen.COMPLETED
        return if (!navigationReceipt && (unresolved(screen) ||
            screen == TaskReceiptBook.Screen.OUTCOME_UNKNOWN || needsAttention))
            AiWorkQueuePolicy.Kind.ATTENTION else AiWorkQueuePolicy.Kind.HISTORY
    }

    /** A task this phone handed to an Agent: an answer that never arrived is not history yet. */
    fun relayRow(execution: TaskReceiptBook.Execution): AiWorkQueuePolicy.Kind =
        if (execution.terminal) AiWorkQueuePolicy.Kind.HISTORY else AiWorkQueuePolicy.Kind.ATTENTION
}
