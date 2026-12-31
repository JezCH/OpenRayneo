// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The boundary a running summary uses: what it still has to read, and what makes a written part
 * safe to keep.
 */
class SummaryCoverageTest {
    private fun record(vararg minutes: Int, covered: Long = 0L) = ConversationRecord(
        id = "record-1", mode = ConversationMode.MEETING, createdAt = 1_796_312_400_000L,
        segments = minutes.mapIndexed { index, minute ->
            SpeechSegment("s$index", minute * 60_000L, minute * 60_000L + 5_000L, "문장 $index",
                speaker = "김철수", personId = "person-1", timelineAt = 1_796_312_400_000L + minute * 60_000L)
        },
        summaryCoveredThrough = covered)

    @Test fun aRecordNothingHasCoveredIsReadWholeInRecordTimeOrder() {
        // Stored in an order the record does not read in: the summary must follow the clock.
        val stored = record(2, 0, 1)
        val tail = SummaryCoverage.tail(stored)
        assertEquals(listOf("s1", "s2", "s0"), tail.segments.map { it.id })
        assertEquals(stored.endTimeOf(stored.segments.first { it.id == "s0" }), tail.through)
    }

    @Test fun coveredSpeechIsNotReadAgainAndTheBoundaryIsExclusive() {
        val whole = record(0, 1, 2)
        val boundary = whole.endTimeOf(whole.segments.first { it.id == "s1" })
        val tail = SummaryCoverage.tail(whole.copy(summaryCoveredThrough = boundary))
        assertEquals(listOf("s2"), tail.segments.map { it.id })
        // A sentence that starts exactly on the boundary is new speech, not covered speech.
        val sameInstant = whole.copy(summaryCoveredThrough = whole.timeOf(whole.segments.first { it.id == "s2" }))
        assertEquals("s2", SummaryCoverage.tail(sameInstant).segments.single().id)
    }

    @Test fun aRecordCoveredToItsEndHasNothingLeftToRead() {
        val whole = record(0, 1)
        val end = whole.endTimeOf(whole.segments.last())
        val tail = SummaryCoverage.tail(whole.copy(summaryCoveredThrough = end))
        assertTrue(tail.empty)
        assertEquals("the boundary does not move back on an empty pass", end, tail.through)
        assertTrue(SummaryCoverage.upToDate(whole.copy(summaryCoveredThrough = end), end))
        assertTrue("a boundary at the end of the last sentence leaves nothing to read", SummaryCoverage.upToDate(whole, end))
        assertFalse("a boundary where the last sentence starts still leaves that sentence",
            SummaryCoverage.upToDate(whole, whole.timeOf(whole.segments.last())))
    }

    @Test fun aPartIsBoundToTheWordsItWasWrittenFrom() {
        val whole = record(0, 1)
        val chunk = listOf(whole.segments.first { it.id == "s0" })
        val fingerprint = SummaryCoverage.fingerprint(whole, chunk)
        assertEquals(fingerprint, SummaryCoverage.fingerprint(whole, chunk))
        val through = whole.endTimeOf(chunk.last())
        assertTrue(SummaryCoverage.bound(whole, listOf("s0"), fingerprint, through))
        // The same utterance re-recognized, or re-assigned to another speaker, is not that speech.
        assertFalse(SummaryCoverage.bound(whole.copy(segments = whole.segments.map { if (it.id == "s0") it.copy(text = "다른 문장") else it }),
            listOf("s0"), fingerprint, through))
        assertFalse(SummaryCoverage.bound(whole.copy(segments = whole.segments.map { if (it.id == "s0") it.copy(personId = "person-2") else it }),
            listOf("s0"), fingerprint, through))
        // A part cannot drag the boundary back over speech it did not read.
        assertFalse(SummaryCoverage.bound(whole.copy(summaryCoveredThrough = through + 1), listOf("s0"), fingerprint, through))
        assertNotEquals(fingerprint, SummaryCoverage.fingerprint(whole, whole.segments))
    }

    @Test fun whetherAnythingIsLeftIsAnsweredWithoutOrderingTheSpeech() {
        // The maintenance tick asks this for every finished record every fifteen seconds, so it must
        // agree with [SummaryCoverage.tail] while allocating nothing and sorting nothing.
        val whole = record(0, 1, 2)
        assertTrue("the first pass reads a record nothing has covered", SummaryCoverage.owes(whole))
        val halfway = whole.copy(summaryCoveredThrough = whole.endTimeOf(whole.segments.first { it.id == "s1" }))
        assertTrue(SummaryCoverage.owes(halfway))
        val end = whole.copy(summaryCoveredThrough = whole.endTimeOf(whole.segments.last()))
        assertFalse(SummaryCoverage.owes(end))
        assertEquals(SummaryCoverage.tail(end).empty, !SummaryCoverage.owes(end))
        // Speech stored out of order is still judged by the clock, and an empty record owes nothing.
        val reversed = whole.copy(segments = whole.segments.reversed())
        assertTrue(SummaryCoverage.owes(reversed))
        assertFalse(SummaryCoverage.owes(whole.copy(segments = emptyList())))
    }

    @Test fun aPartIsBoundToTheUserMarkerEvidenceItWasWrittenFrom() {
        val first = NativeRecordingMarker(positionSeconds = 2L, content = "기존 메모",
            source = "glasses", timeBasis = "glasses_status_time")
        val second = first.copy(positionSeconds = 65L, content = "다음 메모")
        val whole = record(0, 1, 2).copy(source = ConversationSource.NATIVE,
            audioSamples = 180L * 16_000L, nativeMarkers = listOf(first, second))
        val chunk = whole.segments.take(1)
        val through = whole.endTimeOf(chunk.last())
        val ids = chunk.map { it.id }
        val fingerprint = SummaryCoverage.fingerprint(whole, chunk)
        fun accepts(row: ConversationRecord) = SummaryCoverage.bound(row, ids, fingerprint, through)
        fun changed(vararg markers: NativeRecordingMarker) = whole.copy(nativeMarkers = markers.toList())
        assertTrue(accepts(whole))
        assertFalse(accepts(changed(first.copy(content = "변경"), second)))
        assertFalse(accepts(changed(first.copy(content = ""), second)))
        assertFalse(accepts(changed(second)))
        assertFalse(accepts(changed(first.copy(positionSeconds = 66L), second)))
        assertTrue(accepts(changed(first, second.copy(content = "다른 구간 변경"))))
        assertTrue(accepts(changed(first, second, first.copy(positionSeconds = 181L))))
        assertFalse(SummaryCoverage.bound(whole, ids,
            SummaryCoverage.fingerprint(changed(), chunk), through))
        assertEquals(SummaryCoverage.fingerprint(changed(), chunk),
            SummaryCoverage.fingerprint(whole.copy(source = ConversationSource.REALTIME), chunk))
        assertEquals(SummaryCoverage.fingerprint(changed(), chunk),
            SummaryCoverage.fingerprint(whole.copy(audioSamples = 0L), chunk))
        assertNotEquals(SummaryMarkerFocus.fingerprintContext(whole, whole.segments),
            SummaryMarkerFocus.fingerprintContext(changed(first, second.copy(content = "변경")), whole.segments))
    }
}
