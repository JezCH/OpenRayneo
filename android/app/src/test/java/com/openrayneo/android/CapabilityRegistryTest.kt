// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The capability registry is the single place a provider, limit, model or speech endpoint is
 * written. These tests pin that sheet and the fail-closed rules around it.
 */
class CapabilityRegistryTest {
    private val registry = CapabilityRegistry.bundled

    @Test fun bundledSheetParsesAndIsVersioned() {
        assertEquals(3, registry.schema)
        assertEquals("2026-12-04", registry.updatedAt)
    }

    @Test fun everyFreeBucketIsDescribedPerScopeWithItsOwnReset() {
        val gemini = requireNotNull(registry.provider("gemini"))
        // A listed provider: only the models the sheet verified spend the free budget.
        assertEquals("listed", gemini.freeModelRule)
        assertTrue(gemini.accepts("gemini-3.5-flash-lite"))
        assertFalse("a paid Gemini model must not be admitted as free", gemini.accepts("gemini-4-carbon"))
        assertEquals(DayWindow.CalendarDay("America/Los_Angeles"), gemini.dayWindow)
        val flashLite = requireNotNull(registry.model("gemini", "gemini-3.5-flash-lite"))
        assertEquals(15, requireNotNull(flashLite.limits).requestsPerMinute)
        assertEquals(250_000, requireNotNull(flashLite.limits).tokensPerMinute)
        assertEquals(500, requireNotNull(flashLite.limits).requestsPerDay)
        val hydrogen = requireNotNull(registry.model("gemini", "gemini-4-hydrogen"))
        assertEquals(20, requireNotNull(hydrogen.limits).requestsPerDay)
        // A model that publishes no day-token limit inherits the provider's conservative one.
        assertEquals(250_000, requireNotNull(registry.limits("gemini", "gemini-4-hydrogen")).tokensPerDay)
        assertEquals(60_000, registry.admissionProviders()
            .getValue("generativelanguage.googleapis.com").limit.tokensPerMinute)

        val providers = registry.admissionProviders()
        val admissionProvider = providers.getValue("generativelanguage.googleapis.com")
        val a = FreeModelAdmission(providers = providers)
        val lite = a.route("custom", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3.5-flash-lite")
        val h2 = a.route("custom", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-4-hydrogen")
        assertEquals("gemini/gemini-3.5-flash-lite", lite.scope!!.id)
        assertEquals("gemini/gemini-4-hydrogen", h2.scope!!.id)
        assertEquals("calendar-day:America/Los_Angeles", lite.scope!!.dayWindowLabel)
        // The provider's own scope stays what it always was: a conservative fallback.
        assertEquals(100, admissionProvider.limit.requestsPerDay)
        assertEquals("free", requireNotNull(registry.model("gemini", "gemini-4-hydrogen")).tier)
    }

    @Test fun aProviderThatSharesOnePoolSaysSoInTheSheet() {
        assertEquals("provider", requireNotNull(registry.provider("openrouter")).quotaScope)
        assertEquals("model", requireNotNull(registry.provider("groq")).quotaScope)
        val a = FreeModelAdmission(providers = registry.admissionProviders())
        val first = a.route("custom", "https://openrouter.ai/api/v1", "meta/llama-3.3-70b:free")
        val second = a.route("custom", "https://openrouter.ai/api/v1", "nvidia/nemotron-3.5-lightning:free")
        // Two different :free models, one 50 RPD bucket.
        assertEquals("openrouter", first.scope!!.id)
        assertEquals("openrouter", second.scope!!.id)
        val groqA = a.route("custom", "https://api.groq.com/openai/v1", "openai/gpt-oss-120b")
        val groqB = a.route("custom", "https://api.groq.com/openai/v1", "openai/gpt-oss-20b")
        assertEquals("groq/openai/gpt-oss-120b", groqA.scope!!.id)
        assertEquals("groq/openai/gpt-oss-20b", groqB.scope!!.id)
    }

    @Test fun aResetPolicyTheSheetCannotMeanIsRefused() {
        val broken = CapabilityRegistry.BUNDLED_JSON.replace(
            "\"reset\": \"calendar-day:America/Los_Angeles\"", "\"reset\": \"midnight-ish\"")
        assertFailsWithMessage("일일 리셋") { CapabilityRegistry.parse(broken) }
        val badZone = CapabilityRegistry.BUNDLED_JSON.replace(
            "\"reset\": \"calendar-day:America/Los_Angeles\"", "\"reset\": \"calendar-day:Mars/Olympus\"")
        assertFailsWithMessage("시간대") { CapabilityRegistry.parse(badZone) }
        val badScope = CapabilityRegistry.BUNDLED_JSON.replace(
            "\"quotaScope\": \"provider\"", "\"quotaScope\": \"whatever\"")
        assertFailsWithMessage("할당량 범위") { CapabilityRegistry.parse(badScope) }
    }

    @Test fun admissionLimitsAreTheSameAsTheHardCodedTableTheyReplaced() {
        val providers = registry.admissionProviders()
        val groq = providers.getValue("api.groq.com")
        assertEquals("groq", groq.id)
        assertEquals(30, groq.limit.requestsPerMinute)
        assertEquals(8000, groq.limit.tokensPerMinute)
        assertEquals(1000, groq.limit.requestsPerDay)
        assertEquals(200000, groq.limit.tokensPerDay)
        val gemini = providers.getValue("generativelanguage.googleapis.com")
        assertEquals(5, gemini.limit.requestsPerMinute)
        assertEquals(60000, gemini.limit.tokensPerMinute)
        assertEquals(100, gemini.limit.requestsPerDay)
        assertEquals(250000, gemini.limit.tokensPerDay)
        val openrouter = providers.getValue("openrouter.ai")
        assertEquals(20, openrouter.limit.requestsPerMinute)
        assertEquals(0, openrouter.limit.tokensPerMinute)
        assertEquals(50, openrouter.limit.requestsPerDay)
    }

    @Test fun freeModelRuleIsDataNotASuffix() {
        val openrouter = requireNotNull(registry.provider("openrouter"))
        assertTrue(openrouter.accepts("nvidia/nemotron-3:free"))
        assertTrue(openrouter.accepts("NVIDIA/NEMOTRON-3:FREE"))
        assertFalse(openrouter.accepts("nvidia/nemotron-3"))
        val groq = requireNotNull(registry.provider("groq"))
        assertTrue(groq.accepts("openai/gpt-oss-120b"))
        assertTrue(groq.accepts("whisper-large-v3"))
    }

    @Test fun aLimitedModelOverridesOnlyThatLimit() {
        val whisper = requireNotNull(registry.limits("groq", "whisper-large-v3"))
        assertEquals(28800L, whisper.audioSecondsPerDay)
        assertEquals(8000, whisper.tokensPerMinute) // provider default kept
        val alibi = requireNotNull(registry.model("groq", "gpt-oss-120b"))
        assertTrue(alibi.routable)
        assertTrue(alibi.caps.tools)
    }

    @Test fun aliasResolvesToTheSameModel() {
        assertEquals("openai/gpt-oss-120b", requireNotNull(registry.model("api.groq.com", "gpt-oss-120b")).id)
    }

    @Test fun unknownCapabilityIsAbsentNotOptimistic() {
        val model = requireNotNull(registry.model("groq", "whisper-large-v3"))
        assertFalse("An absent caps block field is false", model.caps.stream)
        assertFalse(model.caps.tools)
        assertNull(registry.model("groq", "does-not-exist"))
        assertNull(registry.provider("api.example.com"))
    }

    @Test fun retiredAndDeprecatedAreNotRoutable() {
        val sheet = CapabilityRegistry.parse(CapabilityRegistry.BUNDLED_JSON.replace(
            "\"id\": \"openai/gpt-oss-20b\", \"aliases\": [\"gpt-oss-20b\"], \"tier\": \"free\", \"status\": \"ACTIVE\"",
            "\"id\": \"openai/gpt-oss-20b\", \"aliases\": [\"gpt-oss-20b\"], \"tier\": \"free\", \"status\": \"RETIRED\""))
        val retired = requireNotNull(sheet.model("groq", "gpt-oss-20b"))
        assertEquals(CapabilityRegistry.Status.RETIRED, retired.status)
        assertFalse(retired.routable)
        // The rest of the sheet is unaffected: a retirement is one row.
        assertTrue(requireNotNull(sheet.model("groq", "gpt-oss-120b")).routable)
    }

    @Test fun aChangedLimitInTheSheetChangesAdmission() {
        val sheet = CapabilityRegistry.parse(CapabilityRegistry.BUNDLED_JSON.replace(
            "\"limits\": {\"rpm\": 30, \"tpm\": 8000, \"rpd\": 1000, \"tpd\": 200000}",
            "\"limits\": {\"rpm\": 7, \"tpm\": 900, \"rpd\": 11, \"tpd\": 1200}"))
        val admission = FreeModelAdmission(providers = sheet.admissionProviders())
        val route = admission.route("custom", "https://api.groq.com/openai/v1", "openai/gpt-oss-120b")
        assertEquals(7, route.limit!!.requestsPerMinute)
        assertEquals(900, route.limit!!.tokensPerMinute)
        // A body above the new minute budget is refused before it is sent.
        val refused = admission.admit(route, "가".repeat(2000))
        assertTrue(refused is FreeModelAdmission.Outcome.Refused)
    }

    @Test fun activeModelNeedsAProvenanceRow() {
        val broken = CapabilityRegistry.BUNDLED_JSON.replace(
            "\"sourceUrl\": \"https://console.groq.com/docs/rate-limits\", \"verifiedAt\": \"2026-12-02\"}",
            "\"verifiedAt\": \"2026-12-02\"}")
        assertFailsWithMessage("sourceUrl") { CapabilityRegistry.parse(broken) }
    }

    @Test fun aFutureSchemaIsRefused() {
        assertFailsWithMessage("스키마") {
            CapabilityRegistry.parse(CapabilityRegistry.BUNDLED_JSON.replace("\"schema\": 3", "\"schema\": 99"))
        }
    }

    @Test fun chineseSpeechEngineIsBlockedAndNeverTheDefault() {
        val senseVoice = requireNotNull(registry.speech("sensevoice"))
        assertEquals(CapabilityRegistry.SupplyChain.BLOCKED, senseVoice.supplyChain)
        assertEquals(CapabilityRegistry.Status.DEPRECATED, senseVoice.status)
        assertFalse(senseVoice.routable)
        for (language in listOf("ko", "en", "ja", "zh", "auto")) {
            assertTrue("no Chinese default for $language",
                registry.defaultSpeech(language, setOf("sensevoice"))?.supplyChain != CapabilityRegistry.SupplyChain.BLOCKED)
        }
    }

    @Test fun koreanDefaultsToTheOnDeviceStreamingModel() {
        val default = requireNotNull(registry.defaultSpeech("ko"))
        assertEquals("zipformer-ko", default.id)
        assertEquals(CapabilityRegistry.SpeechKind.ON_DEVICE, default.kind)
        assertEquals(CapabilityRegistry.Lane.REALTIME, default.lane)
    }

    @Test fun japaneseFallsToTheNonChineseCloudLane() {
        val default = requireNotNull(registry.defaultSpeech("ja"))
        assertEquals("gemini-transcribe-live", default.id)
        assertEquals(CapabilityRegistry.SpeechKind.WEBSOCKET, default.kind)
    }

    @Test fun deviceModelUrlsAndFoldersComeFromTheSheet() {
        val zipformer = requireNotNull(registry.speech("zipformer-ko")).device!!
        assertEquals("https://huggingface.co/k2-fsa/sherpa-onnx-streaming-zipformer-korean-2024-06-16/resolve/main/",
            zipformer.baseUrl)
        assertEquals("asr/zipformer-ko-2024-06-16", zipformer.folder)
        assertEquals("sherpa-onnx-streaming-zipformer-korean-2024-06-16", zipformer.sharedName)
        val trial = requireNotNull(registry.speech("zipformer-ko-72m")).device!!
        assertEquals("db24b58d22736349eaeb34cc181ad0f3debf9903", trial.revision)
        assertEquals("asr/icefall-asr-ko-streaming-zipformer-72m-320ms", trial.folder)
        assertEquals("https://huggingface.co/kangkyu/icefall-asr-ko-streaming-zipformer-72m/resolve/db24b58d22736349eaeb34cc181ad0f3debf9903/",
            trial.baseUrl)
        val nemotron = requireNotNull(registry.speech("nemotron-multilingual")).device!!
        assertEquals("sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-560ms-int8-2026-06-11", nemotron.sharedName)
    }

    @Test fun remoteSpeechCarriesEndpointModelKeyNameAndChunking() {
        val gemini = requireNotNull(registry.speech("gemini-transcribe-live")).remote!!
        assertTrue(gemini.endpoint.startsWith("wss://generativelanguage.googleapis.com/ws/"))
        assertEquals("models/gemini-3.5-transcribe-live", gemini.model)
        assertEquals("geminiKey", gemini.keyConfig)
        assertEquals(16000, gemini.sampleRateHz)
        assertEquals(100, gemini.chunkMillis)
        val groq = requireNotNull(registry.speech("groq-whisper"))
        assertEquals(CapabilityRegistry.Lane.BATCH, groq.lane)
        assertEquals(28800L, groq.limits.audioSecondsPerDay)
        val cloudflare = requireNotNull(registry.speech("cloudflare-whisper"))
        assertTrue(cloudflare.remote!!.endpoint.contains("@cf/openai/whisper-large-v3-turbo"))
    }

    @Test fun anOnDeviceEngineWithoutFilesIsRejected() {
        val broken = CapabilityRegistry.BUNDLED_JSON.replace(
            "\"device\": {\"repository\": \"k2-fsa/sherpa-onnx-streaming-zipformer-korean-2024-06-16\", \"revision\": \"main\",",
            "\"devicex\": {\"repository\": \"k2-fsa/sherpa-onnx-streaming-zipformer-korean-2024-06-16\", \"revision\": \"main\",")
        assertFailsWithMessage("기기 모델 또는 원격 모델") { CapabilityRegistry.parse(broken) }
    }

    @Test fun aRemoteWebSocketMustUseWss() {
        val broken = CapabilityRegistry.BUNDLED_JSON.replace(
            "\"endpoint\": \"wss://generativelanguage.googleapis.com/ws/",
            "\"endpoint\": \"ws://generativelanguage.googleapis.com/ws/")
        assertFailsWithMessage("주소 형식") { CapabilityRegistry.parse(broken) }
    }

    @Test fun aVerifiedOutputCapReachesAdmissionAndTransport() {
        val groq = requireNotNull(registry.provider("groq"))
        assertEquals("max_completion_tokens", groq.outputCap!!.param)
        assertEquals(2048, groq.outputCap!!.maxAnswerTokens)
        val admission = registry.admissionProviders().getValue("api.groq.com")
        assertEquals(2048, admission.answerCeiling)
        assertEquals("max_completion_tokens", admission.outputCapParam)
        // A provider whose output parameter was not verified keeps the old body and estimate.
        assertNull(requireNotNull(registry.provider("openrouter")).outputCap)
        assertNull(registry.admissionProviders().getValue("openrouter.ai").outputCapParam)
        assertEquals(0, registry.admissionProviders().getValue("openrouter.ai").answerCeiling)
    }

    @Test fun anOutputCapNeedsAKnownParameterItsCeilingAndItsEvidence() {
        fun sheet(cap: String) = """
{"schema": 2, "updatedAt": "2026-12-02", "providers": [
 {"id": "groq", "hosts": ["api.groq.com"], "supplyChain": "verified", "freeModelRule": "any",
  "note": "테스트", "limits": {"rpm": 30, "tpm": 8000}, "models": [], "outputCap": $cap}
], "speech": [] }
"""
        fun cap(param: String = "max_completion_tokens", answer: Int = 1024,
                source: String = "https://console.groq.com/docs/api-reference",
                verified: String = "2026-12-02") = buildString {
            append("{\"param\": \"").append(param).append("\", \"maxAnswerTokens\": ").append(answer)
            if (source.isNotEmpty()) append(", \"sourceUrl\": \"").append(source).append('"')
            append(", \"verifiedAt\": \"").append(verified).append("\"}")
        }
        val valid = CapabilityRegistry.parse(sheet(cap()))
        assertEquals(1024, requireNotNull(requireNotNull(valid.provider("groq")).outputCap!!.maxAnswerTokens))
        assertFailsWithMessage("출력 상한 파라미터") { CapabilityRegistry.parse(sheet(cap(param = "max_output"))) }
        assertFailsWithMessage("출력 상한 토큰") { CapabilityRegistry.parse(sheet(cap(answer = 100_000))) }
        assertFailsWithMessage("출력 상한 근거 주소") { CapabilityRegistry.parse(sheet(cap(source = ""))) }
        assertFailsWithMessage("출력 상한 기준일") { CapabilityRegistry.parse(sheet(cap(verified = "02-12-2026"))) }
    }

    private fun assertFailsWithMessage(fragment: String, block: () -> Unit) {
        val error = runCatching(block).exceptionOrNull()
        assertNotNull("expected a failure mentioning $fragment", error)
        assertTrue("message was ${error!!.message}", error.message!!.contains(fragment))
    }
}
