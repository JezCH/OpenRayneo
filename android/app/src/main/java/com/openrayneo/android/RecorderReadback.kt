// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * The glasses' own recorder (0x0e) is read once when the link becomes FULL. A rejected,
 * unanswered or late reply leaves it UNKNOWN, and the native start gate requires a confirmed
 * IDLE, so one lost reply disables stock navigation start for the whole connection while the
 * capture paths admit on the same unknown state. Re-ask read-only, a bounded number of times.
 *
 * Only the device's own report (0x0e type 5, action 2, state 1..3) is evidence. A successful
 * socket write, an earlier reply and an ACK are not. Nothing here writes, starts, stops or
 * deletes a device recording.
 */
internal object RecorderReadbackPolicy {
    private val DELAYS_MS = longArrayOf(2_000L, 5_000L, 12_000L)

    enum class Admission { FREE, OCCUPIED, UNCONFIRMED }

    /** UNKNOWN is never "free": it is a state nobody has read yet. */
    fun admission(state: NativeRecorderState) = when {
        state == NativeRecorderState.IDLE -> Admission.FREE
        state.occupied -> Admission.OCCUPIED
        else -> Admission.UNCONFIRMED
    }

    /** Delay before the next read-only query, or null when the state is confirmed
     * or this connection has already used its bounded attempts. */
    fun nextDelayMs(state: NativeRecorderState, attempts: Int): Long? =
        if (state.confirmed || attempts !in DELAYS_MS.indices) null else DELAYS_MS[attempts]

    /** Longest wait after the last attempt: no caller can wait past this for a new state. */
    val exhaustedAfterMs: Long get() = DELAYS_MS.sum()
}
