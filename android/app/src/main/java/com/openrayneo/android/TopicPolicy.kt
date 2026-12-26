// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.text.Normalizer
import java.util.Locale

/** User-managed links to original records; no record content is copied or changed. */
internal object TopicPolicy {
    const val MAX_TOPICS = 32
    const val MAX_RECORDS = 1000
    const val MAX_TITLE = 80
    const val MAX_SYNONYMS = 16
    data class Topic(val id: String, val title: String, val recordIds: Set<String> = emptySet(), val favourite: Boolean = false,
                     val synonyms: List<String> = emptyList())

    /** Local identity of an active user-managed record link, not its text.
     * Legacy links have no revision until removed/re-added. A new link cannot
     * resurrect an old dependency, even if no guard ran during the gap. */
    data class LinkVersion(val topicId: String, val revision: String?)
    data class LinkSnapshot(val topics: List<Topic>, val revisions: Map<String, Map<String, String>> = emptyMap()) {
        fun linkedRecords(topicIds: Set<String>): Set<String> =
            topics.asSequence().filter { it.id in topicIds }.flatMap { it.recordIds.asSequence() }.toSet()
        fun linkVersions(recordId: String, topicIds: Set<String>): Set<LinkVersion> =
            topics.asSequence().filter { it.id in topicIds && recordId in it.recordIds }
                .map { LinkVersion(it.id, revisions[it.id]?.get(recordId)) }.toSet()
        fun retains(recordId: String, topicIds: Set<String>, expected: Set<LinkVersion>): Boolean =
            linkVersions(recordId, topicIds).any { it in expected }

        fun updated(next: List<Topic>, newRevision: () -> String): LinkSnapshot {
            val previous = topics.associateBy { it.id }
            val changed = next.mapNotNull { topic ->
                val before = previous[topic.id]?.recordIds.orEmpty()
                val versions = topic.recordIds.mapNotNull { id ->
                    val revision = if (id in before) revisions[topic.id]?.get(id) else newRevision()
                    revision?.let { id to it }
                }.toMap()
                if (versions.isEmpty()) null else topic.id to versions
            }.toMap()
            return LinkSnapshot(next, changed)
        }
    }
    private fun key(title: String) = Normalizer.normalize(title.trim(), Normalizer.Form.NFC).lowercase(Locale.ROOT)
    private fun validId(id: String) = id.isNotBlank() && id.length <= 128
    private fun title(value: String): String = value.trim().also { require(it.length in 1..MAX_TITLE && it.none(Char::isISOControl)) { "주제 이름을 1~80자로 입력하세요" } }
    fun validate(topics: List<Topic>): List<Topic> {
        require(topics.size <= MAX_TOPICS && topics.map { it.id }.distinct().size == topics.size)
        require(topics.map { key(it.title) }.distinct().size == topics.size) { "같은 이름의 주제가 이미 있습니다" }
        return topics.map { topic ->
            require(validId(topic.id) && topic.recordIds.size <= MAX_RECORDS && topic.recordIds.all(::validId))
            val name = title(topic.title)
            require(topic.synonyms.size <= MAX_SYNONYMS) { "별칭은 최대 16개까지 저장할 수 있습니다" }
            val synonyms = topic.synonyms.map { value ->
                value.trim().also { require(it.length in 1..MAX_TITLE && it.none(Char::isISOControl)) { "별칭을 1~80자로 입력하세요" } }
            }
            val keys = (listOf(name) + synonyms).map(::key)
            require(keys.distinct().size == keys.size) { "주제 이름과 별칭이 중복됩니다" }
            topic.copy(title = name, recordIds = topic.recordIds.toSet(), synonyms = synonyms)
        }
    }
    fun create(topics: List<Topic>, id: String, name: String, synonyms: List<String> = emptyList()): List<Topic> =
        validate(topics + Topic(id, name, synonyms = synonyms))
    fun edit(topics: List<Topic>, id: String, name: String, synonyms: List<String>): List<Topic> {
        require(topics.any { it.id == id }) { "주제가 없습니다" }
        return validate(topics.map { if (it.id == id) it.copy(title = name, synonyms = synonyms) else it })
    }
    /** Search only user-managed names/aliases; never infer or change membership. */
    fun matches(topic: Topic, query: String): Boolean {
        val term = key(query)
        return term.isEmpty() || (listOf(topic.title) + topic.synonyms).any { key(it).contains(term) }
    }
    fun rename(topics: List<Topic>, id: String, name: String): List<Topic> {
        require(topics.any { it.id == id }) { "주제가 없습니다" }
        return validate(topics.map { if (it.id == id) it.copy(title = name) else it })
    }
    fun link(topics: List<Topic>, id: String, recordId: String, linked: Boolean): List<Topic> {
        require(validId(recordId) && topics.any { it.id == id }) { "기록 또는 주제가 없습니다" }
        return validate(topics.map { if (it.id == id) it.copy(recordIds = if (linked) it.recordIds + recordId else it.recordIds - recordId) else it })
    }
    fun setFavourite(topics: List<Topic>, id: String, favourite: Boolean): List<Topic> {
        require(topics.any { it.id == id }) { "주제가 없습니다" }
        return validate(topics.map { if (it.id == id) it.copy(favourite = favourite) else it })
    }
    /** Stable partition for presentation only; original topic and record order is retained in storage. */
    fun displayOrder(topics: List<Topic>): List<Topic> = topics.sortedByDescending { it.favourite }
    fun remove(topics: List<Topic>, id: String): List<Topic> = validate(topics.filterNot { it.id == id })
}
