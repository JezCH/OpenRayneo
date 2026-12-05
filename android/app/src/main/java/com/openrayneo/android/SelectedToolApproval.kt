// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject

/** This is not a provider-supplied grant. Only a decoded tool proposal for the
 * current explicit phone/native conversation can get the local marker.
 * The selected executor strips it before admission, arguments and receipts.
 * Passive hints, external agents and other sensitive reads retain their policy. */
internal object SelectedToolApproval {
    const val INTERNAL_KEY = "_localExplicitToolAuthorization"
    private val selectedSensitive = setOf("memory_reference", "about_you_read",
        "location_current", "weather_current", "todo_read", "schedule_read")
    private val narrowlyAuthorized = setOf("location_current", "weather_current", "native_navigation_start")

    private fun compact(text: String): String = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
        .lowercase(java.util.Locale.ROOT).filterNot(Char::isWhitespace)
    /** A requested location read is not arbitrary external code execution. The
     * current explicit turn authorizes a built-in lookup, including the
     * position needed for a walking route or nearby search. No historical text,
     * passive hint, quoted example or refusal can grant it. */
    private fun requestsLocation(q: String): Boolean {
        if (listOf("gps원리", "지피에스원리", "gps정의", "gps란", "gps기능", "gps설정", "gps사용법",
            "gps작동원리", "gps정확도", "gps오차", "gps기술", "gps방법", "위치권한", "위치서비스",
            "켜져있는지", "꺼져있는지", "활성화여부", "설정상태", "gps상태", "지피에스상태",
            "gpsenabled", "gpsstatus", "locationpermission").any { q.contains(it) }) return false
        val direct = listOf("알려", "조회", "확인", "찾아", "검색", "어디", "보여", "가져", "불러",
            "찍어", "측정", "파악", "받아", "뭐야", "어때", "어떻게돼", "what", "where", "check", "show", "get", "tell", "find").any { q.contains(it) }
        val target = listOf("gps위치", "지피에스위치", "지피에스좌표", "gpslocation", "gpscoordinates", "gpsfix", "현재위치", "현위치", "내위치", "지금위치", "휴대폰위치",
            "핸드폰위치", "폰위치", "위치조회", "위치확인", "위치알려", "내좌표", "현재좌표", "gps좌표",
            "위도경도", "지금어디", "내가어디", "여기가어디", "여기어디", "내가있는곳",
            "currentlocation", "mylocation", "whereami", "mycoordinates").any { q.contains(it) }
        // A bare GPS command is a fix request only when the entire command matches.
        // Merely mentioning GPS plus a generic read verb is not location authority.
        val gpsFix = Regex("^(?:현재|지금|내|휴대폰|핸드폰)?(?:gps|지피에스)(?:를|을)?(?:조회|확인|찍어|가져와|알려|보여|측정|받아)(?:해줘|해주세요|해봐|해|줘|주세요|봐)?[?.!]*$").matches(q) ||
            Regex("^(?:please)?(?:get|show|check|find)(?:my|current)?(?:gpsfix|gpslocation|gpscoordinates)[?.!]*$").matches(q)
        // "강남역 근처" does not require the wearer's own location. Only a
        // current-position relative or unqualified leading proximity request does.
        val nearby = listOf("내근처", "내주변", "지금근처", "여기근처", "이근처", "이주변",
            "내게가까운", "nearme").any { q.contains(it) } ||
            listOf("근처", "주변", "가까운", "가장가까운", "인근", "nearby", "closest").any { q.startsWith(it) } ||
            Regex("^(?:please)?(?:find|showme|searchfor|lookfor|get|whereis|whereare)(?:the)?(?:nearby|closest|nearest).+").matches(q)
        // Current-position weather questions may need the same built-in read.
        // A named city does not grant the wearer's location.
        val currentWeather = q in setOf("오늘날씨", "지금날씨", "현재날씨") ||
            listOf("오늘날씨", "지금날씨", "현재날씨", "우리동네날씨").any { q.startsWith(it) } && direct
        return gpsFix || (direct && (target || nearby)) || currentWeather ||
            q in setOf("gps조회", "지피에스조회", "현재위치", "현위치", "내위치", "현재좌표", "내좌표", "whereami")
    }

    fun authorizes(name: String, question: String, args: JSONObject): Boolean {
        val q = compact(question)
        if (q.isBlank() || q.length > 400 || q.any { it in "\"“”‘’" }) return false
        // Quoted instructions and negated requests must not become permissions.
        if (listOf("하지마", "하지말", "금지", "하지않", "조회하지", "알리지마", "보내지", "공유하지", "don't", "do not", "예시", "인용", "라는말", "뜻이", "무슨뜻", "설명", "라고했", "이라면", "만약").any { q.contains(compact(it)) }) return false
        val directRead = listOf("알려", "조회", "확인", "찾아", "어디", "뭐야", "어때", "어떻게돼", "보여",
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

    /** Missing location intent must never turn into a redundant GPS approval card.
     * This is checked at the selected-model executor boundary before submitting a task.
     * Other sensitive tools retain their existing review behavior. */
    fun canSubmitSelected(name: String, explicitlyAuthorized: Boolean): Boolean =
        name != "location_current" || explicitlyAuthorized

    fun requiresReview(name: String, selectedModel: Boolean, explicitlyAuthorized: Boolean): Boolean {
        if (selectedModel && explicitlyAuthorized && name in narrowlyAuthorized) return false
        return CompanionTools.requiresReview(name) || (selectedModel && name in selectedSensitive)
    }

    fun label(name: String): String = when (name) {
        "native_navigation_start" -> "안경 길 안내 시작"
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
        "teleprompter_start" -> "프롬프터 시작"
        "teleprompter_control" -> "프롬프터 제어"
        else -> if (name == "외부 Agent 요청") name else "기기 도구 요청"
    }
}
