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
    private val focusedEntries = mapOf("content-tasks" to "content",
        "caption-media-start" to "captions", "caption-ambient-start" to "captions", "caption-bilingual-start" to "captions")

    // Focused settings destinations reuse the same editor, drafts and save transaction.
    // The route identifies the initial section; it does not create another setting store.
    private val voiceEntries = mapOf(
        "voice-asr" to (0 to "음성 인식 모델"),
        "voice-call" to (2 to "음성 호출"),
        "voice-recording" to (3 to "녹음·화자 설정"),
        "voice-memory" to (4 to "기억·개인화 설정"),
        "voice-summary" to (5 to "기록 요약 설정"),
        "voice-automation" to (6 to "자동화·집중 모드"),
    )

    fun voiceCategory(target: String): Int? =
        if (target == "voice-settings") 1 else voiceEntries[target]?.first

    fun voiceCategoryTitle(category: Int): String? =
        if (category == 1) "언어 및 음성 재생" else voiceEntries.values.firstOrNull { it.first == category }?.second

    fun title(target: String, validation: Boolean = false): String? =
        voiceEntries[target]?.second ?: titles[focusedEntries[target] ?: target]
        ?: if (validation && target == "external-hud") "외부 텍스트 안경 표시" else null

    fun open(stack: List<String>, target: String, validation: Boolean = false): List<String> {
        if (title(target, validation) == null) return stack
        val canonical = if (target in setOf("translation", "media-captions")) "captions" else target
        val existing = stack.indexOfFirst { it == canonical || (canonical == "captions" && it in setOf("translation", "media-captions")) }
        return if (existing >= 0) stack.take(existing) + canonical else stack + canonical
    }

    fun back(stack: List<String>): List<String> = stack.dropLast(1)
    fun removed(previous: List<String>, next: List<String>): List<String> = previous.filterNot { it in next }
}
