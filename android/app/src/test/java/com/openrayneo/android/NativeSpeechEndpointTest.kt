// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android
import org.junit.Assert.*
import org.junit.Test

class NativeSpeechEndpointTest {
    @Test fun streamingBlankEndpointWaitsWhileSpeechIsActive() {
        assertFalse(NativeSpeechEndpoint.streamBoundary(true, true, 3L * 16_000))
        assertTrue(NativeSpeechEndpoint.streamBoundary(true, false, 3L * 16_000))
        assertFalse(NativeSpeechEndpoint.streamBoundary(false, false, 3L * 16_000))
    }
    @Test fun streamingSpeechGuardPreservesModelLengthLimit() {
        assertFalse(NativeSpeechEndpoint.streamBoundary(true, true, 15L * 16_000 - 1))
        assertTrue(NativeSpeechEndpoint.streamBoundary(true, true, 15L * 16_000))
        assertFalse(NativeSpeechEndpoint.streamBoundary(false, true, 15L * 16_000))
    }
    @Test fun forcedSentenceFinalDuringSpeechDoesNotDispatch() {
        val d = NativeSpeechEndpoint.decide(14000,1000,13000,false,0,true,2000,15000)
        assertEquals(61000L,d.readyAt); assertFalse(d.expired)
    }
    @Test fun quietAndFinalHoldBothMustFinish() {
        assertEquals(15000L,NativeSpeechEndpoint.decide(14000,1000,13800,false,0,false,13800,15000).readyAt)
        assertEquals(15100L,NativeSpeechEndpoint.decide(14000,1000,14000,false,0,false,14000,0).readyAt)
    }
    @Test fun unresolvedInterimFailsClosed() {
        val d=NativeSpeechEndpoint.decide(22000,1000,14000,true,14000,false,13000,0)
        assertEquals(22000L,d.readyAt); assertTrue(d.expired)
    }
    @Test fun continuousSpeechCannotExtendBatchForever() {
        assertTrue(NativeSpeechEndpoint.decide(61000,1000,60000,false,0,true,60000,0).expired)
    }
}
