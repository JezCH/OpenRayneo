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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * A day summary is written from the summaries its records already have, not by reading the day's
 * speech again: one request for a normal day, one record's transcript at most when that record's
 * own summary stopped short, and the day's constraints quoted from the day's own speech.
 */
class ConversationDaySummaryTest {
    private val server = MockWebServer()
    private val custom = "custom-12345678-1234-1234-1234-123456789abc"
    private lateinit var profile: AiModelSelection.Profile
    private val zone = ZoneId.systemDefault()
    private val day = "2026-12-04"

    @Before fun start() {
        server.start()
        profile = AiModelSelection.Profile(custom, "Local", server.url("/v1").toString(), "test-model", "key")
    }

    @After fun stop() { server.shutdown() }

    private fun config() = JSONObject().put(AiModelSelection.KEY, profile.id)
        .put(AiModelSelection.PROFILES, JSONArray(listOf(profile.json())).toString())

    private fun at(day: String, hour: Int, minute: Int = 0) =
        LocalDate.parse(day).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    /**
     * A record of [count] utterances from [hour]. [summary] is what its own running summary says;
     * [covered] marks how far that summary reached (null leaves the whole record uncovered).
     */
    private fun record(id: String, day: String, hour: Int, count: Int, summary: String = "",
                       covered: Boolean = true, text: String = "회의 발화"): ConversationRecord {
        val start = at(day, hour)
        val segments = (0 until count).map { index ->
            val begin = start + index * 8_000L
            SpeechSegment("$id:$index", index * 8_000L, index * 8_000L + 7_900L,
                if (index == 0) "정산 서류는 다음 주까지 제출하지 마세요" else "$text $index",
                speaker = "김철수", personId = "person-1", timelineAt = begin, timelineEndAt = begin + 7_900L,
                identityBasis = "voiceprint")
        }
        return ConversationRecord(id = id, mode = ConversationMode.DAILY, createdAt = start,
            source = ConversationSource.ALWAYS_ON, segments = segments, summary = summary,
            summaryCoveredThrough = if (covered) segments.maxOf { it.timelineEndAt } else 0L,
            audioAnchors = listOf(AudioAnchor(0, start)))
    }

    private val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
    private var blocked = false

    /** A day answer for a day request; a record answer for a transcript request. */
    private fun answering() = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            sent += request.body.clone().readUtf8()
            if (blocked) Thread.sleep(20)
            val body = JSONObject(sent.last())
            val messages = body.getJSONArray("messages")
            val content = JSONObject(messages.getJSONObject(messages.length() - 1).getString("content"))
            val answer = if (content.has("sections")) {
                JSONObject().put("summary", "일일 정리 ${content.getJSONArray("sections").length()}건")
            } else {
                val transcript = content.getJSONArray("segments")
                JSONObject().put("summary", "구간 요약 ${transcript.length()}문장")
                    .put("memories", JSONArray().put(JSONObject()
                        .put("source_ids", JSONArray().put(transcript.getJSONObject(0).getString("id")))
                        .put("subject", "현장").put("text", "정산 회의").put("kind", "사실 진술")))
            }
            return MockResponse().setBody(JSONObject().put("model", "test-model")
                .put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
                    .put("message", JSONObject().put("content", answer.toString())))).toString())
        }
    }

    private fun content(index: Int): JSONObject {
        val body = JSONObject(sent[index])
        val messages = body.getJSONArray("messages")
        return JSONObject(messages.getJSONObject(messages.length() - 1).getString("content"))
    }

    private fun measure(index: Int) = FreeModelAdmission().estimateTokens(JSONObject(sent[index]).getJSONArray("messages").toString())

    @Test fun aDayIsOneRequestBuiltFromItsRecordSummaries() {
        server.dispatcher = answering()
        val summarizer = ConversationSummarizer(budgetFor = { _, _ -> 10_000 })
        val records = listOf(
            record("r1", day, 9, 4, summary = "09:00\n외주 기성 정산을 확인했다"),
            record("r2", day, 14, 4, summary = "14:00\n감리 지적 사항을 정리했다"))
        val summary = summarizer.summarizeDay(records, day, emptyList(), config())
        assertNotNull(summary)
        assertEquals("the day is not read again", 1, server.requestCount)
        val body = content(0)
        assertEquals(day, body.getString("date"))
        val sections = body.getJSONArray("sections")
        assertEquals(2, sections.length())
        assertEquals("09:00\n외주 기성 정산을 확인했다", sections.getJSONObject(0).getString("summary"))
        assertEquals("14:00\n감리 지적 사항을 정리했다", sections.getJSONObject(1).getString("summary"))
        assertFalse("no transcript is sent for a day", JSONObject(sent[0]).toString().contains("회의 발화"))
        assertTrue(summary!!.startsWith("일일 정리 2건"))
        assertTrue("the day quotes its own constraints", summary.contains(SummaryConservation.HEADER))
        assertTrue(summary.contains("\"정산 서류는 다음 주까지 제출하지 마세요\""))
        assertTrue("the quote names where it came from", summary.contains("제약 · "))
    }

    @Test fun aRecordsQuotesAreNotSentTwiceToTheDay() {
        server.dispatcher = answering()
        val summarizer = ConversationSummarizer(budgetFor = { _, _ -> 10_000 })
        val quote = SummaryConservation.HEADER + "\n- [09:00 김철수] 제약 · \"서류는 다음 주까지 제출하지 마세요\""
        val records = listOf(record("r1", day, 9, 3, summary = "09:00\n정산 확인\n\n$quote"))
        val summary = summarizer.summarizeDay(records, day, emptyList(), config())!!
        assertEquals("09:00\n정산 확인", content(0).getJSONArray("sections").getJSONObject(0).getString("summary"))
        assertEquals("the day adds the quotes once, in its own words", 1,
            Regex(Regex.escape(SummaryConservation.HEADER)).findAll(summary).count())
    }

    @Test fun aRecordWhoseSummaryStoppedShortIsReadAloneFirst() {
        server.dispatcher = answering()
        val summarizer = ConversationSummarizer(budgetFor = { _, _ -> 10_000 })
        val records = listOf(
            record("r1", day, 9, 4, summary = "09:00\n정산 확인"),
            record("r2", day, 14, 3, summary = "", covered = false))
        val summary = summarizer.summarizeDay(records, day, emptyList(), config())!!
        assertEquals(2, server.requestCount)
        val transcript = content(0)
        assertTrue("only that record is read", transcript.has("segments"))
        assertEquals(3, transcript.getJSONArray("segments").length())
        assertEquals("r1 is not read from speech", "r2:0", transcript.getJSONArray("segments").getJSONObject(0).getString("id"))
        val sections = content(1).getJSONArray("sections")
        assertEquals("the written record keeps its own summary", "09:00\n정산 확인", sections.getJSONObject(0).getString("summary"))
        assertEquals("the read record contributes what was just written", "구간 요약 3문장",
            sections.getJSONObject(1).getString("summary"))
        assertTrue(summary.contains("일일 정리 2건"))
    }

    @Test fun aDayTooLongForOneRequestIsWrittenInPartsInTimeOrder() {
        server.dispatcher = answering()
        val summarizer = ConversationSummarizer(budgetFor = { _, _ -> 620 })
        val records = (0 until 8).map { index -> record("r$index", day, 8 + index, 3, summary = "${8 + index}:00\n기록 $index 정리") }
        val summary = summarizer.summarizeDay(records, day, emptyList(), config())!!
        assertTrue("more than one request", server.requestCount > 1)
        for (index in sent.indices) assertTrue("each part fits the ceiling: ${measure(index)}", measure(index) <= 620)
        val totals = sent.indices.filter { content(it).has("sections") }
        val contributed = totals.flatMap { index -> (0 until content(index).getJSONArray("sections").length())
            .map { content(index).getJSONArray("sections").getJSONObject(it).getString("summary") } }
        assertEquals("every record is sent once, in order", records.map { it.summary }, contributed)
        assertEquals("one line per part", totals.size,
            summary.lines().count { Regex("^\\d{2}:\\d{2}(–\\d{2}:\\d{2})?$").matches(it) })
        assertTrue(summary.contains("일일 정리"))
        assertEquals("the quotes are added once", 1, Regex(Regex.escape(SummaryConservation.HEADER)).findAll(summary).count())
    }

    @Test fun aRetryContinuesInsteadOfRewritingThePartsItAlreadyPaidFor() {
        server.dispatcher = answering()
        var asks = 0
        val summarizer = ConversationSummarizer(budgetFor = { _, _ -> 620 },
            bucketWaitFor = { _, _, _ -> asks++; if (blocked) Long.MAX_VALUE else 0L })
        val records = (0 until 8).map { index -> record("r$index", day, 8 + index, 3, summary = "${8 + index}:00\n기록 $index 정리") }
        blocked = true
        val failure = runCatching { summarizer.summarizeDay(records, day, emptyList(), config()) }.exceptionOrNull()
        assertNotNull("a limit ends the run", failure)
        assertTrue(failure!!.message.orEmpty().contains("이어서 정리"))
        val first = sent.indices.map { content(it).getJSONArray("sections").length() }
        assertTrue("some parts were written: $first", first.size in 1 until records.size)
        blocked = false
        val before = sent.size
        val summary = summarizer.summarizeDay(records, day, emptyList(), config())!!
        val second = (before until sent.size).map { content(it).getJSONArray("sections").length() }
        assertEquals("only the rest is asked for", records.size - first.sumOf { it }, second.sumOf { it })
        assertTrue(summary.contains("일일 정리"))
    }

    @Test fun aDayWithNoSpeechMakesNoRequest() {
        server.dispatcher = answering()
        val summarizer = ConversationSummarizer(budgetFor = { _, _ -> 10_000 })
        assertNull(summarizer.summarizeDay(emptyList(), day, emptyList(), config()))
        assertEquals(0, server.requestCount)
    }

    @Test fun theDayIsInTheDeviceTimezone() {
        // A record at 00:10 local time is that day's, not yesterday's.
        val record = record("r1", day, 0, 2, summary = "00:10\n야간 기록", covered = true)
        val summarizer = ConversationSummarizer(budgetFor = { _, _ -> 10_000 })
        server.dispatcher = answering()
        assertNotNull(summarizer.summarizeDay(listOf(record), day, emptyList(), config()))
        assertNull(summarizer.summarizeDay(listOf(record), "2026-12-03", emptyList(), config()))
    }

    @Test fun everyDayAnswerIsCheckedBeforeItIsStored() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                sent += request.body.clone().readUtf8()
                return MockResponse().setBody(JSONObject().put("model", "test-model")
                    .put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
                        .put("message", JSONObject().put("content", "요약입니다")))).toString())
            }
        }
        val summarizer = ConversationSummarizer(budgetFor = { _, _ -> 10_000 })
        val records = listOf(record("r1", day, 9, 3, summary = "09:00\n정산 확인"))
        val failure = runCatching { summarizer.summarizeDay(records, day, emptyList(), config()) }.exceptionOrNull()
        assertNotNull("an answer that is not the agreed JSON is not stored", failure)
        assertEquals("it is not asked again in the same run", 1, server.requestCount)
    }
}
