// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The fixed allowlist, group recall, the cache-stable prompt head and the one bounded repair
 * (EDITH G1 and #11 slices; ledger §19.5 and §22.4).
 *
 * The free Groq route allows 8,000 tokens per minute for `openai/gpt-oss-120b`. Sending all 28
 * admitted definitions costs about 4,851 tokens and is sent again after a tool result, so the free
 * path cannot complete a tool turn unless the prompt carries only what the utterance can need.
 */
class ToolSchemaAdmissionTest {
    private val estimator = FreeModelAdmission()

    private fun prompt(admitted: Collection<String>) = SelectedModelToolTransport.instruction(admitted)

    /** The system message actually sent, so assertions read the prompt rather than JSON escaping. */
    private fun systemOf(body: String): String =
        JSONObject(body).getJSONArray("messages").getJSONObject(0).getString("content")

    private fun signatureOf(question: String) =
        ToolSchemaScope.scopeFor(question).joinToString("+") { it.name.lowercase() }

    @Test fun allowlistIncludesOnlyApprovedNames() {
        // Existing names, reviewed timer operations and metadata-only status reads.
        val expected = setOf(
            "device_read", "get_phone_status", "device_brightness", "device_display", "dashboard_read", "dashboard_update",
            "system_status_read", "navigation_status", "native_navigation_start", "stop_navigation_mirroring",
            "todo_read", "todo_add", "todo_update", "todo_delete",
            "schedule_read", "schedule_add", "schedule_update", "schedule_delete",
            "weather_current", "weather_search_cities", "weather_get", "weather_push",
            "memory_reference", "about_you_read", "location_current",
            "show_notification", "display_clear", "teleprompter_start", "teleprompter_control",
            "record_annotate", "timer_status", "timer_start", "timer_control"
        )
        assertEquals(expected, ToolSchemaScope.ALL)
        // The catalog is the single list of admitted tools: one entry per allowlisted name.
        assertEquals(expected, ToolCatalogIndex.entries.map { it.name }.toSet())
        assertEquals(expected.size, ToolCatalogIndex.entries.size)
        assertEquals(ToolSchemaScope.ALL, ToolSchemaScope.names(ToolSchemaScope.Group.entries).toSet())
        // Names the app registers but deliberately does not offer to the model stay out.
        assertFalse("record_query" in ToolSchemaScope.ALL)
        assertFalse("memory_search" in ToolSchemaScope.ALL)
        assertNull(ToolCatalogIndex.entry("record_query"))
    }

    @Test fun groupRecallCoversKoreanAndEnglishIntents() {
        val cases = mapOf(
            "지금 날씨 어때?" to "core+context",
            "내일 비 와?" to "core+context",
            "할 일 추가해줘" to "core+organizer",
            "오늘 일정 알려줘" to "core+organizer",
            "타이머 5분 시작해줘" to "core+clock",
            "타이머 남은 시간 알려줘" to "core+clock",
            "안경 밝기 올려줘" to "core+device",
            "배터리 몇 퍼센트야" to "core+device",
            "이거 안경에 띄워줘" to "core+display",
            "대본 스크롤 시작해줘" to "core+display",
            "what is the weather today" to "core+context"
        )
        for ((question, expected) in cases) assertEquals(question, expected, signatureOf(question))
    }

    @Test fun multiIntentUtteranceRecallsTheGroupsItTouches() {
        // The union keeps the previous capability: a request that both asks and displays needs both.
        assertEquals("core+context+display", signatureOf("날씨 확인해서 안경에 띄워줘"))
        assertEquals("core+device+context", signatureOf("배터리 보면서 위치도 알려줘"))
        assertEquals("core+organizer+display", signatureOf("일정 추가하고 알림 보내줘"))
    }

    @Test fun unknownWordingRecallsOnlyTheReadOnlyCore() {
        assertEquals(listOf(ToolSchemaScope.Group.CORE), ToolSchemaScope.scopeFor("음 그거 있잖아"))
        val plan = ToolCatalogIndex.plan("음 그거 있잖아")
        assertEquals(ToolSchemaScope.CORE, plan.names)
        assertTrue(plan.names.containsAll(listOf("device_read", "todo_read", "schedule_read", "weather_current", "location_current")))
        // Anything that needs more can still be repaired once, so this is not a dead end.
        assertEquals(6, requireNotNull(ToolCatalogIndex.repair(plan, "device_brightness")).names.size)
    }

    @Test fun theCoreHeadIsByteStableAndEveryPlanIsAPrefixOfTheWiderSet() {
        // Groq prompt caching needs an exact prefix match: the same set must serialize to the same
        // bytes, and a wider set must extend - not rewrite - the narrower text.
        val core = prompt(ToolSchemaScope.CORE)
        assertEquals(core, prompt(ToolSchemaScope.CORE))
        val write = prompt(ToolCatalogIndex.plan("할 일 추가해줘").names)
        val organizer = prompt(ToolSchemaScope.names(listOf(ToolSchemaScope.Group.ORGANIZER)))
        assertTrue(write.startsWith(core))
        assertTrue(organizer.startsWith(write))
        assertTrue(prompt(ToolSchemaScope.ALL).startsWith(core))
        // Nothing volatile (clock, id, per-request data) may enter the cached part.
        assertFalse(core.contains("automaticContext"))
        assertFalse(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-").containsMatchIn(core))
        assertEquals(core.indexOf("device_read"), write.indexOf("device_read"))
    }

    @Test fun requestedToolsAppearOnceInCanonicalOrder() {
        val text = prompt(ToolCatalogIndex.plan("서울 날씨 알려줘").names)
        // Core owns these and the catalog repeats them in later groups; each line is emitted once.
        assertEquals(1, Regex("\"name\":\"weather_current\"").findAll(text).count())
        assertEquals(1, Regex("\"name\":\"location_current\"").findAll(text).count())
        val order = listOf("device_read", "todo_read", "schedule_read", "weather_current", "location_current",
            "weather_search_cities", "weather_get")
            .map { text.indexOf("\"name\":\"$it\"") }
        assertEquals(order.sorted(), order)
        assertTrue(order.all { it >= 0 })
    }

    @Test fun deferredPlanFitsTheFreeMinuteBudgetThatTheFullSetBreaks() {
        val full = estimator.estimateTokens(prompt(ToolSchemaScope.ALL))
        val core = estimator.estimateTokens(prompt(ToolSchemaScope.CORE))
        val weather = estimator.estimateTokens(prompt(ToolCatalogIndex.plan("지금 날씨 어때?").names))
        val todo = estimator.estimateTokens(prompt(ToolCatalogIndex.plan("할 일 추가해줘").names))
        // Measured on 2026-12-04: 28 definitions ~4,851 tokens with the policy, core 1,019.
        // The fixed discovery index adds only names, not full definitions.
        // Bound its overhead separately and preserve the actual free-minute limit.
        val indexTokens = estimator.estimateTokens(ToolSchemaScope.discovery())
        assertTrue("index=$indexTokens", indexTokens < 260)
        assertTrue("full=$full", full > 4_500)
        assertTrue("core=$core", core in 800..1_400)
        assertEquals(core, weather)
        assertTrue("todo=$todo", todo in 1_000..1_600)
        // A single tool turn sends the prefix twice. With 8,000 tokens per minute the full set
        // cannot fit even one round trip; a deferred plan leaves room for the answer and the result.
        val answer = 512
        val roundTrip = { prefix: Int -> 2 * (prefix + answer) }
        assertTrue(roundTrip(full) > 8_000)
        assertTrue(roundTrip(weather) < 8_000)
        assertTrue(roundTrip(todo) < 8_000)
        // The saving is real, not cosmetic.
        assertTrue(full - weather > 3_500)
    }

    @Test fun registeredToolOutsideThePlanIsRepairedByOneWidening() {
        val plan = ToolCatalogIndex.plan("할 일 추가해줘")
        val raw = """{"tool":"show_notification","arguments":{"title":"알림","body":"내용"}}"""
        val miss = runCatching { SelectedModelToolTransport.decode(raw, "할 일 추가해줘", plan.admitted) }
            .exceptionOrNull()
        assertTrue(miss is ToolSchemaScope.OutOfScope)
        assertEquals("show_notification", (miss as ToolSchemaScope.OutOfScope).name)
        val widened = requireNotNull(ToolCatalogIndex.repair(plan, "show_notification"))
        assertEquals(7, widened.names.size)
        assertTrue("todo_add" in widened.admitted)
        assertNotNull(SelectedModelToolTransport.decode(raw, "할 일 추가해줘", widened.admitted).call)
        // A name already in the plan has nothing to widen, and no widening may leave the allowlist.
        assertNull(ToolCatalogIndex.repair(plan, "todo_add"))
        assertNull(ToolCatalogIndex.repair(plan, "record_query"))
        assertNull(ToolCatalogIndex.repair(plan, "made_up_tool"))
    }

    @Test fun toolOutsideTheAllowlistIsNeverRepaired() {
        val plan = ToolCatalogIndex.plan("할 일 추가해줘")
        val failure = runCatching {
            SelectedModelToolTransport.decode("""{"tool":"record_query","arguments":{}}""", "할 일 추가해줘", plan.admitted)
        }.exceptionOrNull()
        assertFalse(failure is ToolSchemaScope.OutOfScope)
        assertTrue(failure is IllegalArgumentException)
    }

    @Test fun aToolTurnRepairsOneMissAndKeepsThePrefixSmallerThanTheFullSet() {
        val server = MockWebServer()
        fun response(content: String) = MockResponse().setBody(JSONObject().put("model", "test-model").put("choices",
            org.json.JSONArray().put(JSONObject().put("finish_reason", "stop").put("message", JSONObject().put("content", content)))).toString())
        // 1) a tool this utterance's plan deferred, 2) the same call after the bounded widening,
        // 3) the final answer. The first proposal only requests the deferred schema; no effect occurs.
        server.enqueue(response("""{"tool":"show_notification","arguments":{}}"""))
        server.enqueue(response("""{"tool":"show_notification","arguments":{"title":"할 일","body":"2개"}}"""))
        server.enqueue(response("""{"answer":"알림을 보냈습니다"}"""))
        val inference = DirectModelInference()
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc", "Local",
                server.url("/v1").toString(), "test-model", "")
            val done = CountDownLatch(1)
            val answer = AtomicReference<DirectModelInference.Answer>()
            val calls = AtomicInteger()
            // Reference data carries a command-shaped sentence on purpose: only the utterance may
            // choose tools, so the plan below must stay the utterance's own.
            val reference = JSONObject().put("references", JSONObject().put("text", "이전 대화: 안경에 띄워줘, 대본도 틀어줘"))
            inference.submit("deferred-1", profile, "할 일 추가해줘", "", reference, null, { true },
                toolExecutor = { name, args, allowed, completion ->
                    assertEquals("show_notification", name)
                    assertTrue(allowed())
                    calls.incrementAndGet()
                    completion(Result.success(JSONObject().put("queued", true)))
                    val cancel: () -> Unit = {}
                    cancel
                }) { answer.set(it.getOrNull()); done.countDown() }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertEquals(1, calls.get())
            // The model wording is not proof of delivery. Preserve the actual queued result.
            assertEquals("실행 기록(1건): 알림: 전송 대기·표시 미확인 · 전체 요청 완료 여부는 별도 확인\n" +
                "AI 설명: 알림을 보냈습니다", answer.get()?.text)
            assertTrue(answer.get()?.usedTools == true)

            val first = systemOf(requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8())
            val second = systemOf(requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8())
            val thirdBody = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
            val third = systemOf(thirdBody)
            // The first request carries exactly the plan for this utterance: no display schema, and
            // the free-form instruction is followed by the same bytes every request shares.
            assertEquals("\n" + prompt(ToolCatalogIndex.plan("할 일 추가해줘").names), first)
            assertTrue(first.contains(ToolSchemaScope.discovery()))
            assertFalse(first.contains("\"name\":\"show_notification\""))
            assertTrue(first.contains("\"name\":\"todo_add\""))
            // After the widening the same conversation is repeated with the display tool added, and
            // the core head is unchanged - only the tail grows.
            assertTrue(second.contains("\"name\":\"show_notification\""))
            assertTrue(second.contains("\"name\":\"todo_add\""))
            assertTrue(second.startsWith(first.substringBefore("{\"name\"")))
            // The tool result round keeps the widened prefix and appends the result last.
            val thirdMessages = JSONObject(thirdBody).getJSONArray("messages")
            val last = thirdMessages.getJSONObject(thirdMessages.length() - 1)
            assertEquals("user", last.getString("role"))
            assertTrue(last.getString("content").startsWith("아래는 앱에서 반환한 도구 결과"))
            // The route line records the plan that answered, so a missing tool is diagnosable.
            assertTrue(answer.get()?.route.orEmpty().contains("tools=core+organizer 7/33"))
            // The tool turn never pays for all 28 definitions.
            val fullChars = prompt(ToolSchemaScope.ALL).length
            assertTrue("first=${first.length} full=$fullChars", first.length < fullChars * 35 / 100)
        } finally {
            inference.close()
            server.shutdown()
        }
    }

    /**
     * 2026-12-04 nav utterance slice: the spoken variants that used to select CORE only. The plan has
     * to admit the navigation start, keep the device group (so a status read is still possible) and
     * stay inside the same free-minute budget as any other request.
     */
    @Test fun navigationVariantsAdmitTheStartToolWithoutWideningTheBudget() {
        val variants = listOf(
            "버거킹청라점까지도보로길안해줘.",
            "도보로 길안해줘",
            "강남역으로 걸어서 안내해줘",
            "강남역 데려다줘",
            "집까지 가는 길 찾아줘"
        )
        val core = estimator.estimateTokens(prompt(ToolSchemaScope.CORE))
        for (utterance in variants) {
            val plan = ToolCatalogIndex.plan(utterance)
            assertEquals(utterance, "core+device 6/33", plan.signature)
            assertTrue(utterance, "native_navigation_start" in plan.admitted)
            assertTrue(utterance, plan.names.containsAll(ToolSchemaScope.CORE))
            // One request carries the prefix twice, plus the answer; 8,000 tokens is the minute limit.
            val tokens = estimator.estimateTokens(prompt(plan.names))
            assertTrue("$utterance tokens=$tokens core=$core", tokens <= core + 400)
            assertTrue("$utterance roundTrip=${2 * (tokens + 512)}", 2 * (tokens + 512) < 8_000)
            // The schema the model is shown is the real one; a missing destination is a valid schema
            // shape (the tool answers with what is missing), so only the field has to be there.
            val schema = requireNotNull(ToolSchemaScope.schema("native_navigation_start"))
            assertTrue(schema.getJSONObject("parameters").getJSONObject("properties").has("destination"))
        }
        // The utterance that used to be the only navigation wording still plans the same way.
        assertTrue(ToolCatalogIndex.plan("길안내 해봐").admitted.contains("native_navigation_start"))
    }

    /**
     * The whole contract end to end: the expanded utterance chooses the plan, the model's proposal is
     * decoded against the same utterance, the local approval marks it, and the executor's real result
     * - not the model's wording - is what the answer carries.
     */
    @Test fun navigationVariantReachesTheToolWithItsOwnPlaceAndRealReceipt() {
        val server = MockWebServer()
        fun response(content: String) = MockResponse().setBody(JSONObject().put("model", "test-model").put("choices",
            org.json.JSONArray().put(JSONObject().put("finish_reason", "stop").put("message", JSONObject().put("content", content)))).toString())
        server.enqueue(response("""{"tool":"native_navigation_start","arguments":{"destination":"버거킹 청라점"}}"""))
        val inference = DirectModelInference()
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc", "Local",
                server.url("/v1").toString(), "test-model", "")
            val done = CountDownLatch(1)
            val answer = AtomicReference<DirectModelInference.Answer>()
            val seen = AtomicReference<org.json.JSONObject>()
            val question = "버거킹 청라점까지 도보로 길안해줘"
            inference.submit("nav-1", profile, question, "", null, null, { true },
                toolExecutor = { name, args, allowed, completion ->
                    assertEquals("native_navigation_start", name)
                    assertTrue(allowed())
                    seen.set(args)
                    completion(Result.success(JSONObject()
                        .put("status", "버거킹 청라점까지 안내를 시작합니다")
                        .put("acceptedNewRoute", true)))
                    val cancel: () -> Unit = {}
                    cancel
                }) { answer.set(it.getOrNull()); done.countDown() }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            val sent = requireNotNull(seen.get())
            // The place is the one the user said, and the local gate marked the call as the current
            // utterance's own request. Nothing about the model's wording is trusted.
            assertEquals("버거킹 청라점", sent.getString("destination"))
            assertTrue(sent.optBoolean(SelectedToolApproval.INTERNAL_KEY))
            // The answer is the executor's result, and the turn counts as a real tool turn.
            assertEquals("버거킹 청라점까지 안내를 시작합니다", answer.get()?.text)
            assertTrue(answer.get()?.usedTools == true)
            assertTrue(answer.get()?.navigationPending == true)
            assertTrue(answer.get()?.route.orEmpty().contains("tools=core+device 6/33"))
            // One request only: starting navigation owns the next display instead of another answer.
            val first = systemOf(requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8())
            assertTrue(first.contains("\"name\":\"native_navigation_start\""))
            assertNull(server.takeRequest(1, TimeUnit.SECONDS))
        } finally {
            inference.close()
            server.shutdown()
        }
    }

    /**
     * The receipt side of the same defect: when the model answers an explicit start in words and no
     * navigation tool ran, the answer has to say that nothing started. "알겠습니다" must never be
     * read as a route that exists.
     */
    @Test fun plainAnswerToAnExplicitStartSaysNothingStarted() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody(JSONObject().put("model", "test-model").put("choices",
            org.json.JSONArray().put(JSONObject().put("finish_reason", "stop").put("message",
                JSONObject().put("content", "강남역까지 도보로 안내하겠습니다")))).toString()))
        val inference = DirectModelInference()
        server.start()
        try {
            val profile = AiModelSelection.Profile("custom-12345678-1234-1234-1234-123456789abc", "Local",
                server.url("/v1").toString(), "test-model", "")
            val done = CountDownLatch(1)
            val answer = AtomicReference<DirectModelInference.Answer>()
            inference.submit("nav-2", profile, "강남역으로 걸어서 안내해줘", "", null, null, { true }) { result ->
                answer.set(result.getOrNull()); done.countDown()
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            val text = answer.get()?.text.orEmpty()
            assertTrue(text, text.startsWith("안경 길 안내는 시작되지 않았습니다 · 목적지: 강남역"))
            assertTrue(text, text.contains("AI 설명: 강남역까지 도보로 안내하겠습니다"))
            assertEquals(false, answer.get()?.usedTools)
            assertEquals(false, answer.get()?.navigationPending)
            // An ordinary answer keeps its own wording: the notice is only for a stated start.
            server.enqueue(MockResponse().setBody(JSONObject().put("model", "test-model").put("choices",
                org.json.JSONArray().put(JSONObject().put("finish_reason", "stop").put("message",
                    JSONObject().put("content", "지금은 24도입니다")))).toString()))
            val second = CountDownLatch(1)
            val other = AtomicReference<DirectModelInference.Answer>()
            inference.submit("nav-3", profile, "지금 날씨 어때?", "", null, null, { true }) { result ->
                other.set(result.getOrNull()); second.countDown()
            }
            assertTrue(second.await(10, TimeUnit.SECONDS))
            assertEquals("지금은 24도입니다", other.get()?.text)
        } finally {
            inference.close()
            server.shutdown()
        }
    }

    /** A proposal for a place the user did not say, or for a negated request, is never decoded. */
    @Test fun navigationProposalMustUseTheCurrentUtterance() {
        val plan = ToolCatalogIndex.plan("강남역으로 걸어서 안내해줘")
        val own = """{"tool":"native_navigation_start","arguments":{"destination":"강남역"}}"""
        assertEquals("강남역", SelectedModelToolTransport.decode(own, "강남역으로 걸어서 안내해줘", plan.admitted).call?.arguments?.getString("destination"))
        val elsewhere = """{"tool":"native_navigation_start","arguments":{"destination":"서울역"}}"""
        assertTrue(runCatching { SelectedModelToolTransport.decode(elsewhere, "강남역으로 걸어서 안내해줘", plan.admitted) }.isFailure)
        assertTrue(runCatching { SelectedModelToolTransport.decode(own, "강남역으로 걸어서 안내하지 마", plan.admitted) }.isFailure)
        // The widened utterance also passes the same gate, so the slice did not only change a cue.
        assertNotNull(SelectedModelToolTransport.decode(
            """{"tool":"native_navigation_start","arguments":{"destination":"버거킹청라점"}}""",
            "버거킹청라점까지도보로길안해줘",
            ToolCatalogIndex.plan("버거킹청라점까지도보로길안해줘").admitted).call)
    }
    @Test fun externalMcpExplicitRefreshRetiresOldSchemaAndNeverReplaysWork() {
        val server = MockWebServer()
        val lists = AtomicInteger()
        val methods = java.util.concurrent.CopyOnWriteArrayList<String>()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val rpc = JSONObject(request.body.readUtf8())
                val method = rpc.getString("method")
                methods.add(method)
                if (method == "notifications/initialized") return MockResponse().setResponseCode(202)
                val result = when (method) {
                    "initialize" -> JSONObject("""{"protocolVersion":"2025-06-18","capabilities":{"tools":{}}}""")
                    "tools/list" -> {
                        if (request.getHeader("Mcp-Session-Id") != "test-session" ||
                            request.getHeader("MCP-Protocol-Version") != "2025-06-18")
                            return MockResponse().setResponseCode(400)
                        when (lists.incrementAndGet()) {
                            1 -> JSONObject("""{"tools":[{"name":"lookup","inputSchema":{"type":"object","properties":{"old":{"type":"string"}},"required":["old"]}}]}""")
                            2 -> JSONObject("""{"tools":[{"name":"lookup","inputSchema":{"type":"object","properties":{"new":{"type":"string"}},"required":["new"]}}]}""")
                            else -> return MockResponse().setResponseCode(404)
                        }
                    }
                    else -> return MockResponse().setResponseCode(500)
                }
                return MockResponse().setHeader("Content-Type", "application/json")
                    .apply { if (method == "initialize") setHeader("Mcp-Session-Id", "test-session") }
                    .setBody(JSONObject().put("jsonrpc", "2.0").put("id", rpc.get("id")).put("result", result).toString())
            }
        }
        server.start()
        val client = RemoteMcpClient(server.url("/mcp").toString(), "")
        try {
            val old = client.discover().single()
            val current = client.refreshCatalog().single()
            assertEquals(old.name, current.name)
            assertNotEquals(old, current)
            assertTrue(runCatching { client.call(old, JSONObject("""{"old":"value"}""")) }.isFailure)
            assertTrue(runCatching { client.validate(current, JSONObject("""{"old":"value"}""")) }.isFailure)
            client.validate(current, JSONObject("""{"new":"value"}"""))
            assertTrue(runCatching { client.refreshCatalog() }.isFailure)
            assertTrue(runCatching { client.call(current, JSONObject("""{"new":"value"}""")) }.isFailure)
            assertEquals(listOf("initialize", "notifications/initialized", "tools/list", "tools/list", "tools/list"), methods.toList())
        } finally {
            client.close()
            server.shutdown()
        }
    }

    @Test fun importedMcpSettingsAreExplicitConnectionDraftsAndRejectAmbiguity() {
        val rows = RemoteMcpClient.importServers("""[
            {"name":"one","url":"https://example.invalid/mcp","token":"Bearer sample-token"},
            {"name":"disabled","enabled":false,"command":"unsupported"},
            {"name":"two","serverUrl":"http://127.0.0.1:8080/mcp","type":"streamable-http"}
        ]""")
        assertEquals(listOf("one", "two"), rows.map { it.name })
        assertEquals("sample-token", rows.first().token)
        assertFalse(rows.first().toString().contains("sample-token"))
        assertEquals("", rows.last().token)
        val map = RemoteMcpClient.importServers("""{"mcpServers":{"local":{"url":"https://example.invalid/mcp",
            "headers":{"authorization":"Bearer other-token"}}}}""").single()
        assertEquals("local", map.name)
        assertEquals("other-token", map.token)
        for (bad in listOf(
            """[{"name":"x","url":"https://example.invalid","url":"https://other.invalid"}]""",
            """[{"name":"x","url":"http://remote.invalid"}]""",
            """[{"name":"x","url":"https://example.invalid?token=secret"}]""",
            """[{"name":"x","url":"https://example.invalid","apiKey":"secret","token":"another"}]""",
            """[{"name":"x","url":"https://example.invalid","headers":{"X-API-Key":"secret"}}]""",
            """[{"name":"x","url":"https://example.invalid","headers":{"Authorization":"Bearer secret","authorization":"Bearer secret"}}]""",
            """[{"name":"x","url":"https://example.invalid","enabled":"false"}]""",
            """[{"name":"x","url":"https://example.invalid"},{"name":"x","url":"https://other.invalid"}]""",
            """{"mcpServers":{"x":{"command":"npx","args":["unsupported"]}}}""",
            """[{"name":"x","url":"https://example.invalid","enabled":false}]""",
            """[{"name":"x","url":"https://example.invalid","token":"${'$'}{SECRET}"}]""",
            """[{"name":"x","url":"https://example.invalid","token":"secret with space"}]""",
            """[{"name":"x","url":"https://example.invalid","token":"Bearer "}]""",
            """[{"name":"x","url":"https://example.invalid/mcp secret"}]""",
            """[{"name":"x","url":"https://example.invalid","timeoutMs":1}]""",
            """[{"name":"x","url":"https://example.invalid","transport":"sse"}]""",
            """[{"name":"x","url":"https://example.invalid","serverUrl":"https://other.invalid"}]""",
            """[{"name":"x","url":"https://example.invalid"},]""",
            """[{"name":"x","url":"https://example.invalid"}],"ignored":true""",
            """[{"name":"x","url":"https://example.invalid"}]{}"""
        )) {
            val failure = runCatching { RemoteMcpClient.importServers(bad) }.exceptionOrNull()
            assertNotNull(failure)
            assertFalse(failure!!.message.orEmpty().contains("secret", ignoreCase = true))
        }
    }

    @Test fun webhookSkillPostsOnlyReviewedJsonAndNeverFollowsRedirect() {
        val server = MockWebServer()
        server.start()
        val schema = """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}"""
        val config = JSONObject().put("name","memo").put("webhookUrl",server.url("/hook").toString())
            .put("parameters",JSONObject(schema)).put("headers",JSONObject().put("Authorization","Bearer test-token"))
        val draft = RemoteMcpClient.importWebhook(config.toString())
        val client = RemoteMcpClient(draft.url, draft.token, draft.tool)
        try {
            assertEquals(0, server.requestCount)
            assertTrue(runCatching { client.discover() }.isFailure)
            assertTrue(runCatching { client.call(draft.tool, JSONObject("""{"wrong":"x"}""")) }.isFailure)
            assertEquals(0, server.requestCount)
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location",server.url("/other")))
            val first = client.call(draft.tool, JSONObject("""{"text":"hello"}"""))
            assertTrue(first.getBoolean("isError"))
            assertEquals(307, first.getJSONObject("structuredContent").getInt("httpStatus"))
            val sent = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("POST", sent.method)
            assertEquals("/hook", sent.path)
            assertEquals("Bearer test-token", sent.getHeader("Authorization"))
            assertEquals("hello", JSONObject(sent.body.readUtf8()).getString("text"))
            assertEquals(1, server.requestCount)
            server.enqueue(MockResponse().setResponseCode(204))
            val second = client.call(draft.tool, JSONObject("""{"text":"again"}"""))
            assertFalse(second.getBoolean("isError"))
            assertEquals(204, second.getJSONObject("structuredContent").getInt("httpStatus"))
            assertFalse(second.has("readBack"))
            assertEquals(2, server.requestCount)
        } finally { client.close(); server.shutdown() }
        for (bad in listOf(
            JSONObject(config.toString()).put("method","GET"),
            JSONObject(config.toString()).put("instructions","automatic"),
            JSONObject(config.toString()).put("enabled",false),
            JSONObject(config.toString()).put("headers",JSONObject().put("X-API-Key","secret")),
            JSONObject(config.toString()).put("parameters",JSONObject(schema).put("additionalProperties",true)),
            JSONObject(config.toString()).put("parameters",JSONObject(schema).put("required",org.json.JSONArray().put("unknown")))
        )) assertTrue(runCatching { RemoteMcpClient.importWebhook(bad.toString()) }.isFailure)
    }

    @Test fun webhookAiTurnIsExplicitTransportBoundAndNeverTrustsResponseBody() {
        val webhook = requireNotNull(RemoteMcpTurn.parse("웹훅으로 메모 저장"))
        assertEquals(RemoteMcpTurn.Transport.WEBHOOK, webhook.transport)
        assertEquals("메모 저장", webhook.question)
        assertEquals(RemoteMcpTurn.Transport.MCP, RemoteMcpTurn.parse("외부 MCP로 메모 저장")?.transport)
        assertEquals(RemoteMcpTurn.Transport.WEBHOOK, RemoteMcpTurn.parse("Webhook을 이용해서 메모 저장")?.transport)
        assertNull(RemoteMcpTurn.parse("웹훅 사용법 알려줘"))
        assertNull(RemoteMcpTurn.parse("웹훅으로"))
        assertEquals(RemoteMcpTurn.Transport.WEBHOOK, RemoteMcpTurn.parse("외부 웹훅으로 메모 저장")?.transport)
        assertEquals(RemoteMcpTurn.Transport.MCP, RemoteMcpTurn.parse("엠씨피를 이용해서 메모 저장")?.transport)
        val catalog = JSONObject().put("offer_id","test-offer").put("transport","webhook-post")
            .put("tools",org.json.JSONArray().put(JSONObject().put("name","memo")
                .put("description","untrusted").put("inputSchema",JSONObject())))
        assertTrue(runCatching { RemoteMcpTurn.offer(catalog, RemoteMcpTurn.Transport.MCP) }.isFailure)
        val offer = RemoteMcpTurn.offer(catalog, webhook.transport)
        assertTrue(RemoteMcpTurn.messages(webhook.question, offer).getJSONObject(0).getString("content").contains("웹훅"))
        assertTrue(RemoteMcpTurn.decode("""{"tool":"memo","arguments":{"text":"hello"}}""", offer) is RemoteMcpTurn.Decision.Call)
        assertTrue(runCatching { RemoteMcpTurn.decode("""{"tool":"other","arguments":{}}""", offer) }.isFailure)
        assertTrue(runCatching { RemoteMcpTurn.decode("""{"tool":"memo","arguments":{},"transport":"mcp"}""", offer) }.isFailure)
        assertTrue(SelectedToolApproval.requiresReview(RemoteMcpWorkspace.TASK, true, true))
        val result = JSONObject().put("remoteToolError",false).put("remoteResponse", JSONObject()
            .put("structuredContent",JSONObject().put("httpStatus",204).put("body","private remote text")))
        val answer = RemoteMcpTurn.answer(result, webhook.transport)
        assertTrue(answer.contains("HTTP 204"))
        assertTrue(answer.contains("실제 효과 미확인"))
        assertFalse(answer.contains("private remote text"))
        result.put("remoteToolError",true)
        assertTrue(RemoteMcpTurn.answer(result, webhook.transport).contains("오류 응답"))
    }

    @Test fun strictArrayRootRetainsSameGrammarAsObjectAndCannotInjectWrapperMembers() {
        val value = StrictCommandJson.arrayValue(""" [ {"name":"한글\uD83D\uDE00","n":1.25e2},true,null ] """, 256)
        assertEquals(3, value.length())
        assertEquals("한글😀", value.getJSONObject(0).getString("name"))
        assertEquals(125.0, value.getJSONObject(0).getDouble("n"), 0.0)
        for (bad in listOf("""[],"extra":true""", "[]{}", "[1,]", "[01]", "[1e999]", """[{"a":1,"\u0061":2}]""",
            """["\uD800"]""", "[\"a\nb\"]", "[".repeat(33) + "]".repeat(33))) {
            assertTrue(runCatching { StrictCommandJson.arrayValue(bad, 256) }.isFailure)
        }
        assertTrue(runCatching { StrictCommandJson.arrayValue("[]", 1) }.isFailure)
        val prompt = """{"name":"note","prompt":"review"}"""
        assertEquals("review", ScopedRuleImport.parse("[$prompt]").drafts.single().instruction)
        assertTrue(runCatching { ScopedRuleImport.parse("[$prompt],\"ignored\":true") }.isFailure)
        val webhook = """{"name":"note","url":"https://example.invalid/hook","parameters":{"type":"object","properties":{}}}"""
        assertEquals("note", RemoteMcpClient.importWebhook("[$webhook]").tool.name)
        assertTrue(runCatching { RemoteMcpClient.importWebhook("[$webhook],\"ignored\":true") }.isFailure)
    }

}
