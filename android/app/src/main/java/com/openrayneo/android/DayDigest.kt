// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * What a day's summary is written from.
 *
 * A day of always-on recording is many hours of speech, so the day summary used to be planned and
 * sent as one huge transcript: `SummaryPacking` measured the whole day by building the request body
 * for every growing prefix (quadratic in the day's utterances), the 15-second maintenance tick
 * re-planned the whole day each time an attempt was cut short by a free limit, and the parts already
 * paid for lived only in memory. The day's speech was also read by a model twice — once while the
 * recording was summarized as it grew, and again for the day.
 *
 * A day is therefore no longer summarized from the day's transcript. Each record already carries a
 * summary of its own speech ([SummaryCoverage]), and those written summaries are what the day is
 * built from — the hierarchy the online-meeting literature describes as the summary of summaries
 * ([Schneider, "Policies and Evaluation for Online Meeting Summarization", arXiv:2502.03111] calls
 * re-summarizing the whole input "full rewriting" with very high processing redundancy; Zoom's
 * AutoMin system builds the long summary from segment summaries and then summarizes those
 * summaries [aclanthology.org/2023.inlg-genchal.14]).
 *
 * A record's own summary is reused only when it really speaks for that day: every one of its
 * utterances belongs to the day, the summary is not stale, and it has read all of its speech (or it
 * was written by the whole-record path before coverage was recorded, which read everything). A
 * record that spans midnight cannot speak for either day, and a record whose summary stopped short
 * is read from its own transcript — that record's day alone, never the whole day again.
 */
internal object DayDigest {
    /** What one of the day's records contributes. */
    sealed class Pick {
        val from: Long get() = when (this) {
            is Written -> fromMS
            is Unwritten -> fromMS
        }

        /** The record's own summary already covers all of its speech, and all of it is this day. */
        data class Written(val recordId: String, val fromMS: Long, val toMS: Long, val summary: String) : Pick()

        /** The day's part of this record has to be read from its own transcript. */
        data class Unwritten(val record: ConversationRecord, val fromMS: Long, val toMS: Long) : Pick()
    }

    /** One part of the day a model may read: a record's day contribution with a time label. */
    data class Section(val recordId: String, val fromMS: Long, val toMS: Long, val text: String)

    sealed class Plan {
        /** Consecutive groups of sections in day order; their concatenation is exactly the day. */
        data class Ready(val parts: List<List<Section>>) : Plan()

        /** One record's contribution alone is larger than this model accepts in a single request. */
        data class TooLarge(val section: Section, val tokens: Int, val budget: Int) : Plan()
    }

    /**
     * What each of [records] contributes to the summary of [date], in time order. [dayOf] answers
     * which day an instant belongs to, so the caller keeps its timezone in one place.
     */
    fun picks(records: List<ConversationRecord>, date: String, dayOf: (Long) -> String): List<Pick> =
        records.mapNotNull { record -> pick(record, date, dayOf) }.sortedBy { it.from }

    private fun pick(record: ConversationRecord, date: String, dayOf: (Long) -> String): Pick? {
        val segments = record.segments.filter { dayOf(record.timeOf(it)) == date }
        if (segments.isEmpty()) return null
        val from = segments.minOf(record::timeOf)
        val to = segments.maxOf(record::endTimeOf)
        val oneDay = segments.size == record.segments.size
        // 0 means the summary was written before coverage was recorded: that path always read the
        // whole record, so an old summary speaks for it without a boundary.
        val covered = record.summaryCoveredThrough == 0L || SummaryCoverage.upToDate(record, record.summaryCoveredThrough)
        return if (oneDay && covered && !record.summaryStale && record.summary.isNotBlank())
            Pick.Written(record.id, from, to, SummaryConservation.narrative(record.summary))
        else Pick.Unwritten(dayPart(record, segments), from, to)
    }

    /**
     * The record as if it were only this day's speech: a summary of it says what that day held and
     * nothing about another day, and it starts from nothing rather than trusting a boundary that
     * belongs to the whole record.
     */
    private fun dayPart(record: ConversationRecord, segments: List<SpeechSegment>) = record.copy(
        segments = segments, memories = emptyList(), summary = "", summaryStale = false,
        summaryCoveredThrough = 0L, summaries = emptyList())

    /**
     * Cuts the day into requests this model accepts. A record's contribution is indivisible — half a
     * record's summary is not a smaller part of the day, it is a different (and false) statement
     * about it — so a contribution that alone exceeds the budget is reported instead of cut.
     */
    fun pack(sections: List<Section>, budget: Int?, measure: (List<Section>) -> Int): Plan {
        if (sections.isEmpty()) return Plan.Ready(emptyList())
        if (budget == null || budget <= 0) return Plan.Ready(listOf(sections))
        if (measure(sections) <= budget) return Plan.Ready(listOf(sections))
        val parts = ArrayList<List<Section>>()
        var current = ArrayList<Section>()
        for (section in sections) {
            current += section
            val tokens = measure(current)
            if (tokens <= budget) continue
            current.removeAt(current.lastIndex)
            if (current.isEmpty()) return Plan.TooLarge(section, tokens, budget)
            parts += current
            current = arrayListOf(section)
            val alone = measure(current)
            if (alone > budget) return Plan.TooLarge(section, alone, budget)
        }
        if (current.isNotEmpty()) parts += current
        return Plan.Ready(parts)
    }
}
