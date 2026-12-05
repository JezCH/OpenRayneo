// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * A day the maintenance tick cannot summarize is asked for again only when asking could go
 * differently: a changed day or model at once, a spent free window later, a transient failure after
 * a growing pause — and never four times a minute while nothing changes.
 */
class DaySummaryRetryTest {
    private val day = "2026-12-04"
    private fun versions(vararg pairs: Pair<String, Long>) = pairs.toList()
    private val fingerprint = DaySummaryRetry.fingerprint(versions("a" to 7L, "b" to 3L), "groq/llama")

    @Test fun aDayOneRequestCannotHoldIsNotAskedAgainWhileNothingChanges() {
        val retry = DaySummaryRetry { 1_000L }
        assertTrue(retry.eligible(day, fingerprint))
        val entry = retry.record(day, DaySummaryRetry.Reason.TOO_LARGE, fingerprint)
        assertTrue(entry.spent)
        // Six hours of fifteen-second ticks would have been 1,440 attempts.
        for (tick in 1..1_440) assertFalse(retry.eligible(day, fingerprint, 1_000L + tick * 15_000L))
    }

    @Test fun aChangeToTheDayOrTheModelIsANewQuestion() {
        val retry = DaySummaryRetry { 1_000L }
        retry.record(day, DaySummaryRetry.Reason.TOO_LARGE, fingerprint)
        val moreSpeech = DaySummaryRetry.fingerprint(versions("a" to 8L, "b" to 3L), "groq/llama")
        assertTrue(retry.eligible(day, moreSpeech))
        val otherModel = DaySummaryRetry.fingerprint(versions("a" to 7L, "b" to 3L), "gemini/flash-lite")
        assertTrue(retry.eligible(day, otherModel))
        // Another day is a different question too.
        assertTrue(retry.eligible("2026-12-03", fingerprint))
    }

    @Test fun aChangeStartsThePauseOverRatherThanCountingIt() {
        val retry = DaySummaryRetry { 0L }
        assertEquals(1, retry.record(day, DaySummaryRetry.Reason.TRANSIENT, fingerprint, 0L).attempts)
        // The same question after its pause makes the pause grow.
        assertEquals(2, retry.record(day, DaySummaryRetry.Reason.TRANSIENT, fingerprint, 60_000L).attempts)
        // A day whose records changed is question number one again, with its first pause.
        val resumed = retry.record(day, DaySummaryRetry.Reason.TRANSIENT,
            DaySummaryRetry.fingerprint(versions("a" to 9L), "groq/llama"), 120_000L)
        assertEquals(1, resumed.attempts)
        assertEquals(180_000L, resumed.notBefore)
    }

    @Test fun aSpentFreeWindowIsProbedLessAndLessOften() {
        val retry = DaySummaryRetry { 0L }
        val waits = ArrayList<Long>()
        var now = 0L
        repeat(5) {
            val entry = retry.record(day, DaySummaryRetry.Reason.LIMITED, fingerprint, now)
            waits += entry.notBefore - now
            now = entry.notBefore
        }
        assertEquals(listOf(15 * 60_000L, 30 * 60_000L, 60 * 60_000L, 60 * 60_000L, 60 * 60_000L), waits)
        assertFalse(retry.eligible(day, fingerprint, now - 1))
        assertTrue(retry.eligible(day, fingerprint, now))
    }

    @Test fun aTransientFailureWaitsOneMinuteThenDoublesUpToHalfAnHour() {
        val retry = DaySummaryRetry { 0L }
        val waits = ArrayList<Long>()
        var now = 0L
        repeat(7) {
            val entry = retry.record(day, DaySummaryRetry.Reason.TRANSIENT, fingerprint, now)
            waits += entry.notBefore - now
            now = entry.notBefore
        }
        assertEquals(listOf(60_000L, 120_000L, 240_000L, 480_000L, 960_000L, 1_800_000L, 1_800_000L), waits)
    }

    @Test fun anUnusableModelWaitsForADifferentModel() {
        val retry = DaySummaryRetry { 0L }
        assertTrue(retry.record(day, DaySummaryRetry.Reason.BLOCKED, fingerprint).spent)
        assertFalse(retry.eligible(day, fingerprint, Long.MAX_VALUE - 1))
        assertTrue(retry.eligible(day, DaySummaryRetry.fingerprint(versions("a" to 7L), "gemini/flash")))
    }

    @Test fun aWrittenDayForgetsItsVerdict() {
        val retry = DaySummaryRetry { 0L }
        retry.record(day, DaySummaryRetry.Reason.TOO_LARGE, fingerprint)
        retry.clear(day)
        assertNull(retry.entry(day))
        assertTrue(retry.eligible(day, fingerprint, 0L))
    }

    @Test fun whatTheUserIsToldIsOneClosedSentence() {
        val retry = DaySummaryRetry { 0L }
        val limited = retry.record(day, DaySummaryRetry.Reason.LIMITED, fingerprint, 0L)
        assertEquals("15분 뒤 다시 시도합니다", limited.describe(0L))
        assertEquals("1분 뒤 다시 시도합니다", limited.describe(15 * 60_000L - 1))
        val tooLarge = retry.record("2026-12-03", DaySummaryRetry.Reason.TOO_LARGE, fingerprint, 0L)
        assertEquals("그날 기록이 바뀌거나 모델을 바꾸기 전에는 다시 시도하지 않습니다", tooLarge.describe(0L))
        val blocked = retry.record("2026-12-02", DaySummaryRetry.Reason.BLOCKED, fingerprint, 0L)
        assertEquals("이 모델로는 보낼 수 없어 다시 시도하지 않습니다 · 모델을 바꾸면 다시 시도합니다", blocked.describe(0L))
    }

    @Test fun aFingerprintIgnoresRecordOrderAndCarriesTheModel() {
        assertEquals(DaySummaryRetry.fingerprint(versions("a" to 1L, "b" to 2L), "m"),
            DaySummaryRetry.fingerprint(versions("b" to 2L, "a" to 1L), "m"))
        assertTrue(DaySummaryRetry.fingerprint(versions("a" to 1L), "m") !=
            DaySummaryRetry.fingerprint(versions("a" to 1L), "n"))
        assertTrue(DaySummaryRetry.fingerprint(versions("a" to 1L), "m") !=
            DaySummaryRetry.fingerprint(versions("a" to 2L), "m"))
    }

    @Test fun onlyTheMostRecentDaysAreRemembered() {
        val retry = DaySummaryRetry { 0L }
        for (index in 1..DaySummaryRetry.MAX_DAYS + 4) retry.record("day-$index", DaySummaryRetry.Reason.TRANSIENT, fingerprint, 0L)
        assertNull(retry.entry("day-1"))
        assertNotNull(retry.entry("day-${DaySummaryRetry.MAX_DAYS + 4}"))
    }

    @Test fun aSizeOrEligibilityRefusalIsNotAQuestionOfTime() {
        assertEquals(DaySummaryRetry.Reason.TOO_LARGE, DaySummaryRetry.reasonOf(SummaryTooLarge("한도 초과")))
        assertEquals(DaySummaryRetry.Reason.TOO_LARGE, DaySummaryRetry.reasonOf(
            ModelCallRefusal(TransportFailure.PAYLOAD_TOO_LARGE, "too-large", "너무 큼")))
        assertEquals(DaySummaryRetry.Reason.BLOCKED, DaySummaryRetry.reasonOf(
            ModelCallRefusal(TransportFailure.BLOCKED, "blocked", "차단")))
        assertEquals(DaySummaryRetry.Reason.BLOCKED, DaySummaryRetry.reasonOf(
            ModelCallRefusal(TransportFailure.DEPRECATED, "retired", "종료")))
        assertEquals(DaySummaryRetry.Reason.LIMITED, DaySummaryRetry.reasonOf(
            ModelCallRefusal(TransportFailure.RATE_LIMITED, "tokens-day", "한도")))
        assertEquals(DaySummaryRetry.Reason.LIMITED, DaySummaryRetry.reasonOf(
            SummaryPacingStop(SummaryPacing.Reason.LIMITED, "한도")))
        assertEquals(DaySummaryRetry.Reason.TRANSIENT, DaySummaryRetry.reasonOf(
            SummaryPacingStop(SummaryPacing.Reason.BUDGET, "대기 한도")))
        assertEquals(DaySummaryRetry.Reason.TRANSIENT, DaySummaryRetry.reasonOf(
            ModelCallRefusal(TransportFailure.SERVER, "server", "서버")))
        assertEquals(DaySummaryRetry.Reason.TRANSIENT, DaySummaryRetry.reasonOf(IOException("끊김")))
    }
}
