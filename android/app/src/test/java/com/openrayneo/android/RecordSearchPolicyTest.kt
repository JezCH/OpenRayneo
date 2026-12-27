// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class RecordSearchPolicyTest {
    @Test fun findsMemoBodyWithoutMislabelingItAsSpeechOrFollowUp() {
        val record = ConversationRecord(mode = ConversationMode.DAILY, revision = 3)
        fun note(id: String, text: String, agent: String = "phone-user", sourceRevision: Int = 3, stale: Boolean = false) =
            RecordDerived(id = id, recordId = record.id, kind = "note", text = text, agent = agent,
                sourceRevision = sourceRevision, stale = stale)
        val withNotes = record.copy(derived = listOf(
            note("user", "납품 일자 12월 9일"), note("external", "외부 분석 메모", "agent"),
            note("old", "이전 공정 변경", sourceRevision = 2), note("stale", "이전 검토 메모", stale = true),
            note(FollowUpPolicy.PREFIX + "internal", "내부후속식별자")))
        assertEquals("내 메모 · 납품 일자 12월 9일", RecordSearchPolicy.excerpt(withNotes, emptyMap(), "납품일자"))
        assertTrue(RecordSearchPolicy.matches(withNotes, emptyMap(), "납품"))
        assertEquals("연결된 메모 · 외부 분석 메모", RecordSearchPolicy.excerpt(withNotes, emptyMap(), "외부 분석"))
        assertTrue(RecordSearchPolicy.excerpt(withNotes, emptyMap(), "공정 변경").startsWith("내 메모 (원본 변경) · "))
        assertTrue(RecordSearchPolicy.excerpt(withNotes, emptyMap(), "이전 검토").startsWith("내 메모 (원본 변경) · "))
        assertFalse(RecordSearchPolicy.matches(withNotes, emptyMap(), "내부후속식별자"))
        assertFalse(RecordSearchPolicy.matches(withNotes, emptyMap(), "납품 외부"))
        val speech = withNotes.copy(segments = listOf(SpeechSegment("s", 0, 1000, "납품 일자 확인")))
        assertEquals("원문 · 납품 일자 확인", RecordSearchPolicy.excerpt(speech, emptyMap(), "납품"))
    }

    @Test fun searchesOldRecordAndShowsMatchingPassage() {
        val record = ConversationRecord(mode = ConversationMode.DAILY, createdAt = 1L,
            segments = listOf(SpeechSegment("s", 0, 1000, "가".repeat(250) + "공사비 검토" + "나".repeat(250))))
        assertTrue(RecordSearchPolicy.matches(record, emptyMap(), "공사비"))
        val excerpt = RecordSearchPolicy.excerpt(record, emptyMap(), "공사비")
        assertTrue(excerpt.startsWith("원문 · …"))
        assertTrue(excerpt.contains("공사비"))
        assertTrue(excerpt.endsWith("…"))
        assertFalse(RecordSearchPolicy.matches(record, emptyMap(), "없는 내용"))
    }

    @Test fun findsAssignedPersonWithoutInventingASpeechMatch() {
        val person = VoicePerson(id = "p", name = "테스트 인물")
        val record = ConversationRecord(mode = ConversationMode.MEETING,
            segments = listOf(SpeechSegment("s", 0, 1000, "회의 내용", personId = "p")))
        val people = mapOf(person.id to person)
        assertTrue(RecordSearchPolicy.matches(record, people, "테스트"))
        assertTrue(RecordSearchPolicy.excerpt(record, people, "테스트").startsWith("인물 · 테스트 인물"))
        assertFalse(RecordSearchPolicy.matches(record, emptyMap(), "테스트"))
    }

    @Test fun labelsStaleSummaryAndMemorySeparately() {
        val record = ConversationRecord(mode = ConversationMode.DAILY, summary = "기존 계획", summaryStale = true,
            memories = listOf(AttributedMemory(sourceIds = emptyList(), speakerId = null, subjectId = null,
                subject = "프로젝트", text = "회의 일정")))
        assertTrue(RecordSearchPolicy.matches(record, emptyMap(), "기존"))
        assertEquals("이전 요약 · 기존 계획", RecordSearchPolicy.excerpt(record, emptyMap(), "기존"))
        assertTrue(RecordSearchPolicy.matches(record, emptyMap(), "일정"))
        assertTrue(RecordSearchPolicy.excerpt(record, emptyMap(), "일정").startsWith("기억 · "))
        assertTrue(RecordSearchPolicy.matches(record, emptyMap(), ""))
    }
    @Test fun explicitRecordModeSearchExcludesDayAggregatesButRetainsRecordEvidence() {
        val record = ConversationRecord(id = "meeting", mode = ConversationMode.MEETING,
            summaries = listOf(
                RecordSummary("day_end", "다른 일상 기록의 구매 계획", recordIds = listOf("daily", "meeting")),
                RecordSummary("end", "회의 자체의 공정 검토", recordIds = listOf("meeting"))),
            segments = listOf(SpeechSegment("s", 0, 1000, "회의 직접 원문")))
        val all = RecordSearchPolicy.prepare("구매 계획")
        val scoped = RecordSearchPolicy.prepare("구매 계획", includeDailyAggregates = false)
        assertTrue(all.matches(record, emptyMap()))
        assertFalse(scoped.matches(record, emptyMap()))
        assertFalse(scoped.excerpt(record, emptyMap()).contains("구매 계획"))
        val own = RecordSearchPolicy.prepare("공정 검토", includeDailyAggregates = false)
        assertTrue(own.matches(record, emptyMap()))
        assertTrue(own.excerpt(record, emptyMap()).contains("공정 검토"))
        assertTrue(RecordSearchPolicy.prepare("직접 원문", includeDailyAggregates = false).matches(record, emptyMap()))
    }


    @Test fun calendarDistributionCountsVisibleRecordsOnceAcrossMidnight() {
        val date = java.time.LocalDate.of(2026, 12, 10)
        val zone = java.time.ZoneId.systemDefault()
        fun at(day: java.time.LocalDate, hour: Int) = day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
        val begin = at(date, 0)
        val end = at(date.plusDays(3), 0)
        val spanning = ConversationRecord(id = "span", mode = ConversationMode.DAILY, createdAt = at(date, 23), endedAt = at(date.plusDays(1), 1))
        val midnight = ConversationRecord(id = "midnight", mode = ConversationMode.DAILY, createdAt = at(date, 12), endedAt = at(date.plusDays(1), 0))
        val empty = ConversationRecord(id = "empty", mode = ConversationMode.DAILY, createdAt = at(date, 8), endedAt = at(date, 8))
        val reversed = ConversationRecord(id = "reversed", mode = ConversationMode.DAILY, createdAt = at(date, 10), endedAt = at(date, 9))
        val outside = ConversationRecord(id = "outside", mode = ConversationMode.DAILY, createdAt = end, endedAt = end + 1000)
        val groups = listOf(spanning, midnight, empty, reversed, outside).flatMap { row ->
            calendarRecordDays(row, begin, end, end).map { it to row }
        }.groupBy({ it.first }, { it.second })
        assertEquals(listOf(date, date.plusDays(1)), groups.keys.sorted())
        assertEquals(listOf("span", "midnight"), groups[date]!!.map { it.id })
        assertEquals(listOf("span"), groups[date.plusDays(1)]!!.map { it.id })
        assertEquals(3, groups.values.sumOf { it.size })
        assertEquals(2, archiveVisibleRecordCount(groups))
        assertEquals(0, archiveVisibleRecordCount(emptyMap()))
    }

    @Test fun calendarDistributionClipsAtMonthBoundaryAndUsesExistingOpenRecordEnd() {
        val first = java.time.LocalDate.of(2026, 12, 1)
        val zone = java.time.ZoneId.systemDefault()
        val begin = first.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = first.plusMonths(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val crossing = ConversationRecord(id = "cross", mode = ConversationMode.DAILY, createdAt = begin - 1000, endedAt = begin + 1000)
        val pending = ConversationRecord(id = "pending", mode = ConversationMode.DAILY, createdAt = begin, endedAt = null, audioPending = true)
        assertEquals(listOf(first), calendarRecordDays(crossing, begin, end, end))
        assertEquals(listOf(first), calendarRecordDays(pending, begin, end, begin + 1000))
        assertEquals(emptyList<java.time.LocalDate>(), calendarRecordDays(pending, begin, end, begin))
    }

}
