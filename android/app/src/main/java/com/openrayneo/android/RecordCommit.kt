// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.time.Instant
import java.time.ZoneId

/**
 * What a commit to a record means, apart from how it is stored and when it is shown.
 *
 * A record holds two kinds of content: the speech — the utterances, who said them, the audio they
 * came from and whether the transcription is complete — and everything the app and the models wrote
 * from that speech: the summaries, the memories, the Agent's results and the follow-up candidates.
 * Each written result remembers the record revision it was written from, and is shown as out of date
 * when that revision has moved since. So the revision may move only when the speech moved:
 * a summary is written from the speech, and can never be part of what a summary was written from.
 * When the record's own summary, its memories or a written part landed in that count, every
 * finished summary reading of a record made its own citations look edited — the memory source of an
 * answered question, the follow-up candidates the user had just taken from the transcript, and the
 * Agent's results all went stale although not a word had changed.
 */
internal object RecordCommit {
    /**
     * Keys that are written from the speech, and so are not part of it. A field added to the record
     * later counts as speech until it is named here, which only ever makes a commit look bigger.
     */
    private val WRITTEN_FROM_SPEECH = setOf(
        "revision", "changeSequence", "derived",
        "summary", "summaryStale", "summaryCoveredThrough", "summaries", "memories")

    /** The record as the speech it was written from: the same value whenever nothing spoken changed. */
    fun sourceSnapshot(record: ConversationRecord): String =
        record.json().apply { WRITTEN_FROM_SPEECH.forEach(::remove) }.toString()

    /**
     * [next] with the results written from the speech as [stored] holds them.
     *
     * A record is stored as one value, and its speech is committed by the capture while its summary,
     * its memories and how far that summary has covered are written from the summary's own thread. A
     * capture copy taken a moment earlier must not put an older summary back, so a speech commit
     * carries the results as the archive holds them.
     *
     * `summaryStale` is only ever raised here: speech moving makes a summary out of date, and only a
     * summary itself says it is current again.
     */
    fun keepingStoredResults(stored: ConversationRecord, next: ConversationRecord): ConversationRecord =
        next.copy(summary = stored.summary, memories = stored.memories, summaries = stored.summaries,
            summaryCoveredThrough = stored.summaryCoveredThrough,
            summaryStale = stored.summaryStale || next.summaryStale)

    /** A commit to one record: what is stored, and which days its utterance changes touched. */
    class Plan(val saved: ConversationRecord, val changedDays: Set<String>)

    /**
     * The record after this commit: its revision moves only when the speech moved, a result written
     * from another revision is marked out of date, and a day whose speech changed loses its day
     * summary. The caller stores the result and settles the days that other records own.
     */
    fun plan(old: ConversationRecord?, next: ConversationRecord, sequence: Long): Plan {
        val version = if (old == null || sourceSnapshot(old) != sourceSnapshot(next)) (old?.revision ?: 0) + 1 else old.revision
        val derived = (old?.derived.orEmpty() + next.derived).groupBy { it.id }.values.map { entries -> entries.maxBy { it.revision } }
            .map { if (it.sourceRevision != version) it.copy(stale = true) else it }
        val changedDays = changedSummaryDays(old, next)
        val saved = next.copy(revision = version, changeSequence = sequence, derived = derived,
            summaries = next.summaries.map { if (it.kind == "day_end" && it.day in changedDays) it.copy(stale = true) else it })
        return Plan(saved, changedDays)
    }

    /**
     * A new sentence today must not invalidate unchanged historical days of an ongoing recording.
     * Compare the actual segment and its assigned day.
     */
    private fun changedSummaryDays(old: ConversationRecord?, next: ConversationRecord): Set<String> {
        val zone = ZoneId.systemDefault()
        fun day(record: ConversationRecord, segment: SpeechSegment) =
            Instant.ofEpochMilli(record.timeOf(segment)).atZone(zone).toLocalDate().toString()
        val previous = old?.segments.orEmpty().associateBy { it.id }.toMutableMap()
        val changed = mutableSetOf<String>()
        for (segment in next.segments) {
            val before = previous.remove(segment.id)
            if (old == null || before == null) {
                changed += day(next, segment)
            } else if (old.transcriptIncomplete != next.transcriptIncomplete ||
                before.json().toString() != segment.json().toString()) {
                // The summary input includes the recording's completeness flag.
                changed += day(old, before)
                changed += day(next, segment)
            } else if (old.timeOf(before) != next.timeOf(segment)) {
                val oldDay = day(old, before)
                val nextDay = day(next, segment)
                if (oldDay != nextDay) {
                    changed += oldDay
                    changed += nextDay
                }
            }
        }
        if (old != null) previous.values.forEach { changed += day(old, it) }
        return changed
    }
}
