// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test
import com.openrayneo.android.NavigationVoicePolicy.RecoveryDecision

class NavigationRecoveryPolicyTest {
    private fun decide(valid: Boolean = true, expired: Boolean = false, active: Boolean = false,
                       retry: Boolean = false, blocked: Boolean = false) =
        NavigationVoicePolicy.recoveryDecision(valid, expired, active, retry, blocked)

    @Test fun repeatedVoiceRoundsAndResponseFailureKeepRoutePending() {
        repeat(3) { assertEquals(RecoveryDecision.WAIT, decide(blocked = true)) }
        assertEquals(RecoveryDecision.PREPARE, decide())
    }

    @Test fun startFailureRequiresExplicitRetryWithoutDiscardingCourse() {
        assertEquals(RecoveryDecision.WAIT, decide(retry = true))
        assertEquals(RecoveryDecision.WAIT, decide(retry = true, blocked = true))
        assertEquals(RecoveryDecision.PREPARE, decide(retry = false))
    }

    @Test fun bluetoothAndServiceReadinessAreWaitsNotTerminalEvents() {
        assertEquals(RecoveryDecision.WAIT, decide(blocked = true))
        assertEquals(RecoveryDecision.PREPARE, decide())
    }

    @Test fun detachedConfirmedDeviationWaitsForVoiceDrainThenReusesExistingBudget() {
        assertTrue(NavigationVoicePolicy.canRerouteDetached(true, false, 1, true, true))
        assertEquals(RecoveryDecision.WAIT, decide(blocked = true))
        assertEquals(RecoveryDecision.PREPARE, decide())
        assertFalse(NavigationVoicePolicy.canRerouteDetached(true, false, 0, true, true))
    }

    @Test fun detachedRerouteNeverUsesUnknownLocationArrivalOrChangedDestination() {
        assertFalse(NavigationVoicePolicy.canRerouteDetached(false, false, 1, true, true))
        assertFalse(NavigationVoicePolicy.canRerouteDetached(true, true, 1, true, true))
        assertFalse(NavigationVoicePolicy.canRerouteDetached(true, false, 1, false, true))
        assertFalse(NavigationVoicePolicy.canRerouteDetached(true, false, 1, true, false))
        assertEquals(RecoveryDecision.CANCEL, decide(expired = true, blocked = true))
    }

    @Test fun confirmedDeviationWithoutRerouteConsentArrivalOrUserStopCancelsPendingRecovery() {
        assertEquals(RecoveryDecision.CANCEL, decide(valid = false, blocked = true))
        assertEquals(RecoveryDecision.CANCEL, decide(valid = false, retry = true))
        assertEquals(RecoveryDecision.CANCEL, decide(valid = false, active = true))
    }

    @Test fun expiredDormantRecoveryDoesNotKillActiveGuidance() {
        assertEquals(RecoveryDecision.CANCEL, decide(expired = true, blocked = true))
        assertEquals(RecoveryDecision.WAIT, decide(expired = true, active = true))
    }

    @Test fun rerouteAdoptsOnlySameAcceptedDestinationAndPreservesDeadlineAndConsent() {
        val end = NaverWalkingCourse.Point(37.01, 127.0)
        val otherEnd = NaverWalkingCourse.Point(37.02, 127.0)
        fun course(start: Double, destination: NaverWalkingCourse.Point = end,
                   provider: String = "kakao", expiry: Long? = null) =
            OfflineWalkingRoute.Route(NaverWalkingCourse.Course(listOf(
                NaverWalkingCourse.Point(start, 127.0), destination)), emptyList(),
                null, null, provider, destination, expiry)
        var originalConsent = true
        var replacementConsent = true
        val old = course(37.0)
        val plan = OfflineNativeRoute.RecoveryPlan(old, checkNotNull(OfflineNativeRoute.verifiedWire()),
            "원래 목적지", "원래 HUD", 1) { originalConsent }
        val replacement = course(37.005, expiry = 8000L)
        val next = plan.afterReroute(replacement) { replacementConsent }
        assertSame(replacement, next.course)
        assertEquals(plan.destination, next.destination)
        assertEquals(plan.displayDestination, next.displayDestination)
        assertEquals(0, next.rerouteBudget)
        assertEquals(8000L, next.boundedDeadline(9000L))
        assertEquals(7000L, next.boundedDeadline(7000L))
        assertTrue(next.settingsCurrent())
        assertTrue(runCatching { next.afterReroute(replacement) { true } }.isFailure)
        assertTrue(runCatching { plan.afterReroute(course(37.005, otherEnd)) { true } }.isFailure)
        assertTrue(runCatching { plan.afterReroute(course(37.005, provider = "brouter")) { true } }.isFailure)
        replacementConsent = false
        assertFalse(next.settingsCurrent())
        replacementConsent = true
        originalConsent = false
        assertFalse(next.settingsCurrent())
        assertTrue(runCatching { plan.afterReroute(replacement) { true } }.isFailure)
    }

    @Test fun inFlightRecoveryCalculationBelongsToExactJourneyNotLinkEpoch() {
        val accepted = Any()
        val replacement = Any()
        assertTrue(NavigationVoicePolicy.ownsRecoveryCalculation(accepted, accepted))
        // Automatic link reset and voice drain keep the same owner, but do
        // not permit a second calculation or a premature HUD START.
        repeat(2) {
            assertTrue(NavigationVoicePolicy.ownsRecoveryCalculation(accepted, accepted))
            assertEquals(RecoveryDecision.WAIT, decide(blocked = true))
        }
        // User stop or explicit replacement fences a delayed provider result.
        assertFalse(NavigationVoicePolicy.ownsRecoveryCalculation(accepted, null))
        assertFalse(NavigationVoicePolicy.ownsRecoveryCalculation(accepted, replacement))
        assertFalse(NavigationVoicePolicy.ownsRecoveryCalculation(null, null))
        assertEquals(RecoveryDecision.CANCEL, decide(expired = true, blocked = true))
    }

    @Test fun freshDisplayNeedsExactSuccessfulWriteAndMeasuredObservation() {
        val observed = 1000L
        val expires = observed + NativePhoneGuidance.VALID_FOR_MS
        assertFalse(NavigationVoicePolicy.freshRecoveryDisplay(1100, observed, false, true))
        assertFalse(NavigationVoicePolicy.freshRecoveryDisplay(1100, observed, true, false))
        assertFalse(NavigationVoicePolicy.freshRecoveryDisplay(999, observed, true, true))
        assertFalse(NavigationVoicePolicy.freshRecoveryDisplay(expires, observed, true, true))
        assertTrue(NavigationVoicePolicy.freshRecoveryDisplay(expires - 1, observed, true, true))
    }
}
