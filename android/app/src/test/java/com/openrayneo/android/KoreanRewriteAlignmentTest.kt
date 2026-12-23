// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KoreanRewriteAlignmentTest {
    @Test fun oversizedOrEmptyInputIsNotAligned() {
        assertNull(KoreanRewriteAlignment.align("가".repeat(2001), "가나"))
        assertNull(KoreanRewriteAlignment.align("가나", "가".repeat(6001)))
        assertNull(KoreanRewriteAlignment.align("   ", "가나다."))
        assertNull(KoreanRewriteAlignment.align("가나다.", ""))
    }

    @Test fun sentenceMatrixLimitReturnsNull() {
        val text = "가나다. ".repeat(130)
        assertNull(KoreanRewriteAlignment.align(text, text))
    }

    @Test fun identicalTextPairsEverySentenceWithFullSimilarity() {
        val text = "오늘은 날씨가 맑다. 내일은 비가 온다."
        val pairs = KoreanRewriteAlignment.align(text, text)
        assertNotNull(pairs)
        assertEquals(2, pairs!!.size)
        pairs.forEach {
            assertNotNull(it.before)
            assertNotNull(it.after)
            assertTrue(it.similarity > 0.99)
        }
    }

    @Test fun addedSentenceHasNoSourceCounterpart() {
        val pairs = KoreanRewriteAlignment.align("오늘은 날씨가 맑다.", "오늘은 날씨가 맑다. 전혀 다른 문장이다.")
        assertNotNull(pairs)
        assertEquals(2, pairs!!.size)
        assertTrue(pairs[0].similarity > 0.99)
        assertNull(pairs[1].before)
        assertEquals("전혀 다른 문장이다.", pairs[1].after?.text)
    }

    @Test fun protectedSyntaxKeepsEditedTextUntouched() {
        val edited = "그는 \"안녕\" 이라고 말했다고 한다."
        val r = KoreanRewriteAlignment.restore("그는 \"안녕\" 이라고 말했다.", edited) { _, _ -> true }
        assertEquals(KoreanRewriteAlignment.Restoration(edited, 0, 0), r)
    }

    @Test fun noLossMeansNoRestoration() {
        val text = "나는 학교에 간다. 그는 책을 읽었다."
        val r = KoreanRewriteAlignment.restore(text, text) { _, _ -> false }
        assertEquals(KoreanRewriteAlignment.Restoration(text, 0, 0), r)
    }

    @Test fun lowSimilarityPairBlocksAutomaticRepair() {
        val edited = "완전히 다른 이야기입니다."
        val r = KoreanRewriteAlignment.restore("나는 학교에 간다.", edited) { _, _ -> true }
        assertEquals(KoreanRewriteAlignment.Restoration(edited, 0, 1), r)
    }

    @Test fun lostSentenceIsRestoredFromSourceOnly() {
        val source = "나는 학교에 간다. 그는 책을 읽었다."
        val edited = "나는 학교에 간다. 그는 책을 읽었다고 한다."
        val r = KoreanRewriteAlignment.restore(source, edited) { before, after -> before != after }
        assertEquals(1, r.restored)
        assertEquals(0, r.skipped)
        assertEquals(source, r.text)
    }
}
