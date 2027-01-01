// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test
import com.openrayneo.android.CompanionRecoveryAccess.AssociationAdmission

class CompanionRecoveryAdmissionTest {
    private val watch = CompanionPresenceAdapter.Watch(7, "01:02:03:04:05:06", 1)
    private val associated = CompanionPresenceAdapter.Association(7, watch.address)

    @Test fun explicitMissingWatchDoesNotQueryAssociation() {
        var queries = 0
        val result = CompanionRecoveryAccess.recoveryAdmission({ null }) { queries++; associated }
        assertEquals(AssociationAdmission.REVOKED, result)
        assertEquals(0, queries)
    }

    @Test fun failedSavedTargetReadIsUnknownAndDoesNotQueryAssociation() {
        var queries = 0
        val result = CompanionRecoveryAccess.recoveryAdmission({
            throw IllegalStateException("temporary encrypted store read failure")
        }) { queries++; associated }
        assertEquals(AssociationAdmission.UNKNOWN, result)
        assertEquals(0, queries)
    }

    @Test fun associationExceptionIsNotAConfirmedAbsence() {
        val result = CompanionRecoveryAccess.recoveryAdmission({ watch }) {
            throw SecurityException("temporary CDM lookup failure")
        }
        assertEquals(AssociationAdmission.UNKNOWN, result)
    }

    @Test fun successfulLookupOfMissingAssociationIsRevoked() {
        assertEquals(AssociationAdmission.REVOKED,
            CompanionRecoveryAccess.recoveryAdmission({ watch }) { null })
    }

    @Test fun freshSuccessfulLookupRecoversAfterFailureWithoutCachingOldGrant() {
        var available = false
        val lookup: (CompanionPresenceAdapter.Watch) -> CompanionPresenceAdapter.Association? = {
            assertEquals(watch, it)
            if (!available) throw IllegalStateException("temporary CDM lookup failure")
            associated
        }
        assertEquals(AssociationAdmission.UNKNOWN, CompanionRecoveryAccess.recoveryAdmission({ watch }, lookup))
        available = true
        assertEquals(AssociationAdmission.CURRENT, CompanionRecoveryAccess.recoveryAdmission({ watch }, lookup))
        available = false
        assertEquals(AssociationAdmission.UNKNOWN, CompanionRecoveryAccess.recoveryAdmission({ watch }, lookup))
    }
}
