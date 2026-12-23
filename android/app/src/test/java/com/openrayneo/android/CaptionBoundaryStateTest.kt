// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android
import org.junit.Assert.*
import org.junit.Test

/** Pins four caption helpers that had no direct tests: Korean partial rewrite, the interim
 * repeat gate, the contiguous-VAD replay tail, and the bounded Korean language carry. */
class CaptionBoundaryStateTest {
    // KoreanPartialRewrite
    @Test fun rewriteReplacesMatchedPrefixAndKeepsFastSuffix() {
        assertEquals("Hello world, this is a test",
            KoreanPartialRewrite.merge("hello world this is a test", "Hello world, this is"))
    }
    @Test fun rewriteDropsDuplicatedBoundaryPunctuation() {
        assertEquals("Hello world, this is. a test",
            KoreanPartialRewrite.merge("hello world this is. a test", "Hello world, this is."))
    }
    @Test fun rewriteIdenticalTextIsReturnedAsCorrection() {
        assertEquals("오늘 날씨가 좋아요", KoreanPartialRewrite.merge("오늘 날씨가 좋아요", "오늘 날씨가 좋아요"))
    }
    @Test fun rewriteKeepsFastTextWhenEitherSideTooShortOrUnrelated() {
        assertEquals("hello world", KoreanPartialRewrite.merge("hello world", "hi"))
        assertEquals("abc", KoreanPartialRewrite.merge("abc", "abcd"))
        assertEquals("hello world this is",
            KoreanPartialRewrite.merge("hello world this is", "completely different words here"))
    }

    // CaptionInterimGate
    @Test fun gateAdmitsNewResultsAndBlocksCachedRepeats() {
        val g = CaptionInterimGate()
        val r = "ko" to "안녕"
        assertTrue(g.offer(r, allowRepeat = true, freshDecode = true))
        assertFalse(g.offer(r, allowRepeat = false, freshDecode = true))
        assertFalse(g.offer(r, allowRepeat = true, freshDecode = false))
    }
    @Test fun gateAdmitsExactlyOneFreshRepeat() {
        val g = CaptionInterimGate()
        val r = "ko" to "안녕"
        assertTrue(g.offer(r, true, true))
        assertTrue(g.offer(r, true, true))
        assertFalse(g.offer(r, true, true))
        assertTrue(g.offer("ko" to "안녕하세요", true, true))
        assertTrue(g.offer("ko" to "안녕하세요", true, true))
    }
    @Test fun gateResetForgetsLastResult() {
        val g = CaptionInterimGate()
        val r = "en" to "hi"
        assertTrue(g.offer(r, false, false))
        g.reset()
        assertTrue(g.offer(r, false, false))
    }

    // MediaCaptionBoundary
    @Test fun boundaryReplaysTailOnlyAtTheExactContiguousSample() {
        val b = MediaCaptionBoundary(maxSamples = 4)
        assertEquals(0, b.prefixFor(0).size)
        b.remember(100, floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f), "text")
        assertArrayEquals(floatArrayOf(3f, 4f, 5f, 6f), b.prefixFor(106), 0f)
        assertEquals(0, b.prefixFor(105).size)
        assertEquals(0, b.prefixFor(107).size)
        assertEquals(0, b.prefixFor(-1).size)
    }
    @Test fun boundaryKeepsShortSegmentWhole() {
        val b = MediaCaptionBoundary(maxSamples = 4)
        b.remember(10, floatArrayOf(1f, 2f), "ok")
        assertArrayEquals(floatArrayOf(1f, 2f), b.prefixFor(12), 0f)
    }
    @Test fun boundaryClearsOnBlankTextEmptyAudioOrBadStart() {
        val b = MediaCaptionBoundary(maxSamples = 4)
        val s = floatArrayOf(1f, 2f, 3f)
        b.remember(0, s, "x"); b.remember(3, s, "  ")
        assertEquals(0, b.prefixFor(3).size)
        b.remember(0, s, "x"); b.remember(3, FloatArray(0), "x")
        assertEquals(0, b.prefixFor(3).size)
        b.remember(0, s, "x"); b.remember(-5, s, "x")
        assertEquals(0, b.prefixFor(-2).size)
        assertEquals(0, b.prefixFor(3).size)
    }
    @Test fun boundaryRemoveReplayCutsOverlapButNeverErasesRealSpeech() {
        val b = MediaCaptionBoundary()
        assertEquals("again", b.removeReplay("hello world", "world again"))
        assertEquals("a b", b.removeReplay("a b", "a b"))
    }

    // KoreanPreviewLanguage
    @Test fun koreanCarryExpiresAfterTwoSeconds() {
        val k = KoreanPreviewLanguage()
        assertFalse(k.canCarry(0))
        k.observe("ko", 100)
        assertTrue(k.canCarry(100))
        assertTrue(k.canCarry(32100))
        assertFalse(k.canCarry(32101))
        assertFalse(k.canCarry(99))
    }
    @Test fun koreanCarryIgnoresStaleAndNegativeObservations() {
        val k = KoreanPreviewLanguage()
        k.observe("ko", -1)
        assertFalse(k.canCarry(0))
        k.observe("ko", 300)
        k.observe("en", 200)
        assertTrue(k.canCarry(300))
        k.observe("en", 300)
        assertFalse(k.canCarry(300))
        k.observe("ko", 400)
        k.observe(null, 500)
        assertFalse(k.canCarry(500))
    }
    @Test fun koreanCarryRecheckWindows() {
        assertEquals(10240, KoreanPreviewLanguage.recheckAt(true))
        assertEquals(64000, KoreanPreviewLanguage.recheckAt(false))
        assertEquals(26240, KoreanPreviewLanguage.validFor(carried = true, checking = false))
        assertEquals(80000, KoreanPreviewLanguage.validFor(carried = false, checking = true))
        assertEquals(64000, KoreanPreviewLanguage.validFor(carried = false, checking = false))
    }
}
