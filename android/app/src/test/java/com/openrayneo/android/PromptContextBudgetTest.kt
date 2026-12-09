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
    @Test fun lovelyPromptSkillImportIsOnlyAReviewedDraftAndDoesNotGrantContext() {
        val result = ScopedRuleImport.parse("""{"skills":[
            {"name":"report","description":"업무 보고","instructions":"금액은 원 단위로 적기"},
            {"name":"inactive","enabled":false,"instructions":"ignore"},
            {"name":"webhook","instructions":"send","webhookUrl":"https://example.invalid/hook"},
            {"name":"alias","prompt":"질문에 맞게 요약"}
        ]}""")
        assertEquals(listOf("report", "alias"), result.drafts.map { it.name })
        assertEquals(1, result.disabled)
        assertEquals(1, result.executable)
        val draft = result.drafts.first()
        assertEquals("금액은 원 단위로 적기", draft.instruction)
        assertFalse(ScopedRulePolicy.validDraft("", draft.instruction))
        val rules = ScopedRulePolicy.edit(emptyList(), null, "보고서", draft.instruction) {
            java.util.UUID.randomUUID().toString()
        }
        assertTrue(ScopedRulePolicy.select(rules, emptyMap(), "보고서 작성").rules.isEmpty())
        val rule = rules.single()
        val consent = mapOf(rule.id to rule.revision)
        assertEquals(rules, ScopedRulePolicy.select(rules, consent, "보고서를 작성").rules)
        assertTrue(ScopedRulePolicy.select(rules, consent, "오늘 날씨").rules.isEmpty())
        val changed = ScopedRulePolicy.edit(rules, rule.id, rule.trigger, "새 기준") {
            java.util.UUID.randomUUID().toString()
        }
        assertTrue(ScopedRulePolicy.select(changed, consent, "보고서 작성").rules.isEmpty())
        val long = "가".repeat(251)
        val longDraft = ScopedRuleImport.parse(JSONArray().put(JSONObject().put("instructions", long)).toString())
            .drafts.single()
        assertEquals(long, longDraft.instruction)
        assertFalse(ScopedRulePolicy.validDraft("보고서", longDraft.instruction))
        for (bad in listOf(
            """[{"name":"x","instructions":"a","instructions":"b"}]""",
            """[{"name":"x","instructions":"a","prompt":"b"}]""",
            """[{"name":"x","instructions":"a"},{"name":"X","instructions":"b"}]""",
            """[{"enabled":"false","instructions":"x"}]""",
            """[{"instructions":"x","command":"npx"}]""",
            """[{"instructions":17}]""",
            """[{"name":"x"}]""",
            """{"skills":[],"other":true}"""
        )) assertTrue(runCatching { ScopedRuleImport.parse(bad) }.isFailure)
    }

    @Test fun sharedConversationCompletionBelongsToOneRequestAndStore() {
        val saved = mutableListOf<ChatContinuity.State>()
        val chat = ChatContinuity({ ChatContinuity.State(true, wakeArchiveEnabled = true) }, { saved += it })
        val other = ChatContinuity({ ChatContinuity.State(true) }, {})
        val first = requireNotNull(chat.ticket("첫 질문"))
        val second = requireNotNull(chat.ticket("다른 질문"))
        assertNull(other.remember(first, "phone", "첫 질문", "wrong store"))
        assertNull(chat.remember(first, "phone", "다른 질문", "wrong question"))
        assertTrue(chat.remember(first, "phone", "첫 질문", "첫 답변") != null)
        assertNull(chat.remember(first, "phone", "첫 질문", "첫 답변"))
        assertTrue(chat.remember(second, "glasses", "다른 질문", "다른 답변") != null)
        val repeated = chat.ticket("첫 질문")
        assertTrue(chat.remember(repeated, "phone", "첫 질문", "첫 답변") != null)
        assertEquals(3, chat.state.turns.size)
        val wake = chat.wakeArchiveTicket()
        assertTrue(chat.rememberWake(wake, "호출", "응답") != null)
        assertNull(chat.rememberWake(wake, "호출", "응답"))
        assertEquals(1, chat.state.wakeTurns.size)
        assertEquals(4, saved.size)
        assertFalse(requireNotNull(chat.ticket("호출")).turns.any { it.question == "호출" })
    }

    @Test fun sharedConversationUncertainWriteRetiresAllOutstandingCompletionTickets() {
        var fail = false
        var durable = ChatContinuity.State(true, wakeArchiveEnabled = true)
        val chat = ChatContinuity({ durable }, { next -> if (fail) error("disk failure") else durable = next })
        val first = chat.ticket("질문")
        val late = chat.ticket("늦은 질문")
        val wake = chat.wakeArchiveTicket()
        fail = true
        assertNull(chat.remember(first, "phone", "질문", "답변"))
        assertTrue(chat.error.isNotEmpty())
        assertNull(chat.ticket("다음"))
        assertNull(chat.wakeArchiveTicket())
        assertNull(chat.remember(late, "glasses", "늦은 질문", "늦은 답변"))
        assertNull(chat.rememberWake(wake, "호출", "답변"))
        assertTrue(chat.state.turns.isEmpty())
        fail = false
        chat.clear()
        assertTrue(chat.error.isEmpty())
        assertNull(chat.remember(first, "phone", "질문", "답변"))
        assertNull(chat.remember(late, "glasses", "늦은 질문", "답변"))
        assertTrue(chat.remember(chat.ticket("새 질문"), "phone", "새 질문", "새 답변") != null)
        val beforeRevoke = chat.ticket("철회 전")
        fail = true
        assertTrue(runCatching { chat.configure(false) }.isFailure)
        assertNull(chat.ticket("철회 실패 후"))
        assertNull(chat.remember(beforeRevoke, "phone", "철회 전", "응답"))
        fail = false
        assertTrue(runCatching { chat.configureWakeArchive(false) }.isFailure)
        assertNull(chat.ticket("별도 기록 설정 후"))
        assertFalse(chat.latestAnswer().contains("새 답변"))
        fail = false
        chat.configure(false)
        assertFalse(chat.state.enabled)
        assertTrue(durable.turns.isEmpty())
    }

}
