// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B4 / D08 on the Agent outbox: the phone hands a task over, the Agent claims it, and a claim
 * whose answer never arrives is recorded as an unknown outcome that is never re-run.
 */
class RelayTaskReceiptsTest {
    private var now = 1_700_000_000_000L
    private val taskId = "7b0f5a3e-2f5c-4f2e-9a2c-6a1f0d3c5b11"
    private val question = "내일 오전 일정 정리해서 알려줘"

    private class MemoryStore(var payload: String? = null) : DurableTextStore {
        var failWrite = false
        override fun read(): String? = payload
        override fun write(payload: String) {
            if (failWrite) throw IOException("쓰기 실패")
            this.payload = payload
        }
    }

    private fun receipts(store: DurableTextStore = DurableTextStore.None) =
        RelayTaskReceipts(TaskReceiptBook(store) { now }) { now }

    private fun admitted(target: RelayTaskReceipts, id: String = taskId,
                         text: String = question, input: JSONObject? = null) =
        target.admit(id, "task", text, input)

    @Test fun theTaskIsRecordedOnceAndAnAgentThatTakesItIsWorking() {
        val receipts = receipts()
        assertTrue(admitted(receipts) is RelayTaskReceipts.Admission.New)
        assertNull(receipts.claimed(taskId))
        assertEquals(TaskReceiptBook.Execution.RUNNING, receipts.execution(taskId))
        assertEquals("relay:task", receipts.rows().single().contextId)
        assertEquals(RelayTaskReceipts.EXECUTOR, receipts.rows().single().executor)
    }

    @Test fun theSameTaskIdWithTheSameQuestionIsNotHandedOverAgain() {
        val receipts = receipts()
        admitted(receipts)
        val again = admitted(receipts)
        assertTrue(again is RelayTaskReceipts.Admission.Existing)
        assertEquals(TaskReceiptBook.Execution.QUEUED, (again as RelayTaskReceipts.Admission.Existing).execution)
    }

    @Test fun theSameTaskIdWithADifferentQuestionIsRefused() {
        val receipts = receipts()
        admitted(receipts)
        val changed = admitted(receipts, text = "다른 질문")
        assertEquals("conflict", (changed as RelayTaskReceipts.Admission.Rejected).code)
        assertEquals(TaskReceiptBook.Execution.QUEUED, receipts.execution(taskId))
    }

    @Test fun aClaimedTaskThePhoneNeverHeardBackOnIsUnknownNotFailed() {
        val store = MemoryStore()
        val before = receipts(store)
        admitted(before)
        assertNull(before.claimed(taskId))

        // The process ends here. The next process sweeps first, then restores the outbox row.
        val after = receipts(store)
        assertEquals(1, after.reconcileAfterRestart())
        assertEquals(TaskReceiptBook.Execution.OUTCOME_UNKNOWN, after.execution(taskId))
        assertNull(after.settleClaimedBeforeRestart(taskId))
        assertEquals(TaskReceiptBook.Execution.OUTCOME_UNKNOWN, after.execution(taskId))
    }

    @Test fun aQueuedTaskSurvivesARestartBecauseNothingHasRunYet() {
        val store = MemoryStore()
        admitted(receipts(store))
        val after = receipts(store)
        assertEquals(0, after.reconcileAfterRestart())
        assertEquals(TaskReceiptBook.Execution.QUEUED, after.execution(taskId))
    }

    @Test fun anUnknownOutcomeIsSettledByTheAgentsOwnReportAndNeverByARetry() {
        val store = MemoryStore()
        val before = receipts(store)
        admitted(before)
        before.claimed(taskId)
        val after = receipts(store)
        after.reconcileAfterRestart()

        // No second claim: an unknown task cannot be handed over or run again.
        assertEquals("order", after.claimed(taskId))
        after.completed(taskId)
        assertEquals(TaskReceiptBook.Execution.COMPLETED, after.execution(taskId))
        assertEquals(TaskReceiptBook.Delivery.ACCEPTED, after.rows().single().delivery)
        after.noteDelivered(taskId)
        assertEquals(TaskReceiptBook.Delivery.DELIVERED, after.rows().single().delivery)
    }

    @Test fun anUnknownOutcomeCanAlsoBeSettledAsFailed() {
        val receipts = receipts()
        admitted(receipts)
        receipts.claimed(taskId)
        receipts.ended(taskId, executed = true)
        receipts.failed(taskId)
        assertEquals(TaskReceiptBook.Execution.FAILED, receipts.execution(taskId))
    }

    @Test fun aCancelledTaskCannotBeRevivedByALateReport() {
        val receipts = receipts()
        admitted(receipts)
        receipts.ended(taskId, executed = false)
        assertEquals(TaskReceiptBook.Execution.CANCELLED, receipts.execution(taskId))
        receipts.completed(taskId)
        assertEquals(TaskReceiptBook.Execution.CANCELLED, receipts.execution(taskId))
        assertEquals("terminal", receipts.claimed(taskId))
    }

    @Test fun stoppingAnUnclaimedTaskIsCancelledAndStoppingAClaimedOneIsUnknown() {
        val queued = receipts()
        admitted(queued)
        queued.ended(taskId, executed = false)
        assertEquals(TaskReceiptBook.Execution.CANCELLED, queued.execution(taskId))

        val claimed = receipts()
        admitted(claimed)
        claimed.claimed(taskId)
        claimed.ended(taskId, executed = true)
        assertEquals(TaskReceiptBook.Execution.OUTCOME_UNKNOWN, claimed.execution(taskId))
    }

    @Test fun aCompletedTaskIsNotOverwrittenByALaterEnd() {
        val receipts = receipts()
        admitted(receipts)
        receipts.claimed(taskId)
        receipts.completed(taskId)
        receipts.ended(taskId, executed = true)
        receipts.failed(taskId)
        assertEquals(TaskReceiptBook.Execution.COMPLETED, receipts.execution(taskId))
    }

    @Test fun theStoredReceiptCarriesNoQuestionAndNoArguments() {
        val store = MemoryStore()
        val receipts = receipts(store)
        admitted(receipts, input = JSONObject().put("purpose", "explicit_question").put("history", "비밀 대화"))
        receipts.claimed(taskId)
        receipts.completed(taskId)
        val saved = checkNotNull(store.payload)
        assertTrue(saved.startsWith(TaskReceiptCodec.HEADER))
        assertTrue(saved.contains(RelayTaskReceipts.EXECUTOR))
        assertTrue(saved.contains("relay:task"))
        assertFalse(saved.contains("일정"))
        assertFalse(saved.contains("비밀 대화"))
        assertFalse(saved.contains("explicit_question"))
    }

    @Test fun aBrokenReceiptFileIsReportedAndNeverTreatedAsAnEmptyBook() {
        val store = MemoryStore("openrayneo-task-receipts/1\nwritten=1\ntask=broken\n")
        val receipts = receipts(store)
        assertEquals("receipt-store", (admitted(receipts) as RelayTaskReceipts.Admission.Rejected).code)
        assertNull(receipts.execution(taskId))
    }

    @Test fun aFailedWriteLeavesNoReceipt() {
        val receipts = receipts(MemoryStore().apply { failWrite = true })
        assertEquals("receipt-store", (admitted(receipts) as RelayTaskReceipts.Admission.Rejected).code)
        assertNull(receipts.execution(taskId))
    }

    @Test fun aClaimThatReachedTheOutboxButNotTheReceiptIsStillUnknown() {
        val receipts = receipts()
        admitted(receipts)
        // Nothing called claimed(): the crash landed between the outbox write and the receipt.
        assertNull(receipts.settleClaimedBeforeRestart(taskId))
        assertEquals(TaskReceiptBook.Execution.OUTCOME_UNKNOWN, receipts.execution(taskId))
    }

    @Test fun theSweepOnlyTouchesItsOwnExecutorAndOnlyLiveClaims() {
        val book = TaskReceiptBook(clock = { now })
        val relay = RelayTaskReceipts(book) { now }
        val tools = ToolTaskReceipts(book) { now }
        relay.admit(taskId, "task", question, null)
        relay.claimed(taskId)
        tools.admit("req-tool-0001", ToolTaskReceipts.Channel.EXTERNAL_AGENT, "todo_add", JSONObject().put("t", 1), null)

        assertEquals(1, relay.reconcileAfterRestart())
        assertEquals(TaskReceiptBook.Execution.OUTCOME_UNKNOWN, relay.execution(taskId))
        // The tool receipt has its own sweep and its own executor: it is untouched here.
        assertEquals(TaskReceiptBook.Execution.QUEUED,
            book.receipt("req-tool-0001")!!.execution)
    }

    @Test fun aMissingReceiptIsNeverAnErrorForTheOutbox() {
        val receipts = receipts()
        receipts.completed("없는-작업")
        receipts.failed("없는-작업")
        receipts.ended("없는-작업", executed = true)
        receipts.noteDelivered("없는-작업")
        assertEquals("unknown-task", receipts.claimed("없는-작업"))
        assertEquals("unknown-task", receipts.settleClaimedBeforeRestart("없는-작업"))
        assertTrue(receipts.rows().isEmpty())
    }

    @Test fun theRowsAreNewestFirstAndBelongToTheRelayOnly() {
        val book = TaskReceiptBook(clock = { now })
        val relay = RelayTaskReceipts(book) { now }
        val tools = ToolTaskReceipts(book) { now }
        tools.admit("req-tool-0002", ToolTaskReceipts.Channel.EXTERNAL_AGENT, "todo_add", JSONObject().put("t", 1), null)
        repeat(3) { index ->
            now += 1_000
            relay.admit("relay-$index", "task", "질문 $index", null)
        }
        assertEquals(listOf("relay-2", "relay-1", "relay-0"), relay.rows().map { it.taskId })
        assertEquals(1, relay.rows(limit = 1).size)
    }

    // ---- B4: what the outbox may say when its own row is gone

    @Test fun aRecordedTaskIsAnsweredFromItsReceiptInTheOutboxWords() {
        val receipts = receipts()
        admitted(receipts)
        assertEquals(RelayOutboxPolicy.QUEUED, receipts.outboxState(taskId))
        receipts.claimed(taskId)
        assertEquals("인수는 있었지만 답은 없는 상태다", RelayOutboxPolicy.UNKNOWN, receipts.outboxState(taskId))
        receipts.completed(taskId)
        assertEquals(RelayOutboxPolicy.COMPLETED, receipts.outboxState(taskId))

        val failed = receipts()
        failed.admit("relay-failed-0001", "task", "질문", null)
        failed.claimed("relay-failed-0001")
        failed.failed("relay-failed-0001")
        assertEquals(RelayOutboxPolicy.FAILED, failed.outboxState("relay-failed-0001"))

        val cancelled = receipts()
        cancelled.admit("relay-cancel-0001", "task", "질문", null)
        cancelled.ended("relay-cancel-0001", executed = false)
        assertEquals(RelayOutboxPolicy.CANCELLED, cancelled.outboxState("relay-cancel-0001"))
    }

    @Test fun aClaimWithoutAnAnswerIsUnknownAndNotCancelled() {
        val store = MemoryStore()
        val before = receipts(store)
        admitted(before)
        before.claimed(taskId)
        val after = receipts(store)
        after.reconcileAfterRestart()
        assertEquals("영수증이 남아 있으면 취소가 아니다", RelayOutboxPolicy.UNKNOWN, after.outboxState(taskId))
        assertNull("기록되지 않은 ID는 아무 말도 하지 않는다", after.outboxState("기록-없는-작업"))
    }

    @Test fun anotherExecutorsReceiptIsNeverAnsweredAsThisRelaysTask() {
        val book = TaskReceiptBook(clock = { now })
        val relay = RelayTaskReceipts(book) { now }
        ToolTaskReceipts(book) { now }.admit("req-tool-0003", ToolTaskReceipts.Channel.EXTERNAL_AGENT,
            "todo_add", JSONObject().put("t", 1), null)
        assertNull(relay.outboxState("req-tool-0003"))
        assertEquals("unknown-task", relay.settleLate("req-tool-0003", completed = true))
    }

    @Test fun aLateEndSettlesAClaimTheOutboxNoLongerHolds() {
        val store = MemoryStore()
        val before = receipts(store)
        admitted(before)
        before.claimed(taskId)
        val after = receipts(store)
        after.reconcileAfterRestart()

        assertNull(after.settleLate(taskId, completed = true))
        assertEquals(TaskReceiptBook.Execution.COMPLETED, after.execution(taskId))
        assertEquals(TaskReceiptBook.Delivery.ACCEPTED, after.rows().single().delivery)
        // A second end for the same task is refused, and an end for a task never handed over is
        // refused too: only a claim this relay recorded can be settled, and only once.
        assertEquals("terminal", after.settleLate(taskId, completed = false))
        assertEquals(TaskReceiptBook.Execution.COMPLETED, after.execution(taskId))
    }

    @Test fun aLateFailureSettlesAsFailedAndTheDeadlineCannotBeUndone() {
        val receipts = receipts()
        admitted(receipts)
        receipts.claimed(taskId)
        assertNull(receipts.settleLate(taskId, completed = false))
        assertEquals(TaskReceiptBook.Execution.FAILED, receipts.execution(taskId))
        assertEquals("terminal", receipts.settleLate(taskId, completed = true))

        val queued = receipts()
        queued.admit("relay-never-claimed-1", "task", "질문", null)
        assertEquals("아직 인수되지 않은 작업의 종료 보고는 받지 않는다", "terminal",
            queued.settleLate("relay-never-claimed-1", completed = true))
        assertEquals(TaskReceiptBook.Execution.QUEUED, queued.execution("relay-never-claimed-1"))
        assertEquals("unknown-task", queued.settleLate("기록-없는-작업", completed = true))
    }
}
