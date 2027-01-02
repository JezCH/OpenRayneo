// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject

/** This is not a provider-supplied grant. Only a decoded tool proposal for the
 * current explicit phone/native conversation can get the local marker.
 * The selected executor strips it before admission, arguments and receipts.
 * Passive hints, external agents and other sensitive reads retain their policy. */
internal class SelectedLocationIntentMissing : IllegalStateException("현재 요청에 내 위치 조회가 필요하다고 확인되지 않았습니다. 위치를 조회하지 않았습니다.")

internal object SelectedToolApproval {
    const val INTERNAL_KEY = "_localExplicitToolAuthorization"
    private val selectedSensitive = setOf("memory_reference", "about_you_read",
        "location_current", "weather_current", "todo_read", "schedule_read")
    private val narrowlyAuthorized = setOf("location_current", "weather_current", "native_navigation_start")

    private fun compact(text: String): String = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
        .lowercase(java.util.Locale.ROOT).filterNot(Char::isWhitespace)
    /** Whole current-position requests, not arbitrary GPS settings or named origins. */
    private fun requestsLocation(q: String): Boolean {
        val text = q.trimEnd('?', '.', '!', '？', '。', '！')
        if (listOf("설정", "권한", "상태", "정확도", "오차", "원리", "사용법", "방법", "기술",
                "켜져", "꺼져", "활성화여부", "수신여부", "settings", "permission",
                "status", "enabled", "accuracy", "howdoes").any { text.contains(it) }) return false
        val action = "(?:조회|확인|찍어|가져와|알려|보여|측정|받아|파악|알고싶어)(?:해줘|해주세요|해봐|해보세요|해|줘|주세요|보세요|봐)?"
        val target = "(?:(?:지금|현재)?(?:내|나의|휴대폰|핸드폰|폰)?(?:현재위치|현위치|위치|좌표|gps(?:위치|좌표)?|지피에스(?:위치|좌표)?|위도경도))"
        if (Regex("^" + target + "(?:를|을)?(?:" + action + ")?$").matches(text) ||
            Regex("^(?:please)?(?:get|show|check|find|tellme)(?:my|current)?(?:gpsfix|gpslocation|gpscoordinates|currentlocation|mylocation|mycoordinates)$").matches(text) ||
            text in setOf("whereami", "지금어디", "내가어디", "여기가어디", "여기어디", "내가있는곳") ||
            Regex("^(?:whatis|whats|whereis)(?:mycurrentlocation|mycurrentposition|mylocation|myposition|mygpslocation|mygpscoordinates)$").matches(text) ||
            Regex("^whereami(?:rightnow|currently|now)$").matches(text) ||
            Regex("^(?:지금|현재)?(?:내가|나는|난|여기가|여기)?어디(?:야|예요|인지|에있어|에있어요|에있는지|에있는거야|에있는거예요|에있니|있는지)?(?:" + action + ")?$").matches(text)) return true
        if (listOf("기준", "에서", "까지", "인근의", "근처의").any { text.contains(it) }) return false
        val generic = "(?:약국|편의점|병원|식당|음식점|카페|주유소|화장실|주차장|버스정류장|지하철역|은행|마트)"
        val find = "(?:을|를|이|가)?(?:찾아줘|찾아봐|찾아보세요|찾아주세요|검색해줘|검색해주세요|알려줘|알려주세요|보여줘|보여주세요|어디야|어디예요|어디있어|어디있어요)?"
        // Generic nearby requests have no alternative reference place.
        if (Regex("^(?:내근처|내주변|지금근처|여기근처|이근처|이주변|내게가까운|근처|주변|가까운|가장가까운|인근)" + generic + find + "$").matches(text)) return true
        val englishGeneric = "(?:pharmacy|pharmacies|cafe|cafes|restaurant|restaurants|hospital|hospitals|conveniencestore|conveniencestores|parking|gasstation|gasstations|restroom|restrooms)"
        if (Regex("^(?:please)?(?:find|showme|searchfor|lookfor|get|whereis|whereare)(?:the)?(?:nearby|closest|nearest)" + englishGeneric + "$").matches(text) ||
            Regex("^(?:please)?(?:find|showme|searchfor|lookfor|get|whereis|whereare)(?:the)?" + englishGeneric + "nearme$").matches(text)) return true
        return Regex("^(?:오늘|지금|현재|우리동네)?날씨(?:를|는|가)?(?:알려줘|알려주세요|확인해줘|확인해주세요|어때|어때요|조회해줘|조회해주세요|보여줘|보여주세요)?$").matches(text)
    }

    fun authorizes(name: String, question: String, args: JSONObject): Boolean {
        val q = compact(question)
        if (q.isBlank() || q.length > 400 || q.any { it in "\"“”‘’" }) return false
        // Quoted instructions and negated requests must not become permissions.
        if (listOf("하지마", "하지말", "금지", "하지않", "조회하지", "알리지마", "보내지", "공유하지", "don't", "do not", "예시", "인용", "라는말", "뜻이", "무슨뜻", "설명", "라고했", "이라면", "만약").any { q.contains(compact(it)) }) return false
        val directRead = listOf("알려", "조회", "확인", "찾아", "어디", "뭐야", "뭐예요", "어때", "어떻게돼", "보여",
            "where", "what", "check", "show", "get", "tell").any { q.contains(it) }
        return when (name) {
            "location_current" -> requestsLocation(q) || NavigationIntentPolicy.parse(question).startRequest
            "weather_current" -> (directRead || q.endsWith("?") || q in setOf("오늘날씨", "지금날씨", "현재날씨", "날씨")) && listOf("날씨", "기온", "온도", "강수", "비와", "비오", "비가", "비올", "우산",
                "눈와", "눈오", "weather", "temperature", "forecast").any { q.contains(it) }
            "native_navigation_start" -> {
                // Match the very same independently checked destination contract as
                // SelectedModelToolTransport.decode; do not invent a place or provider.
                val request = NativeDirectNavigationPolicy.decode(
                    JSONObject().put("route", "native_navigation").put("destination", args.optString("destination")).toString(), question)
                // Broad model proposals retain the normal review path. The
                // no-review exception requires the whole parsed current destination,
                // not an arbitrary substring of a longer place or request.
                val intent = NavigationIntentPolicy.parse(question)
                request != null && !request.naverRequested && !q.contains("카카오") &&
                    intent.startRequest && intent.destination?.let { compact(it) == compact(request.destination) } == true
            }
            else -> false
        }
    }

    fun authorizedArguments(name: String, question: String, args: JSONObject): JSONObject =
        JSONObject(args.toString()).apply {
            remove(INTERNAL_KEY)
            if (authorizes(name, question, args)) put(INTERNAL_KEY, true)
        }

    fun canSubmitSelected(name: String, explicitlyAuthorized: Boolean): Boolean =
        name != "location_current" || explicitlyAuthorized

    fun requiresReview(name: String, selectedModel: Boolean, explicitlyAuthorized: Boolean): Boolean {
        if (selectedModel && explicitlyAuthorized && name in narrowlyAuthorized) return false
        return CompanionTools.requiresReview(name) || (selectedModel && name in selectedSensitive)
    }

    fun label(name: String): String = when (name) {
        "native_navigation_start" -> "안경 길 안내 시작"
        "system_status_read" -> "EDITH 시스템 상태 조회"
        "navigation_status" -> "길 안내 상태 조회"
        "stop_navigation_mirroring" -> "알림 길 안내 중지"
        "location_current" -> "현재 위치 조회"
        "weather_current" -> "현재 날씨 조회"
        "weather_push" -> "안경 날씨 업데이트"
        "weather_search_cities" -> "날씨 지역 검색"
        "weather_get" -> "지역 날씨 조회"
        "todo_read" -> "할 일 조회"
        "todo_add" -> "할 일 추가"
        "todo_update" -> "할 일 수정"
        "todo_delete" -> "할 일 삭제"
        "schedule_read" -> "일정 조회"
        "schedule_add" -> "일정 추가"
        "schedule_update" -> "일정 수정"
        "schedule_delete" -> "일정 삭제"
        "device_read" -> "안경 상태 조회"
        "get_phone_status" -> "휴대폰 현재 상태 조회 · 상태 요약 전달"
        "device_brightness" -> "밝기 조절"
        "device_display" -> "화면 설정"
        "dashboard_read" -> "대시보드 조회"
        "dashboard_update" -> "대시보드 변경"
        "memory_reference" -> "기억 참조"
        "memory_search" -> "기억 검색"
        "about_you_read" -> "개인화 정보 조회"
        "record_query" -> "기록 조회"
        "record_annotate" -> "기록 수정"
        "show_notification" -> "안경 알림 표시"
        "display_clear" -> "안경 화면 정리"
        "timer_status" -> "휴대폰 타이머 조회"
        "timer_start" -> "휴대폰 타이머 시작"
        "timer_control" -> "휴대폰 타이머 제어"
        "teleprompter_start" -> "프롬프터 시작"
        "teleprompter_control" -> "프롬프터 제어"
        "realtime_caption_control" -> "실시간 자막 제어"
        RemoteMcpWorkspace.TASK -> "외부 도구 실행"
        PcDelegation.TASK -> "PC 업무 위임 · 별도 Codex 계정"
        else -> if (name == "외부 Agent 요청") name else "기기 도구 요청"
    }
}
