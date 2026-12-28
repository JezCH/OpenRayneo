// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * One written part of a running summary, as a commit to the record it was written from.
 *
 * A running summary reads only the speech a record has not covered yet and hands each written part
 * over the moment it is done ([ConversationSummarizer.coverTail]), because a free limit can end the
 * pass after any part and the parts already paid for must not be lost. That hand-over used to be a
 * plain assignment onto the copy of the record the capture worker held, which is only sound while
 * one thread both captures and writes summaries. The part is now applied to the record as it stands
 * at the moment of the commit, from the summary's own thread, so:
 *
 *  - speech that arrived while the model was answering is kept — the whole record is stored as one
 *    value, so a part written onto a copy taken a minute earlier would put the older speech back;
 *  - a part whose words or speaker changed while it was being written is dropped instead of
 *    describing words the record no longer holds ([SummaryCoverage.bound]);
 *  - the summary boundary never moves backwards over speech this part did not read.
 *
 * What the commit then means — the revision, which written results go out of date, which day
 * summaries lose their source — stays [RecordCommit]'s to decide; this only says what the record
 * holds after the part landed.
 */
internal object SummaryPartCommit {
    /** A part carries only newly extracted memories, never a snapshot of the stored list. */
    class Part(val text: String, val memories: List<AttributedMemory>, val coveredThrough: Long,
               val segmentIds: List<String>, val fingerprint: String)

    /**
     * [current] with [part] written into it, or null when the record no longer holds the speech the
     * part was written from, in which case nothing is stored and the boundary stays where it was.
     */
    fun apply(current: ConversationRecord, kind: String, part: Part): ConversationRecord? {
        if (!SummaryCoverage.bound(current, part.segmentIds, part.fingerprint, part.coveredThrough)) return null
        val text = if (current.summary.isBlank()) part.text else current.summary.trimEnd() + "\n\n" + part.text
        return current.copy(summary = text, memories = dedupe(current.memories + part.memories).take(MAX_MEMORIES),
            // Covers the record only when no utterance of it is past this part's boundary.
            summaryStale = !SummaryCoverage.upToDate(current, part.coveredThrough),
            summaryCoveredThrough = maxOf(current.summaryCoveredThrough, part.coveredThrough),
            // One running summary per record, replaced where it stands instead of a new copy a minute.
            summaries = current.summaries.filterNot { it.kind == kind } +
                RecordSummary(kind, text, recordIds = listOf(current.id)))
    }

    /** The same fact said twice in two parts is one memory that cites both utterances. */
    fun dedupe(all: List<AttributedMemory>): List<AttributedMemory> {
        val seen = HashMap<String, Int>()
        val out = ArrayList<AttributedMemory>()
        for (memory in all) {
            val key = normalize(memory.subject) + '\u0000' + normalize(memory.text) + '\u0000' + memory.kind
            val at = seen[key]
            if (at == null) {
                seen[key] = out.size
                out += memory
            } else {
                val previous = out[at]
                out[at] = previous.copy(sourceIds = (previous.sourceIds + memory.sourceIds).distinct())
            }
        }
        return out
    }

    private fun normalize(text: String) = text.replace(Regex("\\s+"), " ").trim().lowercase()

    /** Bound on stored memories when a long record is summarized in many parts. */
    const val MAX_MEMORIES = 240
}
