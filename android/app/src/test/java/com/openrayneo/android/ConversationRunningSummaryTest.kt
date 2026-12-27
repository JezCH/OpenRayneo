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
 * A summary written while the record is still growing: only the speech it has not covered yet is
 * read, each written part is handed over at once, and a free limit ends the pass without losing it.
 */
class ConversationRunningSummaryTest {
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

    private fun recording(count: Int, covered: Long = 0L, summary: String = "이전 요약",
                          memories: List<AttributedMemory> = emptyList()) = ConversationRecord(
        id = "record-1", mode = ConversationMode.MEETING, createdAt = 1_796_312_400_000L,
        segments = (0 until count).map { index ->
            SpeechSegment("record-1:c1:${index * 60000}:${index * 60000 + 59000}", index * 60_000L, index * 60_000L + 59_000L,
                "회의 ${index + 1}분 발언입니다", speaker = "김철수", personId = "person-1",
                timelineAt = 1_796_312_400_000L + index * 60_000L, identityBasis = "voiceprint")
        },
        memories = memories, summary = summary, summaryStale = true, summaryCoveredThrough = covered)

    private fun endOf(count: Int) = 1_796_312_400_000L + (count - 1) * 60_000L + 59_000L

    private val sent = java.util.concurrent.CopyOnWriteArrayList<String>()

    private fun answering() = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            sent += request.body.clone().readUtf8()
            val messages = JSONObject(sent.last()).getJSONArray("messages")
            val segments = JSONObject(messages.getJSONObject(messages.length() - 1).getString("content")).getJSONArray("segments")
            val answer = JSONObject()
                .put("summary", "구간 요약 ${segments.length()}문장")
                .put("memories", JSONArray().put(JSONObject()
                    .put("source_ids", JSONArray().put(segments.getJSONObject(0).getString("id")))
                    .put("subject", "회의").put("text", "발언이 있었음").put("kind", "사실 진술")))
            return MockResponse().setBody(JSONObject().put("model", "test-model")
                .put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
                    .put("message", JSONObject().put("content", answer.toString())))).toString())
        }
    }

    private fun idsIn(index: Int): List<String> {
        val messages = JSONObject(sent[index]).getJSONArray("messages")
        val segments = JSONObject(messages.getJSONObject(messages.length() - 1).getString("content")).getJSONArray("segments")
        return (0 until segments.length()).map { segments.getJSONObject(it).getString("id") }
    }

    @Test fun onlyTheSpeechAfterTheBoundaryIsRead() {
        server.dispatcher = answering()
        val record = recording(6, covered = endOf(3))
        val parts = mutableListOf<ConversationSummarizer.RunningPart>()
        val summarizer = ConversationSummarizer(budgetFor = { _, _ -> 10_000 })
        val outcome = summarizer.coverTail(record, emptyList(), config()) { part -> parts += part; true }
        assertEquals(1, server.requestCount)
        assertEquals("only the three uncovered minutes are sent", record.segments.drop(3).map { it.id }, idsIn(0))
        assertTrue(outcome.done)
        assertEquals(1, outcome.written)
        val part = parts.single()
        assertEquals("the boundary moves to the last word written", endOf(6), part.coveredThrough)
        assertTrue("a running part says when it was said", part.text.lines().first().matches(Regex("^\\d{2}:\\d{2}(–\\d{2}:\\d{2})?$")))
        assertEquals(record.segments.drop(3).map { it.id }, part.segmentIds)
        assertEquals(1, part.memories.size)
    }

    @Test fun aMinuteWithoutNewSpeechMakesNoRequest() {
        server.dispatcher = answering()
        val summarizer = ConversationSummarizer(budgetFor = { _, _ -> 10_000 })
        var commits = 0
        val outcome = summarizer.coverTail(recording(4, covered = endOf(4)), emptyList(), config()) { commits++; true }
        assertEquals("nothing new is said, so nothing is sent", 0, server.requestCount)
        assertEquals(0, commits)
        assertTrue(outcome.idle)
        assertTrue(outcome.done)
    }

    @Test fun aLongTailIsWrittenInPartsAndEachPartLandsAtOnce() {
        server.dispatcher = answering()
        val record = recording(12)
        val parts = mutableListOf<ConversationSummarizer.RunningPart>()
        val pauses = mutableListOf<Long>()
        var asks = 0
        val summarizer = ConversationSummarizer(
            budgetFor = { _, _ -> 1_500 },
            bucketWaitFor = { _, _, _ -> asks++; if (asks % 2 == 1) 60_000L else 0L },
            pauseFor = { pauses += it })
        val outcome = summarizer.coverTail(record, emptyList(), config()) { part -> parts += part; true }
        assertTrue("a 12-minute tail needs more than one part", parts.size > 1)
        assertTrue(outcome.done)
        assertEquals(parts.size, outcome.written)
        assertEquals("every utterance is read once", record.segments.map { it.id }, (0 until server.requestCount).flatMap(::idsIn))
        assertEquals("a minute is waited for between parts", parts.size - 1, pauses.size)
        assertTrue(pauses.all { it == 60_000L })
        assertEquals("the boundary only moves forward", parts.map { it.coveredThrough }.sorted(), parts.map { it.coveredThrough })
        assertEquals(endOf(12), parts.last().coveredThrough)
        assertTrue("every part carries its own time range", parts.all { part -> part.text.lines().first().matches(Regex("^\\d{2}:\\d{2}(–\\d{2}:\\d{2})?$")) })
    }

    @Test fun aPartWhoseSpeechChangedWhileTheModelAnsweredIsNotSaved() {
        server.dispatcher = answering()
        val record = recording(3)
        var asked = 0
        val summarizer = ConversationSummarizer(budgetFor = { _, _ -> 10_000 })
        val outcome = summarizer.coverTail(record, emptyList(), config()) { asked++; false }
        assertEquals(1, asked)
        assertFalse(outcome.done)
        assertEquals("nothing landed", 0, outcome.written)
        assertEquals(null, outcome.stop)
    }

    @Test fun aFreeLimitAfterAPartKeepsItAndSaysItContinuesLater() {
        server.dispatcher = answering()
        val record = recording(12)
        val parts = mutableListOf<ConversationSummarizer.RunningPart>()
        var asks = 0
        val summarizer = ConversationSummarizer(
            budgetFor = { _, _ -> 1_500 },
            bucketWaitFor = { _, _, _ -> asks++; Long.MAX_VALUE })
        val outcome = summarizer.coverTail(record, emptyList(), config()) { part -> parts += part; true }
        assertEquals("the first part was already paid for and kept", 1, parts.size)
        assertEquals(1, outcome.written)
        assertFalse(outcome.done)
        assertNotNull(outcome.message)
        assertTrue(outcome.message!!.contains("1구간까지 정리했습니다"))
        assertTrue(outcome.message!!.contains("이어서 정리"))
        assertEquals("no doomed request follows the limit", 1, server.requestCount)
    }

    @Test fun theFirstPartOfAnUncoveredRecordKeepsTheWholeRecordShape() {
        server.dispatcher = answering()
        val summarizer = ConversationSummarizer(budgetFor = { _, _ -> 10_000 })
        val parts = mutableListOf<ConversationSummarizer.RunningPart>()
        summarizer.coverTail(recording(3, summary = ""), emptyList(), config()) { parts += it; true }
        assertEquals("no time label when one part is the whole record", "구간 요약 3문장", parts.single().text)
    }

    @Test fun whatAnEarlierPartAlreadySaidStaysInTheSummary() {
        server.dispatcher = answering()
        val before = AttributedMemory(id = "m1", sourceIds = listOf("record-1:c1:0:59000"), speakerId = "person-1",
            subjectId = null, subject = "회의", text = "발언이 있었음", kind = "사실 진술")
        val record = recording(4, covered = endOf(2), summary = "1분–2분 정리", memories = listOf(before))
        val parts = mutableListOf<ConversationSummarizer.RunningPart>()
        val summarizer = ConversationSummarizer(budgetFor = { _, _ -> 10_000 })
        summarizer.coverTail(record, emptyList(), config()) { parts += it; true }
        val part = parts.single()
        val saved = SummaryPartCommit.apply(record, "rolling",
            SummaryPartCommit.Part(part.text, part.memories, part.coveredThrough, part.segmentIds, part.fingerprint))!!
        assertEquals("the same fact said again is one memory", 1, saved.memories.size)
        assertEquals("both utterances are its source", 2, saved.memories.single().sourceIds.size)
        assertEquals("the part covers the speech after the earlier text", endOf(4), part.coveredThrough)
    }
}
