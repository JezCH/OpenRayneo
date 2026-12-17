// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class NavigationHudFailureTest {
    private val ref = AnswerRef(AnswerSource.MOBILE_AGENT, 7L)
    private val content = AnswerContent(ref, "question", "answer")
    private val navigation = NavigationState(true, "selected-route", "current direction")

    private fun overlay(): GlassesState {
        val selected = GlassesCoordinator.reduce(
            GlassesState(link = LinkState(LinkPhase.FULL)),
            GlassesEvent.SelectNavigation(navigation)).state
        val oldPage = checkNotNull(selected.session)
        val switching = GlassesCoordinator.reduce(selected, GlassesEvent.RevealAnswer(content)).state
        assertEquals(PagePhase.CLOSING, switching.session?.phase)
        return GlassesCoordinator.reduce(switching,
            GlassesEvent.SessionSignal(oldPage.id, PageSignal.Closed())).state.also {
            assertEquals(DisplayIntent.Answer(ref, ReturnTarget.NAVIGATION), it.intent)
            assertEquals(PageMode.PROMPT, it.session?.mode)
        }
    }

    @Test fun answerPageFailureRetiresTheNavigationFeedBeforeClosing() {
        val state = overlay()
        val page = checkNotNull(state.session)
        val failed = GlassesCoordinator.reduce(state,
            GlassesEvent.SessionSignal(page.id, PageSignal.Failed("display failed")))
        assertEquals(DisplayIntent.Idle, failed.state.intent)
        assertFalse(failed.state.navigation.enabled)
        assertNull(failed.state.navigation.frame)
        assertEquals(1, failed.effects.count { it == GlassesEffect.StopFollowing })
        assertEquals(PagePhase.CLOSING, failed.state.session?.phase)
        assertTrue(failed.state.session?.failureCloseRequiresPeer == true)
        assertEquals("display failed", failed.state.error)
        assertTrue(failed.effects.any { it is GlassesEffect.ClosePage })
        val closed = GlassesCoordinator.reduce(failed.state,
            GlassesEvent.SessionSignal(page.id, PageSignal.Closed(peerConfirmed = true)))
        assertNull(closed.state.session)
        assertNull(closed.state.error)
        assertFalse(closed.state.navigation.enabled)
        assertFalse(closed.effects.any { it is GlassesEffect.StartPage })
        assertFalse(closed.effects.contains(GlassesEffect.StopFollowing))
    }

    @Test fun failedNavigationCloseDuringAnswerSwitchStopsFeedAndYields() {
        val selected = GlassesCoordinator.reduce(
            GlassesState(link = LinkState(LinkPhase.FULL)),
            GlassesEvent.SelectNavigation(navigation)).state
        val switching = GlassesCoordinator.reduce(selected, GlassesEvent.RevealAnswer(content)).state
        val id = checkNotNull(switching.session).id
        val failed = GlassesCoordinator.reduce(switching,
            GlassesEvent.SessionSignal(id, PageSignal.Closed(error = "close failed")))
        assertEquals(DisplayOwnership.YIELDED, failed.state.ownership)
        assertEquals(DisplayIntent.Idle, failed.state.intent)
        assertFalse(failed.state.navigation.enabled)
        assertTrue(failed.effects.contains(GlassesEffect.StopFollowing))
        assertFalse(failed.effects.any { it is GlassesEffect.StartPage })
    }

    @Test fun timeoutReturningFromAnswerDoesNotLeaveOrphanNavigation() {
        val state = overlay()
        val switching = GlassesCoordinator.reduce(state, GlassesEvent.DismissAnswer).state
        val id = checkNotNull(switching.session).id
        val failed = GlassesCoordinator.reduce(switching, GlassesEvent.CloseTimedOut(id))
        assertEquals(DisplayOwnership.YIELDED, failed.state.ownership)
        assertFalse(failed.state.navigation.enabled)
        assertNull(failed.state.navigation.frame)
        assertTrue(failed.effects.contains(GlassesEffect.StopFollowing))
        assertFalse(failed.effects.any { it is GlassesEffect.StartPage })
    }

    @Test fun normalAnswerStillReturnsToTheSelectedFeed() {
        val state = overlay()
        val page = checkNotNull(state.session)
        val written = GlassesCoordinator.reduce(state,
            GlassesEvent.SessionSignal(page.id, PageSignal.Written(page.content)))
        assertTrue(written.state.navigation.enabled)
        assertTrue(written.effects.any { it is GlassesEffect.ScheduleRestore })
        assertFalse(written.effects.contains(GlassesEffect.StopFollowing))
        val switching = GlassesCoordinator.reduce(written.state, GlassesEvent.DismissAnswer).state
        val closed = GlassesCoordinator.reduce(switching,
            GlassesEvent.SessionSignal(page.id, PageSignal.Closed()))
        assertEquals(DisplayIntent.Navigation, closed.state.intent)
        assertEquals(PageMode.NAVIGATION, closed.state.session?.mode)
        assertEquals(navigation, closed.state.navigation)
    }

    @Test fun staleFailureCannotStopCurrentFeedAndUnrelatedFailureDoesNotStopIt() {
        val state = overlay()
        val page = checkNotNull(state.session)
        val stale = GlassesCoordinator.reduce(state,
            GlassesEvent.SessionSignal(page.id + 1, PageSignal.Failed("stale")))
        assertEquals(state, stale.state)
        assertTrue(stale.effects.isEmpty())
        val unrelated = state.copy(intent = DisplayIntent.Answer(ref, ReturnTarget.IDLE))
        val failed = GlassesCoordinator.reduce(unrelated,
            GlassesEvent.SessionSignal(page.id, PageSignal.Failed("unrelated")))
        assertTrue(failed.state.navigation.enabled)
        assertFalse(failed.effects.contains(GlassesEffect.StopFollowing))
    }
}
