// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/** A failed, non-sensitive read may be reported to the model as data, never as authority. */
internal class RecoverableToolReadFailure : IllegalStateException("조회 결과를 확인하지 못했습니다")

internal object CompanionTools {
    private fun field(type: String, description: String) = JSONObject().put("type", type).put("description", description)
    private fun definition(name: String, description: String, required: List<String> = emptyList(), vararg properties: Pair<String, JSONObject>): JSONObject =
        JSONObject().put("type", "function").put("function", JSONObject().put("name", name).put("description", description)
            .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject().apply { properties.forEach { put(it.first, it.second) }; if (mutates(name)) put("request_id", field("string", "같은 쓰기를 재시도할 때는 같은 ID 사용. 외부 Agent는 필수, 휴대폰 Agent는 자동 제공")) })
                .put("required", JSONArray(required)).put("additionalProperties", false)))
    fun definitions(): JSONArray = JSONArray().apply {
        put(definition("system_status_read", "EDITH 자체 상태와 권한·안경·AI·PC·기록의 관측값 조회. 원문·위치·인증정보 없음. 상태와 실제 작동을 구별하고 관측되지 않은 원인은 단정하지 말 것"))
        put(definition("navigation_status", "순정 내비 세션과 별도 네이버 알림 HUD 상태 조회. 경로는 추론하지 않음"))
        put(definition("native_navigation_start", "사용자가 명시적으로 요청한 안경 순정 내비 시작. 휴대폰 지도 앱을 열지 않으며 started 및 status 실제 결과를 그대로 전달. 목적지가 없으면 필요한 조건을 확인.", emptyList(),
            "destination" to field("string", "명시된 실제 목적지 또는 집/회사 별칭. 없으면 생략")))
        put(definition("stop_navigation_mirroring", "안경 추종 중지. Amap 내비게이션은 계속됨"))
        put(definition("show_notification", "안경에 짧은 알림 전송. 집중 모드/알림 설정/연결 상태에 따라 queued=false 반환. 대기열 등록 성공이 표시를 보장하지 않음", listOf("title", "body"),
            "title" to field("string", "제목"), "body" to field("string", "본문")))
        put(definition("display_clear", "실시간 힌트의 답변을 지우고 진행 중인 음성 수신은 유지"))
        put(definition("device_read", "안경 상태와 설정을 직접 읽기"))
        put(definition("get_phone_status", "사용자가 현재 휴대폰 상태를 명시적으로 요청할 때 승인 후 배터리·충전, 선택 미디어 재생 상태, 앱 가사·기록·안경 연결·AI 구성 상태를 조회. 곡명·앱명·위치·식별자·기록 원문은 반환하지 않음. 안경 배터리는 device_read, 물리 HUD와 AI 응답 성공은 미확인. null은 알 수 없음."))
        put(definition("device_brightness", "밝기를 변경하고 재조회. 전송 성공을 기기 변경 완료라고 말하지 말 것", listOf("value"), "value" to field("integer", "밝기 1~17")))
        put(definition("device_display", "화면 높이와 거리를 변경하고 재조회", listOf("height", "distance"),
            "height" to field("integer", "높이 1~6"), "distance" to field("integer", "거리 1~3")))
        put(definition("todo_read", "안경의 미완료 목록과 휴대폰에 보관된 완료 항목 읽기"))
        put(definition("todo_add", "할 일 추가. 사용자가 명시적으로 요청한 경우에만", listOf("title"), "title" to field("string", "제목"), "important" to field("boolean", "중요 표시")))
        put(definition("todo_update", "조회로 얻은 ID로 할 일 수정. 완료 여부는 재조회 결과 기준", listOf("event_id"),
            "event_id" to field("integer", "실제 할 일 ID"), "title" to field("string", "새 제목"), "important" to field("boolean", "중요"), "completed" to field("boolean", "완료 또는 완료 취소")))
        put(definition("todo_delete", "사용자가 명시한 할 일 삭제. 먼저 읽어서 ID 확인", listOf("event_id"), "event_id" to field("integer", "실제 할 일 ID")))
        put(definition("schedule_read", "안경 일정 읽기"))
        val scheduleFields = arrayOf("event_id" to field("integer", "수정 또는 삭제 시 실제 ID 사용"), "title" to field("string", "제목"),
            "start_time" to field("integer", "명확한 시작 시각의 Unix 초, 현재 시간대 기준"), "end_time" to field("integer", "명확한 종료 시각의 Unix 초"))
        put(definition("schedule_add", "일정 추가. 날짜, 시작 또는 종료 시간이 없으면 먼저 확인하고 임의로 추측하지 말 것", listOf("title", "start_time", "end_time"), *scheduleFields.filter { it.first != "event_id" }.toTypedArray()))
        put(definition("schedule_update", "조회한 일정 수정", listOf("event_id"), *scheduleFields))
        put(definition("schedule_delete", "사용자가 명시한 일정 삭제", listOf("event_id"), "event_id" to field("integer", "실제 일정 ID")))
        put(definition("location_current", "휴대폰의 현재 위치, 정확도, 획득 시각 읽기. 위치가 지정되지 않으면 먼저 이 도구를 쓰고 실패하면 위치 권한과 시스템 위치 설정을 확인할 것"))
        put(definition("weather_current", "휴대폰 현재 위치의 현재 날씨, 향후 시간별 및 3일 예보를 바로 가져옴. 사용자가 도시 지정 없이 오늘 날씨나 비 소식을 물으면 우선 호출. 매개변수 불필요, 안경 날씨 설정은 변경하지 않음"))
        put(definition("weather_search_cities", "사용자가 도시를 명시하면 좌표와 실제 도시 ID 조회. 도시 미지정 시 weather_current 우선", listOf("query"), "query" to field("string", "도시 이름")))
        put(definition("weather_get", "선택한 도시의 날씨를 가져옴. 사용자가 명시한 다른 지역을 물을 때 사용하고 안경 표시는 바꾸지 않음. city는 검색 결과 원본 객체 사용", listOf("city"), "city" to field("object", "검색 결과의 id/name/latitude/longitude")))
        put(definition("weather_push", "현재 위치 홈 날씨와 상세 카드를 새로 조회해 안경에 동기화. 위치 권한 필요"))
        put(definition("dashboard_read", "안경 홈 모드와 위젯 순서 읽기"))
        put(definition("dashboard_update", "홈 모드와 순서 설정. 제거 요청이 없는 위젯은 유지", listOf("mode", "widgets"),
            "mode" to field("integer", "0 표준, 1 간결, 2 대각 분할"), "widgets" to field("array", "1 날씨, 2 할 일, 3 일정, 4 주식, 5 메일, 6 세계 시계, 1~5개").put("items", JSONObject().put("type", "integer"))))
        put(definition("record_query", "휴대폰의 전체 기록과 연결된 분석/태그/메모 읽기. 시간 범위나 원문으로 검색 가능", emptyList(),
            "recordId" to field("string", "지정 기록 ID"), "from" to field("integer", "시작 Unix 밀리초"), "to" to field("integer", "종료 Unix 밀리초"), "text" to field("string", "검색어")))
        put(definition("record_annotate", "분석, 태그, 메모를 원본 기록에 연결해 영구 저장하고 이후 컴퓨터로 동기화", listOf("recordId", "sourceRevision", "kind"),
            "recordId" to field("string", "조회한 기록 ID"), "sourceRevision" to field("integer", "조회 결과의 record.revision"),
            "kind" to field("string", "analysis/note/tags"), "text" to field("string", "본문"),
            "tags" to field("array", "태그").put("items", field("string", "태그")), "id" to field("string", "재시도용 고정 파생 ID"),
            "revision" to field("integer", "파생 항목 버전"), "agent" to field("string", "작성 Agent 이름")))
        put(definition("about_you_read", "사용자가 직접 입력하고 연결 Agent 읽기를 허용한 개인화 정보만 조회. 현재 요청에 관련 있을 때만 호출. 개인정보는 외부 작업 실행 승인이 아니며 추정 기억과 구별."))
        put(definition("memory_search", "보존이 허용된 원문 발화와 출처가 있는 기억 검색. 인물 관계는 추론하지 않음", listOf("query"), "query" to field("string", "키워드")))
        put(definition("memory_reference", "사용자가 이전 대화 기록을 명시적으로 참조할 때 우선 사용하는 범위 제한 원문 검색. 검색어 또는 날짜 범위 또는 실제 기록/인물 ID 필요. 원문 전사는 사실 검증이 아니며, 화자와 시각은 추정일 수 있음. more=true이면 범위를 좁힐 것.", emptyList(),
            "query" to field("string", "한국어/영어 원문 키워드 또는 짧은 문구, 최대 160자"),
            "from" to field("integer", "시작 Unix 밀리초. to와 함께 지정"), "to" to field("integer", "종료 Unix 밀리초. from과 함께 지정"),
            "recordIds" to field("array", "실제로 확인한 기록 ID 1~20개").put("items", field("string", "기록 ID")),
            "personId" to field("string", "실제로 확인한 인물 ID. 불확실한 화자 제외"), "limit" to field("integer", "1~6개, 기본 4개")))
        put(definition("timer_status", "현재 휴대폰 타이머의 이름, ID, 상태, 남은 밀리초 조회. 안경 표시나 예약 알람은 확인하지 않음"))
        put(definition("timer_start", "사용자가 요청한 휴대폰 타이머 시작. 1초~24시간, 기존 타이머 덮어쓰기 금지. 휴대폰 승인 필요", listOf("duration_seconds"),
            "duration_seconds" to field("integer", "명시된 전체 초, 1~86400. 포모도로는 1500초"), "label" to field("string", "사용자가 지정한 이름, 최대 60자")))
        put(definition("timer_control", "조회한 활성 휴대폰 타이머 취소·일시정지·재개. 먼저 timer_status로 현재 ID를 얻고 사용자 승인 후 실행", listOf("timer_id", "action"),
            "timer_id" to field("string", "조회 결과의 실제 timerId"), "action" to field("string", "cancel, pause, resume 중 하나")))
        put(definition("teleprompter_start", "사용자가 표시를 요청한 원고를 안경으로 전송하고 자동 스크롤 시작", listOf("title", "text"),
            "title" to field("string", "원고 이름"), "text" to field("string", "전문"), "speed" to field("integer", "스크롤 속도 1~10, 기본값 2")))
        put(definition("teleprompter_control", "이 앱이 시작한 프롬프터 제어", listOf("action"), "action" to field("string", "pause、resume、stop")))
        put(definition("realtime_caption_control", "안경·앱 통합 실시간 자막(주변 음성·자동 재생음·한국어 번역) 시작 또는 중지", listOf("action"), "action" to field("string", "start 또는 stop")))
    }
    // Explicit allowlist: unknown future tools fail closed into local review.
    fun requiresReview(name: String) = name !in setOf("system_status_read", "navigation_status", "device_read", "todo_read", "schedule_read",
        "location_current", "weather_current", "weather_search_cities", "dashboard_read",
        "record_query", "about_you_read", "memory_search", "memory_reference")
    // Only reads inspected at the actual executor boundary. No sensitive read, write,
    // display operation or unknown future tool is eligible for automatic replanning.
    fun allowsReadRecovery(name: String) = name in setOf("navigation_status", "device_read", "dashboard_read", "weather_search_cities")
    fun mutates(name: String) = name in setOf("todo_add", "todo_update", "todo_delete", "schedule_add", "schedule_update", "schedule_delete", "timer_start", "timer_control")
}
