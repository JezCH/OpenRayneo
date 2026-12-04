// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What one free request carries when the conversation no longer fits its per-minute tokens. */
class PromptContextBudgetTest {
    /** Same estimator the admission charges with, so the test judges the real ceiling. */
    private fun measure(payload: JSONObject): Int = SelectedModelTransport.estimateText(payload.toString())

    private fun turn(index: Int) = JSONObject()
        .put("question", "질문$index " + "가나다라".repeat(60))
        .put("answer", "답변$index " + "라마바사".repeat(90))

    private fun payload(turns: Int, hits: Int, more: Boolean = false) = JSONObject()
        .put("history", JSONArray((0 until turns).map { turn(it) }))
        .put("references", JSONObject()
            .put("items", JSONArray((0 until hits).map { JSONObject().put("text", "참조$it " + "아자차카".repeat(20)) }))
            .put("more", more))

    @Test fun aRequestThatAlreadyFitsIsSentExactlyAsBuilt() {
        val data = payload(turns = 1, hits = 1)
        val fitted = PromptContextBudget.fit(data, budget = 20_000, measure = ::measure)
        assertTrue(fitted.dropped.isEmpty())
        assertFalse(fitted.overflow)
        assertEquals("context=full", fitted.summary)
        assertNull("the answer must not warn about context it received", fitted.notice)
        assertTrue(fitted.data === data)
    }

    @Test fun anUnmanagedEndpointKeepsItsPreviousBodyWithoutBeingMeasured() {
        var measured = 0
        val data = payload(turns = 4, hits = 3)
        val fitted = PromptContextBudget.fit(data, budget = null, measure = { measured++; measure(it) })
        assertTrue(fitted.data === data)
        assertTrue(fitted.dropped.isEmpty())
        assertEquals("an endpoint outside the free policy must not be re-measured", 0, measured)
    }

    @Test fun theOldestTurnsAreGivenUpAndTheNewestOnesStay() {
        val data = payload(turns = 4, hits = 0)
        val budget = measure(data) / 2
        val fitted = PromptContextBudget.fit(data, budget, ::measure)
        assertFalse(fitted.overflow)
        assertTrue("some of the four turns must not fit", fitted.dropped.getValue("history") in 1..4)
        val kept = fitted.data.getJSONArray("history")
        assertEquals(4 - fitted.dropped.getValue("history"), kept.length())
        // The kept turns are the tail of the original order: the current exchange stays closest.
        for (index in 0 until kept.length()) {
            val expected = 4 - kept.length() + index
            assertEquals(turn(expected).getString("question"), kept.getJSONObject(index).getString("question"))
        }
        assertTrue(measure(fitted.data) <= budget)
    }

    @Test fun memoryReferencesAreGivenUpLastAndSayThereWasMore() {
        val data = payload(turns = 0, hits = 5)
        val budget = measure(data) - 1
        val fitted = PromptContextBudget.fit(data, budget, ::measure)
        assertFalse(fitted.overflow)
        assertEquals(1, fitted.dropped.getValue("references"))
        assertTrue(fitted.data.getJSONObject("references").getBoolean("more"))
        val items = fitted.data.getJSONObject("references").getJSONArray("items")
        assertEquals(4, items.length())
        // The strongest hit (first in search order) is kept; the weakest one goes.
        assertEquals(data.getJSONObject("references").getJSONArray("items").getJSONObject(0).getString("text"),
            items.getJSONObject(0).getString("text"))
    }

    @Test fun historyIsGivenUpBeforeARecentTurnIsKeptAtTheCostOfAReference() {
        val data = payload(turns = 4, hits = 2)
        val budget = measure(data) - 1
        val fitted = PromptContextBudget.fit(data, budget, ::measure)
        assertFalse(fitted.overflow)
        // One token over the whole request is answered from the least valuable end: a turn.
        assertTrue(fitted.dropped.getValue("history") >= 1)
        assertNull("no reference may be sacrificed while a turn is still there", fitted.dropped["references"])
        assertEquals(2, fitted.data.getJSONObject("references").getJSONArray("items").length())
    }

    @Test fun aTurnThatCannotFitEvenAfterTrimmingIsReportedRatherThanSilentlyCut() {
        val data = payload(turns = 3, hits = 2)
        val fitted = PromptContextBudget.fit(data, budget = 1, measure = ::measure)
        assertTrue("the caller must refuse this request", fitted.overflow)
        // Every reducible part is gone, and it still does not fit: the caller fails closed.
        assertEquals(3, fitted.dropped["history"])
        assertEquals(2, fitted.dropped["references"])
        assertTrue(fitted.notice!!.contains("이전 대화 3턴"))
    }

    @Test fun theNoticeNamesWhatTheModelDidNotSee() {
        val data = payload(turns = 4, hits = 3)
        val fitted = PromptContextBudget.fit(data, measure(data) / 3, ::measure)
        val notice = requireNotNull(fitted.notice)
        assertTrue(notice, notice.startsWith("참고: 무료 모델 한도에 맞춰 "))
        if ((fitted.dropped["history"] ?: 0) > 0) assertTrue(notice, notice.contains("이전 대화"))
        if ((fitted.dropped["references"] ?: 0) > 0) assertTrue(notice, notice.contains("참고 자료"))
        assertTrue(fitted.summary.startsWith("context="))
        assertFalse(fitted.summary, fitted.summary.contains("full"))
    }

    @Test fun theSameTurnAlwaysProducesTheSameSelection() {
        val data = payload(turns = 4, hits = 3)
        val budget = measure(data) / 2
        val first = PromptContextBudget.fit(data, budget, ::measure)
        val second = PromptContextBudget.fit(data, budget, ::measure)
        assertEquals(first.data.toString(), second.data.toString())
        assertEquals(first.dropped, second.dropped)
    }

    @Test fun theOriginalPayloadIsNotMutatedWhenSomethingIsGivenUp() {
        val data = payload(turns = 4, hits = 2)
        val before = data.toString()
        PromptContextBudget.fit(data, measure(data) / 4, ::measure)
        assertEquals(before, data.toString())
    }
}
