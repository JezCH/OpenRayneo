// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class PlaybackCaptureOwnerTest {
    @Test fun staleDeathCannotRetireReplacementEvenForSameClient() {
        val owners = PlaybackCaptureOwner<Any>()
        val client = Any()
        val old = owners.claim(client)
        assertTrue(owners.owns(old))
        assertSame(old, owners.retire())
        val fresh = owners.claim(client)
        assertSame(client, fresh.client)
        assertNotSame(old, fresh)
        if (owners.owns(old)) owners.retire()
        assertSame(fresh, owners.current)
        assertFalse(owners.owns(old))
        assertTrue(owners.owns(fresh))
        if (owners.owns(fresh)) owners.retire()
        assertNull(owners.current)
        assertFalse(owners.owns(fresh))
    }

    @Test fun failedStartAndDuplicateDeathDoNotAffectNextCapture() {
        val owners = PlaybackCaptureOwner<Any>()
        val failed = owners.claim(Any())
        assertSame(failed, owners.retire())
        assertNull(owners.retire())
        val active = owners.claim(Any())
        repeat(3) { if (owners.owns(failed)) owners.retire() }
        assertSame(active, owners.current)
        assertTrue(owners.owns(active))
        assertSame(active, owners.retire())
        assertFalse(owners.owns(active))
    }

    @Test fun secondConcurrentClaimCannotReplaceCurrentOwner() {
        val owners = PlaybackCaptureOwner<Any>()
        val active = owners.claim(Any())
        assertTrue(runCatching { owners.claim(Any()) }.isFailure)
        assertSame(active, owners.current)
    }
}
