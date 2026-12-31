// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.security.MessageDigest

/**
 * What part of a record its running summary has already covered.
 *
 * A record is summarized while it is still being written, and each live summary used to be a
 * summary of the *whole* record: every minute the phone sent the entire transcript again, so a
 * meeting longer than one free request either re-sent the same speech until the free budget ran out
 * or never produced a summary at all once the record outgrew a single request. Nothing recorded
 * *how far* a summary had reached, so there was no cheaper thing to do.
 *
 * A record now remembers the end of the last utterance its running summary covered
 * ([ConversationRecord.summaryCoveredThrough]). A summary pass takes only the utterances after it,
 * so the model reads each sentence once, silence costs nothing, and a record of any length keeps its
 * summary current one minute at a time. Speech is appended as it is recognized, so a single boundary
 * marks the covered prefix. Speech that a later pass inserts *before* the boundary (a backfill or a
 * speaker correction) is not spliced into the running summary: that record is marked
 * `summaryStale`, and the manual summary rebuilds the whole text in one piece.
 *
 * A commit is bound to the exact utterances it was written from ([fingerprint]): if their text or
 * speaker changed while the model was answering, the part is not written and the boundary stays
 * where it was, instead of a summary sentence citing words that no longer exist.
 */
internal object SummaryCoverage {
    /** The utterances a summary pass must still cover, in record time order, and its new boundary. */
    data class Tail(val segments: List<SpeechSegment>, val through: Long) {
        val empty: Boolean get() = segments.isEmpty()
    }

    /** Utterances not covered yet, ordered by the time they were said. */
    fun tail(record: ConversationRecord): Tail {
        val ordered = ordered(record)
        val from = record.summaryCoveredThrough
        val pending = if (from <= 0L) ordered else ordered.filter { record.timeOf(it) >= from }
        return Tail(pending, pending.lastOrNull()?.let(record::endTimeOf) ?: from)
    }

    /** Record time order: what the summary reads, rather than the order array slots happen to have. */
    fun ordered(record: ConversationRecord): List<SpeechSegment> =
        record.segments.sortedWith(compareBy({ record.timeOf(it) }, { it.sourceChannel }, { it.id }))

    /** Whether a boundary at [through] leaves no utterance unread, i.e. the record is covered. */
    fun upToDate(record: ConversationRecord, through: Long): Boolean =
        record.segments.none { record.timeOf(it) >= through }

    /**
     * Whether any speech is still past the recorded boundary, answered without ordering the speech.
     *
     * [tail] orders the whole record to build the list a pass reads; the maintenance tick asks only
     * whether there is anything left to read, and asked it for every finished record every fifteen
     * seconds. On three months of recordings that was a full sort of the archive per tick, on the
     * thread a capture start waits behind, so the question has its own answer that allocates nothing.
     * A boundary of zero is the first pass, which reads the whole record.
     */
    fun owes(record: ConversationRecord): Boolean {
        val from = record.summaryCoveredThrough
        return if (from <= 0L) record.segments.isNotEmpty() else record.segments.any { record.timeOf(it) >= from }
    }

    /**
     * Exactly what a model answer was written from: the utterance identity and the words and speaker
     * it showed. A commit is dropped when this no longer matches the record.
     */
    fun fingerprint(record: ConversationRecord, segments: List<SpeechSegment>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (segment in segments) {
            digest.update(segment.id.toByteArray())
            digest.update(0)
            digest.update(segment.text.toByteArray())
            digest.update(0)
            digest.update((segment.personId ?: "-").toByteArray())
            digest.update(0)
            digest.update(record.timeOf(segment).toString().toByteArray())
            digest.update(0)
        }
        val markers = SummaryMarkerFocus.fingerprintContext(record, segments)
        if (markers.isNotEmpty()) {
            digest.update("\u0000userMarkers\u0000".toByteArray())
            digest.update(markers.toByteArray())
        }
        return digest.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    /** The record still contains this exact speech, so the part written from it can land. */
    fun bound(record: ConversationRecord, ids: List<String>, fingerprint: String, through: Long): Boolean {
        val byId = record.segments.associateBy { it.id }
        val segments = ids.map { byId[it] ?: return false }
        if (fingerprint(record, segments) != fingerprint) return false
        // A boundary never moves backwards over speech this part did not read.
        return through >= record.summaryCoveredThrough
    }
}
