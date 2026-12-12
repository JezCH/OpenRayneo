// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The receipt list end to end, on the real books: what the AI tab would be handed after the phone
 * tool book and the Agent relay book are merged and the window is applied.
 *
 * The case that matters is a full book of settled history plus a task whose answer never came back.
 * Widening the list must never let the settled rows push an unknown outcome, an unverified effect
 * or a failed delivery out of sight.
 */
class AgentReceiptWindowTest {
    private var now = 1_700_000_000_000L
    private val day = 24L * 60 * 60 * 1_000

    private data class Line(val id: String, val kind: AiWorkQueuePolicy.Kind, val createdAt: Long,
                            val expiresAt: Long, val origin: String)

    private fun toolBook() = ToolTaskReceipts(TaskReceiptBook { now }) { now }
    private fun relayBook() = RelayTaskReceipts(TaskReceiptBook { now }) { now }

    private fun fillToolBook(tool: ToolTaskReceipts, count: Int, from: Long = now) {
        repeat(count) { index ->
            val id = "task-tool-%04d".format(index)
            tool.admit(id, ToolTaskReceipts.Channel.EXTERNAL_AGENT, "add_calendar",
                JSONObject().put("slot", index), approvalExpiresAt = null)
            assertEquals(null, tool.started(id))
            assertEquals(null, tool.completed(id, JSONObject().put("persisted", true).put("readBack", true)))
            now = from + (index + 1)
        }
    }

    @Test fun anUnknownOutcomeSurvivesAFullBookOfSettledHistory() {
        val tool = toolBook()
        fillToolBook(tool, TaskReceiptCodec.MAX_RECEIPTS)
        val relay = relayBook()
        repeat(3) { index ->
            val id = "relay-lost-%02d".format(index)
            assertTrue(relay.admit(id, "research", "질문 $index", null) is RelayTaskReceipts.Admission.New)
            assertEquals(null, relay.claimed(id))
            assertEquals(null, relay.settleClaimedBeforeRestart(id))
            now += 1_000
        }
        // Four answered Agent tasks on top of the full tool book: more history than one book holds.
        repeat(4) { index ->
            val id = "relay-done-%02d".format(index)
            assertTrue(relay.admit(id, "research", "답한 질문 $index", null) is RelayTaskReceipts.Admission.New)
            assertEquals(null, relay.claimed(id))
            relay.completed(id)
            now += 1_000
        }
        val list = shown(tool, relay)
        val attentionIds = list.filter { it.kind == AiWorkQueuePolicy.Kind.ATTENTION }.map { it.id }
        assertEquals(listOf("relay-lost-02", "relay-lost-01", "relay-lost-00"), attentionIds)
        // The settled history is capped at one book, so only the oldest rows go.
        val historyIds = list.filter { it.kind == AiWorkQueuePolicy.Kind.HISTORY }.map { it.id }
        assertEquals(TaskReceiptCodec.MAX_RECEIPTS, historyIds.size)
        assertFalse(historyIds.contains("task-tool-0000"))
        assertTrue(historyIds.contains("task-tool-0511"))
        assertTrue(historyIds.contains("relay-done-03"))
    }

    @Test fun aSettledRowLeavesWithItsReceiptAndNotBefore() {
        val tool = toolBook()
        fillToolBook(tool, 2)
        val ends = tool.rows(Int.MAX_VALUE).map { it.expiresAt }
        assertEquals(2, shown(tool).size)
        // Up to the last moment the book states, the rows are still there...
        assertEquals(2, shown(tool, at = ends.min() - 1).size)
        // ...and a day past the oldest one the book has nothing left to hand over.
        assertEquals(0, shown(tool, at = ends.min() + day).size)
    }

    @Test fun aTaskStartedLongAgoButSettledTodayIsStillInTheList() {
        val tool = toolBook()
        val created = now
        tool.admit("task-long-0001", ToolTaskReceipts.Channel.SELECTED_MODEL, "add_calendar",
            JSONObject().put("slot", 9), approvalExpiresAt = null)
        // It keeps moving, so the book keeps it; only the end counts for the window.
        now = created + 20 * day
        assertEquals(null, tool.started("task-long-0001"))
        now = created + 40 * day
        assertEquals(null, tool.completed("task-long-0001", JSONObject().put("persisted", true)))
        val list = shown(tool)
        assertEquals(listOf("task-long-0001"), list.map { it.id })
        assertEquals(AiWorkQueuePolicy.Kind.HISTORY, list.first().kind)
        assertTrue(list.first().expiresAt > now)
    }

    @Test fun anUnverifiedEffectStaysAboveTheWindow() {
        val tool = toolBook()
        fillToolBook(tool, TaskReceiptCodec.MAX_RECEIPTS)
        tool.admit("task-unverified-01", ToolTaskReceipts.Channel.EXTERNAL_AGENT, "add_calendar",
            JSONObject().put("slot", 1), approvalExpiresAt = null)
        assertEquals(null, tool.started("task-unverified-01"))
        assertEquals(null, tool.completed("task-unverified-01", JSONObject().put("readBack", false)))
        val list = shown(tool)
        val line = list.first { it.id == "task-unverified-01" }
        assertEquals(AiWorkQueuePolicy.Kind.ATTENTION, line.kind)
        assertEquals(1, list.count { it.kind == AiWorkQueuePolicy.Kind.ATTENTION })
    }

    @Test fun aCompletedRelayTaskStatesItsOwnEnd() {
        val relay = relayBook()
        relay.admit("relay-done-01", "research", "질문", null)
        relay.claimed("relay-done-01")
        relay.completed("relay-done-01")
        val line = shown(relay = relay).single()
        assertEquals(AiWorkQueuePolicy.Kind.HISTORY, line.kind)
        assertTrue(line.expiresAt > now)
        assertEquals(0, shown(relay = relay, at = now + TaskReceiptBook.RETENTION_MS + day).size)
    }

    /** The server's own mapping: durable tool rows and relay rows, each with its own end. */
    private fun shown(tool: ToolTaskReceipts? = null, relay: RelayTaskReceipts? = null,
                      at: Long = now): List<Line> {
        val durable = tool?.rows(Int.MAX_VALUE)?.map {
            Line(it.id, AiReceiptKind.toolRow(it.screen, it.name, it.needsAttention), it.createdAt,
                it.expiresAt, "기기 도구")
        }.orEmpty()
        val handedOver = relay?.rows(Int.MAX_VALUE)?.map {
            Line(it.taskId, AiReceiptKind.relayRow(it.execution), it.createdAt,
                TaskReceiptBook.expiresAt(it), "외부 Agent")
        }.orEmpty()
        return AiWorkQueuePolicy.visible(durable + handedOver, { it.kind }, { it.createdAt },
            { it.expiresAt }, at).map { it }
    }
}
