// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android
import org.junit.Assert.*
import org.junit.Test

class NativeSpeechEndpointTest {
    @Test fun forcedSentenceFinalDuringSpeechDoesNotDispatch() {
        val d = NativeSpeechEndpoint.decide(14000,1000,13000,false,0,true,2000,15000)
        assertEquals(61000L,d.readyAt); assertFalse(d.expired)
    }
    @Test fun quietAndFinalHoldBothMustFinish() {
        assertEquals(15000L,NativeSpeechEndpoint.decide(14000,1000,13800,false,0,false,13800,15000).readyAt)
        assertEquals(15100L,NativeSpeechEndpoint.decide(14000,1000,14000,false,0,false,14000,0).readyAt)
    }
    @Test fun explicitContinuationCueGetsBoundedThinkingPause() {
        assertTrue(NativeSpeechEndpoint.hasContinuationCue("내일 일정 확인하고 그리고…"))
        assertTrue(NativeSpeechEndpoint.hasContinuationCue("음."))
        assertFalse(NativeSpeechEndpoint.hasContinuationCue("내일 일정 알려줘"))
        assertFalse(NativeSpeechEndpoint.hasContinuationCue("한국어"))
        assertFalse(NativeSpeechEndpoint.hasContinuationCue("그리고?"))
        val waiting = NativeSpeechEndpoint.decide(14000,1000,14000,false,0,false,14000,0,continuationCue = true)
        assertEquals(17500L, waiting.readyAt)
        assertFalse(waiting.expired)
        assertEquals(17100L, NativeSpeechEndpoint.decide(16000,1000,16000,false,0,false,16000,0).readyAt)
        assertEquals(61000L, NativeSpeechEndpoint.decide(60000,1000,59900,false,0,false,59900,0,continuationCue = true).readyAt)
        assertTrue(NativeSpeechEndpoint.decide(61000,1000,60000,false,0,true,60000,0,continuationCue = true).expired)
    }
    @Test fun actualQuietAvoidsRestartingHoldAtLateFinal() {
        assertEquals(14000L, NativeSpeechEndpoint.decide(14000,1000,14000,false,0,false,14000,0,verifiedQuietMs=1100).readyAt)
        assertEquals(14300L, NativeSpeechEndpoint.decide(14000,1000,14000,false,0,false,14000,0,verifiedQuietMs=800).readyAt)
        assertEquals(15100L, NativeSpeechEndpoint.decide(14000,1000,14000,false,0,false,14000,0).readyAt)
        assertEquals(17500L, NativeSpeechEndpoint.decide(14000,1000,14000,false,0,false,14000,0,continuationCue=true,verifiedQuietMs=1100).readyAt)
        assertEquals(16000L, NativeSpeechEndpoint.decide(14000,1000,14000,false,0,false,14000,16000,verifiedQuietMs=1100).readyAt)
        assertEquals(61000L, NativeSpeechEndpoint.decide(14000,1000,14000,false,0,true,14000,0,verifiedQuietMs=1100).readyAt)
        assertEquals(61000L, NativeSpeechEndpoint.decide(14000,1000,14000,false,0,false,14000,0,attributionPending=true,verifiedQuietMs=1100).readyAt)
    }
    @Test fun quietEvidenceUsesOnlyProcessedRealFramesAndCurrentFinal() {
        val evidence = NativeSpeechEndpoint.QuietEvidence(16000, 48000)
        assertEquals(1100L, evidence.confirmedMillis(48000, 8000, 32000))
        assertEquals(0L, evidence.confirmedMillis(24000, 8000, 32000))
        assertEquals(1000L, evidence.confirmedMillis(32000, 8000, 32000))
        assertEquals(0L, evidence.confirmedMillis(48000, 32000, 40000))
        assertEquals(0L, NativeSpeechEndpoint.QuietEvidence(0, 48000).confirmedMillis(48000,0,32000))
        assertEquals(1100L, NativeSpeechEndpoint.QuietEvidence(0, 48000).confirmedMillis(48000,null,null))
    }
    @Test fun laterVadSegmentCannotAccelerateAnEarlierFinal() {
        val following = NativeSpeechEndpoint.QuietEvidence(32_000L, 64_000L)
        assertEquals(0L, following.confirmedMillis(64_000L, 8_000L, 16_000L))
        assertEquals(1100L, following.confirmedMillis(64_000L, 24_000L, 32_000L))
        assertEquals(0L, following.confirmedMillis(64_000L, null, null))
        assertEquals(1100L, NativeSpeechEndpoint.QuietEvidence(0L, 64_000L).confirmedMillis(64_000L, null, null))
    }
    @Test fun currentFinalPermitsOnlyMillisecondRoundingOfVoiceEnd() {
        assertEquals(1100L, NativeSpeechEndpoint.QuietEvidence(16_030L, 48_000L).confirmedMillis(48_000L, 8_000L, 16_000L))
        assertEquals(0L, NativeSpeechEndpoint.QuietEvidence(16_031L, 48_000L).confirmedMillis(48_000L, 8_000L, 16_000L))
        assertEquals(0L, NativeSpeechEndpoint.QuietEvidence(16_000L, 48_000L).confirmedMillis(48_000L, 8_000L, null))
        assertEquals(0L, NativeSpeechEndpoint.QuietEvidence(16_000L, 48_000L).confirmedMillis(48_000L, null, 16_000L))
        assertEquals(0L, NativeSpeechEndpoint.QuietEvidence(16_000L, 48_000L).confirmedMillis(48_000L, 18_000L, 16_000L))
    }
    @Test fun unresolvedInterimFailsClosed() {
        val d=NativeSpeechEndpoint.decide(22000,1000,14000,true,14000,false,13000,0)
        assertEquals(22000L,d.readyAt); assertTrue(d.expired)
    }
    @Test fun continuousSpeechCannotExtendBatchForever() {
        assertTrue(NativeSpeechEndpoint.decide(61000,1000,60000,false,0,true,60000,0).expired)
    }
}
