// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * The tool result itself, kept inside a free model's remaining input budget. The contract these
 * hold: a list loses its tail and says how much it kept, one long record is shortened rather
 * than dropped, the call's receipt survives every reduction, and a result that still cannot fit
 * is reported so the turn fails before it spends the free bucket.
 */
class ToolResultBudgetTest {
    /** [budget] and the measure are in characters here: the policy never assumes a unit. */
    private fun chars(result: JSONObject) = result.toString().length

    private fun records(count: Int, textLength: Int = 120): JSONObject {
        val items = JSONArray()
        for (index in 0 until count) items.put(JSONObject()
            .put("id", "rec-" + index).put("title", "기록 " + index)
            .put("text", "가".repeat(textLength)).put("status", "saved"))
        return JSONObject().put("isError", false).put("code", "").put("message", "ok")
            .put("records", items)
    }

    @Test fun aResultThatAlreadyFitsIsSentUntouched() {
        val value = records(3)
        var measured = 0
        val fitted = ToolResultBudget.fit(value, 10_000) { measured++; chars(it) }
        assertFalse(fitted.trimmed)
        assertFalse(fitted.overflow)
        assertEquals(value.toString(), fitted.result.toString())
        assertFalse(fitted.result.has("truncated"))
        assertEquals("", fitted.summary)
        assertNull(fitted.notice)
        assertEquals("only the initial check may measure", 1, measured)
    }

    @Test fun aLongListKeepsItsHeadAndCountsWhatItDropped() {
        val value = records(200)
        val fitted = ToolResultBudget.fit(value, 2_000) { chars(it) }
        assertFalse(fitted.overflow)
        assertTrue(fitted.trimmed)
        val kept = fitted.result.getJSONArray("records")
        assertTrue("some but not all records stay", kept.length() in 1 until 200)
        // The head of the result is what the query was for; the tail is what went.
        assertEquals("rec-0", kept.getJSONObject(0).getString("id"))
        assertEquals("rec-" + (kept.length() - 1), kept.getJSONObject(kept.length() - 1).getString("id"))
        assertTrue(fitted.result.getBoolean("truncated"))
        val meta = fitted.result.getJSONObject("truncation").getJSONObject("records")
        assertEquals(kept.length(), meta.getInt("keptCount"))
        assertEquals(200, meta.getInt("totalCount"))
        assertEquals("result=records-" + kept.length() + "/200", fitted.summary)
        assertTrue(fitted.notice.orEmpty(), fitted.notice.orEmpty().contains("records " + kept.length() + "/200건"))
        // Entries that stayed are whole objects, not cut strings.
        assertEquals("가".repeat(120), kept.getJSONObject(0).getString("text"))
    }

    @Test fun oneLongRecordIsShortenedInsteadOfBeingDropped() {
        val items = JSONArray().put(JSONObject().put("id", "rec-a")
            .put("text", "나".repeat(4_000)).put("status", "saved"))
        val value = JSONObject().put("isError", false).put("message", "ok").put("records", items)
        val fitted = ToolResultBudget.fit(value, 600) { chars(it) }
        assertFalse(fitted.overflow)
        val kept = fitted.result.getJSONArray("records")
        assertEquals("the only record must stay", 1, kept.length())
        assertTrue("its text was shortened", fitted.abbreviated >= 1)
        val text = kept.getJSONObject(0).getString("text")
        assertTrue(text.length < 4_000)
        assertTrue("the beginning is kept and an ellipsis marks the cut", text.endsWith("\u2026"))
        assertTrue(text.startsWith("나"))
        assertEquals("rec-a", kept.getJSONObject(0).getString("id"))
        assertEquals("saved", kept.getJSONObject(0).getString("status"))
        assertEquals("result=abbr-" + fitted.abbreviated, fitted.summary)
        assertTrue(fitted.result.getJSONObject("truncation").has("abbreviated"))
    }

    @Test fun theCallReceiptSurvivesEveryReduction() {
        val items = JSONArray()
        for (index in 0 until 40) items.put(JSONObject().put("id", "rec-" + index).put("text", "다".repeat(500)))
        val value = JSONObject().put("isError", true).put("code", "read_partial")
            .put("message", "일부 기록만 읽었습니다").put("taskId", "task-77").put("receiptId", "task-77")
            .put("status", "unknown").put("records", items)
        val fitted = ToolResultBudget.fit(value, 1_500) { chars(it) }
        assertTrue(fitted.trimmed)
        assertEquals(true, fitted.result.getBoolean("isError"))
        assertEquals("read_partial", fitted.result.getString("code"))
        assertEquals("일부 기록만 읽었습니다", fitted.result.getString("message"))
        assertEquals("task-77", fitted.result.getString("taskId"))
        assertEquals("task-77", fitted.result.getString("receiptId"))
        assertEquals("unknown", fitted.result.getString("status"))
    }

    @Test fun theCharacterCeilingAppliesWithoutAnyTokenBudget() {
        // An endpoint outside the free policy still gets a small payload, and the old behaviour
        // was to refuse this outright instead of shortening one field.
        val value = JSONObject().put("isError", false).put("message", "ok")
            .put("report", JSONObject().put("id", "r-1").put("status", "done").put("body", "라".repeat(120_000)))
        val fitted = ToolResultBudget.fit(value, null) { chars(it) }
        assertFalse(fitted.overflow)
        assertTrue(fitted.trimmed)
        assertTrue(fitted.result.toString().length <= ToolResultBudget.MAX_RESULT_CHARS)
        val report = fitted.result.getJSONObject("report")
        assertEquals("r-1", report.getString("id"))
        assertEquals("done", report.getString("status"))
        assertTrue(report.getString("body").endsWith("\u2026"))
        assertEquals("ok", fitted.result.getString("message"))
    }

    @Test fun aResultThatCannotFitEvenReducedIsReportedInsteadOfSent() {
        // The receipt is never cut, so a call that reports 100,000 characters of error text
        // cannot be made to fit. The caller must fail closed rather than charge the turn.
        val value = JSONObject().put("isError", true).put("message", "마".repeat(100_000))
        val fitted = ToolResultBudget.fit(value, 1_000) { chars(it) }
        assertTrue(fitted.overflow)
        assertFalse("nothing was trimmed, so nothing may be claimed as trimmed", fitted.trimmed)
        assertEquals("마".repeat(100_000), fitted.result.getString("message"))
    }

    @Test fun everyListIsCountedAndTheLargestGivesWayFirst() {
        val records = JSONArray()
        for (index in 0 until 60) records.put(JSONObject().put("id", "rec-" + index).put("text", "바".repeat(300)))
        val days = JSONArray().put(JSONObject().put("date", "2026-12-07").put("high", 7))
            .put(JSONObject().put("date", "2026-12-08").put("high", 9))
        val value = JSONObject().put("records", records).put("days", days)
        val fitted = ToolResultBudget.fit(value, 800) { chars(it) }
        assertFalse(fitted.overflow)
        assertEquals("the small list is kept whole", 2, fitted.result.getJSONArray("days").length())
        assertTrue(fitted.result.getJSONArray("records").length() < 60)
        val meta = fitted.result.getJSONObject("truncation")
        assertEquals(60, meta.getJSONObject("records").getInt("totalCount"))
        assertFalse("a list that kept everything is not reported as trimmed", meta.has("days"))
    }

    @Test fun preservesAllListEntriesAcrossMultipleArraysWhenTextAbbreviationFits() {
        val records = JSONArray()
        val notes = JSONArray()
        for (index in 0 until 5) {
            records.put(JSONObject().put("id", "rec-" + index).put("text", "가".repeat(1_000)))
            notes.put(JSONObject().put("id", "note-" + index).put("text", "나".repeat(1_000)))
        }
        val value = JSONObject().put("isError", false).put("records", records).put("notes", notes)
        val fitted = ToolResultBudget.fit(value, 1_000) { chars(it) }
        assertFalse(fitted.overflow)
        assertTrue(fitted.trimmed)
        assertTrue("all list entries stay when text abbreviation suffices", fitted.arrays.isEmpty())
        assertEquals(5, fitted.result.getJSONArray("records").length())
        assertEquals(5, fitted.result.getJSONArray("notes").length())
        assertEquals(10, fitted.abbreviated)
        assertTrue(fitted.result.getJSONArray("records").getJSONObject(0).getString("text").endsWith("\u2026"))
        assertTrue(fitted.result.getJSONArray("notes").getJSONObject(0).getString("text").endsWith("\u2026"))
    }

    @Test fun preservesAllListEntriesWhenTopLevelTextAlsoNeedsAbbreviation() {
        val records = JSONArray()
        for (index in 0 until 3) {
            records.put(JSONObject().put("id", "rec-" + index).put("text", "다".repeat(500)))
        }
        val value = JSONObject().put("isError", false).put("summary", "라".repeat(2_000))
            .put("records", records)
        val fitted = ToolResultBudget.fit(value, 600) { chars(it) }
        assertFalse(fitted.overflow)
        assertTrue(fitted.trimmed)
        assertTrue(fitted.arrays.isEmpty())
        assertEquals(3, fitted.result.getJSONArray("records").length())
        val summary = fitted.result.getString("summary")
        assertTrue(summary.length < 2_000)
        assertTrue(summary.endsWith("\u2026"))
        assertTrue(fitted.abbreviated >= 4)
    }

    @Test fun dropsListHeadsOnlyAfterEvenEmptyTextCannotFit() {
        val records = JSONArray()
        for (index in 0 until 20) {
            records.put(JSONObject().put("id", "record-identifier-" + index).put("text", "마".repeat(300)))
        }
        val value = JSONObject().put("isError", false).put("records", records)
        val fitted = ToolResultBudget.fit(value, 400) { chars(it) }
        assertFalse(fitted.overflow)
        assertTrue(fitted.trimmed)
        val kept = fitted.result.getJSONArray("records")
        assertTrue("some entries had to be dropped once empty text still exceeded budget", kept.length() in 1 until 20)
        assertTrue(fitted.arrays.isNotEmpty())
        assertTrue(fitted.abbreviated >= 1)
    }
}
