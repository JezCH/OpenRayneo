package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SelectedToolApprovalTest {
    @Test fun explicitLocationAndWeatherSkipRepeatedReview() {
        for ((name, q) in listOf("location_current" to "지금 내 위치 알려줘", "weather_current" to "오늘 날씨 알려줘")) {
            val args = SelectedToolApproval.authorizedArguments(name, q, JSONObject())
            assertTrue(args.optBoolean(SelectedToolApproval.INTERNAL_KEY))
            assertFalse(SelectedToolApproval.requiresReview(name, true, true))
            assertTrue(SelectedToolApproval.requiresReview(name, true, false))
        }
    }
    @Test fun unrelatedOrNegatedRequestsDoNotGrantLocation() {
        for (q in listOf("안녕", "이전 대화 요약", "내 위치 조회하지 마", "현재 위치 알려줘라는 예시", "현재 위치라는 단어", "현재 위치를 설명해줘", "\"현재 위치 알려줘\"라고 말했어")) {
            val args = JSONObject().put(SelectedToolApproval.INTERNAL_KEY, true)
            assertFalse(SelectedToolApproval.authorizedArguments("location_current", q, args).has(SelectedToolApproval.INTERNAL_KEY))
        }
    }
    @Test fun unrelatedSensitiveReadsAndWritesRemainReviewed() {
        for (name in listOf("memory_reference", "about_you_read", "todo_read", "schedule_read", "todo_delete", "schedule_add", "device_display")) {
            assertTrue(SelectedToolApproval.requiresReview(name, true, true))
        }
        assertTrue(SelectedToolApproval.requiresReview("native_navigation_start", false, true))
    }
    @Test fun navigationApprovalRequiresCurrentDestination() {
        val args = JSONObject().put("destination", "버거킹 청라점")
        assertTrue(SelectedToolApproval.authorizes("native_navigation_start", "버거킹 청라점으로 길안내해줘", args))
        assertFalse(SelectedToolApproval.authorizes("native_navigation_start", "안녕", args))
        assertFalse(SelectedToolApproval.authorizes("native_navigation_start", "버거킹 청라점으로 길안내해줘", JSONObject().put("destination", "서울역")))
    }
}
