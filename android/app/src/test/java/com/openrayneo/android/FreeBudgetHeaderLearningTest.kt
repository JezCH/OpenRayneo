// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the provider's own reply headers teach the free budget (EDITH ledger §12-A, roadmap B0).
 *
 * The sheet's limits are what a provider published when the registry was written; the reply
 * headers are what the account's bucket is doing now. Two failures came from ignoring them:
 * a 429 whose wait was published as a decimal or only as `x-ratelimit-reset-*` lost its wait and
 * was read as a spent day, and a free limit that a provider quietly narrowed (Groq's 12–14 RPD
 * announcement) was only discovered one refused request at a time. These tests pin the wait the
 * headers name, the cooldown learned from `remaining=0`, the downward-only daily ceiling, and
 * that all of it belongs to one scope and is dropped by the user's own reset.
 */
class FreeBudgetHeaderLearningTest {
    private var now = Instant.parse("2026-12-05T12:00:00Z").toEpochMilli()
    private val custom = "custom-88888888-8888-8888-8888-888888888888"
    private val url = "https://api.examplefree.com/v1"

    private class MemoryStore(var payload: String? = null) : DurableTextStore {
        override fun read(): String? = payload
        override fun write(payload: String) { this.payload = payload }
    }

    // ---------------------------------------------------------------- fixtures

    private fun model(id: String, rpd: Int, rpm: Int = 100, tpm: Int = 200_000) = buildString {
        append("{\"id\": \"").append(id).append("\", \"aliases\": [], \"tier\": \"free\", \"status\": \"ACTIVE\", ")
        append("\"limits\": {\"rpm\": ").append(rpm).append(", \"tpm\": ").append(tpm)
            .append(", \"rpd\": ").append(rpd).append("}, ")
        append("\"sourceUrl\": \"https://examplefree.com/limits\", \"verifiedAt\": \"2026-12-05\"}")
    }

    private fun sheet(models: String) = CapabilityRegistry.parse(
        "{\"schema\": 3, \"updatedAt\": \"2026-12-05\", \"providers\": [" +
            "{\"id\": \"examplefree\", \"hosts\": [\"api.examplefree.com\"], \"supplyChain\": \"verified\", " +
            "\"freeModelRule\": \"any\", \"quotaScope\": \"model\", \"note\": \"테스트\", " +
            "\"limits\": {\"rpm\": 30, \"tpm\": 8000, \"rpd\": 1000, \"tpd\": 200000}, " +
            "\"models\": [$models]}], \"speech\": []}")

    private fun admission(store: DurableTextStore = DurableTextStore.None) =
        FreeModelAdmission({ now }, sheet(model("alpha-1", 1_000) + ", " + model("beta-1", 1_000))
            .admissionProviders(), store)

    private fun route(a: FreeModelAdmission, model: String) = a.route(custom, url, model)

    private fun admitted(a: FreeModelAdmission, model: String, body: String = "hi", answer: Int = 16) {
        val outcome = a.admit(route(a, model), body, answer)
        assertTrue("$model 은 예약되어야 합니다: $outcome", outcome is FreeModelAdmission.Outcome.Managed)
    }

    private fun refusal(a: FreeModelAdmission, model: String, body: String = "hi", answer: Int = 16): String {
        val outcome = a.admit(route(a, model), body, answer)
        assertTrue("$model 은 거절되어야 합니다: $outcome", outcome is FreeModelAdmission.Outcome.Refused)
        return (outcome as FreeModelAdmission.Outcome.Refused).code
    }

    private fun header(
        retryAfterSeconds: Long? = null,
        remainingRequests: Int? = null,
        remainingTokens: Int? = null,
        limitRequests: Int? = null,
        resetRequestsSeconds: Long? = null,
        resetTokensSeconds: Long? = null,
        limitTokens: Int? = null
    ) = ProviderFailureSignals.RateLimitHeaders(
        retryAfterSeconds, remainingRequests, remainingTokens, limitRequests,
        resetRequestsSeconds, resetTokensSeconds, limitTokens)

    // ---------------------------------------------------------------- the 429 wait

    @Test fun aDecimalRetryAfterCoolsForItsSecondsNotForADay() {
        val a = admission()
        assertEquals("cooling-down", a.noteFailure(route(a, "alpha-1"), 429, 3))
        val remaining = a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis
        assertTrue("소수점 Retry-After 는 그 초만 기다립니다: $remaining", remaining in 1..5_000)
        assertEquals("cooling-down", refusal(a, "alpha-1"))
        now += 3_001
        admitted(a, "alpha-1")
    }

    @Test fun aResetHeaderWithNoRetryAfterNamesTheWait() {
        val a = admission()
        assertEquals("cooling-down",
            a.noteFailure(route(a, "alpha-1"), 429, null, null, header(resetTokensSeconds = 90)))
        val remaining = a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis
        assertTrue("헤더가 말한 90초를 기다립니다: $remaining", remaining in 89_000..91_000)
        // The sibling model never saw that refusal.
        admitted(a, "beta-1")
    }

    @Test fun aReplyWithNoNumbersKeepsTheConservativeProbe() {
        val a = admission()
        assertEquals("cooling-down", a.noteFailure(route(a, "alpha-1"), 429))
        assertEquals(3_600_000L, a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis)
    }

    // ---------------------------------------------------------------- a spent bucket

    @Test fun anExhaustedRequestBucketCoolsUntilItsOwnReset() {
        val a = admission()
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(remainingRequests = 0, resetRequestsSeconds = 5))
        val remaining = a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis
        assertTrue("남은 요청 0 이면 그 리셋까지 기다립니다: $remaining", remaining in 1..5_000)
        assertEquals("cooling-down", refusal(a, "alpha-1"))
        // The other model of the same provider is untouched.
        assertEquals(0L, a.quota("examplefree", "beta-1")!!.coolingRemainingMillis)
        admitted(a, "beta-1")
        now += 5_001
        admitted(a, "alpha-1")
    }

    @Test fun aSpentCountWithoutAResetIsNotAGuess() {
        val a = admission()
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(remainingRequests = 0))
        assertEquals(0L, a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis)
        admitted(a, "alpha-1")
    }

    @Test fun anEndlessResetIsClampedToADay() {
        val a = admission()
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(remainingRequests = 0, resetRequestsSeconds = 10_000_000))
        val remaining = a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis
        assertTrue("망가진 헤더가 하루 넘게 닫지 않습니다: $remaining", remaining in 93_000_000..93_600_000)
    }

    @Test fun anExhaustedTokenBucketCoolsUntilItsOwnReset() {
        val a = admission()
        // A successful reply can carry remaining-tokens=0 while requests remain: the next
        // request would only earn a 429, so this scope waits out the token reset.
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(remainingTokens = 0, resetTokensSeconds = 7))
        val remaining = a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis
        assertTrue("남은 토큰 0 이면 토큰 리셋까지 기다립니다: $remaining", remaining in 1..7_000)
        assertEquals("cooling-down", refusal(a, "alpha-1"))
        // The sibling model's bucket was never reported spent.
        assertEquals(0L, a.quota("examplefree", "beta-1")!!.coolingRemainingMillis)
        admitted(a, "beta-1")
        now += 7_001
        admitted(a, "alpha-1")
    }

    @Test fun aSpentTokenCountWithoutAResetIsNotAGuess() {
        val a = admission()
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(remainingTokens = 0))
        assertEquals(0L, a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis)
        admitted(a, "alpha-1")
    }

    @Test fun anEndlessTokenResetIsClampedToADay() {
        val a = admission()
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(remainingTokens = 0, resetTokensSeconds = 10_000_000))
        val remaining = a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis
        assertTrue("망가진 토큰 리셋이 하루 넘게 닫지 않습니다: $remaining", remaining in 93_000_000..93_600_000)
    }

    // ---------------------------------------------------------------- a narrowed limit

    @Test fun aShrunkDailyLimitIsLearnedAndRefusedAtTheLearnedNumber() {
        val a = admission()
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(limitRequests = 3, resetRequestsSeconds = 3_600))
        assertEquals(3, a.quota("examplefree", "alpha-1")!!.limit.requestsPerDay)
        admitted(a, "alpha-1"); admitted(a, "alpha-1"); admitted(a, "alpha-1")
        assertEquals("requests-day", refusal(a, "alpha-1"))
        // Not one of the sheet's 1,000 was handed out beyond the learned 3.
        assertEquals(3, a.quota("examplefree", "alpha-1")!!.dayRequests)
    }

    @Test fun aMinuteWindowLimitIsNotReadAsADailyCeiling() {
        val a = admission()
        // Groq publishes 30 requests per minute too; that is not 30 requests per day.
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(limitRequests = 30, resetRequestsSeconds = 45))
        assertEquals(1_000, a.quota("examplefree", "alpha-1")!!.limit.requestsPerDay)
        repeat(5) { admitted(a, "alpha-1") }
    }

    @Test fun aDailyResetNeverBecomesAMinuteLimit() {
        val a = admission()
        // The same header with a day-scale reset is the daily bucket, not the minute one.
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(limitRequests = 3, resetRequestsSeconds = 3_600,
            limitTokens = 4_000, resetTokensSeconds = 3_600))
        assertEquals(3, a.quota("examplefree", "alpha-1")!!.limit.requestsPerDay)
        assertEquals(100, a.quota("examplefree", "alpha-1")!!.limit.requestsPerMinute)
        assertEquals(200_000, a.quota("examplefree", "alpha-1")!!.limit.tokensPerMinute)
    }

    @Test fun aShrunkMinuteRequestLimitIsLearnedAndRefusedAtTheLearnedNumber() {
        val a = admission()
        // Groq publishes its per-minute bucket with a seconds-scale reset; 10 RPM is a real
        // shrink from the sheet's 100 and must be honoured before the 11th request is sent.
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(limitRequests = 10, resetRequestsSeconds = 45))
        assertEquals(10, a.quota("examplefree", "alpha-1")!!.limit.requestsPerMinute)
        assertEquals("a minute limit is not a day limit", 1_000,
            a.quota("examplefree", "alpha-1")!!.limit.requestsPerDay)
        repeat(10) { admitted(a, "alpha-1") }
        assertEquals("requests-minute", refusal(a, "alpha-1"))
        // The wait is the minute window, not the day: this is what lets a caller pace itself.
        val wait = a.waitFor(route(a, "alpha-1"), 20, 16)
        assertTrue("분 창이 열릴 때까지 기다립니다: $wait", wait in 55_000..60_000)
        // The sibling model never learned that number.
        assertEquals(100, a.quota("examplefree", "beta-1")!!.limit.requestsPerMinute)
        admitted(a, "beta-1")
    }

    @Test fun aRestoredMinuteRequestLimitGovernsAgain() {
        val a = admission()
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(limitRequests = 10, resetRequestsSeconds = 45))
        assertEquals(10, a.quota("examplefree", "alpha-1")!!.limit.requestsPerMinute)
        // A reply that publishes the sheet's own RPM again drops the learned number.
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(limitRequests = 100, resetRequestsSeconds = 45))
        assertEquals(100, a.quota("examplefree", "alpha-1")!!.limit.requestsPerMinute)
        repeat(11) { admitted(a, "alpha-1") }
    }

    @Test fun aShrunkMinuteTokenLimitNarrowsAdmissionAndInputBudget() {
        val a = admission()
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(limitTokens = 4_000, resetTokensSeconds = 30))
        assertEquals(4_000, a.quota("examplefree", "alpha-1")!!.limit.tokensPerMinute)
        // 4,000 TPM minus this request's 16-token answer is what one request may carry.
        assertEquals(3_984, a.inputBudget(route(a, "alpha-1"), 16))
        val tooBig = "가".repeat(4_000)
        assertEquals("tokens-minute", refusal(a, "alpha-1", tooBig, 16))
        // A reply that publishes the sheet's own TPM again lifts the learned number.
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(limitTokens = 200_000, resetTokensSeconds = 30))
        assertEquals(200_000, a.quota("examplefree", "alpha-1")!!.limit.tokensPerMinute)
        admitted(a, "alpha-1", tooBig, 16)
        // The sibling model still carries the sheet's number.
        assertEquals(200_000, a.quota("examplefree", "beta-1")!!.limit.tokensPerMinute)
    }

    @Test fun theMinuteLearningsAreMemoryOnly() {
        val store = MemoryStore()
        val first = admission(store)
        first.noteRateLimitHeaders(route(first, "alpha-1"), header(limitRequests = 10, resetRequestsSeconds = 45,
            limitTokens = 4_000, resetTokensSeconds = 30))
        assertEquals(10, first.quota("examplefree", "alpha-1")!!.limit.requestsPerMinute)
        // A minute window cannot survive a restart, so it is not written to the day ledger and
        // the stored payload is unchanged by it.
        val before = checkNotNull(store.payload)
        assertTrue(before.lines().none { it.startsWith("daily=") || it.startsWith("minute=") })
        val second = admission(store)
        assertEquals(100, second.quota("examplefree", "alpha-1")!!.limit.requestsPerMinute)
        assertEquals(200_000, second.quota("examplefree", "alpha-1")!!.limit.tokensPerMinute)
    }

    @Test fun theUsersResetForgetsTheMinuteLearningsToo() {
        val a = admission()
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(limitRequests = 10, resetRequestsSeconds = 45,
            limitTokens = 4_000, resetTokensSeconds = 30))
        a.clearFailures("examplefree")
        assertEquals(100, a.quota("examplefree", "alpha-1")!!.limit.requestsPerMinute)
        assertEquals(200_000, a.quota("examplefree", "alpha-1")!!.limit.tokensPerMinute)
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(limitRequests = 10, resetRequestsSeconds = 45,
            limitTokens = 4_000, resetTokensSeconds = 30))
        a.resetAfterUserAction()
        assertEquals(100, a.quota("examplefree", "alpha-1")!!.limit.requestsPerMinute)
        assertEquals(200_000, a.quota("examplefree", "alpha-1")!!.limit.tokensPerMinute)
    }

    @Test fun aLimitAboveTheSheetNeverRaisesIt() {
        val a = admission()
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(limitRequests = 5_000, resetRequestsSeconds = 3_600))
        assertEquals(1_000, a.quota("examplefree", "alpha-1")!!.limit.requestsPerDay)
    }

    @Test fun aLearnedLimitNarrowsOnlyItsOwnScope() {
        val a = admission()
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(limitRequests = 2, resetRequestsSeconds = 3_600))
        assertEquals(2, a.quota("examplefree", "alpha-1")!!.limit.requestsPerDay)
        assertEquals(1_000, a.quota("examplefree", "beta-1")!!.limit.requestsPerDay)
    }

    @Test fun aProviderThatPutsTheLimitBackLiftsTheLearnedNumber() {
        val a = admission()
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(limitRequests = 3, resetRequestsSeconds = 3_600))
        assertEquals(3, a.quota("examplefree", "alpha-1")!!.limit.requestsPerDay)
        // The account's bucket was raised again and the reply publishes the sheet's own number:
        // the earlier 3 must not stay for the life of the ledger.
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(limitRequests = 1_000, resetRequestsSeconds = 3_600))
        assertEquals(1_000, a.quota("examplefree", "alpha-1")!!.limit.requestsPerDay)
        repeat(5) { admitted(a, "alpha-1") }
        // Its sibling still carries nothing learned.
        assertEquals(1_000, a.quota("examplefree", "beta-1")!!.limit.requestsPerDay)
    }

    @Test fun theLearnedDailyLimitAndItsRecoverySurviveARestart() {
        val store = MemoryStore()
        val first = admission(store)
        first.noteRateLimitHeaders(route(first, "alpha-1"), header(limitRequests = 2, resetRequestsSeconds = 3_600))
        assertEquals(2, admission(store).quota("examplefree", "alpha-1")!!.limit.requestsPerDay)

        val second = admission(store)
        second.noteRateLimitHeaders(route(second, "alpha-1"), header(limitRequests = 1_000, resetRequestsSeconds = 3_600))
        assertEquals(1_000, second.quota("examplefree", "alpha-1")!!.limit.requestsPerDay)
        // The recovery is stored too, so the next start does not resurrect the old number.
        assertEquals(1_000, admission(store).quota("examplefree", "alpha-1")!!.limit.requestsPerDay)
    }

    // ---------------------------------------------------------------- forgetting and staying

    @Test fun theUsersResetForgetsTheLearnedLimitToo() {
        val a = admission()
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(remainingRequests = 0, resetRequestsSeconds = 600,
            limitRequests = 2))
        a.clearFailures("examplefree")
        assertEquals(0L, a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis)
        assertEquals(1_000, a.quota("examplefree", "alpha-1")!!.limit.requestsPerDay)
        admitted(a, "alpha-1")
    }

    @Test fun aFullResetForgetsItAsWell() {
        val a = admission()
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(limitRequests = 2, resetRequestsSeconds = 3_600))
        a.resetAfterUserAction()
        assertEquals(1_000, a.quota("examplefree", "alpha-1")!!.limit.requestsPerDay)
        admitted(a, "alpha-1")
    }

    @Test fun theStoredPayloadKeepsItsFormatSoAnOlderFileStillLoads() {
        val store = MemoryStore()
        val a = admission(store)
        a.noteRateLimitHeaders(route(a, "alpha-1"), header(remainingRequests = 0, resetRequestsSeconds = 600,
            limitRequests = 2))
        val saved = checkNotNull(store.payload)
        // The strict decoder is the format contract: whatever a build adds must read back through
        // it, and a file written before the field existed must still load as it did.
        val state = FreeBudgetLedgerCodec.decode(saved)
        assertTrue(state.coolingUntil.containsKey("examplefree/alpha-1"))
        assertEquals(mapOf("examplefree/alpha-1" to 2), state.dailyLimit)
        // A file written before this change (no learned field at all) still loads and behaves.
        val older = FreeBudgetLedgerCodec.encode(FreeBudgetLedgerCodec.State(
            now, mapOf("examplefree/alpha-1" to listOf(FreeBudgetLedgerCodec.Record(now - 1_000, 500, 1))),
            emptyMap(), emptyMap(), emptyMap(), emptyMap()))
        val restored = admission(MemoryStore(older))
        assertEquals(1_000, restored.quota("examplefree", "alpha-1")!!.limit.requestsPerDay)
        assertEquals(1, restored.quota("examplefree", "alpha-1")!!.dayRequests)
    }

    // ---------------------------------------------------------------- nothing to learn

    @Test fun anEndpointOutsideTheFreePolicyTeachesNothing() {
        val a = admission()
        a.noteRateLimitHeaders(null, header(remainingRequests = 0, resetRequestsSeconds = 600))
        val unmanaged = a.route(custom, "http://127.0.0.1:9/v1", "local-model")
        a.noteRateLimitHeaders(unmanaged, header(remainingRequests = 0, resetRequestsSeconds = 600,
            limitRequests = 2))
        assertEquals(0L, a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis)
        assertEquals(1_000, a.quota("examplefree", "alpha-1")!!.limit.requestsPerDay)
        assertNull(a.noteFailure(unmanaged, 429, 3, null, header(resetRequestsSeconds = 2)))
        admitted(a, "alpha-1")
    }
}
