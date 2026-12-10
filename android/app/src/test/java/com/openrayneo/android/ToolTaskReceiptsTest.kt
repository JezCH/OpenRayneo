// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B4 / D08 at the call site: the phone tool runner admits a request once, records how far it got,
 * and after a restart answers with that record instead of touching the device again.
 */
class ToolTaskReceiptsTest {
    private var now = 1_700_000_000_000L
    private val requestId = "req-2026-1202-todo-add-01"
    private val args = JSONObject().put("request_id", requestId).put("title", "치과 예약").put("important", true)

    private class MemoryStore(var payload: String? = null) : DurableTextStore {
        var failWrite = false
        override fun read(): String? = payload
        override fun write(payload: String) {
            if (failWrite) throw IOException("쓰기 실패")
            this.payload = payload
        }
    }

    private fun runner(store: DurableTextStore = DurableTextStore.None) =
        ToolTaskReceipts(TaskReceiptBook(store) { now }) { now }

    private fun admitted(target: ToolTaskReceipts, id: String = requestId, name: String = "todo_add",
                         arguments: JSONObject = args, approvalMs: Long? = null): ToolTaskReceipts.Admission =
        target.admit(id, ToolTaskReceipts.Channel.EXTERNAL_AGENT, name, arguments,
            approvalMs?.let { now + it })

    @Test fun pickleSubmissionReferenceSurvivesRestartAndRejectsOtherTaskOrEndpoint() {
        val endpoint = "https://script.google.com/macros/s/fixture-a/exec"
        val otherEndpoint = "https://script.google.com/macros/s/fixture-b/exec"
        val taskText = "fixture private task"
        val proposal = JSONObject().put("request_id", requestId).put("endpoint", endpoint)
            .put("connection_id", "fixture-session").put("tool", "pickle_submit")
            .put("arguments", JSONObject().put("task", taskText))
        val response = JSONObject().put("ok", true).put("row",
            JSONObject().put("id", "a1b2c3d4").put("task", taskText).put("status", "pending"))
        val result = JSONObject().put("readBack", false).put("remoteToolError", false)
            .put("remoteResponse", PickleBridgeProtocol.result("pickle_submit", proposal.getJSONObject("arguments"), response))
        val store = MemoryStore()
        val first = runner(store)
        assertTrue(admitted(first, name = RemoteMcpWorkspace.TASK, arguments = proposal, approvalMs = 40_000)
            is ToolTaskReceipts.Admission.New)
        assertNull(first.started(requestId))
        assertFalse(first.bindPickleSubmission(requestId, JSONObject(proposal.toString()).put("endpoint", otherEndpoint), result))
        store.failWrite = true
        assertFalse(first.bindPickleSubmission(requestId, proposal, result))
        store.failWrite = false
        assertTrue(first.bindPickleSubmission(requestId, proposal, result))
        val restarted = runner(store)
        assertEquals(1, restarted.reconcileAfterRestart())
        val reference = restarted.trackedPickleTasks(endpoint).single().reference
        assertEquals("a1b2c3d4", reference.id)
        assertTrue(reference.matchesTask(taskText))
        assertFalse(reference.matchesTask("other task"))
        assertTrue(restarted.trackedPickleTasks(otherEndpoint).isEmpty())
        val statusArgs = reference.statusArguments()
        assertTrue(runCatching { PickleBridgeProtocol.validateEndpoint("pickle_status", statusArgs, otherEndpoint) }.isFailure)
        assertTrue(runCatching {
            PickleBridgeProtocol.result("pickle_status", statusArgs,
                JSONObject().put("ok", true).put("row", JSONObject().put("id", reference.id)
                    .put("task", "other task").put("status", "done")))
        }.isFailure)
        assertFalse(checkNotNull(store.payload).contains(taskText))
        assertFalse(checkNotNull(store.payload).contains(endpoint))
        assertTrue(admitted(restarted, name = RemoteMcpWorkspace.TASK, arguments = proposal, approvalMs = 40_000)
            is ToolTaskReceipts.Admission.Existing)
        assertEquals("order", restarted.started(requestId))
    }

    @Test fun theSameRequestIsAdmittedOnceAndAnsweredFromTheReceipt() {
        val receipts = runner()
        assertTrue(admitted(receipts) is ToolTaskReceipts.Admission.New)
        assertNull(receipts.started(requestId))
        receipts.completed(requestId, JSONObject().put("persisted", true))

        val again = admitted(receipts)
        assertTrue("두 번째 요청은 실행 대상이 아니어야 합니다: $again", again is ToolTaskReceipts.Admission.Existing)
        val row = (again as ToolTaskReceipts.Admission.Existing).row
        assertEquals(requestId, row.id)
        assertEquals("todo_add", row.name)
        assertEquals(TaskReceiptBook.Screen.CONFIRMED_EFFECT, row.screen)
        assertEquals("completed", row.state)
    }

    @Test fun contentReferenceUsesExactDeviceAndCreationAndSurvivesRestart() {
        val store = MemoryStore()
        val first = runner(store)
        admitted(first)
        assertNull(first.started(requestId))
        val target = ContentReceiptIdentity.Target("device-a", 1)
        val row = JSONObject().put("eventType", 1).put("eventID", 80000L)
            .put("createTime", now).put("title", "치과 예약")
        val result = JSONObject().put("eventID", 80000L).put("readBack", true)
            .put("items", org.json.JSONArray().put(row))
        val ref = checkNotNull(ToolTaskReceipts.contentReference(requestId, "todo_add", target, target, result))
        assertNull(ToolTaskReceipts.contentReference(requestId, "todo_add", target, target.copy(linkRevision = 2), result))
        assertNull(ToolTaskReceipts.contentReference(requestId, "todo_add", target, target,
            JSONObject(result.toString()).put("duplicate", true)))
        assertNull(ToolTaskReceipts.contentReference(requestId, "todo_add", target, target,
            JSONObject(result.toString()).put("readBack", false)))
        assertNull(ToolTaskReceipts.contentReference(requestId, "todo_delete", target, target, result))
        assertNull(first.completed(requestId, result, ref))
        val restarted = runner(store)
        assertEquals(ref, restarted.row(requestId)!!.contentResultRef)
        assertFalse(checkNotNull(store.payload).contains("치과 예약"))
        assertFalse(checkNotNull(store.payload).contains("device-a"))
        val item = checkNotNull(ToolTaskReceipts.contentItem(row))
        assertEquals(item, ContentReceiptIdentity.find(requestId, "todo_add", target.copy(linkRevision = 2), ref, listOf(item)))
        assertNull(ContentReceiptIdentity.find(requestId, "todo_add", target.copy(device = "device-b"), ref, listOf(item)))
        assertNull(ContentReceiptIdentity.find(requestId, "todo_add", target, ref, listOf(item.copy(createdAt = now + 1))))
        assertEquals("terminal", restarted.started(requestId))
    }

    @Test fun recordedContentWriteRequiresExactFreshIdentityAndValues() {
        val todo = JSONObject().put("eventType", 1).put("eventID", 80000L)
            .put("createTime", now).put("title", "치과 예약").put("status", 0).put("isImportant", true)
        val schedule = JSONObject().put("eventType", 0).put("eventID", 42L)
            .put("createTime", now).put("title", "회의").put("startTime", 100L).put("endTime", 200L)
        for (row in listOf(todo, schedule)) {
            val expected = checkNotNull(ToolTaskReceipts.contentItem(row))
            fun confirms(actual: JSONObject?) = ContentReceiptIdentity.confirmsWrite(expected, actual?.let(ToolTaskReceipts::contentItem))
            assertTrue(confirms(JSONObject(row.toString())))
            assertFalse(confirms(JSONObject(row.toString()).put("createTime", now + 1)))
            assertFalse(confirms(JSONObject(row.toString()).apply { remove("createTime") }))
            assertFalse(confirms(JSONObject(row.toString()).put("eventID", 999L)))
            assertFalse(confirms(JSONObject(row.toString()).put("title", "다른 항목")))
            assertFalse(confirms(JSONObject(row.toString()).put("syncState", "outcome_unknown")))
            assertFalse(confirms(null))
        }
        val expectedTodo = ToolTaskReceipts.contentItem(todo)
        assertFalse(ContentReceiptIdentity.confirmsWrite(expectedTodo, ToolTaskReceipts.contentItem(JSONObject(todo.toString()).put("status", 1))))
        assertFalse(ContentReceiptIdentity.confirmsWrite(expectedTodo, ToolTaskReceipts.contentItem(JSONObject(todo.toString()).put("isImportant", "true"))))
        assertFalse(ContentReceiptIdentity.confirmsWrite(expectedTodo, ToolTaskReceipts.contentItem(JSONObject(todo.toString()).apply { remove("isImportant") })))
        val expectedSchedule = ToolTaskReceipts.contentItem(schedule)
        assertFalse(ContentReceiptIdentity.confirmsWrite(expectedSchedule, ToolTaskReceipts.contentItem(JSONObject(schedule.toString()).put("endTime", 201L))))
        assertFalse(ContentReceiptIdentity.confirmsWrite(expectedSchedule, ToolTaskReceipts.contentItem(JSONObject(schedule.toString()).put("startTime", "100"))))
    }

    @Test fun glassesTodoReportsCannotOverwriteNewerOrUnresolvedItems() {
        val old = TodoStatusObservation.Stamp(42, now, now / 1000 + 2, null, false)
        val report = TodoStatusObservation.Report(42, now + 4000, 1, null)
        assertTrue(TodoStatusObservation.accepts(old, report))
        assertTrue(TodoStatusObservation.accepts(old, report.copy(modified = now / 1000 + 4)))
        assertFalse(TodoStatusObservation.accepts(old, report.copy(modified = now + 2999 - 1000)))
        assertFalse(TodoStatusObservation.accepts(old, report.copy(modified = now + 2001)))
        assertFalse(TodoStatusObservation.accepts(old, report.copy(id = 43)))
        assertFalse(TodoStatusObservation.accepts(old, report.copy(status = 2)))
        assertFalse(TodoStatusObservation.accepts(old, report.copy(modified = 0)))
        assertFalse(TodoStatusObservation.accepts(old.copy(unresolved = true), report))
        assertFalse(TodoStatusObservation.accepts(old.copy(created = now + 5000), report))
        assertFalse(TodoStatusObservation.accepts(old.copy(offlineModified = now + 5000), report))
        assertTrue(TodoStatusObservation.retainStatus(old.copy(modified = now / 1000 + 4), old))
        assertFalse(TodoStatusObservation.retainStatus(old.copy(created = now + 1000, modified = now / 1000 + 4), old))
        assertFalse(TodoStatusObservation.retainStatus(old, old))
    }

    @Test fun stockScheduleReadbackOmitsCreationButCanCompareRequestedValues() {
        val target = ContentReceiptIdentity.Target("device-a", 1)
        val row = JSONObject().put("eventType", 0).put("eventID", 42L)
            .put("createTime", now).put("title", "회의").put("startTime", 100L).put("endTime", 200L)
        val expected = checkNotNull(ToolTaskReceipts.contentItem(row))
        val full = JSONObject(row.toString()).apply { remove("createTime") }
        val actual = checkNotNull(ToolTaskReceipts.contentItem(full))
        assertTrue(ContentReceiptIdentity.confirmsScheduleValues(expected, actual))
        assertFalse(ContentReceiptIdentity.confirmsWrite(expected, actual))
        assertFalse(ContentReceiptIdentity.confirmsScheduleValues(expected,
            ToolTaskReceipts.contentItem(JSONObject(full.toString()).put("endTime", 201L))))
        assertFalse(ContentReceiptIdentity.confirmsScheduleValues(expected,
            ToolTaskReceipts.contentItem(JSONObject(full.toString()).put("createTime", now + 1))))
        assertNull(ToolTaskReceipts.contentItem(JSONObject(full.toString()).put("createTime", "invalid")))
        val ref = checkNotNull(ContentReceiptIdentity.prepare(requestId, "schedule_add", target, expected))
        assertTrue(ContentReceiptIdentity.isScheduleObservation(ref))
        assertEquals(actual, ContentReceiptIdentity.find(requestId, "schedule_add", target, ref, listOf(actual)))
        assertEquals(true, ContentReceiptIdentity.requestedStateMatches(ref, actual))
        assertNull(ContentReceiptIdentity.find(requestId, "schedule_add", target.copy(device = "device-b"), ref, listOf(actual)))
        assertNull(ContentReceiptIdentity.find(requestId, "todo_add", target, ref, listOf(actual)))
        assertNull(ContentReceiptIdentity.find(requestId, "schedule_add", target, ref, listOf(actual, actual)))
        val changed = checkNotNull(ToolTaskReceipts.contentItem(JSONObject(full.toString()).put("title", "변경")))
        assertEquals(changed, ContentReceiptIdentity.find(requestId, "schedule_add", target, ref, listOf(changed)))
        assertEquals(false, ContentReceiptIdentity.requestedStateMatches(ref, changed))
        // The older exact identity scheme remains strict: no silent weaker fallback.
        val legacy = checkNotNull(ContentReceiptIdentity.bind(requestId, "schedule_add", target, target,
            true, false, expected.id, listOf(expected)))
        assertNull(ContentReceiptIdentity.find(requestId, "schedule_add", target, legacy, listOf(actual)))
    }

    @Test fun preparedContentIntentSurvivesInterruptedExecutionWithoutReplayingIt() {
        val store = MemoryStore()
        val first = runner(store)
        admitted(first)
        assertNull(first.started(requestId))
        val target = ContentReceiptIdentity.Target("device-a", 1)
        val row = JSONObject().put("eventType", 1).put("eventID", 80000L)
            .put("createTime", now).put("title", "치과 예약").put("status", 0).put("isImportant", true)
        first.prepareContent(requestId, "todo_add", target, row)
        // A prepared write is not a verified result while it is running.
        assertNull(first.row(requestId)!!.contentResultRef)
        val restarted = runner(store)
        assertEquals(1, restarted.reconcileAfterRestart())
        val unknown = restarted.row(requestId)!!
        assertEquals(TaskReceiptBook.Screen.OUTCOME_UNKNOWN, unknown.screen)
        val ref = checkNotNull(unknown.contentResultRef)
        assertTrue(ContentReceiptIdentity.isIntent(ref))
        val item = checkNotNull(ToolTaskReceipts.contentItem(row))
        assertEquals(item, ContentReceiptIdentity.find(requestId, "todo_add", target.copy(linkRevision = 2), ref, listOf(item)))
        assertEquals(true, ContentReceiptIdentity.requestedStateMatches(ref, item))
        val edited = checkNotNull(ToolTaskReceipts.contentItem(JSONObject(row.toString()).put("isImportant", false)))
        assertEquals(false, ContentReceiptIdentity.requestedStateMatches(ref, edited))
        assertNull(ContentReceiptIdentity.find(requestId, "todo_add", target.copy(device = "device-b"), ref, listOf(item)))
        assertTrue(admitted(restarted) is ToolTaskReceipts.Admission.Existing)
        assertEquals("order", restarted.started(requestId))
        assertFalse(checkNotNull(store.payload).contains("치과 예약"))
        assertFalse(checkNotNull(store.payload).contains("device-a"))
    }

    @Test fun preparedContentIntentCannotReplaceAnotherOperationOrLoseTheSavedReference() {
        val store = MemoryStore()
        val first = runner(store)
        admitted(first)
        assertNull(first.started(requestId))
        val target = ContentReceiptIdentity.Target("device-a", 1)
        val row = JSONObject().put("eventType", 1).put("eventID", 80000L)
            .put("createTime", now).put("title", "치과 예약").put("status", 0).put("isImportant", true)
        store.failWrite = true
        assertTrue(runCatching { first.prepareContent(requestId, "todo_add", target, row) }.isFailure)
        store.failWrite = false
        assertTrue(runCatching { first.prepareContent(requestId, "todo_update", target, row) }.isFailure)
        first.prepareContent(requestId, "todo_add", target, row)
        assertTrue(runCatching {
            first.prepareContent(requestId, "todo_add", target, JSONObject(row.toString()).put("title", "changed"))
        }.isFailure)
        val result = JSONObject().put("eventID", 80000L).put("readBack", true)
            .put("items", org.json.JSONArray().put(row))
        val legacy = checkNotNull(ToolTaskReceipts.contentReference(requestId, "todo_add", target, target, result))
        assertNull(first.completed(requestId, result, legacy))
        val saved = runner(store).row(requestId)!!
        assertTrue(ContentReceiptIdentity.isIntent(saved.contentResultRef))
        assertEquals(TaskReceiptBook.Screen.CONFIRMED_EFFECT, saved.screen)
    }

    @Test fun contentReferenceAndCompletionAreCommittedAtomically() {
        val store = MemoryStore()
        val first = runner(store)
        admitted(first)
        assertNull(first.started(requestId))
        val target = ContentReceiptIdentity.Target("device-a", 1)
        val item = ContentReceiptIdentity.Item(1, 80000L, now, "title", false)
        val ref = checkNotNull(ContentReceiptIdentity.bind(requestId, "todo_add", target, target, true, false, item.id, listOf(item)))
        assertEquals("result-reference", first.completed(requestId, JSONObject().put("readBack", false), ref))
        assertNull(first.row(requestId)!!.contentResultRef)
        store.failWrite = true
        assertEquals("receipt-store", first.completed(requestId, JSONObject().put("readBack", true), ref))
        assertNull(first.row(requestId)!!.contentResultRef)
        store.failWrite = false
        val restarted = runner(store)
        assertEquals(1, restarted.reconcileAfterRestart())
        assertEquals(TaskReceiptBook.Screen.OUTCOME_UNKNOWN, restarted.row(requestId)!!.screen)
        assertNull(restarted.row(requestId)!!.contentResultRef)
    }

    @Test fun aChangedArgumentOnTheSameIdIsRefusedAndKeepsTheRecord() {
        val receipts = runner()
        admitted(receipts)
        val changed = admitted(receipts, arguments = JSONObject().put("request_id", requestId).put("title", "다른 일정"))
        assertTrue(changed is ToolTaskReceipts.Admission.Rejected)
        assertEquals("conflict", (changed as ToolTaskReceipts.Admission.Rejected).code)
        assertEquals(TaskReceiptBook.Screen.SUBMITTED, receipts.row(requestId)!!.screen)
    }

    @Test fun aRetryAfterARestartDoesNotRunAgain() {
        val store = MemoryStore()
        val first = runner(store)
        admitted(first, approvalMs = 40_000)
        assertNull(first.started(requestId))
        first.completed(requestId, JSONObject().put("readBack", true))

        val restarted = runner(store)
        val again = admitted(restarted, approvalMs = 40_000)
        assertTrue(again is ToolTaskReceipts.Admission.Existing)
        assertEquals(TaskReceiptBook.Screen.CONFIRMED_EFFECT,
            (again as ToolTaskReceipts.Admission.Existing).row.screen)
        // A finished receipt is never moved back into work, whatever the caller asks for.
        assertEquals("terminal", restarted.started(requestId))
    }

    @Test fun whatWasRunningWhenTheProcessDiedBecomesUnknownAndIsNeverRetried() {
        val store = MemoryStore()
        val first = runner(store)
        admitted(first)
        assertNull(first.started(requestId))

        val restarted = runner(store)
        assertEquals(1, restarted.reconcileAfterRestart())
        val row = restarted.row(requestId)!!
        assertEquals(TaskReceiptBook.Screen.OUTCOME_UNKNOWN, row.screen)
        assertEquals("outcome_unknown", row.state)
        assertTrue(row.detail.contains("재조회"))
        // The retry is answered, not executed: this is the whole point of the receipt.
        assertTrue(admitted(restarted) is ToolTaskReceipts.Admission.Existing)
        assertEquals(0, restarted.reconcileAfterRestart())
    }

    @Test fun anApprovalThatWaitedThroughARestartIsCancelledNotResumed() {
        val store = MemoryStore()
        admitted(runner(store), approvalMs = 40_000)
        val restarted = runner(store)
        assertEquals(1, restarted.reconcileAfterRestart())
        val row = restarted.row(requestId)!!
        assertEquals(TaskReceiptBook.Screen.CANCELED, row.screen)
        assertEquals("cancelled", row.state)
        assertEquals("실행하지 않았습니다", row.detail)
        // Approval is gone, so nothing can start it later.
        assertEquals("terminal", restarted.started(requestId))
    }

    @Test fun aTaskThatNeverStartedIsCancelledOnRestart() {
        val store = MemoryStore()
        admitted(runner(store))
        val restarted = runner(store)
        restarted.reconcileAfterRestart()
        assertEquals(TaskReceiptBook.Screen.CANCELED, restarted.row(requestId)!!.screen)
    }

    @Test fun aFinishedTaskIsLeftAloneByTheRestartSweep() {
        val store = MemoryStore()
        val first = runner(store)
        admitted(first)
        first.started(requestId)
        first.failed(requestId)
        val restarted = runner(store)
        assertEquals(0, restarted.reconcileAfterRestart())
        assertEquals(TaskReceiptBook.Screen.FAILED, restarted.row(requestId)!!.screen)
    }

    @Test fun anExpiredApprovalStopsBeforeExecution() {
        val receipts = runner()
        admitted(receipts, approvalMs = 40_000)
        now += 40_001
        assertEquals("approval-expired", receipts.started(requestId))
        assertEquals(TaskReceiptBook.Screen.APPROVAL_REQUIRED, receipts.row(requestId)!!.screen)
    }

    @Test fun aReadbackThatMatchedVerifiesTheEffect() {
        val receipts = runner()
        admitted(receipts)
        receipts.started(requestId)
        receipts.completed(requestId, JSONObject().put("readBack", true))
        assertEquals(TaskReceiptBook.Screen.CONFIRMED_EFFECT, receipts.row(requestId)!!.screen)
    }

    @Test fun aReadbackThatDidNotConfirmIsUnknownNotFailed() {
        val receipts = runner()
        admitted(receipts)
        receipts.started(requestId)
        receipts.completed(requestId, JSONObject().put("readBack", false))
        assertEquals(TaskReceiptBook.Screen.COMPLETED, receipts.row(requestId)!!.screen)
        assertEquals(TaskReceiptBook.Verification.UNKNOWN,
            ToolTaskReceipts.verificationOf(JSONObject().put("readBack", JSONObject())))
        assertEquals(TaskReceiptBook.Verification.UNKNOWN,
            ToolTaskReceipts.verificationOf(JSONObject().put("readBack", "true").put("persisted", true)))
        assertEquals(TaskReceiptBook.Verification.UNKNOWN,
            ToolTaskReceipts.verificationOf(JSONObject().put("persisted", "true")))
        assertEquals(TaskReceiptBook.Verification.UNKNOWN,
            ToolTaskReceipts.verificationOf(JSONObject().put("started", "true")))
        assertEquals(TaskReceiptBook.Verification.UNKNOWN,
            ToolTaskReceipts.verificationOf(JSONObject().put("started", true).put("pending", "false")))
        assertEquals(TaskReceiptBook.Verification.UNKNOWN,
            ToolTaskReceipts.verificationOf(JSONObject().put("queued", true)))
    }

    @Test fun aStartThatIsStillPendingIsUnknownAndAStartThatHappenedIsVerified() {
        assertEquals(TaskReceiptBook.Verification.VERIFIED,
            ToolTaskReceipts.verificationOf(JSONObject().put("started", true).put("pending", false)))
        assertEquals(TaskReceiptBook.Verification.UNKNOWN,
            ToolTaskReceipts.verificationOf(JSONObject().put("started", true).put("pending", true)))
        assertEquals(TaskReceiptBook.Verification.UNKNOWN,
            ToolTaskReceipts.verificationOf(JSONObject().put("started", false).put("pending", true)))
        assertEquals(TaskReceiptBook.Verification.FAILED,
            ToolTaskReceipts.verificationOf(JSONObject().put("started", false).put("pending", false)))
    }

    @Test fun localTimerEvidenceIsBoundToItsOwnExecutor() {
        val result = JSONObject().put("scope", "phone_process").put("localApplied", true).put("hudConfirmed", false)
        assertEquals(TaskReceiptBook.Verification.VERIFIED, ToolTaskReceipts.verificationOf(result, "timer_start"))
        assertEquals(TaskReceiptBook.Verification.FAILED,
            ToolTaskReceipts.verificationOf(JSONObject(result.toString()).put("localApplied", false), "timer_control"))
        assertEquals(TaskReceiptBook.Verification.UNKNOWN,
            ToolTaskReceipts.verificationOf(JSONObject(result.toString()).put("localApplied", "true"), "timer_start"))
        assertEquals(TaskReceiptBook.Verification.UNKNOWN,
            ToolTaskReceipts.verificationOf(JSONObject(result.toString()).put("scope", "external"), "timer_control"))
        assertNull(ToolTaskReceipts.verificationOf(result, "record_query"))
        assertNull(ToolTaskReceipts.verificationOf(result))
    }

    @Test fun aToolWithoutEvidenceLeavesVerificationUnchecked() {
        assertNull(ToolTaskReceipts.verificationOf(JSONObject().put("following", false)))
        assertNull(ToolTaskReceipts.verificationOf(null))
    }

    @Test fun aRefusedNotificationIsAFailedDeliveryAndAQueuedOneIsAccepted() {
        assertEquals(TaskReceiptBook.Delivery.FAILED, ToolTaskReceipts.deliveryOf(JSONObject().put("queued", false)))
        assertEquals(TaskReceiptBook.Delivery.ACCEPTED, ToolTaskReceipts.deliveryOf(JSONObject().put("queued", true)))
        assertEquals(TaskReceiptBook.Delivery.ACCEPTED, ToolTaskReceipts.deliveryOf(JSONObject().put("readBack", true)))
        assertNull(ToolTaskReceipts.deliveryOf(null))
    }

    @Test fun aRefusedNotificationIsAFailedDeliveryAndSaysSo() {
        val store = MemoryStore()
        val receipts = runner(store)
        receipts.admit("req-notify-00001", ToolTaskReceipts.Channel.EXTERNAL_AGENT, "show_notification",
            JSONObject().put("title", "t").put("body", "b"), now + 40_000)
        receipts.started("req-notify-00001")
        receipts.completed("req-notify-00001", JSONObject().put("queued", false))
        val row = receipts.row("req-notify-00001")!!
        assertEquals(TaskReceiptBook.Screen.COMPLETED, row.screen)
        assertEquals(TaskReceiptBook.Delivery.FAILED, row.delivery)
        assertEquals("기기로 전송되지 않았습니다", row.detail)
        assertTrue(row.needsAttention)
        // Reading the HTTP receipt is not evidence that the glasses received the notification.
        assertEquals(TaskReceiptBook.Delivery.FAILED, receipts.noteDelivered("req-notify-00001")!!.delivery)
        val restored = runner(store).row("req-notify-00001")!!
        assertEquals(TaskReceiptBook.Delivery.FAILED, restored.delivery)
        assertTrue(restored.needsAttention)
        assertEquals("기기로 전송되지 않았습니다", restored.detail)
    }

    @Test fun aFailedApprovedCallIsUnknownBecauseItMayHaveReachedTheDevice() {
        val receipts = runner()
        admitted(receipts, approvalMs = 40_000)
        receipts.started(requestId)
        receipts.ended(requestId, executed = true)
        assertEquals(TaskReceiptBook.Screen.OUTCOME_UNKNOWN, receipts.row(requestId)!!.screen)
        assertEquals("이미 실행된 변경이 있을 수 있습니다 · 재조회하세요 · 자동으로 다시 실행하지 않습니다" +
            " · 30일 뒤 기록에서 정리됩니다", receipts.row(requestId)!!.detail)
    }

    @Test fun aFailedReadOnlyCallIsFailed() {
        val receipts = runner()
        receipts.admit("req-read-only-0001", ToolTaskReceipts.Channel.SELECTED_MODEL, "weather_current",
            JSONObject(), null)
        receipts.started("req-read-only-0001")
        receipts.failed("req-read-only-0001")
        assertEquals(TaskReceiptBook.Screen.FAILED, receipts.row("req-read-only-0001")!!.screen)
        assertEquals("model:weather_current", "model:" + receipts.row("req-read-only-0001")!!.name)
    }

    @Test fun aCancelledTaskIsNotMarkedUnknown() {
        val receipts = runner()
        admitted(receipts)
        receipts.ended(requestId, executed = false)
        assertEquals(TaskReceiptBook.Screen.CANCELED, receipts.row(requestId)!!.screen)
        assertEquals("not_executed", receipts.row(requestId)!!.phase)
    }

    @Test fun aRepeatedEndDoesNotRewriteATerminalReceipt() {
        val store = MemoryStore()
        val receipts = runner(store)
        admitted(receipts)
        receipts.started(requestId)
        receipts.completed(requestId, JSONObject().put("persisted", true))
        val before = store.payload
        receipts.ended(requestId, executed = true)
        receipts.failed(requestId)
        assertEquals(before, store.payload)
        assertEquals(TaskReceiptBook.Screen.CONFIRMED_EFFECT, receipts.row(requestId)!!.screen)
    }

    @Test fun fetchingAFinishedReceiptMarksItDelivered() {
        val receipts = runner()
        admitted(receipts)
        receipts.started(requestId)
        receipts.completed(requestId, JSONObject().put("readBack", true))
        assertNotNull(receipts.noteDelivered(requestId))
        assertEquals(TaskReceiptBook.Screen.CONFIRMED_EFFECT, receipts.row(requestId)!!.screen)
        assertNull(receipts.noteDelivered("unknown-task-0001"))
    }

    @Test fun theNineScreenWordsReachTheScreenAndNothingElse() {
        assertEquals("queued", screenRow(TaskReceiptBook.Screen.SUBMITTED).state)
        assertEquals("running", screenRow(TaskReceiptBook.Screen.WORKING).state)
        assertEquals("running", screenRow(TaskReceiptBook.Screen.NEEDS_INPUT).state)
        assertEquals("running", screenRow(TaskReceiptBook.Screen.APPROVAL_REQUIRED).state)
        assertEquals("completed", screenRow(TaskReceiptBook.Screen.CONFIRMED_EFFECT).state)
        assertEquals("completed", screenRow(TaskReceiptBook.Screen.COMPLETED).state)
        assertEquals("failed", screenRow(TaskReceiptBook.Screen.FAILED).state)
        assertEquals("cancelled", screenRow(TaskReceiptBook.Screen.CANCELED).state)
        assertEquals("outcome_unknown", screenRow(TaskReceiptBook.Screen.OUTCOME_UNKNOWN).state)
        assertEquals("awaiting_approval", screenRow(TaskReceiptBook.Screen.APPROVAL_REQUIRED).phase)
        assertEquals("executing", screenRow(TaskReceiptBook.Screen.WORKING).phase)
    }

    @Test fun anInvalidRequestIdIsRejectedBeforeAnythingIsRecorded() {
        val receipts = runner()
        val rejected = receipts.admit("bad id,", ToolTaskReceipts.Channel.EXTERNAL_AGENT, "todo_add", args, null)
        assertEquals("invalid-id", (rejected as ToolTaskReceipts.Admission.Rejected).code)
        assertTrue(receipts.rows().isEmpty())
    }

    @Test fun aBrokenStoreRefusesToExecuteAtAll() {
        val store = MemoryStore("openrayneo-task-receipts/1\nwritten=1\ntask=broken\n")
        val receipts = runner(store)
        val rejected = admitted(receipts)
        assertEquals("receipt-store", (rejected as ToolTaskReceipts.Admission.Rejected).code)
    }

    @Test fun aFailedWriteRefusesTheRequestAndLeavesNoRow() {
        val store = MemoryStore().apply { failWrite = true }
        val receipts = runner(store)
        assertEquals("receipt-store", (admitted(receipts) as ToolTaskReceipts.Admission.Rejected).code)
        assertNull(receipts.row(requestId))

        // A successful device reply must not become a successful durable completion
        // when only the terminal write fails. Keep the earlier running receipt.
        store.failWrite = false
        assertTrue(admitted(receipts) is ToolTaskReceipts.Admission.New)
        assertNull(receipts.started(requestId))
        val before = store.payload
        store.failWrite = true
        assertEquals("receipt-store", receipts.completed(requestId, JSONObject().put("readBack", true)))
        assertEquals(before, store.payload)
        assertEquals(TaskReceiptBook.Screen.WORKING, receipts.row(requestId)!!.screen)
        assertEquals(TaskReceiptBook.Delivery.PENDING, receipts.noteDelivered(requestId)!!.delivery)
        receipts.ended(requestId, executed = true)
        assertEquals(before, store.payload)

        store.failWrite = false
        val restored = runner(store)
        assertEquals(1, restored.reconcileAfterRestart())
        assertEquals(TaskReceiptBook.Screen.OUTCOME_UNKNOWN, restored.row(requestId)!!.screen)
        assertTrue(admitted(restored) is ToolTaskReceipts.Admission.Existing)
        assertEquals("order", restored.started(requestId))
    }

    @Test fun theStoredReceiptCarriesNoArgumentsOrResults() {
        val store = MemoryStore()
        val receipts = runner(store)
        admitted(receipts)
        receipts.started(requestId)
        receipts.completed(requestId, JSONObject().put("readBack", true))
        val saved = checkNotNull(store.payload)
        assertTrue(saved.startsWith(TaskReceiptCodec.HEADER))
        assertFalse(saved.contains("치과 예약"))
        assertFalse(saved.contains("important"))
        assertTrue(saved.contains("todo_add"))
    }

    @Test fun theRowsAreNewestFirstAndLimitedForTheScreen() {
        val receipts = runner()
        repeat(3) { index ->
            now += 1_000
            receipts.admit("req-row-$index", ToolTaskReceipts.Channel.EXTERNAL_AGENT, "show_notification",
                JSONObject().put("n", index), null)
        }
        val rows = receipts.rows(limit = 2)
        assertEquals(2, rows.size)
        assertEquals("req-row-2", rows[0].id)
        assertEquals("req-row-1", rows[1].id)
    }

    @Test fun anUnknownOutcomeSaysWhenItLeavesTheList() {
        val receipts = runner()
        assertTrue(admitted(receipts) is ToolTaskReceipts.Admission.New)
        assertNull(receipts.started(requestId))
        receipts.ended(requestId, executed = true)
        val row = checkNotNull(receipts.row(requestId))
        assertEquals(TaskReceiptBook.Screen.OUTCOME_UNKNOWN, row.screen)
        assertEquals(now + TaskReceiptBook.RETENTION_MS, row.expiresAt)
        assertEquals("30일 뒤 기록에서 정리됩니다", row.retention)
        assertTrue("미확인 안내에 보관 기간이 붙어야 합니다: ${row.detail}",
            row.detail.endsWith("자동으로 다시 실행하지 않습니다 · 30일 뒤 기록에서 정리됩니다"))
    }

    @Test fun anUnconfirmedEffectAlsoSaysWhenItLeavesTheList() {
        val receipts = runner()
        admitted(receipts)
        assertNull(receipts.started(requestId))
        assertNull(receipts.completed(requestId, JSONObject().put("queued", true)))
        val row = checkNotNull(receipts.row(requestId))
        assertEquals(TaskReceiptBook.Screen.COMPLETED, row.screen)
        assertEquals("30일 뒤 기록에서 정리됩니다", row.retention)
        assertTrue("효과 미확인 안내에 보관 기간이 붙어야 합니다: ${row.detail}",
            row.detail.endsWith("자동으로 다시 실행하지 않습니다 · 30일 뒤 기록에서 정리됩니다"))
    }

    @Test fun aConfirmedCallCarriesNoRetentionSentence() {
        val receipts = runner()
        admitted(receipts)
        assertNull(receipts.started(requestId))
        assertNull(receipts.completed(requestId, JSONObject().put("readBack", true)))
        val row = checkNotNull(receipts.row(requestId))
        assertEquals(TaskReceiptBook.Screen.CONFIRMED_EFFECT, row.screen)
        assertEquals("", row.detail)
        assertEquals(now + TaskReceiptBook.RETENTION_MS, row.expiresAt)
    }

    @Test fun canonicalArgumentOrderDoesNotChangeTheFingerprint() {
        val a = JSONObject().put("b", 1).put("a", "x")
        val b = JSONObject().put("a", "x").put("b", 1)
        assertEquals(ToolTaskReceipts.canonical(a), ToolTaskReceipts.canonical(b))
        assertEquals(ToolTaskReceipts.canonical(JSONObject().put("a", "x")),
            "{\"a\":\"x\"}")
    }

    private fun screenRow(screen: TaskReceiptBook.Screen) = ToolTaskReceipts.Row(
        id = "task-1", name = "todo_add", screen = screen, createdAt = now, updatedAt = now)}
