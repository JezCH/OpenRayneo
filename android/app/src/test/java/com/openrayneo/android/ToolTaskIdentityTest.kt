// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B4 (phone side): the id a caller is answered with and the key its receipt is stored under are
 * one name. The caller keeps no other handle, so a lookup, a cancel or a retry after a restart can
 * only find the recorded task if the two agree. The old code answered with a random UUID while the
 * receipt was stored under the request id, so after a restart the same GET found nothing.
 */
class ToolTaskIdentityTest {
    private var now = 1_700_000_000_000L
    private val fresh = "9d1c6b2a-4f4e-4c47-9d9a-1f0b2e3a4c5d"
    private val requestId = "req-identity-0001"

    private class MemoryStore(var payload: String? = null) : DurableTextStore {
        override fun read(): String? = payload
        override fun write(payload: String) { this.payload = payload }
    }

    private fun runner(store: DurableTextStore = DurableTextStore.None) =
        ToolTaskReceipts(TaskReceiptBook(store) { now }) { now }

    private fun todoArgs() = JSONObject().put("request_id", requestId).put("title", "치과 예약")

    @Test fun aRecordedCallAnswersWithItsRequestId() {
        val ids = ToolTaskIdentity.of(requestId, recorded = true, fresh = fresh)
        assertEquals(requestId, ids.id)
        assertEquals("영수증 키는 답한 ID와 같아야 한다", requestId, ids.receiptId)
    }

    @Test fun aRecordedCallWithoutARequestIdKeepsOneFreshNameForBoth() {
        val ids = ToolTaskIdentity.of("", recorded = true, fresh = fresh)
        assertEquals(fresh, ids.id)
        assertEquals("영수증 키는 답한 ID와 같아야 한다", fresh, ids.receiptId)
    }

    @Test fun anUnrecordedReadKeepsAFreshIdAndNoReceipt() {
        val ids = ToolTaskIdentity.of("", recorded = false, fresh = fresh)
        assertEquals(fresh, ids.id)
        assertNull(ids.receiptId)
    }

    @Test fun theIdTheCallerGotResolvesToTheReceiptAfterARestart() {
        val store = MemoryStore()
        val ids = ToolTaskIdentity.of(requestId, recorded = true, fresh = fresh)
        val first = runner(store)
        assertTrue(first.admit(ids.receiptId!!, ToolTaskReceipts.Channel.EXTERNAL_AGENT, "todo_add",
            todoArgs(), null) is ToolTaskReceipts.Admission.New)
        first.started(ids.id)
        first.completed(ids.id, JSONObject().put("persisted", true))

        // A new process: the live map is empty, so the id in the first answer is the only handle.
        val restarted = runner(store)
        val row = restarted.row(ids.id)
        assertNotNull("답했던 ID로 영수증을 찾아야 한다", row)
        assertEquals(TaskReceiptBook.Screen.CONFIRMED_EFFECT, row!!.screen)
        assertEquals("completed", row.state)
        assertTrue("재시도는 실행이 아니라 기록으로 답한다",
            restarted.admit(ids.id, ToolTaskReceipts.Channel.EXTERNAL_AGENT, "todo_add", todoArgs(), null)
                is ToolTaskReceipts.Admission.Existing)
    }

    @Test fun withoutTheSharedNameTheRestartLookupFailsWhichIsTheDefect() {
        // The behaviour the contract above forbids: a receipt under the request id and a different
        // id in the answer. Kept as the negative case so the test fails if the names ever split.
        val store = MemoryStore()
        val first = runner(store)
        first.admit(requestId, ToolTaskReceipts.Channel.EXTERNAL_AGENT, "todo_add", todoArgs(), null)
        first.started(requestId)
        first.failed(requestId)
        val restarted = runner(store)
        assertNull("다른 이름으로는 영수증이 없다", restarted.row(fresh))
        assertNotNull("요청 ID로는 있다", restarted.row(requestId))
    }

    @Test fun aToolThatAnsweredIsAcceptedForDeliveryAndOnlyAWrittenAnswerDeliversIt() {
        val book = TaskReceiptBook { now }
        val receipts = ToolTaskReceipts(book) { now }
        receipts.admit(requestId, ToolTaskReceipts.Channel.EXTERNAL_AGENT, "todo_add", todoArgs(), null)
        assertEquals(TaskReceiptBook.Delivery.PENDING, receipts.row(requestId)!!.delivery)
        receipts.started(requestId)
        // Starting the work is evidence that it began: not a delivery, not a verified effect.
        assertEquals(TaskReceiptBook.Execution.RUNNING, book.receipt(requestId)!!.execution)
        assertEquals(TaskReceiptBook.Verification.NOT_CHECKED, book.receipt(requestId)!!.verification)
        assertEquals(TaskReceiptBook.Delivery.PENDING, receipts.row(requestId)!!.delivery)

        receipts.completed(requestId, JSONObject().put("persisted", true))
        assertEquals("도구 응답은 전달 수락까지다", TaskReceiptBook.Delivery.ACCEPTED,
            receipts.row(requestId)!!.delivery)
        assertEquals("끝난 답을 실제로 받는 것이 전달이다", TaskReceiptBook.Delivery.DELIVERED,
            receipts.noteDelivered(requestId)!!.delivery)
        assertEquals("다시 조회해도 그대로다", TaskReceiptBook.Delivery.DELIVERED,
            receipts.noteDelivered(requestId)!!.delivery)
        assertEquals("completed", receipts.row(requestId)!!.state)
    }

    @Test fun aRefusedDeviceDeliveryRemainsFailedWhenTheReceiptIsRead() {
        val store = MemoryStore()
        val receipts = runner(store)
        receipts.admit("req-notify-identity", ToolTaskReceipts.Channel.EXTERNAL_AGENT, "show_notification",
            JSONObject().put("title", "t"), null)
        receipts.started("req-notify-identity")
        assertNull(receipts.completed("req-notify-identity", JSONObject().put("queued", false)))
        assertEquals("전송 거절은 전달 축에 남는다", TaskReceiptBook.Delivery.FAILED,
            receipts.row("req-notify-identity")!!.delivery)
        assertEquals("기기로 전송되지 않았습니다", receipts.row("req-notify-identity")!!.detail)
        val read = receipts.noteDelivered("req-notify-identity")!!
        assertEquals("HTTP 응답 수신은 안경 전송 성공이 아니다", TaskReceiptBook.Delivery.FAILED, read.delivery)
        assertTrue(read.needsAttention)
        assertEquals("기기로 전송되지 않았습니다", read.detail)
        val restored = runner(store).row("req-notify-identity")!!
        assertEquals(TaskReceiptBook.Delivery.FAILED, restored.delivery)
        assertTrue(restored.needsAttention)
    }

    @Test fun anExpiredDeliveryIsNeverRevivedByAReadback() {
        val book = TaskReceiptBook { now }
        val receipts = ToolTaskReceipts(book) { now }
        receipts.admit(requestId, ToolTaskReceipts.Channel.EXTERNAL_AGENT, "todo_add", todoArgs(), null)
        receipts.started(requestId)
        receipts.completed(requestId, JSONObject().put("persisted", true))
        assertNull(book.transition(requestId, delivery = TaskReceiptBook.Delivery.EXPIRED))
        assertEquals(TaskReceiptBook.Delivery.EXPIRED, receipts.noteDelivered(requestId)!!.delivery)
    }

    @Test fun aBrokenStoreStillRefusesToRecordAnything() {
        val receipts = runner(MemoryStore("openrayneo-task-receipts/1\nwritten=1\ntask=broken\n"))
        val rejected = receipts.admit(requestId, ToolTaskReceipts.Channel.EXTERNAL_AGENT, "todo_add",
            todoArgs(), null)
        assertEquals("receipt-store", (rejected as ToolTaskReceipts.Admission.Rejected).code)
    }
}
