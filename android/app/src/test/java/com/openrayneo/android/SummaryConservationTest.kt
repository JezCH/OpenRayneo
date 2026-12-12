// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Constraints and identifiers survive a summary written in parts because they are quoted from the
 * record, not rewritten by a model: repeated compaction keeps prohibitions at ~37% and instructions
 * at ~36%, which is exactly what a record must not lose.
 */
class SummaryConservationTest {
    private fun segment(id: String, text: String) =
        SpeechSegment(id, 0, 1000, text, speaker = "김철수", personId = "person-1")

    private fun texts(items: List<SummaryConservation.Item>) = items.map { it.quote }

    @Test fun aProhibitionIsKeptVerbatimWithTheUtteranceItCameFrom() {
        val text = "다음 주까지 서류를 제출하지 마세요. 회의는 금요일 오후에 합니다."
        val extracted = SummaryConservation.extract(listOf(segment("seg-1", text)))
        assertEquals(1, extracted.items.size)
        val item = extracted.items.single()
        assertEquals(SummaryConservation.Kind.CONSTRAINT, item.kind)
        assertEquals("seg-1", item.sourceId)
        assertTrue("the quote is a slice of the record: ${item.quote}", text.contains(item.quote))
        assertTrue(item.quote.contains("제출하지 마세요"))
        assertEquals(0, extracted.omitted)
    }

    @Test fun anObligationAndAnExclusionAreConstraints() {
        val items = SummaryConservation.extract(listOf(
            segment("seg-1", "반드시 감리 확인을 받아야 합니다"),
            segment("seg-2", "이번 회의에서는 예산 이야기는 빼고 진행하겠습니다"),
            segment("seg-3", "야간 작업은 제외입니다"),
        )).items
        assertEquals(3, items.size)
        assertTrue(items.all { it.kind == SummaryConservation.Kind.CONSTRAINT })
    }

    @Test fun identifiersKeepTheirSentenceSoTheyCanBeFoundAgain() {
        val text = "견적서는 report_2026.pdf 로 보냈고 경로는 D:\\현장\\기성 입니다"
        val items = SummaryConservation.extract(listOf(segment("seg-1", text))).items
        assertEquals(SummaryConservation.Kind.IDENTIFIER, items.single().kind)
        assertTrue(items.single().quote.contains("report_2026.pdf"))
        assertTrue(text.contains(items.single().quote))
    }

    @Test fun aUrlIsNotCutInHalfByTheSentenceSplitter() {
        val text = "참고 주소는 https://example.org/docs/report.pdf 이고 오늘 확인했습니다"
        val items = SummaryConservation.extract(listOf(segment("seg-1", text))).items
        assertEquals(SummaryConservation.Kind.IDENTIFIER, items.single().kind)
        assertTrue(items.single().quote.contains("https://example.org/docs/report.pdf"))
    }

    @Test fun codesAmountsDatesAndPhonesAreIdentifiers() {
        val items = SummaryConservation.extract(listOf(
            segment("seg-1", "도면 번호는 PK-01 개정판입니다"),
            segment("seg-2", "기성 금액은 12,400,000원 입니다"),
            segment("seg-3", "사용승인은 2026-12-18 에 신청합니다"),
            segment("seg-4", "연락처는 010-8789-5489 입니다"),
        )).items
        assertEquals(4, items.size)
        assertEquals(listOf("seg-1", "seg-2", "seg-3", "seg-4"), items.map { it.sourceId })
        assertTrue(items.all { it.kind == SummaryConservation.Kind.IDENTIFIER })
    }

    @Test fun ordinaryTalkIsNotQuotedAtAll() {
        val items = SummaryConservation.extract(listOf(
            segment("seg-1", "오늘 날씨가 좋네요"),
            segment("seg-2", "점심은 김치찌개 먹었습니다"),
        )).items
        assertTrue(items.isEmpty())
    }

    @Test fun theSameSentenceSaidTwiceIsKeptOnce() {
        val items = SummaryConservation.extract(listOf(
            segment("seg-1", "서류는 다음 주까지 제출하지 마세요"),
            segment("seg-2", "서류는 다음 주까지 제출하지 마세요"),
        )).items
        assertEquals(1, items.size)
    }

    @Test fun constraintsAreKeptBeforeIdentifiersWhenThereAreTooMany() {
        val many = (0 until 40).map { index ->
            if (index % 2 == 0) segment("seg-$index", "항목 $index 는 제외합니다")
            else segment("seg-$index", "금액은 ${index}00,000원 입니다")
        }
        val extracted = SummaryConservation.extract(many, limit = 10)
        assertEquals(10, extracted.items.size)
        assertTrue(extracted.items.all { it.kind == SummaryConservation.Kind.CONSTRAINT })
        assertEquals("the rest is counted, never silently dropped", 30, extracted.omitted)
    }

    @Test fun theBlockNamesTimeAndSpeakerAndSaysWhatWasLeftOut() {
        val extracted = SummaryConservation.extract(listOf(
            segment("seg-1", "서류는 다음 주까지 제출하지 마세요"),
            segment("seg-2", "금액은 12,400,000원 입니다"),
        ), limit = 1)
        val labels = mapOf("seg-1" to "17:14 김철수", "seg-2" to "17:20 김철수")
        val block = SummaryConservation.render(extracted) { labels[it] }
        assertNotNull(block)
        assertTrue(block!!.startsWith("원문 그대로 보존"))
        assertTrue(block.contains("[17:14 김철수] 제약 · \"서류는 다음 주까지 제출하지 마세요\""))
        assertTrue(block.contains("그 밖 1건은 기록 원문에 그대로 있습니다"))
        assertFalse("a label that cannot be resolved is simply omitted", block.contains("null"))
    }

    @Test fun shortOutputRulesWithoutAnObligationVerbAreQuoted() {
        val items = SummaryConservation.extract(listOf(
            segment("format", "보고서는 표로, 존댓말로."),
            segment("source", "숫자는 출처와 함께."),
            segment("description", "보고서는 표로 작성됐습니다."),
        )).items
        assertEquals(listOf("format", "source"), items.map { it.sourceId })
        assertTrue(items.all { it.kind == SummaryConservation.Kind.CONSTRAINT })
    }

    @Test fun duplicatesDoNotExhaustTheEvidenceQuotaOrInflateOmissions() {
        val repeated = (0 until 31).map { segment("dup-$it", "반드시 감리 확인을 받아야 합니다") }
        val segments = repeated + segment("later", "다른 업체는 제외합니다") + segment("amount", "금액은 100만원")
        val extracted = SummaryConservation.extract(segments, limit = 2)
        assertEquals(listOf("dup-0", "later"), extracted.items.map { it.sourceId })
        assertEquals(1, extracted.omitted)
    }

    @Test fun aSingleSummaryPreservesQuotesAndBothHeaderVersionsAreReadable() {
        val summary = SummaryConservation.appendTo("요약", listOf(segment("source", "숫자는 출처와 함께."))) { "09:00" }
        assertTrue(summary.contains("숫자는 출처와 함께."))
        assertEquals("요약", SummaryConservation.narrative(summary))
        assertEquals("요약", SummaryConservation.narrative("요약\n\n원문 그대로 보존 (나눠 요약하며 요약문에서 빠질 수 있는 제약·식별자):\n- 예시"))
        assertEquals("요약", SummaryConservation.appendTo("요약", listOf(segment("ordinary", "좋은 하루였습니다"))) { null })
    }

    @Test fun nothingKeptMeansNoBlock() {
        val extracted = SummaryConservation.extract(listOf(segment("seg-1", "좋은 하루였습니다")))
        assertNull(SummaryConservation.render(extracted) { "17:00 김철수" })
    }
}
