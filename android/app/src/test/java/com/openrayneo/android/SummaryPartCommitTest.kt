// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a written part of a running summary does to the record it lands on.
 *
 * The part is written from a record read a minute ago, on the summary's own thread, while the capture
 * keeps adding speech to the same record. This has to answer three things: the part writes what the
 * model said without touching the speech, a part whose words changed under it is dropped, and the
 * summary boundary only moves forward.
 */
class SummaryPartCommitTest {
    private val base = 1_796_312_400_000L

    private fun segment(index: Int, text: String = "문장 $index") =
        SpeechSegment("s$index", index * 60_000L, index * 60_000L + 5_000L, text,
            speaker = "김철수", personId = "person-1", timelineAt = base + index * 60_000L,
            timelineEndAt = base + index * 60_000L + 5_000L)

    private fun record(vararg segments: SpeechSegment, summary: String = "", covered: Long = 0L,
                       stale: Boolean = true, memories: List<AttributedMemory> = emptyList(),
                       summaries: List<RecordSummary> = emptyList()) = ConversationRecord(
        id = "record-1", mode = ConversationMode.MEETING, createdAt = base, segments = segments.toList(),
        summary = summary, summaryStale = stale, summaryCoveredThrough = covered, memories = memories,
        summaries = summaries, endedAt = base + 600_000L)

    private fun memory(text: String) = AttributedMemory(id = "m-$text", sourceIds = listOf("s0"),
        speakerId = "c1", subjectId = null, subject = "회의", text = text)

    private val first = segment(0)
    private val second = segment(1)

    /** A part written from [from] (the speech it read) that covers it whole. */
    private fun partOf(from: ConversationRecord, segments: List<SpeechSegment> = from.segments,
                       text: String = "구간 요약", covered: Long = from.endTimeOf(segments.last()),
                       memories: List<AttributedMemory> = listOf(memory("발언이 있었음"))) =
        SummaryPartCommit.Part(text, memories, covered, segments.map { it.id },
            SummaryCoverage.fingerprint(from, segments))

    @Test
    fun aPartIsWrittenOntoTheRecordItCameFrom() {
        val current = record(first, second, summary = "이전 요약")
        val saved = SummaryPartCommit.apply(current, "rolling", partOf(current))!!
        assertEquals("이전 요약\n\n구간 요약", saved.summary)
        assertEquals(listOf("발언이 있었음"), saved.memories.map { it.text })
        assertEquals(current.endTimeOf(second), saved.summaryCoveredThrough)
        assertFalse("the part covered every utterance", saved.summaryStale)
        assertEquals(1, saved.summaries.size)
        assertEquals("rolling", saved.summaries.single().kind)
        assertEquals("이전 요약\n\n구간 요약", saved.summaries.single().text)
        assertEquals(listOf("record-1"), saved.summaries.single().recordIds)
    }

    @Test
    fun speechCapturedWhileTheModelAnsweredIsKept() {
        val start = record(first)
        val part = partOf(start)
        // Two more sentences were recognized before the answer came back.
        val current = start.copy(segments = start.segments + listOf(second, segment(2)))
        val saved = SummaryPartCommit.apply(current, "rolling", part)!!
        assertEquals(listOf("s0", "s1", "s2"), saved.segments.map { it.id })
        assertEquals("the part only covered the first sentence", start.endTimeOf(first), saved.summaryCoveredThrough)
        assertTrue("speech is still past the boundary", saved.summaryStale)
    }

    @Test
    fun aPartWhoseWordsChangedWhileItWasWrittenIsDropped() {
        val start = record(first, second)
        val part = partOf(start)
        val current = start.copy(segments = listOf(first, second.copy(text = "고친 문장")))
        assertNull("the summary would cite words the record no longer holds",
            SummaryPartCommit.apply(current, "rolling", part))
    }

    @Test
    fun aPartWhoseSpeakerChangedWhileItWasWrittenIsDropped() {
        val start = record(first, second)
        val part = partOf(start)
        val current = start.copy(segments = listOf(first.copy(personId = "person-2"), second))
        assertNull(SummaryPartCommit.apply(current, "rolling", part))
    }

    @Test
    fun aPartThatCoveredSpeechRemovedFromTheRecordIsDropped() {
        val start = record(first, second)
        val part = partOf(start)
        assertNull("an utterance the part read is gone", SummaryPartCommit.apply(start.copy(segments = listOf(first)), "rolling", part))
    }

    @Test
    fun aBoundaryNeverMovesBackwards() {
        val start = record(first, second)
        val part = partOf(start, segments = listOf(first))
        val current = start.copy(summaryCoveredThrough = start.endTimeOf(second))
        assertNull("this part read less speech than the record says is covered",
            SummaryPartCommit.apply(current, "rolling", part))
    }

    @Test
    fun onlyTheLastRunningSummarySnapshotIsKept() {
        val day = RecordSummary("day_end", "하루 요약", recordIds = listOf("record-1"), day = "2026-12-05")
        val current = record(first, second, summaries = listOf(RecordSummary("rolling", "구간 이전"), day))
        val saved = SummaryPartCommit.apply(current, "rolling", partOf(current))!!
        assertEquals(listOf("day_end", "rolling"), saved.summaries.map { it.kind })
        assertEquals("구간 요약", saved.summaries.first { it.kind == "rolling" }.text)
        assertEquals("하루 요약", saved.summaries.first { it.kind == "day_end" }.text)
    }

    @Test
    fun aFirstPartOnAnEmptySummaryIsTheWholeSummary() {
        val current = record(first)
        val saved = SummaryPartCommit.apply(current, "record_end", partOf(current, text = "전체 요약"))!!
        assertEquals("전체 요약", saved.summary)
        assertEquals("전체 요약", saved.summaries.single().text)
        assertEquals("record_end", saved.summaries.single().kind)
    }

    /**
     * The capture holds a copy taken before the part landed, and stores it when the next sentence
     * arrives. That store is the speech's; the summary it does not know about must survive it.
     */
    @Test
    fun aSpeechCommitCannotPutAnOlderSummaryBack() {
        val landed = record(first, second, summary = "구간 요약", covered = base + 65_000L, stale = false,
            memories = listOf(memory("발언이 있었음")), summaries = listOf(RecordSummary("rolling", "구간 요약", recordIds = listOf("record-1"))))
        val staleCopy = landed.copy(summary = "", summaryStale = true, summaryCoveredThrough = 0L,
            memories = emptyList(), summaries = emptyList(), segments = landed.segments + segment(2))
        val saved = RecordCommit.plan(landed, RecordCommit.keepingStoredResults(landed, staleCopy), 9).saved
        assertEquals("구간 요약", saved.summary)
        assertEquals(listOf("발언이 있었음"), saved.memories.map { it.text })
        assertEquals(base + 65_000L, saved.summaryCoveredThrough)
        assertEquals(listOf("rolling"), saved.summaries.map { it.kind })
        assertEquals("a new sentence still moved the revision", landed.revision + 1, saved.revision)
        assertEquals(3, saved.segments.size)
    }

    @Test
    fun aSpeechCommitNeverClearsAStaleSummary() {
        val landed = record(first, stale = true)
        val saved = RecordCommit.keepingStoredResults(landed, landed.copy(summaryStale = false))
        assertTrue("only a summary says a summary is current", saved.summaryStale)
    }

    @Test
    fun aSpeechCommitThatChangesNothingTakenFromTheSpeechKeepsTheRevision() {
        val landed = record(first, second, summary = "구간 요약", covered = base + 65_000L, stale = false)
        val saved = RecordCommit.plan(landed, RecordCommit.keepingStoredResults(landed, landed.copy(summary = "")), 4).saved
        assertEquals(landed.revision, saved.revision)
        assertEquals("구간 요약", saved.summary)
    }
}
