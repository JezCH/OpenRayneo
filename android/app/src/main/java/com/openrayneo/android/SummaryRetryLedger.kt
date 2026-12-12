// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * Why the last attempt at a summary did not finish, and when asking again could.
 *
 * Two summaries are asked for again by a fifteen-second maintenance tick rather than by the user:
 * a day's summary for a day that has no day-end summary ([ConversationController.scheduleDaySummaries])
 * and a finished record's own summary for a record whose summary stops short of its speech
 * ([ConversationController.scheduleRecordSummaries]). Nothing used to remember that an attempt had
 * just been made and could not be written, so a summary a free model cannot take — its daily quota
 * spent, one part larger than a request, a model that this build may not use — was attempted four
 * times a minute for as long as it stayed that way. Every one of those attempts set `summarizing`,
 * which flickers the home status line, refuses an AI model switch (`AppModel.aiSwitchAllowed`,
 * `BridgeService.canSwitchAiModel`) and blocks an in-app update, and every one re-planned the work
 * from its records (a record whose own summary is missing is read from its transcript again, which
 * is the expensive part of a day).
 *
 * What a failed attempt knows is enough to stop asking: a size or an eligibility refusal cannot
 * change while the summarized work and the model stay the same, a spent quota needs a new window,
 * and a transient failure needs a pause that grows instead of a fixed tick. A change to the work —
 * more speech, a correction, a title — or a different model is a new fingerprint and is attempted at
 * once, because it is genuinely a different question.
 *
 * The same ledger answers both questions because they differ only in what they are keyed by (a date
 * or a record id), how many verdicts are worth remembering, and what the screen calls the subject;
 * the scheduling policy, the reasons and the wording of the retry must not drift apart between them.
 *
 * The ledger is deliberately in memory: it schedules retries and holds no paid-for work, and after a
 * restart every failure is re-learned at the cost of one attempt.
 */
internal class SummaryRetryLedger(private val scope: Scope = Scope.DAY,
                                  private val clock: () -> Long = System::currentTimeMillis) {
    /** What the ledger is remembering: one verdict per date, or one per record. */
    enum class Scope { DAY, RECORD }

    /** The one thing a failed attempt says about the next one. */
    enum class Reason { TOO_LARGE, LIMITED, BLOCKED, TRANSIENT }

    /** The standing verdict for one day or record under one fingerprint. */
    class Entry internal constructor(val reason: Reason, val attempts: Int, val notBefore: Long,
                                     val fingerprint: String, private val scope: Scope) {
        /** No further attempt with the same inputs can succeed; only a change can. */
        val spent: Boolean get() = notBefore == Long.MAX_VALUE
        fun eligible(now: Long): Boolean = now >= notBefore

        /**
         * What the user is told once per attempt: a closed vocabulary, never record content.
         *
         * A record's line sits under the record's own "요약 갱신 필요" note until the summary is
         * written, and that note is not repainted every minute, so a record says what will happen
         * rather than counting down a wait it cannot keep current. A day's line is published with
         * the failure itself, so it can name the wait.
         */
        fun describe(now: Long): String = when {
            spent && reason == Reason.TOO_LARGE -> if (scope == Scope.DAY)
                "그날 기록이 바뀌거나 모델을 바꾸기 전에는 다시 시도하지 않습니다"
            else "이 기록이 바뀌거나 모델을 바꾸기 전에는 다시 시도하지 않습니다"
            spent -> "이 모델로는 보낼 수 없어 다시 시도하지 않습니다 · 모델을 바꾸면 다시 시도합니다"
            scope == Scope.RECORD -> "남은 구간은 자동으로 다시 정리합니다"
            else -> "${minutesLeft(now)}분 뒤 다시 시도합니다"
        }

        private fun minutesLeft(now: Long): Long = ((notBefore - now + 59_999L) / 60_000L).coerceAtLeast(1L)
    }

    private val entries = LinkedHashMap<String, Entry>()

    /** How many verdicts are worth remembering for this scope. */
    private val capacity: Int get() = if (scope == Scope.DAY) MAX_DAYS else MAX_RECORDS

    /** Whether [key] may be attempted now with [fingerprint] as its inputs. */
    fun eligible(key: String, fingerprint: String, now: Long = clock()): Boolean {
        val entry = entries[key] ?: return true
        return entry.fingerprint != fingerprint || entry.eligible(now)
    }

    /** Remembers a failed attempt and returns what now stands for that day or record. */
    fun record(key: String, reason: Reason, fingerprint: String, now: Long = clock()): Entry {
        val previous = entries[key]
        val attempts = if (previous != null && previous.fingerprint == fingerprint) previous.attempts + 1 else 1
        val wait = waitMillis(reason, attempts)
        val entry = Entry(reason, attempts, if (wait == Long.MAX_VALUE) Long.MAX_VALUE else now + wait, fingerprint, scope)
        entries[key] = entry
        while (entries.size > capacity) entries.remove(entries.keys.first())
        return entry
    }

    /** A written summary (or work that no longer needs one) forgets its verdict. */
    fun clear(key: String) { entries.remove(key) }

    fun entry(key: String): Entry? = entries[key]

    /** What stands for every remembered key, for the line a record shows under its stale summary. */
    fun notes(now: Long = clock()): Map<String, String> =
        entries.entries.associate { (key, entry) -> key to entry.describe(now) }

    companion object {
        /** Older days than this are not remembered; a month of them is already far more than the feed. */
        const val MAX_DAYS = 32
        /** A record is remembered while it is recent enough to be opened from the feed. */
        const val MAX_RECORDS = 48
        /** A transient failure waits one minute, then doubles, up to half an hour. */
        const val TRANSIENT_BASE_MILLIS = 60_000L
        /** A spent free window is probed a quarter of an hour later, then less and less often. */
        const val LIMITED_BASE_MILLIS = 15 * 60_000L
        const val MAX_WAIT_MILLIS = 30 * 60_000L
        const val LIMITED_MAX_WAIT_MILLIS = 60 * 60_000L

        /** What the summarized work and the selected model are, as one comparable value. */
        fun fingerprint(versions: List<Pair<String, Long>>, model: String): String =
            versions.sortedBy { it.first }.joinToString("|") { (id, change) -> "$id#$change" } + "→" + model

        /**
         * Which retry a failure earns. A size this model refused and an eligibility refusal are not
         * questions of time; a rate limit needs the free window; everything else (timeout, server,
         * malformed answer, an interrupted run) is worth one more try after a pause.
         */
        fun reasonOf(error: Throwable): Reason = when (error) {
            is SummaryTooLarge -> Reason.TOO_LARGE
            is SummaryPacingStop -> reasonOf(error.reason)
            is ModelCallRefusal -> when (error.failure) {
                TransportFailure.PAYLOAD_TOO_LARGE -> Reason.TOO_LARGE
                TransportFailure.RATE_LIMITED -> Reason.LIMITED
                TransportFailure.BLOCKED, TransportFailure.UNAUTHORIZED, TransportFailure.PAYMENT_REQUIRED,
                TransportFailure.DEPRECATED, TransportFailure.INELIGIBLE -> Reason.BLOCKED
                else -> Reason.TRANSIENT
            }
            else -> Reason.TRANSIENT
        }

        /** The same verdict for a pass that stopped because of its own free-limit pacing. */
        fun reasonOf(pacing: SummaryPacing.Reason): Reason = when (pacing) {
            SummaryPacing.Reason.LIMITED -> Reason.LIMITED
            SummaryPacing.Reason.BUDGET -> Reason.TRANSIENT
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
