// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Separate encrypted namespace. Topic IDs, names, synonyms, record links and local favourites. */
internal class TopicStore(context: Context) {
    private val storage = AppSettings(context, "record-topics")
    fun read(): List<TopicPolicy.Topic> = readSnapshot().topics
    fun readSnapshot(): TopicPolicy.LinkSnapshot = snapshot(storage.read())

    private fun snapshot(row: JSONObject): TopicPolicy.LinkSnapshot {
        if (!row.has("version")) {
            check(!row.keys().hasNext()) { "주제 저장 형식을 읽을 수 없습니다" }
            return TopicPolicy.LinkSnapshot(emptyList())
        }
        check(row.opt("version") == 1) { "지원하지 않는 주제 저장 형식입니다" }
        val topics = row.optJSONArray("topics") ?: error("주제 목록이 없습니다")
        require(topics.length() <= TopicPolicy.MAX_TOPICS)
        val values = TopicPolicy.validate((0 until topics.length()).map { index ->
            val item = topics.getJSONObject(index)
            val ids = item.optJSONArray("recordIds") ?: error("기록 연결 목록이 없습니다")
            require(ids.length() <= TopicPolicy.MAX_RECORDS)
            val synonyms = if (item.has("synonyms")) {
                val values = item.optJSONArray("synonyms") ?: error("주제 별칭 목록이 잘못되었습니다")
                require(values.length() <= TopicPolicy.MAX_SYNONYMS)
                (0 until values.length()).map { values.opt(it) as? String ?: error("주제 별칭이 잘못되었습니다") }
            } else emptyList()
            TopicPolicy.Topic(item.opt("id") as? String ?: error("주제 ID가 없습니다"),
                item.opt("title") as? String ?: error("주제 이름이 없습니다"),
                (0 until ids.length()).map { ids.opt(it) as? String ?: error("기록 ID가 잘못되었습니다") }.toSet(),
                if (item.has("favourite")) item.opt("favourite") as? Boolean ?: error("즐겨찾기 상태가 잘못되었습니다") else false,
                synonyms)
        })
        val byId = values.associateBy { it.id }
        val revisions = if (!row.has("linkRevisions")) emptyMap() else {
            val saved = row.getJSONObject("linkRevisions")
            require(saved.length() <= TopicPolicy.MAX_TOPICS)
            saved.keys().asSequence().associateWith { topicId ->
                val topic = checkNotNull(byId[topicId])
                val links = saved.getJSONObject(topicId)
                require(links.length() <= topic.recordIds.size)
                links.keys().asSequence().associateWith { recordId ->
                    require(recordId in topic.recordIds)
                    links.getString(recordId).also { require(it.matches(Regex("[a-f0-9-]{36}"))) }
                }
            }
        }
        return TopicPolicy.LinkSnapshot(values, revisions)
    }
    // Membership and its identity are committed together under the existing
    // encrypted namespace transaction; metadata edits preserve link identity.
    fun update(change: (List<TopicPolicy.Topic>) -> List<TopicPolicy.Topic>): List<TopicPolicy.Topic> =
        snapshot(storage.editStored { row ->
            val before = snapshot(row)
            val next = before.updated(TopicPolicy.validate(change(before.topics))) { java.util.UUID.randomUUID().toString() }
            row.put("version", 1).put("topics", JSONArray(next.topics.map { topic ->
                JSONObject().put("id", topic.id).put("title", topic.title).put("recordIds", JSONArray(topic.recordIds.sorted())).put("favourite", topic.favourite).put("synonyms", JSONArray(topic.synonyms))
            }))
            row.put("linkRevisions", JSONObject(next.revisions.mapValues { JSONObject(it.value) }))
        }).topics
}
