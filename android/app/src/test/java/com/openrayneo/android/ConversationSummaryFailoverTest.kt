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
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * A summary the free lane moves to another model must be written by that model's own ceiling.
 *
 * A free provider publishes a per-minute token ceiling for the whole request, so two free models
 * accept different amounts of the same record. Before this slice the three summary paths cut the
 * transcript once, for the model the user selected, and kept those parts when a 429 moved the run
 * to a smaller model: the smaller model was then handed a part it cannot hold and refused it on
 * size (HTTP 413), which is not a quota refusal, so the whole summary failed and the free budget
 * learned a ceiling this content never had. A model that cannot hold even one sentence now has to
 * be skipped instead of asked.
 *
 * Each [Lane] below is one free connection in the walk. Its server refuses what its own published
 * ceiling would refuse (HTTP 413) and says 429 when the test makes it quota-limited, so a test that
 * passes here could not have sent a part the model's own budget excludes.
 */
class ConversationSummaryFailoverTest {
    private val lanes = mutableListOf<Lane>()
    private val servers = mutableListOf<MockWebServer>()

    @After fun stop() {
        ModelRouter.usePortForTest(null)
        servers.forEach { it.shutdown() }
    }

    /** One free connection in the walk: its own server, its own published input ceiling. */
    private inner class Lane(val model: String, val budget: Int) {
        val server = MockWebServer().also { servers += it }
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        /** How many requests this model answers before it starts refusing on quota. */
        var answers = Int.MAX_VALUE
        /** Refuse everything on quota: the same 429 a provider with no room left sends. */
        var exhausted = false
        private var requests = 0

        fun start() { server.start() }

        val profile: AiModelSelection.Profile
            get() = AiModelSelection.Profile(String.format("custom-%08x-0000-4000-8000-%012x",
                model.hashCode(), model.hashCode()), model, server.url("/v1").toString(), model, "key")

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val raw = request.body.clone().readUtf8()
                    sent += raw
                    requests++
                    val messages = JSONObject(raw).getJSONArray("messages")
                    // The provider's own published ceiling is what it enforces, answer included.
                    if (charged(messages) > budget) return MockResponse().setResponseCode(413)
                    if (exhausted || requests > answers) return MockResponse().setResponseCode(429)
                    val content = JSONObject(messages.getJSONObject(messages.length() - 1).getString("content"))
                    val answer = if (content.has("sections")) {
                        val sections = content.getJSONArray("sections")
                        JSONObject().put("summary", "일일 " + (0 until sections.length()).joinToString(",") {
                            sections.getJSONObject(it).getString("recordId")
                        })
                    } else {
                        val segments = content.getJSONArray("segments")
                        JSONObject().put("summary", "구간 ${segments.length()}문장")
                            .put("memories", JSONArray().put(JSONObject()
                                .put("source_ids", JSONArray().put(segments.getJSONObject(0).getString("id")))
                                .put("subject", "현장").put("text", "정리함").put("kind", "사실 진술")))
                    }
                    return MockResponse().setBody(JSONObject().put("model", model)
                        .put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
                            .put("message", JSONObject().put("content", answer.toString())))).toString())
                }
            }
        }

        /** What this connection charged for every body it was sent. */
        fun charged(): List<Int> = sent.map { charged(JSONObject(it).getJSONArray("messages")) }

        /** The utterances (or nothing, for a day request) of one body it received. */
        fun ids(index: Int): List<String> = idsIn(sent[index])
    }

    private fun charged(messages: JSONArray) = FreeModelAdmission().estimateTokens(messages.toString())

    private fun idsIn(raw: String): List<String> {
        val messages = JSONObject(raw).getJSONArray("messages")
        val content = JSONObject(messages.getJSONObject(messages.length() - 1).getString("content"))
        if (!content.has("segments")) return emptyList()
        val segments = content.getJSONArray("segments")
        return (0 until segments.length()).map { segments.getJSONObject(it).getString("id") }
    }

    /** The free walk this test's own sheet describes: the lanes in the order they are tried. */
    private fun route(lanes: List<Lane>) {
        val plan = ProviderPlan(1, cascade = false, quotaFailover = true,
            plans = mapOf(TaskClass.SUMMARY_MEMORY to lanes.map { lane ->
                PlannedCandidate(lane.model, lane.model, emptyList(), true, false,
                    CapabilityRegistry.Status.ACTIVE, tools = true, json = true)
            }))
        ModelRouter.usePortForTest(object : RouterPort {
            override fun plan() = plan
            override fun route(profile: AiModelSelection.Profile) = FreeModelAdmission.Route(
                profile.model, FreeModelAdmission.Kind.FREE, FreeModelAdmission.Limit(requestsPerMinute = 60), "테스트")
            override fun quota(providerId: String, modelId: String) = null
        })
    }

    private fun config(lanes: List<Lane>) = JSONObject().put(AiModelSelection.KEY, lanes.first().profile.id)
        .put(AiModelSelection.PROFILES, JSONArray(lanes.map { it.profile.json() }).toString())

    /** The summarizer as the app builds it, with each lane's own published ceiling as its budget. */
    private fun summarizer(lanes: List<Lane>) = ConversationSummarizer(
        budgetFor = { profile, _ -> lanes.first { it.model == profile.model }.budget },
        tokensFor = { _, turn, _ -> charged(turn) },
        estimateFor = { turn -> charged(turn) },
        bucketWaitFor = { _, _, _ -> 0L })

    private fun recording(count: Int, text: String = "현장에서 외주 업체와 기성 정산 회의를 했고 다음 주까지 서류를 정리했습니다") =
        ConversationRecord(
            id = "record-1", mode = ConversationMode.MEETING, createdAt = 1_796_312_400_000L,
            segments = (0 until count).map { index ->
                SpeechSegment("record-1:c1:${index * 60_000}:${index * 60_000 + 59_000}", index * 60_000L,
                    index * 60_000L + 59_000L, "$text ${index + 1}", speaker = "김철수", personId = "person-1",
                    timelineAt = 1_796_312_400_000L + index * 60_000L, identityBasis = "voiceprint")
            },
            summary = "이전 요약", summaryStale = true)

    // ---- summarize: the whole record moves to a model with a smaller ceiling

    @Test fun oneRequestStillKeepsAnOriginalRuleTheModelOmitted() {
        val lane = Lane("model-only", 12_000)
        lane.start()
        route(listOf(lane))
        val record = recording(1).let { original ->
            original.copy(segments = original.segments.map { it.copy(text = "숫자는 출처와 함께.") })
        }
        val result = summarizer(listOf(lane)).summarize(record, emptyList(), config(listOf(lane)))
        assertEquals(1, lane.sent.size)
        assertFalse(result.summaryStale)
        assertTrue(result.summary.contains("숫자는 출처와 함께."))
        assertEquals("구간 1문장", SummaryConservation.narrative(result.summary))
    }

    @Test fun aQuotaRefusalWritesTheRecordInPartsTheSmallerModelAccepts() {
        val big = Lane("model-big", 12_000).also { it.exhausted = true }
        val small = Lane("model-small", 1_500)
        listOf(big, small).forEach { it.start() }
        route(listOf(big, small))
        val record = recording(12)
        val result = summarizer(listOf(big, small)).summarize(record, emptyList(), config(listOf(big, small)))
        assertEquals("the model the user chose is asked first, once", 1, big.sent.size)
        assertTrue("the record is cut again for the smaller model: ${small.sent.size}", small.sent.size > 1)
        assertTrue("no part is beyond the smaller model's own ceiling: ${small.charged()}",
            small.charged().all { it <= small.budget })
        assertEquals("every utterance is written once, in order", record.segments.map { it.id },
            (0 until small.sent.size).flatMap { small.ids(it) })
        assertFalse(result.summaryStale)
        assertEquals("each part's own summary is kept, in order", small.sent.size,
            result.summary.lines().count { Regex("^구간 \\d+문장$").matches(it) })
    }

    @Test fun aModelThatCannotHoldOneSentenceIsNotAskedAtAll() {
        val big = Lane("model-big", 12_000).also { it.exhausted = true }
        val tiny = Lane("model-tiny", 300)
        val third = Lane("model-third", 1_500)
        listOf(big, tiny, third).forEach { it.start() }
        route(listOf(big, tiny, third))
        val record = recording(12)
        val result = summarizer(listOf(big, tiny, third)).summarize(record, emptyList(), config(listOf(big, tiny, third)))
        assertEquals("a model that cannot hold one sentence is never asked", 0, tiny.sent.size)
        assertEquals("the next model that can writes the whole record", record.segments.map { it.id },
            (0 until third.sent.size).flatMap { third.ids(it) })
        assertFalse(result.summaryStale)
    }

    @Test fun whenNoFreeModelCanHoldTheRecordTheOriginalRefusalStands() {
        val big = Lane("model-big", 12_000).also { it.exhausted = true }
        val tiny = Lane("model-tiny", 300)
        listOf(big, tiny).forEach { it.start() }
        route(listOf(big, tiny))
        val failure = runCatching {
            summarizer(listOf(big, tiny)).summarize(recording(12), emptyList(), config(listOf(big, tiny)))
        }.exceptionOrNull()
        assertNotNull("the run fails as it did before", failure)
        assertTrue("the provider's own 429 is what the caller sees: ${failure!!.message}",
            failure.message.orEmpty().contains("429"))
        assertEquals("the model that cannot hold a sentence paid nothing", 0, tiny.sent.size)
    }

    // ---- coverTail: the parts already committed, then the rest re-cut
    @Test fun aRunningSummaryRecutsWhatIsLeftAfterItsModelRunsOut() {
        val big = Lane("model-big", 1_500).also { it.answers = 1 }
        val small = Lane("model-small", 1_200)
        listOf(big, small).forEach { it.start() }
        route(listOf(big, small))
        val record = recording(12)
        val parts = mutableListOf<ConversationSummarizer.RunningPart>()
        val outcome = summarizer(listOf(big, small)).coverTail(record, emptyList(), config(listOf(big, small))) {
            parts += it; true
        }
        assertTrue("the pass finishes: ${outcome.message}", outcome.done)
        assertEquals(parts.size, outcome.written)
        assertTrue("the first part landed before the refusal", parts.size > 1)
        assertEquals("every utterance is committed once, in order", record.segments.map { it.id },
            parts.flatMap { it.segmentIds })
        assertTrue("each part stays inside the ceiling of the model that wrote it: ${small.charged()}",
            small.charged().all { it <= small.budget })
        assertEquals("the boundary only moves forward", parts.map { it.coveredThrough }.sorted(),
            parts.map { it.coveredThrough })
        assertEquals("the last part reaches the end of the tail", record.endTimeOf(record.segments.last()),
            parts.last().coveredThrough)
    }

    // ---- summarizeDay: the day's remaining records re-packed

    @Test fun aDayRecutsItsRemainingRecordsForTheSmallerModel() {
        val big = Lane("model-big", 620).also { it.answers = 1 }
        val small = Lane("model-small", 500)
        listOf(big, small).forEach { it.start() }
        route(listOf(big, small))
        val records = (0 until 8).map { index -> dayRecord("r$index", 8 + index) }
        val summary = summarizer(listOf(big, small)).summarizeDay(records, DAY, emptyList(), config(listOf(big, small)))
        assertNotNull(summary)
        assertTrue("the day is written in more than one request", small.sent.size > 1)
        assertTrue("each part stays inside the smaller model's ceiling: ${small.charged()}",
            small.charged().all { it <= small.budget })
        assertEquals("every record is written once, in order", records.map { it.id },
            Regex("r\\d+").findAll(summary!!).map { it.value }.toList())
        assertEquals("the day's constraints are quoted once", 1,
            Regex(Regex.escape(SummaryConservation.HEADER)).findAll(summary).count())
    }

    // ---- the day fixture

    private val zone = ZoneId.systemDefault()

    private fun dayRecord(id: String, hour: Int): ConversationRecord {
        val start = LocalDate.parse(DAY).atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
        val segments = (0 until 3).map { index ->
            val begin = start + index * 8_000L
            SpeechSegment("$id:$index", index * 8_000L, index * 8_000L + 7_900L,
                if (index == 0) "정산 서류는 다음 주까지 제출하지 마세요" else "회의 발화 $index",
                speaker = "김철수", personId = "person-1", timelineAt = begin, timelineEndAt = begin + 7_900L,
                identityBasis = "voiceprint")
        }
        return ConversationRecord(id = id, mode = ConversationMode.DAILY, createdAt = start,
            source = ConversationSource.ALWAYS_ON, segments = segments,
            summary = "$hour:00\n기록 $id 정리", summaryCoveredThrough = segments.maxOf { it.timelineEndAt },
            audioAnchors = listOf(AudioAnchor(0, start)))
    }

    private companion object {
        const val DAY = "2026-12-04"
    }
}
