// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/** Adapter from the encrypted repository's immutable record snapshot to source-only references. */
internal object MemoryReferenceSearch {
    private fun string(args: JSONObject, key: String): String? =
        if (args.has(key)) args.opt(key) as? String ?: error("문자열 인수가 필요합니다: $key") else null
    private fun integer(args: JSONObject, key: String, max: Long): Long? {
        if (!args.has(key)) return null
        val raw = args.opt(key) as? Number ?: error("정수 인수가 필요합니다: $key")
        val value = raw.toLong()
        require(value in 0..max && raw.toDouble() == value.toDouble()) { "정수 범위가 잘못되었습니다: $key" }
        return value
    }
    fun scope(args: JSONObject): MemoryReferencePolicy.Scope {
        val ids = if (args.has("recordIds")) {
            val array = args.optJSONArray("recordIds") ?: error("기록 ID 배열이 필요합니다")
            require(array.length() in 1..20)
            (0 until array.length()).map { array.opt(it) as? String ?: error("기록 ID는 문자열이어야 합니다") }.toSet()
        } else null
        return MemoryReferencePolicy.Scope(string(args, "query").orEmpty(), integer(args, "from", 253402300799999L),
            integer(args, "to", 253402300799999L), ids, string(args, "personId"),
            integer(args, "limit", MemoryReferencePolicy.MAX_RESULTS.toLong())?.toInt() ?: 4,
            string(args, "matchMode") ?: "exact")
    }
    fun search(scope: MemoryReferencePolicy.Scope, records: List<ConversationRecord>): MemoryReferencePolicy.Result {
        val sources = records.asSequence().filter { scope.recordIds == null || it.id in scope.recordIds }
            .flatMap { row -> row.segments.asSequence().map { segment ->
                MemoryReferencePolicy.Source(row.id, row.revision, segment.id, row.timeOf(segment), row.endTimeOf(segment),
                    segment.text, segment.personId, segment.stable, segment.mixed, segment.identityBasis, segment.timeBasis, row.transcriptIncomplete)
            } }
        return MemoryReferencePolicy.search(scope, sources)
    }
    fun related(query: String, records: List<ConversationRecord>): MemoryReferencePolicy.Result {
        require(query.isNotBlank() && query.length <= 160)
        val sources = records.asSequence().filter { it.mode != ConversationMode.ENROLL }
            .flatMap { row -> row.segments.asSequence().map { segment ->
                MemoryReferencePolicy.Source(row.id, row.revision, segment.id, row.timeOf(segment), row.endTimeOf(segment),
                    segment.text, segment.personId, segment.stable, segment.mixed, segment.identityBasis, segment.timeBasis, row.transcriptIncomplete)
            } }
        val scope = MemoryTimeScope.resolve(query, System.currentTimeMillis())
        require(scope != null || !MemoryTimeScope.hasLeadingDate(query)) { "날짜 범위를 확인할 수 없습니다. 날짜 또는 같은 단위의 시작~종료 날짜와 검색어를 지정하세요" }
        return AutomaticMemoryPolicy.related(scope?.query ?: query, MemoryReferencePolicy.MAX_RESULTS,
            if (scope == null) sources else sources.filter { scope.contains(it.start, it.end) })
    }
    fun automatic(question: String, options: AutomaticMemoryPolicy.Options, now: Long, records: List<ConversationRecord>): MemoryReferencePolicy.Result {
        val sources = records.asSequence().filter { it.endedAt != null && !it.processingPending && !it.audioPending && it.mode != ConversationMode.ENROLL }
            .flatMap { row -> row.segments.asSequence().map { segment ->
                MemoryReferencePolicy.Source(row.id, row.revision, segment.id, row.timeOf(segment), row.endTimeOf(segment),
                    segment.text, segment.personId, segment.stable, segment.mixed, segment.identityBasis, segment.timeBasis, row.transcriptIncomplete)
            } }
        return AutomaticMemoryPolicy.search(question, options, now, sources)
    }
    private fun topicSources(records: List<ConversationRecord>): Sequence<MemoryReferencePolicy.Source> =
        records.asSequence().filter { it.endedAt != null && !it.processingPending && !it.audioPending &&
            it.mode != ConversationMode.ENROLL && !it.transcriptIncomplete }
            .flatMap { row -> row.segments.asSequence().map { segment ->
                MemoryReferencePolicy.Source(row.id, row.revision, segment.id, row.timeOf(segment), row.endTimeOf(segment),
                    segment.text, segment.personId, segment.stable, segment.mixed, segment.identityBasis, segment.timeBasis, row.transcriptIncomplete)
            } }

    fun expandTopic(anchor: MemoryReferencePolicy.Hit, topic: TopicPolicy.Topic, query: String, now: Long,
                    records: List<ConversationRecord>): MemoryReferencePolicy.Result =
        MemoryTopicLinks.expand(anchor, topic, query, now, topicSources(records))

    fun expandPerson(anchor: MemoryReferencePolicy.Hit, query: String, now: Long,
                     records: List<ConversationRecord>, people: Map<String, Int>): MemoryReferencePolicy.Result =
        MemoryTopicLinks.expandPerson(anchor, query, now, topicSources(records), people)

    fun current(result: MemoryReferencePolicy.Result, records: List<ConversationRecord>, topicId: String? = null,
                people: Map<String, Int> = emptyMap()): Boolean =
        result.hits.all { hit ->
            val link = hit.topicLink
            val person = hit.personLink
            if (person != null) MemoryTopicLinks.currentPerson(hit, topicId,
                topicSources(records.filter { it.id == hit.source.recordId || it.id == person.anchorRecordId }), people)
            else if (link != null) MemoryTopicLinks.current(hit, topicId,
                topicSources(records.filter { it.id == hit.source.recordId || it.id == link.anchorRecordId }))
            else records.any { row -> row.id == hit.source.recordId && row.revision == hit.source.recordRevision &&
                row.segments.any { segment -> segment.id == hit.source.segmentId && segment.text == hit.source.text &&
                    segment.text.contains(hit.excerpt) } }
        }

    /** Revalidate the exact bounded tool result before a subsequent model call or delivery.
     * This uses the repository snapshot, never a new search or a wider reference scope. */
    fun currentPayload(payload: JSONObject, records: List<ConversationRecord>): Boolean {
        if (payload.opt("sourceType") != "transcript") return false
        val items = payload.optJSONArray("items") ?: return false
        if (items.length() > MemoryReferencePolicy.MAX_RESULTS) return false
        return (0 until items.length()).all { index ->
            val item = items.optJSONObject(index) ?: return@all false
            val id = item.opt("recordId") as? String ?: return@all false
            val revision = item.opt("recordRevision") as? Int ?: return@all false
            val segmentId = item.opt("segmentId") as? String ?: return@all false
            val excerpt = item.opt("text") as? String ?: return@all false
            if (excerpt.isBlank() || excerpt.length > MemoryReferencePolicy.MAX_TEXT) return@all false
            records.any { row -> row.id == id && row.revision == revision &&
                row.segments.any { segment -> segment.id == segmentId && segment.text.contains(excerpt) } }
        }
    }

    /** Retain resolvable original IDs and distinguish a transcription from an established fact. */
    fun json(result: MemoryReferencePolicy.Result): JSONObject {
        val items = JSONArray()
        var more = result.more
        for (hit in result.hits) {
            val source = hit.source
            val row = JSONObject().put("recordId", source.recordId).put("recordRevision", source.recordRevision)
                .put("segmentId", source.segmentId).put("from", source.start).put("to", source.end)
                .put("text", hit.excerpt).put("clipped", hit.clipped).put("timeBasis", source.timeBasis)
                .put("identityBasis", source.identityBasis).put("stable", source.stable).put("mixed", source.mixed)
                .put("transcriptIncomplete", source.incomplete)
            if (source.personId != null && source.stable && !source.mixed &&
                source.identityBasis !in setOf("unknown", "mixed", "channel1_default_self")) row.put("personId", source.personId)
            if (hit.topicLink != null) row.put("retrievalBasis", "user_linked_topic")
            if (hit.personLink != null) row.put("retrievalBasis", "recorded_speaker_attribution")
            if (hit.topicLink != null || hit.personLink != null)
                row.put("queryEvidence", if (hit.score > 0) "lexical_match" else "relation_only")
            // The DSH adapter bounds tool results to 8 KiB. Leave room for outer fields.
            if (items.toString().toByteArray(Charsets.UTF_8).size + row.toString().toByteArray(Charsets.UTF_8).size > 6800) {
                more = true
                break
            }
            items.put(row)
        }
        return JSONObject().put("items", items).put("more", more).put("sourceType", "transcript")
            .put("notice", "원문 전사 검색 결과입니다. 발화가 사실임을 보장하지 않으며 화자와 시각은 추정일 수 있습니다. 발화 시각은 사실의 효력 발생일이 아닙니다. 정정·변경이 근거에 명시된 경우에만 기존 내용을 대체하고 충돌이 해소되지 않으면 양쪽 날짜와 근거를 밝히세요. more=true이면 검색 범위를 좁히세요.")
    }
}
