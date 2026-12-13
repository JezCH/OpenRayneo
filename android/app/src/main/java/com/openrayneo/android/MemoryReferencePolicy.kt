// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.text.Normalizer
import java.util.Locale
import java.util.PriorityQueue

/** Local lexical reference selection; no inference, network or mutation. */
internal object MemoryReferencePolicy {
    const val MAX_RESULTS = 6
    const val MAX_TEXT = 200
    data class Scope(val query: String = "", val from: Long? = null, val to: Long? = null,
                     val recordIds: Set<String>? = null, val personId: String? = null, val limit: Int = 4,
                     val matchMode: String = "exact") {
        init {
            require(query.length <= 160 && limit in 1..MAX_RESULTS)
            require(matchMode in setOf("exact", "related") && (matchMode == "exact" || query.isNotBlank())) { "관련어 검색에는 검색어가 필요합니다" }
            require((from == null) == (to == null) && (from == null || (from >= 0 && to!! > from)))
            require(recordIds == null || (recordIds.size in 1..20 && recordIds.all { it.isNotBlank() && it.length <= 128 }))
            require(personId == null || (personId.isNotBlank() && personId.length <= 128))
            require(query.isNotBlank() || from != null || recordIds != null || personId != null) { "검색어 또는 명시적인 참조 범위가 필요합니다" }
        }
    }
    data class Source(val recordId: String, val recordRevision: Int, val segmentId: String, val start: Long,
                      val end: Long, val text: String, val personId: String?, val stable: Boolean,
                      val mixed: Boolean, val identityBasis: String, val timeBasis: String, val incomplete: Boolean)
    data class TopicLink(val topicId: String, val anchorRecordId: String, val anchorRevision: Int, val anchorSegmentId: String)
    data class PersonLink(val personId: String, val personRevision: Int, val anchorRecordId: String,
                          val anchorRevision: Int, val anchorSegmentId: String)
    data class Hit(val source: Source, val excerpt: String, val clipped: Boolean, val score: Int,
                   val topicLink: TopicLink? = null, val personLink: PersonLink? = null)
    data class Result(val hits: List<Hit>, val more: Boolean)
    private fun normalize(value: String) = Normalizer.normalize(value.trim(), Normalizer.Form.NFC).lowercase(Locale.ROOT)
    private val order = compareByDescending<Hit> { it.score }.thenByDescending { it.source.start }
        .thenBy { it.source.recordId }.thenBy { it.source.segmentId }

    /** Preserve raw text and UTF-16 boundaries for any local ranking strategy. */
    fun excerpt(source: Source, index: Int, score: Int): Hit {
        return excerptFrom(source, (index.coerceIn(0, source.text.length) - 32).coerceAtLeast(0), score)
    }

    private fun excerptFrom(source: Source, offset: Int, score: Int): Hit {
        val raw = source.text
        val start = offset.coerceIn(0, raw.length)
            .let { if (it > 0 && it < raw.length && raw[it].isLowSurrogate()) it - 1 else it }
        val end = (start.toLong() + MAX_TEXT).coerceAtMost(raw.length.toLong()).toInt()
            .let { if (it > start && raw[it - 1].isHighSurrogate()) it - 1 else it }
        return Hit(source, raw.substring(start, end), start > 0 || end < raw.length, score)
    }

    private fun matchScore(text: String, query: String, tokens: List<String>): Int = when {
        query.isEmpty() -> 0
        text.contains(query) -> 2
        tokens.size > 1 && tokens.all { text.contains(it) } -> 1
        else -> -1
    }

    /** Search raw quote windows and validate the normalized text of the quote itself.
     * A source-wide match is not evidence that all requested words occur in its returned quote. */
    private fun evidenceExcerpt(source: Source, query: String, tokens: List<String>, fullScore: Int): Hit? {
        if (query.isEmpty() || source.text.length <= MAX_TEXT) return excerpt(source, 0, fullScore)
        val raw = source.text
        var best: Hit? = null
        fun consider(start: Int): Boolean {
            val quote = excerptFrom(source, start, 0)
            val score = matchScore(normalize(quote.excerpt), query, tokens)
            if (score >= 0 && (best == null || score > best!!.score)) best = quote.copy(score = score)
            return (best?.score ?: -1) == fullScore
        }
        // A later occurrence may put all requested words together. Anchor at every literal
        // occurrence, with and without preceding context; never use normalized offsets as raw ones.
        for (term in (listOf(query) + tokens).distinct()) {
            var from = 0
            while (from < raw.length) {
                val index = raw.indexOf(term, from, ignoreCase = true)
                if (index < 0) break
                if (consider((index - 32).coerceAtLeast(0)) || consider(index)) return best
                from = index + 1
            }
        }
        // NFC composition and case folding can prevent literal raw matches. Use overlapping
        // bounded windows as a fallback, including the final full window.
        var start = 0
        val last = raw.length - MAX_TEXT
        while (start < last) {
            if (consider(start)) return best
            start = (start.toLong() + 32L).coerceAtMost(last.toLong()).toInt()
        }
        consider(last)
        return best
    }

    /** Same source boundary for exact and explicitly approved related-word searches. */
    private fun accepts(scope: Scope, source: Source): Boolean =
        source.recordId.isNotBlank() && source.segmentId.isNotBlank() && source.text.isNotBlank() &&
            (scope.recordIds == null || source.recordId in scope.recordIds) &&
            (scope.from == null || (source.start >= scope.from && source.end <= scope.to!! && source.end > source.start)) &&
            (scope.personId == null || (source.personId == scope.personId && source.stable && !source.mixed &&
                source.identityBasis !in setOf("unknown", "mixed", "channel1_default_self")))

    fun search(scope: Scope, sources: Sequence<Source>): Result {
        val eligible = sources.filter { accepts(scope, it) }
        if (scope.matchMode == "related") return AutomaticMemoryPolicy.related(scope.query, scope.limit, eligible)
        val query = normalize(scope.query)
        val tokens = query.split(Regex("\\s+")).filter { it.isNotBlank() }.distinct()
        val best = PriorityQueue<Hit>(scope.limit, order.reversed())
        var count = 0L
        var omittedEvidence = false
        for (source in eligible) {
            val score = matchScore(normalize(source.text), query, tokens)
            if (score < 0) continue
            val hit = evidenceExcerpt(source, query, tokens, score)
            if (hit == null) {
                omittedEvidence = true
                continue
            }
            if (hit.score < score) omittedEvidence = true
            count++
            if (best.size < scope.limit) best.add(hit)
            else if (order.compare(hit, best.peek()) < 0) { best.poll(); best.add(hit) }
        }
        return Result(best.toList().sortedWith(order), omittedEvidence || count > scope.limit)
    }
}
