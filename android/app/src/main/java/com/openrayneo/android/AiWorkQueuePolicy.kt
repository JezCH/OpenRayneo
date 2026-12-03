// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** A read-only projection: active and unresolved tasks cannot be evicted by
 * the recent history limit. Only a live executing task exposes a cancel action. */
internal object AiWorkQueuePolicy {
    enum class Kind { ACTIVE, ATTENTION, HISTORY }
    fun <T> visible(rows: List<T>, kind: (T) -> Kind, createdAt: (T) -> Long,
                    historyLimit: Int = 8): List<T> {
        val ordered = rows.sortedByDescending(createdAt)
        return ordered.filter { kind(it) == Kind.ACTIVE } +
            ordered.filter { kind(it) == Kind.ATTENTION } +
            ordered.filter { kind(it) == Kind.HISTORY }.take(historyLimit.coerceAtLeast(0))
    }
    fun canCancel(approved: Boolean, running: Boolean, executing: Boolean): Boolean =
        approved && running && executing
}
