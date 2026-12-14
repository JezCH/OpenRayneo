// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryTimeScopeTest {
    private val zone = ZoneId.of("Asia/Seoul")
    private val now = LocalDateTime.of(2026, 12, 14, 15, 0).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun unsupportedLeadingFutureAndPastCuesFailClosed() {
        val blocked = listOf(
            "내일 회의",
            "모레 회의",
            "내일모레 회의",
            "글피 회의",
            "명일 회의",
            "익일 회의",
            "다음 주 회의",
            "다음주 회의",
            "다음 달 회의",
            "다음 주말 회의",
            "이번 주말 회의",
            "지난 주말 회의",
            "내년 회의",
            "작년 회의",
            "재작년 회의",
            "지난해 회의",
            "지난 해 회의",
            "다음 해 회의",
            "다음해 회의",
            "내일, 회의",
            "작년，회의",
            "오늘, 회의",
            "어제，회의",
            "지난주, 회의",
            "2026년 12월 13일, 회의",
            "2026-12-13. 회의",
            "내일부터모레까지 회의",
            "내일부터 모레까지 회의",
            "내일~모레 회의",
            "내일은 회의",
            "2027-01-01 회의",
            "오늘부터 내일까지 회의",
            "어제~내일 회의",
            "오늘에는,회의",
            "내일은,회의",
            "어제는 ，회의",
            "지난해에. 회의",
            "2026-12-13에는,회의",
        )
        for (query in blocked) {
            assertTrue("expected hasLeadingDate=true for: $query", MemoryTimeScope.hasLeadingDate(query))
            assertNull("expected resolve=null for: $query", MemoryTimeScope.resolve(query, now, zone))
        }
    }

    @Test
    fun unicodeDateBoundariesCannotBecomeUnscopedSearch() {
        val separators = listOf(":", ";", "；", "/", "·", "：", "?", "？", "!", "。", "、", "…",
            "–", "—", "~", "～", "•", "\u00a0", "\u3000", "\n")
        val cues = listOf("오늘", "내일", "오늘에는", "지난해에도", "2026-12-13", "지난주에는")
        for (cue in cues) for (separator in separators) {
            val query = cue + separator + "회의"
            assertTrue("expected date boundary for: $query", MemoryTimeScope.hasLeadingDate(query))
            assertNull("expected refusal for: $query", MemoryTimeScope.resolve(query, now, zone))
        }
        for (query in listOf("오늘: 회의", "내일: 회의", "오늘; 회의", "오늘/회의", "오늘·회의", "오늘은 : 회의")) {
            assertTrue(MemoryTimeScope.hasLeadingDate(query))
            assertNull(MemoryTimeScope.resolve(query, now, zone))
        }
    }

    @Test
    fun supportedDatesAndRangesRemainResolvable() {
        val single = MemoryTimeScope.resolve("오늘 회의", now, zone)
        assertNotNull(single)
        assertEquals("회의", single!!.query)

        assertEquals("회의", MemoryTimeScope.resolve("오늘에는 회의", now, zone)?.query)

        val tilde = MemoryTimeScope.resolve("어제~오늘 회의", now, zone)
        assertNotNull(tilde)
        assertEquals("회의", tilde!!.query)

        val fromTo = MemoryTimeScope.resolve("지난주부터 이번주까지 회의", now, zone)
        assertNotNull(fromTo)
        assertEquals("회의", fromTo!!.query)
        assertNotNull(MemoryTimeScope.resolve("어제 ～ 오늘 회의", now, zone))
        assertNotNull(MemoryTimeScope.resolve("2026-12-12~2026-12-13 회의", now, zone))
        assertNotNull(MemoryTimeScope.resolve("오늘 회의: 정리", now, zone))
    }

    @Test
    fun nonDateLeadingWordsAreNotBlocked() {
        val allowed = listOf(
            "전주 비빔밥",
            "내일신문 기사",
            "작년신문 기사",
            "다음해설 안내",
            "오늘의집 배송",
            "지난해설 자료",
            "회의 안건",
            "프로젝트 일정",
        )
        for (query in allowed) {
            assertFalse("expected hasLeadingDate=false for: $query", MemoryTimeScope.hasLeadingDate(query))
            assertNull(MemoryTimeScope.resolve(query, now, zone))
        }
    }
}
