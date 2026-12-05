// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.time.LocalDate

/**
 * Which calendar days a recording speaks on, without reading its speech again.
 *
 * Two fifteen-second maintenance questions needed the day of every utterance of every record: which
 * days of always-on recording still have no day summary ([ConversationController.scheduleDaySummaries])
 * and which records belong to a day being summarized. Asking them the direct way — format the day of
 * each utterance, then for each candidate day scan every record's every utterance again — cost
 * 9.4 million day conversions per tick on three months of daily recordings and 158 million on a year
 * (measured, `work/round1752`): about 0.75 s and about 13 s of the phone's `conversation-processing`
 * thread every fifteen seconds, on the same thread a capture start and the live recognizer queue
 * behind. That thread is where the app's own rule lives — "an explicit user call must not wait behind
 * background summary work" (05 ledger, 2026-12-05 09:03/09:16 KST).
 *
 * A recording is one continuous session, so the days its speech touches are exactly the days between
 * its first and last utterance: the reasoning is per record, not per utterance, and it holds until
 * that record changes. So the answer is computed once per record per [ConversationRecord.changeSequence]
 * and kept, and a tick pays for the records that changed since the last one — normally just the
 * record being made.
 *
 * [covers] still confirms membership from the speech itself, so a day is never claimed for a record
 * only because its first and last utterance bracket it (a record whose clock jumps, or a gap the
 * archive cannot see, falls back to the exact answer at the cost of one scan for that record).
 *
 * The index is a cache, not a store: it holds nothing that is not rebuildable from the repository,
 * and it is only ever touched from the controller's worker thread.
 */
internal class AlwaysOnDayIndex(private val dayOf: (Long) -> String) {
    private class Span(val sequence: Long, val first: String, val last: String)

    private val spans = HashMap<String, Span>()

    /** The first and last day this record speaks on, or null when it has no speech. */
    private fun span(record: ConversationRecord): Span? {
        val known = spans[record.id]
        if (known != null && known.sequence == record.changeSequence) return known
        if (record.segments.isEmpty()) { spans.remove(record.id); return null }
        var first = Long.MAX_VALUE
        var last = Long.MIN_VALUE
        for (segment in record.segments) {
            val at = record.timeOf(segment)
            if (at < first) first = at
            if (at > last) last = at
        }
        val span = Span(record.changeSequence, dayOf(first), dayOf(last))
        spans[record.id] = span
        return span
    }

    /** Every day these records speak on, oldest first. */
    fun days(records: List<ConversationRecord>): List<String> {
        val days = sortedSetOf<String>()
        for (record in records) {
            val span = span(record) ?: continue
            if (span.first == span.last) { days += span.first; continue }
            val first = LocalDate.parse(span.first)
            val last = LocalDate.parse(span.last)
            if (last.toEpochDay() - first.toEpochDay() > MAX_DAYS_PER_RECORD) {
                // A record whose clock jumped years is answered exactly, and only for its own speech.
                record.segments.mapTo(days) { dayOf(record.timeOf(it)) }
            } else {
                var cursor = first
                while (!cursor.isAfter(last)) { days += cursor.toString(); cursor = cursor.plusDays(1) }
            }
        }
        return days.toList()
    }

    /** Whether this record speaks at all on [date]. Confirmed from its speech, not from the span. */
    fun covers(record: ConversationRecord, date: String): Boolean {
        val span = span(record) ?: return false
        if (date < span.first || date > span.last) return false
        return record.segments.any { dayOf(record.timeOf(it)) == date }
    }

    /** Forgets records the repository no longer holds, so the cache follows the archive. */
    fun trim(live: Collection<String>) {
        if (spans.size <= live.size) return
        val keep = live.toHashSet()
        spans.keys.retainAll(keep)
    }

    private companion object {
        /** A session that claims more days than this is answered from its speech instead. */
        const val MAX_DAYS_PER_RECORD = 32L
    }
}
