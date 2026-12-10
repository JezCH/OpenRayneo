// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * A11 on the queue side: one damaged `agent-outbox.enc` must not decide whether the bridge service
 * starts, and no row may be dropped because the file around it could not be read.
 */
class RelayOutboxArchiveTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var root: File
    private var ioFailure = false
    private var keyFitsNothing = false

    @Before fun setUp() { root = temp.newFolder("conversations") }

    private fun archive() = RelayOutboxArchive(root, ::read) { 1_700_000_000_000 }

    private fun read(name: String): JSONObject? {
        if (ioFailure) throw IOException("저장소 읽기 실패")
        val base = File(root, "$name.enc")
        return if (base.exists()) JSONObject(base.readText()) else null
    }

    private fun load() = archive().load { keyFitsNothing }

    private fun row(id: String, text: String = "$id 작업") = JSONObject()
        .put("id", id).put("text", text).put("context", "지시").put("kind", "task")
        .put("state", "queued").put("createdAt", 1_700_000_000_000L)

    private fun writeOutbox(vararg rows: JSONObject) {
        File(root, "agent-outbox.enc").writeText(JSONObject().put("items", JSONArray(rows.toList())).toString())
    }

    private fun writePreviousSave(vararg rows: JSONObject) {
        File(root, "agent-outbox.enc.bak").writeText(JSONObject().put("items", JSONArray(rows.toList())).toString())
    }

    private fun damage() {
        File(root, "agent-outbox.enc").writeBytes(byteArrayOf(0x13, 0x37, 0x00, 0x05))
    }

    private fun keptAside(): List<File> = File(root, "outbox-quarantine").listFiles().orEmpty().sortedBy { it.name }

    private fun ids(loaded: RelayOutboxArchive.Loaded) =
        (0 until loaded.items.length()).map { loaded.items.getJSONObject(it).getString("id") }

    @Test fun aDamagedOutboxIsSetAsideAndTheServiceStillStarts() {
        writeOutbox(row("a")); damage()
        val damagedBytes = File(root, "agent-outbox.enc").readBytes()

        val loaded = load()

        assertEquals(0, loaded.items.length())
        assertEquals(1, loaded.recovery.quarantined.size)
        assertFalse(loaded.recovery.recovered)
        assertFalse(loaded.recovery.unreadable)
        assertFalse(File(root, "agent-outbox.enc").exists())
        assertEquals(damagedBytes.toList(), keptAside().single().readBytes().toList())
        assertTrue(loaded.recovery.notice(), loaded.recovery.notice().contains("격리 폴더"))
    }

    @Test fun previousSaveComesBackBeforeTheFileIsSetAside() {
        writeOutbox(row("fresh")); writePreviousSave(row("older"))
        damage()

        val loaded = load()

        assertEquals(listOf("older"), ids(loaded))
        assertTrue(loaded.recovery.recovered)
        assertEquals(1, loaded.recovery.quarantined.size)
        assertTrue(File(root, "agent-outbox.enc").exists())
        assertEquals("older", JSONObject(File(root, "agent-outbox.enc").readText())
            .getJSONArray("items").getJSONObject(0).getString("id"))
    }

    @Test fun aDamagedPreviousSaveLeavesBothCopiesAside() {
        writeOutbox(row("a")); File(root, "agent-outbox.enc.bak").writeBytes(byteArrayOf(0x01, 0x02))
        damage()

        val loaded = load()

        assertEquals(0, loaded.items.length())
        assertFalse(loaded.recovery.recovered)
        assertEquals(2, keptAside().size)
        assertFalse(File(root, "agent-outbox.enc").exists())
        assertEquals(0, keptAside().count { it.length() == 0L })
    }

    @Test fun anUnreadableFileIsLeftForTheNextStartAndIsNotReplaced() {
        writeOutbox(row("a")); ioFailure = true

        val loaded = load()

        assertEquals(0, loaded.items.length())
        assertTrue(loaded.recovery.unreadable)
        assertEquals(emptyList<File>(), keptAside())
        assertTrue("읽지 못한 파일은 제자리에 남는다", File(root, "agent-outbox.enc").exists())
        assertTrue("읽지 못한 파일을 새 대기열로 덮어쓰지 않는다", loaded.recovery.writeBlocked)
    }

    @Test fun aKeyThatFitsNothingMovesNoFile() {
        writeOutbox(row("a")); damage(); keyFitsNothing = true

        val loaded = load()

        assertTrue(loaded.recovery.keyUnavailable)
        assertEquals(emptyList<File>(), keptAside())
        assertTrue(File(root, "agent-outbox.enc").exists())
        assertTrue(loaded.recovery.writeBlocked)
        val notice = loaded.recovery.notice()
        assertTrue(notice, notice.contains("암호 키"))
        assertFalse("키 문제를 파일 손상이라고 말하지 않는다", notice.contains("손상"))
    }

    @Test fun aFileThatOpensButHasNoTaskListIsDamage() {
        File(root, "agent-outbox.enc").writeText(JSONObject().put("other", 1).toString())

        val loaded = load()

        assertEquals(0, loaded.items.length())
        assertEquals(1, loaded.recovery.quarantined.size)
        assertFalse(File(root, "agent-outbox.enc").exists())
    }

    @Test fun quarantineReportSurvivesTheNextStart() {
        writeOutbox(row("a")); damage()
        val first = load()
        val second = load()

        assertEquals(1, first.recovery.quarantined.size)
        assertEquals(first.recovery.quarantined, second.recovery.quarantined)
        assertFalse(second.recovery.recovered)
        assertFalse(second.recovery.unreadable)
        assertEquals(1, keptAside().size)
    }

    @Test fun aRecoveredSaveIsNotBookedAgain() {
        writeOutbox(row("fresh")); writePreviousSave(row("older"))
        damage()
        assertTrue(load().recovery.recovered)

        val second = load()

        assertFalse(second.recovery.recovered)
        assertEquals(1, second.recovery.quarantined.size)
    }

    @Test fun sameTimestampDoesNotOverwriteEarlierQuarantine() {
        writeOutbox(row("a")); damage(); load()
        writeOutbox(row("a")); damage()

        val second = load()

        assertEquals(2, keptAside().size)
        assertEquals(2, keptAside().map { it.name }.distinct().size)
        assertEquals(2, second.recovery.quarantined.size)
    }

    @Test fun aMissingFileIsAnEmptyOutbox() {
        val loaded = load()

        assertEquals(0, loaded.items.length())
        assertFalse(loaded.recovery.needsAttention)
        assertEquals("", loaded.recovery.notice())
        assertFalse(loaded.recovery.writeBlocked)
    }

    @Test fun noticeDoesNotPromiseThatTheWorkWillRunAgain() {
        val notice = RelayOutboxRecovery(quarantined = listOf("agent-outbox.1.damaged"), skippedRows = 2).notice()

        assertTrue(notice, notice.contains("삭제하지 않고"))
        assertTrue(notice, notice.contains("다시 실행하지 않습니다"))
        assertTrue(notice, notice.contains("그대로 보관"))
    }

    @Test fun restoreUsesOnlyRowsThatCarryATask() {
        val items = JSONArray()
            .put(row("good"))
            .put(JSONObject().put("id", "no-text").put("context", "지시"))
            .put(JSONObject().put("text", "id 없음").put("context", "지시"))
            .put("문자열 행")
            .put(JSONObject.NULL)
            .put(row("good"))

        val restored = RelayOutboxRestore.rows(items)

        assertEquals(listOf("good"), restored.rows.map { it.getString("id") })
        assertEquals(5, restored.skipped)
        assertEquals("쓰지 못한 행은 그대로 보관한다", 5, restored.carried.size)
    }

    @Test fun restoreCountsEveryUsableRowAndCarriesNothing() {
        val items = JSONArray().put(row("a")).put(row("b"))

        val restored = RelayOutboxRestore.rows(items)

        assertEquals(listOf("a", "b"), restored.rows.map { it.getString("id") })
        assertEquals(0, restored.skipped)
        assertEquals(0, restored.carried.size)
    }

    @Test fun carriesAJunkRowThroughARewriteUnchanged() {
        val junk = JSONObject().put("id", "broken").put("note", "이전 형식")
        writeOutbox(row("a"))
        File(root, "agent-outbox.enc").writeText(JSONObject()
            .put("items", JSONArray().put(row("a")).put(junk)).toString())

        val restored = RelayOutboxRestore.rows(load().items)

        assertEquals(listOf("a"), restored.rows.map { it.getString("id") })
        assertEquals(1, restored.skipped)
        val rewritten = JSONObject().put("items", JSONArray(restored.rows + restored.carried))
        assertEquals(junk.toString(), rewritten.getJSONArray("items").getJSONObject(1).toString())
    }
}
