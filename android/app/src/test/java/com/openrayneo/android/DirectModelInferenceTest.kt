// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class DirectModelInferenceTest {
    @Test fun sendsOnlyToTheChosenModelAndReadsProviderReportedModel() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"model":"test-resolved-model","choices":[{"finish_reason":"stop","message":{"content":"answer"}}]}"""))
        val inference = DirectModelInference()
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc", "Local", server.url("/v1").toString(), "test-selected-model", "")
            val done = CountDownLatch(1)
            val answer = AtomicReference<DirectModelInference.Answer>()
            inference.submit("test-1", profile, "question", "instruction", JSONObject().put("code", "TEST"), null, { true }) {
                answer.set(it.getOrNull()); done.countDown()
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            val request = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("/v1/chat/completions", request.path)
            assertEquals("test-selected-model", JSONObject(request.body.readUtf8()).getString("model"))
            assertEquals("answer", answer.get()?.text)
            assertEquals("test-resolved-model", answer.get()?.reportedModel)
            val rejected = CountDownLatch(1)
            val failed = AtomicReference<Boolean>()
            inference.submit("test-2", profile, "stale", "", null, null, { false }) {
                failed.set(it.isFailure); rejected.countDown()
            }
            assertTrue(rejected.await(10, TimeUnit.SECONDS))
            assertEquals(true, failed.get())
            assertEquals(1, server.requestCount)
        } finally {
            inference.close()
            server.shutdown()
        }
    }

    @Test fun explicitToolProposalUsesActualExecutorAndReturnsObservedResult() {
        val server = MockWebServer()
        fun response(content: String) = MockResponse().setBody(JSONObject().put("model", "test-model").put("choices",
            org.json.JSONArray().put(JSONObject().put("finish_reason", "stop").put("message", JSONObject().put("content", content)))).toString())
        server.enqueue(response("""{"tool":"device_read","arguments":{}}"""))
        server.enqueue(response("""{"answer":"배터리 73%"}"""))
        val inference = DirectModelInference()
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc", "Local", server.url("/v1").toString(), "test-model", "")
            val done = CountDownLatch(1)
            val answer = AtomicReference<DirectModelInference.Answer>()
            val calls = java.util.concurrent.atomic.AtomicInteger()
            inference.submit("tool-1", profile, "안경 배터리 확인해줘", "", null, null, { true },
                toolExecutor = { name, args, allowed, completion ->
                    assertEquals("device_read", name); assertEquals(0, args.length()); assertTrue(allowed())
                    calls.incrementAndGet()
                    completion(Result.success(JSONObject().put("battery", 73)))
                    val cancel: () -> Unit = {}
                    cancel
                }) { answer.set(it.getOrNull()); done.countDown() }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertEquals(1, calls.get()); assertEquals("배터리 73%", answer.get()?.text)
            assertTrue(answer.get()?.usedTools == true)
            server.takeRequest(2, TimeUnit.SECONDS)
            val second = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
            assertTrue(second.contains("73"))
            assertTrue(runCatching { SelectedModelToolTransport.decode("""{"tool":"device_brightness","arguments":{"value":"17"}}""", "밝기 조절") }.isFailure)
            assertTrue(runCatching { SelectedModelToolTransport.decode("""{"tool":"record_query","arguments":{}}""", "질문") }.isFailure)
            assertTrue(runCatching { SelectedModelToolTransport.decode("""{"tool":"native_navigation_start","arguments":{"destination":"버거킹"}}""", "오늘 날씨") }.isFailure)
            assertNotNull(SelectedModelToolTransport.decode("""{"tool":"native_navigation_start","arguments":{"destination":"버거킹"}}""", "버거킹을 길 안내 해줘").call)
            assertEquals("그냥 답변", SelectedModelToolTransport.decode("그냥 답변", "질문").answer)
            assertTrue(runCatching { SelectedModelToolTransport.decode("""{"tool":"device_read","arguments":{}} {"answer":"other"}""", "안경 상태") }.isFailure)
            assertTrue(runCatching { SelectedModelToolTransport.decode("""{"tool":"todo_add","arguments":{"title":"x","request_id":"fake"}}""", "할 일") }.isFailure)
        } finally {
            inference.close()
            server.shutdown()
        }
    }

    @Test fun subscriptionRequestUsesSupportedStatelessStreamingContract() {
        val messages = org.json.JSONArray().put(JSONObject().put("role", "system").put("content", "instruction"))
            .put(JSONObject().put("role", "user").put("content", "question"))
        val body = SelectedModelTransport.subscriptionBody("account-model", messages)
        assertEquals("account-model", body.getString("model"))
        assertFalse(body.getBoolean("store"))
        assertTrue(body.getBoolean("stream"))
        assertEquals("developer", body.getJSONArray("input").getJSONObject(0).getString("role"))
        assertEquals(setOf("model", "input", "store", "stream"), body.keys().asSequence().toSet())
    }

    @Test fun subscriptionRequiresCompletedEventAndDoesNotReturnPartialOrQuotaFailure() {
        fun sse(vararg events: String) = okio.Buffer().writeUtf8(events.joinToString("") { "data: " + it + "\n\n" })
        val partial = """{"type":"response.output_text.delta","delta":"partial"}"""
        val complete = """{"type":"response.completed","response":{"status":"completed","model":"real-model","output":[{"type":"message","content":[{"type":"output_text","text":"actual answer"}]}]}}"""
        val answer = SelectedModelTransport.readSubscription(sse(partial, complete))
        assertEquals("actual answer", answer.text)
        assertEquals("real-model", answer.reportedModel)
        assertTrue(runCatching { SelectedModelTransport.readSubscription(sse(partial)) }.isFailure)
        val quota = """{"type":"response.failed","response":{"error":{"code":"subscription_sharing_usage_limit_exceeded"}}}"""
        val failed = runCatching { SelectedModelTransport.readSubscription(sse(partial, quota)) }.exceptionOrNull()
        assertTrue(failed?.message?.contains("한도") == true)
        val incomplete = """{"type":"response.incomplete","response":{"status":"incomplete"}}"""
        assertTrue(runCatching { SelectedModelTransport.readSubscription(sse(partial, incomplete)) }.isFailure)
    }

    @Test fun subscriptionCannotBeConfiguredWithAUserSuppliedKeyOrUnauthenticatedCatalog() {
        val profile = AiModelSelection.Profile(AiModelSelection.CHATGPT_PLAN, "ChatGPT 구독", AiModelSelection.GPT_URL, "unverified-model", "test-key")
        assertFalse(profile.configured)
        assertFalse(profile.copy(key = "").configured)
        assertTrue(runCatching { SelectedModelTransport.request(profile, org.json.JSONArray()) }.isFailure)
        assertTrue(runCatching { SelectedModelTransport.request(profile.copy(key = ""), org.json.JSONArray()) }.isFailure)
    }

    // ---- L1 router: a quota refusal moves the same turn, a tool effect never repeats

    /** Two connections the user saved, both free and routable in this test's own sheet. */
    private fun freeRouter(): Pair<RouterPort, List<AiModelSelection.Profile>> {
        fun profile(id: String, model: String, url: String) = AiModelSelection.Profile(id, model, url, model, "key")
        val a = profile("custom-aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", "model-a", "https://a.examplefree.com/v1")
        val b = profile("custom-bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb", "model-b", "https://b.examplefree.com/v1")
        val plan = ProviderPlan(1, cascade = false, quotaFailover = true, plans = mapOf(
            TaskClass.CONVERSATION to listOf(
                PlannedCandidate("a", "model-a", emptyList(), true, false, CapabilityRegistry.Status.ACTIVE, true, true),
                PlannedCandidate("b", "model-b", emptyList(), true, false, CapabilityRegistry.Status.ACTIVE, true, true)),
            TaskClass.TOOL_TASK to listOf(
                PlannedCandidate("a", "model-a", emptyList(), true, false, CapabilityRegistry.Status.ACTIVE, true, true),
                PlannedCandidate("b", "model-b", emptyList(), true, false, CapabilityRegistry.Status.ACTIVE, true, true))))
        val port = object : RouterPort {
            override fun plan() = plan
            override fun route(profile: AiModelSelection.Profile) = FreeModelAdmission.Route(
                if (profile.model == "model-a") "a" else "b", FreeModelAdmission.Kind.FREE,
                FreeModelAdmission.Limit(requestsPerMinute = 10), "테스트")
            override fun quota(providerId: String, modelId: String) = null
        }
        return port to listOf(a, b)
    }

    @Test fun aQuotaRefusalMovesTheSameTurnToTheNextFreeConnection() {
        // The existing no-context fallback stays available, including an empty
        // ordinary history. Prior dialogue must not be sent to another recipient.
        for (historyKey in listOf(null, "empty", "history", "previousExplicitTurns")) {
            val (port, profiles) = freeRouter()
            ModelRouter.usePortForTest(port)
            val limited = MockWebServer().apply { enqueue(MockResponse().setResponseCode(429)) }
            val free = MockWebServer().apply { enqueue(MockResponse().setBody(
                """{"model":"m","choices":[{"finish_reason":"stop","message":{"content":"두 번째 답"}}]}""")) }
            val inference = DirectModelInference()
            limited.start(); free.start()
            try {
                val prior = JSONObject().put("question", "이전 질문").put("answer", "이전 답변")
                val input = when (historyKey) {
                    null -> null
                    "empty" -> JSONObject().put("purpose", "explicit_question").put("history", org.json.JSONArray())
                    else -> JSONObject().put("purpose", if (historyKey == "previousExplicitTurns") "korean_wake" else "explicit_question")
                        .put(historyKey, org.json.JSONArray().put(prior))
                }
                val protected = historyKey == "history" || historyKey == "previousExplicitTurns"
                val done = CountDownLatch(1)
                val answer = AtomicReference<DirectModelInference.Answer>()
                val failure = AtomicReference<Throwable>()
                inference.submit("route-1", profiles[0].copy(url = limited.url("/v1").toString()), "질문", "", input, null, { true },
                    alternates = listOf(profiles[1].copy(url = free.url("/v1").toString()))) {
                    it.onSuccess { value -> answer.set(value) }.onFailure { error -> failure.set(error) }
                    done.countDown()
                }
                assertTrue("history=$historyKey", done.await(10, TimeUnit.SECONDS))
                assertEquals(1, limited.requestCount)
                if (protected) {
                    assertNull(answer.get())
                    assertTrue(failure.get()?.message.orEmpty().contains("HTTP 429"))
                    assertEquals("prior dialogue must not cross recipients: $historyKey", 0, free.requestCount)
                    val payload = receivedPayload(limited)
                    assertEquals("이전 질문", payload.getJSONArray(checkNotNull(historyKey)).getJSONObject(0).getString("question"))
                } else {
                    assertNull(failure.get())
                    assertEquals("두 번째 답", answer.get()?.text)
                    assertEquals(1, free.requestCount)
                    assertEquals("질문", receivedQuestion(limited))
                    assertEquals("질문", receivedQuestion(free))
                    assertTrue(answer.get()?.route.orEmpty().contains("QUOTA_FAILOVER"))
                    assertTrue(answer.get()?.route.orEmpty().contains("b:model-b"))
                }
            } finally {
                inference.close(); ModelRouter.usePortForTest(null); limited.shutdown(); free.shutdown()
            }
        }
    }

    @Test fun aPaymentRefusalIsNotReplacedByAnotherProvider() {
        val (port, profiles) = freeRouter()
        ModelRouter.usePortForTest(port)
        val limited = MockWebServer().apply { enqueue(MockResponse().setResponseCode(402)) }
        val free = MockWebServer().apply { enqueue(MockResponse().setBody(
            """{"model":"m","choices":[{"finish_reason":"stop","message":{"content":"no"}}]}""")) }
        val inference = DirectModelInference()
        limited.start(); free.start()
        try {
            val done = CountDownLatch(1)
            val failure = AtomicReference<Throwable>()
            inference.submit("route-2", profiles[0].copy(url = limited.url("/v1").toString()), "질문", "", null, null, { true },
                alternates = listOf(profiles[1].copy(url = free.url("/v1").toString()))) {
                it.onFailure { error -> failure.set(error) }
                done.countDown()
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertTrue(failure.get()?.message.orEmpty().contains("HTTP 402"))
            assertEquals(0, free.requestCount)
        } finally {
            inference.close(); ModelRouter.usePortForTest(null); limited.shutdown(); free.shutdown()
        }
    }

    @Test fun aQuotaRefusalAfterAToolRanDoesNotRepeatTheEffect() {
        val (port, profiles) = freeRouter()
        ModelRouter.usePortForTest(port)
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody(JSONObject().put("model", "m").put("choices",
            org.json.JSONArray().put(JSONObject().put("finish_reason", "stop")
                .put("message", JSONObject().put("content", """{"tool":"device_read","arguments":{}}""")))).toString()))
        server.enqueue(MockResponse().setResponseCode(429))
        val inference = DirectModelInference()
        server.start()
        try {
            val done = CountDownLatch(1)
            val calls = java.util.concurrent.atomic.AtomicInteger()
            val failure = AtomicReference<Throwable>()
            inference.submit("route-3", profiles[0].copy(url = server.url("/v1").toString()), "안경 상태 알려줘", "", null, null, { true },
                toolExecutor = { name, args, allowed, completion ->
                    calls.incrementAndGet()
                    completion(Result.success(JSONObject().put("battery", 73)))
                    val cancel: () -> Unit = {}
                    cancel
                },
                alternates = listOf(profiles[1])) {
                it.onFailure { error -> failure.set(error) }
                done.countDown()
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertEquals("the tool effect happens once", 1, calls.get())
            assertTrue(failure.get()?.message.orEmpty().contains("HTTP 429"))
        } finally {
            inference.close(); ModelRouter.usePortForTest(null); server.shutdown()
        }
    }

    private fun receivedQuestion(server: MockWebServer): String {
        val body = JSONObject(requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8())
        val messages = body.getJSONArray("messages")
        return messages.getJSONObject(messages.length() - 1).getString("content")
            .substringBefore("\n참고 데이터:")
    }

    // ---- B4: a write's id names the intent, so a re-plan of the same task is answered, not repeated

    @Test fun rePlanOfTheSameTaskHandsTheSameWriteIdToTheToolRunner() {
        val server = MockWebServer()
        fun toolCall(label: String) = MockResponse().setBody(JSONObject().put("model", "m").put("choices",
            org.json.JSONArray().put(JSONObject().put("finish_reason", "stop")
                .put("message", JSONObject().put("content",
                    """{"tool":"todo_add","arguments":{"title":"$label","important":false}}""")))).toString())
        fun answer(text: String) = MockResponse().setBody(JSONObject().put("model", "m").put("choices",
            org.json.JSONArray().put(JSONObject().put("finish_reason", "stop")
                .put("message", JSONObject().put("content", """{"answer":"$text"}""")))).toString())
        repeat(2) {
            server.enqueue(toolCall("우유 사기"))
            server.enqueue(answer("추가했습니다"))
        }
        val inference = DirectModelInference()
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc", "Local",
                server.url("/v1").toString(), "test-model", "")
            val ids = mutableListOf<String>()
            val executor: SelectedToolExecutor = { _, args, allowed, completion ->
                assertTrue(allowed())
                ids.add(args.getString("request_id"))
                completion(Result.success(JSONObject().put("persisted", true)))
                val cancel: () -> Unit = {}
                cancel
            }
            // The same user task, planned twice (a re-plan after the round came back empty).
            repeat(2) { attempt ->
                val done = CountDownLatch(1)
                inference.submit("turn-stable-0001", profile, "할 일에 우유 사기 추가해줘", "", null, null, { true },
                    toolExecutor = executor) { done.countDown() }
                assertTrue(done.await(10, TimeUnit.SECONDS))
                assertEquals("도구는 계획마다 한 번씩 실제 실행된다", attempt + 1, ids.size)
            }
            assertEquals(2, ids.size)
            assertEquals("같은 업무의 재계획은 같은 쓰기 ID여야 한다", ids[0], ids[1])
            assertEquals(64, ids[0].length)
        } finally {
            inference.close()
            server.shutdown()
        }
    }

    @Test fun aDifferentTaskKeepsTheSameWordingButGetsItsOwnWriteId() {
        val server = MockWebServer()
        fun toolCall() = MockResponse().setBody(JSONObject().put("model", "m").put("choices",
            org.json.JSONArray().put(JSONObject().put("finish_reason", "stop")
                .put("message", JSONObject().put("content",
                    """{"tool":"todo_add","arguments":{"title":"우유 사기","important":false}}""")))).toString())
        fun answer() = MockResponse().setBody(JSONObject().put("model", "m").put("choices",
            org.json.JSONArray().put(JSONObject().put("finish_reason", "stop")
                .put("message", JSONObject().put("content", """{"answer":"추가했습니다"}""")))).toString())
        repeat(2) {
            server.enqueue(toolCall())
            server.enqueue(answer())
        }
        val inference = DirectModelInference()
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc", "Local",
                server.url("/v1").toString(), "test-model", "")
            val ids = mutableListOf<String>()
            val executor: SelectedToolExecutor = { _, args, allowed, completion ->
                ids.add(args.getString("request_id"))
                completion(Result.success(JSONObject().put("persisted", true)))
                val cancel: () -> Unit = {}
                cancel
            }
            listOf("turn-today-0001", "turn-tomorrow-0002").forEach { taskId ->
                val done = CountDownLatch(1)
                inference.submit(taskId, profile, "할 일에 우유 사기 추가해줘", "", null, null, { true },
                    toolExecutor = executor) { done.countDown() }
                assertTrue(done.await(10, TimeUnit.SECONDS))
            }
            assertEquals(2, ids.size)
            assertNotEquals("다른 업무의 같은 말은 새 쓰기다", ids[0], ids[1])
        } finally {
            inference.close()
            server.shutdown()
        }
    }

    // ---- free input ceiling: the turn is fitted before it is sent

    private fun longTurn(index: Int) = JSONObject()
        .put("question", "질문$index " + "가나다라".repeat(60))
        .put("answer", "답변$index " + "라마바사".repeat(90))

    private fun history(vararg turns: Int) = JSONObject()
        .put("purpose", "explicit_question")
        .put("history", org.json.JSONArray(turns.map { longTurn(it) }))

    /** The payload the selected model actually received, after any trimming. */
    private fun receivedPayload(server: MockWebServer): JSONObject {
        val body = JSONObject(requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8())
        val messages = body.getJSONArray("messages")
        val content = messages.getJSONObject(messages.length() - 1).getString("content")
        return JSONObject(content.substringAfter("\n참고 데이터: "))
    }

    @Test fun aTurnThatWouldExceedTheFreeCeilingIsFittedBeforeItIsSent() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"model":"m","choices":[{"finish_reason":"stop","message":{"content":"답"}}]}"""))
        // The model accepts about 1,500 input tokens, which holds one of these four long turns.
        val inference = DirectModelInference(inputBudget = { _, _ -> 1_500 })
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc", "Local",
                server.url("/v1").toString(), "test-model", "")
            val done = CountDownLatch(1)
            val answer = AtomicReference<DirectModelInference.Answer>()
            val failure = AtomicReference<Throwable>()
            inference.submit("fit-1", profile, "지난 이야기 이어서 알려줘", "instruction", history(0, 1, 2, 3), null, { true }) {
                it.onSuccess { value -> answer.set(value) }.onFailure { error -> failure.set(error) }
                done.countDown()
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertNull(failure.get())
            val payload = receivedPayload(server)
            val sent = payload.getJSONArray("history")
            assertTrue("fewer than four turns must be sent", sent.length() < 4)
            assertTrue("the newest turn stays", sent.length() >= 1)
            assertEquals("the newest turn is the last of the original order",
                longTurn(3).getString("question"), sent.getJSONObject(sent.length() - 1).getString("question"))
            // What the model did not see is stated in the answer, not hidden.
            val text = requireNotNull(answer.get()).text
            assertTrue(text, text.endsWith("을 보내지 않았습니다"))
            assertTrue(text, text.contains("이전 대화"))
            val route = answer.get()!!.route.orEmpty()
            assertTrue(route, route.contains("context=history-"))
        } finally {
            inference.close()
            server.shutdown()
        }
    }

    @Test fun aRequestThatCannotFitEvenTrimmedIsRefusedWithoutSpendingTheFreeBucket() {
        val server = MockWebServer()
        val inference = DirectModelInference(inputBudget = { _, _ -> 20 })
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc", "Local",
                server.url("/v1").toString(), "test-model", "")
            val done = CountDownLatch(1)
            val failure = AtomicReference<Throwable>()
            inference.submit("fit-2", profile, "아주 긴 문장", "instruction", history(0, 1), null, { true }) {
                it.onFailure { error -> failure.set(error) }
                done.countDown()
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertTrue(failure.get()?.message.orEmpty().contains("문맥 한도"))
            assertEquals("nothing may be sent when it cannot fit", 0, server.requestCount)
        } finally {
            inference.close()
            server.shutdown()
        }
    }

    @Test fun anEndpointOutsideTheFreePolicyKeepsItsWholeContext() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"model":"m","choices":[{"finish_reason":"stop","message":{"content":"답"}}]}"""))
        // Default seam: this profile is a loopback endpoint, so the free policy does not manage it.
        val inference = DirectModelInference()
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc", "Local",
                server.url("/v1").toString(), "test-model", "")
            val done = CountDownLatch(1)
            val answer = AtomicReference<DirectModelInference.Answer>()
            inference.submit("fit-3", profile, "질문", "instruction", history(0, 1, 2, 3), null, { true }) {
                it.onSuccess { value -> answer.set(value) }
                done.countDown()
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertEquals(4, receivedPayload(server).getJSONArray("history").length())
            assertFalse(answer.get()!!.text.contains("보내지 않았습니다"))
            assertTrue(answer.get()!!.route.orEmpty().contains("context=full"))
        } finally {
            inference.close()
            server.shutdown()
        }
    }

    // ---- a proposal the app refuses is corrected or asked about, never shown as the user's answer

    private fun modelReply(content: String) = MockResponse().setBody(JSONObject().put("model", "test-model").put("choices",
        org.json.JSONArray().put(JSONObject().put("finish_reason", "stop")
            .put("message", JSONObject().put("content", content)))).toString())

    private fun submitProposal(server: MockWebServer, question: String, id: String,
                               calls: java.util.concurrent.atomic.AtomicInteger): Pair<DirectModelInference.Answer?, Throwable?> {
        val inference = DirectModelInference()
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc", "Local",
                server.url("/v1").toString(), "test-model", "")
            val done = CountDownLatch(1)
            val answer = AtomicReference<DirectModelInference.Answer>()
            val failure = AtomicReference<Throwable>()
            inference.submit(id, profile, question, "", null, null, { true },
                toolExecutor = { _, _, _, completion ->
                    calls.incrementAndGet()
                    completion(Result.success(JSONObject().put("status", "실행되면 안 됨")))
                    val cancel: () -> Unit = {}
                    cancel
                }) {
                it.onSuccess { value -> answer.set(value) }.onFailure { error -> failure.set(error) }
                done.countDown()
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            return answer.get() to failure.get()
        } finally {
            inference.close()
        }
    }

    @Test fun aRejectedNavigationProposalBecomesAConfirmationQuestionInsteadOfAnError() {
        // A misheard place must never start navigation, and it must not dead-end in a validation
        // string either: the model gets the app's refusal and asks the user. Measured on the
        // previous behaviour: one request, no question, IllegalArgumentException to the user.
        val server = MockWebServer()
        server.enqueue(modelReply("""{"tool":"native_navigation_start","arguments":{"destination":"버거킹 청라점"}}"""))
        server.enqueue(modelReply("""{"answer":"혹시 버거킹 청라점 말씀하신 건가요? 그곳으로 도보 안내를 시작할까요?"}"""))
        try {
            val calls = java.util.concurrent.atomic.AtomicInteger()
            val (answer, failure) = submitProposal(server, "어거킹총아점으로 길 안내해줘", "reject-1", calls)
            assertNull("a refused proposal must not reach the user as an error", failure)
            assertEquals("no tool may run for a destination the utterance never stated", 0, calls.get())
            val text = requireNotNull(answer).text
            assertTrue(text, text.contains("혹시 버거킹 청라점"))
            assertTrue(text, text.contains("시작되지 않았습니다"))
            assertEquals("the turn continues with one more model round", 2, server.requestCount)
            server.takeRequest(2, TimeUnit.SECONDS)
            val second = JSONObject(requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8())
            val messages = second.getJSONArray("messages")
            val refusal = messages.getJSONObject(messages.length() - 1).getString("content")
            assertTrue(refusal, refusal.contains("도구 검증 거부 안내"))
            assertTrue(refusal, refusal.contains("navigation_destination"))
            assertEquals("the user's utterance is still the question, not the model's guess",
                "어거킹총아점으로 길 안내해줘",
                messages.getJSONObject(1).getString("content").substringBefore("\n참고 데이터:"))
            assertTrue(answer.route.orEmpty().contains("rejected=navigation_destination"))
        } finally {
            server.shutdown()
        }
    }

    // ---- rounds after the first are fitted to the ceiling they are actually sent under

    /**
     * The first round exactly as the app builds it, charged by the same estimator the request
     * uses. Rounds after this one add a widened schema, a refusal or a tool result, so a budget
     * this close to it holds the whole first round and nothing more.
     */
    private fun firstRoundTokens(question: String, text: String, payload: JSONObject): Int {
        val system = "" + "\n" + SelectedModelToolTransport.instruction(ToolCatalogIndex.plan(question).names)
        val messages = org.json.JSONArray()
            .put(JSONObject().put("role", "system").put("content", system))
            .put(JSONObject().put("role", "user").put("content", text + "\n\uCC38\uACE0 \uB370\uC774\uD130: " + payload))
        return SelectedModelTransport.estimate(messages)
    }

    private fun tightBudget(question: String, text: String, payload: JSONObject) =
        firstRoundTokens(question, text, payload) + 100

    private class ToolTurnResult(val answer: DirectModelInference.Answer?, val failure: Throwable?)

    private fun toolTurn(server: MockWebServer, id: String, text: String, payload: JSONObject, budget: Int,
                         executor: SelectedToolExecutor): ToolTurnResult {
        val inference = DirectModelInference(inputBudget = { _, _ -> budget })
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc", "Local",
                server.url("/v1").toString(), "test-model", "")
            val done = CountDownLatch(1)
            val answer = AtomicReference<DirectModelInference.Answer>()
            val failure = AtomicReference<Throwable>()
            inference.submit(id, profile, text, "", payload, null, { true }, toolExecutor = executor) {
                it.onSuccess { value -> answer.set(value) }.onFailure { error -> failure.set(error) }
                done.countDown()
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            return ToolTurnResult(answer.get(), failure.get())
        } finally {
            inference.close()
        }
    }

    /** One request the app actually sent: its system prefix and `messages[1]`'s payload. */
    private class Sent(val system: String, val payload: JSONObject, val messages: Int)

    private fun sent(server: MockWebServer): Sent {
        val body = JSONObject(requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8())
        val messages = body.getJSONArray("messages")
        return Sent(messages.getJSONObject(0).getString("content"),
            JSONObject(messages.getJSONObject(1).getString("content").substringAfter("\n\uCC38\uACE0 \uB370\uC774\uD130: ")),
            messages.length())
    }

    private fun reply(text: String): SelectedToolExecutor = { _, _, _, completion ->
        completion(Result.success(JSONObject().put("result", text)))
        val cancel: () -> Unit = {}
        cancel
    }

    @Test fun aToolResultThatWouldOverflowTheSecondRoundShrinksOnlyTheReferenceHistory() {
        // Measured on the previous behaviour: the second round carries the very same reference
        // history plus the tool result, goes past the free ceiling, and the turn ends with the
        // provider's size refusal instead of an answer.
        val question = "\uC548\uACBD \uBC30\uD130\uB9AC \uD655\uC778\uD574\uC918"
        val payload = history(0, 1, 2, 3)
        val server = MockWebServer()
        server.enqueue(modelReply("""{"tool":"device_read","arguments":{}}"""))
        server.enqueue(modelReply("""{"answer":"\uBC30\uD130\uB9AC\uB294 73%\uC785\uB2C8\uB2E4"}"""))
        try {
            val result = toolTurn(server, "rounds-1", question, payload,
                tightBudget(question, question, payload), reply("\uD655\uC778".repeat(200)))
            assertNull("a fitted second round must answer, not fail", result.failure)
            val answer = requireNotNull(result.answer)
            assertEquals("\uBC30\uD130\uB9AC\uB294 73%\uC785\uB2C8\uB2E4", answer.text.substringBefore("\n\u00B7 "))
            assertEquals("the first round is sent whole", 4, sent(server).payload.getJSONArray("history").length())
            val second = sent(server).payload
            assertEquals("one old turn is what the free ceiling costs", 3, second.getJSONArray("history").length())
            assertEquals("the newest turn stays", longTurn(3).getString("question"),
                second.getJSONArray("history").getJSONObject(2).getString("question"))
            assertTrue(answer.text, answer.text.contains("\uCC38\uACE0: \uBB34\uB8CC \uBAA8\uB378 \uD55C\uB3C4\uC5D0 \uB9DE\uCDB0 \uC774\uC804 \uB300\uD654 1\uD134\uC744 \uBCF4\uB0B4\uC9C0 \uC54A\uC558\uC2B5\uB2C8\uB2E4"))
            assertTrue(answer.route.orEmpty(), answer.route.orEmpty().contains("context=history-1"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun aWidenedToolSchemaIsFittedBeforeTheRepeatedRound() {
        // "그거 해줘" recalls no group, so the plan is the read-only core and the proposed
        // brightness tool is outside it: the app widens the plan once and repeats the round with a
        // longer system prefix. That growth alone must not cost the answer.
        val question = "\uADF8\uAC70 \uD574\uC918"
        val payload = history(0, 1, 2, 3)
        val server = MockWebServer()
        server.enqueue(modelReply("""{"tool":"device_brightness","arguments":{"value":17}}"""))
        server.enqueue(modelReply("""{"answer":"\uBC1D\uAE30\uB97C \uC62C\uB838\uC2B5\uB2C8\uB2E4"}"""))
        try {
            val result = toolTurn(server, "rounds-2", question, payload,
                tightBudget(question, question, payload), reply("\uBC1D\uAE30 17"))
            assertNull(result.failure)
            val answer = requireNotNull(result.answer)
            val first = sent(server)
            assertEquals(4, first.payload.getJSONArray("history").length())
            val repeated = sent(server)
            assertTrue("the repair really widened the plan", repeated.system.contains("device_brightness"))
            assertEquals(3, repeated.payload.getJSONArray("history").length())
            assertTrue(answer.text, answer.text.contains("\uC774\uC804 \uB300\uD654 1\uD134"))
            assertTrue(answer.route.orEmpty(), answer.route.orEmpty().contains("context=history-1"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun aRefusedProposalCorrectionRoundIsFittedWithoutDroppingTheRefusal() {
        val question = "\uC5B4\uAC70\uD0B9\uCD1D\uC544\uC810\uC73C\uB85C \uAE38 \uC548\uB0B4\uD574\uC918"
        val payload = history(0, 1, 2, 3)
        val server = MockWebServer()
        server.enqueue(modelReply("""{"tool":"native_navigation_start","arguments":{"destination":"\uBC84\uAC70\uD0B9 \uCCAD\uB77C\uC810"}}"""))
        server.enqueue(modelReply("""{"answer":"\uD639\uC2DC \uBC84\uAC70\uD0B9 \uCCAD\uB77C\uC810 \uB9D0\uC500\uD558\uC2E0 \uAC74\uAC00\uC694? \uADF8\uACF3\uC73C\uB85C \uB3C4\uBCF4 \uC548\uB0B4\uB97C \uC2DC\uC791\uD560\uAE4C\uC694?"}"""))
        try {
            val result = toolTurn(server, "rounds-3", question, payload,
                tightBudget(question, question, payload), reply("\uC2E4\uD589\uB418\uBA74 \uC548 \uB428"))
            assertNull(result.failure)
            val answer = requireNotNull(result.answer)
            val first = sent(server)
            assertEquals(4, first.payload.getJSONArray("history").length())
            val corrected = sent(server)
            assertEquals(3, corrected.payload.getJSONArray("history").length())
            assertEquals("the refusal round keeps the correction message", 4, corrected.messages)
            assertTrue(answer.text, answer.text.contains("\uC2DC\uC791\uB418\uC9C0 \uC54A\uC558\uC2B5\uB2C8\uB2E4"))
            assertTrue(answer.text, answer.text.contains("\uC774\uC804 \uB300\uD654 1\uD134"))
            assertTrue(answer.route.orEmpty(), answer.route.orEmpty().contains("rejected=navigation_destination"))
            assertTrue(answer.route.orEmpty(), answer.route.orEmpty().contains("context=history-1"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun aTurnThatCannotFitEvenWithoutAnyReferenceDataFailsBeforeTheSecondRequest() {
        // The receipt of the call is never cut, so a result whose own error text is larger than
        // the free ceiling cannot be made to fit: dropping every reducible part and shortening
        // every reducible text cannot help, so nothing may be sent. A refused request would spend
        // the free bucket and narrow that model's learned ceiling.
        val question = "\uC548\uACBD \uBC30\uD130\uB9AC \uD655\uC778\uD574\uC918"
        val payload = history(0, 1, 2, 3).put("previousExplicitTurns", org.json.JSONArray(listOf(0, 1).map {
            JSONObject().put("question", longTurn(it).getString("question"))
                .put("answer", longTurn(it).getString("answer"))
        }))
        val server = MockWebServer()
        server.enqueue(modelReply("""{"tool":"device_read","arguments":{}}"""))
        // What the provider answers if this round is sent at all.
        server.enqueue(MockResponse().setResponseCode(413))
        try {
            val result = toolTurn(server, "rounds-4", question, payload,
                tightBudget(question, question, payload),
                replyObject(JSONObject().put("isError", true).put("message", "\uAE30\uB85D".repeat(5_000))))
            assertNull("no answer can be produced without sending a request", result.answer)
            assertEquals("the oversized round must not be charged to the free bucket", 1, server.requestCount)
            val text = requireNotNull(result.failure).message.orEmpty()
            assertTrue(text, text.contains("\uBB38\uB9E5 \uD55C\uB3C4"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun theNoticeCountsEveryTurnDroppedAcrossAllRounds() {
        // Two tool rounds: the first result costs one old turn, the second one costs more. The
        // answer must name the turn's total, not just the last round's.
        val question = "\uC548\uACBD \uC0C1\uD0DC \uC54C\uB824\uC918"
        val payload = history(0, 1, 2, 3)
        val server = MockWebServer()
        server.enqueue(modelReply("""{"tool":"device_read","arguments":{}}"""))
        server.enqueue(modelReply("""{"tool":"device_read","arguments":{}}"""))
        server.enqueue(modelReply("""{"answer":"\uC548\uACBD\uC740 \uC815\uC0C1\uC785\uB2C8\uB2E4"}"""))
        try {
            val results = mutableListOf<String>()
            val executor: SelectedToolExecutor = { _, _, _, completion ->
                results.add("\uD655\uC778".repeat(if (results.isEmpty()) 200 else 250))
                completion(Result.success(JSONObject().put("detail", results.last())))
                val cancel: () -> Unit = {}
                cancel
            }
            val result = toolTurn(server, "rounds-5", question, payload,
                tightBudget(question, question, payload), executor)
            assertNull(result.failure)
            val answer = requireNotNull(result.answer)
            assertEquals(4, sent(server).payload.getJSONArray("history").length())
            val firstDrop = sent(server).payload.getJSONArray("history").length()
            val sent = sent(server).payload.getJSONArray("history").length()
            assertEquals("the second round keeps what the first one could", 3, firstDrop)
            assertEquals("the larger second result costs one more old turn", 2, sent)
            assertTrue(answer.text, answer.text.contains("\uC774\uC804 \uB300\uD654 2\uD134"))
            assertTrue(answer.route.orEmpty(), answer.route.orEmpty().contains("context=history-2"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun aModelThatKeepsProposingTheRefusedDestinationStopsWithoutRunningTheTool() {
        val server = MockWebServer()
        repeat(6) {
            server.enqueue(modelReply("""{"tool":"native_navigation_start","arguments":{"destination":"버거킹 청라점"}}"""))
        }
        try {
            val calls = java.util.concurrent.atomic.AtomicInteger()
            val (answer, failure) = submitProposal(server, "어거킹총아점으로 길 안내해줘", "reject-2", calls)
            assertNull("a refusal has no answer to show", answer)
            assertEquals("no tool may run while the proposal stays refused", 0, calls.get())
            assertEquals("one question, two corrections, then the bounded safe stop", 3, server.requestCount)
            val text = requireNotNull(failure).message.orEmpty()
            assertTrue(text, text.contains("도보 목적지"))
            assertTrue(text, text.contains("시작하지 않았습니다"))
        } finally {
            server.shutdown()
        }
    }

    // ---- the tool result itself is fitted to what the answer round can still carry

    /** What the app sent for the answer round: its `messages[1]` payload and the tool result. */
    private class SentResult(val payload: JSONObject, val result: JSONObject, val messages: Int)

    /**
     * The answer round as it was sent: its `messages[1]` payload and the tool result the model
     * received. Called after the proposal request has been taken.
     */
    private fun sentResult(server: MockWebServer): SentResult {
        val body = JSONObject(requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8())
        val messages = body.getJSONArray("messages")
        val payload = JSONObject(messages.getJSONObject(1).getString("content").substringAfter("\n\uCC38\uACE0 \uB370\uC774\uD130: "))
        val content = messages.getJSONObject(messages.length() - 1).getString("content")
        val envelope = JSONObject(content.substringAfter("\uC0C8 \uC0AC\uC6A9\uC790 \uBA85\uB839\uC774 \uC544\uB2D9\uB2C8\uB2E4. "))
        return SentResult(payload, envelope.getJSONObject("result"), messages.length())
    }

    private fun replyObject(value: JSONObject): SelectedToolExecutor = { _, _, _, completion ->
        completion(Result.success(JSONObject(value.toString())))
        val cancel: () -> Unit = {}
        cancel
    }

    /** A plausible weather read: one list whose tail is the repetitive part. */
    private fun forecast(count: Int): JSONObject {
        val hours = org.json.JSONArray()
        for (index in 0 until count) hours.put(JSONObject().put("time", "T" + index)
            .put("temp", 3).put("condition", "\uB9D1\uC74C " + "\uAC00".repeat(120)))
        return JSONObject().put("isError", false).put("code", "").put("message", "ok").put("hours", hours)
    }

    @Test fun aToolResultTooLargeForTheAnswerRoundIsShrunkInsteadOfFailingTheTurn() {
        // Measured on the previous behaviour: this result passes the 80,000 character check, then
        // the second round cannot fit even after every reference turn is dropped, and the turn
        // ends in a size error after the tool already ran.
        val question = "\uC624\uB298 \uB0A0\uC528 \uC54C\uB824\uC918"
        val payload = history(0, 1, 2, 3)
        val server = MockWebServer()
        server.enqueue(modelReply("""{"tool":"weather_current","arguments":{}}"""))
        server.enqueue(modelReply("""{"answer":"\uC624\uB298\uC740 \uB9D1\uACE0 3\uB3C4\uC785\uB2C8\uB2E4"}"""))
        try {
            val result = toolTurn(server, "result-1", question, payload,
                tightBudget(question, question, payload), replyObject(forecast(200)))
            assertNull("a reduced result must still produce an answer", result.failure)
            val answer = requireNotNull(result.answer)
            assertEquals("\uC624\uB298\uC740 \uB9D1\uACE0 3\uB3C4\uC785\uB2C8\uB2E4", answer.text.substringBefore("\n\u00B7 "))
            assertEquals("the first round keeps the whole reference payload", 4, sent(server).payload.getJSONArray("history").length())
            val round2 = sentResult(server)
            val kept = round2.result.getJSONArray("hours")
            assertTrue("some but not all hours are sent", kept.length() in 1 until 200)
            assertEquals("the head of the list is what was kept", "T0", kept.getJSONObject(0).getString("time"))
            assertTrue(round2.result.getBoolean("truncated"))
            val meta = round2.result.getJSONObject("truncation").getJSONObject("hours")
            assertEquals(kept.length(), meta.getInt("keptCount"))
            assertEquals(200, meta.getInt("totalCount"))
            assertEquals("the call's own receipt is untouched", false, round2.result.getBoolean("isError"))
            assertEquals("ok", round2.result.getString("message"))
            assertTrue(answer.text, answer.text.contains("\uB3C4\uAD6C \uACB0\uACFC\uB97C \uC904\uC5EC \uBCF4\uB0C8\uC2B5\uB2C8\uB2E4"))
            assertTrue(answer.text, answer.text.contains("hours " + kept.length() + "/200\uAC74"))
            assertTrue(answer.route.orEmpty(), answer.route.orEmpty().contains("result=hours-" + kept.length() + "/200"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun aLongTextInsideTheResultIsAbbreviatedAndItsIdentifiersSurvive() {
        val question = "\uC624\uB298 \uB0A0\uC528 \uC54C\uB824\uC918"
        val payload = history(0, 1, 2, 3)
        val server = MockWebServer()
        server.enqueue(modelReply("""{"tool":"weather_current","arguments":{}}"""))
        server.enqueue(modelReply("""{"answer":"\uB9D1\uC74C"}"""))
        try {
            val hours = org.json.JSONArray()
                .put(JSONObject().put("time", "09:00").put("id", "h-9").put("status", "forecast")
                    .put("detail", "\uB098".repeat(20_000)))
                .put(JSONObject().put("time", "10:00").put("id", "h-10").put("status", "forecast")
                    .put("detail", "\uB098".repeat(20_000)))
            val value = JSONObject().put("isError", false).put("code", "").put("message", "ok").put("hours", hours)
            val result = toolTurn(server, "result-2", question, payload,
                tightBudget(question, question, payload), replyObject(value))
            assertNull(result.failure)
            sent(server)
            val round2 = sentResult(server)
            val kept = round2.result.getJSONArray("hours")
            assertEquals("both hours stay: their text is what gives way", 2, kept.length())
            assertEquals("h-9", kept.getJSONObject(0).getString("id"))
            assertEquals("forecast", kept.getJSONObject(0).getString("status"))
            val detail = kept.getJSONObject(0).getString("detail")
            assertTrue("the beginning is kept and the cut is marked", detail.startsWith("\uB098") && detail.endsWith("\u2026"))
            assertTrue(detail.length < 20_000)
            assertEquals(2, round2.result.getJSONObject("truncation").getInt("abbreviated"))
            assertEquals("ok", round2.result.getString("message"))
            assertTrue(requireNotNull(result.answer).route.orEmpty().contains("abbr-2"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun aSmallToolResultIsSentExactlyAsTheToolReturnedIt() {
        val question = "\uC548\uACBD \uBC30\uD130\uB9AC \uD655\uC778\uD574\uC918"
        val payload = history(0, 1, 2, 3)
        val server = MockWebServer()
        server.enqueue(modelReply("""{"tool":"device_read","arguments":{}}"""))
        server.enqueue(modelReply("""{"answer":"\uBC30\uD130\uB9AC\uB294 73%\uC785\uB2C8\uB2E4"}"""))
        try {
            val value = JSONObject().put("battery", 73).put("charging", false)
            val result = toolTurn(server, "result-4", question, payload,
                tightBudget(question, question, payload), replyObject(value))
            assertNull(result.failure)
            sent(server)
            val round2 = sentResult(server)
            assertEquals(73, round2.result.getInt("battery"))
            assertFalse(round2.result.has("truncated"))
            assertFalse(requireNotNull(result.answer).route.orEmpty().contains("result="))
        } finally {
            server.shutdown()
        }
    }

    // ---- a free failover target is measured against its own ceiling, not the first one

    /** Three saved free connections in router order; model-b publishes the smallest ceiling. */
    private fun freeRouter3(): Pair<RouterPort, List<AiModelSelection.Profile>> {
        fun profile(id: String, model: String) =
            AiModelSelection.Profile(id, model, "https://$model.examplefree.com/v1", model, "key")
        val profiles = listOf(
            profile("custom-aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", "model-a"),
            profile("custom-bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb", "model-b"),
            profile("custom-cccccccc-cccc-cccc-cccc-cccccccccccc", "model-c"))
        fun planned() = listOf(
            PlannedCandidate("a", "model-a", emptyList(), true, false, CapabilityRegistry.Status.ACTIVE, true, true),
            PlannedCandidate("b", "model-b", emptyList(), true, false, CapabilityRegistry.Status.ACTIVE, true, true),
            PlannedCandidate("c", "model-c", emptyList(), true, false, CapabilityRegistry.Status.ACTIVE, true, true))
        val plan = ProviderPlan(1, cascade = false, quotaFailover = true,
            plans = listOf(TaskClass.CONVERSATION, TaskClass.LONG_TEXT, TaskClass.TOOL_TASK)
                .associateWith { planned() })
        val port = object : RouterPort {
            override fun plan() = plan
            override fun route(profile: AiModelSelection.Profile) = FreeModelAdmission.Route(
                profile.model.substringAfter('-'), FreeModelAdmission.Kind.FREE,
                FreeModelAdmission.Limit(requestsPerMinute = 10), "테스트")
            override fun quota(providerId: String, modelId: String) = null
        }
        return port to profiles
    }

    private class RoutedResult(val answer: DirectModelInference.Answer?, val failure: Throwable?)

    private fun textReply(text: String) = MockResponse().setBody(JSONObject().put("model", "m")
        .put("choices", org.json.JSONArray().put(JSONObject().put("finish_reason", "stop")
            .put("message", JSONObject().put("content", text)))).toString())

    /** Submits from `model-a`; only the models that have a server here are saved alternates. */
    private fun submitFailover(id: String, question: String, payload: JSONObject?, servers: Map<String, MockWebServer>,
                               budgets: Map<String, Int>, executor: SelectedToolExecutor? = null): RoutedResult {
        val (port, profiles) = freeRouter3()
        ModelRouter.usePortForTest(port)
        val inference = DirectModelInference(inputBudget = { candidate, _ -> budgets.getValue(candidate.model) })
        try {
            val alternates = profiles.filter { it.model != "model-a" && it.model in servers }
                .map { it.copy(url = servers.getValue(it.model).url("/v1").toString()) }
            val done = CountDownLatch(1)
            val answer = AtomicReference<DirectModelInference.Answer>()
            val failure = AtomicReference<Throwable>()
            inference.submit(id, profiles[0].copy(url = servers.getValue("model-a").url("/v1").toString()),
                question, "", payload, null, { true }, toolExecutor = executor, alternates = alternates) {
                it.onSuccess { value -> answer.set(value) }.onFailure { error -> failure.set(error) }
                done.countDown()
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            return RoutedResult(answer.get(), failure.get())
        } finally {
            inference.close()
            ModelRouter.usePortForTest(null)
        }
    }

    /** The tokens of one request the app actually sent, as the free policy charges them. */
    private fun tokensSent(server: MockWebServer): Int {
        val body = JSONObject(requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8())
        return SelectedModelTransport.estimate(body.getJSONArray("messages"))
    }

    @Test fun aSmallerAlternateIsChargedItsOwnCeilingAndTheRouteRecordsWhatItSaw() {
        // model-b publishes a ceiling smaller than model-a's. The turn still fits it, so it is
        // sent there and the route and notice describe that model's own fit.
        val a = MockWebServer().apply { enqueue(MockResponse().setResponseCode(429)) }
        val b = MockWebServer().apply { enqueue(textReply("둘째 답")) }
        val payload = JSONObject().put("purpose", "explicit_question").put("voiceContext", "가".repeat(2_000))
        a.start(); b.start()
        try {
            val result = submitFailover("failover-1", "질문", payload, mapOf("model-a" to a, "model-b" to b),
                mapOf("model-a" to 4_000, "model-b" to 3_000))
            assertNull(result.failure)
            val answer = requireNotNull(result.answer)
            assertEquals("둘째 답", answer.text)
            val route = answer.route.orEmpty()
            assertTrue(route, route.contains("QUOTA_FAILOVER"))
            assertTrue(route, route.contains("b:model-b"))
            assertTrue(route, route.contains("context=full"))
            assertTrue("the turn was sent inside the second model's own ceiling", tokensSent(b) <= 3_000)
        } finally {
            a.shutdown(); b.shutdown()
        }
    }

    @Test fun anAlternateWhoseTurnCannotFitIsSkippedWithoutSendingItAndTheNextOneAnswers() {
        // The turn has no reducible part left for model-b's ceiling. Sending it anyway is what a
        // provider answers with 413 (not a quota failure), which ends the whole turn and narrows
        // model-b's learned ceiling. The candidate must be skipped by size alone.
        val a = MockWebServer().apply { enqueue(MockResponse().setResponseCode(429)) }
        val b = MockWebServer().apply { enqueue(MockResponse().setResponseCode(413)) }
        val c = MockWebServer().apply { enqueue(textReply("셋째 답")) }
        val payload = JSONObject().put("purpose", "explicit_question").put("voiceContext", "가".repeat(2_000))
        a.start(); b.start(); c.start()
        try {
            val result = submitFailover("failover-2", "질문", payload,
                mapOf("model-a" to a, "model-b" to b, "model-c" to c),
                mapOf("model-a" to 4_000, "model-b" to 1_000, "model-c" to 4_000))
            assertNull(result.failure)
            val answer = requireNotNull(result.answer)
            assertEquals("셋째 답", answer.text)
            assertEquals("a candidate is never asked a request it can only refuse", 0, b.requestCount)
            assertEquals(1, c.requestCount)
            val route = answer.route.orEmpty()
            assertTrue(route, route.contains("c:model-c"))
            assertTrue(route, route.contains("context=full"))
            assertFalse("nothing was given up, so nothing is announced", answer.text.contains("참고:"))
            assertTrue("the turn was sent inside the answering model's ceiling", tokensSent(c) <= 4_000)
        } finally {
            a.shutdown(); b.shutdown(); c.shutdown()
        }
    }

    @Test fun aTurnThatNoAlternateCanHoldKeepsTheQuotaRefusalWithoutChargingAnyOfThem() {
        val a = MockWebServer().apply { enqueue(MockResponse().setResponseCode(429)) }
        val b = MockWebServer().apply { enqueue(MockResponse().setResponseCode(413)) }
        val payload = JSONObject().put("purpose", "explicit_question").put("voiceContext", "가".repeat(2_000))
        a.start(); b.start()
        try {
            val result = submitFailover("failover-3", "질문", payload, mapOf("model-a" to a, "model-b" to b),
                mapOf("model-a" to 4_000, "model-b" to 1_000))
            assertNull("no candidate can carry the turn, so there is no answer", result.answer)
            val text = requireNotNull(result.failure).message.orEmpty()
            assertTrue(text, text.contains("HTTP 429"))
            assertEquals("the smaller model is not charged for a refusal it never made", 0, b.requestCount)
        } finally {
            a.shutdown(); b.shutdown()
        }
    }

    @Test fun aToolTurnMovedToASmallerAlternateKeepsEveryRoundInThatCeiling() {
        // The first round moves to model-b, whose ceiling is far below model-a's. The tool round
        // and the answer round must both stay inside that ceiling, and the route records the
        // model that actually answered.
        val a = MockWebServer().apply { enqueue(MockResponse().setResponseCode(429)) }
        val b = MockWebServer()
        b.enqueue(modelReply("""{"tool":"device_read","arguments":{}}"""))
        b.enqueue(modelReply("""{"answer":"배터리는 73%입니다"}"""))
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val executor: SelectedToolExecutor = { _, _, _, completion ->
            calls.incrementAndGet()
            completion(Result.success(JSONObject().put("battery", 73)))
            val cancel: () -> Unit = {}
            cancel
        }
        a.start(); b.start()
        try {
            val result = submitFailover("failover-4", "안경 배터리 확인해줘",
                JSONObject().put("purpose", "explicit_question"),
                mapOf("model-a" to a, "model-b" to b), mapOf("model-a" to 20_000, "model-b" to 3_000), executor)
            assertNull(result.failure)
            val answer = requireNotNull(result.answer)
            assertEquals(1, calls.get())
            assertEquals(2, b.requestCount)
            assertEquals("배터리는 73%입니다", answer.text.substringBefore("\n· "))
            assertTrue(answer.usedTools)
            val route = answer.route.orEmpty()
            assertTrue(route, route.contains("b:model-b"))
            assertTrue(route, route.contains("context=full"))
            repeat(2) {
                assertTrue("every round stays inside the ceiling of the model it is sent to",
                    tokensSent(b) <= 3_000)
            }
        } finally {
            a.shutdown(); b.shutdown()
        }
    }

    @Test fun aToolTurnSkipsAnAlternateThatCannotHoldItsFirstRound() {
        val a = MockWebServer().apply { enqueue(MockResponse().setResponseCode(429)) }
        val b = MockWebServer().apply { enqueue(MockResponse().setResponseCode(413)) }
        val c = MockWebServer()
        c.enqueue(modelReply("""{"tool":"device_read","arguments":{}}"""))
        c.enqueue(modelReply("""{"answer":"배터리는 73%입니다"}"""))
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val executor: SelectedToolExecutor = { _, _, _, completion ->
            calls.incrementAndGet()
            completion(Result.success(JSONObject().put("battery", 73)))
            val cancel: () -> Unit = {}
            cancel
        }
        a.start(); b.start(); c.start()
        try {
            val result = submitFailover("failover-5", "안경 배터리 확인해줘",
                JSONObject().put("purpose", "explicit_question"),
                mapOf("model-a" to a, "model-b" to b, "model-c" to c),
                mapOf("model-a" to 20_000, "model-b" to 1_000, "model-c" to 20_000), executor)
            assertNull(result.failure)
            val answer = requireNotNull(result.answer)
            assertEquals("the tool runs once, on the model that actually answered", 1, calls.get())
            assertEquals(0, b.requestCount)
            assertEquals(2, c.requestCount)
            assertEquals("배터리는 73%입니다", answer.text.substringBefore("\n· "))
            assertTrue(answer.route.orEmpty(), answer.route.orEmpty().contains("c:model-c"))
        } finally {
            a.shutdown(); b.shutdown(); c.shutdown()
        }
    }

    @Test fun inheritedMemoryResponseGuardSurvivesActualModelCompletion() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"model":"test-resolved-model","choices":[{"finish_reason":"stop","message":{"content":"answer"}}]}"""))
        val inference = DirectModelInference()
        val allowed = java.util.concurrent.atomic.AtomicBoolean(true)
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc",
                "Local", server.url("/v1").toString(), "test-selected-model", "")
            val done = CountDownLatch(1)
            val answer = AtomicReference<DirectModelInference.Answer>()
            inference.submit("memory-guard", profile, "follow-up", "instruction",
                JSONObject().put("purpose", "explicit_question").put("history", org.json.JSONArray()
                    .put(JSONObject().put("question", "first").put("answer", "private prior"))),
                null, { true }, inheritedMemoryCurrent = allowed::get) {
                answer.set(it.getOrNull()); done.countDown()
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            val sent = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
            assertTrue(sent.contains("private prior"))
            val reply = requireNotNull(answer.get())
            assertTrue(reply.containsMemory)
            val guard = requireNotNull(reply.responseMemoryGuard())
            assertTrue(guard())
            allowed.set(false)
            assertFalse(guard())
            assertTrue(runCatching { reply.verifyMemory() }.isFailure)
        } finally {
            inference.close()
            server.shutdown()
        }
    }

    @Test fun memoryBearingInputCannotDispatchModelToolArguments() {
        for (inherited in listOf(true, false)) {
            val server = MockWebServer()
            server.enqueue(MockResponse().setBody("""{"model":"test-model","choices":[{"finish_reason":"stop","message":{"content":"{\"tool\":\"device_read\",\"arguments\":{}}"}}]}"""))
            val inference = DirectModelInference()
            server.start()
            try {
                val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc",
                    "Local", server.url("/v1").toString(), "test-model", "")
                val input = JSONObject().put("purpose", "explicit_question")
                    .put("history", if (inherited) org.json.JSONArray().put(JSONObject()
                        .put("question", "first").put("answer", "private prior")) else org.json.JSONArray())
                val prepare: (() -> OrdinaryContextPolicy.Prepared<JSONObject>?)? =
                    if (inherited) null else ({ OrdinaryContextPolicy.Prepared(JSONObject().put("private", "private prior")) { true } })
                val calls = java.util.concurrent.atomic.AtomicInteger()
                val done = CountDownLatch(1)
                val result = AtomicReference<Result<DirectModelInference.Answer>>()
                inference.submit("memory-tool-$inherited", profile, "안경 배터리 확인해줘", "", input, prepare, { true },
                    toolExecutor = { _, _, _, completion ->
                        calls.incrementAndGet()
                        completion(Result.success(JSONObject()))
                        val cancel: () -> Unit = {}
                        cancel
                    }, inheritedMemoryCurrent = if (inherited) ({ true }) else null) {
                    result.set(it); done.countDown()
                }
                assertTrue(done.await(10, TimeUnit.SECONDS))
                val answer = requireNotNull(result.get()).getOrThrow()
                assertTrue(answer.containsMemory)
                assertFalse(answer.usedTools)
                assertTrue(answer.text.contains("도구를 추가 실행하지 않습니다"))
                assertEquals(0, calls.get())
                assertEquals(1, server.requestCount)
                assertTrue(requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8().contains("private prior"))
            } finally {
                inference.close()
                server.shutdown()
            }
        }
    }

    @Test fun privateReadResultCannotBecomeAnotherToolInvocation() {
        val server = MockWebServer()
        fun response(content: String) = MockResponse().setBody(JSONObject().put("model", "test-model").put("choices",
            org.json.JSONArray().put(JSONObject().put("finish_reason", "stop").put("message", JSONObject().put("content", content)))).toString())
        server.enqueue(response("""{"tool":"about_you_read","arguments":{}}"""))
        server.enqueue(response("""{"tool":"device_read","arguments":{}}"""))
        val inference = DirectModelInference(toolMemoryCurrent = { _, _ -> true })
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc",
                "Local", server.url("/v1").toString(), "test-model", "")
            val calls = mutableListOf<String>()
            val done = CountDownLatch(1)
            val result = AtomicReference<Result<DirectModelInference.Answer>>()
            inference.submit("private-read-then-tool", profile, "내 프로필과 안경 배터리 확인해줘", "",
                null, null, { true }, toolExecutor = { name, _, _, completion ->
                    calls.add(name)
                    completion(Result.success(JSONObject().put("profile", "private-profile")))
                    val cancel: () -> Unit = {}
                    cancel
                }) { result.set(it); done.countDown() }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            val answer = requireNotNull(result.get()).getOrThrow()
            assertTrue(answer.containsMemory)
            assertTrue(answer.usedTools)
            assertTrue(answer.text.contains("도구를 추가 실행하지 않습니다"))
            assertEquals(listOf("about_you_read"), calls)
            assertEquals(2, server.requestCount)
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertTrue(requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8().contains("private-profile"))
        } finally {
            inference.close()
            server.shutdown()
        }
    }

    @Test fun explicitSeparateRequestUsesNormalToolExecutorWithoutMemory() {
        assertEquals("안경 배터리 확인해줘", ChatContinuity.withoutMemoryQuestion("기억 없이 안경 배터리 확인해줘"))
        assertEquals("할 일 조회", ChatContinuity.withoutMemoryQuestion(" 기억없이, 할 일 조회"))
        assertNull(ChatContinuity.withoutMemoryQuestion("그때 기억 없이 설명했어"))
        assertNull(ChatContinuity.withoutMemoryQuestion("기억 없이"))
        val server = MockWebServer()
        server.enqueue(modelReply("""{"tool":"device_read","arguments":{}}"""))
        server.enqueue(modelReply("""{"answer":"배터리 73%"}"""))
        val inference = DirectModelInference()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc",
                "Local", server.url("/v1").toString(), "test-model", "")
            val done = CountDownLatch(1)
            val result = AtomicReference<Result<DirectModelInference.Answer>>()
            inference.submit("clean-tool", profile, "기억 없이 안경 배터리 확인해줘", "", JSONObject()
                .put("purpose", "explicit_question").put("history", org.json.JSONArray()), null, { true },
                toolExecutor = { name, _, _, completion ->
                    assertEquals("device_read", name)
                    calls.incrementAndGet()
                    completion(Result.success(JSONObject().put("battery", 73)))
                    val cancel: () -> Unit = {}; cancel
                }) { result.set(it); done.countDown() }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertTrue(result.get().isSuccess)
            assertEquals(1, calls.get())
            assertFalse(result.get().getOrThrow().containsMemory)
            val rejected = CountDownLatch(1)
            val failure = AtomicReference<Result<DirectModelInference.Answer>>()
            inference.submit("clean-tool-contaminated", profile, "기억 없이 안경 배터리 확인해줘", "",
                JSONObject().put("purpose", "explicit_question").put("history", org.json.JSONArray()
                    .put(JSONObject().put("answer", "private value"))), null, { true }) {
                failure.set(it); rejected.countDown()
            }
            assertTrue(rejected.await(10, TimeUnit.SECONDS))
            assertTrue(failure.get().isFailure)
            assertEquals(2, server.requestCount)
        } finally {
            inference.close()
            server.shutdown()
        }
    }

    @Test fun explicitSeparateRequestCannotCallPrivateMemoryTool() {
        val server = MockWebServer()
        server.enqueue(modelReply("""{"tool":"about_you_read","arguments":{}}"""))
        val inference = DirectModelInference()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc",
                "Local", server.url("/v1").toString(), "test-model", "")
            val done = CountDownLatch(1)
            val result = AtomicReference<Result<DirectModelInference.Answer>>()
            inference.submit("clean-no-memory-tool", profile, "기억 없이 내 프로필 알려줘", "", JSONObject()
                .put("purpose", "explicit_question").put("history", org.json.JSONArray()), null, { true },
                toolExecutor = { _, _, _, completion ->
                    calls.incrementAndGet()
                    completion(Result.success(JSONObject()))
                    val cancel: () -> Unit = {}; cancel
                }) { result.set(it); done.countDown() }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertTrue(result.get().isFailure)
            assertEquals(0, calls.get())
            assertEquals(1, server.requestCount)
        } finally {
            inference.close()
            server.shutdown()
        }
    }

    @Test fun privateProfileReadCannotForwardAfterSourceRevisionChanges() {
        val server = MockWebServer()
        server.enqueue(modelReply("""{"tool":"about_you_read","arguments":{}}"""))
        val revision = AtomicReference("legacy")
        val inference = DirectModelInference(toolMemoryCurrent = { _, _ -> true },
            toolMemoryRevision = { name -> if (name == "about_you_read") revision.get() else null })
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc",
                "Local", server.url("/v1").toString(), "test-model", "")
            val calls = java.util.concurrent.atomic.AtomicInteger()
            val done = CountDownLatch(1)
            val result = AtomicReference<Result<DirectModelInference.Answer>>()
            inference.submit("profile-revision-before-send", profile, "내 프로필과 안경 배터리 확인해줘", "",
                null, null, { true }, toolExecutor = { _, _, _, completion ->
                    calls.incrementAndGet()
                    // Same content restored after a revoke/edit: the saved revision is different.
                    revision.set("new-revision")
                    completion(Result.success(JSONObject().put("profile", "same-text")))
                    val cancel: () -> Unit = {}; cancel
                }) { result.set(it); done.countDown() }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertTrue(requireNotNull(result.get()).isFailure)
            assertEquals(1, calls.get())
            assertEquals(1, server.requestCount)
        } finally {
            inference.close()
            server.shutdown()
        }
    }

    @Test fun completedPrivateProfileReplyRetiresWhenTheSourceRevisionChanges() {
        val server = MockWebServer()
        server.enqueue(modelReply("""{"tool":"about_you_read","arguments":{}}"""))
        server.enqueue(modelReply("""{"answer":"profile answer"}"""))
        val revision = AtomicReference("original")
        val inference = DirectModelInference(toolMemoryCurrent = { _, _ -> true },
            toolMemoryRevision = { name -> if (name == "about_you_read") revision.get() else null })
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc",
                "Local", server.url("/v1").toString(), "test-model", "")
            val done = CountDownLatch(1)
            val result = AtomicReference<Result<DirectModelInference.Answer>>()
            inference.submit("profile-revision-after-answer", profile, "내 프로필과 안경 배터리 확인해줘", "",
                null, null, { true }, toolExecutor = { _, _, _, completion ->
                    completion(Result.success(JSONObject().put("profile", "same-text")))
                    val cancel: () -> Unit = {}; cancel
                }) { result.set(it); done.countDown() }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            val answer = requireNotNull(result.get()).getOrThrow()
            val guard = checkNotNull(answer.responseMemoryGuard())
            assertTrue(guard())
            revision.set("new-revision")
            assertFalse(guard())
            assertEquals(2, server.requestCount)
        } finally {
            inference.close()
            server.shutdown()
        }
    }
}
