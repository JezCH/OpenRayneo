// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AiModelSelectionTest {
    @Test fun responsesProtocolIsExplicitAndPreservedInSavedProfile() {
        val id = "custom-12345678-1234-1234-1234-123456789abc"
        val base = AiModelSelection.Profile(id, "local", "http://127.0.0.1:9/v1", "m", "")
        val config = JSONObject().put(AiModelSelection.KEY, id)
        config.put(AiModelSelection.PROFILES, AiModelSelection.withProfile(config, base))
        org.junit.Assert.assertEquals(AiModelSelection.ApiProtocol.CHAT, AiModelSelection.direct(config)?.apiProtocol)
        config.put(AiModelSelection.PROFILES, AiModelSelection.withProfile(config, base.copy(apiProtocol = AiModelSelection.ApiProtocol.RESPONSES)))
        org.junit.Assert.assertEquals("http://127.0.0.1:9/v1/responses", AiModelSelection.direct(config)?.requestUrl())
        config.put(AiModelSelection.PROFILES, AiModelSelection.withProfile(config, base.copy(apiProtocol = AiModelSelection.ApiProtocol.RESPONSES_SSE)))
        assertEquals(AiModelSelection.ApiProtocol.RESPONSES_SSE, AiModelSelection.direct(config)?.apiProtocol)
        assertTrue(AiModelSelection.direct(config)?.usesResponses == true)
        assertTrue(AiModelSelection.direct(config)?.streamsResponses == true)
        assertEquals("http://127.0.0.1:9/v1/responses", AiModelSelection.direct(config)?.requestUrl())
        val rows = org.json.JSONArray(config.getString(AiModelSelection.PROFILES))
        rows.getJSONObject(0).put("apiProtocol", "unknown")
        config.put(AiModelSelection.PROFILES, rows.toString())
        org.junit.Assert.assertNull(AiModelSelection.direct(config))
    }


    private val gpt = AiModelSelection.Profile(AiModelSelection.GPT, "GPT", AiModelSelection.GPT_URL, "gpt-test", "test-gpt-key")
    private val custom = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc", "Local", "http://127.0.0.1:12345/v1", "local-model", "")

    @Test fun savedProfilesSwitchEveryInferenceEndpointWithoutMutatingLegacy() {
        val cfg = JSONObject().put("modelUrl", "https://legacy.example/v1").put("modelName", "legacy-model").put("modelKey", "test-legacy-key")
        assertTrue(AiModelSelection.legacy(cfg))
        assertEquals("legacy-model", AiModelSelection.endpoint(cfg)?.model)
        cfg.put(AiModelSelection.PROFILES, AiModelSelection.withProfile(cfg, gpt))
        cfg.put(AiModelSelection.PROFILES, AiModelSelection.withProfile(cfg, custom))
        cfg.put(AiModelSelection.KEY, gpt.id)
        assertEquals(gpt, AiModelSelection.direct(cfg))
        assertEquals(gpt, AiModelSelection.endpoint(cfg))
        cfg.put(AiModelSelection.KEY, custom.id)
        assertEquals(custom, AiModelSelection.direct(cfg))
        assertEquals(custom, AiModelSelection.endpoint(cfg))
        assertEquals("legacy-model", cfg.getString("modelName"))
        assertEquals("test-legacy-key", cfg.getString("modelKey"))
        cfg.put(AiModelSelection.KEY, AiModelSelection.LEGACY)
        assertNull(AiModelSelection.direct(cfg))
        assertEquals("legacy-model", AiModelSelection.endpoint(cfg)?.model)
    }

    @Test fun unavailableOrUnknownSelectionCannotFallBackToAnotherProvider() {
        val cfg = JSONObject().put("modelUrl", "https://legacy.example/v1").put("modelName", "legacy-model").put("modelKey", "test-key")
        cfg.put(AiModelSelection.PROFILES, AiModelSelection.withProfile(cfg, gpt))
        for (id in listOf(AiModelSelection.RAYNEO, "missing", custom.id)) {
            cfg.put(AiModelSelection.KEY, id)
            assertFalse(AiModelSelection.legacy(cfg))
            assertNull(AiModelSelection.direct(cfg))
            assertNull(AiModelSelection.endpoint(cfg))
        }
    }

    @Test fun gptHostIsPinnedAndCredentialsAreNotInProfileString() {
        assertFalse(gpt.toString().contains(gpt.key))
        assertTrue(runCatching { AiModelSelection.withProfile(JSONObject(), gpt.copy(url = "https://wrong.example/v1")) }.isFailure)
        assertTrue(runCatching { AiModelSelection.withProfile(JSONObject(), gpt.copy(key = "")) }.isFailure)
        val cfg = JSONObject().put(AiModelSelection.KEY, gpt.id)
        cfg.put(AiModelSelection.PROFILES, "[{\"id\":\"gpt\",\"label\":\"GPT\",\"url\":\"https://wrong.example/v1\",\"model\":\"gpt-test\",\"key\":\"test-gpt-key\"}]")
        assertEquals(AiModelSelection.GPT_URL, AiModelSelection.direct(cfg)?.url)
    }

    @Test fun providerSavedModelsPreserveOneRuntimeProfileAndExplicitSelection() {
        val cfg = JSONObject().put(AiModelSelection.KEY, gpt.id)
        cfg.put(AiModelSelection.PROFILES, AiModelSelection.withProfile(cfg, gpt))
        assertEquals(listOf(gpt.model), AiModelSelection.savedModels(cfg, gpt.id))
        cfg.put(AiModelSelection.PROFILES, AiModelSelection.withProfile(cfg, custom,
            listOf(custom.model, "model-b", "model-b", "model/A")))
        assertEquals(listOf(custom.model, "model-b", "model/A"), AiModelSelection.savedModels(cfg, custom.id))
        assertEquals(gpt, AiModelSelection.direct(cfg))
        assertEquals(2, AiModelSelection.profiles(cfg).size)
        val changed = custom.copy(model = "model-b")
        cfg.put(AiModelSelection.PROFILES, AiModelSelection.withProfile(cfg, changed))
        cfg.put(AiModelSelection.KEY, changed.id)
        assertEquals(changed, AiModelSelection.direct(cfg))
        assertEquals(listOf("model-b", custom.model, "model/A"), AiModelSelection.savedModels(cfg, custom.id))
        cfg.put(AiModelSelection.PROFILES, AiModelSelection.withProfile(cfg, changed, listOf("model-b")))
        assertEquals(listOf("model-b"), AiModelSelection.savedModels(cfg, custom.id))
        cfg.put(AiModelSelection.PROFILES, AiModelSelection.withProfile(cfg, changed, listOf("model-b", "model/A")))
        cfg.put(AiModelSelection.PROFILES, AiModelSelection.withProfile(cfg, changed.copy(url = "http://localhost:8888/v1")))
        assertEquals(listOf("model-b"), AiModelSelection.savedModels(cfg, custom.id))
        assertEquals(listOf(gpt.model), AiModelSelection.savedModels(cfg, gpt.id))
        assertTrue(runCatching { AiModelSelection.withProfile(cfg, custom, listOf("bad model")) }.isFailure)
        assertTrue(runCatching { AiModelSelection.withProfile(cfg, custom, (1..32).map { "id-$it" }) }.isFailure)
    }

    @Test fun editingOneProviderPreservesUnrelatedRawRowsAndRejectsAmbiguousRecipients() {
        val cfg = JSONObject().put(AiModelSelection.KEY, gpt.id)
        val future = JSONObject().put("id", "future-provider").put("version", 9).put("future", JSONObject().put("flag", true))
        val rawCustom = custom.json().put("futureSetting", JSONObject().put("enabled", true))
        val original = org.json.JSONArray().put(rawCustom).put(future).put(gpt.json())
        cfg.put(AiModelSelection.PROFILES, original.toString())
        val changed = gpt.copy(model = "gpt-new")
        val updated = org.json.JSONArray(AiModelSelection.withProfile(cfg, changed))
        assertEquals(3, updated.length())
        assertEquals(rawCustom.toString(), updated.getJSONObject(0).toString())
        assertEquals(future.toString(), updated.getJSONObject(1).toString())
        assertEquals(changed.model, updated.getJSONObject(2).getString("model"))
        assertEquals(original.toString(), cfg.getString(AiModelSelection.PROFILES))
        cfg.put(AiModelSelection.PROFILES, updated.toString())
        assertEquals(changed, AiModelSelection.direct(cfg))
        cfg.put(AiModelSelection.PROFILES, updated.put(JSONObject().put("id", gpt.id)).toString())
        assertNull(AiModelSelection.direct(cfg))
        assertEquals(custom, AiModelSelection.profiles(cfg).single())
        assertTrue(runCatching { AiModelSelection.withProfile(cfg, gpt) }.isFailure)
        cfg.put(AiModelSelection.PROFILES, "{invalid")
        assertTrue(runCatching { AiModelSelection.withProfile(cfg, gpt) }.isFailure)
        val oversized = org.json.JSONArray()
        repeat(33) { oversized.put(JSONObject().put("id", "unknown-$it")) }
        cfg.put(AiModelSelection.PROFILES, oversized.toString())
        assertTrue(AiModelSelection.profiles(cfg).isEmpty())
        assertTrue(runCatching { AiModelSelection.withProfile(cfg, gpt) }.isFailure)
        for (bad in listOf(" bad", "model id", "a".repeat(257), "bad\u202Eid")) {
            cfg.put(AiModelSelection.PROFILES, org.json.JSONArray().put(gpt.copy(model = bad).json()).toString())
            assertNull(AiModelSelection.direct(cfg))
            assertTrue(runCatching { AiModelSelection.withProfile(JSONObject(), gpt.copy(model = bad)) }.isFailure)
        }
    }

    @Test fun removingAnApiProfileNeverActivatesAnotherProviderOrLegacy() {
        val cfg = JSONObject().put(AiModelSelection.KEY, gpt.id)
        cfg.put(AiModelSelection.PROFILES, AiModelSelection.withProfile(cfg, gpt, listOf("gpt-second")))
        cfg.put(AiModelSelection.PROFILES, AiModelSelection.withProfile(cfg, custom, listOf("local-second")))
        val original = cfg.toString()
        val inactive = AiModelSelection.removal(cfg, custom.id)
        assertFalse(inactive.containsKey(AiModelSelection.KEY))
        val inactiveResult = JSONObject(original).apply { inactive.forEach { (k, v) -> put(k, v) } }
        assertEquals(gpt, AiModelSelection.direct(inactiveResult))
        assertEquals(listOf(gpt.model, "gpt-second"), AiModelSelection.savedModels(inactiveResult, gpt.id))
        assertFalse(inactiveResult.optString(AiModelSelection.PROFILES).contains(custom.id))
        val active = AiModelSelection.removal(cfg, gpt.id)
        assertEquals(AiModelSelection.DISABLED, active[AiModelSelection.KEY])
        val activeResult = JSONObject(original).apply { active.forEach { (k, v) -> put(k, v) } }
        assertTrue(AiModelSelection.disabled(activeResult))
        assertFalse(AiModelSelection.legacy(activeResult))
        assertNull(AiModelSelection.direct(activeResult))
        assertNull(AiModelSelection.endpoint(activeResult))
        assertEquals(listOf(custom.model, "local-second"), AiModelSelection.savedModels(activeResult, custom.id))
        assertFalse(activeResult.optString(AiModelSelection.PROFILES).contains(gpt.key))
        val last = AiModelSelection.removal(inactiveResult, gpt.id)
        assertEquals("[]", last[AiModelSelection.PROFILES])
        assertEquals(AiModelSelection.DISABLED, last[AiModelSelection.KEY])
        assertEquals(original, cfg.toString())
        assertTrue(runCatching { AiModelSelection.removal(cfg, AiModelSelection.CHATGPT_PLAN) }.isFailure)
        assertTrue(runCatching { AiModelSelection.removal(inactiveResult, custom.id) }.isFailure)
    }

    @Test fun providerCatalogUsesSameEndpointAndStrictModelIdentity() {
        assertEquals("https://example.test/v1/models", ApiModelCatalog.endpoint("https://example.test/v1", "key"))
        assertEquals("https://example.test/v1/models", ApiModelCatalog.endpoint("https://example.test/v1/chat/completions/", "key"))
        assertEquals("http://127.0.0.1:12345/v1/models", ApiModelCatalog.endpoint("http://127.0.0.1:12345/v1", ""))
        for (bad in listOf("http://example.test/v1", "https://user@example.test/v1", "https://example.test/v1?q=x", "https://example.test/v1#x")) {
            assertTrue(runCatching { ApiModelCatalog.endpoint(bad, "key") }.isFailure)
        }
        assertTrue(runCatching { ApiModelCatalog.endpoint("https://example.test/v1", "") }.isFailure)
        val json = """{"data":[{"id":"model-b"},{"id":"model-a"},{"id":"model-b"},{"id":9},{"id":""},{"id":" model-c"},{"id":"model d"},{"id":"bad\u0000id"},{"id":"bad\u202Eid"},{"id":"model/A"}]}"""
        assertEquals(listOf("model-b", "model-a", "model/A"), ApiModelCatalog.parse(json))
        assertEquals(emptyList<String>(), ApiModelCatalog.parse("""{"data":[]}"""))
        for (bad in listOf("""{"models":[]}""", """{"data":[],"data":[]}""", """{"data":[{"id":"a","id":"b"}]}""")) {
            assertTrue(runCatching { ApiModelCatalog.parse(bad) }.isFailure)
        }
        val oversized = org.json.JSONArray((0..2000).map { JSONObject().put("id", "model-$it") })
        assertTrue(runCatching { ApiModelCatalog.parse(JSONObject().put("data", oversized).toString()) }.isFailure)
    }

    @Test fun nativeExplicitVoiceRequiresStructuredToolRouteAndDoesNotRequirePrefix() {
        val p = NativeExplicitVoicePolicy
        assertEquals("안녕하세요", p.decode("안녕하세요", true)?.answer)
        assertEquals("안녕하세요", p.decode("{\"route\":\"answer\",\"answer\":\"안녕하세요\"}", true)?.answer)
        assertTrue(p.decode("{\"route\":\"agent\"}", true)?.agent == true)
        assertFalse(p.decode("{\"route\":\"agent\"}", false)?.agent == true)
        assertNull(p.decode("{\"route\":\"agent\",\"text\":\"다른 작업\"}", true))
        assertNull(p.decode("{\"route\":\"unknown\"}", true))
        assertNull(p.decode("[PASS]", true))
        assertFalse(p.prompt(true).contains("업무 실행"))
    }

    @Test fun stockSpeechMetadataFollowsEffectivePhoneRecognition() {
        val defaults = JSONObject()
        assertEquals("ko-KR", NativeSpeechLanguage.source(defaults))
        val caption = NativeSubtitleStart("test", "classic", "en-US", "zh-CN", "ahead")
        assertEquals("ko-KR", caption.withPhoneLanguage(defaults).source)
        assertEquals("", caption.withPhoneLanguage(defaults).target)
        val explicitPair = NativeSubtitleStart("test", "bilingual", "en-US", "ko-KR", "ahead")
        assertEquals(explicitPair, explicitPair.withPhoneLanguage(defaults))
        val multilingual = JSONObject().put("asrEngine", "local").put("asrLanguage", "ko,en")
        assertEquals("auto", NativeSpeechLanguage.source(multilingual))
        val hint = NativeHintStart("test", "en-US", "zh-CN", "ahead", true)
        val effective = hint.withPhoneLanguage(defaults).reply().getJSONObject("final_settings")
        assertEquals("ko-KR", effective.getString("src_lang"))
        assertEquals("ko-KR", effective.getString("dst_lang"))
        assertFalse(effective.has("source_language"))
    }

    @Test fun lovelyConnectionImportOnlyCreatesReviewedConnectionDraft() {
        val cfg = JSONObject().put(AiModelSelection.PROFILES, AiModelSelection.withProfile(JSONObject(), gpt))
            .put(AiModelSelection.KEY, gpt.id)
        val before = cfg.toString()
        fun raw(url: String, protocol: String = "chat_completions") = JSONObject()
            .put("apiProtocol", protocol).put("baseUrl", url).put("model", "model/A").put("apiKey", "example-secret")
            .put("customHeadersJson", "{}").put("enabled", true).put("systemPrompt", "untrusted")
            .put("enableMcpAndSkills", true).put("customSkillsJson", "[{}]").put("temperature", 0.7)
        val draft = AiModelSelection.importLovelyConnection(raw("https://example.test/").toString())
        assertEquals("https://example.test/v1", draft.address)
        assertEquals("model/A", draft.model)
        assertEquals(AiModelSelection.ApiProtocol.CHAT, draft.protocol)
        assertEquals(6, draft.ignoredCount)
        assertFalse(draft.toString().contains("example-secret"))
        assertEquals(before, cfg.toString())
        for ((url, expected) in listOf("https://example.test/v2/" to "https://example.test/v2",
            "https://example.test/v1beta/openai" to "https://example.test/v1beta/openai",
            "https://example.test/compatible-mode/v1" to "https://example.test/compatible-mode/v1",
            "https://example.test/v1/chat/completions" to "https://example.test/v1",
            "https://example.test/v1/responses" to "https://example.test/v1")) {
            val response = AiModelSelection.importLovelyConnection(raw(url, "responses").toString())
            assertEquals(expected, response.address)
            assertEquals(expected + "/responses", custom.copy(url = response.address, key = response.key,
                apiProtocol = response.protocol).requestUrl())
        }
        val local = raw("http://localhost:1234").put("apiKey","")
        assertEquals("http://localhost:1234/v1", AiModelSelection.importLovelyConnection(local.toString()).address)
        for (bad in listOf(raw("http://example.test"), raw("https://u@example.test/v1"),
            raw("https://example.test/v1?q=secret"), raw("https://example.test/v1#secret"),
            raw(""), raw("https://example.test","unknown"), raw("https://example.test").put("model","invalid model"),
            raw("https://example.test").put("apiKey", ""),
            raw("https://example.test").put("apiKey", "bad\nkey"),
            raw("https://example.test").put("customHeadersJson", """{"Authorization":"another-secret"}"""))) {
            val failure = runCatching { AiModelSelection.importLovelyConnection(bad.toString()) }.exceptionOrNull()
            assertNotNull(failure)
            assertFalse(failure!!.message.orEmpty().contains("example-secret"))
            assertFalse(failure.message.orEmpty().contains("another-secret"))
        }
        assertTrue(runCatching { AiModelSelection.importLovelyConnection("""{"baseUrl":"a","baseUrl":"b"}""") }.isFailure)
        assertTrue(runCatching { AiModelSelection.importLovelyConnection(" ".repeat(65537)) }.isFailure)
    }

    @Test fun explicitReasoningEffortBelongsOnlyToCurrentResponsesModel() {
        val base = custom.copy(apiProtocol = AiModelSelection.ApiProtocol.RESPONSES)
        val high = base.copy(reasoningEffort = AiModelSelection.ReasoningEffort.HIGH)
        val cfg = JSONObject().put(AiModelSelection.KEY, high.id)
        cfg.put(AiModelSelection.PROFILES, AiModelSelection.withProfile(cfg, high, listOf(high.model, "other")))
        assertEquals(high, AiModelSelection.direct(cfg))
        assertEquals(high, high.selectModel(high.model))
        val next = high.selectModel("other")
        assertEquals(AiModelSelection.ReasoningEffort.DEFAULT, next.reasoningEffort)
        cfg.put(AiModelSelection.PROFILES, AiModelSelection.withProfile(cfg, next))
        assertEquals(next, AiModelSelection.direct(cfg))
        assertEquals(listOf("other", high.model), AiModelSelection.savedModels(cfg, high.id))
        assertFalse(high.copy(apiProtocol = AiModelSelection.ApiProtocol.CHAT).configured)
        assertTrue(runCatching { AiModelSelection.withProfile(JSONObject(), high.copy(apiProtocol = AiModelSelection.ApiProtocol.CHAT)) }.isFailure)
        val invalid = high.json().put("reasoningEffort", "unrecognized")
        cfg.put(AiModelSelection.PROFILES, org.json.JSONArray().put(invalid).toString())
        assertNull(AiModelSelection.direct(cfg))
        cfg.put(AiModelSelection.PROFILES, org.json.JSONArray().put(base.json()).toString())
        assertEquals(AiModelSelection.ReasoningEffort.DEFAULT, AiModelSelection.direct(cfg)?.reasoningEffort)
    }

    @Test fun explicitlySelectedCoachModelStaysInsideSameConnectionAndOnlyLiveCoach() {
        val primary = custom.copy(apiProtocol = AiModelSelection.ApiProtocol.RESPONSES,
            reasoningEffort = AiModelSelection.ReasoningEffort.HIGH, replyCoachModel = "fast-model")
        val cfg = JSONObject().put(AiModelSelection.KEY, primary.id)
        cfg.put(AiModelSelection.PROFILES, AiModelSelection.withProfile(cfg, primary, listOf(primary.model, "fast-model")))
        assertEquals(primary, AiModelSelection.direct(cfg))
        val input = JSONObject().put("source", "REALTIME").put("realtimeHint", true).put("replyCoach", true)
            .put(ReplyCoachPolicy.CONTEXT_FIELD, "context")
        val resolved = AiModelSelection.forReplyCoach(primary, input, true, false, false)
        assertEquals("fast-model", resolved.model)
        assertEquals(primary.id, resolved.id)
        assertEquals(primary.requestUrl(), resolved.requestUrl())
        assertEquals(primary.key, resolved.key)
        assertEquals(primary.apiProtocol, resolved.apiProtocol)
        assertEquals(AiModelSelection.ReasoningEffort.DEFAULT, resolved.reasoningEffort)
        assertEquals("", resolved.replyCoachModel)
        for (invalid in listOf(JSONObject(input.toString()).put("purpose","explicit_question"),
            JSONObject(input.toString()).put("source","ALWAYS_ON"),
            JSONObject(input.toString()).put("replyCoach",false),
            JSONObject(input.toString()).put("backfill",true),
            JSONObject(input.toString()).put("streamHint",true),
            JSONObject(input.toString()).put("history",org.json.JSONArray()),
            JSONObject(input.toString()).put("references",org.json.JSONArray()))) {
            assertEquals(primary, AiModelSelection.forReplyCoach(primary, invalid, true, false, false))
        }
        assertEquals(primary, AiModelSelection.forReplyCoach(primary, input, false, false, false))
        assertEquals(primary, AiModelSelection.forReplyCoach(primary, input, true, true, false))
        assertEquals(primary, AiModelSelection.forReplyCoach(primary, input, true, false, true))
        assertEquals("", primary.selectModel("other").replyCoachModel)
        assertTrue(runCatching { AiModelSelection.withProfile(JSONObject(), primary, listOf(primary.model)) }.isFailure)
        assertFalse(primary.copy(id = AiModelSelection.CHATGPT_PLAN).validCoachModel)
        val old = primary.copy(replyCoachModel = "")
        assertEquals(old, AiModelSelection.forReplyCoach(old, input, true, false, false))
    }

}
