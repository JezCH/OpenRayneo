// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which finished recordings the maintenance tick may summarize again.
 *
 * The question this answer has to get right is narrow on purpose: a record the app has already
 * started summarizing and left short must be finished, and a record nothing ever tried must not be
 * pulled into a background sweep of the whole archive.
 */
class RecordSummaryResumeTest {
    private fun record(vararg minutes: Int, covered: Long = 0L, ended: Boolean = true,
                       audioPending: Boolean = false, processingPending: Boolean = false,
                       mode: ConversationMode = ConversationMode.MEETING) = ConversationRecord(
        id = "record-1", mode = mode, createdAt = 1_796_312_400_000L,
        segments = minutes.mapIndexed { index, minute ->
            SpeechSegment("s$index", minute * 60_000L, minute * 60_000L + 5_000L, "문장 $index",
                speaker = "김철수", personId = "person-1", timelineAt = 1_796_312_400_000L + minute * 60_000L)
        },
        endedAt = if (ended) 1_796_312_400_000L + 600_000L else null,
        audioPending = audioPending, processingPending = processingPending, summaryCoveredThrough = covered)

    private fun boundaryOf(row: ConversationRecord, minute: Int) =
        row.endTimeOf(row.segments.first { segment -> segment.beginMS == minute * 60_000L })

    @Test fun aPassThatStoppedShortLeavesTheRestOfTheRecordToBeFinished() {
        val whole = record(0, 1, 2, 3)
        val stopped = whole.copy(summaryCoveredThrough = boundaryOf(whole, 1))
        assertTrue(RecordSummaryResume.unfinished(stopped, owed = false))
        // Nothing left to read once the last utterance is covered.
        val done = whole.copy(summaryCoveredThrough = whole.endTimeOf(whole.segments.last()))
        assertFalse(RecordSummaryResume.unfinished(done, owed = false))
    }

    @Test fun aRecordNothingEverStartedIsNotSweptIntoABackgroundSummary() {
        // A record the archive has held for weeks, or one whose auto summary was off while it was
        // made: no pass wrote a part, so no tick may spend a free day's quota on it unasked.
        val untouched = record(0, 1, 2)
        assertFalse(RecordSummaryResume.unfinished(untouched, owed = false))
        // The same record is asked for again when this session has already undertaken its tail.
        assertTrue(RecordSummaryResume.unfinished(untouched, owed = true))
    }

    @Test fun aRecordWhoseAudioIsStillBeingReadWaitsForItsTranscript() {
        val whole = record(0, 1)
        val pending = whole.copy(processingPending = true)
        assertFalse(RecordSummaryResume.unfinished(pending, owed = true))
        val audioPending = whole.copy(audioPending = true)
        assertFalse(RecordSummaryResume.unfinished(audioPending, owed = true))
        // Once the transcript catches up, the tail this session put off is written.
        assertTrue(RecordSummaryResume.unfinished(whole, owed = true))
    }

    @Test fun aRecordStillBeingMadeIsTheLivePassToFinishNotTheTick() {
        assertFalse(RecordSummaryResume.unfinished(record(0, 1, ended = false), owed = true))
        // A record with no speech has no summary to write, and enrollment is not a conversation.
        assertFalse(RecordSummaryResume.unfinished(record(), owed = true))
        assertFalse(RecordSummaryResume.unfinished(record(0, 1, mode = ConversationMode.ENROLL), owed = true))
    }

    @Test fun theTicksFinishAStoppedRecordOnlyWhenItsWindowCouldHaveOpened() {
        // Six hours of the real fifteen-second maintenance tick. The record-end pass stopped at
        // t=0 on a spent free window that opens twenty minutes later.
        val whole = record(0, 1, 2, 3, 4)
        val windowOpensAt = 20 * 60_000L
        val sixHours = 6 * 60 * 60_000L
        val fingerprint = RecordSummaryResume.fingerprint(whole, "groq/llama")
        val ledger = SummaryRetryLedger(SummaryRetryLedger.Scope.RECORD)

        var attempts = 0
        var covered = 0L
        var finishedAt = -1L
        // The record-end pass itself: one attempt at t=0 that the spent window refuses. Every
        // further attempt in this loop is the maintenance tick — before this slice there were none.
        attempts++
        ledger.record(whole.id, SummaryRetryLedger.Reason.LIMITED, fingerprint, 0L)
        var now = 0L
        while (now <= sixHours) {
            val row = whole.copy(summaryCoveredThrough = covered)
            if (RecordSummaryResume.unfinished(row, owed = ledger.entry(row.id) != null) &&
                ledger.eligible(row.id, fingerprint, now)) {
                attempts++
                if (now >= windowOpensAt) {
                    covered = whole.endTimeOf(whole.segments.last())
                    ledger.clear(row.id)
                    finishedAt = now
                } else {
                    ledger.record(row.id, SummaryRetryLedger.Reason.LIMITED, fingerprint, now)
                }
            }
            now += 15_000L
        }
        // t=0 refused, 15분 refused (the window is still spent), 45분 written: three passes, not 1,440.
        assertEquals(3, attempts)
        assertEquals(45 * 60_000L, finishedAt)
        assertFalse(RecordSummaryResume.unfinished(whole.copy(summaryCoveredThrough = covered), owed = false))
    }

    @Test fun speechStoredOutOfOrderStillOwesItsTail() {
        // The tick asks "is anything left?" for every finished record every fifteen seconds; the
        // answer must not depend on the order segments happen to be stored in.
        val whole = record(0, 1, 2, 3)
        val reversed = whole.copy(segments = whole.segments.reversed(), summaryCoveredThrough = boundaryOf(whole, 1))
        assertTrue(RecordSummaryResume.unfinished(reversed, owed = false))
        val done = whole.copy(segments = whole.segments.reversed(),
            summaryCoveredThrough = whole.endTimeOf(whole.segments.last()))
        assertFalse(RecordSummaryResume.unfinished(done, owed = false))
    }

    @Test fun theRecordTheUserJustMadeIsFinishedBeforeOlderOnes() {
        fun row(id: String, ended: Long, covered: Long) = ConversationRecord(
            id = id, mode = ConversationMode.MEETING, createdAt = ended - 60_000L,
            segments = listOf(SpeechSegment("$id-s0", 0, 5_000L, "문장", timelineAt = ended - 60_000L)),
            endedAt = ended, summaryCoveredThrough = 0L)
        val rows = listOf(row("old", 1_796_300_000_000L, 0L), row("new", 1_796_312_400_000L, 0L))
        val next = rows.filter { RecordSummaryResume.unfinished(it, owed = true) }.maxByOrNull { it.endedAt ?: it.createdAt }
        assertEquals("new", next?.id)
    }
}
