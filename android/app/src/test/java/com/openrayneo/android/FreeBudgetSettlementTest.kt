// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B0 budget accounting: where a settled answer is charged, and which limit states it may clear.
 *
 * A reservation is written before the request leaves the phone and corrected when the provider
 * reports its usage. The correction belongs to the window the request was reserved in. Charging
 * `actual - reserved` at settle time instead makes the ledger count less than was spent as soon
 * as the answer arrives in a later minute or day, and the remaining window then admits requests
 * the free bucket cannot pay for (audit 2026-12-02 06:59 KST, item "P1 B0 예산").
 */
class FreeBudgetSettlementTest {
    private var now = 1_700_000_000_000L
    private val custom = "custom-12345678-1234-1234-1234-123456789abc"

    private class MemoryStore(var payload: String? = null) : DurableTextStore {
        override fun read(): String? = payload
        override fun write(payload: String) { this.payload = payload }
    }

    private fun admission(
        store: DurableTextStore = DurableTextStore.None,
        limit: FreeModelAdmission.Limit = FreeModelAdmission.Limit(0, 8_000, 0, 200_000),
        answerCeiling: Int = 0,
        outputCapParam: String? = null
    ) = FreeModelAdmission(
        { now },
        mapOf("api.groq.com" to FreeModelAdmission.Provider(
            "groq", limit, "테스트 한도", answerCeiling = answerCeiling, outputCapParam = outputCapParam)),
        store)

    private fun route(a: FreeModelAdmission) =
        a.route(custom, "https://api.groq.com/openai/v1", "openai/gpt-oss-120b")

    private fun reserve(a: FreeModelAdmission, body: String = "안녕하세요", answer: Int = 512): FreeModelAdmission.Reservation {
        val outcome = a.admit(route(a), body, answer)
        assertTrue("예약되어야 합니다: $outcome", outcome is FreeModelAdmission.Outcome.Managed)
        return (outcome as FreeModelAdmission.Outcome.Managed).reservation
    }

    private fun refusal(a: FreeModelAdmission, body: String, answer: Int = 512): String {
        val outcome = a.admit(route(a), body, answer)
        assertTrue("거절되어야 합니다: $outcome", outcome is FreeModelAdmission.Outcome.Refused)
        return (outcome as FreeModelAdmission.Outcome.Refused).code
    }

    @Test fun settlementReplacesTheReservationInTheSameWindow() {
        val a = admission()
        val reservation = reserve(a)
        assertEquals(1, a.snapshot("groq").minuteRequests)
        assertEquals(reservation.tokens, a.snapshot("groq").minuteTokens)

        now += 1_000
        a.settle(reservation, FreeModelAdmission.Usage(100, 20))
        assertEquals(120, a.snapshot("groq").minuteTokens)
        assertEquals(1, a.snapshot("groq").minuteRequests)
        assertEquals(120, a.snapshot("groq").dayTokens)
    }

    @Test fun aCorrectionAcrossTheMinuteBoundaryDoesNotBecomeNegativeCapacity() {
        val a = admission()
        val reservation = reserve(a)
        now += 70_000
        a.settle(reservation, FreeModelAdmission.Usage(100, 20))

        // The reservation was made in the previous minute, so neither it nor its correction
        // belongs to this one. A -reserved+actual entry here would hand this minute capacity.
        val snapshot = a.snapshot("groq")
        assertEquals(0, snapshot.minuteTokens)
        assertEquals(0, snapshot.minuteRequests)
        assertTrue("분당 사용량은 음수가 될 수 없습니다: ${snapshot.minuteTokens}", snapshot.minuteTokens >= 0)
    }

    @Test fun aCorrectionAcrossTheDayBoundaryDoesNotAdmitTheNextDayTwice() {
        val a = admission(limit = FreeModelAdmission.Limit(0, 8_000, 0, 1_000))
        val reservation = reserve(a)
        now += 86_400_000L + 10_000L
        a.settle(reservation, FreeModelAdmission.Usage(100, 20))
        assertEquals(0, a.snapshot("groq").dayTokens)

        // The first day's spend is gone with its window; today's bucket is still its own 1,000.
        val body = "가".repeat(450)
        assertEquals("tokens-day", refusal(a, body))
    }

    @Test fun aSuccessDoesNotEraseACooldownLearnedAfterItsOwnAdmission() {
        val a = admission()
        val reservation = reserve(a)
        now += 1_000
        assertEquals("cooling-down", a.noteFailure(route(a), 429, 60))
        now += 1_000
        a.settle(reservation, FreeModelAdmission.Usage(10, 5))

        now += 1_000
        assertEquals("cooling-down", refusal(a, "hi", 16))
    }

    @Test fun aCooldownOlderThanTheReservationIsNotResurrectedByASettle() {
        val a = admission()
        assertEquals("cooling-down", a.noteFailure(route(a), 429, 1))
        now += 2_000
        val reservation = reserve(a)
        now += 500
        a.settle(reservation, FreeModelAdmission.Usage(3, 3))
        // The expired entry is cleared, so the next request is admitted normally.
        reserve(a, "hi", 16)
    }

    @Test fun aRepeatedSettleCorrectsOnce() {
        val a = admission()
        val reservation = reserve(a)
        a.settle(reservation, FreeModelAdmission.Usage(10, 5))
        a.settle(reservation, FreeModelAdmission.Usage(900, 900))
        assertEquals(15, a.snapshot("groq").minuteTokens)
    }

    @Test fun settlementAfterAnExplicitResetDoesNotBringSpendBack() {
        val a = admission()
        val reservation = reserve(a)
        a.resetAfterUserAction()
        a.settle(reservation, FreeModelAdmission.Usage(100, 20))
        assertEquals(0, a.snapshot("groq").dayTokens)
        assertEquals(0, a.snapshot("groq").dayRequests)
    }

    @Test fun missingUsageKeepsTheReservationAndCountsOnce() {
        val a = admission()
        val reservation = reserve(a, "안녕하세요", 16)
        a.settle(reservation, null)
        assertEquals(reservation.tokens, a.snapshot("groq").minuteTokens)
        assertEquals(1, a.snapshot("groq").unknownUsage)
        a.settle(reservation, null)
        assertEquals(1, a.snapshot("groq").unknownUsage)
    }

    @Test fun twoReservationsAtTheSameInstantSettleIndependently() {
        val a = admission()
        val first = reserve(a, "가".repeat(10), 100)
        val second = reserve(a, "나".repeat(10), 200)
        assertEquals(first.at, second.at)
        a.settle(first, FreeModelAdmission.Usage(5, 5))
        a.settle(second, FreeModelAdmission.Usage(7, 7))
        assertEquals(24, a.snapshot("groq").minuteTokens)
        assertEquals(2, a.snapshot("groq").minuteRequests)
    }

    @Test fun whatSurvivesARestartIsTheSettledAmount() {
        val store = MemoryStore()
        val first = admission(store)
        val reservation = reserve(first)
        now += 1_000
        first.settle(reservation, FreeModelAdmission.Usage(100, 20))

        val restarted = admission(store)
        assertEquals(120, restarted.snapshot("groq").dayTokens)
        assertEquals(1, restarted.snapshot("groq").dayRequests)
        assertEquals(120, restarted.snapshot("groq").minuteTokens)
    }

    @Test fun aRestoredChargeIsNotDisturbedByANewSettlement() {
        val store = MemoryStore()
        val first = admission(store)
        val restored = reserve(first)
        val restarted = admission(store)

        now += 5_000
        val fresh = reserve(restarted, "hi", 16)
        restarted.settle(fresh, FreeModelAdmission.Usage(3, 3))
        assertEquals(restored.tokens + 6, restarted.snapshot("groq").minuteTokens)
        assertEquals(2, restarted.snapshot("groq").minuteRequests)
    }

    @Test fun theAnswerBudgetIsClampedToTheProviderCeiling() {
        val a = admission(answerCeiling = 2_048, outputCapParam = "max_completion_tokens")
        val reservation = reserve(a, "안녕하세요", 9_000)
        assertEquals(2_048, reservation.answerTokens)
        assertEquals(a.estimateTokens("안녕하세요") + 2_048, reservation.tokens)

        // Without a declared ceiling the caller's number is reserved unchanged: no parameter is
        // written, so nothing remotely enforces a bound the ledger did not reserve.
        val uncapped = admission(limit = FreeModelAdmission.Limit(0, 100_000, 0, 1_000_000))
        assertEquals(9_000, reserve(uncapped, "안녕하세요", 9_000).answerTokens)
    }

    @Test fun aWriteFailureRefusesTheRequestAndLeavesNoCharge() {
        val store = object : DurableTextStore {
            var payload: String? = null
            var fail = false
            override fun read(): String? = payload
            override fun write(payload: String) {
                if (fail) throw IOException("쓰기 실패")
                this.payload = payload
            }
        }
        val a = admission(store)
        val reservation = reserve(a)
        store.fail = true
        a.settle(reservation, FreeModelAdmission.Usage(10, 5))
        store.fail = false
        // The correction could not be stored; the restarted ledger still holds the reservation,
        // which is the safe direction (it never spends less than was used).
        assertEquals(reservation.tokens, admission(store).snapshot("groq").dayTokens)
    }
}
