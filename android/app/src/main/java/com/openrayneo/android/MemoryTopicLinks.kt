// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** One explicit traversal of topic membership or recorded speaker attribution; no inferred facts or network. */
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
        require(anchor.topicLink == null && anchor.personLink == null && anchor.source.recordId in topic.recordIds)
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
        if (hit.personLink != null || topicId == null || link.topicId != topicId || link.anchorRecordId == hit.source.recordId) return false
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

    /** Only a recorded, stable manual/voiceprint attribution may form a person edge. */
    fun personEligible(source: MemoryReferencePolicy.Source): Boolean =
        eligible(source) && !source.personId.isNullOrBlank() && source.identityBasis in setOf("manual", "voiceprint")

    /** All-records scope is explicit; caller supplies only active, named, non-self identities. */
    fun expandPerson(anchor: MemoryReferencePolicy.Hit, query: String, now: Long,
                     sources: Sequence<MemoryReferencePolicy.Source>, people: Map<String, Int>): MemoryReferencePolicy.Result {
        require(anchor.topicLink == null && anchor.personLink == null && personEligible(anchor.source))
        val personId = checkNotNull(anchor.source.personId)
        val personRevision = checkNotNull(people[personId]) { "현재 등록된 인물 연결이 없습니다" }
        require(personRevision > 0 && query.isNotBlank() && query.length <= 160)
        val window = MemoryTimeScope.resolve(query, now)
        require(window != null || !MemoryTimeScope.hasLeadingDate(query)) { "날짜 범위를 다시 확인하세요" }
        val limit = MemoryReferencePolicy.MAX_RESULTS - 1
        val best = mutableMapOf<String, MemoryReferencePolicy.Source>()
        var anchorCurrent = false
        var more = false
        for (source in sources) {
            if (!personEligible(source) || source.personId != personId || source.end > now ||
                (window != null && !window.contains(source.start, source.end))) continue
            if (source.recordId == anchor.source.recordId) {
                if (quoteMatches(anchor, source)) anchorCurrent = true
                continue
            }
            val previous = best[source.recordId]
            if (previous != null) {
                if (order.compare(source, previous) < 0) best[source.recordId] = source
                continue
            }
            if (best.size < limit) best[source.recordId] = source
            else {
                more = true
                val worst = best.values.maxWithOrNull(order) ?: error("empty candidate set")
                if (order.compare(source, worst) < 0) {
                    best.remove(worst.recordId)
                    best[source.recordId] = source
                }
            }
        }
        check(anchorCurrent) { "기준 기록의 화자 연결이 변경되었습니다. 다시 검색하세요" }
        val link = MemoryReferencePolicy.PersonLink(personId, personRevision, anchor.source.recordId,
            anchor.source.recordRevision, anchor.source.segmentId)
        return MemoryReferencePolicy.Result(listOf(anchor) + best.values.sortedWith(order).map {
            MemoryReferencePolicy.excerpt(it, 0, 0).copy(personLink = link)
        }, more)
    }

    fun currentPerson(hit: MemoryReferencePolicy.Hit, topicId: String?,
                      sources: Sequence<MemoryReferencePolicy.Source>, people: Map<String, Int>): Boolean {
        val link = hit.personLink ?: return false
        if (topicId != null || hit.topicLink != null || link.anchorRecordId == hit.source.recordId ||
            link.personRevision <= 0 || people[link.personId] != link.personRevision) return false
        var anchorCurrent = false
        var targetCurrent = false
        for (source in sources) {
            if (!personEligible(source) || source.personId != link.personId) continue
            if (source.recordId == link.anchorRecordId && source.recordRevision == link.anchorRevision &&
                source.segmentId == link.anchorSegmentId) anchorCurrent = true
            if (quoteMatches(hit, source)) targetCurrent = true
            if (anchorCurrent && targetCurrent) return true
        }
        return false
    }

}
