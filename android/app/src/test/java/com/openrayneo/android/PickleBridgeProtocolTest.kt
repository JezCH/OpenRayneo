// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The pickle-bridge Apps Script contract, at the edges the real sheet produces.
 *
 * `pickle-bridge` appends `Utilities.getUuid().slice(0, 8)` and the task text with `appendRow`.
 * Sheets turns an all-digit ID or task text into a number, and the deployment's `getTask` still
 * matches that row through `String(cell).trim()`. An all-digit 8-character ID happens about once
 * in 43 submissions, so a row read as a number must still be the same task — while a number that
 * lost a leading zero is never guessed at.
 */
class PickleBridgeProtocolTest {
    private val endpoint = "https://script.google.com/macros/s/AKfycbx_TEST/exec"
    private val task = "12월 정산 마감 요청"

    private fun row(id: Any, task: Any, status: Any = "pending", reply: Any = "") = JSONObject()
        .put("row", 2).put("id", id).put("task", task).put("status", status)
        .put("category", "task").put("reply", reply).put("result", "").put("createdAt", "2026-12-11 09:00:00")

    private fun submitReply(id: Any, taskText: Any = task) = JSONObject()
        .put("ok", true).put("row", row(id, taskText))

    private fun proposal(taskText: String = task) = JSONObject()
        .put("connection_id", "conn").put("endpoint", endpoint).put("tool", "pickle_submit")
        .put("arguments", JSONObject().put("task", taskText)).put("request_id", "remote-mcp:1")

    private fun wrapped(envelope: JSONObject) = JSONObject()
        .put("remoteResponse", envelope).put("remoteToolError", false).put("readBack", false)

    private fun submitted(id: Any, responseTask: Any = task, requestTask: String = task): JSONObject =
        PickleBridgeProtocol.result("pickle_submit", JSONObject().put("task", requestTask), submitReply(id, responseTask))

    private fun rejected(block: () -> Unit) {
        try { block() } catch (_: Exception) { return }
        fail("expected a refusal")
    }

    @Test fun anAllDigitIDReadBackAsASheetNumberIsTheSameRow() {
        val envelope = submitted(12345678)
        assertEquals("12345678", envelope.getJSONObject("structuredContent").getString("id"))
        val reference = checkNotNull(PickleBridgeProtocol.submittedReference(proposal(), wrapped(envelope)))
        assertEquals("12345678", reference.id)
        assertTrue(reference.matchesEndpoint(endpoint))
        assertTrue(reference.matchesTask(task))
        val status = PickleBridgeProtocol.result("pickle_status",
            JSONObject().put("id", "12345678").put("saved_reference", reference.encoded),
            JSONObject().put("ok", true).put("row", row(12345678.0, task, status = "done", reply = "끝났습니다")))
        assertEquals("done", status.getJSONObject("structuredContent").getString("status"))
        assertEquals("12345678", status.getJSONObject("structuredContent").getString("id"))
    }

    @Test fun aNumberThatLostItsLeadingZeroIsNeverGuessedAt() {
        rejected { submitted(1234567) }          // the original eight characters are gone
        rejected { submitted(12345678.5) }       // not an ID at all
        rejected { submitted(123456789012L) }    // out of the eight-character range
    }

    @Test fun numericTaskTextStoredAsASheetNumberIsTheSameExactText() {
        val id = "a1b2c3d4"
        for ((original, numeric) in listOf<Pair<String, Number>>(
            "2026" to 2026, "9000000000" to 9000000000L, "2.5" to 2.5
        )) {
            val reference = checkNotNull(PickleBridgeProtocol.submittedReference(proposal(original),
                wrapped(submitted(id, responseTask = numeric, requestTask = original))))
            val args = reference.statusArguments()
            PickleBridgeProtocol.validateEndpoint("pickle_status", args, endpoint)
            val data = PickleBridgeProtocol.result("pickle_status", args,
                JSONObject().put("ok", true).put("row", row(id, numeric, status = "done")))
                .getJSONObject("structuredContent")
            assertEquals(original, data.getString("task"))
            assertEquals("done", data.getString("status"))
            rejected { PickleBridgeProtocol.result("pickle_status", args,
                JSONObject().put("ok", true).put("row", row(id, "different"))) }
        }
        val leadingZero = checkNotNull(PickleBridgeProtocol.submittedReference(proposal("0012"),
            wrapped(submitted(id, responseTask = "0012", requestTask = "0012"))))
        rejected { PickleBridgeProtocol.result("pickle_status", leadingZero.statusArguments(),
            JSONObject().put("ok", true).put("row", row(id, 12))) }
        // A leading zero really is different text: 0012 is not 12.
        rejected {
            PickleBridgeProtocol.result("pickle_submit", JSONObject().put("task", "0012"),
                JSONObject().put("ok", true).put("row", row("a1b2c3d4", 12)))
        }
    }

    @Test fun aStatusReplyMustStillBeTheBoundTaskUnderTheBoundEndpoint() {
        val reference = checkNotNull(PickleBridgeProtocol.submittedReference(proposal(), wrapped(submitted("a1b2c3d4"))))
        val args = JSONObject().put("id", "a1b2c3d4").put("saved_reference", reference.encoded)
        PickleBridgeProtocol.validateEndpoint("pickle_status", args, endpoint)
        rejected { PickleBridgeProtocol.validateEndpoint("pickle_status", args,
            "https://script.google.com/macros/s/AKfycbx_OTHER/exec") }
        // A reused or shadowed ID that now holds another task must not display a result.
        rejected { PickleBridgeProtocol.result("pickle_status", args,
            JSONObject().put("ok", true).put("row", row("a1b2c3d4", "다른 업무"))) }
    }

    @Test fun onlyTheDeploymentExecEndpointIsABridge() {
        assertTrue(PickleBridgeProtocol.matches(endpoint))
        assertFalse(PickleBridgeProtocol.matches("http://script.google.com/macros/s/AK/exec"))
        assertFalse(PickleBridgeProtocol.matches("https://script.google.com/macros/s/AK/exec?token=x"))
        assertFalse(PickleBridgeProtocol.matches("https://script.google.com/macros/s/AK/exec/"))
        assertFalse(PickleBridgeProtocol.matches("https://script.googleusercontent.com/macros/echo"))
    }

    @Test fun aStatusQueryNeverSendsTheTaskTextOrTheReference() {
        val body = PickleBridgeProtocol.request("pickle_status",
            JSONObject().put("id", "a1b2c3d4").put("expected_task", task), "tok")
        assertEquals(setOf("token", "action", "id"), body.keys().asSequence().toSet())
        assertEquals("get", body.getString("action"))
        assertEquals("a1b2c3d4", body.getString("id"))
    }

    @Test fun aTaskStartsWithAFormulaCharacterIsRefused() {
        for (lead in listOf("=", "+", "-", "@")) rejected {
            PickleBridgeProtocol.validate("pickle_submit", JSONObject().put("task", lead + "SUM(A1)"))
        }
        rejected { PickleBridgeProtocol.validate("pickle_submit", JSONObject().put("task", " 뒤 공백")) }
        rejected { PickleBridgeProtocol.validate("pickle_submit", JSONObject().put("task", "가".repeat(2001))) }
        rejected { PickleBridgeProtocol.validate("pickle_submit", JSONObject().put("task", "ok").put("extra", 1)) }
    }

    @Test fun reportedFailureCanMeanAnOwnerQuestionWithoutChangingTheWireStatus() {
        val args = JSONObject().put("id", "a1b2c3d4").put("expected_task", task)
        for (reply in listOf("연결 오류", "계속 진행할까요?")) {
            val response = PickleBridgeProtocol.result("pickle_status", args,
                JSONObject().put("ok", true).put("row", row("a1b2c3d4", task, status = "failed", reply = reply)))
            assertEquals("failed", response.getJSONObject("structuredContent").getString("status"))
            val text = response.getJSONArray("content").getJSONObject(0).getString("text")
            assertTrue(text.contains("failed (실패 또는 사용자 확인 필요)"))
            assertTrue(text.contains(reply))
            assertTrue(text.contains("실제 업무 효과 미확인"))
        }
        val confirmation = PickleBridgeProtocol.result("pickle_status", args,
            JSONObject().put("ok", true).put("row", row("a1b2c3d4", task, status = "needs_confirmation")))
        assertEquals("needs_confirmation", confirmation.getJSONObject("structuredContent").getString("status"))
        assertTrue(confirmation.getJSONArray("content").getJSONObject(0).getString("text").contains("피클 결과 본문 없음"))
        val recovered = PickleBridgeProtocol.result("pickle_recover", JSONObject().put("task", task),
            JSONObject().put("ok", true).put("rows", JSONArray().put(row("a1b2c3d4", task, status = "failed"))))
        assertEquals("failed", recovered.getJSONObject("structuredContent").getJSONArray("candidates")
            .getJSONObject(0).getString("status"))
        assertTrue(recovered.getJSONArray("content").getJSONObject(0).getString("text")
            .contains("failed (실패 또는 사용자 확인 필요)"))
    }

    @Test fun booleanOutcomeCellsAreDisplayedWithoutRelaxingTaskIdentity() {
        val args = JSONObject().put("id", "a1b2c3d4").put("expected_task", task)
        for (value in listOf(true, false)) {
            val response = PickleBridgeProtocol.result("pickle_status", args,
                JSONObject().put("ok", true).put("row",
                    row("a1b2c3d4", task, status = "done", reply = value).put("result", !value)))
            val data = response.getJSONObject("structuredContent")
            assertEquals(value.toString(), data.getString("reply"))
            assertEquals((!value).toString(), data.getString("result"))
            val text = response.getJSONArray("content").getJSONObject(0).getString("text")
            assertTrue(text.contains("피클 답변(미검증): ${value}"))
            assertTrue(text.contains("피클 보고 결과(미검증): ${!value}"))
            assertTrue(text.contains("실제 업무 효과 미확인"))
            rejected { submitted("a1b2c3d4", responseTask = value, requestTask = value.toString()) }
            rejected { PickleBridgeProtocol.result("pickle_status",
                JSONObject().put("id", "a1b2c3d4").put("expected_task", value.toString()),
                JSONObject().put("ok", true).put("row", row("a1b2c3d4", value))) }
        }
        val invalid = PickleBridgeProtocol.result("pickle_status", args,
            JSONObject().put("ok", true).put("row", row("a1b2c3d4", task, status = "done",
                reply = JSONObject().put("arbitrary", true)).put("result", JSONArray().put(false))))
        val invalidData = invalid.getJSONObject("structuredContent")
        assertFalse(invalidData.has("reply"))
        assertFalse(invalidData.has("result"))
    }

    @Test fun recoveryReturnsOnlyExactUniqueCandidates() {
        val rows = JSONArray()
            .put(row(12345678, "같은 업무", status = "done"))
            .put(row("deadbeef", "다른 업무"))
            .put(row("a1b2c3d4", "같은 업무"))
            .put(row("a1b2c3d4", "같은 업무"))
        val data = PickleBridgeProtocol.result("pickle_recover", JSONObject().put("task", "같은 업무"),
            JSONObject().put("ok", true).put("rows", rows)).getJSONObject("structuredContent")
        assertEquals(4, data.getInt("scanned"))
        // a1b2c3d4 appears twice, so only the all-digit row is a single exact candidate.
        assertEquals(2, data.getInt("unusableMatches"))
        assertEquals(1, data.getJSONArray("candidates").length())
        assertEquals("12345678", data.getJSONArray("candidates").getJSONObject(0).getString("id"))
        assertNull(PickleBridgeProtocol.parseReference("pkl1_12345678_x"))
    }
}
