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
}
