// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** One route-title catalogue and deterministic stack transitions. */
internal object CompanionRoutePolicy {
    val titles: Map<String, String> = linkedMapOf(
        "settings" to "설정",
        "feature-controls" to "자동 기능 관리",
        "system-status" to "시스템 현황",
        "app-update" to "앱 업데이트",
        "local-clock" to "타이머 및 스톱워치",
        "about-you" to "개인화 정보",
        "model" to "AI 모델 선택",
        "computer" to "컴퓨터 연결",
        "diagnostics" to "기기 및 진단",
        "voice-settings" to "음성·기억 설정",
        "voice-profiles" to "목소리 및 인물",
        "device-settings" to "안경 설정",
        "content" to "홈 화면 및 콘텐츠",
        "teleprompter" to "프롬프터 자료",
        "agent-api" to "AI 연결 및 동기화",
        "navigation" to "길 안내",
        "display-controls" to "안경 화면 및 오디오",
        "translation" to "실시간 자막",
        "captions" to "실시간 자막",
        "media-captions" to "실시간 자막",
        "korean-wake" to "한국어 호출",
        "korean-glyphs" to "한글 표시 검사",
        "phone-notifications" to "휴대폰 알림",
        "phone-media" to "음악 및 미디어 제어",
        "record-migration" to "기존 기록 가져오기",
    )

    // Internal entry variants focus an existing workspace, not new screens or external links.
    // Each entry has its own saveable navigation state; editable data remains ViewModel-owned.
    private val focusedEntries = mapOf("voice-asr" to "voice-settings", "voice-automation" to "voice-settings",
        "voice-recording" to "voice-settings", "voice-memory" to "voice-settings", "voice-summary" to "voice-settings",
        "content-tasks" to "content", "content-schedule" to "content", "content-weather" to "content",
        "caption-media-start" to "captions", "caption-ambient-start" to "captions", "caption-bilingual-start" to "captions")

    fun voiceCategory(route: String): Int = when (route) {
        "voice-asr" -> 0
        "voice-automation" -> 2
        "voice-recording" -> 3
        "voice-memory" -> 4
        "voice-summary" -> 5
        else -> 1
    }
    fun contentPage(route: String): Int = when (route) {
        "content-tasks" -> 1
        "content-schedule" -> 2
        "content-weather" -> 3
        else -> 0
    }

    // Metadata only: the existing routes own UI, state, data and permission checks.
    // A listed tool can be a shortcut to another canonical workspace.
    enum class Owner { TOOLS, MEMORY, DEVICE, SETTINGS }
    data class Feature(val id: String, val title: String, val owner: Owner, val group: String,
                       val keywords: String, val detail: String, val route: String? = null, val tab: Int? = null) {
        init { require((route == null) != (tab == null)) }
        fun matches(terms: List<String>): Boolean {
            // Preserve the former combined entry as a whole-query alias only.
            // Searching weather alone must not return todo and schedule.
            if (id in setOf("tasks", "schedule", "weather") &&
                terms.filterNot { it == "·" }.joinToString(" ") == "할 일 일정 날씨") return true
            return terms.all { "$group $title $keywords $detail".contains(it, ignoreCase = true) }
        }
    }
    val tools = listOf(
        Feature("captions", "실시간 자막", Owner.TOOLS, "대화 지원", "안경 마이크 · YouTube · 미디어 · 원문 · 번역 · 통역 · 영상 자막 · 주변 대화 자막", "주변 대화 · 영상 · 번역 · 통역", "captions"),
        Feature("teleprompter", "프롬프터", Owner.TOOLS, "대화 지원", "원고 가져오기 · 안경에서 읽기 · 대본 · 가사", "원고 · 음성 따라 읽기", "teleprompter"),
        Feature("navigation", "길 안내", Owner.TOOLS, "생활", "네이버지도 · 카카오 도보 · TMAP · GPX · BRouter · 오프라인 경로 · 내비게이션 · 지도", "네이버지도 · 카카오 · TMAP · GPX · BRouter", "navigation"),
        Feature("weather", "날씨", Owner.TOOLS, "생활", "기온 · 현재 위치 · 동기화", "현재 위치 날씨 · 동기화", "content-weather"),
        Feature("clock", "타이머 · 스톱워치", Owner.TOOLS, "생활", "직접 시작 · 남은 시간 · 정지 · 시간 측정", "", "local-clock"),
        Feature("tasks", "할 일", Owner.TOOLS, "업무", "할 일 목록 · 체크리스트 · TODO", "할 일 목록 · 편집", "content-tasks"),
        Feature("schedule", "일정", Owner.TOOLS, "업무", "일정 확인 · 캘린더 · 약속", "일정 목록 · 편집", "content-schedule"),
        Feature("records", "일상·회의 기록", Owner.MEMORY, "업무", "대화 기록 시작 · 원문 및 요약 보기", "기억 바로가기 · 전사 · 요약", tab = 2),
        Feature("media", "음악 및 미디어 제어", Owner.TOOLS, "미디어", "현재 곡 · 재생 · 일시 정지 · 이전 · 다음", "음악 · 미디어 · 플레이어 · 음성 제어", "phone-media"),
        Feature("wake", "한국어 호출", Owner.SETTINGS, "다른 작업공간", "내 호출어 설정 · 듣기 시작/중지", "음성 및 호출 바로가기", "korean-wake"),
        Feature("display", "안경 화면 및 오디오", Owner.DEVICE, "다른 작업공간", "현재 표시 · 수신 상태 · 중지", "기기 바로가기", "display-controls"),
    )
    val voiceSettings = listOf(
        Feature("language", "음성·답변 언어", Owner.SETTINGS, "음성 및 호출", "내장 음성 모델 · 언어 · 기억 및 요약", "입력 언어 · 답변 언어 · 음성 재생", "voice-settings"),
        Feature("asr", "음성 인식 모델", Owner.SETTINGS, "음성 및 호출", "ASR · 자막 · 음성 모델", "안경 인식 · 고유명사 · 자막", "voice-asr"),
        Feature("automation", "호출·집중 모드 및 힌트", Owner.SETTINGS, "자동화 및 알림", "기본 호출 · 알림 · 실시간 힌트", "호출 정책 · 집중 모드 · 힌트", "voice-automation"),
        Feature("retention", "녹음 보존 및 화자", Owner.SETTINGS, "기억 및 개인정보", "녹음 · 음성 · 화자 · 기록 · 보존", "보존 · 감도 · 화자 구분", "voice-recording"),
        Feature("memory", "기억 추천 및 개인화", Owner.SETTINGS, "기억 및 개인정보", "기억 · 개인화 · 추천", "관련 기록 추천 · 개인화", "voice-memory"),
        Feature("summary", "기록 요약 모델", Owner.SETTINGS, "기억 및 개인정보", "기록 · 요약 · 모델", "요약 모델 · 기억 정리", "voice-summary"),
    )

    fun title(target: String, validation: Boolean = false): String? =
        titles[focusedEntries[target] ?: target] ?: if (validation && target == "external-hud") "외부 텍스트 안경 표시" else null

    fun open(stack: List<String>, target: String, validation: Boolean = false): List<String> {
        if (title(target, validation) == null) return stack
        val canonical = if (target in setOf("translation", "media-captions")) "captions" else target
        val existing = stack.indexOfFirst { it == canonical || (canonical == "captions" && it in setOf("translation", "media-captions")) }
        return if (existing >= 0) stack.take(existing) + canonical else stack + canonical
    }

    fun back(stack: List<String>): List<String> = stack.dropLast(1)
    fun removed(previous: List<String>, next: List<String>): List<String> = previous.filterNot { it in next }
}
