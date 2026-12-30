// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/**
 * What a commit to a record is allowed to say about the record.
 *
 * A summary, a memory or an Agent result is written from the record's speech and later checked
 * against the record revision it was written from. So the question this has to answer is narrow:
 * a commit that only carries what was written from the speech must not make the speech look
 * edited, and a commit that changes a word must.
 */
class RecordCommitTest {
    private val base = 1_796_312_400_000L

    private fun segment(index: Int, minute: Long, text: String = "문장 $index", speaker: String = "김철수") =
        SpeechSegment("s$index", minute * 60_000L, minute * 60_000L + 5_000L, text,
            speaker = speaker, personId = "person-1", timelineAt = base + minute * 60_000L,
            timelineEndAt = base + minute * 60_000L + 5_000L)

    private fun record(vararg segments: SpeechSegment, derived: List<RecordDerived> = emptyList(),
                       summaries: List<RecordSummary> = emptyList(), memories: List<AttributedMemory> = emptyList(),
                       revision: Int = 1) = ConversationRecord(
        id = "record-1", mode = ConversationMode.MEETING, createdAt = base,
        segments = segments.toList(), derived = derived, summaries = summaries, memories = memories,
        endedAt = base + 600_000L, revision = revision)

    /** The two things a record's speech has already produced, both tied to revision 1. */
    private val written = listOf(
        RecordDerived(id = "local-followup-1", recordId = "record-1", sourceRevision = 1, kind = "note", agent = "local-followup"),
        RecordDerived(id = "analysis-1", recordId = "record-1", sourceRevision = 1, kind = "analysis", agent = "phone-local-agent"))

    private fun day(timestamp: Long) = Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    @Test
    fun aSummaryReadingLeavesTheRevisionAndWhatWasWrittenFromItAlone() {
        val old = record(segment(0, 0), segment(1, 1), derived = written)
        val boundary = old.endTimeOf(old.segments.last())
        val next = old.copy(summary = "회의 요약", summaryStale = false, summaryCoveredThrough = boundary,
            summaries = listOf(RecordSummary("rolling", "회의 요약", recordIds = listOf("record-1"))))
        val saved = RecordCommit.plan(old, next, 2).saved
        assertEquals("a summary is written from the speech, not part of it", 1, saved.revision)
        assertTrue("what was written from revision 1 stays current", saved.derived.none { it.stale })
        assertEquals(listOf("local-followup-1", "analysis-1"), saved.derived.map { it.id })
        assertTrue(FollowUpPolicy.mayAttempt(FollowUpPolicy.Status.PENDING,
            saved.derived.first { it.id == "local-followup-1" }.stale || saved.derived.first { it.id == "local-followup-1" }.sourceRevision != saved.revision,
            sourceExists = true))
    }

    @Test
    fun aDaySummaryLandsOnTheRecordWithoutMakingItsOwnCitationsLookEdited() {
        val old = record(segment(0, 0), segment(1, 1), derived = written)
        val next = old.copy(summaries = listOf(RecordSummary("day_end", "하루 요약", recordIds = listOf("record-1"), day = day(base))))
        val saved = RecordCommit.plan(old, next, 2).saved
        assertEquals(1, saved.revision)
        assertTrue(saved.derived.none { it.stale })
    }

    @Test
    fun aMemoryCorrectionDoesNotRewriteTheSourceRevision() {
        val old = record(segment(0, 0), derived = written,
            memories = listOf(AttributedMemory(id = "m1", sourceIds = listOf("s0"), speakerId = "c1", subjectId = null, subject = "김철수", text = "예산 검토")))
        val next = old.copy(summaryStale = true,
            memories = listOf(AttributedMemory(id = "m1", sourceIds = listOf("s0"), speakerId = "c1", subjectId = null, subject = "김철수", text = "예산 재검토")))
        val saved = RecordCommit.plan(old, next, 2).saved
        assertEquals("a corrected memory is still not the speech", 1, saved.revision)
        // The question answered from a segment stays readable at the same source.
        val source = MemoryAttachmentTrace.Source(recordId = "record-1", revision = 1, segmentId = "s0", start = base)
        assertEquals(MemoryAttachmentTrace.SourceState.CURRENT,
            source.state(saved.revision, saved.segments.any { it.id == "s0" }))
        assertTrue(saved.summaryStale)
    }

    @Test
    fun userCorrectionSurvivesRegenerationAndAnOldWriterButCanBeExplicitlyCorrected() {
        val original = AttributedMemory(id = "m1", sourceIds = listOf("s0"), speakerId = "c1",
            subjectId = null, subject = "회의", text = "이전 내용")
        val old = record(segment(0, 0), memories = listOf(original))
        val corrected = original.copy(text = "정정한 내용", userCorrectionRevision = old.revision)
        val edit = RecordCommit.plan(old, old.copy(memories = listOf(corrected)), 2,
            correctedMemoryId = original.id)
        val savedCorrection = edit.storedRecord().memories.single()
        assertEquals(corrected, savedCorrection.copy(supersededClaimHashes = emptyList()))
        assertEquals(1, savedCorrection.supersededClaimHashes.size)
        assertEquals(old.revision, edit.saved.revision)
        val newFact = original.copy(id = "m2", text = "다른 사실")
        val duplicate = corrected.copy(id = "m3", userCorrectionRevision = null)
        val regeneratedOld = original.copy(id = "m4")
        val rebuilt = RecordCommit.plan(edit.saved, edit.saved.copy(memories = listOf(newFact, duplicate, regeneratedOld)), 3)
        assertEquals(listOf(newFact, savedCorrection), rebuilt.storedRecord().memories)
        val late = RecordCommit.plan(rebuilt.saved, old, 4)
        assertEquals(savedCorrection, late.saved.memories.single())
        val correctedAgain = savedCorrection.copy(text = "다시 정정")
        val reedit = RecordCommit.plan(late.saved, late.saved.copy(memories = listOf(correctedAgain)), 5,
            correctedMemoryId = original.id)
        val latest = reedit.storedRecord().memories.single()
        assertEquals(correctedAgain, latest.copy(supersededClaimHashes = savedCorrection.supersededClaimHashes))
        assertEquals(2, latest.supersededClaimHashes.size)
        val oldVersions = listOf(regeneratedOld, corrected.copy(id = "m5", userCorrectionRevision = null))
        assertEquals(listOf(latest), RecordCommit.plan(reedit.saved, reedit.saved.copy(memories = oldVersions), 6).storedRecord().memories)
        val changedSource = reedit.saved.copy(segments = reedit.saved.segments.map { it.copy(text = "변경된 원문", revision = it.revision + 1) },
            memories = listOf(regeneratedOld))
        assertEquals(listOf(regeneratedOld, latest), RecordCommit.plan(reedit.saved, changedSource, 7).storedRecord().memories)
        val legacy = AttributedMemory.parse(original.json())
        assertEquals(null, legacy.userCorrectionRevision)
        assertTrue(legacy.supersededClaimHashes.isEmpty())
    }

    @Test
    fun missingSourceDoesNotResurrectAnAbsentCorrection() {
        val correction = AttributedMemory(id = "m1", sourceIds = listOf("s0"), speakerId = "c1",
            subjectId = null, subject = "회의", text = "정정", userCorrectionRevision = 1)
        val old = record(segment(0, 0), memories = listOf(correction))
        val next = old.copy(segments = emptyList(), memories = emptyList())
        val saved = RecordCommit.plan(old, next, 2).storedRecord()
        assertTrue(saved.memories.isEmpty())
    }

    @Test
    fun newSpeechMovesTheRevisionAndSaysWhichWrittenResultsAreOutOfDate() {
        val old = record(segment(0, 0), derived = written, revision = 3)
        val saved = RecordCommit.plan(old, old.copy(segments = old.segments + segment(1, 1)), 4).saved
        assertEquals(4, saved.revision)
        assertTrue("what was written from the older revision is out of date", saved.derived.all { it.stale })
        assertFalse(FollowUpPolicy.mayAttempt(FollowUpPolicy.Status.PENDING, saved.derived.first().stale, sourceExists = true))
    }

    @Test
    fun aSpeakerCorrectionMovesTheRevision() {
        val old = record(segment(0, 0), derived = written, revision = 2)
        val corrected = old.segments.map { it.copy(speaker = "이영희", personId = "person-2",
            stable = true, matchReason = "手动标注", identityBasis = "manual") }
        val saved = RecordCommit.plan(old, old.copy(segments = corrected), 3).saved
        assertEquals(3, saved.revision)
        assertTrue(saved.derived.all { it.stale })
    }

    @Test
    fun aCompletenessChangeMovesTheRevisionAndStalesThatDaysSummary() {
        val old = record(segment(0, 0), summaries = listOf(RecordSummary("day_end", "하루 요약", day = day(base))))
        val saved = RecordCommit.plan(old, old.copy(transcriptIncomplete = true), 2).saved
        assertEquals(2, saved.revision)
        assertTrue("the summary was read from an unfinished transcript", saved.summaries.single().stale)
    }

    @Test
    fun audioMetadataMovesTheRevision() {
        val old = record(segment(0, 0), revision = 5)
        val saved = RecordCommit.plan(old, old.copy(audioSamples = 96_000L, audioPending = true), 6).saved
        assertEquals(6, saved.revision)
    }

    @Test
    fun anAgentResultAloneDoesNotMoveTheRevision() {
        val old = record(segment(0, 0), derived = written.map { it.copy(sourceRevision = 2) }, revision = 2)
        val added = old.copy(derived = old.derived + RecordDerived(id = "analysis-2", recordId = "record-1",
            sourceRevision = 2, kind = "analysis", agent = "phone-local-agent"))
        val saved = RecordCommit.plan(old, added, 3).saved
        assertEquals(2, saved.revision)
        assertEquals(listOf("analysis-1", "analysis-2", "local-followup-1"), saved.derived.map { it.id }.sorted())
        assertTrue(saved.derived.none { it.stale })
    }

    @Test
    fun theFirstCommitOfANewRecordStartsAtRevisionOne() {
        val saved = RecordCommit.plan(null, record(segment(0, 0)), 7).saved
        assertEquals(1, saved.revision)
        assertEquals(7L, saved.changeSequence)
    }

    @Test
    fun aChangeOnOneDayOnlyStalesThatDaysSummary() {
        val yesterday = segment(0, 0)
        val today = segment(1, 0).copy(id = "s1", timelineAt = base + 86_400_000L, timelineEndAt = base + 86_400_000L + 5_000L)
        val summaries = listOf(RecordSummary("day_end", "어제 요약", day = day(base)),
            RecordSummary("day_end", "오늘 요약", day = day(base + 86_400_000L)))
        val old = record(yesterday, today, summaries = summaries)
        val changed = old.copy(segments = listOf(yesterday, today.copy(text = "고친 문장")))
        val plan = RecordCommit.plan(old, changed, 2)
        assertEquals(setOf(day(base + 86_400_000L)), plan.changedDays)
        assertEquals(listOf(false, true), plan.saved.summaries.map { it.stale })
    }

    @Test
    fun theSnapshotKeepsEverythingSpokenAndLeavesOutOnlyWhatWasWrittenFromIt() {
        val old = record(segment(0, 0))
        assertEquals(RecordCommit.sourceSnapshot(old),
            RecordCommit.sourceSnapshot(old.copy(summary = "요약", summaryStale = true, summaryCoveredThrough = 9_000L,
                summaries = listOf(RecordSummary("rolling", "요약")), memories = listOf(
                    AttributedMemory(sourceIds = listOf("s0"), speakerId = "c1", subjectId = null, subject = "김철수", text = "메모")))))
        assertNotEquals(RecordCommit.sourceSnapshot(old),
            RecordCommit.sourceSnapshot(old.copy(segments = listOf(old.segments.single().copy(text = "다른 문장")))))
        assertNotEquals(RecordCommit.sourceSnapshot(old), RecordCommit.sourceSnapshot(old.copy(title = "다른 제목")))
    }
}
