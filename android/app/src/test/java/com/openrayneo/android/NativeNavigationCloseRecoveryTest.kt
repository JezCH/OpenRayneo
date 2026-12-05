// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class NativeNavigationCloseRecoveryTest {
    private val active = GlassesState(link = LinkState(LinkPhase.FULL), intent = DisplayIntent.NativeNavigation)
    private fun reduce(state: GlassesState, event: GlassesEvent) = GlassesCoordinator.reduce(state, event).state
    private fun pending() = reduce(active, GlassesEvent.NativeNavigationCloseUnconfirmed)

    @Test fun unconfirmedCloseDoesNotAutomaticallyReclaim() {
        val state = pending()
        assertEquals(DisplayIntent.Idle, state.intent)
        assertEquals(DisplayOwnership.YIELDED, state.ownership)
        assertTrue(state.nativeNavigationClosePending)
        assertNotNull(state.error)
        assertEquals(state, reduce(state, GlassesEvent.ReserveNativeNavigation))
    }

    @Test fun explicitCorrelatedReselectionAllowsFreshReservation() {
        val selected = reduce(pending(), GlassesEvent.ReselectAfterNativeNavigation)
        assertEquals(DisplayOwnership.APP, selected.ownership)
        assertNull(selected.error)
        assertFalse(selected.nativeNavigationClosePending)
        assertEquals(DisplayIntent.Idle, selected.intent)
        val next = reduce(selected, GlassesEvent.ReserveNativeNavigation)
        assertEquals(DisplayIntent.NativeNavigation, next.intent)
    }

    @Test fun unrelatedExternalPageRetiresTheCloseClaim() {
        val external = reduce(pending(), GlassesEvent.ExternalPage("other page"))
        assertFalse(external.nativeNavigationClosePending)
        assertEquals(DisplayOwnership.YIELDED, reduce(external, GlassesEvent.ReselectAfterNativeNavigation).ownership)
    }

    @Test fun linkChangeAndNewFeatureRetireTheCloseClaim() {
        val lost = reduce(pending(), GlassesEvent.LinkChanged(LinkState(LinkPhase.RETRY_WAIT)))
        assertFalse(lost.nativeNavigationClosePending)
        assertEquals(DisplayOwnership.YIELDED, reduce(lost, GlassesEvent.ReselectAfterNativeNavigation).ownership)
        val other = reduce(pending(), GlassesEvent.OpenStandby)
        assertFalse(other.nativeNavigationClosePending)
        assertEquals(other, reduce(other, GlassesEvent.ReselectAfterNativeNavigation))
    }

    @Test fun matchedNormalCloseStillReleasesWithoutRecovery() {
        val state = reduce(active, GlassesEvent.ReleaseNativeNavigation)
        assertEquals(DisplayOwnership.APP, state.ownership)
        assertFalse(state.nativeNavigationClosePending)
        assertNull(state.error)
    }
}
