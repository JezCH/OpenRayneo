// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * How one record's transcript is spread over the requests a free model will actually accept.
 *
 * A free provider publishes a per-minute token ceiling for the whole request (answer included), so
 * one request carries about 5,952 input tokens on Groq's 8,000. A recording longer than that used
 * to be refused outright and stayed `summaryStale` for ever. The transcript is therefore cut into
 * consecutive parts, each of which the same admission will accept, and every utterance belongs to
 * exactly one part — nothing is dropped to make it fit.
 *
 * The cut is made against the exact body the send will charge ([measure]), not against an estimate
 * of the text, so a part cannot be refused on size for a few wrapper tokens the cut did not see.
 * One utterance is indivisible: a single sentence that alone exceeds the ceiling is reported as
 * [Plan.TooLarge] and no request is sent, because a transcript cut inside a sentence would lose the
 * sentence's meaning and pretending it summarizes the whole record would be false.
 */
internal object SummaryPacking {
    sealed class Plan {
        /** Consecutive parts in transcript order; their concatenation is exactly the transcript. */
        data class Ready(val chunks: List<List<SpeechSegment>>) : Plan()

        /** One utterance alone is larger than this model accepts in a single request. */
        data class TooLarge(val segment: SpeechSegment, val tokens: Int, val budget: Int) : Plan()
    }

    /**
     * [budget] is the largest input one request may carry, or null for an endpoint the free policy
     * does not manage (a subscription connection keeps its single request, as before).
     */
    fun plan(segments: List<SpeechSegment>, budget: Int?, measure: (List<SpeechSegment>) -> Int): Plan {
        if (segments.isEmpty()) return Plan.Ready(listOf(segments))
        if (budget == null || budget <= 0) return Plan.Ready(listOf(segments))
        if (measure(segments) <= budget) return Plan.Ready(listOf(segments))
        val chunks = ArrayList<List<SpeechSegment>>()
        var current = ArrayList<SpeechSegment>()
        for (segment in segments) {
            current += segment
            val tokens = measure(current)
            if (tokens <= budget) continue
            current.removeAt(current.lastIndex)
            if (current.isEmpty()) return Plan.TooLarge(segment, tokens, budget)
            chunks += current
            current = arrayListOf(segment)
            val alone = measure(current)
            if (alone > budget) return Plan.TooLarge(segment, alone, budget)
        }
        if (current.isNotEmpty()) chunks += current
        return Plan.Ready(chunks)
    }
}
