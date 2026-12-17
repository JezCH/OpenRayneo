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

    @Test fun matchedPeerEndOfNavigationOrOverlayRetiresFeedWithoutReclaimingHud() {
        val selected = GlassesCoordinator.reduce(
            GlassesState(link = LinkState(LinkPhase.FULL)),
            GlassesEvent.SelectNavigation(navigation)).state
        for (state in listOf(selected, overlay())) {
            val page = checkNotNull(state.session)
            val stale = GlassesCoordinator.reduce(state,
                GlassesEvent.SessionSignal(page.id + 1, PageSignal.Ended("stale")))
            assertEquals(state, stale.state)
            assertTrue(stale.effects.isEmpty())
            val ended = GlassesCoordinator.reduce(state,
                GlassesEvent.SessionSignal(page.id, PageSignal.Ended("peer ended")))
            assertEquals(DisplayIntent.Idle, ended.state.intent)
            assertEquals(DisplayOwnership.YIELDED, ended.state.ownership)
            assertEquals("peer ended", ended.state.error)
            assertNull(ended.state.session)
            assertFalse(ended.state.navigation.enabled)
            assertNull(ended.state.navigation.frame)
            assertEquals(1, ended.effects.count { it == GlassesEffect.StopFollowing })
            assertFalse(ended.effects.any { it is GlassesEffect.StartPage })
        }
    }

    @Test fun externalPageAbandonsNavigationOverlayWithoutStoppingUnrelatedFeed() {
        val state = overlay()
        val yielded = GlassesCoordinator.reduce(state, GlassesEvent.ExternalPage("external prompter"))
        assertEquals(DisplayOwnership.YIELDED, yielded.state.ownership)
        assertEquals(DisplayIntent.Idle, yielded.state.intent)
        assertFalse(yielded.state.navigation.enabled)
        assertNull(yielded.state.navigation.frame)
        assertEquals(1, yielded.effects.count { it == GlassesEffect.StopFollowing })
        assertFalse(yielded.effects.any { it is GlassesEffect.StartPage })
        val repeated = GlassesCoordinator.reduce(yielded.state, GlassesEvent.ExternalPage("external prompter"))
        assertFalse(repeated.effects.contains(GlassesEffect.StopFollowing))
        val unrelated = state.copy(intent = DisplayIntent.Answer(ref, ReturnTarget.IDLE))
        val other = GlassesCoordinator.reduce(unrelated, GlassesEvent.ExternalPage("external prompter"))
        assertTrue(other.state.navigation.enabled)
        assertFalse(other.effects.contains(GlassesEffect.StopFollowing))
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

    @Test fun linkLossDuringNavigationAnswerOverlayResumesNavigationWithoutReopeningStaleAnswer() {
        val state = overlay()
        val lost = GlassesCoordinator.reduce(state, GlassesEvent.LinkChanged(LinkState(LinkPhase.CONNECTING)))
        assertEquals(DisplayIntent.Navigation, lost.state.intent)
        assertEquals(DisplayOwnership.APP, lost.state.ownership)
        assertNull(lost.state.session)
        assertTrue(lost.state.navigation.enabled)
        assertFalse(lost.effects.any { it is GlassesEffect.StartPage })
        val reconnected = GlassesCoordinator.reduce(lost.state, GlassesEvent.LinkChanged(LinkState(LinkPhase.FULL)))
        assertEquals(DisplayIntent.Navigation, reconnected.state.intent)
        assertEquals(PageMode.NAVIGATION, reconnected.state.session?.mode)
        assertEquals("current direction", reconnected.state.session?.content?.primary)
        assertTrue(reconnected.effects.any { it is GlassesEffect.StartPage })
    }

    @Test fun linkLossDuringUnrelatedAnswerOverlayDoesNotResumeNavigation() {
        val base = GlassesCoordinator.reduce(
            GlassesState(link = LinkState(LinkPhase.FULL)),
            GlassesEvent.RevealAnswer(content)).state
        assertEquals(DisplayIntent.Answer(ref, ReturnTarget.IDLE), base.intent)
        val lost = GlassesCoordinator.reduce(base, GlassesEvent.LinkChanged(LinkState(LinkPhase.CONNECTING)))
        assertEquals(DisplayIntent.Idle, lost.state.intent)
        assertFalse(lost.state.navigation.enabled)
        val reconnected = GlassesCoordinator.reduce(lost.state, GlassesEvent.LinkChanged(LinkState(LinkPhase.FULL)))
        assertEquals(DisplayIntent.Idle, reconnected.state.intent)
        assertNull(reconnected.state.session)
        assertFalse(reconnected.effects.any { it is GlassesEffect.StartPage })
    }
}
