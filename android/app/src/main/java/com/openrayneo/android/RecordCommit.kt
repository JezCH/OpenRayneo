// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject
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
 *
 * Every capture commit pays for this question, and an always-on record is thousands of utterances
 * long, so the answer is read once and kept ([StoredSpeech]) instead of being written out again for
 * each commit. The plan builds the record once, reads the speech off that value, and the record is
 * stored as the same speech with what was written from it appended — one write of the utterances per
 * commit, and the commit's cost follows what changed rather than how long the recording is.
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
    fun sourceSnapshot(record: ConversationRecord): String {
        val json = record.json()
        WRITTEN_FROM_SPEECH.forEach(json::remove)
        return json.toString()
    }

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

    /** Exact rejected claim at the original source version, not a semantic conflict guess. */
    private fun claimFingerprint(memory: AttributedMemory, sources: Map<String, SpeechSegment>): String? {
        if (memory.sourceIds.isEmpty()) return null
        val ids = memory.sourceIds.distinct().sorted()
        val segments = ids.map { sources[it] ?: return null }
        val value = buildString {
            fun field(text: String?) {
                append(text?.length ?: -1).append(':')
                if (text != null) append(text)
            }
            field("memory-claim-v1")
            field(memory.speakerId); field(memory.subjectId); field(memory.subject)
            field(memory.text); field(memory.kind); field(segments.size.toString())
            for (segment in segments) {
                field(segment.id); field(segment.revision.toString()); field(segment.text)
                field(segment.personId); field(segment.speaker); field(segment.identityBasis)
                field(segment.stable.toString()); field(segment.mixed.toString())
            }
        }
        return java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    /** Keep user-authored corrections separate from regenerable AI results. Only the explicit
     * correction writer can replace a protected ID. An absent correction is restored only if
     * every linked source still exists; no inference from an old timestamp or text is allowed. */
    fun preserveUserCorrections(old: ConversationRecord?, next: ConversationRecord,
                                correctedMemoryId: String? = null): List<AttributedMemory> {
        if (old == null) return next.memories
        if (correctedMemoryId == null && old.memories == next.memories) return next.memories
        val previous = old.memories.filter { it.userCorrectionRevision != null }.associateBy { it.id }
        val explicit = correctedMemoryId?.let { id ->
            val before = checkNotNull(old.memories.singleOrNull { it.id == id })
            val after = checkNotNull(next.memories.singleOrNull { it.id == id })
            check(after.userCorrectionRevision == old.revision && after.sourceIds == before.sourceIds &&
                after.speakerId == before.speakerId && after.kind == before.kind)
            val rejected = if (before.subjectId != after.subjectId || before.subject != after.subject || before.text != after.text)
                claimFingerprint(before, old.segments.associateBy { it.id }) else null
            val history = (before.supersededClaimHashes + listOfNotNull(rejected)).distinct()
            after.copy(supersededClaimHashes = history.take(1) + history.drop(1).takeLast(63))
        }
        val incoming = next.memories.filter { it.userCorrectionRevision == null ||
            it.id in previous || it.id == correctedMemoryId }
        if (previous.isEmpty() && explicit == null) return incoming
        val incomingIds = incoming.mapTo(HashSet()) { it.id }
        val sourceIds = next.segments.mapTo(HashSet()) { it.id }
        val protected = previous.values.filter { memory -> memory.id in incomingIds ||
            (memory.sourceIds.isNotEmpty() && memory.sourceIds.all { it in sourceIds }) }
            .associateByTo(LinkedHashMap()) { it.id }
        if (explicit != null) protected[explicit.id] = explicit
        // Remove only exact duplicates of a retained correction, never other claims from
        // the same utterance. Keep the corrected identity and original source links.
        fun sameClaim(a: AttributedMemory, b: AttributedMemory): Boolean =
            a.sourceIds.toSet() == b.sourceIds.toSet() && a.speakerId == b.speakerId &&
                a.subjectId == b.subjectId && a.subject == b.subject && a.text == b.text && a.kind == b.kind
        val rejectedClaims = protected.values.flatMap { it.supersededClaimHashes }.toHashSet()
        val sources = if (rejectedClaims.isEmpty()) emptyMap() else next.segments.associateBy { it.id }
        val result = ArrayList<AttributedMemory>()
        val seenProtected = HashSet<String>()
        for (memory in incoming) {
            val correction = protected[memory.id]
            if (correction != null) {
                if (seenProtected.add(correction.id)) result += correction
            } else if (protected.values.none { sameClaim(it, memory) } &&
                (rejectedClaims.isEmpty() || claimFingerprint(memory, sources) !in rejectedClaims)) result += memory
        }
        result += protected.values.filter { seenProtected.add(it.id) }
        return result
    }

    /**
     * A commit to one record: what is stored, and which days its utterance changes touched.
     *
     * [stored] is the record as the archive takes it — a value [ConversationRecord.parse] reads back
     * as [saved] — written by the plan that decided it, so the caller keeps what it already holds
     * instead of writing the whole record out a second time.
     */
    class Plan(
        val saved: ConversationRecord,
        val changedDays: Set<String>,
        /** The speech of [saved]: the value [sourceSnapshot] gives it, kept for the next commit. */
        val speech: String,
        val stored: String,
    ) {
        /** The stored value read back, for the callers that need the record rather than its text. */
        fun storedRecord(): ConversationRecord = ConversationRecord.parse(JSONObject(stored))
    }

    /**
     * The record after this commit: its revision moves only when the speech moved, a result written
     * from another revision is marked out of date, and a day whose speech changed loses its day
     * summary. The caller stores the result and settles the days that other records own.
     *
     * [storedSpeech] is what [StoredSpeech] holds for [old]; when it is not given, it is read from
     * [old] itself.
     */
    fun plan(old: ConversationRecord?, next: ConversationRecord, sequence: Long,
             storedSpeech: String? = null, correctedMemoryId: String? = null): Plan {
        val record = next.json()
        // The speech is this record without what was written from it: take those keys out and read the
        // answer once. Nothing is read again after that — the value that is stored is this same speech
        // with the committed values appended.
        WRITTEN_FROM_SPEECH.forEach(record::remove)
        val speech = record.toString()
        val previous = storedSpeech ?: old?.let(::sourceSnapshot)
        val version = if (old == null || previous != speech) (old?.revision ?: 0) + 1 else old.revision
        val derived = (old?.derived.orEmpty() + next.derived).groupBy { it.id }.values.map { entries -> entries.maxBy { it.revision } }
            .map { if (it.sourceRevision != version) it.copy(stale = true) else it }
        val changedDays = changedSummaryDays(old, next)
        val saved = next.copy(revision = version, changeSequence = sequence, derived = derived,
            memories = preserveUserCorrections(old, next, correctedMemoryId),
            summaries = next.summaries.map { if (it.kind == "day_end" && it.day in changedDays) it.copy(stale = true) else it })
        val written = JSONObject().put("revision", saved.revision).put("changeSequence", saved.changeSequence)
            .put("derived", JSONArray(saved.derived.map { it.json() }))
            .put("summary", saved.summary).put("summaryStale", saved.summaryStale)
            .put("summaries", JSONArray(saved.summaries.map { it.json() }))
            .put("memories", JSONArray(saved.memories.map { it.json() }))
            .apply { if (saved.summaryCoveredThrough > 0) put("summaryCoveredThrough", saved.summaryCoveredThrough) }
        return Plan(saved, changedDays, speech, withWritten(speech, written))
    }

    /**
     * The record as one value: the speech that was read, with what was written from it as the rest of
     * the same object. Both parts are JSON objects, so the value is the speech without its closing
     * brace, a comma, and the written part without its opening brace. A record always holds speech
     * (its id, mode and creation, its utterances), so the speech object is never empty.
     */
    private fun withWritten(speech: String, written: JSONObject): String {
        val body = written.toString()
        return StringBuilder(speech.length + body.length)
            .append(speech, 0, speech.length - 1).append(',').append(body, 1, body.length).toString()
    }

    /**
     * A new sentence today must not invalidate unchanged historical days of an ongoing recording.
     * Compare the actual segment and its assigned day.
     *
     * A capture carries the utterances it already had as the same objects, so an utterance that is
     * the same object cannot have changed and is not written out again; only the utterance that
     * moved is read.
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
                (before !== segment && before.json().toString() != segment.json().toString())) {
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

/**
 * The speech of each record as it was last stored.
 *
 * Reading a record's speech costs a write of the whole record — thousands of utterances for a
 * day-long recording — and a commit that decided nothing about the speech still needs the answer.
 * So the speech that was stored is kept here as it was read, and a commit compares against it.
 * Only [RecordCommit.plan] may change the speech of a record; a path that stores anything else
 * (a derived result, a day summary of another record) leaves it as it stands.
 *
 * Only the records committed most recently are kept (the recording being captured, and the ones a
 * day summary just settled). A record that is not kept is read once more when it is committed
 * again, which costs what every commit used to cost and decides exactly the same thing.
 */
internal class StoredSpeech(private val keep: Int = 8) {
    private val speech = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > keep
    }

    /** The speech [record] was stored with; read once for a record this process has not kept. */
    fun of(record: ConversationRecord): String = speech.getOrPut(record.id) { RecordCommit.sourceSnapshot(record) }

    /** The stored record's speech, as the commit that stored it already read it. */
    fun remember(record: ConversationRecord, storedSpeech: String) { speech[record.id] = storedSpeech }
}
