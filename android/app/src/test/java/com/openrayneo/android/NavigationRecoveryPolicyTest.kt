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
