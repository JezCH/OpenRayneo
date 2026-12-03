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
 * Tool schema scoping and cache-friendly prefix ordering (EDITH G1, ledger §19.5 and §22.4).
 *
 * The free Groq route allows 8,000 tokens per minute for `openai/gpt-oss-120b`. Sending all 28
 * admitted definitions costs about 4,430 tokens once and again after a tool result, so the free
 * path cannot complete a tool turn unless the prompt carries only what the utterance can need.
 */
class ToolSchemaAdmissionTest {
    private val estimator = FreeModelAdmission()

    private fun prompt(scope: ToolSchemaScope.Scope) = SelectedModelToolTransport.instruction(scope)

    /** The system message actually sent, so assertions read the prompt rather than JSON escaping. */
    private fun systemOf(body: String): String =
        JSONObject(body).getJSONArray("messages").getJSONObject(0).getString("content")

    @Test fun allowlistIsExactlyThePreviousTwentyEightNames() {
        // The scoping must never shrink or grow the authority the app already had.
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
        // Names the app registers but deliberately does not offer to the model stay out.
        assertFalse("record_query" in ToolSchemaScope.ALL)
        assertFalse("memory_search" in ToolSchemaScope.ALL)
        assertEquals(expected, ToolSchemaScope.full().names.toSet())
    }

    @Test fun koreanAndEnglishIntentsAdmitOnlyTheirGroups() {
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
        for ((question, expected) in cases) {
            assertEquals(question, expected, ToolSchemaScope.scopeFor(question).signature)
        }
    }

    @Test fun multiIntentUtteranceUnionsTheGroups() {
        // A question that both asks about weather and asks for a glasses display needs both groups;
        // the union is what keeps the previous capability instead of forcing a repair round.
        assertEquals("core+context+display", ToolSchemaScope.scopeFor("날씨 확인해서 안경에 띄워줘").signature)
        assertEquals("core+device+context", ToolSchemaScope.scopeFor("배터리 보면서 위치도 알려줘").signature)
        assertEquals("core+organizer+display", ToolSchemaScope.scopeFor("일정 추가하고 알림 보내줘").signature)
    }

    @Test fun unknownWordingFallsBackToTheReadOnlyCore() {
        val scope = ToolSchemaScope.scopeFor("음 그거 있잖아")
        assertEquals("core", scope.signature)
        assertTrue(scope.names.containsAll(listOf("device_read", "todo_read", "schedule_read", "weather_current", "location_current")))
        // Anything that needs more can still be repaired once by widen(), so this is not a dead end.
        assertEquals("core+device", ToolSchemaScope.widen(scope, "device_brightness")?.signature)
    }

    @Test fun classificationReadsOnlyTheUtteranceSoReferenceDataCannotGrowTheToolSet() {
        // Reference data and history never reach the classifier; a command-shaped sentence inside
        // remembered text therefore cannot add a group. This asserts the boundary, not a prompt.
        assertEquals("core+context", ToolSchemaScope.scopeFor("오늘 날씨 알려줘").signature)
        assertFalse("core+display" == ToolSchemaScope.scopeFor("날씨 알려줘").signature)
    }

    @Test fun renderedPrefixIsByteStableAndAWiderScopeExtendsANarrowerOne() {
        // Groq prompt caching needs an exact prefix match, so the same scope must serialize to the
        // same bytes and a wider scope must extend - not rewrite - the narrower text.
        val core = prompt(ToolSchemaScope.of())
        assertEquals(core, prompt(ToolSchemaScope.of()))
        val device = prompt(ToolSchemaScope.of(ToolSchemaScope.Group.DEVICE))
        val deviceOrganizer = prompt(ToolSchemaScope.of(ToolSchemaScope.Group.DEVICE, ToolSchemaScope.Group.ORGANIZER))
        assertTrue(device.startsWith(core))
        assertTrue(deviceOrganizer.startsWith(device))
        assertTrue(prompt(ToolSchemaScope.full()).startsWith(core))
        // Nothing volatile (clock, id, per-request data) may enter the cached part.
        assertFalse(core.contains("automaticContext"))
        assertFalse(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-").containsMatchIn(core))
        assertEquals(core.indexOf("device_read"), device.indexOf("device_read"))
    }

    @Test fun requestedToolsAppearOnceInCanonicalOrder() {
        val scope = ToolSchemaScope.of(ToolSchemaScope.Group.CONTEXT)
        val text = prompt(scope)
        // Core owns these five and CONTEXT overlaps them; each line must be emitted exactly once.
        assertEquals(1, Regex("\"name\":\"weather_current\"").findAll(text).count())
        assertEquals(1, Regex("\"name\":\"location_current\"").findAll(text).count())
        val order = listOf("device_read", "todo_read", "schedule_read", "weather_current", "location_current",
            "weather_search_cities", "weather_get", "weather_push", "memory_reference", "about_you_read")
            .map { text.indexOf("\"name\":\"$it\"") }
        assertEquals(order.sorted(), order)
        assertTrue(order.all { it >= 0 })
    }

    @Test fun scopedRequestFitsTheFreeMinuteBudgetThatTheFullSetBreaks() {
        val full = estimator.estimateTokens(prompt(ToolSchemaScope.full()))
        val weather = estimator.estimateTokens(prompt(ToolSchemaScope.of(ToolSchemaScope.Group.CONTEXT)))
        val todo = estimator.estimateTokens(prompt(ToolSchemaScope.of(ToolSchemaScope.Group.ORGANIZER)))
        val core = estimator.estimateTokens(prompt(ToolSchemaScope.of()))
        // Measured shape: 28 definitions ~4,840 tokens with the policy, core ~1,000.
        assertTrue("full=$full", full > 4_500)
        assertTrue("core=$core", core in 800..1_100)
        assertTrue("weather=$weather", weather < 2_100)
        assertTrue("todo=$todo", todo < 2_100)
        // A single tool turn sends the prefix twice. With 8,000 tokens per minute the full set
        // cannot fit even one round trip; a scoped prompt leaves room for the answer and the result.
        val answer = 512
        val roundTrip = { prefix: Int -> 2 * (prefix + answer) }
        assertTrue(roundTrip(full) > 8_000)
        assertTrue(roundTrip(weather) < 8_000)
        assertTrue(roundTrip(todo) < 8_000)
        // The saving is real, not cosmetic.
        assertTrue((full - weather) > 2_800)
    }

    @Test fun registeredToolOutsideTheScopeIsRepairedByOneWidening() {
        val scope = ToolSchemaScope.scopeFor("할 일 추가해줘")
        val raw = """{"tool":"show_notification","arguments":{"title":"알림","body":"내용"}}"""
        val miss = runCatching { SelectedModelToolTransport.decode(raw, "할 일 추가해줘", scope.names.toSet()) }
            .exceptionOrNull()
        assertTrue(miss is ToolSchemaScope.OutOfScope)
        assertEquals("show_notification", (miss as ToolSchemaScope.OutOfScope).name)
        val widened = requireNotNull(ToolSchemaScope.widen(scope, "show_notification"))
        assertEquals("core+organizer+display", widened.signature)
        assertNotNull(SelectedModelToolTransport.decode(raw, "할 일 추가해줘", widened.names.toSet()).call)
    }

    @Test fun toolOutsideTheAllowlistIsNeverRepaired() {
        val scope = ToolSchemaScope.scopeFor("할 일 추가해줘")
        assertNull(ToolSchemaScope.widen(scope, "record_query"))
        assertNull(ToolSchemaScope.widen(scope, "made_up_tool"))
        val failure = runCatching {
            SelectedModelToolTransport.decode("""{"tool":"record_query","arguments":{}}""", "할 일 추가해줘", scope.names.toSet())
        }.exceptionOrNull()
        assertFalse(failure is ToolSchemaScope.OutOfScope)
        assertTrue(failure is IllegalArgumentException)
    }

    @Test fun aToolTurnRepairsOneMissAndKeepsThePrefixSmallerThanTheFullSet() {
        val server = MockWebServer()
        fun response(content: String) = MockResponse().setBody(JSONObject().put("model", "test-model").put("choices",
            org.json.JSONArray().put(JSONObject().put("finish_reason", "stop").put("message", JSONObject().put("content", content)))).toString())
        // 1) a tool this utterance's scope did not describe, 2) the same call after the bounded
        // widening, 3) the final answer.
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
            inference.submit("scope-1", profile, "할 일 추가해줘", "", null, null, { true },
                toolExecutor = { name, args, allowed, completion ->
                    assertEquals("show_notification", name); assertTrue(allowed()); calls.incrementAndGet()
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
            // The first request carries only core + organizer: the display schema is absent.
            assertFalse(first.contains("\"name\":\"show_notification\""))
            assertTrue(first.contains("\"name\":\"todo_add\""))
            // After the widening the same conversation is repeated with the display group added.
            assertTrue(second.contains("\"name\":\"show_notification\""))
            assertTrue(second.contains("\"name\":\"todo_add\""))
            assertTrue(second.startsWith(first.substringBefore("{\"name\"")))
            // The tool result round keeps the widened prefix and appends the result last.
            assertTrue(third.contains("\"name\":\"show_notification\""))
            val thirdMessages = JSONObject(thirdBody).getJSONArray("messages")
            val last = thirdMessages.getJSONObject(thirdMessages.length() - 1)
            assertEquals("user", last.getString("role"))
            assertTrue(last.getString("content").startsWith("아래는 앱에서 반환한 도구 결과"))
            // The tool turn never pays for all 28 definitions.
            val fullChars = prompt(ToolSchemaScope.full()).length
            assertTrue("first=${first.length} full=$fullChars", first.length < fullChars * 3 / 4)
        } finally {
            inference.close()
            server.shutdown()
        }
    }
}
