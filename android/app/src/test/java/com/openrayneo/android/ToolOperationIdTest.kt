// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B4 (stable operation id): the id a write runs under names the intent, not the moment it was
 * planned. A re-plan of the same user task must reach the receipt as the same request, or the write
 * it already made is made a second time; a different intent, or the same words in a later task,
 * must stay a different id so a legitimately repeated request is still carried out.
 */
class ToolOperationIdTest {
    private val taskId = "turn-4f2b8c1e-6a0d-4b7e-9c31-2d5a8f0b6e11"
    private val args = JSONObject().put("title", "우유 사기").put("important", false)

    private fun taskReceipts() = ToolTaskReceipts(TaskReceiptBook { 1_700_000_000_000L }) { 1_700_000_000_000L }

    @Test fun theSameIntentOnTheSameTaskNamesTheSameId() {
        val first = ToolOperationId.of(taskId, "todo_add", args)
        val second = ToolOperationId.of(taskId, "todo_add", JSONObject().put("important", false).put("title", "우유 사기"))
        assertEquals("다시 계획해도 같은 쓰기 ID여야 한다", first, second)
    }

    @Test fun aDifferentIntentOrTaskOrToolIsADifferentId() {
        val base = ToolOperationId.of(taskId, "todo_add", args)
        assertNotEquals(base, ToolOperationId.of(taskId, "todo_add", JSONObject().put("title", "두유 사기")))
        assertNotEquals(base, ToolOperationId.of("turn-99999999-6a0d-4b7e-9c31-2d5a8f0b6e11", "todo_add", args))
        assertNotEquals(base, ToolOperationId.of(taskId, "todo_delete", args))
    }

    @Test fun aModelSuppliedRequestIdNeverChangesTheDerivedId() {
        val withModelId = JSONObject(args.toString()).put("request_id", "fake-from-model")
        assertEquals(ToolOperationId.of(taskId, "todo_add", args), ToolOperationId.of(taskId, "todo_add", withModelId))
    }

    @Test fun theDerivedIdIsAUsableReceiptIdAndARepeatedPlanIsAnsweredNotExecuted() {
        val id = ToolOperationId.of(taskId, "todo_add", args)
        val receipts = taskReceipts()
        val request = JSONObject().put("request_id", id).put("title", "우유 사기")
        assertTrue("받아들여지는 영수증 ID여야 한다: $id",
            receipts.admit(id, ToolTaskReceipts.Channel.SELECTED_MODEL, "todo_add", request, null)
                is ToolTaskReceipts.Admission.New)
        receipts.started(id)
        receipts.completed(id, JSONObject().put("persisted", true))

        // The same task plans the same write again: the receipt answers it.
        val again = receipts.admit(ToolOperationId.of(taskId, "todo_add", args),
            ToolTaskReceipts.Channel.SELECTED_MODEL, "todo_add", request, null)
        assertTrue(again is ToolTaskReceipts.Admission.Existing)
        assertEquals(TaskReceiptBook.Screen.CONFIRMED_EFFECT, (again as ToolTaskReceipts.Admission.Existing).row.screen)

        // A later task with the same words is a new write: a different id, admitted to run.
        val later = ToolOperationId.of("turn-00000000-6a0d-4b7e-9c31-2d5a8f0b6e11", "todo_add", args)
        assertTrue(receipts.admit(later, ToolTaskReceipts.Channel.SELECTED_MODEL, "todo_add",
            JSONObject().put("request_id", later).put("title", "우유 사기"), null) is ToolTaskReceipts.Admission.New)
    }

    @Test fun theIdIsLongEnoughToKeepTwoIntentsApartAndShortEnoughForTheWire() {
        val id = ToolOperationId.of(taskId, "todo_add", args)
        assertEquals("영수증 ID 상한 안이어야 한다", 64, id.length)
        assertTrue(id.all { it.isLetterOrDigit() || it == '-' || it == '_' })
    }
}
