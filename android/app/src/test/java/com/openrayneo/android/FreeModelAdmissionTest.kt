// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Free-model admission policy (roadmap B0 / ledger §19.7 G1, §18.8 acceptance rows). */
class FreeModelAdmissionTest {
    private var now = 1_700_000_000_000L
    private val custom = "custom-12345678-1234-1234-1234-123456789abc"
    private fun admission(providers: Map<String, FreeModelAdmission.Provider> = FreeModelAdmission.DEFAULT_PROVIDERS) =
        FreeModelAdmission({ now }, providers)
    private fun groq(a: FreeModelAdmission) = a.route(custom, "https://api.groq.com/openai/v1", "openai/gpt-oss-120b")

    @Test fun legacyLoopbackAndChatGptPlanKeepTheirExistingBehaviour() {
        val a = admission()
        for ((id, url) in listOf(
            AiModelSelection.LEGACY to "https://api.groq.com/openai/v1",
            custom to "http://127.0.0.1:8080/v1",
            custom to "https://api.openai.com/v1",
            AiModelSelection.CHATGPT_PLAN to AiModelSelection.GPT_URL
        )) {
            val route = a.route(id, url, "any-model")
            assertEquals(FreeModelAdmission.Kind.UNMANAGED, route.kind)
            assertSame(FreeModelAdmission.Outcome.Unmanaged, a.admit(route, "무엇이든".repeat(100)))
        }
        assertEquals(0, a.snapshot("groq").dayRequests)
    }

    @Test fun freeProviderReservesBeforeSendingAndReportsTheBudget() {
        val a = admission()
        val route = groq(a)
        assertEquals(FreeModelAdmission.Kind.FREE, route.kind)
        assertEquals("groq", route.provider)
        val outcome = a.admit(route, "a".repeat(300), 512)
        assertTrue(outcome is FreeModelAdmission.Outcome.Managed)
        val reservation = (outcome as FreeModelAdmission.Outcome.Managed).reservation
        assertTrue(reservation.tokens > 512)
        val snapshot = a.snapshot("groq")
        assertEquals(1, snapshot.minuteRequests)
        assertEquals(reservation.tokens, snapshot.minuteTokens)
    }

    @Test fun requestAboveThePublishedMinuteBudgetIsRefusedWithoutSpendingAnything() {
        val a = admission()
        val refusal = a.admit(groq(a), "a".repeat(20_000), 512)
        assertTrue(refusal is FreeModelAdmission.Outcome.Refused)
        assertEquals("tokens-minute", (refusal as FreeModelAdmission.Outcome.Refused).code)
        assertTrue(refusal.message.contains("분당 토큰 한도"))
        assertEquals(0, a.snapshot("groq").minuteRequests)
    }

    @Test fun minuteRequestLimitStopsTheThirtyFirstCallAndRecovers() {
        val a = admission(mapOf("api.groq.com" to FreeModelAdmission.Provider(
            "groq", FreeModelAdmission.Limit(requestsPerMinute = 30), "test")))
        val route = groq(a)
        repeat(30) { assertTrue(a.admit(route, "hi") is FreeModelAdmission.Outcome.Managed) }
        val refused = a.admit(route, "hi")
        assertEquals("requests-minute", (refused as FreeModelAdmission.Outcome.Refused).code)
        now += 60_000
        assertTrue(a.admit(route, "hi") is FreeModelAdmission.Outcome.Managed)
    }

    @Test fun dailyRequestLimitRecoversOnlyAfterTwentyFourHours() {
        val a = admission(mapOf("api.groq.com" to FreeModelAdmission.Provider(
            "groq", FreeModelAdmission.Limit(requestsPerDay = 2), "test")))
        val route = groq(a)
        repeat(2) { assertTrue(a.admit(route, "hi") is FreeModelAdmission.Outcome.Managed) }
        assertEquals("requests-day", (a.admit(route, "hi") as FreeModelAdmission.Outcome.Refused).code)
        now += 86_400_000
        assertTrue(a.admit(route, "hi") is FreeModelAdmission.Outcome.Managed)
    }

    @Test fun rejectedPayloadLearnsASmallerCeiling() {
        val a = admission()
        val route = groq(a)
        val fitting = "a".repeat(2_500)
        assertTrue(a.admit(route, fitting) is FreeModelAdmission.Outcome.Managed)
        assertEquals("too-large", a.noteFailure(route, 413))
        assertTrue(a.admit(route, fitting) is FreeModelAdmission.Outcome.Managed)
        assertEquals("too-large", (a.admit(route, "a".repeat(9_000)) as FreeModelAdmission.Outcome.Refused).code)
    }

    @Test fun rateLimitAnswerCoolsDownForTheGivenSeconds() {
        val a = admission()
        val route = groq(a)
        assertEquals("cooling-down", a.noteFailure(route, 429, 30))
        assertEquals("cooling-down", (a.admit(route, "hi") as FreeModelAdmission.Outcome.Refused).code)
        now += 30_000
        assertTrue(a.admit(route, "hi") is FreeModelAdmission.Outcome.Managed)
    }

    @Test fun successfulSettlementClearsTheCooldown() {
        val a = admission()
        val route = groq(a)
        a.noteFailure(route, 429, 30)
        now += 31_000
        val managed = a.admit(route, "hi") as FreeModelAdmission.Outcome.Managed
        a.settle(managed.reservation, FreeModelAdmission.Usage(100, 20))
        assertTrue(a.admit(route, "hi") is FreeModelAdmission.Outcome.Managed)
    }

    @Test fun paymentOrAuthDemandStopsTheRouteUntilTheUserActs() {
        val a = admission()
        val paid = a.route(custom, "https://api.groq.com/openai/v1", "openai/gpt-oss-120b")
        assertEquals("payment", a.noteFailure(paid, 402))
        now += 86_400_000 * 2
        assertEquals("payment", (a.admit(paid, "hi") as FreeModelAdmission.Outcome.Refused).code)
        val auth = admission()
        val other = groq(auth)
        assertEquals("auth", auth.noteFailure(other, 401))
        assertEquals("auth", (auth.admit(other, "hi") as FreeModelAdmission.Outcome.Refused).code)
        // Reconnecting in the app clears the learned refusal without restoring spent budget.
        auth.clearFailures("groq")
        assertTrue(auth.admit(other, "hi") is FreeModelAdmission.Outcome.Managed)
    }

    @Test fun reportedUsageReplacesTheReservation() {
        val a = admission()
        val managed = a.admit(groq(a), "a".repeat(1_000), 512) as FreeModelAdmission.Outcome.Managed
        assertTrue(managed.reservation.tokens > 500)
        a.settle(managed.reservation, FreeModelAdmission.Usage(100, 20))
        val snapshot = a.snapshot("groq")
        assertEquals(120, snapshot.minuteTokens)
        assertEquals(1, snapshot.minuteRequests)
        assertEquals(0, snapshot.unknownUsage)
    }

    @Test fun missingUsageKeepsTheReservationInsteadOfRefundingIt() {
        val a = admission()
        val managed = a.admit(groq(a), "a".repeat(1_000), 512) as FreeModelAdmission.Outcome.Managed
        a.settle(managed.reservation, null)
        // The same reservation is settled once (G1-A2 duplicate-settle rule); a second report
        // would otherwise count the same unknown usage twice.
        a.settle(managed.reservation, FreeModelAdmission.Usage(0, 0))
        val snapshot = a.snapshot("groq")
        assertEquals(managed.reservation.tokens, snapshot.minuteTokens)
        assertEquals(1, snapshot.unknownUsage)
    }

    @Test fun paidModelOnAFreeProviderIsRefusedAndFreeModelPasses() {
        val a = admission()
        val paid = a.route(custom, "https://openrouter.ai/api/v1", "anthropic/claude-opus")
        assertEquals(FreeModelAdmission.Kind.BLOCKED, paid.kind)
        assertEquals("blocked", (a.admit(paid, "hi") as FreeModelAdmission.Outcome.Refused).code)
        assertEquals(FreeModelAdmission.Kind.FREE,
            a.route(custom, "https://openrouter.ai/api/v1", "meta/llama-3.3-70b:free").kind)
    }

    @Test fun blockedSupplyChainIsRefusedForNewSelectionsButNotForLegacy() {
        val a = admission()
        for (url in listOf("https://api.deepseek.com/v1", "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "https://api.moonshot.cn/v1", "https://api.minimaxi.com/v1")) {
            assertEquals(FreeModelAdmission.Kind.BLOCKED, a.route(custom, url, "any").kind)
        }
        assertEquals(FreeModelAdmission.Kind.UNMANAGED, a.route(AiModelSelection.LEGACY, "https://api.deepseek.com/v1", "any").kind)
    }

    @Test fun koreanTextIsEstimatedAboveItsRealTokenizerSize() {
        val a = admission()
        val korean = a.estimateTokens("가".repeat(200))
        val ascii = a.estimateTokens("a".repeat(200))
        assertTrue(korean >= 200)
        assertTrue(korean > ascii * 2)
        assertTrue(a.estimateTokens("") >= 16)
    }
}
