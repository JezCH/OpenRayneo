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

    /** What this connection's recorder read has come to, as a screen has to say it. */
    enum class Standing {
        /** The device reported the state on this connection. */
        CONFIRMED,
        /** A read is in flight or scheduled, so the answer may still arrive. */
        READING,
        /** Every read this connection made ended without a report; nothing is asking any more. */
        UNREAD,
    }

    /**
     * The three states a caller may be in. [UNREAD] is not [READING]: after the bounded sequence
     * ends nothing is in flight, and a screen that keeps saying "다시 읽는 중" describes a read
     * that does not exist and leaves the user no next step.
     */
    fun standing(state: NativeRecorderState, scheduled: Boolean): Standing = when {
        state.confirmed -> Standing.CONFIRMED
        scheduled -> Standing.READING
        else -> Standing.UNREAD
    }

    /**
     * Why a stock start is still waiting on the recorder, in the words the phone shows.
     *
     * The waiting message used to be one fixed sentence ("다시 읽는 중") for both the state where
     * a read is running and the state where the bounded sequence had already ended — the second
     * is a dead end that expires the user's request while the screen claims work is happening.
     */
    fun waitReason(state: NativeRecorderState, scheduled: Boolean): String = when (standing(state, scheduled)) {
        Standing.READING -> "안경 녹음 상태 확인 중"
        Standing.UNREAD -> "안경 녹음 상태 미확인 · 안경이 응답하지 않았습니다. 안경 화면을 확인한 뒤 다시 시도하세요"
        Standing.CONFIRMED -> state.label
    }

    /**
     * Read-only re-asks while the user's own stock start is waiting, after the automatic
     * sequence ended without a report.
     *
     * The automatic sequence exists for a connection, not for a request; a user who asked for
     * navigation is a new, bounded reason to ask once more, and the reply itself is the only
     * evidence that can let that request proceed. The budget belongs to one wait: it is reset
     * when no start is waiting, so a request cannot turn into a background poll.
     */
    fun startWaitDelayMs(readsUsed: Int): Long? =
        if (readsUsed in 0 until MAX_START_WAIT_READS) START_WAIT_DELAYS[readsUsed] else null

    const val MAX_START_WAIT_READS = 3

    private val START_WAIT_DELAYS = longArrayOf(2_000L, 6_000L, 10_000L)

    /** Delay before the next read-only query, or null when the state is confirmed
     * or this connection has already used its bounded attempts. */
    fun nextDelayMs(state: NativeRecorderState, attempts: Int): Long? =
        if (state.confirmed || attempts !in DELAYS_MS.indices) null else DELAYS_MS[attempts]

    /** Longest wait after the last attempt: no caller can wait past this for a new state. */
    val exhaustedAfterMs: Long get() = DELAYS_MS.sum()
}
