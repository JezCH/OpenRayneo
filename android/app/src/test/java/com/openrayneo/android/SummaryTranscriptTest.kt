// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The summary request carries the transcript, not the recognizer's working state: a stored segment
 * is ~850 tokens with word timings, candidate scores and two timelines, its sentence is ~120.
 */
class SummaryTranscriptTest {
    private fun segment(index: Int) = SpeechSegment(
        id = "record-1:c1:${index * 8000}:${index * 8000 + 7900}",
        beginMS = index * 8000L, endMS = index * 8000L + 7900L,
        text = "현장에서 외주 업체와 기성 정산 회의를 했고 다음 주까지 서류를 제출하기로 했습니다",
        speaker = "김철수", personId = "person-1", matchScore = 0.83f, stable = true, mixed = false,
        revision = 3, receivedAt = 1_796_312_440_403L, roundId = "round-1712",
        candidates = listOf(VoiceMatch("person-1", 0.83f), VoiceMatch("person-2", 0.41f)),
        matchReason = "voiceprint",
        words = (0 until 12).map { SpeechWord("단어$it", index * 8000L + it * 300, index * 8000L + it * 300 + 280) },
        timelineAt = 1_796_312_440_403L, timeBasis = "received", processingMode = "live",
        timelineEndAt = 1_796_312_448_303L, sourceChannel = 1, identityBasis = "voiceprint",
    )

    @Test fun theRequestKeepsOnlyWhatTheAnswerCites() {
        val payload = SummaryTranscript.payload(listOf(segment(0), segment(1))).getJSONObject(0)
        assertEquals("record-1:c1:0:7900", payload.getString("id"))
        assertEquals("김철수", payload.getString("speaker"))
        assertEquals("person-1", payload.getString("personId"))
        assertEquals("voiceprint", payload.getString("identityBasis"))
        assertEquals(0L, payload.getLong("beginMS"))
        assertEquals(7900L, payload.getLong("endMS"))
        assertTrue(payload.getString("text").startsWith("현장에서"))
        for (gone in listOf("words", "candidates", "matchScore", "matchReason", "revision",
            "receivedAt", "roundId", "timelineAt", "timelineEndAt", "timeBasis", "processingMode", "sourceChannel")) {
            assertFalse("$gone is recognition state, not transcript", payload.has(gone))
        }
    }

    @Test fun aRecognizedSentenceCostsAboutOneSeventhOfItsStoredRecord() {
        val segments = (0 until 10).map { segment(it) }
        val stored = FreeModelAdmission().estimateTokens(org.json.JSONArray(segments.map { it.json() }).toString())
        val sent = FreeModelAdmission().estimateTokens(SummaryTranscript.payload(segments).toString())
        assertTrue("stored=$stored sent=$sent", sent * 4 < stored)
    }

    @Test fun anUnknownSpeakerStaysUnknownInsteadOfBecomingAFact() {
        val anonymous = segment(0).copy(personId = null, speaker = "未知", identityBasis = "unknown")
        val payload = SummaryTranscript.payload(listOf(anonymous)).getJSONObject(0)
        assertTrue(payload.isNull("personId"))
        assertEquals("unknown", payload.getString("identityBasis"))
        assertEquals("未知", payload.getString("speaker"))
    }
}
