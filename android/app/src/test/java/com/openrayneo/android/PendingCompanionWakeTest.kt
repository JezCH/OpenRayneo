// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class PendingCompanionWakeTest {
    @Test fun expiredBleCannotBeRenewedByCurrentCdm() {
        var fresh = true
        val hints = listOf(PendingCompanionWake({ fresh }, "rotated"), PendingCompanionWake({ true }, null))
        assertEquals(CurrentCompanionWake(true, "rotated"), currentCompanionWake(hints))
        fresh = false
        assertEquals(CurrentCompanionWake(true, null), currentCompanionWake(hints))
    }
    @Test fun expiredOnlyHintIsNotReachability() {
        assertEquals(CurrentCompanionWake(false, null), currentCompanionWake(listOf(PendingCompanionWake({ false }, "rotated"))))
    }
    @Test fun unavailableCheckCannotPoisonIndependentHint() {
        assertEquals(CurrentCompanionWake(true, null), currentCompanionWake(listOf(
            PendingCompanionWake({ error("temporary") }, "rotated"), PendingCompanionWake({ true }, null))))
    }
    @Test fun freshAddressAndIndependentHintRemainUsable() {
        assertEquals(CurrentCompanionWake(true, "rotated"), currentCompanionWake(listOf(
            PendingCompanionWake({ true }, null), PendingCompanionWake({ true }, "rotated"))))
    }
    @Test fun noHintsDoesNotCreateReachability() {
        assertEquals(CurrentCompanionWake(false, null), currentCompanionWake(emptyList()))
    }
}
