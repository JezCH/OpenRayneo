// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypted authoritative phone records; every available voice is retained while capture is enabled. */
internal class ConversationRepository(context: Context) {
    companion object {
        private var processRepository: ConversationRepository? = null
        // AtomicFile is not a lock. Keep one authoritative metadata snapshot
        // and monitor even when the old Service is finishing asynchronously.
        @Synchronized fun shared(context: Context): ConversationRepository =
            processRepository ?: ConversationRepository(context.applicationContext).also { processRepository = it }
    }
    private val folder = File(context.filesDir, "conversations").apply { mkdirs() }
    private val alias = "openrayneo.conversations"
    // A11: each file is settled on its own, so one damaged file cannot keep the service from starting.
    private val loaded = ConversationArchive(folder, ::read).load(::readPeople) { ConversationRecord.parse(it) }
    // A11 for the Agent outbox: same folder, same key, opened once per process.
    private val outboxArchive = RelayOutboxArchive(folder, ::read)
    private var outboxLoad: RelayOutboxArchive.Loaded? = null
    /** Files set aside or awaiting a retry; the phone shows this instead of failing to open records. */
    val recovery = loaded.recovery
    @Volatile var people = loaded.people ?: emptyList()
        private set
    @Volatile var records: List<ConversationRecord> = loaded.records.sortedByDescending { it.createdAt }
        private set

    private var sequence = (records.map { it.changeSequence } + people.map { it.changeSequence }).maxOrNull() ?: 0L
    // The speech of each record as it was stored, so a commit reads the record once instead of
    // writing its thousands of utterances out again to learn whether any of them moved.
    private val storedSpeech = StoredSpeech()
    init {
        // Older encrypted records keep their IDs/audio references and join the first full sync.
        people.filter { it.changeSequence == 0L }.forEach { savePerson(it) }
        records.filter { it.changeSequence == 0L }.forEach { save(it) }
    }
    @Synchronized fun savePerson(person: VoicePerson) {
        val old = people.firstOrNull { it.id == person.id }
        var nextSequence = sequence
        val updated = person.copy(revision = (old?.revision ?: 0) + 1, changeSequence = ++nextSequence)
        val nextPeople = people.filter { it.id != person.id }.map { if (person.self && it.self) it.copy(self = false,
            revision = it.revision + 1, changeSequence = ++nextSequence) else it } + updated
        write("people", JSONObject().put("people", JSONArray(nextPeople.map { it.json() })).toString())
        // Failed encryption or storage must not publish an uncommitted identity.
        sequence = nextSequence
        people = nextPeople
    }
    @Synchronized fun removeVoice(personId: String) { people.firstOrNull { it.id == personId }?.let { savePerson(it.copy(samples = emptyList())) } }
    @Synchronized fun ensureSelf(): VoicePerson = people.firstOrNull { it.self && it.mergedInto == null } ?: VoicePerson(name = "나", self = true).let {
        savePerson(it); people.first { person -> person.id == it.id }
    }
    @Synchronized fun rememberUnnamed(samples: List<FloatArray>): VoicePerson {
        val person = VoicePerson(name = "이름 없는 인물 ${people.count { it.unnamed } + 1}", samples = samples.takeLast(10), unnamed = true)
        savePerson(person)
        return people.first { it.id == person.id }
    }
    @Synchronized fun bindSpeakerVoice(record: ConversationRecord, label: String, person: VoicePerson, rememberVoice: Boolean): VoicePerson {
        val target = people.firstOrNull { it.id == person.id } ?: person
        val samples = record.speakerSamples[label].orEmpty()
        val source = people.firstOrNull { it.id == record.speakerPeople[label] }
        savePerson(if (rememberVoice) target.copy(samples = (target.samples + samples).takeLast(20), unnamed = false) else target)
        // This source ID was captured before the explicit binding replaces the record map.
        // Keep historical IDs and samples; only retire the anonymous identity reference.
        if (rememberVoice && samples.isNotEmpty() && source != null && source.id != target.id &&
            source.unnamed && !source.self && source.mergedInto == null) {
            savePerson(source.copy(mergedInto = target.id))
        }
        return people.first { it.id == target.id }
    }
    /**
     * Commits the speech of [record] as it now stands, keeping the results written from that speech
     * as the archive holds them ([RecordCommit.keepingStoredResults]).
     *
     * A record is stored as one value and is committed from more than one place: the capture commits
     * its speech as sentences arrive, while a running summary writes its summary, its memories and
     * how far it has covered from its own thread. The copy the capture holds was taken before those
     * parts landed, so storing it whole would put the older summary back.
     */
    @Synchronized fun saveSpeech(record: ConversationRecord): ConversationRecord {
        val stored = records.firstOrNull { it.id == record.id }
        return save(if (stored == null) record else RecordCommit.keepingStoredResults(stored, record))
    }
    /**
     * Stores a change to the record as the archive holds it now, under the lock that stores it.
     *
     * Reading a record and then storing the copy is only sound while one thread does both. A summary
     * part is written from a record read a minute earlier while the capture keeps adding speech to
     * that same record, so [change] is given the current record and returns what to store, or null
     * when the change no longer applies. Nothing the caller did not name is taken from its copy.
     */
    @Synchronized fun commit(recordId: String, change: (ConversationRecord) -> ConversationRecord?): ConversationRecord? {
        val current = records.firstOrNull { it.id == recordId } ?: return null
        return change(current)?.let { save(it) }
    }
    /** The commit's meaning is settled by [RecordCommit]; this only stores it and settles other records. */
    @Synchronized fun save(record: ConversationRecord): ConversationRecord = saveWithCorrection(record, null)

    private fun saveWithCorrection(record: ConversationRecord, correctedMemoryId: String?): ConversationRecord {
        require(record.mode != ConversationMode.ENROLL)
        val old = records.firstOrNull { it.id == record.id }
        val plan = RecordCommit.plan(old, record, sequence + 1, old?.let(storedSpeech::of), correctedMemoryId)
        val saved = plan.saved
        // The plan built the stored value while it read the speech, so the record is written once.
        write("session-" + saved.id, plan.stored)
        storedSpeech.remember(saved, plan.speech)
        sequence = saved.changeSequence
        records = (records.filter { it.id != saved.id } + saved).sortedByDescending { it.createdAt }
        if (plan.changedDays.isNotEmpty()) records.filter { row -> row.id != saved.id && row.summaries.any { it.kind == "day_end" && it.day in plan.changedDays && !it.stale } }.forEach { row ->
            save(row.copy(summaries = row.summaries.map { if (it.kind == "day_end" && it.day in plan.changedDays) it.copy(stale = true) else it }))
        }
        return saved
    }
    @Synchronized fun correctSpeaker(recordId: String, segmentIds: Set<String>, personId: String?) {
        val old = records.first { it.id == recordId }
        val person = people.firstOrNull { it.id == personId }
        val changed = old.segments.map { if (it.id in segmentIds) it.copy(personId = person?.id,
            stable = true, mixed = false, matchScore = null, candidates = emptyList(), matchReason = "手动标注", identityBasis = "manual", revision = it.revision + 1) else it }
        save(old.copy(segments = changed, summaryStale = true, summaries = old.summaries.map { it.copy(stale = true) }))
        // Day summaries may include multiple source records.
        records.filter { row -> row.id != recordId && row.summaries.any { recordId in it.recordIds } }.forEach { row ->
            save(row.copy(summaryStale = true, summaries = row.summaries.map { if (recordId in it.recordIds) it.copy(stale = true) else it }))
        }
    }
    @Synchronized fun correctMemory(recordId: String, sourceRevision: Int, previous: AttributedMemory,
                                    subject: String, text: String) {
        require(subject.isNotBlank() && text.isNotBlank()) { "기억의 귀속과 내용을 입력하세요." }
        val old = records.firstOrNull { it.id == recordId } ?: error("원본 기록이 없습니다.")
        check(old.revision == sourceRevision && old.memories.singleOrNull { it.id == previous.id } == previous) {
            "원본 또는 기억이 변경되었습니다. 다시 열어 확인하세요."
        }
        saveWithCorrection(old.copy(memories = old.memories.map { if (it.id == previous.id) it.copy(subjectId = null, subject = subject, text = text,
            updatedAt = System.currentTimeMillis(), userCorrectionRevision = old.revision) else it }, summaryStale = true), previous.id)
    }
    @Synchronized fun noteMarker(recordId: String, markerId: String, text: String) {
        val old = records.firstOrNull { it.id == recordId } ?: return
        val markers = MarkerNote.apply(old.nativeMarkers, markerId, text) ?: return
        save(old.copy(nativeMarkers = markers, summaryStale = true, summaries = old.summaries.map { it.copy(stale = true) }))
    }
    @Synchronized fun mergePeople(sourceIds: Set<String>, targetId: String, recordIds: Set<String>) {
        val target = people.first { it.id == targetId }
        val sources = people.filter { it.id in sourceIds && it.id != targetId }
        savePerson(target.copy(samples = (target.samples + sources.flatMap { it.samples }).takeLast(20), self = target.self || sources.any { it.self }))
        sources.forEach { savePerson(it.copy(mergedInto = targetId, self = false)) }
        records.filter { it.id in recordIds }.forEach { row ->
            correctSpeaker(row.id, row.segments.filter { it.personId in sourceIds }.map { it.id }.toSet(), targetId)
        }
    }
    /** Reserved app-owned notes cannot be forged or updated through external annotation or sync. */
    @Synchronized fun mutateFollowUps(recordId: String, expectedSourceRevision: Int?, change: (ConversationRecord) -> List<RecordDerived>) {
        val old = records.firstOrNull { it.id == recordId } ?: error("원본 기록이 없습니다")
        check(expectedSourceRevision == null || old.revision == expectedSourceRevision) { "원본 기록이 변경되었습니다. 다시 확인하세요" }
        val updated = change(old)
        require(updated.size <= FollowUpPolicy.MAX_ITEMS && updated.map { it.id }.distinct().size == updated.size &&
            updated.all { it.id.startsWith(FollowUpPolicy.PREFIX) && it.recordId == old.id && it.kind == "note" && it.agent == "local-followup" })
        val saved = old.copy(derived = old.derived.filterNot { it.id.startsWith(FollowUpPolicy.PREFIX) } +
            updated.map { it.copy(stale = it.stale || it.sourceRevision != old.revision) }, changeSequence = ++sequence)
        write("session-" + saved.id, saved.json().toString())
        records = records.map { if (it.id == saved.id) saved else it }
    }
    /** User-authored memo on a finished record; preserve the source and previous note revision. */
    @Synchronized fun saveUserMemo(recordId: String, sourceRevision: Int, previous: RecordDerived?, text: String) {
        val value = text.trim()
        require(value.length in 1..2000 && value.none { it.isISOControl() && it != '\n' && it != '\t' } &&
            value == value.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8)) { "메모는 1~2000자이며 올바른 문자여야 합니다." }
        check(commit(recordId) { current ->
            check(current.revision == sourceRevision) { "원본 기록이 변경되었습니다. 다시 확인하세요." }
            check(current.endedAt != null && !current.audioPending && !current.processingPending &&
                current.mode != ConversationMode.ENROLL) { "기록 마무리 후 메모를 저장하세요." }
            val item = if (previous == null) {
                RecordDerived(recordId = current.id, sourceRevision = current.revision, kind = "note",
                    text = value, agent = "phone-user")
            } else {
                check(previous.recordId == current.id && previous.kind == "note" && previous.agent == "phone-user" &&
                    !previous.id.startsWith(FollowUpPolicy.PREFIX) &&
                    current.derived.singleOrNull { it.id == previous.id } == previous && previous.revision < Int.MAX_VALUE) {
                    "메모가 변경되었습니다. 다시 열어 확인하세요."
                }
                previous.copy(revision = previous.revision + 1, sourceRevision = current.revision, text = value,
                    updatedAt = System.currentTimeMillis(), stale = false)
            }
            current.copy(derived = current.derived.filterNot { it.id == item.id } + item)
        } != null) { "원본 기록이 없습니다." }
    }
    @Synchronized fun applyDerived(item: RecordDerived): Boolean {
        require(!item.id.startsWith(FollowUpPolicy.PREFIX)) { "앱 후속 조치 정보는 외부에서 변경할 수 없습니다" }
        require(item.kind in setOf("analysis", "note", "tags")) { "kind 값은 다음 중 하나여야 함: analysis/note/tags" }
        val old = records.firstOrNull { it.id == item.recordId } ?: return false
        if (old.derived.any { it.id == item.id && it.revision >= item.revision }) return true
        val updated = item.copy(stale = item.stale || item.sourceRevision != old.revision)
        val saved = old.copy(derived = old.derived.filter { it.id != item.id } + updated, changeSequence = ++sequence)
        write("session-" + saved.id, saved.json().toString())
        records = records.map { if (it.id == saved.id) saved else it }
        return true
    }
    @Synchronized fun exchange(cursor: Long, limit: Int, incoming: List<RecordDerived>): JSONObject {
        val accepted = incoming.filter { applyDerived(it) }.map { it.id }
        val changes = (records.filter { it.changeSequence > cursor }.map { it.changeSequence to it.json().apply { remove("speakerSamples") } } +
            people.filter { it.changeSequence > cursor }.map { it.changeSequence to it.json().apply { remove("samples") } }).sortedBy { it.first }
        val page = changes.take(limit.coerceIn(1, 100))
        return JSONObject().put("protocolVersion", 1).put("cursor", page.lastOrNull()?.first ?: cursor).put("hasMore", page.size < changes.size)
            .put("records", JSONArray(page.filter { it.second.has("segments") }.map { it.second }))
            .put("people", JSONArray(page.filter { !it.second.has("segments") }.map { it.second }))
            .put("acceptedDerivedIds", JSONArray(accepted))
    }
    /** Append only: keep historical record identity/revision, never overwrite a destination record. */
    @Synchronized fun importPerson(person: VoicePerson): Boolean {
        require(person.id.matches(Regex("[A-Za-z0-9-]{1,80}")))
        if (people.any { it.id == person.id }) return false
        val next = person.copy(samples = emptyList(), contactUri = null,
            self = person.self && people.none { it.self }, changeSequence = sequence + 1)
        val updated = people + next
        write("people", JSONObject().put("people", JSONArray(updated.map { it.json() })).toString())
        sequence++; people = updated
        return true
    }
    @Synchronized fun importCompleted(record: ConversationRecord): Boolean {
        require(record.id.matches(Regex("[A-Za-z0-9-]{1,80}")) && record.mode != ConversationMode.ENROLL &&
            record.endedAt != null && !record.audioPending && !record.processingPending)
        if (records.any { it.id == record.id }) return false
        val saved = record.copy(changeSequence = sequence + 1, speakerSamples = emptyMap())
        write("session-" + saved.id, saved.json().toString())
        sequence++; records = (records + saved).sortedByDescending { it.createdAt }
        return true
    }
    @Synchronized fun hasRecord(id: String) = records.any { it.id == id }
    @Synchronized fun hasPerson(id: String) = people.any { it.id == id }
    @Synchronized fun referenceSnapshot(): List<ConversationRecord> = records
    @Synchronized fun query(from: Long = Long.MIN_VALUE, to: Long = Long.MAX_VALUE, id: String = "", text: String = ""): JSONArray =
        JSONArray(records.filter { row -> row.createdAt < to && (row.endedAt ?: if (row.audioPending) System.currentTimeMillis() else row.segments.maxOfOrNull { row.endTimeOf(it) } ?: row.createdAt) > from &&
            (id.isBlank() || row.id == id) && (text.isBlank() || row.title.contains(text, true) || row.segments.any { it.text.contains(text, true) } ||
            row.derived.any { it.text.contains(text, true) || it.tags.any { tag -> tag.contains(text, true) } }) }.map { it.json().apply { remove("speakerSamples") } })
    private fun readPeople(value: JSONObject): List<VoicePerson> =
        value.getJSONArray("people").let { a -> List(a.length()) { VoicePerson.parse(a.getJSONObject(it)) } }
    private fun Long?.orEmptyLong() = this ?: 0L
    /**
     * A11: the outbox file is settled on its own, so a file that no longer opens cannot keep the
     * bridge service (and every AI path behind it) from starting. Opened once per process.
     */
    @Synchronized fun openAgentOutbox(): RelayOutboxArchive.Loaded =
        outboxArchive.load { recovery.keyUnavailable }.also { outboxLoad = it }
    @Synchronized fun ownsAgentOutbox(owner: RelayOutboxArchive.Loaded): Boolean = outboxLoad === owner
    @Synchronized fun saveAgentOutbox(items: JSONArray, owner: RelayOutboxArchive.Loaded) {
        // A late callback from an earlier Service must not replace the
        // current relay's outbox or treat a skipped write as a commit.
        check(outboxLoad === owner) { "이전 AI 작업 대기열 세션이 종료되었습니다" }
        check(!owner.recovery.writeBlocked) { "읽지 못한 AI 작업 대기열은 덮어쓰지 않습니다" }
        write("agent-outbox", JSONObject().put("items", items).toString())
    }
    @Synchronized private fun read(name: String): JSONObject? {
        val file = AtomicFile(File(folder, "$name.enc"))
        if (!file.baseFile.exists() && !File(folder, "$name.enc.bak").exists()) return null
        // Look up the existing key before AtomicFile can settle a legacy backup.
        val key = existingKey() ?: throw ArchiveKeyUnavailableException()
        val bytes = file.openRead().use { it.readBytes() }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        try { cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(0, 12))) }
        catch (error: java.security.InvalidKeyException) { throw ArchiveKeyUnavailableException(error) }
        return JSONObject(String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8))
    }
    /** [json] is the whole value of the file: one record, one people list, one outbox. */
    private fun write(name: String, json: String) {
        if (recovery.keyUnavailable) throw ArchiveKeyUnavailableException()
        check(name !in recovery.unreadable) { "읽지 못한 기록의 원본 파일은 덮어쓰지 않습니다" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, keyForWrite()) }
        val bytes = cipher.iv + cipher.doFinal(json.toByteArray(Charsets.UTF_8))
        val file = AtomicFile(File(folder, "$name.enc"))
        val stream = file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) }
        catch (error: Exception) { file.failWrite(stream); throw error }
    }
    private fun existingKey(): SecretKey? = try {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val entry = store.getKey(alias, null)
        if (entry == null && !store.containsAlias(alias)) null
        else entry as? SecretKey ?: throw ArchiveKeyUnavailableException()
    } catch (error: ArchiveKeyUnavailableException) { throw error }
    catch (error: Exception) { throw ArchiveKeyUnavailableException(error) }

    private fun keyForWrite(): SecretKey {
        existingKey()?.let { return it }
        // A missing key is only an initial provisioning case when there is
        // no existing encrypted material, including interrupted writes and
        // preserved recovery copies. An inaccessible directory is not empty.
        val files = folder.listFiles() ?: throw ArchiveKeyUnavailableException()
        val protectedBytes = files.any { file ->
            if (file.name in setOf("quarantine", "outbox-quarantine"))
                file.listFiles()?.isNotEmpty() != false
            else file.name.endsWith(".enc") || file.name.endsWith(".enc.bak") || file.name.endsWith(".enc.new")
        }
        if (protectedBytes) throw ArchiveKeyUnavailableException()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
}
