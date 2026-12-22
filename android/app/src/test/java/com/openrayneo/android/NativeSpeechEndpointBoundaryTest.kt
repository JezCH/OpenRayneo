// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android
import org.junit.Assert.*
import org.junit.Test

class NativeSpeechEndpointBoundaryTest {
    private fun seg(id: String, text: String, words: List<String>, round: String? = "r1", ch: Int = 1) =
        SpeechSegment(id, 0, 0, text, roundId = round, sourceChannel = ch,
            words = words.mapIndexed { i, w -> SpeechWord(w, i * 100L, i * 100L + 90) })

    @Test fun streamBoundaryRequiresModelEndpoint() {
        assertFalse(NativeSpeechEndpoint.streamBoundary(false, false, 0))
        assertFalse(NativeSpeechEndpoint.streamBoundary(false, false, 20L * 16_000L))
    }
    @Test fun streamBoundaryWaitsWhileVadStillHearsSpeech() {
        assertFalse(NativeSpeechEndpoint.streamBoundary(true, true, 14L * 16_000L))
        assertTrue(NativeSpeechEndpoint.streamBoundary(true, false, 1))
    }
    @Test fun streamBoundaryForcedAtFifteenSecondsEvenWhileSpeaking() {
        assertFalse(NativeSpeechEndpoint.streamBoundary(true, true, 15L * 16_000L - 1))
        assertTrue(NativeSpeechEndpoint.streamBoundary(true, true, 15L * 16_000L))
    }
    @Test fun continuationCueIgnoresTrailingPunctuationButNotQuestions() {
        assertTrue(NativeSpeechEndpoint.hasContinuationCue("저기,"))
        assertTrue(NativeSpeechEndpoint.hasContinuationCue("   그러니까 ... "))
        assertFalse(NativeSpeechEndpoint.hasContinuationCue("그런데!"))
        assertFalse(NativeSpeechEndpoint.hasContinuationCue("그래서？"))
        assertFalse(NativeSpeechEndpoint.hasContinuationCue(""))
    }
    @Test fun questionTextRejoinsConsecutiveWordGroupsOfOneSentence() {
        val a = seg("rec:c1:5:7:0", "내일 일", listOf("내일", " 일"))
        val b = seg("rec:c1:5:7:2", "정 알려줘", listOf("정", " 알려줘"))
        assertEquals("내일 일정 알려줘", NativeSpeechEndpoint.questionText(listOf(a, b), "rec"))
    }
    @Test fun questionTextKeepsSeparatorForGapDifferentSentenceRoundOrChannel() {
        val a = seg("rec:c1:5:7:0", "내일", listOf("내일"))
        val gap = seg("rec:c1:5:7:3", "일정", listOf("일정"))
        val other = seg("rec:c1:5:8:1", "일정", listOf("일정"))
        val round = seg("rec:c1:5:7:1", "일정", listOf("일정"), round = "r2")
        val chan = seg("rec:c2:5:7:1", "일정", listOf("일정"), ch = 2)
        listOf(gap, other, round, chan).forEach {
            assertEquals("내일 일정", NativeSpeechEndpoint.questionText(listOf(a, it), "rec"))
        }
    }
    @Test fun questionTextWithoutRecordIdOrMismatchedWordsKeepsSeparator() {
        val a = seg("rec:c1:5:7:0", "내일", listOf("내일"))
        val b = seg("rec:c1:5:7:1", "일정", listOf("일정"))
        assertEquals("내일 일정", NativeSpeechEndpoint.questionText(listOf(a, b), null))
        val bad = seg("rec:c1:5:7:1", "일정", listOf("다른"))
        assertEquals("내일 일정", NativeSpeechEndpoint.questionText(listOf(a, bad), "rec"))
    }
    @Test fun questionTextEmptyIsEmpty() {
        assertEquals("", NativeSpeechEndpoint.questionText(emptyList(), "rec"))
    }
}
