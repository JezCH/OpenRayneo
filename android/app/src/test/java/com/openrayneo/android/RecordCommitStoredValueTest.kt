// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals

import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/**
 * The value a commit stores, and the speech it keeps to answer the next commit with.
 *
 * Every capture commit asks the same question — did the speech move? — and an always-on record is
 * thousands of utterances long, so the answer is kept as it was read instead of being written out
 * again for each commit. These are the two things that must hold for that to be sound: the value
 * stored is exactly the record the commit decided, and the speech kept is exactly the speech that
 * value holds, including after the archive writes it and reads it back.
 */
class RecordCommitStoredValueTest {
    private val base = 1_796_312_400_000L

    private fun segment(index: Int, minute: Long, text: String = "문장 $index") =
        SpeechSegment("s$index", minute * 60_000L, minute * 60_000L + 5_000L, text,
            speaker = "김철수", personId = "person-1", timelineAt = base + minute * 60_000L,
            timelineEndAt = base + minute * 60_000L + 5_000L)

    private fun record(vararg segments: SpeechSegment, derived: List<RecordDerived> = emptyList(),
                       summaries: List<RecordSummary> = emptyList(), memories: List<AttributedMemory> = emptyList(),
                       revision: Int = 1, covered: Long = 0L, stale: Boolean = false) = ConversationRecord(
        id = "record-1", mode = ConversationMode.MEETING, createdAt = base,
        segments = segments.toList(), derived = derived, summaries = summaries, memories = memories,
        summaryStale = stale, summaryCoveredThrough = covered, endedAt = base + 600_000L, revision = revision)

    private fun day(timestamp: Long) = Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    @Test
    fun theStoredValueIsTheRecordTheCommitDecided() {
        val old = record(segment(0, 0), segment(1, 1))
        val next = old.copy(segments = old.segments + segment(2, 2), summary = "요약", summaryStale = false,
            summaryCoveredThrough = base + 2 * 60_000L + 5_000L,
            memories = listOf(AttributedMemory(sourceIds = listOf("s0"), speakerId = null, subjectId = null,
                subject = "나", text = "문장 0", updatedAt = base)),
            summaries = listOf(RecordSummary("rolling", "요약", recordIds = listOf("record-1"))))
        val plan = RecordCommit.plan(old, next, 5)
        assertEquals("the stored value is the record the plan decided",
            plan.saved, plan.storedRecord())
    }

    @Test
    fun aFirstCommitStoresTheWholeRecord() {
        val next = record(segment(0, 0), stale = true, covered = base + 5_000L)
        val plan = RecordCommit.plan(null, next, 1)
        assertEquals(1, plan.saved.revision)
        assertEquals(plan.saved, plan.storedRecord())
        assertFalse("a summary through zero is not stored, and comes back as zero",
            JSONObject(plan.stored).has("summaryCoveredThrough") && plan.saved.summaryCoveredThrough == 0L)
    }

    @Test
    fun theKeptSpeechIsTheSpeechOfTheStoredValue() {
        val old = record(segment(0, 0), segment(1, 1))
        val next = old.copy(summary = "요약", summaryStale = false)
        val plan = RecordCommit.plan(old, next, 2)
        assertEquals("the kept speech is what the record's speech is",
            RecordCommit.sourceSnapshot(plan.saved), plan.speech)
        assertEquals("and it is the same after the archive writes and reads the value back",
            RecordCommit.sourceSnapshot(plan.storedRecord()), plan.speech)
    }

    @Test
    fun speechKeptFromTheArchiveDecidesTheSameCommit() {
        val old = ConversationRecord.parse(record(segment(0, 0), segment(1, 1)).json())
        val next = old.copy(segments = old.segments + segment(2, 2))
        val read = RecordCommit.sourceSnapshot(old)
        val withKept = RecordCommit.plan(old, next, 9, read)
        val withoutKept = RecordCommit.plan(old, next, 9)
        assertEquals("a kept speech that is the record's own decides the same commit",
            withoutKept.saved, withKept.saved)
        assertEquals(withoutKept.changedDays, withKept.changedDays)
        assertEquals(withoutKept.speech, withKept.speech)
    }

    @Test
    fun aKeptSpeechThatDiffersStillMovesTheRevision() {
        val old = record(segment(0, 0))
        val next = old.copy(summary = "요약")
        val plan = RecordCommit.plan(old, next, 3, storedSpeech = "{\"id\":\"record-1\"}")
        assertEquals("a kept speech that is not this record's moves the revision, never the reverse", 2, plan.saved.revision)
    }

    @Test
    fun aWrittenResultAloneKeepsTheSpeechAndTheRevision() {
        val old = record(segment(0, 0), revision = 4)
        val next = old.copy(memories = listOf(AttributedMemory(sourceIds = listOf("s0"), speakerId = null,
            subjectId = null, subject = "나", text = "문장 0", updatedAt = base)),
            summaryCoveredThrough = base + 5_000L, derived = listOf(RecordDerived(id = "analysis-1",
            recordId = "record-1", sourceRevision = 4, kind = "analysis", agent = "phone-local-agent")))
        val plan = RecordCommit.plan(old, next, 6)
        assertEquals(4, plan.saved.revision)
        assertEquals("nothing spoken moved, so the speech is the one the archive held",
            RecordCommit.sourceSnapshot(old), plan.speech)
        assertTrue("what was written from revision 4 is current at revision 4", plan.saved.derived.none { it.stale })
    }

    @Test
    fun aRecordWithNoUtterancesStillStoresAReadableValue() {
        val next = ConversationRecord(id = "record-1", mode = ConversationMode.DAILY, createdAt = base,
            segments = emptyList(), derived = listOf(derived()), revision = 1)
        val plan = RecordCommit.plan(null, next, 1)
        assertEquals("a record without utterances is still one readable value", plan.saved, plan.storedRecord())
        val speech = JSONObject(plan.speech)
        for (written in listOf("revision", "changeSequence", "derived", "summary", "summaryStale",
                "summaryCoveredThrough", "summaries", "memories")) {
            assertFalse("nothing written from the speech is part of it: $written", speech.has(written))
        }
        assertTrue("the speech is still the record", speech.has("id") && speech.has("segments"))
        assertEquals("and the stored value is that speech plus what was written",
            setOf("revision", "changeSequence", "derived", "summary", "summaryStale", "summaries", "memories"),
            JSONObject(plan.stored).keys().asSequence().toSet() - speech.keys().asSequence().toSet())
    }

    private fun derived() = RecordDerived(id = "analysis-1", recordId = "record-1", sourceRevision = 1,
        kind = "analysis", text = "결과", agent = "phone-local-agent", updatedAt = base)

    @Test
    fun theSameUtteranceObjectIsNotReadAgainButAChangedOneIs() {
        val first = segment(0, 0)
        val second = segment(1, 1)
        val old = record(first, second)
        // A capture keeps the utterances it had and adds one: the two it carried are the same objects.
        val added = record(first, second, segment(2, 2), revision = 1)
        val unchanged = RecordCommit.plan(old, added, 2, RecordCommit.sourceSnapshot(old))
        assertEquals(setOf(day(base + 2 * 60_000L)), unchanged.changedDays)

        // The same utterance object cannot have changed, so extending it must be a new object.
        val extended = record(first, second.copy()) // an equal but different object is read again
        val carried = RecordCommit.plan(old, extended, 3, RecordCommit.sourceSnapshot(old))
        assertEquals("an equal utterance with the same day is not a change", emptySet<String>(), carried.changedDays)
        assertEquals(1, carried.saved.revision)

        val spoken = record(first, second.copy(text = "문장 1 고침"))
        val corrected = RecordCommit.plan(old, spoken, 4, RecordCommit.sourceSnapshot(old))
        assertEquals(setOf(day(base + 60_000L)), corrected.changedDays)
        assertEquals(2, corrected.saved.revision)
    }

    @Test
    fun anUtteranceThatMovedToAnotherDayMarksBothDays() {
        val first = segment(0, 0)
        val moved = first.copy(timelineAt = base + 24 * 3_600_000L, timelineEndAt = base + 24 * 3_600_000L + 5_000L)
        val old = record(first)
        val plan = RecordCommit.plan(old, record(moved), 2, RecordCommit.sourceSnapshot(old))
        assertEquals(setOf(day(base), day(base + 24 * 3_600_000L)), plan.changedDays)
    }

    @Test
    fun aKeptSpeechIsRememberedAsTheCommitStoredIt() {
        val old = record(segment(0, 0))
        val kept = StoredSpeech()
        val read = kept.of(old)
        assertEquals("a record not committed yet is read once", RecordCommit.sourceSnapshot(old), read)
        val plan = RecordCommit.plan(old, old.copy(segments = old.segments + segment(1, 1)), 2, read)
        kept.remember(plan.saved, plan.speech)
        assertEquals(plan.speech, kept.of(plan.saved))
        assertNotEquals(read, kept.of(plan.saved))
    }

    @Test
    fun aRecordThatIsNoLongerKeptIsReadAgainAndDecidesTheSame() {
        val kept = StoredSpeech(keep = 1)
        val first = record(segment(0, 0))
        val committed = RecordCommit.plan(first, first.copy(summary = "요약"), 2, kept.of(first))
        kept.remember(committed.saved, committed.speech)
        val other = first.copy(id = "record-2", segments = listOf(segment(1, 1)))
        kept.remember(RecordCommit.plan(other, other, 3, kept.of(other)).saved, "{}")
        val again = RecordCommit.plan(committed.saved, committed.saved.copy(memories = emptyList()), 4, kept.of(committed.saved))
        assertTrue("a record that was not kept is read again", kept.of(committed.saved) != "{}")
        assertEquals("and decides the same commit", committed.saved.revision, again.saved.revision)
        assertEquals(RecordCommit.sourceSnapshot(committed.saved), again.speech)
    }

    @Test
    fun theSameRecordDecidesTheSameCommitEveryTime() {
        val old = record(segment(0, 0), segment(1, 1))
        val kept = StoredSpeech()
        val first = RecordCommit.plan(old, old.copy(memories = listOf(AttributedMemory(sourceIds = listOf("s0"),
            speakerId = null, subjectId = null, subject = "나", text = "문장 0", updatedAt = base))), 2, kept.of(old))
        kept.remember(first.saved, first.speech)
        val second = RecordCommit.plan(first.saved, first.saved.copy(summary = "요약"), 3, kept.of(first.saved))
        kept.remember(second.saved, second.speech)
        val again = RecordCommit.plan(first.saved, first.saved.copy(summary = "요약"), 3, kept.of(first.saved))
        assertEquals(second.saved, again.saved)
        assertEquals(second.stored, again.stored)
        assertEquals("a commit that stores nothing new still answers from the kept speech", second.speech, again.speech)
    }
}
