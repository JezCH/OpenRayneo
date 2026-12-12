// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test fun unmanagedLoopbackAndChatGptPlanKeepTheirExistingBehaviour() {
        val a = admission()
        for ((id, url) in listOf(
            AiModelSelection.LEGACY to "https://example.org/v1",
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

    @Test fun publishedMinuteBudgetLeavesRoomForTheAnswerThisRequestMayProduce() {
        val a = admission()
        val route = groq(a)
        // Groq publishes 8,000 tokens per minute; the answer is reserved from the same bucket, so
        // one request may carry 8,000 - 2,048 = 5,952 (summary) or 8,000 - 512 = 7,488 (hint).
        assertEquals(7_488, a.inputBudget(route, 512))
        assertEquals(5_952, a.inputBudget(route, 2_048))
        assertNull("an endpoint outside the free policy has no ceiling to fit",
            a.inputBudget(a.route(custom, "https://example.org/v1", "any-model"), 512))
        // A daily-only bucket cannot bound one request by tokens.
        val daily = admission(mapOf("api.groq.com" to FreeModelAdmission.Provider(
            "groq", FreeModelAdmission.Limit(requestsPerDay = 50), "test")))
        assertNull(daily.inputBudget(groq(daily), 512))
    }

    @Test fun aProviderRefusedSizeAlsoBoundsWhatTheNextTurnCarries() {
        val a = admission()
        val route = groq(a)
        assertTrue(a.admit(route, "a".repeat(2_500)) is FreeModelAdmission.Outcome.Managed)
        assertEquals("too-large", a.noteFailure(route, 413))
        // 413 halves the learned ceiling (8,000 -> 4,000), so a later request is fitted below it
        // instead of repeating the same refused size.
        assertEquals(4_000, a.inputBudget(route, 2_048))
        assertEquals(0L, requireNotNull(a.quota("groq", "openai/gpt-oss-120b")).coolingRemainingMillis)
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

    @Test fun blockedSupplyChainIsRefusedForNewAndLegacySelections() {
        val a = admission()
        for (url in listOf("https://api.deepseek.com/v1", "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "https://api.moonshot.cn/v1", "https://api.minimaxi.com/v1")) {
            for (id in listOf(custom, AiModelSelection.LEGACY)) {
                val route = a.route(id, url, "any")
                assertEquals(FreeModelAdmission.Kind.BLOCKED, route.kind)
                assertTrue(route.supplyChainBlocked)
                assertTrue(a.admit(route, "hi") is FreeModelAdmission.Outcome.Refused)
            }
        }
    }

    @Test fun legacyAndCustomProfilesShareKnownProviderAdmission() {
        val a = admission()
        val legacy = AiModelSelection.LEGACY
        val url = "https://openrouter.ai/api/v1"
        for (id in listOf(custom, legacy)) {
            assertEquals(FreeModelAdmission.Kind.BLOCKED, a.route(id, url, "openrouter/free").kind)
            assertEquals(FreeModelAdmission.Kind.BLOCKED, a.route(id, url, "anthropic/claude-opus").kind)
            assertTrue(a.admit(a.route(id, url, "meta/llama-3.3-70b:free"), "hi") is FreeModelAdmission.Outcome.Managed)
        }
        assertEquals(2, a.snapshot("openrouter").dayRequests)
    }

    @Test fun knownModelFamiliesAreBlockedEvenOnLocalOrUnmanagedEndpoints() {
        val a = admission()
        for (id in listOf(custom, AiModelSelection.LEGACY)) {
            for (url in listOf("http://localhost:8080/v1", "https://example.org/v1",
                "https://api.groq.com/openai/v1")) {
                for (model in listOf("qwen3-8b", "GLM4.5", "ernie5", "tngtech/deepseek-r1",
                    "qwen/qwen3-8b", "moonshotai/kimi-k2")) {
                    val route = a.route(id, url, model)
                    assertEquals("$id $model", FreeModelAdmission.Kind.BLOCKED, route.kind)
                    assertTrue(route.supplyChainBlocked)
                    assertTrue(a.admit(route, "hi") is FreeModelAdmission.Outcome.Refused)
                }
            }
        }
        assertEquals(FreeModelAdmission.Kind.UNMANAGED,
            a.route(custom, "http://localhost:8080/v1", "gemma4").kind)
        assertEquals(FreeModelAdmission.Kind.FREE,
            a.route(custom, "https://openrouter.ai/api/v1", "thinkingmachines/inkling-small:free").kind)
        assertEquals(0, a.snapshot("groq").dayRequests)
    }

    @Test fun absoluteDnsNamesCannotSkipKnownProviderOrBlockedHostChecks() {
        val a = admission()
        assertEquals(FreeModelAdmission.Kind.BLOCKED,
            a.route(AiModelSelection.LEGACY, "https://api.deepseek.com./v1", "any").kind)
        assertEquals(FreeModelAdmission.Kind.FREE,
            a.route(custom, "https://api.groq.com./openai/v1", "openai/gpt-oss-120b").kind)
        assertEquals("groq", a.routeForHost("api.groq.com.")?.provider)
    }

    @Test fun koreanTextIsEstimatedAboveItsRealTokenizerSize() {
        val a = admission()
        val korean = a.estimateTokens("가".repeat(200))
        val ascii = a.estimateTokens("a".repeat(200))
        assertTrue(korean >= 200)
        assertTrue(korean > ascii * 2)
        assertTrue(a.estimateTokens("") >= 16)
    }

    // §23 found that OpenRouter's `:free` suffix alone admits a Chinese model: the live free
    // list of 2026-12-02 carries `baidu/ernie-5.5-flash-preview:free` beside NVIDIA and Google.
    private fun openRouter(a: FreeModelAdmission, model: String) =
        a.route(custom, "https://openrouter.ai/api/v1", model)

    @Test fun aChineseModelIsRefusedOnOpenRouterEvenWhenItsIdSaysFree() {
        val a = admission()
        val blocked = listOf(
            "baidu/ernie-5.5-flash-preview:free",
            "qwen/qwen3.5-27b:free",
            "deepseek/deepseek-v4-flash:free",
            "z-ai/glm-5.3-flash:free",
            "moonshotai/kimi-k2.5:free",
            "minimax/minimax-m3:free",
            "inclusionai/ling-3.2-air:free",
            "stepfun/step-5:free",
            "tencent/hy4-flash:free",
            "xiaomi/mimo-v2.6-pro:free",
            "bytedance-seed/seed-2.0-mini:free",
            "particle-ai/particle-1:free",
            // Ids other catalogs and older OpenRouter entries used for the same companies.
            "01-ai/yi-34b:free",
            "thudm/glm-4-9b:free",
            "moonshot/kimi-k2:free",
            "yi/yi-large:free"
        )
        for (model in blocked) {
            val route = openRouter(a, model)
            assertEquals("$model 은 중국계 모델로 거절되어야 합니다", FreeModelAdmission.Kind.BLOCKED, route.kind)
            assertEquals("blocked", (a.admit(route, "hi") as FreeModelAdmission.Outcome.Refused).code)
        }
        // Nothing was spent: a refused model never reaches the free budget.
        assertEquals(0, a.snapshot("openrouter").dayRequests)
    }

    @Test fun theOpenRouterLatestAliasPrefixDoesNotHideTheVendor() {
        assertEquals(FreeModelAdmission.Kind.BLOCKED,
            openRouter(admission(), "~deepseek/deepseek-v4-flash-latest:free").kind)
        assertEquals(FreeModelAdmission.Kind.BLOCKED,
            openRouter(admission(), "~z-ai/glm-latest:free").kind)
        assertEquals(FreeModelAdmission.Kind.FREE,
            openRouter(admission(), "~nvidia/nemotron-3-ultra-550b-a55b:free").kind)
    }

    @Test fun caseAndSpacingDoNotGetPastTheModelGate() {
        assertEquals(FreeModelAdmission.Kind.BLOCKED, openRouter(admission(), " Qwen/Qwen3-32B:free ").kind)
        assertEquals(FreeModelAdmission.Kind.BLOCKED, openRouter(admission(), "DeepSeek/DeepSeek-V3.2:free").kind)
    }

    @Test fun theModelRuleAppliesToEveryFreeProviderNotOnlyTheOpenRouterHost() {
        val a = admission()
        // A free catalog is not a stable list: Groq accepts any model id today.
        val route = a.route(custom, "https://api.groq.com/openai/v1", "moonshotai/kimi-k2.5")
        assertEquals(FreeModelAdmission.Kind.BLOCKED, route.kind)
        assertEquals("blocked", (a.admit(route, "hi") as FreeModelAdmission.Outcome.Refused).code)
        // A bare model id without a vendor is checked the same way.
        assertEquals(FreeModelAdmission.Kind.BLOCKED,
            a.route(custom, "https://api.groq.com/openai/v1", "deepseek-chat").kind)
    }

    @Test fun aNonChineseVendorServingAChineseBaseModelIsRefused() {
        // The vendor is TNG Technology, the model is DeepSeek's; the base model decides.
        assertEquals(FreeModelAdmission.Kind.BLOCKED,
            openRouter(admission(), "tngtech/deepseek-r1t2-chimera:free").kind)
    }

    @Test fun aModelWhoseNameMerelyContainsAFamilyWordIsStillAllowed() {
        // "inkling" contains "ling"; whole-token matching must not turn that into a refusal.
        assertEquals(FreeModelAdmission.Kind.FREE,
            openRouter(admission(), "thinkingmachines/inkling-small:free").kind)
    }

    @Test fun everyNonChineseModelOnTheCurrentFreeListIsStillAdmitted() {
        val a = admission()
        // The nine non-Chinese entries of https://openrouter.ai/api/v1/models (2026-12-02).
        for (model in listOf(
            "google/gemma-4-26b-a4b-it:free", "google/gemma-4-31b-it:free",
            "liquid/lfm-3-1.7b:free", "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free",
            "nvidia/nemotron-3-ultra-550b-a55b:free", "nvidia/nemotron-3.5-lightning:free",
            "nvidia/nemotron-3.5-super-vl:free", "recursive/flint-v1.0:free", "scaledown/toolcall:free",
            "meta/llama-3.3-70b:free"
        )) {
            assertEquals("$model 은 계속 허용되어야 합니다", FreeModelAdmission.Kind.FREE, openRouter(a, model).kind)
        }
    }

    @Test fun theOpenRouterAutomaticFreeRouterIsRefused() {
        // `openrouter/free` picks a model per request, so the Chinese check cannot be applied to
        // it beforehand; the fixed-model rule keeps it out.
        assertEquals(FreeModelAdmission.Kind.BLOCKED, openRouter(admission(), "openrouter/free").kind)
    }

    // OpenRouter charges every :free model to one 50-request day, but "this model is gone" and
    // "this payload is too large for this model" are answers about one model, not about the pool.
    // Closing the pool for them would refuse models that still answer (2026-12-12 control
    // boundary: an approval-level stop must not outlive the fact that justified it).
    @Test fun aGoneModelDoesNotCloseItsSiblingsInASharedPool() {
        val a = admission()
        val gone = openRouter(a, "meta/llama-3.3-70b:free")
        val alive = openRouter(a, "nvidia/nemotron-3.5-lightning:free")
        assertEquals("retired", a.noteFailure(gone, 404))
        assertEquals("retired", (a.admit(gone, "hi") as FreeModelAdmission.Outcome.Refused).code)
        assertEquals("retired", a.quota("openrouter", "meta/llama-3.3-70b:free")?.ineligible)
        // The pool's other models still answer, and the day they spend stays one shared day.
        assertNull(a.quota("openrouter", "nvidia/nemotron-3.5-lightning:free")?.ineligible)
        assertTrue(a.admit(alive, "hi") is FreeModelAdmission.Outcome.Managed)
        assertEquals(1, a.snapshot("openrouter").dayRequests)
    }

    @Test fun aRejectedPayloadNarrowsOnlyTheModelThatSentIt() {
        val a = admission()
        val refused = openRouter(a, "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free")
        val sibling = openRouter(a, "meta/llama-3.3-70b:free")
        assertEquals("too-large", a.noteFailure(refused, 413))
        // OpenRouter publishes no per-minute token number, so this learned ceiling is the only
        // in-app size bound, and it belongs to the model the provider refused.
        assertEquals("too-large",
            (a.admit(refused, "a".repeat(9_000)) as FreeModelAdmission.Outcome.Refused).code)
        assertTrue(a.admit(sibling, "a".repeat(9_000)) is FreeModelAdmission.Outcome.Managed)
    }

    @Test fun anAccountLevelRefusalStillClosesEveryModelOfThePool() {
        val a = admission()
        val first = openRouter(a, "meta/llama-3.3-70b:free")
        val sibling = openRouter(a, "nvidia/nemotron-3.5-lightning:free")
        assertEquals("payment", a.noteFailure(first, 402))
        // A refused payment is about the account, so every model behind it is refused the same way.
        assertEquals("payment", (a.admit(first, "hi") as FreeModelAdmission.Outcome.Refused).code)
        assertEquals("payment", (a.admit(sibling, "hi") as FreeModelAdmission.Outcome.Refused).code)
    }

    @Test fun aModelNameTheLedgerCannotHoldIsStillRecordedSafely() {
        // A custom profile's model field is arbitrary text; the ledger takes no comma, '=' or line
        // break, and a key that threw there would fail every later admission closed.
        val stored = StringBuilder()
        val store = object : DurableTextStore {
            override fun read(): String? = stored.toString().ifEmpty { null }
            override fun write(payload: String) {
                stored.setLength(0)
                stored.append(payload)
            }
        }
        val a = FreeModelAdmission({ now }, store = store)
        val odd = a.route(custom, "https://openrouter.ai/api/v1", "vendor/model, beta:free")
        assertEquals("retired", a.noteFailure(odd, 404))
        assertTrue(stored.toString().contains("ineligible=openrouter/vendor/model_ beta:free,retired"))
        // The write landed, so the pool's other models keep working instead of failing closed.
        assertTrue(a.admit(a.route(custom, "https://openrouter.ai/api/v1", "vendor/other:free"), "hi")
            is FreeModelAdmission.Outcome.Managed)
    }

    @Test fun modelLevelStateIsBoundedSoTheLedgerStaysReadable() {
        // A shared pool can see arbitrarily many model ids; model keys are capped and the fact
        // falls back to the bucket instead of growing the ledger past what it can decode.
        val a = admission()
        for (index in 0 until 64) a.noteFailure(openRouter(a, "vendor/gone-$index:free"), 404)
        // 64 recorded models do not close the pool: a model the app never asked is still answered.
        assertTrue(a.admit(openRouter(a, "vendor/fresh:free"), "hi") is FreeModelAdmission.Outcome.Managed)
        assertEquals("retired", (a.admit(openRouter(a, "vendor/gone-0:free"), "hi")
            as FreeModelAdmission.Outcome.Refused).code)
        // The 65th model has no key of its own, so its "gone" answer lands on the bucket — the
        // older, conservative behaviour — rather than making the ledger undecodable.
        a.noteFailure(openRouter(a, "vendor/one-too-many:free"), 404)
        assertEquals("retired", (a.admit(openRouter(a, "vendor/fresh:free"), "hi")
            as FreeModelAdmission.Outcome.Refused).code)
    }

    @Test fun aModelLevelGoneStateSurvivesARestartWithoutClosingThePool() {
        val stored = StringBuilder()
        val store = object : DurableTextStore {
            override fun read(): String? = stored.toString().ifEmpty { null }
            override fun write(payload: String) {
                stored.setLength(0)
                stored.append(payload)
            }
        }
        val first = FreeModelAdmission({ now }, store = store)
        val gone = first.route(custom, "https://openrouter.ai/api/v1", "meta/llama-3.3-70b:free")
        assertEquals("retired", first.noteFailure(gone, 404))
        // A new process reads the same record: one model still gone, the pool still open.
        val restarted = FreeModelAdmission({ now + 1_000 }, store = store)
        assertEquals("retired", (restarted.admit(restarted.route(custom,
            "https://openrouter.ai/api/v1", "meta/llama-3.3-70b:free"), "hi")
            as FreeModelAdmission.Outcome.Refused).code)
        assertTrue(restarted.admit(restarted.route(custom,
            "https://openrouter.ai/api/v1", "nvidia/nemotron-3.5-lightning:free"), "hi")
            is FreeModelAdmission.Outcome.Managed)
    }

    @Test fun aPerModelProviderRecordsTheGoneModelOnItsOwnBucket() {
        val a = admission()
        val gone = groq(a)
        val alias = a.route(custom, "https://api.groq.com/openai/v1", "gpt-oss-20b")
        // 410 is the provider's own "gone"; the alias must resolve to the sheet's model row so a
        // later request under either spelling is refused from the same record.
        assertEquals("retired", a.noteFailure(gone, 410))
        assertEquals("retired", (a.admit(gone, "hi") as FreeModelAdmission.Outcome.Refused).code)
        assertTrue(a.admit(alias, "hi") is FreeModelAdmission.Outcome.Managed)
        // Reconnecting the provider clears it, as it clears every other learned failure.
        a.clearFailures("groq")
        assertTrue(a.admit(gone, "hi") is FreeModelAdmission.Outcome.Managed)
    }
}
