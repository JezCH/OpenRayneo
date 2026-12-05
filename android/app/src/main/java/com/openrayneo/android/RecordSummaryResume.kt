// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * Which finished recordings still owe the user a summary of what was said in them.
 *
 * A record is summarized while it is still being written ([ConversationController]'s one-minute
 * `rolling` pass) and once more the moment it stops (`record_end`), and both passes write only the
 * speech they have not covered yet ([SummaryCoverage]). When a free model's window ends in the
 * middle of the last pass, the parts already paid for are saved and the pass simply stops — and
 * after that nothing asked for the rest: the live pass had stopped, the record-end pass had already
 * run, and the day summary reads the record's transcript rather than writing the record's own
 * summary back. The record therefore stayed "요약 갱신 필요" for as long as it existed, its tail
 * never entered its summary or its memories, and only a hand-typed manual summary could finish it.
 * A record stopped while its audio was still being transcribed had the same fate from the other
 * side: `record_end` was skipped at the stop and never asked for again once the transcript caught up.
 *
 * The app asks again only for a record it has actually undertaken: one where a pass has already
 * written something ([ConversationRecord.summaryCoveredThrough] beyond the first utterance), or one
 * whose tail the app itself put off in this session ([owed]). That is what keeps this from becoming
 * a sweep that suddenly summarizes every old record in the archive on the first tick after an
 * update, at the cost of a free day's quota.
 */
internal object RecordSummaryResume {
    /** What a summary of this record would be written from, as one comparable value. */
    fun fingerprint(record: ConversationRecord, model: String): String =
        SummaryRetryLedger.fingerprint(listOf(record.id to record.changeSequence), model)

    /**
     * A finished recording whose own summary stops short of its speech.
     *
     * [owed] is true when this session has already undertaken the record's remaining tail — the
     * record-end pass ran and stopped, or the record stopped while its audio was still being read.
     */
    fun unfinished(record: ConversationRecord, owed: Boolean): Boolean =
        record.endedAt != null && !record.processingPending && !record.audioPending &&
            record.mode != ConversationMode.ENROLL && record.segments.isNotEmpty() &&
            (record.summaryCoveredThrough > 0 || owed) && !SummaryCoverage.tail(record).empty
}
