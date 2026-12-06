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
        val (port, profiles) = freeRouter()
        ModelRouter.usePortForTest(port)
        val limited = MockWebServer().apply { enqueue(MockResponse().setResponseCode(429)) }
        val free = MockWebServer().apply { enqueue(MockResponse().setBody(
            """{"model":"m","choices":[{"finish_reason":"stop","message":{"content":"두 번째 답"}}]}""")) }
        val inference = DirectModelInference()
        limited.start(); free.start()
        try {
            val done = CountDownLatch(1)
            val answer = AtomicReference<DirectModelInference.Answer>()
            val failure = AtomicReference<Throwable>()
            inference.submit("route-1", profiles[0].copy(url = limited.url("/v1").toString()), "질문", "", null, null, { true },
                alternates = listOf(profiles[1].copy(url = free.url("/v1").toString()))) {
                it.onSuccess { value -> answer.set(value) }.onFailure { error -> failure.set(error) }
                done.countDown()
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertNull(failure.get())
            assertEquals("두 번째 답", answer.get()?.text)
            assertEquals(1, limited.requestCount)
            assertEquals(1, free.requestCount)
            assertEquals("질문", receivedQuestion(limited))
            assertEquals("질문", receivedQuestion(free))
            assertTrue(answer.get()?.route.orEmpty().contains("QUOTA_FAILOVER"))
            assertTrue(answer.get()?.route.orEmpty().contains("b:model-b"))
        } finally {
            inference.close(); ModelRouter.usePortForTest(null); limited.shutdown(); free.shutdown()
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
}
