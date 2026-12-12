// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** One explicit traversal of user-managed topic membership; no inferred facts or network. */
internal object MemoryTopicLinks {
    private fun eligible(source: MemoryReferencePolicy.Source) =
        source.recordId.isNotBlank() && source.segmentId.isNotBlank() && source.text.isNotBlank() &&
            source.recordRevision > 0 && source.start >= 0 && source.end > source.start &&
            source.stable && !source.mixed && !source.incomplete

    private fun quoteMatches(hit: MemoryReferencePolicy.Hit, source: MemoryReferencePolicy.Source) =
        source == hit.source && hit.excerpt.isNotBlank() && hit.excerpt.length <= MemoryReferencePolicy.MAX_TEXT &&
            source.text.contains(hit.excerpt)

    private val order = compareByDescending<MemoryReferencePolicy.Source> { it.start }
        .thenBy { it.recordId }.thenBy { it.segmentId }

    /** Anchor plus at most five other records. A shared topic is not semantic entailment. */
    fun expand(anchor: MemoryReferencePolicy.Hit, topic: TopicPolicy.Topic, query: String, now: Long,
               sources: Sequence<MemoryReferencePolicy.Source>): MemoryReferencePolicy.Result {
        require(anchor.topicLink == null && anchor.source.recordId in topic.recordIds)
        require(query.isNotBlank() && query.length <= 160)
        val window = MemoryTimeScope.resolve(query, now)
        require(window != null || !MemoryTimeScope.hasLeadingDate(query)) { "날짜 범위를 다시 확인하세요" }
        var anchorCurrent = false
        val bestByRecord = mutableMapOf<String, MemoryReferencePolicy.Source>()
        for (source in sources) {
            if (source.recordId !in topic.recordIds || !eligible(source) ||
                (window != null && !window.contains(source.start, source.end))) continue
            if (source.recordId == anchor.source.recordId) {
                if (quoteMatches(anchor, source)) anchorCurrent = true
                continue
            }
            val previous = bestByRecord[source.recordId]
            if (previous == null || order.compare(source, previous) < 0) bestByRecord[source.recordId] = source
        }
        check(anchorCurrent) { "기준 기록이 변경되었거나 연결할 수 없습니다. 다시 검색하세요" }
        val link = MemoryReferencePolicy.TopicLink(topic.id, anchor.source.recordId,
            anchor.source.recordRevision, anchor.source.segmentId)
        val limit = MemoryReferencePolicy.MAX_RESULTS - 1
        val related = bestByRecord.values.sortedWith(order).take(limit).map {
            MemoryReferencePolicy.excerpt(it, 0, 0).copy(topicLink = link)
        }
        return MemoryReferencePolicy.Result(listOf(anchor) + related, bestByRecord.size > limit)
    }

    /** Both ends must still be eligible in the *current topic-scoped* source snapshot. */
    fun current(hit: MemoryReferencePolicy.Hit, topicId: String?,
                sources: Sequence<MemoryReferencePolicy.Source>): Boolean {
        val link = hit.topicLink ?: return false
        if (topicId == null || link.topicId != topicId || link.anchorRecordId == hit.source.recordId) return false
        var anchorCurrent = false
        var targetCurrent = false
        for (source in sources) {
            if (!eligible(source)) continue
            if (source.recordId == link.anchorRecordId && source.recordRevision == link.anchorRevision &&
                source.segmentId == link.anchorSegmentId) anchorCurrent = true
            if (quoteMatches(hit, source)) targetCurrent = true
            if (anchorCurrent && targetCurrent) return true
        }
        return false
    }
}
