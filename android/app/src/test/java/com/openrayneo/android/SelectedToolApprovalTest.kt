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
    @Test fun explicitGpsAndLocationDependentRequestsRunWithoutApproval() {
        for (question in listOf("GPS 조회", "GPS 위치 확인해줘", "지피에스 찍어줘",
            "현재 좌표 알려줘", "위도 경도 보여줘", "현위치", "내 근처 편의점 찾아줘",
            "가장 가까운 약국 찾아줘", "Find nearby pharmacies", "Show me the nearest cafe",
            "오늘 날씨 알려줘", "지금 날씨", "GPS 확인해줘", "버거킹 청라점까지 도보로 길 안내 네비를 활성화해줘")) {
            val args = SelectedToolApproval.authorizedArguments("location_current", question, JSONObject())
            val authorized = args.optBoolean(SelectedToolApproval.INTERNAL_KEY)
            assertTrue(question, authorized)
            assertTrue(question, SelectedToolApproval.canSubmitSelected("location_current", authorized))
            assertFalse(question, SelectedToolApproval.requiresReview("location_current", true, authorized))
        }
    }

    @Test fun unrequestedGpsDoesNotCreateAnApprovalTask() {
        for (question in listOf("안녕", "강남역 근처 식당 찾아줘", "GPS 조회하지 마",
            "GPS 조회 방법 설명해줘", "GPS 조회라는 예시", "내 위치 알려줘라고 했어",
            "GPS 켜져 있는지 확인해줘", "GPS 상태 확인해줘", "GPS 수신 상태 알려줘",
            "Check whether GPS is enabled", "Find pharmacies near Seoul Station", "서울 오늘 날씨 알려줘")) {
            val args = SelectedToolApproval.authorizedArguments("location_current", question,
                JSONObject().put(SelectedToolApproval.INTERNAL_KEY, true))
            assertFalse(question, args.has(SelectedToolApproval.INTERNAL_KEY))
            assertFalse(question, SelectedToolApproval.canSubmitSelected("location_current", false))
        }
        assertTrue(SelectedToolApproval.canSubmitSelected("todo_read", false))
        assertTrue(SelectedToolApproval.requiresReview("todo_read", true, false))
        assertTrue(SelectedToolApproval.canSubmitSelected("native_navigation_start", false))
        assertTrue(SelectedToolApproval.requiresReview("native_navigation_start", true, false))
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

    /**
     * The spoken variants from v1886 pass the same gate as the spaced wording, and only with the place
     * the current utterance states (2026-12-04 nav utterance slice).
     */
    @Test fun navigationApprovalFollowsTheAsrVariantAndItsOwnPlace() {
        val cases = listOf(
            "버거킹청라점까지도보로길안해줘" to "버거킹청라점",
            "강남역으로 걸어서 안내해줘" to "강남역",
            "강남역 데려다줘" to "강남역",
            "집까지 가는 길 찾아줘" to "집"
        )
        for ((question, destination) in cases) {
            val args = JSONObject().put("destination", destination)
            assertTrue(question, SelectedToolApproval.authorizes("native_navigation_start", question, args))
            val authorized = SelectedToolApproval.authorizedArguments("native_navigation_start", question, args)
            assertTrue(question, authorized.optBoolean(SelectedToolApproval.INTERNAL_KEY))
            assertEquals(question, destination, authorized.getString("destination"))
            // An explicit start of the user's own utterance skips the repeated review prompt.
            assertFalse(question, SelectedToolApproval.requiresReview("native_navigation_start", true, true))
            // A place the user did not say in this utterance is never authorized.
            assertFalse(question, SelectedToolApproval.authorizes("native_navigation_start", question,
                JSONObject().put("destination", "서울역")))
        }
        val before = JSONObject().put("destination", "강남역")
            .put(SelectedToolApproval.INTERNAL_KEY, true)
        for (question in listOf("강남역으로 걸어서 안내하지 마", "강남역으로 걸어서 안내해줘라고 말했어",
                "네비 상태 알려줘", "대중교통으로 강남역까지 안내해줘")) {
            val args = SelectedToolApproval.authorizedArguments("native_navigation_start", question, before)
            assertFalse(question, args.has(SelectedToolApproval.INTERNAL_KEY))
        }
    }
}
