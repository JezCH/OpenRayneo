package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionPipelineTest {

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
}
