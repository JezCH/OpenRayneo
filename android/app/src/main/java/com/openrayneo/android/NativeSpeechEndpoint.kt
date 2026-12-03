// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** ASR sentence endpoints are not authorization to execute a native turn.
 * Use monotonic times and keep waiting while actual speech or interim text is unresolved. */
internal object NativeSpeechEndpoint {
    data class Decision(val readyAt: Long, val expired: Boolean)
    fun decide(now: Long, start: Long, change: Long, partial: Boolean, partialAt: Long,
               speaking: Boolean, speechAt: Long, finalHold: Long,
               attributionPending: Boolean = false): Decision {
        // A recognized final is still unresolved for execution until its
        // speaker attribution and durable transcript commit are ready.
        val unresolved = speaking || partial || attributionPending
        val deadline = if (speaking || attributionPending) start + 60_000L
            else minOf(maxOf(partialAt, speechAt) + 8_000L, start + 60_000L)
        return if (unresolved) Decision(deadline, now >= deadline)
        else Decision(maxOf(change + 1_100L, finalHold), false)
    }
}
