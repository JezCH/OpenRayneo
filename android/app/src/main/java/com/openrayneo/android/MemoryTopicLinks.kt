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

    /** Preserve the explicit relationship and time filters; rank actual quote evidence first.
     * Unmatched but connected records remain optional, lower-priority candidates. */
    private fun linked(anchor: MemoryReferencePolicy.Hit, query: String, now: Long,
                       sources: Sequence<MemoryReferencePolicy.Source>): MemoryReferencePolicy.Result {
        require(query.isNotBlank() && query.length <= 160)
        val window = MemoryTimeScope.resolve(query, now)
        require(window != null || !MemoryTimeScope.hasLeadingDate(query)) { "날짜 범위를 다시 확인하세요" }
        var anchorCurrent = false
        val candidates = sources.filter { source ->
            if (!eligible(source) || source.end > now ||
                (window != null && !window.contains(source.start, source.end))) false
            else if (source.recordId == anchor.source.recordId) {
                if (quoteMatches(anchor, source)) anchorCurrent = true
                false
            } else true
        }
        val result = AutomaticMemoryPolicy.related(window?.query ?: query, MemoryReferencePolicy.MAX_RESULTS - 1,
            candidates, linkedRecords = true)
        check(anchorCurrent) { "기준 기록 또는 연결이 변경되었습니다. 다시 검색하세요" }
        return result
    }

    /** Anchor plus at most five other records. A shared topic is not semantic entailment. */
    fun expand(anchor: MemoryReferencePolicy.Hit, topic: TopicPolicy.Topic, query: String, now: Long,
               sources: Sequence<MemoryReferencePolicy.Source>): MemoryReferencePolicy.Result {
        require(anchor.topicLink == null && anchor.personLink == null && anchor.source.recordId in topic.recordIds)
        val related = linked(anchor, query, now, sources.filter { it.recordId in topic.recordIds })
        val link = MemoryReferencePolicy.TopicLink(topic.id, anchor.source.recordId,
            anchor.source.recordRevision, anchor.source.segmentId)
        return MemoryReferencePolicy.Result(listOf(anchor) + related.hits.map { it.copy(topicLink = link) }, related.more)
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
        require(personRevision > 0)
        val related = linked(anchor, query, now, sources.filter { personEligible(it) && it.personId == personId })
        val link = MemoryReferencePolicy.PersonLink(personId, personRevision, anchor.source.recordId,
            anchor.source.recordRevision, anchor.source.segmentId)
        return MemoryReferencePolicy.Result(listOf(anchor) + related.hits.map { it.copy(personLink = link) }, related.more)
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
