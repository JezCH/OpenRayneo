package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class BleTransportClaimTest {
    @Test fun callbackSurvivesOrdinaryFunctionInterfaceWithoutChangingClaim() {
        var attempts = 0
        var rejected = 0
        val admission: () -> Boolean = BleTransportClaim({ ++attempts == 1 }, { rejected++ })
        assertTrue(admission())
        (admission as BleTransportClaim).onBusyNotSubmitted()
        assertFalse(admission())
        assertEquals(2, attempts)
        assertEquals(1, rejected)
    }

    @Test fun ordinaryNonRequestAdmissionHasNoRetractionCallback() {
        val admission: () -> Boolean = { true }
        assertNull((admission as? BleTransportClaim)?.onBusyNotSubmitted)
        assertTrue(admission())
    }
}
