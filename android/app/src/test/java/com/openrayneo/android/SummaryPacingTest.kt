// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A summary written in parts waits for the free bucket's minute instead of failing or hammering it,
 * and stops as soon as waiting cannot help.
 */
class SummaryPacingTest {
    @Test fun aFreeBucketThatCanTakeThePartSendsIt() {
        assertEquals(SummaryPacing.Step.Send, SummaryPacing.step(0, 0))
        assertEquals(SummaryPacing.Step.Send, SummaryPacing.step(-1, 5_000))
    }

    @Test fun aMinuteWindowIsWaitedForAndThenAskedAgain() {
        val step = SummaryPacing.step(48_000, 0)
        assertTrue(step is SummaryPacing.Step.Pause)
        assertEquals(48_000L, (step as SummaryPacing.Step.Pause).millis)
    }

    @Test fun aWaitLongerThanOnePauseEndsTheRun() {
        val step = SummaryPacing.step(SummaryPacing.MAX_PAUSE_MILLIS + 1, 0)
        assertEquals(SummaryPacing.Step.Stop(SummaryPacing.Reason.LIMITED), step)
    }

    @Test fun aDayThatCannotBeWaitedForEndsTheRun() {
        assertEquals(SummaryPacing.Step.Stop(SummaryPacing.Reason.LIMITED), SummaryPacing.step(Long.MAX_VALUE, 0))
    }

    @Test fun theRunStopsBeforeItsTotalWaitBudgetIsSpent() {
        assertEquals(SummaryPacing.Step.Pause(60_000), SummaryPacing.step(60_000, 5 * 60_000))
        assertEquals(SummaryPacing.Step.Stop(SummaryPacing.Reason.BUDGET), SummaryPacing.step(60_000, 8 * 60_000))
        assertEquals(SummaryPacing.Step.Stop(SummaryPacing.Reason.BUDGET), SummaryPacing.step(30_000, SummaryPacing.BUDGET_MILLIS - 10_000))
    }

    @Test fun whatTheUserIsToldNamesTheLimitAndKeepsThePreviousSummary() {
        val limited = SummaryPacing.message(SummaryPacing.Reason.LIMITED, 3, 5)
        assertTrue(limited, limited.contains("5구간 중 3구간"))
        assertTrue(limited, limited.contains("이전 요약은 그대로"))
        assertTrue(limited, limited.contains("유료 경로로 전환하지 않음"))
        val budget = SummaryPacing.message(SummaryPacing.Reason.BUDGET, 2, 4)
        assertTrue(budget, budget.contains("4구간 중 2구간까지 완료"))
        assertTrue(budget, budget.contains("다음 자동 요약"))
    }

    @Test fun partsAlreadySavedAreSaidToContinueRatherThanToBeLost() {
        // A running summary saves every part as it is written, so a later limit costs only what is
        // left, and the user is told that instead of "the previous summary is untouched".
        val limited = SummaryPacing.message(SummaryPacing.Reason.LIMITED, 2, 9, committed = true)
        assertTrue(limited, limited.contains("9구간 중 2구간까지 정리했습니다"))
        assertTrue(limited, limited.contains("이어서 정리"))
        assertTrue(limited, !limited.contains("이전 요약은 그대로"))
        val budget = SummaryPacing.message(SummaryPacing.Reason.BUDGET, 4, 9, committed = true)
        assertTrue(budget, budget.contains("4구간까지 저장"))
        assertTrue(budget, budget.contains("이어서 정리"))
    }
}
