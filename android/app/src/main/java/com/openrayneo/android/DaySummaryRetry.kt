// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * Why the last attempt at a day's summary did not finish, and when asking again could.
 *
 * The maintenance tick looks for days that have no day-end summary every fifteen seconds
 * ([ConversationController.scheduleDaySummaries]), and nothing used to remember that a day had just
 * been attempted and could not be written. A day a free model cannot take — its daily quota spent,
 * one record's summary larger than a request, a model that this build may not use — was therefore
 * attempted four times a minute for as long as it stayed that way. Every one of those attempts set
 * `summarizing`, which flickers the home status line, refuses an AI model switch
 * (`AppModel.aiSwitchAllowed`, `BridgeService.canSwitchAiModel`) and blocks an in-app update, and
 * every one re-planned the day from its records (a record whose own summary is missing is read from
 * its transcript again, which is the expensive part of a day).
 *
 * What a failed attempt knows is enough to stop asking: a size or an eligibility refusal cannot
 * change while the day's records and the model stay the same, a spent quota needs a new window, and
 * a transient failure needs a pause that grows instead of a fixed tick. A change to the day's
 * records — more speech, a correction, a title — or a different model is a new fingerprint and is
 * attempted at once, because it is genuinely a different question.
 *
 * The ledger is deliberately in memory: it schedules retries and holds no paid-for work, and after a
 * restart every failure is re-learned at the cost of one attempt.
 */
internal class DaySummaryRetry(private val clock: () -> Long = System::currentTimeMillis) {
    /** The one thing a failed attempt says about the next one. */
    enum class Reason { TOO_LARGE, LIMITED, BLOCKED, TRANSIENT }

    /** The standing verdict for one day under one fingerprint. */
    class Entry internal constructor(val reason: Reason, val attempts: Int, val notBefore: Long,
                                     val fingerprint: String) {
        /** No further attempt with the same inputs can succeed; only a change can. */
        val spent: Boolean get() = notBefore == Long.MAX_VALUE
        fun eligible(now: Long): Boolean = now >= notBefore

        /** What the user is told once per attempt: a closed vocabulary, never record content. */
        fun describe(now: Long): String = when {
            spent && reason == Reason.TOO_LARGE ->
                "그날 기록이 바뀌거나 모델을 바꾸기 전에는 다시 시도하지 않습니다"
            spent -> "이 모델로는 보낼 수 없어 다시 시도하지 않습니다 · 모델을 바꾸면 다시 시도합니다"
            else -> "${minutesLeft(now)}분 뒤 다시 시도합니다"
        }

        private fun minutesLeft(now: Long): Long = ((notBefore - now + 59_999L) / 60_000L).coerceAtLeast(1L)
    }

    private val entries = LinkedHashMap<String, Entry>()

    /** Whether [date] may be attempted now with [fingerprint] as its inputs. */
    fun eligible(date: String, fingerprint: String, now: Long = clock()): Boolean {
        val entry = entries[date] ?: return true
        return entry.fingerprint != fingerprint || entry.eligible(now)
    }

    /** Remembers a failed attempt and returns what now stands for that day. */
    fun record(date: String, reason: Reason, fingerprint: String, now: Long = clock()): Entry {
        val previous = entries[date]
        val attempts = if (previous != null && previous.fingerprint == fingerprint) previous.attempts + 1 else 1
        val wait = waitMillis(reason, attempts)
        val entry = Entry(reason, attempts, if (wait == Long.MAX_VALUE) Long.MAX_VALUE else now + wait, fingerprint)
        entries[date] = entry
        while (entries.size > MAX_DAYS) entries.remove(entries.keys.first())
        return entry
    }

    /** A written day (or a day that no longer needs one) forgets its verdict. */
    fun clear(date: String) { entries.remove(date) }

    fun entry(date: String): Entry? = entries[date]

    companion object {
        /** Older days than this are not remembered; a month of them is already far more than the feed. */
        const val MAX_DAYS = 32
        /** A transient failure waits one minute, then doubles, up to half an hour. */
        const val TRANSIENT_BASE_MILLIS = 60_000L
        /** A spent free window is probed a quarter of an hour later, then less and less often. */
        const val LIMITED_BASE_MILLIS = 15 * 60_000L
        const val MAX_WAIT_MILLIS = 30 * 60_000L
        const val LIMITED_MAX_WAIT_MILLIS = 60 * 60_000L

        /** What the day's records and the selected model are, as one comparable value. */
        fun fingerprint(versions: List<Pair<String, Long>>, model: String): String =
            versions.sortedBy { it.first }.joinToString("|") { (id, change) -> "$id#$change" } + "→" + model

        /**
         * Which retry a failure earns. A size this model refused and an eligibility refusal are not
         * questions of time; a rate limit needs the free window; everything else (timeout, server,
         * malformed answer, an interrupted run) is worth one more try after a pause.
         */
        fun reasonOf(error: Throwable): Reason = when (error) {
            is SummaryTooLarge -> Reason.TOO_LARGE
            is SummaryPacingStop -> when (error.reason) {
                SummaryPacing.Reason.LIMITED -> Reason.LIMITED
                SummaryPacing.Reason.BUDGET -> Reason.TRANSIENT
            }
            is ModelCallRefusal -> when (error.failure) {
                TransportFailure.PAYLOAD_TOO_LARGE -> Reason.TOO_LARGE
                TransportFailure.RATE_LIMITED -> Reason.LIMITED
                TransportFailure.BLOCKED, TransportFailure.UNAUTHORIZED, TransportFailure.PAYMENT_REQUIRED,
                TransportFailure.DEPRECATED, TransportFailure.INELIGIBLE -> Reason.BLOCKED
                else -> Reason.TRANSIENT
            }
            else -> Reason.TRANSIENT
        }

        private fun waitMillis(reason: Reason, attempts: Int): Long = when (reason) {
            Reason.TOO_LARGE, Reason.BLOCKED -> Long.MAX_VALUE
            Reason.LIMITED -> backoff(LIMITED_BASE_MILLIS, LIMITED_MAX_WAIT_MILLIS, attempts)
            Reason.TRANSIENT -> backoff(TRANSIENT_BASE_MILLIS, MAX_WAIT_MILLIS, attempts)
        }

        private fun backoff(base: Long, cap: Long, attempts: Int): Long =
            minOf(cap, base shl (attempts - 1).coerceIn(0, 6))
    }
}
