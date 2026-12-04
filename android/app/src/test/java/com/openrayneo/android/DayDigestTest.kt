// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * What a day summary is allowed to read: a record's own summary when it speaks for that day, and
 * that record's day alone when it does not. A day never becomes one transcript again.
 */
class DayDigestTest {
    private val zone = ZoneId.systemDefault()
    private fun dayOf(at: Long): String = Instant.ofEpochMilli(at).atZone(zone).toLocalDate().toString()
    private fun at(day: String, hour: Int, minute: Int = 0) =
        LocalDate.parse(day).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    /** A record whose utterances start at [hour] that day, [count] of them 8 seconds apart. */
    private fun record(id: String, day: String, hour: Int, count: Int, summary: String = "",
                       coveredThrough: Long? = null, stale: Boolean = false): ConversationRecord {
        val start = at(day, hour)
        val segments = (0 until count).map { index ->
            val begin = start + index * 8_000L
            SpeechSegment("$id:$index", index * 8_000L, index * 8_000L + 7_900L, "회의 발화 $index",
                speaker = "김철수", personId = "person-1", timelineAt = begin, timelineEndAt = begin + 7_900L)
        }
        return ConversationRecord(id = id, mode = ConversationMode.DAILY, createdAt = start,
            source = ConversationSource.ALWAYS_ON, segments = segments, summary = summary,
            summaryStale = stale, summaryCoveredThrough = coveredThrough ?: 0L,
            audioAnchors = listOf(AudioAnchor(0, start)))
    }

    private val day = "2026-12-04"

    @Test fun aRecordsOwnSummaryIsWhatTheDayReadsWhenItCoversTheDay() {
        val record = record("r1", day, 9, 6, summary = "09:00–09:01\n외주 기성 정산을 확인했다", coveredThrough = at(day, 9) + 6 * 8_000L)
        val picks = DayDigest.picks(listOf(record), day, ::dayOf)
        assertEquals(1, picks.size)
        val pick = picks.single() as DayDigest.Pick.Written
        assertEquals("r1", pick.recordId)
        assertEquals(at(day, 9), pick.fromMS)
        assertEquals("the end of its last utterance", at(day, 9) + 5 * 8_000L + 7_900L, pick.toMS)
        assertTrue(pick.summary.startsWith("09:00–09:01"))
    }

    @Test fun theQuotesARecordSummaryAlreadyCarriesAreLeftForTheDayToAddOnce() {
        val summary = "09:00\n정산 서류를 확인했다\n\n" + SummaryConservation.HEADER + "\n- [09:00 김철수] 제약 · \"서류는 다음 주까지 제출하지 마세요\""
        val record = record("r1", day, 9, 3, summary = summary, coveredThrough = at(day, 9) + 3 * 8_000L)
        val pick = DayDigest.picks(listOf(record), day, ::dayOf).single() as DayDigest.Pick.Written
        assertEquals("09:00\n정산 서류를 확인했다", pick.summary)
    }

    @Test fun aSummaryThatStoppedShortLeavesThatRecordToBeRead() {
        val record = record("r1", day, 9, 6, summary = "09:00\n앞부분만 정리됨", coveredThrough = at(day, 9) + 3 * 8_000L)
        val pick = DayDigest.picks(listOf(record), day, ::dayOf).single() as DayDigest.Pick.Unwritten
        assertEquals("the record's day part, not the whole record", 6, pick.record.segments.size)
        assertTrue("it starts from nothing", pick.record.summaryCoveredThrough == 0L)
        assertEquals("it is not trusted to carry a summary", "", pick.record.summary)
    }

    @Test fun aSummaryMarkedStaleOrMissingIsReadAgain() {
        val stale = record("r1", day, 9, 6, summary = "옛 요약", coveredThrough = at(day, 9) + 6 * 8_000L, stale = true)
        val blank = record("r2", day, 10, 6, summary = "", coveredThrough = at(day, 10) + 6 * 8_000L)
        val picks = DayDigest.picks(listOf(stale, blank), day, ::dayOf)
        assertEquals(2, picks.size)
        assertTrue(picks.all { it is DayDigest.Pick.Unwritten })
    }

    @Test fun aRecordWrittenBeforeCoverageWasRecordedStillSpeaksForItself() {
        // A summary written by the old whole-record path read everything; it just has no boundary.
        val record = record("r1", day, 9, 4, summary = "예전 방식 요약", coveredThrough = null)
        assertTrue(DayDigest.picks(listOf(record), day, ::dayOf).single() is DayDigest.Pick.Written)
    }

    @Test fun aRecordThatSpansMidnightIsReadForEachDayItTouches() {
        val start = at(day, 23, 50)
        val segments = (0 until 4).map { index ->
            val begin = start + index * 8 * 60_000L
            SpeechSegment("r1:$index", index * 8_000L, index * 8_000L + 7_900L, "발화 $index",
                speaker = "김철수", timelineAt = begin, timelineEndAt = begin + 7_900L)
        }
        val record = ConversationRecord(id = "r1", mode = ConversationMode.DAILY, createdAt = start,
            source = ConversationSource.ALWAYS_ON, segments = segments, summary = "밤샘 요약",
            summaryCoveredThrough = segments.maxOf { it.timelineEndAt }, audioAnchors = listOf(AudioAnchor(0, start)))
        val first = DayDigest.picks(listOf(record), day, ::dayOf).single() as DayDigest.Pick.Unwritten
        assertEquals("two utterances before midnight", 2, first.record.segments.size)
        val second = DayDigest.picks(listOf(record), "2026-12-05", ::dayOf).single() as DayDigest.Pick.Unwritten
        assertEquals("two utterances after midnight", 2, second.record.segments.size)
        assertTrue(second.fromMS >= at("2026-12-05", 0))
    }

    @Test fun aRecordWithNoSpeechThatDaySaysNothingAboutIt() {
        val record = record("r1", "2026-12-03", 9, 3, summary = "다른 날", coveredThrough = at("2026-12-03", 9) + 3 * 8_000L)
        assertTrue(DayDigest.picks(listOf(record), day, ::dayOf).isEmpty())
    }

    @Test fun theDayIsReadInTimeOrderWhateverOrderTheRecordsAreIn() {
        val late = record("r2", day, 14, 3, summary = "오후", coveredThrough = at(day, 14) + 3 * 8_000L)
        val early = record("r1", day, 9, 3, summary = "오전", coveredThrough = at(day, 9) + 3 * 8_000L)
        val picks = DayDigest.picks(listOf(late, early), day, ::dayOf)
        assertEquals(listOf("r1", "r2"), picks.map { (it as DayDigest.Pick.Written).recordId })
    }

    private fun section(id: String, tokens: Int) = DayDigest.Section(id, 0L, 1L, "가".repeat(tokens))

    @Test fun aDayThatFitsIsOneRequest() {
        val sections = listOf(section("r1", 10), section("r2", 10))
        val plan = DayDigest.pack(sections, 1_000) { it.size * 10 }
        assertEquals(1, (plan as DayDigest.Plan.Ready).parts.size)
        assertEquals(sections, plan.parts.single())
    }

    @Test fun aDayThatDoesNotFitSendsEverySectionExactlyOnceInOrder() {
        val sections = (1..6).map { section("r$it", 4) }
        val plan = DayDigest.pack(sections, 10) { part -> part.sumOf { it.text.length } } as DayDigest.Plan.Ready
        assertTrue("more than one part", plan.parts.size > 1)
        assertEquals("nothing is dropped or repeated", sections, plan.parts.flatten())
        for (part in plan.parts) assertTrue("each part is inside the ceiling", part.sumOf { it.text.length } <= 10)
    }

    @Test fun oneRecordsContributionIsNeverCutInHalf() {
        val big = section("r1", 50)
        val plan = DayDigest.pack(listOf(section("r0", 2), big), 10) { part -> part.sumOf { it.text.length } }
        val tooLarge = plan as DayDigest.Plan.TooLarge
        assertEquals("r1", tooLarge.section.recordId)
        assertEquals(50, tooLarge.tokens)
    }
}
