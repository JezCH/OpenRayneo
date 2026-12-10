// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B4 / D08: a repeated request must not run twice, and a receipt must survive a restart.
 *
 * The rules come from the EDITH receipt contract (dev 01) and the MCP Tasks extension: same ID
 * and same arguments return the existing receipt, same ID with different arguments is refused,
 * changing the approved target voids the approval, and an unknown outcome is decided by a
 * re-query rather than by a retry.
 */
class TaskReceiptBookTest {
    private var now = 1_700_000_000_000L
    private val task = "task-2026-1202-0001"
    private val args = TaskReceiptBook.fingerprint("add_calendar", "2026-12-03T09:00", "치과")

    private class MemoryStore(var payload: String? = null) : DurableTextStore {
        var failWrite = false
        var failRead = false
        override fun read(): String? {
            if (failRead) throw IOException("읽기 실패")
            return payload
        }
        override fun write(payload: String) {
            if (failWrite) throw IOException("쓰기 실패")
            this.payload = payload
        }
    }

    private fun book(store: DurableTextStore = DurableTextStore.None) = TaskReceiptBook(store) { now }

    private fun opened(book: TaskReceiptBook, fingerprint: String = args,
                       approval: TaskReceiptBook.Approval? = null): TaskReceiptBook.Receipt {
        val admission = book.open(task, "turn-1", "phone-agent", fingerprint, approval)
        assertTrue("새 작업이어야 합니다: $admission", admission is TaskReceiptBook.Admission.New)
        return (admission as TaskReceiptBook.Admission.New).receipt
    }

    @Test fun thesameRequestIsRecognisedAndNeverExecutedTwice() {
        val book = book()
        opened(book)
        val again = book.open(task, "turn-1", "phone-agent", args)
        assertTrue(again is TaskReceiptBook.Admission.Existing)
        assertEquals(1, book.receipts().size)
    }

    @Test fun thesameTaskIdWithDifferentArgumentsIsRefusedNotOverwritten() {
        val book = book()
        opened(book)
        val changed = book.open(task, "turn-1", "phone-agent", TaskReceiptBook.fingerprint("delete_event", "2026-12-03"))
        assertTrue(changed is TaskReceiptBook.Admission.Rejected)
        assertEquals("conflict", (changed as TaskReceiptBook.Admission.Rejected).code)
        assertEquals(args, book.receipt(task)!!.fingerprint)
    }

    @Test fun thesameTaskIdOnAnotherExecutorIsAConflict() {
        val book = book()
        opened(book)
        val other = book.open(task, "turn-1", "pc-agent", args)
        assertEquals("conflict", (other as TaskReceiptBook.Admission.Rejected).code)
        val otherContext = book.open(task, "turn-2", "phone-agent", args)
        assertEquals("conflict", (otherContext as TaskReceiptBook.Admission.Rejected).code)
        assertEquals("turn-1", book.receipt(task)!!.contextId)
        assertTrue(book.open(task, "turn-1", "phone-agent", args) is TaskReceiptBook.Admission.Existing)
    }

    @Test fun malformedIdentifiersAndFingerprintsAreRefused() {
        val book = book()
        assertEquals("invalid-id", (book.open("a,b", "turn-1", "phone-agent", args) as TaskReceiptBook.Admission.Rejected).code)
        assertEquals("invalid-fingerprint", (book.open(task, "turn-1", "phone-agent", "short") as TaskReceiptBook.Admission.Rejected).code)
        assertNull(book.receipt(task))
    }

    @Test fun anExpiredApprovalCannotStartATask() {
        val book = book()
        val admission = book.open(task, "turn-1", "phone-agent", args,
            TaskReceiptBook.Approval("calendar.write", TaskReceiptBook.fingerprint("event-1"), now - 1))
        assertEquals("approval-expired", (admission as TaskReceiptBook.Admission.Rejected).code)
    }

    @Test fun anApprovedTaskWaitsAndItsScreenSaysApprovalRequired() {
        val book = book()
        val receipt = opened(book, approval = TaskReceiptBook.Approval(
            "calendar.write", TaskReceiptBook.fingerprint("event-1"), now + 60_000))
        assertEquals(TaskReceiptBook.Execution.WAITING_APPROVAL, receipt.execution)
        assertEquals(TaskReceiptBook.Screen.APPROVAL_REQUIRED, book.screen(receipt))
        assertNull(book.transition(task, execution = TaskReceiptBook.Execution.RUNNING))
        assertEquals(TaskReceiptBook.Screen.WORKING, book.screen(book.receipt(task)!!))
    }

    @Test fun anExpiredApprovalDoesNotStartAfterTheFact() {
        val book = book()
        opened(book, approval = TaskReceiptBook.Approval(
            "calendar.write", TaskReceiptBook.fingerprint("event-1"), now + 60_000))
        now += 61_000
        assertEquals("approval-expired", book.transition(task, execution = TaskReceiptBook.Execution.RUNNING))
    }

    @Test fun changingTheApprovedTargetVoidsTheApproval() {
        val book = book()
        opened(book, approval = TaskReceiptBook.Approval(
            "calendar.write", TaskReceiptBook.fingerprint("event-1"), now + 60_000))
        assertTrue(book.approvalTargetChanged(task, TaskReceiptBook.fingerprint("event-2")))
        val receipt = book.receipt(task)!!
        assertNull(receipt.approval)
        assertEquals(TaskReceiptBook.Execution.WAITING_APPROVAL, receipt.execution)
        assertEquals("approval-required", book.transition(task, execution = TaskReceiptBook.Execution.RUNNING))
        assertFalse(book.approvalTargetChanged(task, TaskReceiptBook.fingerprint("event-2")))
    }

    @Test fun runningApprovalCannotBeReopenedOnTargetChange() {
        val book = book()
        opened(book, approval = TaskReceiptBook.Approval(
            "calendar.write", TaskReceiptBook.fingerprint("event-1"), now + 60_000))
        assertNull(book.transition(task, execution = TaskReceiptBook.Execution.RUNNING))
        val before = book.receipt(task)
        assertFalse(book.approvalTargetChanged(task, TaskReceiptBook.fingerprint("event-2")))
        assertEquals(before, book.receipt(task))
    }

    @Test fun theSameTargetDoesNotVoidTheApproval() {
        val book = book()
        val target = TaskReceiptBook.fingerprint("event-1")
        opened(book, approval = TaskReceiptBook.Approval("calendar.write", target, now + 60_000))
        assertFalse(book.approvalTargetChanged(task, target))
        assertNotNull(book.receipt(task)!!.approval)
    }

    @Test fun aFinishedTaskNeverMovesAgain() {
        val book = book()
        opened(book)
        assertNull(book.transition(task, execution = TaskReceiptBook.Execution.RUNNING))
        assertNull(book.transition(task, execution = TaskReceiptBook.Execution.COMPLETED,
            verification = TaskReceiptBook.Verification.VERIFIED))
        assertEquals("terminal", book.transition(task, execution = TaskReceiptBook.Execution.FAILED))
        assertEquals("verification-final", book.transition(task, verification = TaskReceiptBook.Verification.UNKNOWN))
        assertEquals(TaskReceiptBook.Screen.CONFIRMED_EFFECT, book.screen(book.receipt(task)!!))
    }

    @Test fun anImpossibleOrderIsRefused() {
        val book = book()
        opened(book)
        assertEquals("order", book.transition(task, execution = TaskReceiptBook.Execution.COMPLETED))
    }

    @Test fun anUnknownOutcomeIsResolvedByReQueryNeverByRetry() {
        val book = book()
        opened(book)
        assertNull(book.transition(task, execution = TaskReceiptBook.Execution.RUNNING))
        assertNull(book.transition(task, execution = TaskReceiptBook.Execution.OUTCOME_UNKNOWN))
        assertEquals(TaskReceiptBook.Screen.OUTCOME_UNKNOWN, book.screen(book.receipt(task)!!))
        assertEquals("order", book.transition(task, execution = TaskReceiptBook.Execution.RUNNING))
        assertEquals("order", book.transition(task, execution = TaskReceiptBook.Execution.COMPLETED))
        assertEquals("order", book.transition(task, execution = TaskReceiptBook.Execution.FAILED))
        assertTrue(book.resolveOutcomeUnknown(task, completed = true, resultRef = "event:42"))
        val receipt = book.receipt(task)!!
        assertEquals(TaskReceiptBook.Execution.COMPLETED, receipt.execution)
        assertEquals("event:42", receipt.resultRef)

        val store = MemoryStore()
        val bound = book(store)
        opened(bound)
        val ref = TaskReceiptBook.fingerprint("pc-original-turn")
        val unrelated = TaskReceiptBook.fingerprint("pc-other-turn")
        assertNull(bound.transition(task, execution = TaskReceiptBook.Execution.RUNNING))
        assertTrue(bound.bindResultRef(task, ref))
        assertNull(bound.transition(task, execution = TaskReceiptBook.Execution.OUTCOME_UNKNOWN))
        val restarted = book(store)
        val before = restarted.receipt(task)
        assertFalse(restarted.resolveOutcomeUnknown(task, completed = true, resultRef = null))
        assertFalse(restarted.resolveOutcomeUnknown(task, completed = true, resultRef = unrelated))
        assertEquals(before, restarted.receipt(task))
        assertTrue(restarted.resolveOutcomeUnknown(task, completed = true, resultRef = ref))
        assertEquals(ref, restarted.receipt(task)!!.resultRef)
        assertEquals(TaskReceiptBook.Execution.COMPLETED, restarted.receipt(task)!!.execution)
    }

    @Test fun deliveryCanStillBeReportedAfterCompletion() {
        val book = book()
        opened(book)
        assertNull(book.transition(task, execution = TaskReceiptBook.Execution.RUNNING))
        assertNull(book.transition(task, execution = TaskReceiptBook.Execution.COMPLETED,
            verification = TaskReceiptBook.Verification.VERIFIED))
        assertNull(book.transition(task, delivery = TaskReceiptBook.Delivery.ACCEPTED))
        assertNull(book.transition(task, delivery = TaskReceiptBook.Delivery.DELIVERED))
        assertEquals("delivery-order", book.transition(task, delivery = TaskReceiptBook.Delivery.PENDING))
    }

    @Test fun everythingSurvivesARestartWithTheSameScreen() {
        val store = MemoryStore()
        val first = book(store)
        opened(first, approval = null)
        assertNull(first.transition(task, execution = TaskReceiptBook.Execution.RUNNING))
        assertNull(first.transition(task, execution = TaskReceiptBook.Execution.COMPLETED,
            verification = TaskReceiptBook.Verification.VERIFIED))

        val restarted = book(store)
        val receipt = checkNotNull(restarted.receipt(task))
        assertEquals(TaskReceiptBook.Execution.COMPLETED, receipt.execution)
        assertEquals(TaskReceiptBook.Verification.VERIFIED, receipt.verification)
        assertEquals(TaskReceiptBook.Screen.CONFIRMED_EFFECT, restarted.screen(receipt))
        val again = restarted.open(task, "turn-1", "phone-agent", args)
        assertTrue(again is TaskReceiptBook.Admission.Existing)
    }

    @Test fun aCooldownFreeRestartStillRefusesADifferentRequestOnTheSameId() {
        val store = MemoryStore()
        opened(book(store))
        val conflict = book(store).open(task, "turn-1", "phone-agent", TaskReceiptBook.fingerprint("other"))
        assertEquals("conflict", (conflict as TaskReceiptBook.Admission.Rejected).code)
    }

    @Test fun aCorruptStoreRefusesNewWorkAndKeepsNothing() {
        val store = MemoryStore("openrayneo-task-receipts/1\nwritten=1\ntask=broken\n")
        val book = book(store)
        assertTrue(book.broken)
        assertEquals("receipt-store", (book.open(task, "turn-1", "phone-agent", args)
            as TaskReceiptBook.Admission.Rejected).code)
        assertTrue(book.receipts().isEmpty())
    }

    @Test fun aFailedWriteLeavesNoReceiptBehind() {
        val store = MemoryStore().apply { failWrite = true }
        val book = book(store)
        assertEquals("receipt-store", (book.open(task, "turn-1", "phone-agent", args)
            as TaskReceiptBook.Admission.Rejected).code)
        assertNull(book.receipt(task))
        store.failWrite = false
        opened(book)
    }

    @Test fun aFailedTransitionKeepsThePreviousState() {
        val store = MemoryStore()
        val book = book(store)
        opened(book)
        store.failWrite = true
        assertEquals("receipt-store", book.transition(task, execution = TaskReceiptBook.Execution.RUNNING))
        assertEquals(TaskReceiptBook.Execution.QUEUED, book.receipt(task)!!.execution)
    }

    @Test fun everyReceiptLeavesAfterTheWindowWhateverItsState() {
        val done = TaskReceiptBook.Receipt("task-old", "c", "phone-agent", args,
            TaskReceiptBook.Execution.COMPLETED, TaskReceiptBook.Verification.VERIFIED,
            TaskReceiptBook.Delivery.DELIVERED, null, null, now - 40L * 86_400_000, now - 40L * 86_400_000,
            now - 40L * 86_400_000)
        val unknown = done.copy(taskId = "task-unknown", fingerprint = TaskReceiptBook.fingerprint("x"),
            execution = TaskReceiptBook.Execution.OUTCOME_UNKNOWN, finishedAt = null)
        val store = MemoryStore(TaskReceiptCodec.encode(now, listOf(done, unknown)))
        val book = book(store)
        assertNull(book.receipt("task-old"))
        // The window is a promise about the receipt, not about its outcome: an unknown outcome
        // that nobody could resolve stopped being actionable long before 30 days had passed.
        assertNull("미확인 작업도 보관 기간이 지나면 정리되어야 합니다", book.receipt("task-unknown"))
    }

    @Test fun theStoredReceiptCarriesNoArgumentsOrResultText() {
        val store = MemoryStore()
        val book = book(store)
        opened(book)
        assertNull(book.transition(task, execution = TaskReceiptBook.Execution.RUNNING))
        assertNull(book.transition(task, execution = TaskReceiptBook.Execution.OUTCOME_UNKNOWN))
        assertTrue(book.resolveOutcomeUnknown(task, completed = true, resultRef = "event:42"))
        val saved = checkNotNull(store.payload)
        assertFalse(saved.contains("치과"))
        assertFalse(saved.contains("add_calendar"))
        assertTrue(saved.startsWith(TaskReceiptCodec.HEADER))
    }

    @Test fun aFullBookForgetsFinishedWorkFirstAndKeepsUnknownOnes() {
        val store = MemoryStore()
        val book = book(store)
        val unknown = TaskReceiptBook.fingerprint("unknown-work")
        assertTrue(book.open("task-unknown", "c", "phone-agent", unknown) is TaskReceiptBook.Admission.New)
        assertNull(book.transition("task-unknown", execution = TaskReceiptBook.Execution.LEASED))
        assertNull(book.transition("task-unknown", execution = TaskReceiptBook.Execution.OUTCOME_UNKNOWN))
        var index = 0
        while (book.receipts().size < TaskReceiptCodec.MAX_RECEIPTS) {
            val id = "task-fill-$index"
            assertTrue(book.open(id, "c", "phone-agent", TaskReceiptBook.fingerprint("work", "$index")) is TaskReceiptBook.Admission.New)
            assertNull(book.transition(id, execution = TaskReceiptBook.Execution.RUNNING))
            assertNull(book.transition(id, execution = TaskReceiptBook.Execution.COMPLETED))
            index++
        }
        // The book is full of finished work; the oldest finished receipt makes room for the next.
        assertTrue(book.open("task-next", "c", "phone-agent", TaskReceiptBook.fingerprint("work", "next")) is TaskReceiptBook.Admission.New)
        assertEquals(TaskReceiptCodec.MAX_RECEIPTS, book.receipts().size)
        assertNull(book.receipt("task-fill-0"))
        assertNotNull(book.receipt("task-unknown"))
        assertEquals(TaskReceiptBook.Screen.OUTCOME_UNKNOWN, book.screen(book.receipt("task-unknown")!!))
    }

    @Test fun aBookOfOnlyLiveWorkRefusesNewWorkInsteadOfDroppingIt() {
        val live = (0 until TaskReceiptCodec.MAX_RECEIPTS).map {
            TaskReceiptBook.Receipt("task-live-$it", "c", "phone-agent", args,
                TaskReceiptBook.Execution.OUTCOME_UNKNOWN, TaskReceiptBook.Verification.NOT_CHECKED,
                TaskReceiptBook.Delivery.PENDING, null, null, now, now, null)
        }
        val store = MemoryStore(TaskReceiptCodec.encode(now, live))
        val book = book(store)
        assertEquals(TaskReceiptCodec.MAX_RECEIPTS, book.receipts().size)
        val admission = book.open(task, "turn-1", "phone-agent", args)
        assertEquals("receipt-store", (admission as TaskReceiptBook.Admission.Rejected).code)
        assertNotNull(book.receipt("task-live-0"))
    }

    @Test fun anUnresolvedOutcomeIsKeptForTheWindowAndThenLeaves() {
        val book = book()
        opened(book)
        assertNull(book.transition(task, execution = TaskReceiptBook.Execution.RUNNING))
        assertNull(book.transition(task, execution = TaskReceiptBook.Execution.OUTCOME_UNKNOWN))
        now += TaskReceiptBook.RETENTION_MS - 1
        assertNotNull("보관 기간 안에는 남아 있어야 합니다", book.receipt(task))
        now += 1
        assertNull("보관 기간이 지난 미확인 작업은 정리되어야 합니다", book.receipt(task))
    }

    @Test fun aFinishedReceiptLeavesAfterTheSameWindow() {
        val book = book()
        opened(book)
        assertNull(book.transition(task, execution = TaskReceiptBook.Execution.RUNNING))
        assertNull(book.transition(task, execution = TaskReceiptBook.Execution.COMPLETED))
        now += TaskReceiptBook.RETENTION_MS - 1
        assertNotNull(book.receipt(task))
        now += 1
        assertNull(book.receipt(task))
    }

    @Test fun theWindowRunsFromTheLastChangeNotFromCreation() {
        val book = book()
        opened(book)
        now += 20L * 24 * 60 * 60 * 1_000
        assertNull(book.transition(task, execution = TaskReceiptBook.Execution.RUNNING))
        now += 20L * 24 * 60 * 60 * 1_000
        // Created 40 days ago, but it moved 20 days ago: still inside its own window.
        assertNotNull(book.receipt(task))
        now += 9L * 24 * 60 * 60 * 1_000
        assertNotNull(book.receipt(task))
        now += 2L * 24 * 60 * 60 * 1_000
        assertNull("마지막 변화에서 보관 기간이 지나면 정리되어야 합니다", book.receipt(task))
    }

    @Test fun aBookFullOfStaleUnresolvedWorkAcceptsNewWorkAgain() {
        val live = (0 until TaskReceiptCodec.MAX_RECEIPTS).map {
            TaskReceiptBook.Receipt("task-live-$it", "c", "phone-agent", args,
                TaskReceiptBook.Execution.OUTCOME_UNKNOWN, TaskReceiptBook.Verification.NOT_CHECKED,
                TaskReceiptBook.Delivery.PENDING, null, null, now, now, null)
        }
        val book = book(MemoryStore(TaskReceiptCodec.encode(now, live)))
        assertEquals("receipt-store",
            (book.open(task, "turn-1", "phone-agent", args) as TaskReceiptBook.Admission.Rejected).code)
        // The same unresolved rows, once the window they were promised has passed, stop blocking.
        now += TaskReceiptBook.RETENTION_MS + 1
        assertTrue(book.open(task, "turn-1", "phone-agent", args) is TaskReceiptBook.Admission.New)
        assertEquals(1, book.receipts().size)
    }

    @Test fun aReceiptThatLeftByTimeDoesNotComeBackAfterARestart() {
        val store = MemoryStore()
        opened(book(store))
        now += TaskReceiptBook.RETENTION_MS + 1
        val restarted = book(store)
        assertNull(restarted.receipt(task))
        assertFalse("정리된 영수증은 저장본에도 남지 않아야 합니다", store.payload.orEmpty().contains(task))
    }

    @Test fun theRowStatesHowLongItIsKept() {
        val expiresAt = now + TaskReceiptBook.RETENTION_MS
        assertEquals(30, TaskReceiptBook.daysLeft(expiresAt, now))
        assertEquals(1, TaskReceiptBook.daysLeft(expiresAt, now + TaskReceiptBook.RETENTION_MS - 1))
        assertEquals(0, TaskReceiptBook.daysLeft(expiresAt, now + TaskReceiptBook.RETENTION_MS))
        assertEquals("30일 뒤 기록에서 정리됩니다", TaskReceiptBook.retentionLine(expiresAt, now))
        assertEquals("오늘 기록에서 정리됩니다",
            TaskReceiptBook.retentionLine(expiresAt, now + TaskReceiptBook.RETENTION_MS))
        assertEquals("", TaskReceiptBook.retentionLine(0, now))
    }

    @Test fun theFingerprintIsStableAndOpaque() {
        val a = TaskReceiptBook.fingerprint("add_calendar", "2026-12-03T09:00", "치과")
        assertEquals(a, TaskReceiptBook.fingerprint("add_calendar", "2026-12-03T09:00", "치과"))
        assertFalse(a == TaskReceiptBook.fingerprint("add_calendar", "2026-12-03T09:01", "치과"))
        assertEquals(64, a.length)
        assertFalse(a.contains("치과"))
    }

    @Test fun theCodecRoundTripsAndRejectsAnythingElse() {
        val receipt = TaskReceiptBook.Receipt(task, "turn-1", "phone-agent", args,
            TaskReceiptBook.Execution.WAITING_APPROVAL, TaskReceiptBook.Verification.NOT_CHECKED,
            TaskReceiptBook.Delivery.PENDING,
            TaskReceiptBook.Approval("calendar.write", TaskReceiptBook.fingerprint("event-1"), now + 1_000),
            null, now, now, null)
        val payload = TaskReceiptCodec.encode(now, listOf(receipt))
        assertEquals(listOf(receipt), TaskReceiptCodec.decode(payload))
        for (broken in listOf(
            "",
            "openrayneo-task-receipts/1",
            "openrayneo-task-receipts/1\nwritten=1\ntask=a,b,c",
            "openrayneo-task-receipts/1\nwritten=1\nother=1",
            "openrayneo-task-receipts/2\nwritten=1"
        )) {
            assertTrue("거절되어야 합니다: $broken", runCatching { TaskReceiptCodec.decode(broken) }.isFailure)
        }
    }
}
