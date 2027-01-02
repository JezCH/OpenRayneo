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

    @Test fun nearbyPoliteFormsGrantTheSameLocationApproval() {
        // Polite counterparts of the existing generic-nearby endings: the same
        // whole-utterance nearby request must reach the same authorization,
        // while quoted/negated forms stay blocked by the guards above.
        for (q in listOf("내 근처 약국 알려주세요", "내 근처 약국 검색해주세요",
                "내 근처 약국 보여주세요", "주변 카페 찾아주세요")) {
            val args = SelectedToolApproval.authorizedArguments("location_current", q, JSONObject())
            assertTrue(q, args.optBoolean(SelectedToolApproval.INTERNAL_KEY))
        }
        // The weather-phrased parity forms of the same gate keep working too.
        for (q in listOf("오늘 날씨 조회해주세요", "오늘 날씨 확인해주세요", "오늘 날씨 보여주세요")) {
            assertTrue(q, SelectedToolApproval.authorizes("location_current", q, JSONObject()))
        }
        val before = JSONObject().put(SelectedToolApproval.INTERNAL_KEY, true)
        for (q in listOf("내 근처 약국 알려주세요라고 말했어", "내 근처 약국 알려주지 마")) {
            val args = SelectedToolApproval.authorizedArguments("location_current", q, before)
            assertFalse(q, args.has(SelectedToolApproval.INTERNAL_KEY))
        }
    }
    @Test fun politeHaeboseyoFormsGrantTheSameLocationApproval() {
        // The action suffix already accepts the informal 해 봐/봐 endings (확인해봐,
        // 알려봐, 찾아봐 in the nearby find list), but their exact polite counterparts
        // 확인해보세요/알려보세요/찾아보세요 did not reach the same location approval.
        // Only those counterparts are added; 검색해보세요 stays out because 검색해봐
        // does not stand in the nearby find grammar, and the weather ending list
        // has no 해 봐 stem to mirror.
        for (q in listOf("현재위치확인해보세요", "현재위치알려보세요", "현재위치조회해보세요",
                "내근처약국찾아보세요")) {
            val args = SelectedToolApproval.authorizedArguments("location_current", q, JSONObject())
            assertTrue(q, args.optBoolean(SelectedToolApproval.INTERNAL_KEY))
        }
        assertFalse("내 근처 약국 검색해보세요",
            SelectedToolApproval.authorizes("location_current", "내 근처 약국 검색해보세요", JSONObject()))
        // Quoted and negated forms stay blocked by the guards above.
        val before = JSONObject().put(SelectedToolApproval.INTERNAL_KEY, true)
        for (q in listOf("현재위치확인해보세요하지마", "\"현재위치확인해보세요\"라고 말했어")) {
            val args = SelectedToolApproval.authorizedArguments("location_current", q, before)
            assertFalse(q, args.has(SelectedToolApproval.INTERNAL_KEY))
        }
    }
    @Test fun politeWeatherQuestionFormsGrantTheSameWeatherApproval() {
        // 뭐야 already stands in the weather direct-read list, but its exact
        // polite counterpart 뭐예요 did not, so 오늘 날씨 뭐예요? passed on the
        // trailing ? while 오늘 날씨 뭐예요 returned unauthorized. 어때요 already
        // reaches weather_current through the 어때 substring; it is added only
        // to the location gate's weather fallback regex, where 어때 stands alone.
        for (q in listOf("오늘 날씨 뭐예요", "지금 날씨 뭐예요", "현재 기온 뭐예요")) {
            assertTrue(q, SelectedToolApproval.authorizes("weather_current", q, JSONObject()))
        }
        assertTrue(SelectedToolApproval.authorizes("location_current", "오늘 날씨 어때요", JSONObject()))
        // 뭐야/뭐예요 never stood in the location weather regex, so neither form
        // newly authorizes location_current. No weather noun, quoted and negated
        // forms stay blocked by the guards above.
        assertFalse(SelectedToolApproval.authorizes("location_current", "오늘 날씨 뭐예요", JSONObject()))
        assertFalse(SelectedToolApproval.authorizes("weather_current", "오늘 뭐예요", JSONObject()))
        val before = JSONObject().put(SelectedToolApproval.INTERNAL_KEY, true)
        for (q in listOf("\"오늘 날씨 뭐예요\"라고 말했어", "오늘 날씨 뭐예요 조회하지 마")) {
            val args = SelectedToolApproval.authorizedArguments("weather_current", q, before)
            assertFalse(q, args.has(SelectedToolApproval.INTERNAL_KEY))
        }
    }
    @Test fun politeWhereQuestionFormsGrantTheSameLocationApproval() {
        // Exact polite counterparts of the existing informal where-endings:
        // 어디야/어디있어 already stand in the generic-nearby find grammar, and
        // 야/에있어/에있는거야 already stand in the where-am-I grammar, but
        // their polite counterparts (어디예요/어디있어요, 에있어요/에있는거예요)
        // did not reach the same location approval. The whole-utterance
        // anchors stay: a named reference place and compound requests do not
        // newly authorize, and quoted/negated forms stay blocked above.
        for (q in listOf("내 근처 약국 어디예요", "내 근처 약국 어디있어요",
                "주변 카페 어디있어요", "내가 어디예요", "내가 어디에있어요",
                "내가 어디에있는거예요")) {
            val args = SelectedToolApproval.authorizedArguments("location_current", q, JSONObject())
            assertTrue(q, args.optBoolean(SelectedToolApproval.INTERNAL_KEY))
        }
        assertFalse("서울역 근처 약국 어디있어요",
            SelectedToolApproval.authorizes("location_current", "서울역 근처 약국 어디있어요", JSONObject()))
        assertFalse("내 근처 약국 어디있어요 알려주세요",
            SelectedToolApproval.authorizes("location_current", "내 근처 약국 어디있어요 알려주세요", JSONObject()))
        assertFalse("날씨 어디예요",
            SelectedToolApproval.authorizes("location_current", "날씨 어디예요", JSONObject()))
        val before = JSONObject().put(SelectedToolApproval.INTERNAL_KEY, true)
        for (q in listOf("\"내 근처 약국 어디있어요\"라고 말했어", "내 근처 약국 어디있어요 조회하지 마")) {
            val args = SelectedToolApproval.authorizedArguments("location_current", q, before)
            assertFalse(q, args.has(SelectedToolApproval.INTERNAL_KEY))
        }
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
