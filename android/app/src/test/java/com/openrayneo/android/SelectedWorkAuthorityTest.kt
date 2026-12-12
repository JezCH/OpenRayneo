// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An approved work item and the voice session's permission are separate (EDITH single-AI
 * structure, 4th step; `04. 개발 로드맵` 2026-12-06).
 *
 * `LocalAgentServer.selectedTool` handed the turn's own gate (`toolPermission`: the glasses wake
 * and its generation, the captured record, the full link, the 60 s speech window, the phone's
 * question still running) to `submitTool` as the work's permission, and the closure it returned
 * ended every live call it had submitted. So a wake ending, a new wake, a HUD yield or a phone
 * question finishing ended calls the user had already approved — `expire` and the executor's
 * permission ended them as "요청 시간 만료 또는 취소", and the turn's own cancel closure as
 * "선택 모델 업무 중지" — leaving an operating change recorded as 결과 미확인 that nothing re-runs.
 *
 * These tests pin the boundary that replaced it: the turn decides only while the call is still a
 * proposal waiting for the user's review; after the approval (or the utterance's own narrow
 * authorization) only the call's own stop, its deadline, a link-scoped stop or the endpoint stop
 * ends it. The unapproved review path keeps its guard: when the turn goes, nothing runs.
 *
 * The phase names are the ones `LocalAgentServer.Task` actually holds, so this table is the
 * server's lifecycle rather than a copy of it.
 */
class SelectedWorkAuthorityTest {
    private val taskMs = 120_000L
    private val reviewMs = 40_000L

    /** Phases a live task can hold; only the review step is a proposal. */
    private val livePhases = listOf("executing", "returned", "outcome_unknown", "failed", "not_executed")

    private fun keeps(phase: String, ownerHolds: Boolean, stopped: Boolean = false,
                      ageMs: Long = 1L) =
        SelectedWorkAuthority.keepsRunning(phase, ownerHolds, stopped, ageMs, taskMs)

    /** `LocalAgentServer.expire`: the turn or a deadline ends the call. */
    private fun expired(phase: String, ownerHolds: Boolean, ageMs: Long = 1L) =
        SelectedWorkAuthority.withdrawnWithTurn(phase, ownerHolds) || ageMs >= taskMs ||
            (phase == SelectedWorkAuthority.AWAITING_APPROVAL && ageMs >= reviewMs)

    @Test fun turnResourcesWithdrawOnlyTheExactActiveWait() {
        val resources = SelectedWorkAuthority.TurnResources()
        val events = mutableListOf<String>()
        val first = resources.attach { events.add("first") }
        resources.release(first)
        val next = resources.attach { events.add("next") }
        resources.release(first, withdraw = true)
        assertTrue(events.isEmpty())
        resources.retire()
        resources.release(next, withdraw = true)
        resources.retire()
        assertEquals(listOf("next"), events)
        assertTrue(resources.cancelled)
        val late = resources.attach { events.add("late") }
        resources.release(late, withdraw = true)
        assertEquals(listOf("next", "late"), events)
    }

    @Test fun toolWaitTimeoutReleasesItsCancellationBeforeNextResource() {
        val resources = SelectedWorkAuthority.TurnResources()
        var withdrawals = 0
        val pending = resources.attach { withdrawals++ }
        resources.release(pending, withdraw = true)
        val next = resources.attach { withdrawals++ }
        resources.release(pending, withdraw = true)
        resources.release(next)
        resources.retire()
        assertEquals(1, withdrawals)
    }

    @Test fun onlyTheReviewStepIsStillAProposal() {
        assertEquals("awaiting_approval", SelectedWorkAuthority.AWAITING_APPROVAL)
        assertTrue(SelectedWorkAuthority.proposedByTurn(SelectedWorkAuthority.AWAITING_APPROVAL))
        for (phase in livePhases) assertFalse(phase, SelectedWorkAuthority.proposedByTurn(phase))
    }

    // The defect: the wake/question this call came from is over, but the user approved the call.
    @Test fun approvedCallKeepsRunningWhenItsTurnEnds() {
        assertTrue(keeps("executing", ownerHolds = false))
        assertFalse(SelectedWorkAuthority.withdrawnWithTurn("executing", ownerHolds = false))
        // No later phase of an approved call is withdrawn with the turn either.
        for (phase in livePhases) assertFalse(phase, SelectedWorkAuthority.withdrawnWithTurn(phase, ownerHolds = false))
        // Its own deadline is still the bound, and the review window no longer applies.
        assertTrue(keeps("executing", ownerHolds = false, ageMs = reviewMs + 1))
        assertFalse(keeps("executing", ownerHolds = false, ageMs = taskMs))
    }

    // The utterance itself authorized the call (no review): same own permission, same survival.
    @Test fun callTheUtteranceAuthorizedKeepsRunningWhenItsTurnEnds() {
        // Such a call is submitted straight into "executing"; the turn gate was checked at submit.
        assertTrue(keeps("executing", ownerHolds = false))
    }

    // GUARD: an unapproved review never runs because its turn went away.
    @Test fun reviewWaitingCallIsWithdrawnWithItsTurn() {
        assertTrue(SelectedWorkAuthority.withdrawnWithTurn(SelectedWorkAuthority.AWAITING_APPROVAL, ownerHolds = false))
        assertFalse(keeps(SelectedWorkAuthority.AWAITING_APPROVAL, ownerHolds = false))
        assertTrue(expired(SelectedWorkAuthority.AWAITING_APPROVAL, ownerHolds = false))
    }

    // GUARD: while the turn still holds it and the review window is open, the proposal stands.
    @Test fun reviewWaitingCallStandsWhileItsTurnHoldsIt() {
        assertFalse(SelectedWorkAuthority.withdrawnWithTurn(SelectedWorkAuthority.AWAITING_APPROVAL, ownerHolds = true))
        assertFalse(expired(SelectedWorkAuthority.AWAITING_APPROVAL, ownerHolds = true))
        assertTrue(keeps(SelectedWorkAuthority.AWAITING_APPROVAL, ownerHolds = true))
        // The 40 s review window is the proposal's own bound, independent of the wake.
        assertTrue(expired(SelectedWorkAuthority.AWAITING_APPROVAL, ownerHolds = true, ageMs = reviewMs))
    }

    // GUARD: the user's own stop ends an approved call even while its turn is alive.
    @Test fun approvedCallStopsOnItsOwnStop() {
        assertFalse(keeps("executing", ownerHolds = true, stopped = true))
        assertFalse(keeps(SelectedWorkAuthority.AWAITING_APPROVAL, ownerHolds = true, stopped = true))
    }

    // GUARD: the call's own deadline ends it, whatever the turn says.
    @Test fun approvedCallStopsAtItsOwnDeadline() {
        assertFalse(keeps("executing", ownerHolds = true, ageMs = taskMs))
        assertFalse(keeps("executing", ownerHolds = false, ageMs = taskMs))
        assertTrue(keeps("executing", ownerHolds = false, ageMs = taskMs - 1))
        assertTrue(expired("executing", ownerHolds = true, ageMs = taskMs))
    }

    /**
     * The three call sites in `LocalAgentServer` in one lifecycle, so a change in any of them is
     * visible here: `expire`, the executor's permission and the turn's cancel closure.
     */
    @Test fun lifecycleKeepsTheApprovedWorkAndWithdrawsTheProposal() {
        data class Call(val phase: String, val ownerHolds: Boolean, val stopped: Boolean, val ageMs: Long)
        val calls = listOf(
            Call("executing", ownerHolds = false, stopped = false, ageMs = 1L),                     // approved, turn over
            Call("executing", ownerHolds = true, stopped = false, ageMs = 1L),                      // approved, turn alive
            Call(SelectedWorkAuthority.AWAITING_APPROVAL, ownerHolds = true, stopped = false, ageMs = 1L),  // proposal waiting
            Call(SelectedWorkAuthority.AWAITING_APPROVAL, ownerHolds = false, stopped = false, ageMs = 1L), // proposal, turn over
            Call("executing", ownerHolds = false, stopped = true, ageMs = 1L),                      // user's own stop
            Call("executing", ownerHolds = false, stopped = false, ageMs = taskMs)                  // own deadline
        )
        // What each call site decides for the same call.
        assertEquals(listOf(false, false, false, true, false, true),
            calls.map { expired(it.phase, it.ownerHolds, it.ageMs) })
        assertEquals(listOf(true, true, true, false, false, false),
            calls.map { keeps(it.phase, it.ownerHolds, it.stopped, it.ageMs) })
        assertEquals(listOf(false, false, false, true, false, false),
            calls.map { SelectedWorkAuthority.proposedByTurn(it.phase) && !it.ownerHolds })
    }
}
