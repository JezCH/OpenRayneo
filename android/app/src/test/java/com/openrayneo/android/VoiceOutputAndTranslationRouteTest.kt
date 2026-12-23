// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Pins VoiceOutputPolicy, SpeechOutputPlan, MediaTranslationRoute and RecordControllerOrder. JVM-only; no device proof. */
class VoiceOutputAndTranslationRouteTest {
    private fun route(source: ConversationSource?, service: Boolean = true, context: Boolean = true,
                      backfill: Boolean = false, link: Boolean = true, native: Boolean = true,
                      realtime: Boolean = true, always: Boolean = true) =
        VoiceOutputPolicy.route(source, service, context, backfill, link, native, realtime, always)

    @Test fun silentAnswersAreBlankOrPassExceptForNativeWake() {
        assertTrue(VoiceOutputPolicy.isSilent("  ", ConversationSource.NATIVE))
        assertTrue(VoiceOutputPolicy.isSilent("", null))
        assertTrue(VoiceOutputPolicy.isSilent(" [PASS] ", ConversationSource.REALTIME))
        assertTrue(VoiceOutputPolicy.isSilent("[PASS]", ConversationSource.ALWAYS_ON))
        assertTrue(VoiceOutputPolicy.isSilent("[PASS]", null))
        assertFalse(VoiceOutputPolicy.isSilent("[PASS]", ConversationSource.NATIVE))
        assertFalse(VoiceOutputPolicy.isSilent("안녕하세요", ConversationSource.REALTIME))
    }

    @Test fun eachSourceRoutesToItsOwnDisplayPathOnlyWhenCurrent() {
        assertEquals(VoiceOutputPolicy.Route.NATIVE, route(ConversationSource.NATIVE))
        assertEquals(VoiceOutputPolicy.Route.REALTIME, route(ConversationSource.REALTIME))
        assertEquals(VoiceOutputPolicy.Route.NOTIFICATION, route(ConversationSource.ALWAYS_ON))
        assertEquals(VoiceOutputPolicy.Route.NONE, route(ConversationSource.NATIVE, native = false))
        assertEquals(VoiceOutputPolicy.Route.NONE, route(ConversationSource.REALTIME, realtime = false))
        assertEquals(VoiceOutputPolicy.Route.NONE, route(ConversationSource.ALWAYS_ON, always = false))
        // A flag for another source never lends its path.
        assertEquals(VoiceOutputPolicy.Route.NONE, route(ConversationSource.NATIVE, native = false, realtime = true, always = true))
        assertEquals(VoiceOutputPolicy.Route.NONE, route(null))
    }

    @Test fun staleServiceContextBackfillOrMissingLinkSuppressAllRoutes() {
        for (s in ConversationSource.values()) {
            assertEquals(VoiceOutputPolicy.Route.NONE, route(s, service = false))
            assertEquals(VoiceOutputPolicy.Route.NONE, route(s, context = false))
            assertEquals(VoiceOutputPolicy.Route.NONE, route(s, backfill = true))
            assertEquals(VoiceOutputPolicy.Route.NONE, route(s, link = false))
        }
    }

    @Test fun speechChunksAreLosslessAndWithinTheTightestLimit() {
        val text = "가".repeat(2000)
        val big = SpeechOutputPlan.chunks(text, 5000)
        assertEquals(text, big.joinToString(""))
        assertTrue(big.all { it.length in 1..800 })
        val small = SpeechOutputPlan.chunks(text, 100)
        assertEquals(text, small.joinToString(""))
        assertTrue(small.all { it.length in 1..100 })
        assertEquals(listOf("짧은 답변"), SpeechOutputPlan.chunks("짧은 답변", 4000))
    }

    @Test fun speechChunksPreferWhitespaceBoundaryAndNeverSplitSurrogates() {
        val spaced = "가나다라마바사 아자차카타파하"
        val parts = SpeechOutputPlan.chunks(spaced, 10)
        assertEquals(spaced, parts.joinToString(""))
        assertEquals("가나다라마바사 ", parts.first())
        val emoji = "😀".repeat(5)
        val e = SpeechOutputPlan.chunks(emoji, 3)
        assertEquals(emoji, e.joinToString(""))
        assertTrue(e.all { it.length in 1..3 && it.length % 2 == 0 })
    }

    @Test fun speechPlanRejectsBlankOversizedAndImpossibleInputWithoutTruncating() {
        fun rejects(text: String, limit: Int) = try { SpeechOutputPlan.chunks(text, limit); false } catch (_: IllegalArgumentException) { true }
        assertTrue(rejects("   ", 100))
        assertTrue(rejects("", 100))
        assertTrue(rejects("가".repeat(SpeechOutputPlan.MAX_TEXT + 1), 100))
        assertTrue(rejects("가", 0))
        assertTrue(rejects("😀", 1))
        assertEquals("가".repeat(SpeechOutputPlan.MAX_TEXT), SpeechOutputPlan.chunks("가".repeat(SpeechOutputPlan.MAX_TEXT), 4000).joinToString(""))
    }

    @Test fun speechTimeoutIsClampedAndRateAware() {
        assertEquals(20_000L, SpeechOutputPlan.timeoutMillis(0, 1f))
        assertEquals(60_000L, SpeechOutputPlan.timeoutMillis(100, 1f))
        assertEquals(500_000L, SpeechOutputPlan.timeoutMillis(100_000, 1f))
        // Rates outside 0.75..1.5 are clamped, so extreme rates change nothing.
        assertEquals(SpeechOutputPlan.timeoutMillis(1000, 0.75f), SpeechOutputPlan.timeoutMillis(1000, 0.1f))
        assertEquals(SpeechOutputPlan.timeoutMillis(1000, 1.5f), SpeechOutputPlan.timeoutMillis(1000, 9f))
        assertTrue(SpeechOutputPlan.timeoutMillis(1000, 0.75f) > SpeechOutputPlan.timeoutMillis(1000, 1.5f))
    }

    @Test fun mediaTranslationStepsFollowSourceLanguage() {
        assertEquals(listOf("en-ko", "ko-en"), MediaTranslationRoute.steps(MediaTranslationRoute.BILINGUAL))
        assertEquals(listOf("en-ko", "ja-en", "zh-en"), MediaTranslationRoute.steps(MediaTranslationRoute.AUTO))
        assertEquals(emptyList<String>(), MediaTranslationRoute.steps("ko"))
        assertEquals(listOf("en-ko"), MediaTranslationRoute.steps("en"))
        assertEquals(listOf("ja-en", "en-ko"), MediaTranslationRoute.steps("ja"))
        assertEquals(listOf("zh-en", "en-ko"), MediaTranslationRoute.steps("zh"))
        try { MediaTranslationRoute.steps("fr"); fail("unsupported language must throw") } catch (_: IllegalArgumentException) {}
    }

    @Test fun translationIsRequiredOnlyWhenRequestedAndNeeded() {
        assertFalse(MediaTranslationRoute.required("ko", true))
        assertFalse(MediaTranslationRoute.required("en", false))
        assertTrue(MediaTranslationRoute.required("en", true))
        assertTrue(MediaTranslationRoute.required(MediaTranslationRoute.AUTO, true))
    }

    @Test fun localTranslationStateReadinessIsPerLanguage() {
        val idle = LocalMediaTranslationState()
        assertEquals(LocalMediaTranslationPhase.NOT_PREPARED, idle.phase)
        assertFalse(idle.preparing)
        assertFalse(idle.readyFor(""))
        for (p in listOf(LocalMediaTranslationPhase.VERIFYING, LocalMediaTranslationPhase.DOWNLOADING,
            LocalMediaTranslationPhase.LOADING, LocalMediaTranslationPhase.CANCELLING))
            assertTrue(LocalMediaTranslationState(phase = p).preparing)
        for (p in listOf(LocalMediaTranslationPhase.NOT_PREPARED, LocalMediaTranslationPhase.READY, LocalMediaTranslationPhase.ERROR))
            assertFalse(LocalMediaTranslationState(phase = p).preparing)
        val ready = LocalMediaTranslationState(phase = LocalMediaTranslationPhase.READY, language = "ja")
        assertTrue(ready.readyFor("ja"))
        assertFalse(ready.readyFor("en"))
        assertFalse(LocalMediaTranslationState(phase = LocalMediaTranslationPhase.LOADING, language = "ja").readyFor("ja"))
    }

    @Test fun recordControllersFinalizeInAcquisitionOrder() {
        val order = RecordControllerOrder()
        val ran = mutableListOf<Int>()
        val a = order.acquire(); val b = order.acquire(); val c = order.acquire()
        a.whenReady { ran += 1 }
        b.whenReady { ran += 2 }
        c.whenReady { ran += 3 }
        assertEquals(listOf(1), ran)
        a.release()
        assertEquals(listOf(1, 2), ran) // b may start only once a released; c still waits for b
        b.release()
        assertEquals(listOf(1, 2, 3), ran)
    }

    @Test fun earlyReleaseOfALaterControllerNeverLetsItOvertake() {
        val order = RecordControllerOrder()
        val ran = mutableListOf<Int>()
        val first = order.acquire(); val second = order.acquire(); val third = order.acquire()
        second.release() // closed before initialization while first still drains
        third.whenReady { ran += 3 }
        assertTrue(ran.isEmpty())
        first.release()
        assertEquals(listOf(3), ran)
    }

    @Test fun idleOrderRunsImmediately() {
        val order = RecordControllerOrder()
        var ran = false
        order.acquire().whenReady { ran = true }
        assertTrue(ran)
    }
}
