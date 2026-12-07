// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Only user-approved scope and field hashes are stored. Auto references are not stored in the outbox. */
internal class OrdinaryContextStore(context: Context) {
    private val app = context.applicationContext
    private val storage = AppSettings(app, "ordinary-context-v1")
    fun read(): OrdinaryContextPolicy.Grant {
        val row = storage.read()
        if (!row.has("version")) {
            check(!row.keys().hasNext())
            return OrdinaryContextPolicy.Grant()
        }
        require(row.opt("version") == 1)
        val revision = row.getString("revision")
        require(revision.isNotBlank())
        val hashes = row.getJSONObject("profileHashes")
        val profile = hashes.keys().asSequence().associateWith { hashes.getString(it) }
        require(profile.all { (key, value) -> key in OrdinaryContextPolicy.profileKeys && value.matches(Regex("[a-f0-9]{64}")) })
        val array = row.getJSONArray("topicIds")
        require(array.length() <= TopicPolicy.MAX_TOPICS)
        val ids = (0 until array.length()).map { array.getString(it) }.toSet()
        require(ids.size == array.length() && ids.all { it.isNotBlank() && it.length <= 128 })
        return OrdinaryContextPolicy.Grant(revision, profile, ids, row.opt("glasses") == true)
    }

    fun save(selectedProfile: Map<String, String>, topicIds: Set<String>, glasses: Boolean,
             expectedRevisions: Map<String, String> = emptyMap()): OrdinaryContextPolicy.Grant {
        val snapshot = AboutYouStore(app).readSnapshot()
        val current = AboutYouPolicy.shareableFields(snapshot.profile)
        require(selectedProfile.all { (key, value) ->
            current[key] == value && snapshot.revisions[key] == expectedRevisions[key]
        }) { "개인화 정보가 변경되었습니다. 다시 확인하세요" }
        val topics = TopicStore(app).read().map { it.id }.toSet()
        val grant = OrdinaryContextPolicy.grant(java.util.UUID.randomUUID().toString(), current, selectedProfile.keys,
            topics, topicIds, glasses, snapshot.revisions)
        storage.save(JSONObject().put("version", 1).put("revision", grant.revision)
            .put("profileHashes", JSONObject(grant.profileHashes)).put("topicIds", JSONArray(grant.topicIds.sorted()))
            .put("glasses", grant.glasses))
        return grant
    }

    /** Search off the UI thread and outside the relay lock. Only the bounded
     * selected sources are rechecked at subsequent transmission boundaries. */
    fun prepare(lease: OrdinaryContextPolicy.Grant, question: String, wearable: Boolean,
                repository: ConversationRepository, onMaterialized: () -> Unit = {},
                destinationAllowed: () -> Boolean): OrdinaryContextPolicy.Prepared<JSONObject>? {
        fun grantCurrent() = destinationAllowed() && read() == lease
        if (!lease.allows(wearable) || question.isBlank() || question.length > 2000 || !grantCurrent()) return null
        fun profile(): Map<String, String> {
            val snapshot = AboutYouStore(app).readSnapshot()
            return OrdinaryContextPolicy.profile(lease, AboutYouPolicy.shareableFields(snapshot.profile), snapshot.revisions)
        }
        fun linkedRecords() = TopicStore(app).read().filter { it.id in lease.topicIds }.flatMap { it.recordIds }.toSet()
        fun eligibleRecords(ids: Set<String>) = repository.referenceSnapshot().filter { it.id in ids &&
            it.endedAt != null && !it.processingPending && !it.audioPending && it.mode != ConversationMode.ENROLL }
        val fields = if (lease.profileHashes.isNotEmpty()) profile() else emptyMap()
        val linked = if (lease.topicIds.isNotEmpty()) linkedRecords() else emptySet()
        val found = if (linked.isEmpty()) MemoryReferencePolicy.Result(emptyList(), false) else {
            val now = System.currentTimeMillis()
            val records = eligibleRecords(linked)
            val result = MemoryReferenceSearch.automatic(question,
                AutomaticMemoryPolicy.Options(OrdinaryContextPolicy.DAYS, OrdinaryContextPolicy.LIMIT), now, records)
            result.copy(hits = result.hits.filter { it.score >= OrdinaryContextPolicy.MIN_SCORE })
        }
        // Scope may have changed while searching. Never widen or reuse a revoked grant.
        if (!grantCurrent()) return null
        val checkedFields = if (fields.isNotEmpty()) profile().filter { (key, value) -> fields[key] == value } else emptyMap()
        val verified = if (found.hits.isEmpty()) found else {
            if (MemoryReferenceSearch.current(found, eligibleRecords(linkedRecords()))) found
            else MemoryReferencePolicy.Result(emptyList(), false)
        }
        if (!grantCurrent() || (verified.hits.isEmpty() && checkedFields.isEmpty())) return null
        val payload = MemoryReferenceSearch.json(verified).apply {
            put("selection", "user_preapproved_scope")
            if (checkedFields.isNotEmpty()) put("userProfile", JSONObject(checkedFields)).put("profileSource", "user_entered")
        }
        // No second search: validate only these exact selected fields and source
        // versions. New records or expanded topics cannot enter this payload.
        return OrdinaryContextPolicy.Prepared(payload, onMaterialized = onMaterialized) {
            grantCurrent() &&
                (checkedFields.isEmpty() || profile().let { now -> checkedFields.all { (key, value) -> now[key] == value } }) &&
                (verified.hits.isEmpty() || MemoryReferenceSearch.current(verified, eligibleRecords(linkedRecords()))) &&
                grantCurrent()
        }
    }
}
