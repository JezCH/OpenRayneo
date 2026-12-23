// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the per-lane segment identity (NativeCaptionSegments) and the wire
 * lifecycle of NativeCaptionPresentation. JVM-only; no firmware proof. */
class NativeCaptionSegmentLifecycleTest {
    private fun content(seg: NativeCaptionSegment, text: String = "hello", answer: String? = "안녕",
                        final: Boolean = true) =
        PageContent("k", text, answer, final, captionSegment = seg)

    @Test fun verifiedSegmentLayoutDistinguishesUnknownPeerFromExplicitUnsupported() {
        val key = "small.aisubtitle.segment"
        assertTrue(NativeCaptionLayout.supportsVerifiedSegments("1.0.7.15", null))
        assertTrue(NativeCaptionLayout.supportsVerifiedSegments("1.0.7.15", mapOf(key to "1.3.0.0")))
        assertTrue(NativeCaptionLayout.supportsVerifiedSegments("1.0.7.15", mapOf(key to "1.0.0.0")))
        assertFalse(NativeCaptionLayout.supportsVerifiedSegments("1.0.7.15", emptyMap()))
        assertFalse(NativeCaptionLayout.supportsVerifiedSegments("1.0.7.15", mapOf("app.aisubtitle.segment" to "1.0.0.1")))
        assertFalse(NativeCaptionLayout.supportsVerifiedSegments("1.0.7.15", mapOf(key to "0.999.999.999")))
        assertFalse(NativeCaptionLayout.supportsVerifiedSegments("1.0.7.15", mapOf(key to "1.4")))
        assertFalse(NativeCaptionLayout.supportsVerifiedSegments("1.0.7.16", mapOf(key to "1.4.0.0")))
        assertFalse(NativeCaptionLayout.supportsVerifiedSegments(null, mapOf(key to "1.4.0.0")))
        assertEquals(NativeCaptionLayout.TRANSCRIPT, NativeCaptionLayout.choose(true,
            NativeCaptionLayout.supportsVerifiedSegments("1.0.7.15", emptyMap())))
        assertEquals(NativeCaptionLayout.TRANSLATION, NativeCaptionLayout.choose(false,
            NativeCaptionLayout.supportsVerifiedSegments("1.0.7.15", emptyMap())))
    }

    @Test fun failedCapabilityQueryDoesNotReenableSegmentedCaptionFallback() {
        val ledger = InitializationLedger()
        val key = "small.aisubtitle.segment"
        ledger.beginCapabilityGeneration(7)
        fun supported(): Boolean {
            val peer = ledger.capabilityEvidence()
            return NativeCaptionLayout.supportsVerifiedSegments("1.0.7.15", peer.peerCapabilities,
                peer.latestPeer?.result?.let { it != "OK" } == true)
        }
        assertTrue(supported())
        ledger.observePeerCapability(7, 3, PeerCapabilityObservation(null, emptyMap(), "BLE"))
        assertFalse(supported())
        for (result in listOf("TEMP_UNAVAILABLE", "UNSUPPORTED_TYPE", "INVALID_REQUEST", "INTERNAL_ERROR")) {
            ledger.observePeerCapability(7, 2, PeerCapabilityObservation(result, emptyMap(), "SPP"))
            assertFalse(supported())
        }
        ledger.observePeerCapability(7, 3, PeerCapabilityObservation(null, mapOf(key to "1.3.0.0"), "SPP"))
        assertTrue(supported())
        ledger.beginCapabilityGeneration(8)
        assertTrue(supported())
    }

    @Test fun lanesKeepIndependentOpenSegmentsAndIds() {
        val segments = NativeCaptionSegments()
        val a = segments.partial(1)
        val b = segments.partial(2)
        assertEquals(a, segments.partial(1))
        assertEquals(b, segments.partial(2))
        assertNotEquals(a.id, b.id)
        assertEquals(1, a.channel)
        assertEquals(2, b.channel)
    }

    @Test fun finalClosesOnlyItsLaneAndDeduplicatesByAsrId() {
        val segments = NativeCaptionSegments()
        val a = segments.partial(1)
        val b = segments.partial(2)
        assertEquals(a, segments.final(1, "task:0"))
        assertNull(segments.final(1, "task:0"))
        // Same opaque id on the other lane is a different final.
        assertEquals(b, segments.final(2, "task:0"))
        val next = segments.partial(1)
        assertTrue(next.id > b.id)
    }

    @Test fun blankAsrIdIsNeverDeduplicated() {
        val segments = NativeCaptionSegments()
        val first = segments.final(1, "")
        val second = segments.final(1, "")
        assertNotNull(first)
        assertNotNull(second)
        assertNotEquals(first, second)
    }

    @Test fun completedHistoryIsBoundedTo128() {
        val segments = NativeCaptionSegments()
        for (i in 0..128) assertNotNull(segments.final(1, "i$i"))
        assertNull(segments.final(1, "i128"))
        assertNull(segments.final(1, "i1"))
        // The oldest entry was evicted, so it is admitted again.
        assertNotNull(segments.final(1, "i0"))
    }

    @Test fun retireRoundKeepsIdsAndResetSessionRestartsThem() {
        val segments = NativeCaptionSegments()
        val a = segments.partial(1)
        segments.final(1, "t:0")
        segments.retireRound()
        val b = segments.partial(1)
        assertTrue(b.id > a.id)
        // Completed ids are forgotten by a round retire.
        assertNotNull(segments.final(1, "t:0"))
        segments.resetSession()
        assertEquals(1L, segments.partial(2).id)
    }

    @Test fun onlyChannels1And2AreAccepted() {
        val segments = NativeCaptionSegments()
        assertTrue(runCatching { segments.partial(0) }.isFailure)
        assertTrue(runCatching { segments.partial(3) }.isFailure)
        assertTrue(runCatching { segments.final(3, "x") }.isFailure)
    }

    @Test fun layoutFinalRequiresTranslationOnlyWhenTranslating() {
        val seg = NativeCaptionSegment(1, 1)
        val translation = NativeCaptionLayout.MULTI_BILINGUAL
        assertTrue(translation.isFinal(content(seg)))
        assertFalse(translation.isFinal(content(seg, answer = "")))
        assertFalse(translation.isFinal(content(seg, answer = null)))
        assertFalse(translation.isFinal(content(seg, text = " ")))
        assertFalse(translation.isFinal(content(seg, final = false)))
        val transcript = NativeCaptionLayout.MULTI_TRANSCRIPT
        assertTrue(transcript.isFinal(content(seg, answer = null)))
        assertFalse(transcript.isFinal(content(seg, text = "", answer = null)))
    }

    @Test fun segmentRequiresSyncedSegmentedLayoutAndValidSegment() {
        val seg = NativeCaptionSegment(1, 1)
        val fresh = NativeCaptionPresentation()
        assertTrue(runCatching { fresh.segmentResult("sid", content(seg)) }.isFailure)
        val p = NativeCaptionPresentation()
        p.syncRequest("sid", NativeCaptionLayout.TRANSCRIPT)
        p.syncWritten(NativeCaptionLayout.TRANSCRIPT)
        assertTrue(runCatching { p.segmentResult("sid", content(seg)) }.isFailure)
        val q = NativeCaptionPresentation()
        q.syncRequest("sid", NativeCaptionLayout.MULTI_BILINGUAL)
        q.syncWritten(NativeCaptionLayout.MULTI_BILINGUAL)
        assertTrue(runCatching { q.segmentResult("sid", PageContent("k", "t", "a")) }.isFailure)
        assertTrue(runCatching { q.segmentResult("sid", content(NativeCaptionSegment(1, 3))) }.isFailure)
    }

    @Test fun syncTracksRevisionAndWrittenLayout() {
        val p = NativeCaptionPresentation()
        assertFalse(p.needsSync(NativeCaptionLayout.TRANSCRIPT))
        assertTrue(p.needsSync(NativeCaptionLayout.MULTI_TRANSCRIPT))
        val first = p.syncRequest("sid", NativeCaptionLayout.MULTI_BILINGUAL)
        assertEquals(1, first.getJSONObject("settings").getInt("mode_revision"))
        // Unwritten request is not proof the peer holds the layout.
        assertTrue(p.needsSync(NativeCaptionLayout.MULTI_BILINGUAL))
        p.syncWritten(NativeCaptionLayout.MULTI_BILINGUAL)
        assertFalse(p.needsSync(NativeCaptionLayout.MULTI_BILINGUAL))
        assertTrue(p.needsSync(NativeCaptionLayout.MULTI_CLASSIC))
        val second = p.syncRequest("sid", NativeCaptionLayout.MULTI_CLASSIC)
        assertEquals(2, second.getJSONObject("settings").getInt("mode_revision"))
        assertEquals("multi_classic", second.getJSONObject("settings").getString("mode"))
    }

    @Test fun wireIdsFollowAdmissionOrderAndLabelsFollowChannel() {
        val p = NativeCaptionPresentation()
        val layout = NativeCaptionLayout.MULTI_BILINGUAL
        p.syncRequest("sid", layout); p.syncWritten(layout)
        val a = NativeCaptionSegment(10, 1)
        val b = NativeCaptionSegment(11, 2)
        val ra = p.segmentResult("sid", content(a, final = false))!!
        val rb = p.segmentResult("sid", content(b, final = false))!!
        assertEquals(1, ra.getJSONObject("content").getInt("segment_id"))
        assertEquals(2, rb.getJSONObject("content").getInt("segment_id"))
        assertEquals(1, ra.getJSONObject("content").getInt("label"))
        assertEquals(0, rb.getJSONObject("content").getInt("label"))
        assertEquals(0, ra.getInt("status"))
        assertEquals(1, ra.getInt("mode_revision"))
        assertEquals(1, p.segmentResult("sid", content(a, final = false))!!
            .getJSONObject("content").getInt("segment_id"))
    }

    @Test fun finalSegmentIsNotResentButPartialIsNot() {
        val p = NativeCaptionPresentation()
        val layout = NativeCaptionLayout.MULTI_BILINGUAL
        p.syncRequest("sid", layout); p.syncWritten(layout)
        val seg = NativeCaptionSegment(1, 1)
        val partial = content(seg, final = false)
        p.segmentResult("sid", partial)
        p.segmentWritten(partial)
        assertNotNull(p.segmentResult("sid", partial))
        val done = content(seg)
        assertEquals(1, p.segmentResult("sid", done)!!.getInt("status"))
        p.segmentWritten(done)
        assertNull(p.segmentResult("sid", done))
    }

    @Test fun transcriptLayoutSendsEmptyTranslation() {
        val p = NativeCaptionPresentation()
        val layout = NativeCaptionLayout.MULTI_TRANSCRIPT
        p.syncRequest("sid", layout); p.syncWritten(layout)
        val r = p.segmentResult("sid", content(NativeCaptionSegment(1, 1), answer = "ignored"))!!
        assertEquals(3, r.getInt("mode"))
        assertEquals(1, r.getInt("display_mode"))
        assertEquals("", r.getJSONObject("content").getString("target_translation"))
    }

    @Test fun resyncAndPauseDropEntriesButNeverReuseWireIds() {
        val p = NativeCaptionPresentation()
        val layout = NativeCaptionLayout.MULTI_BILINGUAL
        p.syncRequest("sid", layout); p.syncWritten(layout)
        val seg = NativeCaptionSegment(1, 1)
        val done = content(seg)
        p.segmentResult("sid", done)
        p.segmentWritten(done)
        assertNull(p.segmentResult("sid", done))
        p.pause()
        assertTrue(p.needsSync(layout))
        p.syncRequest("sid", layout); p.syncWritten(layout)
        val again = p.segmentResult("sid", done)!!
        assertEquals(2, again.getJSONObject("content").getInt("segment_id"))
        assertEquals(2, again.getInt("mode_revision"))
    }

    @Test fun pauseBeforeAnySyncChangesNothing() {
        val p = NativeCaptionPresentation()
        p.pause()
        assertFalse(p.needsSync(NativeCaptionLayout.TRANSCRIPT))
    }
}
