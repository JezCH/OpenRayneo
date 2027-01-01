// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class RecoveryAclHintStateTest {
    @Test fun matchedTerminalInvalidatesOldEpochWithoutStoreLookup() {
        val state = RecoveryAclHintState()
        val old = state.observeConnected("AA:BB:CC:DD:EE:FF")
        assertTrue(state.matches("aa:bb:cc:dd:ee:ff"))
        assertTrue(state.current(old))
        state.clear()
        assertFalse(state.current(old))
        assertFalse(state.matches("AA:BB:CC:DD:EE:FF"))
    }
    @Test fun unrelatedPeerCannotRetireCurrentHint() {
        val state = RecoveryAclHintState()
        val old = state.observeConnected("AA:BB:CC:DD:EE:FF")
        if (state.matches("11:22:33:44:55:66")) state.clear()
        assertTrue(state.current(old))
    }
    @Test fun repeatedConnectedForSamePeerDoesNotInventNewEpoch() {
        val state = RecoveryAclHintState()
        val first = state.observeConnected("AA:BB:CC:DD:EE:FF")
        assertEquals(first, state.observeConnected("aa:bb:cc:dd:ee:ff"))
    }
    @Test fun freshConnectedAfterTerminalDoesNotReviveOldEpoch() {
        val state = RecoveryAclHintState()
        val old = state.observeConnected("AA:BB:CC:DD:EE:FF")
        state.clear()
        val fresh = state.observeConnected("AA:BB:CC:DD:EE:FF")
        assertNotEquals(old, fresh)
        assertFalse(state.current(old))
        assertTrue(state.current(fresh))
    }
    @Test fun forcedResetAndDifferentPeerRetireOldEvidence() {
        val state = RecoveryAclHintState()
        val first = state.observeConnected("AA:BB:CC:DD:EE:FF")
        state.clear(forceNewEpoch = true)
        assertFalse(state.current(first))
        val second = state.observeConnected("AA:BB:CC:DD:EE:FF")
        val third = state.observeConnected("11:22:33:44:55:66")
        assertFalse(state.current(second))
        assertTrue(state.current(third))
    }
}
