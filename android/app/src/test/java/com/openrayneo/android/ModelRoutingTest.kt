// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The router is policy only: it classifies a request, reads the versioned order from the
 * registry, and records why a provider was chosen or left out. These tests pin the three rules
 * the user fixed — the selected profile is never overridden, only a free non-Chinese candidate
 * already configured can take over a quota refusal, and a paid or cascade move does not exist.
 */
class ModelRoutingTest {
    private val now = 1_000_000_000_000L

    private val groqA = AiModelSelection.Profile(
        "custom-11111111-1111-1111-1111-111111111111", "Groq 120B",
        "https://api.groq.com/openai/v1", "openai/gpt-oss-120b", "key")
    private val groqB = AiModelSelection.Profile(
        "custom-22222222-2222-2222-2222-222222222222", "Groq 20B",
        "https://api.groq.com/openai/v1", "openai/gpt-oss-20b", "key")
    private val example = AiModelSelection.Profile(
        "custom-33333333-3333-3333-3333-333333333333", "Example Free",
        "https://api.examplefree.com/v1", "alpha-1", "key")

    // ---------------------------------------------------------------- classification

    @Test fun taskClassIsDecidedFromTheRequestShapeAlone() {
        assertEquals(TaskClass.TOOL_TASK, TaskClassifier.classify(TurnLane.TASK, tools = true, memoryWrite = false, 400, 512))
        assertEquals(TaskClass.SUMMARY_MEMORY, TaskClassifier.classify(TurnLane.TASK, tools = false, memoryWrite = true, 400, 2_048))
        assertEquals(TaskClass.REALTIME_HINT, TaskClassifier.classify(TurnLane.REALTIME, tools = false, memoryWrite = false, 500, 512))
        assertEquals(TaskClass.CONVERSATION, TaskClassifier.classify(TurnLane.TASK, tools = false, memoryWrite = false, 800, 512))
        assertEquals(TaskClass.LONG_TEXT, TaskClassifier.classify(TurnLane.TASK, tools = false, memoryWrite = false, 5_000, 512))
        assertEquals(TaskClass.LONG_TEXT, TaskClassifier.classify(TurnLane.TASK, tools = false, memoryWrite = false, 800, 2_048))
        // A long real-time answer is not a hint any more.
        assertEquals(TaskClass.LONG_TEXT, TaskClassifier.classify(TurnLane.REALTIME, tools = false, memoryWrite = false, 800, 2_048))
    }

    // ---------------------------------------------------------------- the sheet

    @Test fun bundledPlanIsVersionedDataWithCascadeOff() {
        val plan = CapabilityRegistry.bundled.routing
        assertEquals(1, plan.version)
        assertFalse("cascade is a separate flag and ships off", plan.cascade)
        assertTrue(plan.quotaFailover)
        assertTrue(plan.candidates(TaskClass.CONVERSATION).isNotEmpty())
        assertTrue(plan.candidates(TaskClass.TOOL_TASK).isNotEmpty())
    }

    @Test fun everyBundledCandidateIsAVerifiedFreeModelTheSheetDeclares() {
        val registry = CapabilityRegistry.bundled
        for (taskClass in TaskClass.values()) {
            for (entry in registry.routing.candidates(taskClass)) {
                val provider = requireNotNull(registry.provider(entry.providerId)) { entry.providerId }
                assertEquals(CapabilityRegistry.SupplyChain.VERIFIED, provider.supplyChain)
                val model = requireNotNull(registry.model(entry.providerId, entry.modelId))
                assertTrue("${entry.providerId}:${entry.modelId} must be routable", model.routable)
                assertTrue("${entry.providerId}:${entry.modelId} must be a declared model", entry.routable)
                if (taskClass == TaskClass.TOOL_TASK) assertTrue(entry.tools)
            }
        }
    }

    @Test fun aPlanCannotNameAModelTheSheetNeverDeclared() {
        val broken = CapabilityRegistry.BUNDLED_JSON.replace(
            "\"TOOL_TASK\": [\"groq:openai/gpt-oss-120b\"]", "\"TOOL_TASK\": [\"groq:does-not-exist\"]")
        val error = runCatching { CapabilityRegistry.parse(broken) }.exceptionOrNull()
        assertNotNull(error)
        assertTrue(error!!.message!!.contains("라우팅 계획에 없는 모델"))
    }

    @Test fun anUnknownTaskClassInThePlanIsRefused() {
        val broken = CapabilityRegistry.BUNDLED_JSON.replace("\"LONG_TEXT\": [", "\"NARRATION\": [")
        val error = runCatching { CapabilityRegistry.parse(broken) }.exceptionOrNull()
        assertNotNull(error)
        assertTrue(error!!.message!!.contains("알 수 없는 작업 유형"))
    }

    @Test fun aSheetWithoutAPlanMeansNoFailover() {
        val sheet = """
            {"schema": 2, "updatedAt": "2026-12-02", "providers": [
              {"id": "groq", "hosts": ["api.groq.com"], "supplyChain": "verified", "freeModelRule": "any",
               "note": "테스트", "limits": {"rpm": 30}, "models": []}], "speech": []}
        """.trimIndent()
        val registry = CapabilityRegistry.parse(sheet)
        assertEquals(ProviderPlan.EMPTY, registry.routing)
        val decision = ModelRouter.decide(groqA, TaskClass.CONVERSATION, TurnLane.TASK,
            profiles = listOf(groqB), port = port(registry))
        assertEquals(1, decision.candidates.size)
        assertFalse(decision.canFailOver)
        assertNull(ModelRouter.next(decision, refusal(ModelCallRefusal.of("cooling-down"), "cooling-down")))
    }

    // ---------------------------------------------------------------- decisions

    @Test fun theSelectedProfileIsAlwaysTheFirstCandidate() {
        val sheet = sheet(plans = """
            "REALTIME_HINT": ["groq:openai/gpt-oss-20b"],
            "CONVERSATION": ["groq:openai/gpt-oss-20b", "examplefree:alpha-1"],
            "TOOL_TASK": ["groq:openai/gpt-oss-120b"],
            "SUMMARY_MEMORY": ["groq:openai/gpt-oss-120b"],
            "LONG_TEXT": ["groq:openai/gpt-oss-120b"]
        """)
        ModelRouter.clearRecent()
        val decision = ModelRouter.decide(groqA, TaskClass.CONVERSATION, TurnLane.TASK,
            profiles = listOf(groqA, groqB, example), port = port(sheet))
        assertEquals(groqA.id, decision.candidates.first().profile.id)
        assertEquals(ModelRouter.Reason.PRIMARY, decision.reason)
        assertEquals(0, decision.ordinal)
        assertEquals("groq", decision.candidates.first().providerId)
        // The plan's smaller Groq model and the second free provider are the fallback list.
        assertEquals(listOf(groqA.id, groqB.id, example.id), decision.candidates.map { it.profile.id })
        assertTrue(decision.summary.contains("CONVERSATION"))
        assertEquals(1, ModelRouter.recentDecisions().size)
    }

    @Test fun aQuotaRefusalMovesTheSameTurnToTheNextFreeCandidate() {
        val sheet = sheet(plans = """
            "CONVERSATION": ["groq:openai/gpt-oss-20b", "examplefree:alpha-1"]
        """)
        val admission = admission(sheet)
        ModelRouter.clearRecent()
        val decision = ModelRouter.decide(groqA, TaskClass.CONVERSATION, TurnLane.TASK,
            profiles = listOf(groqA, groqB, example), estimateTokens = 600, now = now, port = port(sheet, admission))
        // The 429 arrives from the selected provider.
        admission.noteFailure(admission.routeOf(groqA), 429, 30)
        val moved = ModelRouter.next(decision, refusal(ModelCallRefusal.of("cooling-down"), "cooling-down"),
            now = now + 1_000, port = port(sheet, admission))
        assertNotNull(moved)
        assertEquals(ModelRouter.Reason.QUOTA_FAILOVER, moved!!.reason)
        // The same provider's other model spends its own bucket, so it can take the turn.
        assertEquals(groqB.id, moved.chosen.profile.id)
        assertEquals(2, ModelRouter.recentDecisions().size)
    }

    @Test fun aDayLevelRefusalMovesTheTurnToTheSiblingModelFirst() {
        val sheet = sheet(plans = """
            "CONVERSATION": ["groq:openai/gpt-oss-20b", "examplefree:alpha-1"]
        """)
        val admission = admission(sheet)
        val decision = ModelRouter.decide(groqA, TaskClass.CONVERSATION, TurnLane.TASK,
            profiles = listOf(groqA, groqB, example), estimateTokens = 600, now = now, port = port(sheet, admission))
        // The selected model's own day is spent (Google/Groq say so in the body).
        assertEquals("cooling-down", admission.noteFailure(admission.routeOf(groqA), 429, null,
            "You exceeded your quota: requests per day (RPD)"))
        val moved = ModelRouter.next(decision, refusal(ModelCallRefusal.of("cooling-down"), "cooling-down"),
            now = now + 1_000, port = port(sheet, admission))
        assertNotNull(moved)
        // The same provider's sibling spends its own day, so it takes the turn first.
        assertEquals(groqB.id, moved!!.chosen.profile.id)
        assertEquals(ModelRouter.Reason.QUOTA_FAILOVER, moved.reason)
    }

    @Test fun aSharedPoolStillCoolsEveryModelOfThatPool() {
        val admission = FreeModelAdmission(clock = { now }, providers = CapabilityRegistry.bundled.admissionProviders())
        val shared = AiModelSelection.Profile("custom-77777777-7777-7777-7777-777777777777", "OR",
            "https://openrouter.ai/api/v1", "meta/llama-3.3-70b:free", "key")
        admission.noteFailure(admission.routeOf(shared), 429, 30)
        // Both models are the same 50 RPD bucket, so a 429 on one cools the pool.
        assertTrue(admission.quota("openrouter", "meta/llama-3.3-70b:free")!!.coolingRemainingMillis > 0)
        assertTrue(admission.quota("openrouter", "nvidia/nemotron-3.5-lightning:free")!!.coolingRemainingMillis > 0)
        // A provider with per-model buckets is unaffected by its sibling's 429.
        admission.noteFailure(admission.route("custom", "https://api.groq.com/openai/v1",
            "openai/gpt-oss-120b"), 429, 30)
        assertEquals(0, admission.quota("groq", "openai/gpt-oss-20b")!!.coolingRemainingMillis)
        assertTrue(admission.quota("groq", "openai/gpt-oss-120b")!!.coolingRemainingMillis > 0)
    }

    @Test fun aGoneModelMovesTheTurnToTheNextFreeCandidate() {
        val sheet = sheet(plans = """
            "CONVERSATION": ["groq:openai/gpt-oss-20b", "examplefree:alpha-1"]
        """)
        val decision = ModelRouter.decide(groqA, TaskClass.CONVERSATION, TurnLane.TASK,
            profiles = listOf(groqA, groqB, example), now = now, port = port(sheet))
        // The provider answered that it no longer serves the selected model: nothing was generated,
        // so the same turn may go to the next free model the user already configured.
        val moved = ModelRouter.next(decision, refusal(TransportFailure.DEPRECATED, "retired"),
            now = now + 1_000, port = port(sheet))
        assertNotNull(moved)
        assertEquals(ModelRouter.Reason.MODEL_GONE, moved!!.reason)
        assertEquals(groqB.id, moved.chosen.profile.id)
    }

    @Test fun aGoneModelWithNoFreeSiblingEndsTheTurnWithItsOwnMessage() {
        val sheet = sheet(plans = """
            "CONVERSATION": ["groq:openai/gpt-oss-20b"]
        """)
        // Only the selected model is configured, so there is nothing to move to: no candidate is
        // invented and the provider's own message stands.
        val decision = ModelRouter.decide(groqB, TaskClass.CONVERSATION, TurnLane.TASK,
            profiles = listOf(groqB), now = now, port = port(sheet))
        assertNull(ModelRouter.next(decision, refusal(TransportFailure.DEPRECATED, "retired")))
    }

    @Test fun aBucketTheAppAlreadyClosedDoesNotTakeTheMove() {
        val sheet = sheet(plans = """
            "CONVERSATION": ["groq:openai/gpt-oss-20b", "examplefree:alpha-1"]
        """)
        val admission = admission(sheet)
        // This sibling answered 404 earlier, so the app already knows it is gone.
        assertEquals("retired", admission.noteFailure(admission.routeOf(groqB), 404))
        val decision = ModelRouter.decide(groqA, TaskClass.CONVERSATION, TurnLane.TASK,
            profiles = listOf(groqA, groqB, example), estimateTokens = 100, now = now,
            port = port(sheet, admission))
        assertTrue(decision.excluded.any {
            it.providerId == "groq" && it.modelId == "openai/gpt-oss-20b" &&
                it.reason == ModelRouter.Exclusion.INELIGIBLE
        })
        assertTrue(decision.candidates.none { it.profile.id == groqB.id })
        // The selected model's own quota refusal still reaches the healthy second provider.
        admission.noteFailure(admission.routeOf(groqA), 429, 30)
        val moved = ModelRouter.next(decision,
            refusal(ModelCallRefusal.of("cooling-down"), "cooling-down"), now = now + 1_000,
            port = port(sheet, admission))
        assertNotNull(moved)
        assertEquals(example.id, moved!!.chosen.profile.id)
    }

    @Test fun aPaymentOrSizeRefusalNeverMovesTheTurn() {
        val sheet = sheet(plans = """
            "CONVERSATION": ["examplefree:alpha-1"]
        """)
        val admission = admission(sheet)
        val decision = ModelRouter.decide(groqA, TaskClass.CONVERSATION, TurnLane.TASK,
            profiles = listOf(groqA, example), now = now, port = port(sheet, admission))
        assertNull(ModelRouter.next(decision, refusal(TransportFailure.PAYMENT_REQUIRED, "payment")))
        assertNull(ModelRouter.next(decision, refusal(TransportFailure.PAYLOAD_TOO_LARGE, "too-large")))
        assertNull(ModelRouter.next(decision, refusal(TransportFailure.UNAUTHORIZED, "auth")))
    }

    @Test fun aCooledOrExhaustedCandidateIsLeftOutBeforeTheCall() {
        val sheet = sheet(plans = """
            "CONVERSATION": ["groq:openai/gpt-oss-20b", "examplefree:alpha-1"]
        """)
        val admission = admission(sheet)
        // Day request budget spent on the second provider.
        val route = admission.route(example.id, example.url, example.model)
        repeat(10) { admission.admit(route, "{\"messages\":\"짧음\"}", 1) }
        val decision = ModelRouter.decide(groqA, TaskClass.CONVERSATION, TurnLane.TASK,
            profiles = listOf(groqA, groqB, example), estimateTokens = 100, now = now,
            port = port(sheet, admission))
        assertTrue(decision.excluded.any { it.providerId == "examplefree" && it.reason == ModelRouter.Exclusion.REQUESTS_DAY })
        assertTrue(decision.candidates.none { it.providerId == "examplefree" })
    }

    @Test fun theChineseSupplyChainIsNeverACandidate() {
        val sheet = """
            {"schema": 2, "updatedAt": "2026-12-02", "providers": [
              {"id": "examplefree", "hosts": ["api.examplefree.com"], "supplyChain": "verified", "freeModelRule": "any",
               "note": "테스트", "limits": {"rpm": 10, "rpd": 50},
               "models": [{"id": "alpha-1", "aliases": [], "tier": "free", "status": "ACTIVE", "caps": {"tools": true, "json": true},
                           "sourceUrl": "https://examplefree.com/limits", "verifiedAt": "2026-12-02"},
                          {"id": "deepseek-v4:free", "aliases": [], "tier": "free", "status": "ACTIVE", "caps": {},
                           "sourceUrl": "https://examplefree.com/limits", "verifiedAt": "2026-12-02"}]},
              {"id": "blockedvendor", "hosts": ["api.blockedvendor.cn"], "supplyChain": "blocked", "freeModelRule": "any",
               "note": "중국계", "limits": {"rpm": 10},
               "models": [{"id": "ernie-x", "aliases": [], "tier": "free", "status": "ACTIVE", "caps": {},
                           "sourceUrl": "https://blockedvendor.cn", "verifiedAt": "2026-12-02"}]}
            ], "routing": {"version": 1, "cascade": false, "quotaFailover": true, "plans": {
              "CONVERSATION": ["examplefree:deepseek-v4:free", "blockedvendor:ernie-x"]
            }}, "speech": []}
        """.trimIndent()
        val registry = CapabilityRegistry.parse(sheet)
        val chinaModel = AiModelSelection.Profile("custom-44444444-4444-4444-4444-444444444444", "국내", "https://api.examplefree.com/v1", "deepseek-v4:free", "key")
        val chinaVendor = AiModelSelection.Profile("custom-55555555-5555-5555-5555-555555555555", "중국", "https://api.blockedvendor.cn/v1", "ernie-x", "key")
        val decision = ModelRouter.decide(example, TaskClass.CONVERSATION, TurnLane.TASK,
            profiles = listOf(example, chinaModel, chinaVendor), port = port(registry))
        assertTrue(decision.candidates.none { it.profile.id == chinaModel.id || it.profile.id == chinaVendor.id })
        assertTrue(decision.excluded.any { it.reason == ModelRouter.Exclusion.CHINESE_BLOCKED })
        assertEquals(1, decision.candidates.size)
    }

    @Test fun aRetiredPlanEntryIsRefusedBeforeAnyNetworkCall() {
        val sheet = """
            {"schema": 2, "updatedAt": "2026-12-02", "providers": [
              {"id": "groq", "hosts": ["api.groq.com"], "supplyChain": "verified", "freeModelRule": "any",
               "note": "테스트", "limits": {"rpm": 30},
               "models": [{"id": "old-model", "aliases": [], "tier": "free", "status": "RETIRED", "caps": {}}]}
            ], "routing": {"version": 1, "cascade": false, "quotaFailover": true, "plans": {
              "CONVERSATION": ["groq:old-model"]}}, "speech": []}
        """.trimIndent()
        val registry = CapabilityRegistry.parse(sheet)
        val retired = AiModelSelection.Profile("custom-66666666-6666-6666-6666-666666666666", "Old", "https://api.groq.com/openai/v1", "old-model", "key")
        val decision = ModelRouter.decide(groqA, TaskClass.CONVERSATION, TurnLane.TASK,
            profiles = listOf(retired), port = port(registry))
        assertTrue(decision.excluded.any { it.reason == ModelRouter.Exclusion.RETIRED })
        assertTrue(decision.candidates.none { it.profile.id == retired.id })
    }

    @Test fun anUnconfiguredProviderIsRecordedNotInvented() {
        val sheet = sheet(plans = """
            "CONVERSATION": ["examplefree:alpha-1"]
        """)
        val decision = ModelRouter.decide(groqA, TaskClass.CONVERSATION, TurnLane.TASK,
            profiles = listOf(groqA), port = port(sheet))
        assertTrue(decision.excluded.any { it.providerId == "examplefree" && it.reason == ModelRouter.Exclusion.NOT_CONFIGURED })
        assertFalse(decision.canFailOver)
    }

    @Test fun aPaidOrLegacySelectionNeverFailsOver() {
        val sheet = sheet(plans = """
            "CONVERSATION": ["groq:openai/gpt-oss-120b"]
        """)
        val legacy = AiModelSelection.Profile(AiModelSelection.LEGACY, "기존", "https://api.openai.com/v1", "gpt-6.1-terra", "sk")
        val decision = ModelRouter.decide(legacy, TaskClass.CONVERSATION, TurnLane.TASK,
            profiles = listOf(legacy, groqA), port = port(sheet))
        assertFalse(decision.chosen.free)
        assertEquals(1, decision.candidates.size)
        assertFalse(decision.canFailOver)
        assertTrue(decision.excluded.any { it.reason == ModelRouter.Exclusion.OUTSIDE_FREE_LANE })
    }

    // ---------------------------------------------------------------- helpers

    private fun refusal(failure: TransportFailure, code: String) =
        ModelCallRefusal(failure, code, "테스트 거절")

    private fun port(registry: CapabilityRegistry,
                     admission: FreeModelAdmission = FreeModelAdmission(clock = { now }, providers = registry.admissionProviders())) =
        portCall(registry, admission)

    private fun portCall(registry: CapabilityRegistry, admission: FreeModelAdmission) =
        object : RouterPort {
            override fun plan() = registry.routing
            override fun route(profile: AiModelSelection.Profile) = admission.routeOf(profile)
            override fun quota(providerId: String, modelId: String) = admission.quota(providerId, modelId)
        }

    private fun sheet(plans: String) = admissionSheet(plans)

    private fun admission(sheet: CapabilityRegistry) =
        FreeModelAdmission(clock = { now }, providers = sheet.admissionProviders())

    private fun admissionSheet(plans: String) = CapabilityRegistry.parse("""
        {"schema": 2, "updatedAt": "2026-12-02", "providers": [
          {"id": "groq", "hosts": ["api.groq.com"], "supplyChain": "verified", "freeModelRule": "any",
           "note": "테스트", "limits": {"rpm": 30, "tpm": 8000, "rpd": 1000, "tpd": 200000},
           "models": [
             {"id": "openai/gpt-oss-120b", "aliases": ["gpt-oss-120b"], "tier": "free", "status": "ACTIVE",
              "caps": {"tools": true, "json": true},
              "sourceUrl": "https://console.groq.com/docs/rate-limits", "verifiedAt": "2026-12-02"},
             {"id": "openai/gpt-oss-20b", "aliases": ["gpt-oss-20b"], "tier": "free", "status": "ACTIVE",
              "caps": {"tools": true, "json": true},
              "sourceUrl": "https://console.groq.com/docs/rate-limits", "verifiedAt": "2026-12-02"}]},
          {"id": "examplefree", "hosts": ["api.examplefree.com"], "supplyChain": "verified", "freeModelRule": "any",
           "note": "테스트", "limits": {"rpm": 100, "tpm": 10000, "rpd": 10, "tpd": 100000},
           "models": [{"id": "alpha-1", "aliases": [], "tier": "free", "status": "ACTIVE",
                       "caps": {"tools": true, "json": true},
                       "sourceUrl": "https://examplefree.com/limits", "verifiedAt": "2026-12-02"}]}
        ], "routing": {"version": 1, "cascade": false, "quotaFailover": true, "plans": {$plans}}, "speech": []}
    """.trimIndent())
}
