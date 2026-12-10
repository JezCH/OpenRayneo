// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shared transport must keep its existing behaviour for every endpoint that is not a
 * managed free provider, and still report provider usage and status to the caller. */
class SelectedModelTransportTest {
    private val profile = AiModelSelection.Profile(
        "custom-12345678-1234-1234-1234-123456789abc", "Local", "http://127.0.0.1:9/v1", "test-model", "")

    @Test fun explicitResponsesProfileUsesExistingTransportWithoutSubscriptionOrFallback() {
        val server = MockWebServer()
        val complete = """{"status":"completed","model":"m","output":[{"type":"reasoning"},{"type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"ok"}]}],"usage":{"input_tokens":11,"output_tokens":3}}"""
        server.enqueue(MockResponse().setBody(complete))
        server.start()
        try {
            val chosen = profile.copy(url = server.url("/v1").toString(), apiProtocol = AiModelSelection.ApiProtocol.RESPONSES)
            val messages = JSONArray().put(JSONObject().put("role", "system").put("content", "instruction"))
                .put(JSONObject().put("role", "user").put("content", "hi"))
            val request = SelectedModelTransport.request(chosen, messages)
            assertEquals("/v1/responses", request.url.encodedPath)
            assertNull(request.header("Authorization"))
            assertNull(request.tag(FreeModelAdmission.Reservation::class.java))
            val body = JSONObject(bodyOf(request))
            assertEquals(setOf("model", "stream", "store", "input", "max_output_tokens"), body.keys().asSequence().toSet())
            assertEquals("developer", body.getJSONArray("input").getJSONObject(0).getString("role"))
            assertEquals(false, body.getBoolean("stream"))
            assertEquals(false, body.getBoolean("store"))
            assertEquals(512, body.getInt("max_output_tokens"))
            OkHttpClient().newCall(request).execute().use {
                val answer = SelectedModelTransport.read(it)
                assertEquals("ok", answer.text)
                assertEquals(14, answer.usage?.total)
            }
            for (bad in listOf(complete.replace("\"status\":\"completed\"", "\"status\":\"incomplete\""),
                """{"status":"completed","output":[{"type":"function_call"}]}""",
                """{"status":"completed","output":[{"type":"message","role":"assistant","status":"completed","content":[{"type":"refusal","refusal":"no"}]}]}""",
                """{"status":"completed","output":[]}""", """{"status":"completed"}""")) {
                server.enqueue(MockResponse().setBody(bad))
                OkHttpClient().newCall(SelectedModelTransport.request(chosen, messages)).execute().use {
                    assertTrue(runCatching { SelectedModelTransport.read(it) }.isFailure)
                }
            }
            val free = chosen.copy(url = "https://api.groq.com/openai/v1", model = "openai/gpt-oss-120b", key = "test-key")
            assertEquals(FreeModelAdmission.Kind.BLOCKED, SelectedModelTransport.routeOf(free).kind)
            assertTrue(runCatching { SelectedModelTransport.request(free, messages) }.isFailure)
            assertTrue(runCatching { chosen.copy(url = "https://example.com/v1/chat/completions", key = "test-key").requestUrl() }.isFailure)
            val directGpt = chosen.copy(id = AiModelSelection.GPT, url = AiModelSelection.GPT_URL, key = "test-key")
            assertEquals("Bearer test-key", SelectedModelTransport.request(directGpt, messages).header("Authorization"))
        } finally { server.shutdown() }
    }

    @Test fun ordinaryResponsesSseUsesTerminalOutputAndNeverReplaysTheRequest() {
        val server = MockWebServer()
        val complete = """{"status":"completed","model":"m","output":[{"type":"reasoning"},{"type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"최종"}]}],"usage":{"input_tokens":11,"output_tokens":3}}"""
        val partial = """{"type":"response.output_text.delta","delta":"discarded draft"}"""
        val terminal = """{"type":"response.completed","response":$complete}"""
        fun frame(event: String) = "data: $event\r\n\r\n"
        fun sse(value: String) = MockResponse().setHeader("Content-Type", "text/event-stream; charset=utf-8").setBody(value)
        server.start()
        try {
            val chosen = profile.copy(url = server.url("/v1").toString(), apiProtocol = AiModelSelection.ApiProtocol.RESPONSES_SSE)
            val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "hi"))
            val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
            val request = SelectedModelTransport.request(chosen, messages)
            assertEquals("/v1/responses", request.url.encodedPath)
            assertEquals("text/event-stream, application/json", request.header("Accept"))
            assertTrue(JSONObject(bodyOf(request)).getBoolean("stream"))
            server.enqueue(sse(": heartbeat\r\n\r\n" + frame(partial) + "event: response.completed\r\n" + frame(terminal)))
            client.newCall(request).execute().use {
                val observed = mutableListOf<Boolean>()
                val previews = mutableListOf<String>()
                val answer = SelectedModelTransport.readWithPreview(it, { previews.add(it) }) { delta -> observed.add(delta) }
                assertTrue(previews.isEmpty())
                assertEquals(listOf(true, false), observed)
                assertEquals("최종", answer.text)
                assertEquals(14, answer.usage?.total)
            }
            // JSON fallback is a complete response to the same request, not another call.
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(complete))
            client.newCall(SelectedModelTransport.request(chosen, messages)).execute().use {
                val observed = mutableListOf<Boolean>()
                assertEquals("최종", SelectedModelTransport.read(it) { delta -> observed.add(delta) }.text)
                assertEquals(listOf(false), observed)
            }
            val rejected = listOf(
                frame(partial),
                frame(partial) + frame("""{"type":"response.completed","response":{"status":"completed"}}"""),
                frame(partial) + frame("""{"type":"response.incomplete"}"""),
                frame(partial) + frame("""{"type":"response.cancelled"}"""),
                frame(partial) + frame("""{"type":"response.failed","response":{"error":{"message":"private-example"}}}"""),
                frame(partial) + frame("""{"type":"response.output_item.added","item":{"type":"function_call"}}""") + frame(terminal),
                frame(partial) + "event: response.failed\r\n" + frame(terminal),
                frame("""{"type":"response.output_text.delta","delta":42}""") + frame(terminal),
                frame(partial) + frame(terminal.replace("\"status\":\"completed\"", "\"status\":\"incomplete\"")),
                frame(partial) + frame(terminal.replace("\"status\":\"completed\"", "\"status\":\"completed\",\"error\":{\"message\":\"private-example\"}")),
                frame(partial) + frame(terminal.replace("\"output\":[", "\"output\":null,\"output\":[")),
                frame(partial) + "data: $terminal\r\n"
            )
            for (bad in rejected) {
                server.enqueue(sse(bad))
                client.newCall(SelectedModelTransport.request(chosen, messages)).execute().use {
                    val failure = runCatching { SelectedModelTransport.read(it) }.exceptionOrNull()
                    assertTrue(bad, failure != null)
                    assertTrue(!failure?.message.orEmpty().contains("private-example"))
                }
            }
            val invalidBytes = okio.Buffer().writeUtf8("data: {\"type\":\"response.output_text.delta\",\"delta\":\"")
                .writeByte(0xc3).writeByte(0x28).writeUtf8("\"}\n\n" + frame(terminal))
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(invalidBytes))
            client.newCall(SelectedModelTransport.request(chosen, messages)).execute().use {
                assertTrue(runCatching { SelectedModelTransport.read(it) }.isFailure)
            }
            assertEquals(3 + rejected.size, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun unmanagedEndpointCarriesNoReservationAndReportsUsage() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"model":"m","choices":[{"finish_reason":"stop",""" +
            """"message":{"content":"ok"}}],"usage":{"prompt_tokens":11,"completion_tokens":3}}"""))
        server.start()
        try {
            val chosen = profile.copy(url = server.url("/v1").toString())
            val request = SelectedModelTransport.request(chosen, JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
            assertNull(request.tag(FreeModelAdmission.Reservation::class.java))
            OkHttpClient().newCall(request).execute().use { response ->
                val answer = SelectedModelTransport.read(response)
                assertEquals("ok", answer.text)
                assertEquals(11, answer.usage?.promptTokens)
                assertEquals(3, answer.usage?.completionTokens)
                assertEquals(14, answer.usage?.total)
            }
            val body = JSONObject(requireNotNull(server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)).body.readUtf8())
            assertEquals(setOf("model", "stream", "messages"), body.keys().asSequence().toSet())
        } finally {
            server.shutdown()
        }
    }

    @Test fun aFreeRouteReservesAndSendsTheSameAnswerBudget() {
        val chosen = profile.copy(url = "https://api.groq.com/openai/v1", model = "openai/gpt-oss-120b", key = "test-key")
        val request = SelectedModelTransport.request(chosen,
            JSONArray().put(JSONObject().put("role", "user").put("content", "안녕")))
        val reservation = requireNotNull(request.tag(FreeModelAdmission.Reservation::class.java))
        val body = JSONObject(bodyOf(request))
        assertEquals(512, reservation.answerTokens)
        assertEquals("the request may produce exactly what was reserved", 512, body.getInt("max_completion_tokens"))
        // The estimate covers the body that is actually sent, cap parameter included.
        assertEquals(FreeModelAdmission().estimateTokens(bodyOf(request)) + 512, reservation.tokens)
    }

    @Test fun aLongerAnswerBudgetIsClampedToTheProviderCeiling() {
        val chosen = profile.copy(url = "https://api.groq.com/openai/v1", model = "openai/gpt-oss-120b", key = "test-key")
        val request = SelectedModelTransport.request(chosen,
            JSONArray().put(JSONObject().put("role", "user").put("content", "안녕")), 9_000)
        val reservation = requireNotNull(request.tag(FreeModelAdmission.Reservation::class.java))
        assertEquals(2_048, reservation.answerTokens)
        assertEquals(2_048, JSONObject(bodyOf(request)).getInt("max_completion_tokens"))
    }

    @Test fun anEndpointWithoutAVerifiedCapSendsNoOutputParameter() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"model":"m","choices":[{"finish_reason":"stop",""" +
            """"message":{"content":"ok"}}],"usage":{"prompt_tokens":1,"completion_tokens":1}}"""))
        server.start()
        try {
            val chosen = profile.copy(url = server.url("/v1").toString())
            val request = SelectedModelTransport.request(chosen,
                JSONArray().put(JSONObject().put("role", "user").put("content", "hi")), 9_000)
            assertEquals(setOf("model", "stream", "messages"), JSONObject(bodyOf(request)).keys().asSequence().toSet())
        } finally {
            server.shutdown()
        }
    }

    @Test fun aTruncatedAnswerIsNotReportedAsAFinishedOne() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"model":"m","choices":[{"finish_reason":"length",""" +
            """"message":{"content":"잘린 답변"}}],"usage":{"prompt_tokens":11,"completion_tokens":512}}"""))
        server.start()
        try {
            val chosen = profile.copy(url = server.url("/v1").toString())
            val request = SelectedModelTransport.request(chosen,
                JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
            OkHttpClient().newCall(request).execute().use { response ->
                val error = runCatching { SelectedModelTransport.read(response) }.exceptionOrNull()
                assertTrue(error?.message.orEmpty().contains("상한에서 잘렸습니다"))
            }
        } finally {
            server.shutdown()
        }
    }

    private fun bodyOf(request: okhttp3.Request): String {
        val buffer = okio.Buffer()
        requireNotNull(request.body).writeTo(buffer)
        return buffer.readUtf8()
    }

    // ---- a refused proposal says why in a fixed code the inference loop can recover from

    @Test fun aRefusedProposalCarriesItsCodeAndGuidance() {
        fun rejected(raw: String, question: String = "청라 버거킹까지 걸어서 길 안내해줘"): ProposalRejected =
            runCatching { SelectedModelToolTransport.decode(raw, question) }.exceptionOrNull() as? ProposalRejected
                ?: throw AssertionError("expected a typed rejection for $raw")
        assertEquals("missing_argument", rejected("""{"tool":"todo_add","arguments":{}}""").code)
        assertEquals("argument_type", rejected("""{"tool":"device_read","arguments":{"bogus":1}}""").code)
        assertEquals("argument_type", rejected("""{"tool":"memory_reference","arguments":{"query":"회의","matchMode":"anything"}}""").code)
        assertEquals("related", SelectedModelToolTransport.decode(
            """{"tool":"memory_reference","arguments":{"query":"회의","matchMode":"related"}}""", "회의 기록 찾아줘").call?.arguments?.getString("matchMode"))
        assertEquals("arguments_json", rejected("""{"tool":"device_read","arguments":"bogus"}""").code)
        assertEquals("unknown_tool", rejected("""{"tool":"format_disk","arguments":{}}""").code)
        assertEquals("envelope", rejected("""{"answer":"답","tool":"device_read"}""").code)
        assertEquals("envelope", rejected("""{"tool":"device_read","arguments":{}} trailing""").code)
        // The destination the utterance never states is the case users meet: guidance asks for a
        // question to the user and forbids guessing the tool call again.
        val navigation = rejected("""{"tool":"native_navigation_start","arguments":{"destination":"버거킹 청라점"}}""",
            "어거킹총아점으로 길 안내해줘")
        assertEquals("navigation_destination", navigation.code)
        assertTrue(navigation.guidance, navigation.guidance.contains("사용자에게 정확한 목적지나 이동 방식을 한 번 확인"))
        // An empty or answer-only failure is not a proposal: no recovery round may be spent on it.
        val empty = runCatching { SelectedModelToolTransport.decode("", "질문") }.exceptionOrNull()
        assertTrue(empty is IllegalArgumentException)
        assertNull(empty as? ProposalRejected)
        // A registered but unadmitted tool keeps its own widen-and-retry path.
        val outOfScope = runCatching {
            SelectedModelToolTransport.decode("""{"tool":"device_read","arguments":{}}""", "질문", admitted = setOf())
        }.exceptionOrNull()
        assertTrue(outOfScope is ToolSchemaScope.OutOfScope)
    }

    @Test fun declaredSkillChoicesAreCheckedBeforeRemoteExecution() {
        val client = RemoteMcpClient("https://example.com/mcp", "")
        try {
            val tool = RemoteMcpClient.Tool("mode", "", """{"type":"object","properties":{"mode":{"type":"string","enum":["read","write"]}},"required":["mode"]}""")
            client.validate(tool, JSONObject().put("mode", "read"))
            assertTrue(runCatching { client.validate(tool, JSONObject().put("mode", "erase")) }.isFailure)
            val denied = RemoteMcpClient.Tool("denied", "", """{"type":"object","properties":{"value":false},"required":["value"]}""")
            assertTrue(runCatching { client.validate(denied, JSONObject().put("value", true)) }.isFailure)
            val choice = JSONObject("""{"enum":[{"x":1,"y":[true,null]}]}""")
            assertTrue(ToolArgumentSchema.declaredEnum(JSONObject("""{"y":[true,null],"x":1.0}"""), choice))
            assertTrue(!ToolArgumentSchema.declaredEnum(JSONObject("""{"x":"1","y":[true,null]}"""), choice))
            assertTrue(!ToolArgumentSchema.declaredEnum("read", JSONObject("""{"enum":null}""")))
            val array = JSONObject("""{"type":"array","items":{"type":"string","enum":["read","write"]}}""")
            assertTrue(ToolArgumentSchema.localValue(JSONArray(listOf("read","write")), array))
            assertTrue(!ToolArgumentSchema.localValue(JSONArray(listOf("erase")), array))
        } finally { client.close() }
    }

    @Test fun commandJsonDoesNotNormalizeAmbiguousOrMalformedInput() {
        val malformed = listOf(
            """{"tool":"todo_add","tool":"device_read","arguments":{}}""",
            """{"tool":"device_read","arguments":{},"\u0074ool":"device_read"}""",
            """{"tool":"device_read","arguments":{"x":{"a":1,"a":2}}}""",
            """{'tool':'device_read','arguments':{}}""",
            """{tool:"device_read",arguments:{}}""",
            """{"tool":"device_read","arguments":{},}""",
            """{"tool":"device_read","arguments":{"x":01}}""",
            """{"tool":"device_read","arguments":{"x":1.}}""",
            """{"tool":"device_read","arguments":{"x":1e999}}""",
            """{"tool":"device_read","arguments":{"x":"\uD800"}}""",
            """{"tool":"device_read","arguments":{"x":[1,,2]}}""",
            """{"tool":"device_read","arguments":{/* comment */}}""",
            """{"tool":"device_read","arguments":{}}""" + '\u0000' + "{}",
            """{"tool":"device_read","arguments":{"x":""" + "[".repeat(33) + "0" + "]".repeat(33) + "}}"
        )
        for (raw in malformed) {
            val failure = runCatching { SelectedModelToolTransport.decode(raw, "상태") }.exceptionOrNull()
            assertEquals("envelope", (failure as? ProposalRejected)?.code)
            assertTrue(runCatching { RemoteMcpClient.objectJson(raw) }.isFailure)
        }
        val valid = """{"tool":"device_read","arguments":{}}"""
        assertEquals("device_read", SelectedModelToolTransport.decode(valid, "상태").call?.name)
        assertEquals("device_read", SelectedModelToolTransport.decode("```json\n" + valid + "\n```", "상태").call?.name)
        assertEquals("안녕", SelectedModelToolTransport.decode("안녕", "질문").answer)
        val nested = RemoteMcpClient.objectJson("""{"a":[{"x":1},true,null,-0.25,2e3],"b":"한글\uD83D\uDE00"}""")
        assertEquals("한글😀", nested.getString("b"))
        assertEquals(5, nested.getJSONArray("a").length())
        assertEquals("a", RemoteMcpClient.objectJson("""{"a":"a"}""").getString("a"))
        // Strict decoding preserves real Unicode, but never repairs invalid wire bytes.
        val text = "한글😀\uFFFD"
        assertEquals(text, StrictCommandJson.decodeUtf8(text.toByteArray(Charsets.UTF_8)))
        for (bad in listOf(byteArrayOf(0x80.toByte()), byteArrayOf(0xc0.toByte(), 0xaf.toByte()),
            byteArrayOf(0xe2.toByte(), 0x82.toByte()), byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()))) {
            assertTrue(runCatching { StrictCommandJson.decodeUtf8(bad) }.isFailure)
        }
        val lines = okio.Buffer().writeUtf8("한글\r\nx\n")
        val first = StrictCommandJson.readWireLine(lines, 8)
        assertEquals("한글", first.text)
        assertEquals(8L, first.bytes)
        val second = StrictCommandJson.readWireLine(lines, 2)
        assertEquals("x", second.text)
        assertEquals(2L, second.bytes)
        assertTrue(lines.exhausted())
        assertTrue(runCatching { StrictCommandJson.readWireLine(okio.Buffer().writeUtf8("abc\n"), 3) }.isFailure)
        assertTrue(runCatching { StrictCommandJson.readWireLine(okio.Buffer().writeUtf8("abc"), 4) }.isFailure)
        assertTrue(runCatching { StrictCommandJson.readWireLine(okio.Buffer().writeByte(0x80).writeByte(10), 2) }.isFailure)
    }

    @Test fun providerSizeRejectionKeepsTheDiagnosticPrefix() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(413))
        server.start()
        try {
            val chosen = profile.copy(url = server.url("/v1").toString())
            val request = SelectedModelTransport.request(chosen, JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
            OkHttpClient().newCall(request).execute().use { response ->
                val error = runCatching { SelectedModelTransport.read(response) }.exceptionOrNull()
                assertTrue(error?.message.orEmpty().startsWith("선택 모델 응답 실패 (HTTP 413)"))
            }
        } finally {
            server.shutdown()
        }
    }

    // ---- the reply's own numbers are what the free budget learns from

    private fun headersOf(vararg headers: Pair<String, String>) =
        headers.fold(MockResponse().setResponseCode(429)) { row, (name, value) -> row.addHeader(name, value) }

    @Test fun aDecimalRetryAfterAndTheResetWindowsAreReadFromTheReply() {
        val server = MockWebServer()
        server.enqueue(headersOf(
            "Retry-After" to "2.5",
            "x-ratelimit-remaining-requests" to "0",
            "x-ratelimit-remaining-tokens" to "118",
            "x-ratelimit-limit-requests" to "30",
            "x-ratelimit-reset-requests" to "12.5s",
            "x-ratelimit-reset-tokens" to "1m30.5s",
            "x-ratelimit-limit-tokens" to "6000"))
        server.start()
        try {
            OkHttpClient().newCall(okhttp3.Request.Builder().url(server.url("/v1")).build())
                .execute().use { response ->
                    val headers = SelectedModelTransport.rateLimitHeaders(response)
                    // 2.5 seconds is a wait, and an integer-only reader loses it and reads a day.
                    assertEquals(3L, headers.retryAfterSeconds)
                    assertEquals(0, headers.remainingRequests)
                    assertEquals(118, headers.remainingTokens)
                    assertEquals(30, headers.limitRequests)
                    assertEquals(13L, headers.resetRequestsSeconds)
                    assertEquals(91L, headers.resetTokensSeconds)
                    // The token bucket's own size: 6,000 TPM, not the sheet's guessed number.
                    assertEquals(6_000, headers.limitTokens)
                }
        } finally {
            server.shutdown()
        }
    }

    @Test fun anHttpDateRetryAfterBecomesASecondsWait() {
        val at = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).plusSeconds(30)
        val asDate = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(at)
        val server = MockWebServer()
        server.enqueue(headersOf("Retry-After" to asDate))
        server.start()
        try {
            OkHttpClient().newCall(okhttp3.Request.Builder().url(server.url("/v1")).build())
                .execute().use { response ->
                    val wait = requireNotNull(SelectedModelTransport.rateLimitHeaders(response).retryAfterSeconds)
                    assertTrue("HTTP-date 는 남은 초로 읽힙니다: $wait", wait in 28..30)
                }
        } finally {
            server.shutdown()
        }
    }

    @Test fun aReplyWithoutTheseHeadersReportsNothing() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"model":"m","choices":[{"finish_reason":"stop",""" +
            """"message":{"content":"ok"}}],"usage":{"prompt_tokens":1,"completion_tokens":1}}"""))
        server.start()
        try {
            OkHttpClient().newCall(okhttp3.Request.Builder().url(server.url("/v1")).build())
                .execute().use { response ->
                    assertTrue(SelectedModelTransport.rateLimitHeaders(response).isEmpty)
                }
        } finally {
            server.shutdown()
        }
    }

    @Test fun usageRequiresBothExactNonnegativeCountersWithoutOverflow() {
        val server = MockWebServer()
        val rows = listOf(
            """{"prompt_tokens":"oops","completion_tokens":3}""",
            """{"prompt_tokens":11}""",
            """{"prompt_tokens":-1,"completion_tokens":3}""",
            """{"prompt_tokens":1.5,"completion_tokens":3}""",
            """{"prompt_tokens":2147483648,"completion_tokens":3}""",
            """{"prompt_tokens":2147483647,"completion_tokens":3}"""
        )
        rows.forEach { usage -> server.enqueue(MockResponse().setBody(
            """{"model":"m","choices":[{"finish_reason":"stop","message":{"content":"ok"}}],"usage":$usage}""")) }
        server.start()
        try {
            val chosen = profile.copy(url = server.url("/v1").toString())
            repeat(rows.size) {
                val request = SelectedModelTransport.request(chosen, JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
                OkHttpClient().newCall(request).execute().use { response ->
                    val answer = SelectedModelTransport.read(response)
                    assertEquals("ok", answer.text)
                    assertNull("invalid or incomplete usage must keep the reservation", answer.usage?.total)
                }
            }
            assertEquals(14, FreeModelAdmission.Usage(11, 3).total)
            assertEquals(3, FreeModelAdmission.Usage(0, 3).total)
            assertNull(FreeModelAdmission.Usage(null, 3).total)
            assertNull(FreeModelAdmission.Usage(Int.MAX_VALUE, 3).total)
        } finally { server.shutdown() }
    }

    @Test fun malformedModelEnvelopesCannotBecomeAnswersOrToolProposals() {
        val server = MockWebServer()
        val malformed = listOf(
            """{"choices":[{"finish_reason":"stop","message":{"content":{"tool":"device_read","arguments":{}}}}]}""",
            """{"choices":[{"finish_reason":"stop","message":{"content":"ok","tool_calls":[{}]}}]}""",
            """{"choices":[{"finish_reason":"stop","message":{"content":"ok","function_call":{"name":"todo_add"}}}]}""",
            """{"choices":[{"finish_reason":"stop","message":{"content":"ok","refusal":"no"}}]}""",
            """{"choices":[{"finish_reason":"stop","message":{"role":"user","content":"ok"}}]}""",
            """{"error":{"message":"private-example"},"choices":[{"finish_reason":"stop","message":{"content":"ok"}}]}""",
            """{"choices":[{"finish_reason":"length","finish_reason":"stop","message":{"content":"partial"}}]}""",
            """{"choices":[{"finish_reason":"stop","message":{"content":"ok"}}]} trailing"""
        )
        malformed.forEach { server.enqueue(MockResponse().setBody(it)) }
        val badWire = okio.Buffer().writeUtf8("""{"choices":[{"finish_reason":"stop","message":{"content":"""")
            .writeByte(0x80).writeUtf8(""""}}]}""")
        server.enqueue(MockResponse().setBody(badWire))
        server.start()
        try {
            val chosen = profile.copy(url = server.url("/v1").toString())
            repeat(malformed.size + 1) {
                val request = SelectedModelTransport.request(chosen, JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
                OkHttpClient().newCall(request).execute().use { response ->
                    assertTrue(runCatching { SelectedModelTransport.read(response) }.isFailure)
                }
            }
        } finally { server.shutdown() }
    }

    @Test fun subscriptionTerminalOutputOverridesDeltasAndRejectsUnfinishedOrMalformedContent() {
        val partial = """{"type":"response.output_text.delta","delta":"partial"}"""
        fun stream(vararg events: String) = okio.Buffer().writeUtf8(events.joinToString("") { "data: $it\n\n" })
        fun done(output: String) = """{"type":"response.completed","response":{"status":"completed","output":$output}}"""
        val terminal = done("""[{"type":"reasoning"},{"type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"최종 답변"}]}]""")
        assertEquals("최종 답변", SelectedModelTransport.readSubscription(stream(partial, terminal)).text)
        val bad = listOf(
            done("[]"),
            done("null"),
            done("""[{"type":"message","content":[{"type":"refusal","refusal":"no"}]}]"""),
            done("""[{"type":"message","status":"incomplete","content":[{"type":"output_text","text":"unfinished"}]}]"""),
            done("""[{"type":"message","content":[{"type":"output_text","text":{"tool":"device_read","arguments":{}}}]}]"""),
            done("""[{"type":"function_call","name":"device_read"}]"""),
            """{"type":"response.completed","response":{"status":"incomplete","status":"completed"}}""",
            """{"type":"response.cancelled"}"""
        )
        for (end in bad) assertTrue(end, runCatching { SelectedModelTransport.readSubscription(stream(partial, end)) }.isFailure)
        val terminalFailures = listOf(
            """{"type":"response.incomplete","response":{"incomplete_details":{"reason":"max_output_tokens"}}}""" to "subscription-output-limit",
            """{"type":"response.incomplete","response":{"incomplete_details":{"reason":"content_filter"}}}""" to "subscription-content-filter",
            """{"type":"response.incomplete","response":{"incomplete_details":{"reason":"max_messages"}}}""" to "subscription-message-limit",
            """{"type":"response.failed","response":{"error":{"code":"server_error","message":"private-example"}}}""" to "subscription-server-error",
            """{"type":"error","error":{"code":"subscription_sharing_usage_limit_exceeded"}}""" to "subscription-limit",
            """{"type":"response.cancelled"}""" to "subscription-cancelled",
            """{"type":"response.completed","response":{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"}}}""" to "subscription-output-limit",
            """{"type":"response.failed","response":{"error":{"code":"unknown-example","message":"private-example"}}}""" to "subscription-failed"
        )
        for ((event, category) in terminalFailures) {
            val error = checkNotNull(runCatching { SelectedModelTransport.readSubscription(stream(partial, event)) }.exceptionOrNull())
            assertEquals(category, RelayDiagnosticExport.failureCategory(error))
            assertTrue(!error.message.orEmpty().contains("private-example"))
            assertTrue(!error.message.orEmpty().contains("unknown-example"))
        }
        val earlyEnd = checkNotNull(runCatching { SelectedModelTransport.readSubscription(stream(partial)) }.exceptionOrNull())
        assertEquals("subscription-stream-ended", RelayDiagnosticExport.failureCategory(earlyEnd))
        assertTrue(runCatching { SelectedModelTransport.readSubscription(stream("""{"type":"response.output_text.delta","delta":42}""", terminal)) }.isFailure)
        // Preserve the compatible terminal-without-output route, not a plain EOF.
        val bareCompleted = """{"type":"response.completed","response":{"status":"completed"}}"""
        assertEquals("partial", SelectedModelTransport.readSubscription(stream(partial, bareCompleted)).text)
        // An unsupported intermediate output must not disappear when the server
        // sends a completed event without the authoritative output array.
        val incompatible = listOf(
            """{"type":"response.output_item.done","item":{"type":"function_call","name":"todo_add"}}""",
            """{"type":"response.refusal.delta","delta":"no"}""",
            """{"type":"response.content_part.done","part":{"type":"refusal"}}""",
            """{"type":"response.output_item.done","item":{"type":"message","status":"incomplete"}}"""
        )
        for (event in incompatible)
            assertTrue(event, runCatching { SelectedModelTransport.readSubscription(stream(partial, event, bareCompleted)) }.isFailure)
        val started = """{"type":"response.created","response":{"id":"resp_a"}}"""
        val wrongCompleted = """{"type":"response.completed","response":{"id":"resp_b","status":"completed"}}"""
        assertTrue(runCatching { SelectedModelTransport.readSubscription(stream(started, partial, wrongCompleted)) }.isFailure)
        val sameCompleted = """{"type":"response.completed","response":{"id":"resp_a","status":"completed"}}"""
        assertEquals("partial", SelectedModelTransport.readSubscription(stream(started, partial, sameCompleted)).text)
        val mismatched = okio.Buffer().writeUtf8("data: $partial\n\nevent: response.failed\ndata: $bareCompleted\n\n")
        assertTrue(runCatching { SelectedModelTransport.readSubscription(mismatched) }.isFailure)
        val named = okio.Buffer().writeUtf8("event: response.output_text.delta\ndata: $partial\n\nevent: response.completed\ndata: $bareCompleted\n\n")
        assertEquals("partial", SelectedModelTransport.readSubscription(named).text)
        val crlf = okio.Buffer().writeUtf8("data: $terminal\r\n\r\n")
        assertEquals("최종 답변", SelectedModelTransport.readSubscription(crlf).text)
        val badWire = okio.Buffer().writeUtf8("""data: {"type":"response.output_text.delta","delta":"""")
            .writeByte(0x80).writeUtf8("\"}\n\ndata: $bareCompleted\n\n")
        assertTrue(runCatching { SelectedModelTransport.readSubscription(badWire) }.isFailure)
    }

    @Test fun aNullUsageCountIsNotReadAsZeroTokens() {
        val server = MockWebServer()
        // has("prompt_tokens") is true here; reading it as 0 would report a spend of nothing and
        // hand the reservation back to the next request.
        val raw = """{"model":"m","choices":[{"finish_reason":"stop","message":{"content":"ok"}}],""" +
            """"usage":{"prompt_tokens":null,"completion_tokens":null}}"""
        server.enqueue(MockResponse().setBody(raw))
        server.start()
        try {
            val chosen = profile.copy(url = server.url("/v1").toString())
            val request = SelectedModelTransport.request(chosen,
                JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
            OkHttpClient().newCall(request).execute().use { response ->
                val usage = SelectedModelTransport.read(response).usage
                assertNull(usage?.promptTokens)
                assertNull(usage?.completionTokens)
                assertNull(usage?.total)
            }
        } finally {
            server.shutdown()
        }
    }
    @Test fun explicitResponsesEffortDoesNotChangeBudgetOrRequestReasoningSummary() {
        val base = profile.copy(apiProtocol = AiModelSelection.ApiProtocol.RESPONSES)
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "hi"))
        val original = JSONObject(bodyOf(SelectedModelTransport.request(base, messages, 512)))
        assertTrue(!original.has("reasoning"))
        for (effort in listOf(AiModelSelection.ReasoningEffort.LOW, AiModelSelection.ReasoningEffort.MEDIUM, AiModelSelection.ReasoningEffort.HIGH)) {
            val selected = base.copy(reasoningEffort = effort)
            val request = SelectedModelTransport.request(selected, messages, 512)
            val body = JSONObject(bodyOf(request))
            assertEquals(effort.wire, body.getJSONObject("reasoning").getString("effort"))
            assertEquals(1, body.getJSONObject("reasoning").length())
            body.remove("reasoning")
            assertEquals(original.toString(), body.toString())
            assertNull(request.tag(FreeModelAdmission.Reservation::class.java))
            assertTrue(runCatching { SelectedModelTransport.request(selected.copy(apiProtocol = AiModelSelection.ApiProtocol.CHAT), messages) }.isFailure)
            assertTrue(runCatching { SelectedModelTransport.request(selected.copy(id = AiModelSelection.CHATGPT_PLAN,
                apiProtocol = AiModelSelection.ApiProtocol.CHAT), messages) }.isFailure)
            assertTrue(runCatching { SelectedModelTransport.request(selected.copy(url = "https://api.groq.com/openai/v1",
                model = "openai/gpt-oss-120b", key = "test-key"), messages) }.isFailure)
        }
    }

    @Test fun directResponsesFastHintStreamsOnlyVisiblePreviewAndRequiresTerminalOutput() {
        val server = MockWebServer()
        fun event(data: String) = "data: " + data + "\n\n"
        val delta = event("""{"type":"response.output_text.delta","response_id":"r1","delta":"첫 답변"}""")
        val reason = event("""{"type":"response.reasoning_summary_text.delta","delta":"private-reason"}""")
        val terminal = event("""{"type":"response.completed","response":{"id":"r1","status":"completed","model":"m","output":[{"type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"최종 답변"}]}],"usage":{"input_tokens":11,"output_tokens":3}}}""")
        fun enqueue(body: String) { server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)) }
        server.start()
        try {
            val chosen = profile.copy(url = server.url("/v1").toString(), apiProtocol = AiModelSelection.ApiProtocol.RESPONSES)
            val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "hi"))
            val ordinary = SelectedModelTransport.request(chosen, messages)
            assertEquals(false, JSONObject(bodyOf(ordinary)).getBoolean("stream"))
            val request = SelectedModelTransport.request(chosen, messages, 512, streamHint = true)
            assertEquals("text/event-stream", request.header("Accept"))
            val body = JSONObject(bodyOf(request))
            assertEquals(true, body.getBoolean("stream"))
            assertEquals(512, body.getInt("max_output_tokens"))
            assertEquals(false, body.getBoolean("store"))
            enqueue(reason + delta + terminal)
            val seen = mutableListOf<String>()
            OkHttpClient().newCall(request).execute().use {
                val answer = SelectedModelTransport.readWithPreview(it) { text -> seen.add(text) }
                assertEquals("최종 답변", answer.text)
                assertEquals(14, answer.usage?.total)
            }
            assertEquals(listOf("첫 답변"), seen)
            for (invalid in listOf(delta,
                delta + event("""{"type":"response.completed","response":{"id":"r1","status":"completed"}}"""),
                delta + event("""{"type":"response.incomplete","response":{"id":"r1","status":"incomplete"}}"""),
                delta + terminal.replace("r1", "r2"),
                delta + event("""{"type":"response.output_item.added","item":{"type":"function_call"}}""") + terminal)) {
                enqueue(invalid)
                OkHttpClient().newCall(request).execute().use {
                    assertTrue(runCatching { SelectedModelTransport.readWithPreview(it) {} }.isFailure)
                }
            }
            val chat = SelectedModelTransport.request(profile, messages)
            assertEquals(false, JSONObject(bodyOf(chat)).getBoolean("stream"))
        } finally { server.shutdown() }
    }

    @Test fun chatFastHintUsesStrictSseTerminalAndExistingPreviewBoundary() {
        val server = MockWebServer()
        val http = OkHttpClient()
        fun event(raw: String) = "data: " + raw + "\n\n"
        val role = event("""{"id":"c1","model":"m","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"private"},"finish_reason":null}]}""")
        val first = event("""{"id":"c1","model":"m","choices":[{"index":0,"delta":{"content":"첫 답변"},"finish_reason":null}]}""")
        val second = event("""{"id":"c1","model":"m","choices":[{"index":0,"delta":{"content":" 입니다"},"finish_reason":null}]}""")
        val stop = event("""{"id":"c1","model":"m","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""")
        val usage = event("""{"id":"c1","model":"m","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":4}}""")
        val done = event("[DONE]")
        fun enqueue(raw: String, type: String = "text/event-stream") {
            server.enqueue(MockResponse().setHeader("Content-Type", type).setBody(raw))
        }
        server.start()
        try {
            val chosen = profile.copy(url = server.url("/v1").toString())
            val messages = JSONArray().put(JSONObject().put("role","user").put("content","hi"))
            val ordinary = SelectedModelTransport.request(chosen, messages)
            val request = SelectedModelTransport.request(chosen, messages, 512, streamHint = true)
            val originalBody = JSONObject(bodyOf(ordinary))
            val streamBody = JSONObject(bodyOf(request))
            assertEquals(true, streamBody.getBoolean("stream"))
            streamBody.put("stream", false)
            assertEquals(originalBody.toString(), streamBody.toString())
            assertEquals("text/event-stream", request.header("Accept"))
            enqueue(role + first + second + stop + usage + done)
            val previews = mutableListOf<String>()
            http.newCall(request).execute().use {
                val observed = mutableListOf<Boolean>()
                val answer = SelectedModelTransport.readWithPreview(it, { text -> previews.add(text) }) { delta -> observed.add(delta) }
                assertEquals(listOf(true, true, false), observed)
                assertEquals("첫 답변 입니다", answer.text)
                assertEquals("m", answer.reportedModel)
                assertEquals(14, answer.usage?.total)
            }
            assertEquals(listOf("첫 답변", "첫 답변 입니다"), previews)
            val tool = event("""{"choices":[{"delta":{"tool_calls":[{"id":"t"}]},"finish_reason":null}]}""")
            val refusal = event("""{"choices":[{"delta":{"refusal":"no"},"finish_reason":null}]}""")
            for (bad in listOf(first, first + done, first + stop, first + stop + "data: [DONE]\n",
                first + stop.replace("stop","length") + done,
                first + second.replace("c1","c2") + stop + done,
                first + second.replace("\"model\":\"m\"","\"model\":\"other\"") + stop + done,
                first + stop + second + done, first + tool + stop + done, first + refusal + stop + done,
                event("""{"choices":[{"delta":{"content":"a"}},{"delta":{"content":"b"}}]}""") + stop + done,
                event("""{"choices":[{"delta":{"content":"a","content":"b"}}]}""") + stop + done,
                stop + done)) {
                enqueue(bad)
                http.newCall(request).execute().use {
                    assertTrue(runCatching { SelectedModelTransport.readWithPreview(it) {} }.isFailure)
                }
            }
            enqueue(first + stop + done, "application/json")
            http.newCall(request).execute().use {
                assertTrue(runCatching { SelectedModelTransport.readWithPreview(it) {} }.isFailure)
            }
        } finally {
            server.shutdown()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

}
