// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The real-time / task lane split (blueprint §6.1): a subtitle round never opens a durable
 * receipt, never waits for approval and never becomes an "unknown outcome" task.
 */
class LaneContractTest {
    @Test fun onlyTheTaskLaneWritesDurableReceipts() {
        assertFalse(LaneContract.durableReceiptsAllowed(TurnLane.REALTIME))
        assertTrue(LaneContract.durableReceiptsAllowed(TurnLane.TASK))
    }

    @Test fun approvalRetryAndUnknownOutcomeBelongToTheTaskLane() {
        assertFalse(LaneContract.approvalRequired(TurnLane.REALTIME))
        assertTrue(LaneContract.approvalRequired(TurnLane.TASK))
        assertFalse(LaneContract.automaticRetryAllowed(TurnLane.REALTIME))
        assertTrue(LaneContract.automaticRetryAllowed(TurnLane.TASK))
        assertFalse(LaneContract.outcomeUnknownOnLoss(TurnLane.REALTIME))
        assertTrue(LaneContract.outcomeUnknownOnLoss(TurnLane.TASK))
        assertFalse(LaneContract.reportFailureToUser(TurnLane.REALTIME))
    }

    @Test fun theFreeBudgetGateIsSharedByBothLanes() {
        assertTrue(LaneContract.freeAdmissionRequired(remote = true))
        assertFalse(LaneContract.freeAdmissionRequired(remote = false))
    }

    @Test fun aRealtimeReceiptIsRefusedByTheBookItself() {
        val book = TaskReceiptBook()
        val refused = book.open("task-realtime", "ctx", "gemini-live", fingerprint(), lane = TurnLane.REALTIME)
        assertTrue(refused is TaskReceiptBook.Admission.Rejected)
        assertEquals("realtime-lane", (refused as TaskReceiptBook.Admission.Rejected).code)
        assertTrue(book.receipt("task-realtime") == null)
    }

    @Test fun aTaskReceiptIsStillOpenedOnceForTheSameRequest() {
        val book = TaskReceiptBook()
        val first = book.open("task-1", "ctx", "dsh-relay", fingerprint())
        assertTrue(first is TaskReceiptBook.Admission.New)
        val again = book.open("task-1", "ctx", "dsh-relay", fingerprint())
        assertTrue(again is TaskReceiptBook.Admission.Existing)
    }

    @Test fun anApprovalCannotBeAttachedToARealtimeRound() {
        val book = TaskReceiptBook()
        val approval = TaskReceiptBook.Approval("glasses.brightness", fingerprint(), Long.MAX_VALUE)
        val refused = book.open("task-2", "ctx", "gemini-live", fingerprint(), approval, TurnLane.REALTIME)
        assertEquals("realtime-lane", (refused as TaskReceiptBook.Admission.Rejected).code)
        assertNull(book.receipt("task-2"))
    }

    private fun fingerprint() = "a".repeat(64)
}
