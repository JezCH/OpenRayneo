// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** One route-title catalogue and deterministic stack transitions. */
internal object CompanionRoutePolicy {
    // Stable IDs retain legacy feature callbacks and saved-state keys.
    const val ASSISTANT = 0
    const val WORK = 1
    const val KNOWLEDGE = 2
    const val TOOLS = 3
    const val SYSTEM = 4 // legacy callback / restored selection; never a bottom tab
    const val NEXUS = 5
    const val HOME = 6 // new workspace; original IDs remain stable for callers
    val workspaces = listOf(HOME to "메인", ASSISTANT to "EDITH", TOOLS to "기능",
        KNOWLEDGE to "기록", NEXUS to "Nexus")
    fun workspaceTitle(id: Int) = workspaces.firstOrNull { it.first == id }?.second
        ?: when (id) { SYSTEM -> "시스템 관리"; WORK -> "업무"; else -> "메인" }

    // Preserve the previous Home/chat saveable keys and migrate the old
    // multiplexed tab exactly once. Work remains a detail, not a sixth tab.
    fun restoredWorkspace(tab: Int, oldAssistantChat: Boolean, migrated: Boolean): Int = when {
        tab == SYSTEM || tab == WORK -> HOME
        !migrated && tab == ASSISTANT && !oldAssistantChat -> HOME
        workspaces.any { it.first == tab } -> tab
        else -> HOME
    }
    fun workspaceStateKey(tab: Int): Any = when (tab) {
        HOME -> ASSISTANT
        ASSISTANT -> "assistant-chat"
        else -> tab
    }

    val titles: Map<String, String> = linkedMapOf(
        "settings" to "시스템 관리",
        "work" to "업무",
        "feature-controls" to "자동 기능 관리",
        "system-status" to "시스템 현황",
        "nexus" to "Nexus",
        "device-overview" to "기기 관리",
        "follow-up-inbox" to "추천 일정 및 할 일",
        "app-update" to "앱 업데이트",
        "local-clock" to "타이머 및 스톱워치",
        "about-you" to "개인화 정보",
        "model" to "AI 모델 선택",
        "computer" to "컴퓨터 연결",
        "diagnostics" to "기기 및 진단",
        "voice-settings" to "음성·기억 설정",
        "voice-profiles" to "목소리 및 인물",
        "device-settings" to "안경 설정",
        "content" to "안경 대시보드",
        "teleprompter" to "프롬프터 자료",
        "agent-api" to "AI 연결 및 동기화",
        "navigation" to "길 안내",
        "connection" to "안경 연결 관리",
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
    private val focusedEntries = mapOf("voice-asr" to "voice-settings", "content-tasks" to "content",
        "voice-alerts" to "voice-settings", "voice-focus" to "voice-settings", "voice-output" to "voice-settings", "voice-recording" to "voice-settings",
        "voice-memory" to "voice-settings", "voice-summary" to "voice-settings",
        "content-schedule" to "content", "content-weather" to "content",
        "caption-media-start" to "captions", "caption-ambient-start" to "captions", "caption-bilingual-start" to "captions")

    // The focused entries select the same existing workspace and ViewModel data.
    fun isVoiceEntry(target: String): Boolean = target == "voice-settings" || focusedEntries[target] == "voice-settings"

    fun voiceCategory(target: String): Int = when (target) {
        "voice-asr" -> 0
        "voice-alerts" -> 2
        "voice-recording" -> 3
        "voice-memory" -> 4
        "voice-summary" -> 5
        "voice-focus" -> 6
        "voice-output" -> 7
        else -> 1
    }

    fun voiceCategoryTitle(category: Int): String? = when (category) {
        0 -> "음성 인식 모델"
        1 -> "언어 및 음성 재생"
        2 -> "기본 AI 호출"
        3 -> "녹음·화자 설정"
        4 -> "기억·개인화 설정"
        5 -> "기록 요약 모델"
        6 -> "자동화·집중 모드"
        7 -> "안경 답변 표시"
        else -> null
    }

    fun contentPage(target: String): Int = when (target) {
        "content-tasks" -> 1
        "content-schedule" -> 2
        "content-weather" -> 3
        else -> 0
    }

    // Metadata only. The UI owns callbacks, and the service owns readiness and permission checks.
    enum class Owner { ASSISTANT, KNOWLEDGE, WORK, FUNCTION, SYSTEM, NEXUS }
    data class Entry(val group: String, val title: String, val aliases: String, val detail: String)
    data class Feature(val id: String, val owner: Owner, val route: String? = null, val tab: Int? = null,
                       val tool: Entry? = null, val setting: Entry? = null) {
        init { require((route == null) != (tab == null)) }
    }
    val features = listOf(
        Feature("assistant", Owner.ASSISTANT, tab = ASSISTANT),
        Feature("work", Owner.WORK, route = "work"),
        Feature("system-management", Owner.SYSTEM, route = "settings"),
        Feature("nexus", Owner.NEXUS, tab = NEXUS),
        Feature("captions", Owner.FUNCTION, route = "captions", tool = Entry("대화·언어", "실시간 자막", "자막 안경 마이크 YouTube 미디어 원문 번역 통역 영상 자막 주변 대화 자막", "주변 대화 · 영상 · 번역 · 통역")),
        Feature("teleprompter", Owner.FUNCTION, route = "teleprompter", tool = Entry("대화·언어", "프롬프터", "생활 및 업무 원고 가져오기 안경에서 읽기 대본", "원고 · 음성 따라 읽기"), setting = Entry("연결 기기", "프롬프터 원고함", "원고 읽기", "")),
        Feature("navigation", Owner.FUNCTION, route = "navigation", tool = Entry("이동·위치", "길 안내", "생활 및 업무 네이버지도 카카오 도보 TMAP GPX BRouter 오프라인 경로 내비게이션 지도", "네이버지도 · 카카오 · TMAP · GPX · BRouter")),
        Feature("content-weather", Owner.FUNCTION, route = "content-weather", tool = Entry("정보·학습", "날씨", "생활 및 업무 현재 위치 도시 예보 날씨 관리 기온 동기화", "현재 위치 · 도시 · 날씨")),
        Feature("local-clock", Owner.FUNCTION, route = "local-clock", tool = Entry("시간·계산", "타이머 · 스톱워치", "생활 및 업무 직접 시작 남은 시간 정지 시간 측정", "")),
        Feature("content-tasks", Owner.WORK, route = "content-tasks", tool = Entry("업무 바로가기", "할 일", "생활 및 업무 할 일 목록 할 일 관리 TODO 체크리스트", "")),
        Feature("content-schedule", Owner.WORK, route = "content-schedule", tool = Entry("업무 바로가기", "일정", "생활 및 업무 일정 확인 달력 캘린더 약속", "")),
        Feature("records", Owner.KNOWLEDGE, tab = KNOWLEDGE, tool = Entry("기록", "일상·회의 기록", "AI 및 기록 대화 기록 시작 원문 및 요약 보기 records memory", "기억 바로가기 · 전사 · 요약")),
        Feature("phone-media", Owner.FUNCTION, route = "phone-media", tool = Entry("미디어·여가", "음악 및 미디어 제어", "생활 및 업무 현재 곡 재생 일시 정지 이전 다음 가사 LRC", "음악 · 미디어 · 플레이어 · 음성 제어")),
        Feature("korean-wake", Owner.SYSTEM, route = "korean-wake", tool = Entry("시스템 바로가기", "한국어 호출", "AI 및 기록 내 호출어 설정 듣기 시작 중지", "음성 및 호출 바로가기"), setting = Entry("자동화 및 알림", "한국어 호출어", "깨우기 듣기 시작 중지", "")),
        Feature("display-controls", Owner.SYSTEM, route = "display-controls", tool = Entry("시스템 바로가기", "안경 화면 및 오디오", "안경 확인 현재 표시 수신 상태 중지", "기기 바로가기")),
        Feature("model", Owner.SYSTEM, route = "model", setting = Entry("AI 및 서비스", "모델 선택", "GPT ChatGPT API 구독 로컬 모델", "")),
        Feature("computer", Owner.SYSTEM, route = "computer", setting = Entry("AI 및 서비스", "컴퓨터 연결", "컴퓨터 Codex PC Codex 작업", "")),
        Feature("agent-api", Owner.SYSTEM, route = "agent-api", setting = Entry("AI 및 서비스", "AI 연결 · DSH Go", "DSH Go MCP Agent USB 토큰", "")),
        Feature("voice-asr", Owner.SYSTEM, route = "voice-asr", setting = Entry("입력 및 출력", "음성 인식 모델", "ASR STT 한국어 인식 안경 마이크 자막 전문용어", "안경 마이크 · 자막 · 전문용어")),
        Feature("voice-settings", Owner.SYSTEM, route = "voice-settings", setting = Entry("입력 및 출력", "언어 및 음성 재생", "TTS 이어폰 속도 음성 출력 음성·기억 설정 내장 음성 모델 언어 기억 및 요약", "질문·답변 언어 및 출력 경로")),
        Feature("feature-controls", Owner.SYSTEM, route = "feature-controls", setting = Entry("자동화 및 알림", "자동 기능 관리", "", "호출 · 힌트 · 기억 · 알림")),
        Feature("voice-alerts", Owner.SYSTEM, route = "voice-alerts", setting = Entry("자동화 및 알림", "기본 AI 호출", "기본 호출 자동 응답 Hey RayNeo", "음성 깨우기 · 자동 응답")),
        Feature("voice-focus", Owner.SYSTEM, route = "voice-focus", setting = Entry("자동화 및 알림", "자동화·집중 모드", "집중 모드 방해 금지 선제적 개입 힌트 자동화 알림 전송", "안경 알림 · 자동 힌트 · 기록 시작 허용")),
        Feature("phone-notifications", Owner.SYSTEM, route = "phone-notifications", setting = Entry("자동화 및 알림", "휴대폰 알림", "본문 표시 알림 전달", "앱별 전달")),
        Feature("voice-memory", Owner.SYSTEM, route = "voice-memory", setting = Entry("데이터 및 보안", "기억 추천 및 개인화", "자동 추천 기억 활용 동의", "기억 추천 범위")),
        Feature("about-you", Owner.KNOWLEDGE, route = "about-you", setting = Entry("데이터 및 보안", "개인화 정보", "About You 나에 대한 정보", "프로필 · 선호 · 관심사")),
        Feature("voice-recording", Owner.SYSTEM, route = "voice-recording", setting = Entry("데이터 및 보안", "녹음 보존 및 화자 분리", "녹음 보존 화자 분리", "기록 · 음성 보존")),
        Feature("voice-summary", Owner.SYSTEM, route = "voice-summary", setting = Entry("데이터 및 보안", "기록 요약 모델", "기억 귀속 프롬프트 자동 요약", "요약 모델 · 기억 정리 · 자동 요약")),
        Feature("voice-profiles", Owner.KNOWLEDGE, route = "voice-profiles", setting = Entry("데이터 및 보안", "목소리 및 인물", "", "본인 등록 · 목소리 · 연락처")),
        Feature("record-migration", Owner.SYSTEM, route = "record-migration", setting = Entry("데이터 및 보안", "기존 기록 가져오기", "백업 복원 이전", "전사 · 요약 · 음성 이전")),
        Feature("connection", Owner.SYSTEM, route = "connection", setting = Entry("연결 기기", "안경 연결 관리", "BLE SPP 블루투스 재연결 스캔 공식 앱", "연결 상태 · 연결 해제 · 공식 앱 전환")),
        Feature("device-settings", Owner.SYSTEM, route = "device-settings", setting = Entry("연결 기기", "안경 설정", "제스처 다이얼 절전 마이크 언어 표시등", "밝기 · 화면 위치 · 깨우기")),
        Feature("voice-output", Owner.SYSTEM, route = "voice-output", setting = Entry("입력 및 출력", "안경 답변 표시", "답변 길이 글자 수 화면 지우기 HUD 실시간 힌트", "최대 글자 수 · 화면 지우기 지연")),
        Feature("content", Owner.SYSTEM, route = "content", setting = Entry("연결 기기", "안경 대시보드", "안경 홈 위젯 레이아웃", "위젯 · 할 일 · 일정 · 날씨")),
        Feature("diagnostics", Owner.NEXUS, route = "diagnostics", setting = Entry("Nexus · 진단 및 복구", "기기 및 진단", "통합 복사 로그", "연결 문제 해결 및 복구")),
        Feature("system-status", Owner.NEXUS, route = "system-status", setting = Entry("Nexus · 진단 및 복구", "시스템 현황", "자기진단 시스템 상태 이디스 상태 통합 상태 통합 복사 self status system status", "연결 · 권한 · 기능 상태")),
        Feature("korean-glyphs", Owner.NEXUS, route = "korean-glyphs", setting = Entry("Nexus · 진단 및 복구", "한글 표시 검사", "한글 깨짐 글리프 폰트 자모", "내장 폰트 · 글리프 확인")),
        Feature("app-update", Owner.SYSTEM, route = "app-update", setting = Entry("앱 환경", "앱 업데이트", "버전 설치", "")),
    )
    val tools = features.filter { it.tool != null }
    val primaryTools = tools.filter { it.owner == Owner.FUNCTION || it.id == "records" }
    // These entries share the captions implementation and feature identity.
    data class ActionVariant(val route: String, val title: String, val detail: String)
    val captionVariants = listOf(
        ActionVariant("caption-media-start", "영상 자막", "휴대폰 재생음 · 영상·음악"),
        ActionVariant("caption-bilingual-start", "한영 통역", "주변 대화 · 양방향 번역"),
        ActionVariant("caption-ambient-start", "주변 대화 자막", "안경 마이크 · 한국어 자막"),
    )
    val workTools = tools.filter { it.owner == Owner.WORK }
    // Preserve the previously shipped settings ordering, independent of tools.
    val settings = listOf("model", "computer", "agent-api", "voice-asr", "voice-settings", "voice-alerts", "korean-wake", "feature-controls", "voice-focus", "phone-notifications", "voice-memory", "about-you", "voice-recording", "voice-summary", "voice-profiles", "record-migration", "connection", "device-settings", "voice-output", "content", "teleprompter", "diagnostics", "korean-glyphs", "system-status", "app-update")
        .map { id -> features.single { it.id == id } }
    val primarySettings = settings.filterNot { it.id in setOf("about-you", "voice-profiles", "teleprompter") }

    private fun searchKey(value: String): String =
        java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)
            .filter { it.isLetterOrDigit() }.lowercase(java.util.Locale.ROOT)
    fun searchTerms(query: String): List<String> =
        query.trim().split(Regex("\\s+")).map(::searchKey).filter { it.isNotBlank() }
    fun matches(terms: List<String>, vararg fields: String): Boolean {
        val keys = fields.map(::searchKey)
        return terms.all { term -> keys.any { it.contains(term) } }
    }
    fun matchingCaptionVariants(terms: List<String>): List<ActionVariant> =
        captionVariants.filter { matches(terms, it.title, it.detail) }

    fun matchesTool(feature: Feature, terms: List<String>): Boolean {
        val entry = checkNotNull(feature.tool)
        // Former combined shortcut remains discoverable as a whole-query alias, not by an unrelated single word.
        if (feature.id in setOf("content-tasks", "content-schedule", "content-weather") &&
            terms.joinToString("") == "할일일정날씨") return true
        return matches(terms, entry.group, entry.title, entry.aliases, entry.detail)
    }

    fun matchesSetting(feature: Feature, terms: List<String>): Boolean {
        val entry = feature.setting ?: return false
        return matches(terms, entry.group, entry.title, entry.aliases, entry.detail)
    }

    // Search expands the workspace only after explicit input. Results are navigation,
    // not permission requests or tool execution; shared features appear only once.
    fun toolShortcuts(terms: List<String>): List<Feature> =
        if (terms.isEmpty()) emptyList() else tools.filter {
            matchesTool(it, terms) && !matchesSetting(it, terms)
        }

    fun settingShortcuts(terms: List<String>, updatesSupported: Boolean): List<Feature> =
        if (terms.isEmpty()) emptyList() else settings.filter {
            (it.id != "app-update" || updatesSupported) && matchesSetting(it, terms) &&
                (it.tool == null || !matchesTool(it, terms))
        }

    // A receipt names a fixed local tool, not a model-supplied route or command.
    // Link only workspaces where the user can inspect current state.
    data class ReceiptDestination(val route: String, val label: String)
    fun receiptDestination(toolName: String): ReceiptDestination? {
        val featureId = when (toolName) {
            "todo_read", "todo_add", "todo_update", "todo_delete" -> "content-tasks"
            "schedule_read", "schedule_add", "schedule_update", "schedule_delete" -> "content-schedule"
            "device_read", "device_brightness", "device_display" -> "device-settings"
            "dashboard_read", "dashboard_update" -> "content"
            "navigation_status", "native_navigation_start", "stop_navigation_mirroring" -> "navigation"
            "weather_push" -> "content-weather"
            "teleprompter_start", "teleprompter_control" -> "teleprompter"
            "realtime_caption_control" -> "translation"
            "display_clear", "show_notification" -> "display-controls"
            else -> return null
        }
        val feature = features.singleOrNull { it.id == featureId } ?: return null
        val route = feature.route ?: return null
        val label = when (featureId) {
            "content-tasks" -> "현재 할 일 보기"
            "content-schedule" -> "현재 일정 보기"
            "device-settings" -> "현재 안경 설정 보기"
            "content" -> "현재 안경 위젯 보기"
            "navigation" -> "현재 길 안내 상태 보기"
            "content-weather" -> "현재 안경 날씨 보기"
            "teleprompter" -> "현재 프롬프터 보기"
            "translation" -> "현재 실시간 자막 보기"
            "display-controls" -> "현재 화면·오디오 상태 보기"
            else -> return null
        }
        return ReceiptDestination(route, label)
    }

    // Search opens the existing memory library as a detail with the same
    // saveable state key as its top-level tab. Back returns to the search.
    fun searchTabRoute(tab: Int): String? = if (tab == 2) "memory-library" else null
    fun detailStateKey(route: String): Any = when (route) {
        "memory-library" -> KNOWLEDGE
        "work" -> WORK
        else -> "route:$route"
    }
    fun retainDetailState(route: String): Boolean = route == "memory-library" || route == "work"

    fun title(target: String, validation: Boolean = false): String? =
        (if (target == "memory-library") "기록" else titles[focusedEntries[target] ?: target]) ?: if (validation && target == "external-hud") "외부 텍스트 안경 표시" else null

    fun open(stack: List<String>, target: String, validation: Boolean = false): List<String> {
        if (title(target, validation) == null) return stack
        val canonical = if (target in setOf("translation", "media-captions")) "captions" else target
        val existing = stack.indexOfFirst { it == canonical || (canonical == "captions" && it in setOf("translation", "media-captions")) }
        return if (existing >= 0) stack.take(existing) + canonical else stack + canonical
    }

    fun back(stack: List<String>): List<String> = stack.dropLast(1)
    fun removed(previous: List<String>, next: List<String>): List<String> = previous.filterNot { it in next }
}
