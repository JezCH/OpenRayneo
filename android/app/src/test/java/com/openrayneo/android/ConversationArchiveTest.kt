// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** A11: one unreadable conversation file must not decide the fate of the whole archive. */
class ConversationArchiveTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var root: File
    private val ioFailures = mutableSetOf<String>()

    @Before fun setUp() { root = temp.newFolder("conversations") }

    @Test fun reconnectTimeEvidenceSurvivesArchiveAndCannotAuthorizeLiveSpeech() {
        val record = ConversationRecord(mode = ConversationMode.DAILY, audioAnchors = listOf(
            AudioAnchor(0L, 1000L, AudioAnchor.RECONNECT_UNVERIFIED),
            AudioAnchor(2000L, 5000L)))
        val parsed = ConversationRecord.parse(record.json())
        assertEquals(record.audioAnchors, parsed.audioAnchors)
        assertEquals(AudioAnchor.RECONNECT_UNVERIFIED, parsed.audioTimeBasis(100L, 200L))
        assertEquals(AudioAnchor.RECONNECT_UNVERIFIED, parsed.audioTimeBasis(1900L, 2100L))
        assertEquals(AudioAnchor.RECEIVED, parsed.audioTimeBasis(2000L, 2100L))
        val segment = SpeechSegment("s", 100L, 200L, "이디스", timeBasis = parsed.audioTimeBasis(100L, 200L))
        assertFalse(SpeechSegment.parse(segment.json()).liveActionEligible)
        assertTrue(segment.copy(timeBasis = AudioAnchor.RECEIVED).liveActionEligible)
        assertFalse(segment.copy(timeBasis = AudioAnchor.RECEIVED, processingMode = "backfill").liveActionEligible)
        assertEquals(AudioAnchor.RECEIVED, AudioAnchor.parse(JSONObject().put("offsetMS", 0L).put("receivedAt", 1000L)).timeBasis)
    }

    private fun archive() = ConversationArchive(root, ::read) { 1_700_000_000_000 }

    private fun read(name: String): JSONObject? {
        if (name in ioFailures) throw IOException("저장소 읽기 실패")
        val base = File(root, "$name.enc")
        return if (base.exists()) JSONObject(base.readText()) else null
    }

    private fun load() = archive().load(::people, ::record)

    private fun people(value: JSONObject): List<VoicePerson> =
        value.getJSONArray("people").let { a -> List(a.length()) { VoicePerson.parse(a.getJSONObject(it)) } }

    private fun record(value: JSONObject) = ConversationRecord.parse(value)

    private fun recordJSON(id: String, title: String = "$id 기록") = JSONObject()
        .put("id", id).put("mode", "DAILY").put("createdAt", 1_700_000_000_000L).put("title", title)
        .put("segments", JSONArray()).put("changeSequence", 0)

    private fun writeRecord(id: String, title: String = "$id 기록") {
        File(root, "session-$id.enc").writeText(recordJSON(id, title).toString())
    }

    private fun writePreviousSave(id: String, title: String) {
        File(root, "session-$id.enc.bak").writeText(recordJSON(id, title).toString())
    }

    private fun writePeople(vararg ids: String) {
        val array = JSONArray()
        ids.forEach { array.put(JSONObject().put("id", it).put("name", it).put("model", "ko").put("self", it == ids.first())) }
        File(root, "people.enc").writeText(JSONObject().put("people", array).toString())
    }

    private fun damage(name: String) = File(root, "$name.enc").writeBytes(byteArrayOf(0x13, 0x37, 0x00, 0x05))

    private fun keptAside(): List<File> = File(root, "quarantine").listFiles().orEmpty().sortedBy { it.name }

    private fun recordNames(loaded: ConversationArchive.Loaded) = loaded.records.map { it.id }.sorted()

    @Test fun oneDamagedSessionOnlyRemovesThatRecord() {
        writePeople("p1"); writeRecord("a"); writeRecord("b"); writeRecord("c")
        damage("session-b")
        val damaged = File(root, "session-b.enc").readBytes()

        val loaded = load()

        assertEquals(listOf("a", "c"), recordNames(loaded))
        assertEquals(1, loaded.recovery.quarantined.size)
        assertEquals(emptyList<String>(), loaded.recovery.recovered)
        assertEquals(emptyList<String>(), loaded.recovery.unreadable)
        assertFalse(File(root, "session-b.enc").exists())
        assertEquals(damaged.toList(), keptAside().single().readBytes().toList())
        assertEquals(listOf("p1"), loaded.people?.map { it.id })
    }

    @Test fun previousSaveComesBackBeforeTheFileIsSetAside() {
        writePeople("p1"); writeRecord("a", "새 저장"); writePreviousSave("a", "이전 저장")
        damage("session-a")

        val loaded = load()

        assertEquals(listOf("이전 저장"), loaded.records.map { it.title })
        assertEquals(listOf("session-a"), loaded.recovery.recovered)
        assertEquals(1, keptAside().size)
        assertEquals("이전 저장", JSONObject(File(root, "session-a.enc").readText()).getString("title"))
    }

    @Test fun damagedPreviousSaveLeavesBothCopiesAside() {
        writePeople("p1"); writeRecord("a"); writeRecord("b")
        File(root, "session-a.enc.bak").writeBytes(byteArrayOf(0x01, 0x02))
        damage("session-a")

        val loaded = load()

        assertEquals(listOf("b"), recordNames(loaded))
        assertEquals(emptyList<String>(), loaded.recovery.recovered)
        assertEquals(2, keptAside().size)
        assertFalse(File(root, "session-a.enc").exists())
        assertEquals(emptyList<String>(), loaded.recovery.unreadable)
    }

    @Test fun damagedPeopleKeepsEveryRecord() {
        writePeople("p1"); damage("people"); writeRecord("a"); writeRecord("b")

        val loaded = load()

        assertNull(loaded.people)
        assertEquals(listOf("a", "b"), recordNames(loaded))
        assertEquals(1, keptAside().size)
        assertEquals("people", keptAside().single().name.substringBefore(".1700000000000"))
    }

    @Test fun unreadableFileIsLeftForTheNextOpen() {
        writePeople("p1"); writeRecord("a"); writeRecord("b"); writeRecord("c")
        ioFailures += "session-b"

        val loaded = load()

        assertEquals(listOf("a", "c"), recordNames(loaded))
        assertEquals(listOf("session-b"), loaded.recovery.unreadable)
        assertEquals(emptyList<String>(), loaded.recovery.quarantined)
        assertTrue(File(root, "session-b.enc").exists())
    }

    @Test fun sameKeyFailureAcrossTheArchiveMovesNothing() {
        writePeople("p1"); damage("people")
        listOf("a", "b", "c").forEach { writeRecord(it); damage("session-$it") }

        val loaded = load()

        assertTrue(loaded.recovery.keyUnavailable)
        assertEquals(emptyList<String>(), recordNames(loaded))
        assertNull(loaded.people)
        assertEquals(emptyList<File>(), keptAside())
        listOf("people", "session-a", "session-b", "session-c").forEach { assertTrue(File(root, "$it.enc").exists()) }
    }

    @Test fun singleDamagedRecordWithoutPeopleIsStillSetAside() {
        writeRecord("a"); damage("session-a")

        val loaded = load()

        assertFalse(loaded.recovery.keyUnavailable)
        assertEquals(emptyList<String>(), recordNames(loaded))
        assertEquals(1, keptAside().size)
        assertNull(loaded.people)
    }

    @Test fun wrongShapeIsTreatedLikeUndecodableBytes() {
        writePeople("p1"); writeRecord("a")
        File(root, "session-b.enc").writeText(JSONObject().put("id", "b").put("mode", "DAILY").toString())

        val loaded = load()

        assertEquals(listOf("a"), recordNames(loaded))
        assertEquals(1, keptAside().size)
        assertFalse(File(root, "session-b.enc").exists())
    }

    @Test fun peopleWithoutTheStoredListIsSetAsideRatherThanOverwritten() {
        File(root, "people.enc").writeText(JSONObject().put("other", 1).toString())
        writeRecord("a")

        val loaded = load()

        assertNull(loaded.people)
        assertEquals(1, keptAside().size)
        assertFalse(File(root, "people.enc").exists())
    }

    @Test fun quarantineReportSurvivesTheNextOpen() {
        writePeople("p1"); writeRecord("a"); writeRecord("b")
        damage("session-b")
        val first = load()
        val second = load()

        assertEquals(1, first.recovery.quarantined.size)
        assertEquals(first.recovery.quarantined, second.recovery.quarantined)
        assertEquals(emptyList<String>(), second.recovery.recovered)
        assertEquals(emptyList<String>(), second.recovery.unreadable)
        assertEquals(1, keptAside().size)
    }

    @Test fun aRecoveredSaveIsNotBookedAgain() {
        writePeople("p1"); writeRecord("a", "새 저장"); writePreviousSave("a", "이전 저장")
        damage("session-a")
        assertEquals(listOf("session-a"), load().recovery.recovered)

        val second = load()

        assertEquals(emptyList<String>(), second.recovery.recovered)
        assertEquals(1, second.recovery.quarantined.size)
    }

    @Test fun sameTimestampDoesNotOverwriteEarlierQuarantine() {
        writePeople("p1"); writeRecord("a"); writeRecord("b")
        damage("session-b"); load()
        writeRecord("b"); damage("session-b")

        val second = load()

        assertEquals(2, keptAside().size)
        assertEquals(2, keptAside().map { it.name }.distinct().size)
        assertEquals(2, second.recovery.quarantined.size)
    }

    @Test fun unrelatedFilesAreNotRecords() {
        File(root, "agent-outbox.enc").writeText(JSONObject().put("items", JSONArray()).toString())
        File(root, "session-x.enc.new").writeText("{}")
        File(root, "notes.txt").writeText("설명")

        val loaded = load()

        assertEquals(emptyList<String>(), recordNames(loaded))
        assertFalse(loaded.recovery.needsAttention)
        assertEquals(emptyList<File>(), keptAside())
    }

    @Test fun missingFolderIsAnEmptyArchive() {
        root = File(temp.root, "없는 폴더")

        val loaded = load()

        assertEquals(emptyList<String>(), recordNames(loaded))
        assertNull(loaded.people)
        assertFalse(loaded.recovery.needsAttention)
        assertEquals("", loaded.recovery.notice())
    }

    @Test fun noticeKeepsThePromiseThatNothingWasDeleted() {
        val notice = ConversationRecovery(quarantined = listOf("session-a.1.damaged"),
            recovered = listOf("session-b"), unreadable = listOf("session-c")).notice()

        assertTrue(notice, notice.contains("복구했습니다"))
        assertTrue(notice, notice.contains("격리 폴더"))
        assertTrue(notice, notice.contains("삭제하지 않고"))
        assertTrue(notice, notice.contains("다시 시도"))
    }

    @Test fun keyFailureNoticeDoesNotClaimRecordsWereDamaged() {
        val notice = ConversationRecovery(keyUnavailable = true).notice()

        assertTrue(notice, notice.contains("암호 키"))
        assertTrue(notice, notice.contains("삭제하지 않았"))
        assertFalse(notice, notice.contains("손상"))
    }
}
