// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * Which days the always-on archive speaks on, and what the maintenance tick pays to know it.
 *
 * The tick used to format the day of every utterance of every record, then for each candidate day
 * scan every record's every utterance again (measured: about 0.8 s per tick on three months of daily
 * recordings, about 12.5 s on a year, on the thread a capture start waits behind). These tests hold
 * the answer to the same questions — the days of a record, the records of a day, and when the answer
 * may be reused — and hold the reuse itself, by counting the day conversions the index performs.
 */
class AlwaysOnDayIndexTest {
    private val zone = ZoneId.of("Asia/Seoul")
    private var conversions = 0
    private val dayOf: (Long) -> String = { at ->
        conversions++
        java.time.Instant.ofEpochMilli(at).atZone(zone).toLocalDate().toString()
    }
    private val today: LocalDate = LocalDate.now(zone)

    private fun at(date: LocalDate, hour: Int, minute: Int = 0) =
        date.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    /** A record whose speech sits at the given day/hour pairs, in the order they are stored. */
    private fun record(id: String, vararg where: Pair<Int, Int>, sequence: Long = 1L,
                       source: ConversationSource = ConversationSource.ALWAYS_ON): ConversationRecord {
        val segments = where.mapIndexed { index, (day, hour) ->
            val start = at(today.minusDays(day.toLong()), hour)
            SpeechSegment("$id-$index", index * 60_000L, index * 60_000L + 5_000L, "문장 $index",
                timelineAt = start, timelineEndAt = start + 5_000L)
        }
        return ConversationRecord(id = id, mode = ConversationMode.DAILY, createdAt = segments.firstOrNull()?.timelineAt ?: 0L,
            segments = segments, source = source, endedAt = segments.lastOrNull()?.timelineEndAt, changeSequence = sequence)
    }

    private fun day(ago: Int) = today.minusDays(ago.toLong()).toString()

    @Test fun aDaysRecordingIsOneDay() {
        val index = AlwaysOnDayIndex(dayOf)
        val row = record("r1", 2 to 9, 2 to 10, 2 to 11)
        assertEquals(listOf(day(2)), index.days(listOf(row)))
        assertTrue(index.covers(row, day(2)))
        assertFalse(index.covers(row, day(1)))
        assertFalse(index.covers(row, day(3)))
    }

    @Test fun aRecordingThatCrossesMidnightSpeaksOnBothDays() {
        val index = AlwaysOnDayIndex(dayOf)
        // An always-on session started before midnight and still running after it.
        val row = record("r1", 2 to 23, 1 to 0, 1 to 1)
        assertEquals(listOf(day(2), day(1)).sorted(), index.days(listOf(row)).sorted())
        assertTrue(index.covers(row, day(2)))
        assertTrue(index.covers(row, day(1)))
        assertFalse(index.covers(row, day(0)))
    }

    @Test fun aDayIsClaimedOnlyForSpeechThatIsOnIt() {
        val index = AlwaysOnDayIndex(dayOf)
        // Speech on two days with a silent day between them: the span brackets the gap, so the
        // membership question is still answered from the speech itself.
        val row = record("r1", 4 to 9, 2 to 9)
        assertEquals(listOf(day(4), day(3), day(2)).sorted(), index.days(listOf(row)).sorted())
        assertFalse(index.covers(row, day(3)))
        assertTrue(index.days(listOf(row)).contains(day(3)))
        // The tick never enqueues a day whose record list came back empty, so a bracketed day with
        // no speech costs nothing and writes nothing.
    }

    @Test fun speechStoredOutOfOrderStillHasTheRightLastDay() {
        val index = AlwaysOnDayIndex(dayOf)
        val row = record("r1", 1 to 9, 3 to 9, 2 to 9)
        assertEquals(listOf(day(3), day(2), day(1)).sorted(), index.days(listOf(row)).sorted())
        assertTrue(index.covers(row, day(1)))
    }

    @Test fun theAnswerIsReusedUntilTheRecordChanges() {
        val index = AlwaysOnDayIndex(dayOf)
        val row = record("r1", 5 to 9, 5 to 10, 5 to 11)
        index.days(listOf(row))
        val first = conversions
        assertTrue(first > 0)
        conversions = 0
        assertEquals("a settled record is not read again by the tick", listOf(day(5)), index.days(listOf(row)))
        assertEquals(0, conversions)
        // Membership still confirms one utterance, never the whole record.
        assertTrue(index.covers(row, day(5)))
        assertEquals(1, conversions)
        // A save is a new changeSequence: the record is read again, once.
        val grown = row.copy(segments = row.segments + SpeechSegment("r1-9", 0, 1, "문장",
            timelineAt = at(today.minusDays(5), 12)), changeSequence = 2L)
        conversions = 0
        assertTrue(index.covers(grown, day(5)))
        assertEquals("the changed record's span is measured again, not its whole speech", 3, conversions)
    }

    @Test fun recordsTheArchiveNoLongerHoldsAreForgotten() {
        val index = AlwaysOnDayIndex(dayOf)
        val kept = record("kept", 1 to 9)
        val gone = record("gone", 1 to 10)
        assertEquals(listOf(day(1)), index.days(listOf(kept, gone)))
        index.trim(listOf(kept.id))
        conversions = 0
        index.days(listOf(kept))
        assertEquals(0, conversions)
    }

    @Test fun aRecordWithAClockThatJumpsIsAnsweredFromItsSpeech() {
        val index = AlwaysOnDayIndex(dayOf)
        // Corrupt or restored clock: a session that claims years. The span is not enumerated, the
        // record's own speech answers instead.
        val row = record("r1", 400 to 9, 1 to 9)
        val days = index.days(listOf(row))
        assertEquals(listOf(day(400), day(1)).sorted(), days.sorted())
        assertTrue(index.covers(row, day(1)))
        assertFalse(index.covers(row, day(200)))
    }

    @Test fun anEmptyRecordSpeaksOnNoDay() {
        val index = AlwaysOnDayIndex(dayOf)
        val empty = ConversationRecord(id = "r1", mode = ConversationMode.DAILY, source = ConversationSource.ALWAYS_ON)
        assertTrue(index.days(listOf(empty)).isEmpty())
        assertFalse(index.covers(empty, day(0)))
    }
}
