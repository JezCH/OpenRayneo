// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * When a summary written in several parts may send its next part.
 *
 * Each part reserves almost a whole minute of a free model's token ceiling (Groq: 8,000 TPM, of
 * which 2,048 are reserved for the answer), so a second part sent immediately is refused by this
 * app's own budget guard — and the old refusal path treated that as "move to another provider",
 * which is not what is happening: the same provider simply needs the minute to roll over. Waiting
 * is the correct answer, and it is bounded here: one pause at a time, and a total per summary, so a
 * background summary can never sit on a free tier's window for an unbounded time and can never
 * turn a rate limit into a paid call or a repeated wasted request.
 */
internal object SummaryPacing {
    /** A longer single pause means the limit will not lift soon enough to keep this run alive. */
    const val MAX_PAUSE_MILLIS = 90_000L

    /** Total time one summary may spend waiting for minute windows. */
    const val BUDGET_MILLIS = 8 * 60_000L

    sealed class Step {
        /** The bucket can take this part now. */
        object Send : Step()

        /** Wait this long, then ask again. */
        data class Pause(val millis: Long) : Step()

        /** This run cannot continue; the previous summary and `summaryStale` are left as they were. */
        data class Stop(val reason: Reason) : Step()
    }

    enum class Reason { LIMITED, BUDGET }

    fun step(waitMillis: Long, spentMillis: Long): Step = when {
        waitMillis <= 0 -> Step.Send
        waitMillis == Long.MAX_VALUE -> Step.Stop(Reason.LIMITED)
        waitMillis > MAX_PAUSE_MILLIS -> Step.Stop(Reason.LIMITED)
        spentMillis + waitMillis > BUDGET_MILLIS -> Step.Stop(Reason.BUDGET)
        else -> Step.Pause(waitMillis)
    }

    /**
     * What the user is told when a record could not be summarized in one run. [committed] is true
     * when the parts written before the stop are already saved, so the next pass only continues
     * instead of rewriting them.
     */
    fun message(reason: Reason, part: Int, total: Int, committed: Boolean = false): String = when (reason) {
        Reason.LIMITED -> if (committed)
            "무료 모델의 한도 때문에 ${total}구간 중 ${part}구간까지 정리했습니다 · 남은 구간은 다음에 이어서 정리합니다 · 유료 경로로 전환하지 않음"
        else "무료 모델의 한도 때문에 ${total}구간 중 ${part}구간에서 이어서 요약할 수 없습니다 · 이전 요약은 그대로 두었고 다음 자동 요약에서 다시 시도합니다 · 유료 경로로 전환하지 않음"
        Reason.BUDGET -> if (committed)
            "무료 분당 한도에 맞춰 나눠 정리하는 데 필요한 대기가 이번 실행의 한도를 넘었습니다(${total}구간 중 ${part}구간까지 저장) · 남은 구간은 다음에 이어서 정리합니다"
        else "무료 분당 한도에 맞춰 나눠 요약하는 데 필요한 대기가 이번 실행의 한도를 넘었습니다(${total}구간 중 ${part}구간까지 완료) · 이전 요약은 그대로 두었고 다음 자동 요약에서 다시 시도합니다"
    }
}
