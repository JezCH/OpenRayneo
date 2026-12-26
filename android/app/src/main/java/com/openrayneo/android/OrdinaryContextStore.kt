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
        val ruleRevisions = if (!row.has("ruleRevisions")) emptyMap() else {
            val rules = row.getJSONObject("ruleRevisions")
            rules.keys().asSequence().associateWith { rules.getString(it) }.also { values ->
                require(values.size <= ScopedRulePolicy.MAX_RULES &&
                    values.all { (id, rev) -> ScopedRulePolicy.validId(id) && ScopedRulePolicy.validId(rev) })
            }
        }
        return OrdinaryContextPolicy.Grant(revision, profile, ids, row.opt("glasses") == true, ruleRevisions)
    }

    fun save(selectedProfile: Map<String, String>, topicIds: Set<String>, glasses: Boolean,
             expectedRevisions: Map<String, String> = emptyMap(),
             selectedRules: Map<String, String> = emptyMap()): OrdinaryContextPolicy.Grant {
        val snapshot = AboutYouStore(app).readSnapshot()
        val current = AboutYouPolicy.shareableFields(snapshot.profile)
        require(selectedProfile.all { (key, value) ->
            current[key] == value && snapshot.revisions[key] == expectedRevisions[key]
        }) { "개인화 정보가 변경되었습니다. 다시 확인하세요" }
        val ruleVersions = AboutYouStore(app).readRules().associate { it.id to it.revision }
        require(selectedRules.all { (id, revision) -> ruleVersions[id] == revision }) { "업무 기준이 변경되었습니다. 다시 확인하세요" }
        val topics = TopicStore(app).read().map { it.id }.toSet()
        val grant = OrdinaryContextPolicy.grant(java.util.UUID.randomUUID().toString(), current, selectedProfile.keys,
            topics, topicIds, glasses, snapshot.revisions, selectedRules)
        storage.save(JSONObject().put("version", 1).put("revision", grant.revision)
            .put("profileHashes", JSONObject(grant.profileHashes)).put("topicIds", JSONArray(grant.topicIds.sorted()))
            .put("glasses", grant.glasses).put("ruleRevisions", JSONObject(grant.ruleRevisions)))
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
        val topicStore = TopicStore(app)
        val initialTopics = if (lease.topicIds.isNotEmpty()) topicStore.readSnapshot() else null
        fun linkedRecords() = topicStore.readSnapshot().linkedRecords(lease.topicIds)
        fun eligibleRecords(ids: Set<String>) = repository.referenceSnapshot().filter { it.id in ids &&
            it.endedAt != null && !it.processingPending && !it.audioPending && it.mode != ConversationMode.ENROLL }
        val ruleStore = AboutYouStore(app)
        val selected = if (lease.ruleRevisions.isEmpty()) ScopedRulePolicy.Selection(emptyList(), false)
            else ScopedRulePolicy.select(ruleStore.readRules(), lease.ruleRevisions, question)
        fun rulesCurrent() = selected.rules.isEmpty() ||
            ScopedRulePolicy.approved(ruleStore.readRules(), lease.ruleRevisions).containsAll(selected.rules)
        val fields = if (lease.profileHashes.isNotEmpty()) profile() else emptyMap()
        val linked = initialTopics?.linkedRecords(lease.topicIds).orEmpty()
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
        if (!grantCurrent() || !rulesCurrent() ||
            (verified.hits.isEmpty() && checkedFields.isEmpty() && selected.rules.isEmpty())) return null
        val payload = MemoryReferenceSearch.json(verified).apply {
            put("selection", "user_preapproved_scope")
            if (checkedFields.isNotEmpty()) put("userProfile", JSONObject(checkedFields)).put("profileSource", "user_entered")
            if (selected.rules.isNotEmpty()) {
                put("userRules", JSONArray(selected.rules.map { rule -> JSONObject()
                    .put("id", rule.id).put("trigger", rule.trigger).put("instruction", rule.instruction) }))
                put("moreUserRules", selected.more)
            }
        }
        // The JSON adapter may drop hits at its byte ceiling. Track only what
        // was actually materialized, never all search candidates or source text.
        val items = payload.getJSONArray("items")
        val records = (0 until items.length()).map { index ->
            val item = items.getJSONObject(index)
            val source = verified.hits.first { hit ->
                hit.source.recordId == item.getString("recordId") &&
                    hit.source.recordRevision == item.getInt("recordRevision") &&
                    hit.source.segmentId == item.getString("segmentId")
            }.source
            OrdinaryContextPolicy.RecordVersion(source.recordId, source.recordRevision, source.segmentId,
                OrdinaryContextPolicy.hash(source.text))
        }.toSet()
        val sourceLinks = records.map { it.recordId }.distinct().associateWith { recordId ->
            checkNotNull(initialTopics).linkVersions(recordId, lease.topicIds)
        }
        if (sourceLinks.values.any { it.isEmpty() }) return null
        val profileVersions = checkedFields.keys.associateWith { lease.profileHashes.getValue(it) }
        val ruleVersions = selected.rules.associate { it.id to it.revision }
        fun ruleHash(rule: ScopedRulePolicy.Rule) =
            OrdinaryContextPolicy.hash(rule.trigger + "\u0000" + rule.instruction)
        val ruleHashes = selected.rules.associate { it.id to ruleHash(it) }
        if (records.isEmpty() && profileVersions.isEmpty() && ruleVersions.isEmpty()) return null
        val dependency = OrdinaryContextPolicy.Dependency(lease.revision, profileVersions, records, ruleVersions, lease.glasses) {
            grantCurrent() &&
                (profileVersions.isEmpty() || profile().keys.containsAll(profileVersions.keys)) &&
                (ruleVersions.isEmpty() || ScopedRulePolicy.approved(ruleStore.readRules(), ruleVersions)
                    .associate { it.id to ruleHash(it) } == ruleHashes) &&
                (records.isEmpty() || topicStore.readSnapshot().let { currentTopics ->
                    sourceLinks.all { (id, versions) -> currentTopics.retains(id, lease.topicIds, versions) } &&
                        eligibleRecords(currentTopics.linkedRecords(lease.topicIds)).let { current ->
                            records.all { version -> current.any { row ->
                                row.id == version.recordId && row.revision == version.revision &&
                                    row.segments.any { segment -> segment.id == version.segmentId &&
                                        OrdinaryContextPolicy.hash(segment.text) == version.textHash }
                            } }
                        }
                }) && grantCurrent()
        }
        return OrdinaryContextPolicy.Prepared(payload, onMaterialized = onMaterialized) {
            dependency.isCurrent(wearable)
        }.withDependency(dependency)
    }
}
