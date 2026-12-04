// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * One record's summary on a free tier: the request carries the transcript, a long record is
 * written in parts that each fit the model's own ceiling, the parts are joined without another
 * model call, and what must not be lost is quoted from the record.
 */
class ConversationSummarizerTest {
    private val server = MockWebServer()
    private val custom = "custom-12345678-1234-1234-1234-123456789abc"
    private lateinit var profile: AiModelSelection.Profile

    @Before fun start() {
        server.start()
        profile = AiModelSelection.Profile(custom, "Local", server.url("/v1").toString(), "test-model", "key")
    }

    @After fun stop() { server.shutdown() }

    private fun config() = JSONObject().put(AiModelSelection.KEY, profile.id)
        .put(AiModelSelection.PROFILES, JSONArray(listOf(profile.json())).toString())

    private fun recording(count: Int, text: String = "현장에서 외주 업체와 기성 정산 회의를 했고 다음 주까지 서류를 정리했습니다",
                          constrain: Boolean = false) = ConversationRecord(
        id = "record-1", mode = ConversationMode.MEETING, createdAt = 1_796_312_400_000L,
        segments = (0 until count).map { index ->
            SpeechSegment("record-1:c1:${index * 8000}:${index * 8000 + 7900}", index * 8000L, index * 8000L + 7900L,
                if (constrain && index == 4) "서류는 다음 주까지 제출하지 마세요" else text,
                speaker = "김철수", personId = "person-1", words = (0 until 8).map { SpeechWord("단어$it", 0, 100) },
                timelineAt = 1_796_312_400_000L + index * 8000L, identityBasis = "voiceprint")
        },
        summary = "이전 요약", summaryStale = true)

    /** Every request body exactly as it was sent (the server consumes its own copy). */
    private val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** Set by a test that wants the free bucket to close after a given number of parts. */
    private var firstRun = false
    private var blocked = false

    /** Answers each request from the segments it actually received. */
    private fun answering(memoryId: (JSONArray) -> String = { segments -> segments.getJSONObject(0).getString("id") }) =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                sent += request.body.clone().readUtf8()
                if (firstRun && sent.size >= 2) blocked = true
                val body = JSONObject(sent.last())
                val messages = body.getJSONArray("messages")
                val content = JSONObject(messages.getJSONObject(messages.length() - 1).getString("content"))
                val segments = content.getJSONArray("segments")
                val answer = JSONObject()
                    .put("summary", "구간 요약 ${segments.length()}문장")
                    .put("memories", JSONArray().put(JSONObject()
                        .put("source_ids", JSONArray().put(memoryId(segments)))
                        .put("subject", "현장").put("text", "정산 회의가 있었음").put("kind", "사실 진술")))
                return MockResponse().setBody(JSONObject().put("model", "test-model")
                    .put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
                        .put("message", JSONObject().put("content", answer.toString())))).toString())
            }
        }

    private fun bodyOf(index: Int) = JSONObject(sent[index])

    private fun segmentsOf(body: JSONObject): JSONArray {
        val messages = body.getJSONArray("messages")
        return JSONObject(messages.getJSONObject(messages.length() - 1).getString("content")).getJSONArray("segments")
    }

    private fun measure(body: JSONObject) = FreeModelAdmission().estimateTokens(body.getJSONArray("messages").toString())

    @Test fun aRecordThatFitsIsOneRequestWithTheSameAnswer() {
        server.dispatcher = answering()
        var askedBucket = 0
        val pauses = mutableListOf<Long>()
        val summarizer = ConversationSummarizer(
            budgetFor = { _, _ -> 10_000 },
            bucketWaitFor = { _, _, _ -> askedBucket++; 0L },
            pauseFor = { pauses += it })
        val result = summarizer.summarize(recording(3), emptyList(), config())
        assertEquals(1, server.requestCount)
        assertEquals("a single request never paces", 0, askedBucket)
        assertTrue(pauses.isEmpty())
        assertFalse(result.summaryStale)
        assertEquals("구간 요약 3문장", result.summary)
        assertEquals(1, result.memories.size)
        val body = bodyOf(0)
        val sent = segmentsOf(body).getJSONObject(0)
        assertFalse("the recognizer's word timings are not the transcript", sent.has("words"))
        assertEquals("record-1:c1:0:7900", sent.getString("id"))
        assertEquals("voiceprint", sent.getString("identityBasis"))
        assertTrue(body.toString().contains("JSON 반환"))
    }

    @Test fun aLongRecordIsWrittenInPartsThatEachFitTheCeiling() {
        server.dispatcher = answering()
        val pauses = mutableListOf<Long>()
        var asks = 0
        val summarizer = ConversationSummarizer(
            budgetFor = { _, _ -> 1_500 },
            bucketWaitFor = { _, _, _ -> asks++; if (asks == 1) 0L else if (asks % 2 == 0) 60_000L else 0L },
            pauseFor = { pauses += it })
        val record = recording(12)
        val result = summarizer.summarize(record, emptyList(), config())
        val bodies = (0 until server.requestCount).map { bodyOf(it) }
        assertTrue("a 12-utterance record needs more than one part", bodies.size > 1)
        val sentIds = bodies.flatMap { body -> segmentsOf(body).let { list -> (0 until list.length()).map { list.getJSONObject(it).getString("id") } } }
        assertEquals("every utterance is sent once, in order", record.segments.map { it.id }, sentIds)
        for (body in bodies) assertTrue("each part stays inside the ceiling: ${measure(body)}", measure(body) <= 1_500)
        assertEquals("one minute waited per extra part", bodies.size - 1, pauses.size)
        assertTrue(pauses.all { it == 60_000L })
        assertFalse(result.summaryStale)
        assertEquals(bodies.size, result.summary.lines().count { line -> Regex("^\\d{2}:\\d{2}(–\\d{2}:\\d{2})?$").matches(line) })
        assertEquals("each part's own summary is kept, in order", bodies.size,
            result.summary.lines().count { Regex("^구간 요약 \\d+문장$").matches(it) })
        assertEquals("the same fact from two parts is one memory", 1, result.memories.size)
    }

    @Test fun aLimitThatWaitingCannotLiftEndsTheRunAfterOnePart() {
        server.dispatcher = answering()
        var asks = 0
        val summarizer = ConversationSummarizer(
            budgetFor = { _, _ -> 1_500 },
            bucketWaitFor = { _, _, _ -> asks++; if (asks == 1) 0L else Long.MAX_VALUE })
        val failure = runCatching { summarizer.summarize(recording(12), emptyList(), config()) }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure!!.message.orEmpty().contains("이어서 요약할 수 없습니다"))
        assertTrue(failure.message.orEmpty().contains("이전 요약은 그대로"))
        assertEquals("no further free request is sent", 1, server.requestCount)
    }

    @Test fun aSentenceLargerThanOneRequestIsRefusedBeforeAnyCall() {
        val long = SpeechSegment("record-1:c1:0:59000", 0, 59_000, "가".repeat(5_000), speaker = "김철수",
            timelineAt = 1_796_312_400_000L)
        val summarizer = ConversationSummarizer(budgetFor = { _, _ -> 1_500 })
        val failure = runCatching {
            summarizer.summarize(recording(1).copy(segments = listOf(long)), emptyList(), config())
        }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure!!.message.orEmpty().contains("한 문장"))
        assertEquals(0, server.requestCount)
    }

    @Test fun aMemoryThatCitesAnUtteranceTheModelNeverSawIsNotStored() {
        server.dispatcher = answering(memoryId = { "record-1:c1:99999:99999" })
        val summarizer = ConversationSummarizer(budgetFor = { _, _ -> 10_000 })
        val failure = runCatching { summarizer.summarize(recording(2), emptyList(), config()) }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure!!.message.orEmpty().contains("존재하지 않는 원문"))
    }

    @Test fun aRecordTooLongForOneRunContinuesWhereItStopped() {
        firstRun = true
        blocked = false
        server.dispatcher = answering()
        val summarizer = ConversationSummarizer(
            budgetFor = { _, _ -> 1_200 },
            bucketWaitFor = { _, _, _ -> if (blocked) Long.MAX_VALUE else 0L })
        val record = recording(12)
        // The first run writes what one free allowance allows; then the bucket cannot be waited for.
        val first = runCatching { summarizer.summarize(record, emptyList(), config()) }
        assertNotNull(first.exceptionOrNull())
        val written = sent.size
        assertTrue("the first run wrote some parts: $written", written in 1 until 4)
        firstRun = false
        blocked = false
        val result = summarizer.summarize(record, emptyList(), config())
        assertFalse(result.summaryStale)
        val ids = sent.flatMap { raw -> segmentsOf(JSONObject(raw)).let { list -> (0 until list.length()).map { list.getJSONObject(it).getString("id") } } }
        assertEquals("no part is written twice and none is skipped", record.segments.map { it.id }, ids)
        assertEquals("every part's summary is present", sent.size,
            result.summary.lines().count { Regex("^구간 요약 \\d+문장$").matches(it) })
        assertEquals(1, result.memories.size)
        // A changed transcript starts over instead of reusing parts that were written before it.
        val before = sent.size
        summarizer.summarize(record.copy(segments = record.segments.dropLast(1)), emptyList(), config())
        assertEquals("the whole transcript is written again", record.segments.size - 1,
            sent.drop(before).sumOf { raw -> segmentsOf(JSONObject(raw)).length() })
    }

    @Test fun whatMustNotBeCompressedAwayIsQuotedFromTheRecordInTheMergedSummary() {
        server.dispatcher = answering()
        val summarizer = ConversationSummarizer(budgetFor = { _, _ -> 1_500 })
        val record = recording(12, constrain = true)
        val result = summarizer.summarize(record, emptyList(), config())
        assertTrue(result.summary.contains("원문 그대로 보존"))
        assertTrue(result.summary.contains("\"서류는 다음 주까지 제출하지 마세요\""))
        assertTrue("the quote names where it came from", result.summary.contains("제약 · "))
        assertTrue("the part summaries are still there", result.summary.contains("구간 요약"))
    }

    @Test fun theOneRequestThatUsedToBeSentIsRefusedByTheSameFreeBudget() {
        // The defect this slice fixes, measured on the same admission the app uses: the old body
        // (whole recognition record, 2,048 answer tokens reserved) is refused by Groq's minute.
        val admission = FreeModelAdmission()
        val route = admission.route(custom, "https://api.groq.com/openai/v1", "openai/gpt-oss-120b")
        val record = recording(40)
        val legacyMessages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", ConversationPrompts.memory))
            .put(JSONObject().put("role", "user").put("content", JSONObject()
                .put("segments", JSONArray(record.segments.map { it.json() })).toString()))
        val legacy = JSONObject().put("model", "openai/gpt-oss-120b").put("messages", legacyMessages)
            .put("max_completion_tokens", 2_048).toString()
        val refused = admission.admit(route, legacy, 2_048)
        assertTrue(refused is FreeModelAdmission.Outcome.Refused)
        assertEquals("tokens-minute", (refused as FreeModelAdmission.Outcome.Refused).code)
        // The transcript of the same record is small enough to be planned into parts it accepts.
        val transcript = JSONObject().put("segments", SummaryTranscript.payload(record.segments)).toString()
        val budget = requireNotNull(admission.inputBudget(route, 2_048))
        assertTrue("budget=$budget", admission.estimateTokens(transcript) < budget * record.segments.size)
        assertTrue("one part of the transcript fits", admission.estimateTokens(transcript) / 5 <= budget)
    }
}
