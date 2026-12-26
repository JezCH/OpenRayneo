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

    @Test fun memoryContinuityTransitiveDependenciesAreNeverDurableAndRevokeTogether() {
        var durable = ChatContinuity.State(true)
        var allowed = true
        val memory = OrdinaryContextPolicy.Dependency("revision1", mapOf("about" to "hash"),
            emptySet(), emptyMap(), true) { allowed }
        val chat = ChatContinuity({ durable }, { durable = it })
        assertTrue(chat.remember(chat.ticket("plain"), "phone", "plain", "ordinary") != null)
        val original = chat.remember(chat.ticket("memory", includeMemory = true), "phone", "memory", "sensitive", setOf(memory))
        assertTrue(original != null)
        assertEquals(1, durable.turns.size)
        assertEquals(1, chat.ticket("old caller")!!.turns.size)
        val first = chat.ticket("follow1", wearable = true, includeMemory = true)!!
        assertTrue(first.hasMemory)
        assertTrue(first.current())
        assertTrue(chat.remember(first, "glasses", "follow1", "derived1") != null)
        val second = chat.ticket("follow2", includeMemory = true)!!
        assertTrue(chat.remember(second, "phone", "follow2", "derived2") != null)
        val third = chat.ticket("follow3", wearable = true, includeMemory = true)!!
        assertEquals(setOf(memory), third.dependencies)
        assertTrue(chat.remember(third, "glasses", "follow3", "derived3") != null)
        val delayed = chat.ticket("delayed", includeMemory = true)!!
        assertEquals(1, durable.turns.size)
        assertFalse(ChatContinuityStore.json(third.turns).toString().contains("grantRevision"))
        allowed = false
        assertFalse(delayed.current())
        assertNull(chat.remember(delayed, "phone", "delayed", "late"))
        allowed = true // Old dependency must not revive on a later approval.
        assertFalse(memory.isCurrent(false))
        assertEquals(listOf("ordinary"), chat.ticket("after", includeMemory = true)!!.turns.map { it.answer })
        val reopened = ChatContinuity({ durable }, {})
        assertEquals(listOf("ordinary"), reopened.ticket("restart", includeMemory = true)!!.turns.map { it.answer })
    }

    @Test fun memoryContinuityPhoneOnlyAndUnverifiableAttachmentsFailClosed() {
        val memory = OrdinaryContextPolicy.Dependency("revision1", emptyMap(),
            emptySet(), mapOf("rule" to "version"), false) { true }
        val chat = ChatContinuity({ ChatContinuity.State(true) }, {})
        assertNull(chat.remember(chat.ticket("legacy"), "phone", "legacy", "secret", setOf(memory)))
        assertNull(chat.remember(chat.ticket("unknown", includeMemory = true), "phone", "unknown", "secret", null))
        assertTrue(chat.remember(chat.ticket("phone", includeMemory = true), "phone", "phone", "secret", setOf(memory)) != null)
        assertFalse(chat.ticket("glasses", wearable = true, includeMemory = true)!!.hasMemory)
        assertTrue(chat.ticket("phone2", includeMemory = true)!!.hasMemory)
        val pending = chat.ticket("pending", includeMemory = true)!!
        chat.clear()
        assertFalse(pending.current())
        assertNull(chat.remember(pending, "phone", "pending", "late"))
        assertFalse(chat.ticket("new", includeMemory = true)!!.hasMemory)
    }

    @Test fun materializationTracksOnlyVerifiableDependencies() {
        val memory = OrdinaryContextPolicy.Dependency("revision", mapOf("about" to "hash"),
            emptySet(), emptyMap(), true) { true }
        val turn = OrdinaryContextPolicy.Turn<String> { materialized ->
            OrdinaryContextPolicy.Prepared("payload", onMaterialized = materialized) { true }.withDependency(memory)
        }
        val prepared = turn()!!
        assertEquals(emptySet<OrdinaryContextPolicy.Dependency>(), turn.dependencies())
        assertEquals("payload", prepared.current())
        assertEquals(setOf(memory), turn.dependencies())
        val unknown = OrdinaryContextPolicy.Turn<String> { materialized ->
            OrdinaryContextPolicy.Prepared("payload", onMaterialized = materialized) { true }
        }
        unknown()!!.current()
        assertNull(unknown.dependencies())
    }

    @Test fun materializedAndInheritedMemoryShareOneCompletionGuard() {
        var grantA = true
        var grantB = true
        val first = OrdinaryContextPolicy.Dependency("a", mapOf("about" to "hash"), emptySet(), emptyMap(), true) { grantA }
        val second = OrdinaryContextPolicy.Dependency("b", mapOf("preferences" to "hash"), emptySet(), emptyMap(), true) { grantB }
        val chat = ChatContinuity({ ChatContinuity.State(true) }, {})
        assertTrue(chat.remember(chat.ticket("one", includeMemory = true), "phone", "one", "private", setOf(first)) != null)
        val ticket = chat.ticket("two", wearable = true, includeMemory = true)!!
        val automatic = OrdinaryContextPolicy.Turn<String> { materialized ->
            OrdinaryContextPolicy.Prepared("payload", onMaterialized = materialized) { grantB }.withDependency(second)
        }
        automatic()!!.current()
        val memory = ChatContinuity.memoryUse(ticket, automatic, true)
        assertEquals(setOf(first, second), memory.dependencies)
        assertTrue(memory.current())
        val input = JSONObject().put("purpose", "explicit_question").put("source", "NATIVE")
            .put("question", "two").put("history", ChatContinuityStore.json(ticket.turns))
        val relay = bindInheritedMemoryHistory(ticket, "two", "hint", 1000, input)!!
        assertTrue(relay())
        assertTrue(chat.remember(ticket, "glasses", "two", "derived", memory.dependencies) != null)
        val replay = chat.latestReplay(true)
        assertTrue(replay.text.contains("derived"))
        assertTrue(replay.allowed!!.invoke())
        assertFalse(chat.latestAnswer().contains("derived"))
        grantB = false
        assertFalse(memory.current())
        assertFalse(replay.allowed!!.invoke())
        assertTrue(relay())
        grantB = true
        grantA = false
        assertFalse(relay())
        assertFalse(memory.current())
        assertFalse(chat.latestReplay(true).text.contains("derived"))
        assertTrue(chat.state.turns.isEmpty())
    }

    @Test fun inheritedWireHistoryMutationAndRecipientReturnCannotReviveReplay() {
        val chat = ChatContinuity({ ChatContinuity.State(true) }, {})
        val epoch = chat.recipientGeneration()
        val memory = OrdinaryContextPolicy.Dependency("a", mapOf("about" to "hash"), emptySet(), emptyMap(), true) {
            chat.recipientGeneration() == epoch
        }
        assertTrue(chat.remember(chat.ticket("one", includeMemory = true), "phone", "one", "private", setOf(memory)) != null)
        val ticket = chat.ticket("two", includeMemory = true)!!
        val input = JSONObject().put("purpose", "explicit_question").put("question", "two")
            .put("history", ChatContinuityStore.json(ticket.turns))
        val guard = bindInheritedMemoryHistory(ticket, "two", "hint", 1000, input)!!
        assertTrue(guard())
        input.put("history", JSONArray())
        assertFalse(guard())
        input.put("history", ChatContinuityStore.json(ticket.turns))
        val replay = chat.latestReplay(false)
        assertTrue(replay.allowed!!.invoke())
        chat.retireMemoryContextForRecipientChange()
        chat.retireMemoryContextForRecipientChange()
        assertFalse(guard())
        assertFalse(replay.allowed!!.invoke())
        assertFalse(chat.ticket("after", includeMemory = true)!!.hasMemory)
    }

    @Test fun phoneOnlyAndUnknownMemoryCannotBecomeWearableReplay() {
        val chat = ChatContinuity({ ChatContinuity.State(true) }, {})
        val memory = OrdinaryContextPolicy.Dependency("a", mapOf("about" to "hash"), emptySet(), emptyMap(), false) { true }
        assertTrue(chat.remember(chat.ticket("one", includeMemory = true), "phone", "one", "private", setOf(memory)) != null)
        assertFalse(chat.latestReplay(true).text.contains("private"))
        assertTrue(chat.latestReplay(false).text.contains("private"))
        val unknown = OrdinaryContextPolicy.Turn<String> { materialized ->
            OrdinaryContextPolicy.Prepared("payload", onMaterialized = materialized) { true }
        }
        unknown()!!.current()
        val use = ChatContinuity.memoryUse(null, unknown, false)
        assertTrue(use.included)
        assertFalse(use.current())
    }
}
