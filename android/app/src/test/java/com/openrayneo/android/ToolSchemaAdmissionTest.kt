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

    @Test fun allowlistIsExactlyThePreviousTwentyEightNames() {
        // Deferring a schema must never shrink or grow the authority the app already had.
        val expected = setOf(
            "device_read", "device_brightness", "device_display", "dashboard_read", "dashboard_update",
            "navigation_status", "native_navigation_start", "stop_navigation_mirroring",
            "todo_read", "todo_add", "todo_update", "todo_delete",
            "schedule_read", "schedule_add", "schedule_update", "schedule_delete",
            "weather_current", "weather_search_cities", "weather_get", "weather_push",
            "memory_reference", "about_you_read", "location_current",
            "show_notification", "display_clear", "teleprompter_start", "teleprompter_control",
            "record_annotate"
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
        assertTrue("full=$full", full > 4_500)
        assertTrue("core=$core", core in 800..1_100)
        assertEquals(core, weather)
        assertTrue("todo=$todo", todo in 1_000..1_300)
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
        // 3) the final answer. Nothing else is requested: the catalog lookup costs no model call.
        server.enqueue(response("""{"tool":"show_notification","arguments":{"title":"할 일","body":"2개"}}"""))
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
            assertTrue(answer.get()?.route.orEmpty().contains("tools=core+organizer 7/28"))
            // The tool turn never pays for all 28 definitions.
            val fullChars = prompt(ToolSchemaScope.ALL).length
            assertTrue("first=${first.length} full=$fullChars", first.length < fullChars * 3 / 10)
        } finally {
            inference.close()
            server.shutdown()
        }
    }
}
