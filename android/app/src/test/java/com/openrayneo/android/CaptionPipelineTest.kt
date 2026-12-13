package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionPipelineTest {

    @Test
    fun interruptedVisibleCaptionRetiresOnlyTheUnfinishedOrdinal() {
        // Final 4 may still be translating; visible draft 5 has no final after
        // the recognizer is retired. New hypotheses must use 6, not 5.
        val retired = checkNotNull(CaptionDraftBoundary.abandonedOrdinal(4L, 5L, false))
        assertEquals(5L, retired)
        assertEquals(6L, retired + 1L)
        assertTrue(4L <= retired) // the older final cannot replace the newer visible draft
        assertEquals(5L, CaptionDraftBoundary.abandonedOrdinal(4L, 0L, true))
        assertEquals(null, CaptionDraftBoundary.abandonedOrdinal(4L, 4L, false))
        assertEquals(null, CaptionDraftBoundary.abandonedOrdinal(4L, 0L, false))
        assertEquals(null, CaptionDraftBoundary.abandonedOrdinal(5L, 0L, false))
    }

    @Test
    fun fixedLanguagePlaybackUsesAsyncOnlyForLiveSenseVoiceCaptions() {
        val policy = CaptionSenseVoiceScheduling
        assertTrue(policy.fixedMediaAsync(true, true, true, false))
        assertFalse(policy.fixedMediaAsync(false, true, true, false))
        assertFalse(policy.fixedMediaAsync(true, false, true, false))
        assertFalse(policy.fixedMediaAsync(true, true, false, false))
        assertFalse(policy.fixedMediaAsync(true, true, true, true))
    }

    @Test
    fun testSpacingFromTokens() {
        val tokens = arrayOf("▁안", "녕", "하", "세", "요", ".", "▁오", "늘", "▁날", "씨", "가", "▁좋", "네", "요", ".")
        assertEquals("안녕하세요. 오늘 날씨가 좋네요.", CaptionText.fromTokens(tokens))
    }

    @Test
    fun testSpacingSurvivesMissingSpacesInText() {
        val tokens = arrayOf("▁안", "녕", "하", "세", "요", "▁오", "늘", "▁날", "씨", "가", "▁좋", "네", "요")
        val rebuilt = CaptionText.fromTokens(tokens)
        assertEquals("안녕하세요 오늘 날씨가 좋네요", rebuilt)
        assertEquals("안녕하세요오늘날씨가좋네요", rebuilt.replace(" ", ""))
        assertEquals(rebuilt, CaptionText.restoreTokenSpacing("안녕하세요오늘날씨가좋네요", tokens))
        val place = arrayOf("▁버", "거", "킹", "▁청", "라", "점", "으로", "▁길", "▁안내", "해", "줘")
        assertEquals("버거킹 청라점으로 길 안내해줘",
            CaptionText.restoreTokenSpacing("버거킹청라점으로길안내해줘", place))
        // A mismatch is not an authorization to correct the spelling or an ITN result.
        assertEquals("어거킹총아점으로길안내해줘",
            CaptionText.restoreTokenSpacing("어거킹총아점으로길안내해줘", place))
        assertEquals("3시", CaptionText.restoreTokenSpacing("3시", arrayOf("▁세", "▁시")))
        assertEquals("안녕하세요", CaptionText.restoreTokenSpacing("안녕하세요", emptyArray()))
        assertEquals("hello world", CaptionText.restoreTokenSpacing("hello world", arrayOf("▁helloworld")))
    }

    @Test
    fun testPunctuationAndBrackets() {
        val tokens = arrayOf("▁그", "는", "▁(", "test", ")", "▁라", "고", "▁말", "했", "다", "?")
        assertEquals("그는 (test) 라고 말했다?", CaptionText.fromTokens(tokens))
    }

    @Test
    fun testAgreementCommitsOnlyStablePrefix() {
        val a = SourceAgreement()
        assertEquals(emptyList<String>(), a.push(listOf("I", "want", "to")))
        val newly = a.push(listOf("I", "want", "to", "go"))
        assertEquals(listOf("I", "want", "to"), newly)
        assertEquals("I want to", a.confirmedText())
        assertEquals(listOf("go"), a.pending)

        // Third hypothesis rewrites the 3rd word
        val rejected = a.push(listOf("I", "want", "too", "go", "home"))
        assertEquals(emptyList<String>(), rejected)
        assertEquals("I want to", a.confirmedText())
    }

    @Test
    fun testAgreementHandlesRewrittenPrefixSafely() {
        val a = SourceAgreement()
        a.push(listOf("the", "quick", "brown"))
        a.push(listOf("the", "quick", "brown", "fox"))
        assertEquals("the quick brown", a.confirmedText())

        val newly = a.push(listOf("quick", "brown", "fox", "jumps"))
        assertEquals(emptyList<String>(), newly)
        assertEquals("the quick brown", a.confirmedText())
    }

    @Test
    fun testTargetAgreementCutsAtKoreanWordBoundary() {
        val prev = "저는 영화를 보고 싶어요"
        val cur = "저는 영화를 보고 싶습니다"
        val (confirmed, unconfirmed) = TargetAgreement.split(prev, cur)
        assertEquals("저는 영화를 보고", confirmed)
        assertEquals("싶습니다", unconfirmed)
    }

    @Test
    fun testTargetAgreementFirstTranslationHasNoConfirmedText() {
        val (confirmed, unconfirmed) = TargetAgreement.split("", "안녕하세요")
        assertEquals("", confirmed)
        assertEquals("안녕하세요", unconfirmed)
    }

    @Test
    fun testAdaptiveSilenceLearnsLongerPauses() {
        val e = AdaptiveSilence()
        assertEquals(0.80f, e.delay(), 0.001f)
        for (i in 0 until 20) {
            e.observePause(0.6f)
        }
        assertTrue(e.delay() in 0.90f..1.00f)
        for (i in 0 until 50) {
            e.observePause(2.0f)
        }
        assertTrue(e.delay() <= 1.30f)
    }

    @Test
    fun testAdaptiveSilenceFloor() {
        val e = AdaptiveSilence()
        for (i in 0 until 30) {
            e.observePause(0.05f)
        }
        assertEquals(0.45f, e.delay(), 0.001f)
    }

    @Test
    fun testKoreanSentenceEndings() {
        assertTrue(CaptionText.endsSentence("오늘은 비가 왔어요"))
        assertTrue(CaptionText.endsSentence("그 영화 봤어?"))
        assertTrue(CaptionText.endsSentence("좋네"))
        assertFalse(CaptionText.endsSentence("오늘은 비가 와서"))
        assertFalse(CaptionText.endsSentence("내가 하려고"))
        assertFalse(CaptionText.endsSentence("밥을 먹는데"))
        assertFalse(CaptionText.endsSentence(""))
    }

    @Test
    fun testNoiseGateRejectsBgmHallucination() {
        assertFalse(CaptionText.accept("음 음 음", floatArrayOf(0.2f, 0.25f, 0.3f), 0.05f))
        assertTrue(CaptionText.accept("안녕하세요", floatArrayOf(0.9f, 0.95f), 0.8f))
    }

    @Test
    fun testHasClauseVerb() {
        assertTrue(CaptionText.hasClauseVerb("He is going to"))
        assertTrue(CaptionText.hasClauseVerb("I made a big mistake"))
        assertTrue(CaptionText.hasClauseVerb("When we arrived"))
        assertFalse(CaptionText.hasClauseVerb("The beautiful girl in the room"))
    }

    @Test
    fun testOverlapTailIsNotShownTwice() {
        assertEquals("내일은 비가 와요", CaptionText.stripRepeatedPrefix("오늘 날씨가 좋네요", "좋네요. 내일은 비가 와요"))
        assertEquals("", CaptionText.stripRepeatedPrefix("오늘 날씨가 좋네요", "좋네요"))
        assertEquals("", CaptionText.stripRepeatedPrefix("그는 갔다", "그는 갔다"))
        // Right at the boundary the overlap cannot tell a re-decode from a repeated word, so it drops it.
        assertEquals("좋아요", CaptionText.stripRepeatedPrefix("오늘은 정말", "정말 좋아요"))
    }

    @Test
    fun testOverlapNeverSplitsAWord() {
        assertEquals("여러분", CaptionText.stripRepeatedPrefix("안녕하세요", "하세요 여러분"))
        assertEquals("여러분", CaptionText.stripRepeatedPrefix("안녕하세요", "안녕하세요 여러분"))
        assertEquals("오늘은 비", CaptionText.stripRepeatedPrefix("안녕하세요", "오늘은 비"))
        // "습니다만" would lose its last syllable if the match were allowed to end mid-word.
        assertEquals("습니다만 그래서", CaptionText.stripRepeatedPrefix("그랬습니다", "습니다만 그래서"))
    }

    @Test
    fun testOverlapForAScriptWithoutSpaces() {
        assertEquals("明日は晴れ", CaptionText.stripRepeatedPrefix("今日は雨です", "雨です明日は晴れ"))
        assertEquals("雨です", CaptionText.stripRepeatedPrefix("今日は晴れです", "雨です"))
    }

    @Test
    fun testAgreementWords() {
        assertEquals(listOf("I", "want", "to", "go"), captionWords("I want to go"))
        assertEquals(listOf("오늘은", "비가", "왔어요"), captionWords("  오늘은 비가 왔어요 "))
        // A script without spaces is cut into small pieces so agreement can still progress.
        assertEquals(listOf("今日は", "雨です"), captionWords("今日は雨です"))
        assertEquals(emptyList<String>(), captionWords("   "))
    }

    @Test
    fun testTargetDraftKeepsTheConfirmedPrefix() {
        val draft = TargetDraft()
        assertEquals("저는 영화를 보고", draft.merge("저는 영화를 보고"))
        assertEquals("저는 영화를 보고 싶어요", draft.merge("저는 영화를 보고 싶어요"))
        assertEquals("저는 영화를", draft.confirmed)
        assertEquals("저는 영화를 보고 싶습니다", draft.merge("저는 영화를 보고 싶습니다"))
        assertEquals("저는 영화를 보고", draft.confirmed)
        // A shorter new draft replaces only the unconfirmed tail; the confirmed words stay.
        assertEquals("저는 영화를 보고", draft.merge("저는 영화를 보고"))
        assertEquals("저는 영화를 보고", draft.confirmed)
    }

    @Test
    fun testTargetDraftNeverWithdrawsAConfirmedWord() {
        val draft = TargetDraft()
        draft.merge("저는 영화를 보고 싶어요")
        draft.merge("저는 영화를 보고 싶습니다")
        val confirmed = draft.confirmed
        // A draft that rewrites the sentence keeps the read words and adds the new tail once.
        val shown = draft.merge("나는 영화를 본다")
        assertTrue(shown.startsWith(confirmed))
        assertEquals(confirmed, draft.confirmed)
    }

    @Test
    fun testEndpointClosesOnAVadVerifiedSentencePause() {
        val endpoint = CaptionEndpoint()
        endpoint.reset(0)
        endpoint.voice(true, 16_000)
        endpoint.voice(false, 32_000)
        assertEquals(null, endpoint.decide(32_000 + 6_400, false, "오늘은 비가 왔어요"))
        assertEquals(CaptionEndpoint.Reason.SENTENCE, endpoint.decide(48_000, false, "오늘은 비가 왔어요"))
    }

    @Test
    fun testEndpointWaitsThroughAPauseInsideASentence() {
        val endpoint = CaptionEndpoint()
        endpoint.reset(0)
        endpoint.voice(true, 16_000)
        endpoint.voice(false, 24_000)
        assertEquals(null, endpoint.decide(32_000, false, "오늘은 비가 와서"))
        assertEquals(null, endpoint.decide(40_000, false, "오늘은 비가 와서"))
    }

    @Test
    fun testEndpointForcesTheCutWhenTheSentenceNeverEnds() {
        val endpoint = CaptionEndpoint()
        endpoint.reset(0)
        endpoint.voice(true, 16_000)
        endpoint.voice(false, 24_000)
        // The model's blank run fired, the sentence still has no ending: cut after 1.5x the pause.
        assertEquals(null, endpoint.decide(36_000, true, "내가 하려고"))
        assertEquals(CaptionEndpoint.Reason.LIMIT, endpoint.decide(48_000, true, "내가 하려고"))
    }

    @Test
    fun testEndpointClosesOnAHypothesisThatStoppedChanging() {
        val endpoint = CaptionEndpoint()
        endpoint.reset(0)
        endpoint.voice(true, 16_000)
        endpoint.decide(16_000, false, "좋네")
        var reason: CaptionEndpoint.Reason? = null
        repeat(6) { reason = endpoint.decide(16_000, false, "좋네") }
        // BGM keeps tokens flowing so the blank run never fires; a stalled hypothesis still ends it.
        assertEquals(CaptionEndpoint.Reason.STABILITY, reason)
    }

    @Test
    fun testEndpointHasASegmentCeiling() {
        val endpoint = CaptionEndpoint()
        endpoint.reset(0)
        var reason: CaptionEndpoint.Reason? = null
        for (second in 1..20) reason = endpoint.decide(second * 16_000L, false, "음")
        assertEquals(CaptionEndpoint.Reason.LIMIT, reason)
    }

    @Test
    fun testEndpointLearnsShortPausesInsideASentence() {
        val endpoint = CaptionEndpoint()
        endpoint.reset(0)
        endpoint.voice(true, 16_000)
        endpoint.voice(false, 24_000)
        endpoint.voice(true, 30_400) // a 0.4 s pause the speaker talked through
        endpoint.voice(false, 46_400)
        // The learned pause is shorter than the 0.8 s default, so 0.7 s now ends the sentence.
        assertEquals(CaptionEndpoint.Reason.SENTENCE, endpoint.decide(57_600, false, "그래서 왔어요"))
    }
}
