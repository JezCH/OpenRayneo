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
class SummaryRetryLedgerTest {
    private val day = "2026-12-04"
    private fun versions(vararg pairs: Pair<String, Long>) = pairs.toList()
    private val fingerprint = SummaryRetryLedger.fingerprint(versions("a" to 7L, "b" to 3L), "groq/llama")

    @Test fun aDayOneRequestCannotHoldIsNotAskedAgainWhileNothingChanges() {
        val retry = SummaryRetryLedger { 1_000L }
        assertTrue(retry.eligible(day, fingerprint))
        val entry = retry.record(day, SummaryRetryLedger.Reason.TOO_LARGE, fingerprint)
        assertTrue(entry.spent)
        // Six hours of fifteen-second ticks would have been 1,440 attempts.
        for (tick in 1..1_440) assertFalse(retry.eligible(day, fingerprint, 1_000L + tick * 15_000L))
    }

    @Test fun aChangeToTheDayOrTheModelIsANewQuestion() {
        val retry = SummaryRetryLedger { 1_000L }
        retry.record(day, SummaryRetryLedger.Reason.TOO_LARGE, fingerprint)
        val moreSpeech = SummaryRetryLedger.fingerprint(versions("a" to 8L, "b" to 3L), "groq/llama")
        assertTrue(retry.eligible(day, moreSpeech))
        val otherModel = SummaryRetryLedger.fingerprint(versions("a" to 7L, "b" to 3L), "gemini/flash-lite")
        assertTrue(retry.eligible(day, otherModel))
        // Another day is a different question too.
        assertTrue(retry.eligible("2026-12-03", fingerprint))
    }

    @Test fun aChangeStartsThePauseOverRatherThanCountingIt() {
        val retry = SummaryRetryLedger { 0L }
        assertEquals(1, retry.record(day, SummaryRetryLedger.Reason.TRANSIENT, fingerprint, 0L).attempts)
        // The same question after its pause makes the pause grow.
        assertEquals(2, retry.record(day, SummaryRetryLedger.Reason.TRANSIENT, fingerprint, 60_000L).attempts)
        // A day whose records changed is question number one again, with its first pause.
        val resumed = retry.record(day, SummaryRetryLedger.Reason.TRANSIENT,
            SummaryRetryLedger.fingerprint(versions("a" to 9L), "groq/llama"), 120_000L)
        assertEquals(1, resumed.attempts)
        assertEquals(180_000L, resumed.notBefore)
    }

    @Test fun aSpentFreeWindowIsProbedLessAndLessOften() {
        val retry = SummaryRetryLedger { 0L }
        val waits = ArrayList<Long>()
        var now = 0L
        repeat(5) {
            val entry = retry.record(day, SummaryRetryLedger.Reason.LIMITED, fingerprint, now)
            waits += entry.notBefore - now
            now = entry.notBefore
        }
        assertEquals(listOf(15 * 60_000L, 30 * 60_000L, 60 * 60_000L, 60 * 60_000L, 60 * 60_000L), waits)
        assertFalse(retry.eligible(day, fingerprint, now - 1))
        assertTrue(retry.eligible(day, fingerprint, now))
    }

    @Test fun aTransientFailureWaitsOneMinuteThenDoublesUpToHalfAnHour() {
        val retry = SummaryRetryLedger { 0L }
        val waits = ArrayList<Long>()
        var now = 0L
        repeat(7) {
            val entry = retry.record(day, SummaryRetryLedger.Reason.TRANSIENT, fingerprint, now)
            waits += entry.notBefore - now
            now = entry.notBefore
        }
        assertEquals(listOf(60_000L, 120_000L, 240_000L, 480_000L, 960_000L, 1_800_000L, 1_800_000L), waits)
    }

    @Test fun anUnusableModelWaitsForADifferentModel() {
        val retry = SummaryRetryLedger { 0L }
        assertTrue(retry.record(day, SummaryRetryLedger.Reason.BLOCKED, fingerprint).spent)
        assertFalse(retry.eligible(day, fingerprint, Long.MAX_VALUE - 1))
        assertTrue(retry.eligible(day, SummaryRetryLedger.fingerprint(versions("a" to 7L), "gemini/flash")))
    }

    @Test fun aWrittenDayForgetsItsVerdict() {
        val retry = SummaryRetryLedger { 0L }
        retry.record(day, SummaryRetryLedger.Reason.TOO_LARGE, fingerprint)
        retry.clear(day)
        assertNull(retry.entry(day))
        assertTrue(retry.eligible(day, fingerprint, 0L))
    }

    @Test fun whatTheUserIsToldIsOneClosedSentence() {
        val retry = SummaryRetryLedger { 0L }
        val limited = retry.record(day, SummaryRetryLedger.Reason.LIMITED, fingerprint, 0L)
        assertEquals("15분 뒤 다시 시도합니다", limited.describe(0L))
        assertEquals("1분 뒤 다시 시도합니다", limited.describe(15 * 60_000L - 1))
        val tooLarge = retry.record("2026-12-03", SummaryRetryLedger.Reason.TOO_LARGE, fingerprint, 0L)
        assertEquals("그날 기록이 바뀌거나 모델을 바꾸기 전에는 다시 시도하지 않습니다", tooLarge.describe(0L))
        val blocked = retry.record("2026-12-02", SummaryRetryLedger.Reason.BLOCKED, fingerprint, 0L)
        assertEquals("이 모델로는 보낼 수 없어 다시 시도하지 않습니다 · 모델을 바꾸면 다시 시도합니다", blocked.describe(0L))
    }

    @Test fun aFingerprintIgnoresRecordOrderAndCarriesTheModel() {
        assertEquals(SummaryRetryLedger.fingerprint(versions("a" to 1L, "b" to 2L), "m"),
            SummaryRetryLedger.fingerprint(versions("b" to 2L, "a" to 1L), "m"))
        assertTrue(SummaryRetryLedger.fingerprint(versions("a" to 1L), "m") !=
            SummaryRetryLedger.fingerprint(versions("a" to 1L), "n"))
        assertTrue(SummaryRetryLedger.fingerprint(versions("a" to 1L), "m") !=
            SummaryRetryLedger.fingerprint(versions("a" to 2L), "m"))
    }

    @Test fun onlyTheMostRecentDaysAreRemembered() {
        val retry = SummaryRetryLedger { 0L }
        for (index in 1..SummaryRetryLedger.MAX_DAYS + 4) retry.record("day-$index", SummaryRetryLedger.Reason.TRANSIENT, fingerprint, 0L)
        assertNull(retry.entry("day-1"))
        assertNotNull(retry.entry("day-${SummaryRetryLedger.MAX_DAYS + 4}"))
    }

    @Test fun aSizeOrEligibilityRefusalIsNotAQuestionOfTime() {
        assertEquals(SummaryRetryLedger.Reason.TOO_LARGE, SummaryRetryLedger.reasonOf(SummaryTooLarge("한도 초과")))
        assertEquals(SummaryRetryLedger.Reason.TOO_LARGE, SummaryRetryLedger.reasonOf(
            ModelCallRefusal(TransportFailure.PAYLOAD_TOO_LARGE, "too-large", "너무 큼")))
        assertEquals(SummaryRetryLedger.Reason.BLOCKED, SummaryRetryLedger.reasonOf(
            ModelCallRefusal(TransportFailure.BLOCKED, "blocked", "차단")))
        assertEquals(SummaryRetryLedger.Reason.BLOCKED, SummaryRetryLedger.reasonOf(
            ModelCallRefusal(TransportFailure.DEPRECATED, "retired", "종료")))
        assertEquals(SummaryRetryLedger.Reason.LIMITED, SummaryRetryLedger.reasonOf(
            ModelCallRefusal(TransportFailure.RATE_LIMITED, "tokens-day", "한도")))
        assertEquals(SummaryRetryLedger.Reason.LIMITED, SummaryRetryLedger.reasonOf(
            SummaryPacingStop(SummaryPacing.Reason.LIMITED, "한도")))
        assertEquals(SummaryRetryLedger.Reason.TRANSIENT, SummaryRetryLedger.reasonOf(
            SummaryPacingStop(SummaryPacing.Reason.BUDGET, "대기 한도")))
        assertEquals(SummaryRetryLedger.Reason.TRANSIENT, SummaryRetryLedger.reasonOf(
            ModelCallRefusal(TransportFailure.SERVER, "server", "서버")))
        assertEquals(SummaryRetryLedger.Reason.TRANSIENT, SummaryRetryLedger.reasonOf(IOException("끊김")))
    }

    /** The record scope is the same policy under a different key, capacity and wording. */
    private val records = SummaryRetryLedger(SummaryRetryLedger.Scope.RECORD) { 0L }
    private val recordFingerprint = SummaryRetryLedger.fingerprint(versions("rec-1" to 4L), "groq/llama")

    @Test fun aRecordPassTheFreeWindowEndedIsNotAskedForAgainOnTheNextTick() {
        assertTrue(records.eligible("rec-1", recordFingerprint, 0L))
        val entry = records.record("rec-1", SummaryRetryLedger.Reason.LIMITED, recordFingerprint, 0L)
        assertFalse(entry.spent)
        // Fifteen minutes of a fifteen-second tick would have been 60 attempts on the same window.
        for (tick in 1..59) assertFalse(records.eligible("rec-1", recordFingerprint, tick * 15_000L))
        assertEquals(60, 15 * 60_000L / 15_000L)
        assertTrue(records.eligible("rec-1", recordFingerprint, entry.notBefore))
        // The next record is a different question and is not held back.
        assertTrue(records.eligible("rec-2", recordFingerprint, 0L))
    }

    @Test fun aRecordWhosePartsOtherwiseLandedWaitsForItsNextWindowThenContinues() {
        // The first pass wrote two of five parts and the free window ended: the record keeps the
        // parts it paid for, and the ledger keeps only when asking again could go differently.
        records.record("rec-3", SummaryRetryLedger.Reason.LIMITED, recordFingerprint, 0L)
        val second = records.record("rec-3", SummaryRetryLedger.Reason.LIMITED, recordFingerprint, 15 * 60_000L)
        assertEquals(2, second.attempts)
        assertFalse(second.spent)
        assertEquals("남은 구간은 자동으로 다시 정리합니다", second.describe(15 * 60_000L))
    }

    @Test fun aRecordOnePartCannotHoldIsNotAskedForAgainUntilItOrTheModelChanges() {
        val entry = records.record("rec-4", SummaryRetryLedger.Reason.TOO_LARGE, recordFingerprint, 0L)
        assertTrue(entry.spent)
        assertEquals("이 기록이 바뀌거나 모델을 바꾸기 전에는 다시 시도하지 않습니다", entry.describe(0L))
        for (tick in 1..1_440) assertFalse(records.eligible("rec-4", recordFingerprint, tick * 15_000L))
        val sameWork = SummaryRetryLedger.fingerprint(versions("rec-1" to 4L), "groq/llama")
        val corrected = SummaryRetryLedger.fingerprint(versions("rec-1" to 5L), "groq/llama")
        assertFalse(records.eligible("rec-4", sameWork, 6 * 60 * 60_000L))
        assertTrue(records.eligible("rec-4", corrected, 6 * 60 * 60_000L))
    }

    @Test fun theScreenIsGivenOneClosedLinePerRecordThatIsStillWaiting() {
        records.record("rec-5", SummaryRetryLedger.Reason.LIMITED, recordFingerprint, 0L)
        records.record("rec-6", SummaryRetryLedger.Reason.BLOCKED, recordFingerprint, 0L)
        assertEquals(mapOf(
            "rec-5" to "남은 구간은 자동으로 다시 정리합니다",
            "rec-6" to "이 모델로는 보낼 수 없어 다시 시도하지 않습니다 · 모델을 바꾸면 다시 시도합니다",
        ), records.notes(1_000L))
        records.clear("rec-5")
        assertEquals(setOf("rec-6"), records.notes(1_000L).keys)
    }

    @Test fun theRecordScopeRemembersMoreRecordsThanTheDayScopeRemembersDays() {
        val many = SummaryRetryLedger(SummaryRetryLedger.Scope.RECORD) { 0L }
        for (index in 1..SummaryRetryLedger.MAX_RECORDS + 4)
            many.record("rec-$index", SummaryRetryLedger.Reason.TRANSIENT, recordFingerprint, 0L)
        assertNull(many.entry("rec-1"))
        assertNotNull(many.entry("rec-${SummaryRetryLedger.MAX_RECORDS + 4}"))
    }
}
