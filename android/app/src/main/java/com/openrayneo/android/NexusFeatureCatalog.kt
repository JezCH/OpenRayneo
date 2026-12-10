// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Design catalog from the existing 51-feature roadmap (Notion Nexus §5,
 * 2026-12-09). A design dependency is NOT a measured call or proof of
 * necessary runtime dependency. Status mappings are deliberately partial;
 * shared rows do not establish which subtype ran or its success. */
internal object NexusFeatureCatalog {
    data class Feature(val id: String, val title: String, val prerequisites: List<String> = emptyList(),
                       val statusIds: List<String> = emptyList())
    val features = listOf(
        Feature("B01", "기기 연결·복구", listOf(), listOf("link")),
        Feature("B02", "앱 업데이트·배포", listOf(), listOf("update")),
        Feature("B03", "안경 설정·제어", listOf(), listOf("glasses-mic", "hud", "firmware-ai")),
        Feature("B04", "개인정보·보안", listOf(), listOf()),
        Feature("B05", "성능·개발 기반", listOf(), listOf("foreground-service", "app-ui")),
        Feature("B06", "무음 입력·리모컨", listOf(), listOf()),
        Feature("B07", "음성 인식·호출·출력", listOf(), listOf("glasses-audio", "phone-mic", "asr-config", "tts", "native-wake", "korean-wake")),
        Feature("B08", "AI 모델·서비스 연동", listOf(), listOf("ai-provider")),
        Feature("B09", "미니앱·확장 플랫폼", listOf(), listOf()),
        Feature("U01", "내비게이션", listOf("B01", "B06", "B07"), listOf("navigation")),
        Feature("U02", "자막", listOf("B01", "B07"), listOf("caption")),
        Feature("U03", "미디어 자막·번역", listOf("B01", "B07"), listOf("caption", "translation-model")),
        Feature("U04", "통역·번역", listOf("B07", "B08"), listOf("translation-model")),
        Feature("U05", "AI 비서·질문", listOf("B07", "B08"), listOf("ai-task", "chat-continuity")),
        Feature("U06", "실시간 대화 코칭", listOf("U02", "U05", "U07"), listOf("realtime-hint")),
        Feature("U07", "Life Log·기억", listOf("B04", "B07", "B08"), listOf("recording", "memory-suggest", "record-archive", "record-sync", "migration")),
        Feature("U08", "회의 녹음·전사", listOf("U07", "U02"), listOf("recording", "record-summary", "record-archive")),
        Feature("U09", "프롬프터", listOf("B01", "B06", "B07"), listOf("teleprompter")),
        Feature("U10", "홈 화면·대시보드", listOf("B03", "B09"), listOf()),
        Feature("U11", "날씨", listOf("U10"), listOf()),
        Feature("U12", "캘린더·일정", listOf("U10", "B04"), listOf()),
        Feature("U13", "타이머·스톱워치", listOf("B06", "B09"), listOf("timer", "stopwatch")),
        Feature("U14", "알림·집중 모드", listOf("B03", "B04", "B09"), listOf("focus", "notifications")),
        Feature("U15", "개인 AI 에이전트", listOf("U05", "U07", "B08"), listOf("ai-task", "ai-work", "approval", "outbox")),
        Feature("U16", "화자 식별", listOf("U02", "U07", "B04"), listOf("speaker-engine")),
        Feature("U17", "노트·문서 기록", listOf("U07", "B04"), listOf()),
        Feature("U18", "업무·할 일", listOf("U08", "U12", "U15"), listOf()),
        Feature("U19", "PC·개발 에이전트", listOf("U15", "B06", "B04"), listOf("pc-link", "pc-task")),
        Feature("U20", "메시지·메일·전화", listOf("U14", "U18", "B04"), listOf()),
        Feature("U21", "CAD·현장 작업", listOf("U17", "B09"), listOf()),
        Feature("U22", "전자책·문서 뷰어", listOf("U09", "U17", "B09"), listOf()),
        Feature("U23", "대중교통", listOf("U01", "B09"), listOf()),
        Feature("U24", "집중 타이머·습관", listOf("U13", "U14", "U17"), listOf()),
        Feature("U25", "항공·해양·여행", listOf("U01", "U11", "U14"), listOf()),
        Feature("U26", "차량 제어·계기판", listOf("B04", "B09", "U01"), listOf()),
        Feature("U27", "계산기·환율", listOf("B06", "B09", "U05"), listOf()),
        Feature("U28", "금융·투자", listOf("U27", "U14"), listOf()),
        Feature("U29", "뉴스·정보 피드", listOf("U22", "U05", "U14"), listOf()),
        Feature("U30", "쇼핑·요리", listOf("U17", "U18", "U13"), listOf()),
        Feature("U31", "스마트홈·IoT", listOf("U15", "U18", "B04"), listOf()),
        Feature("U32", "운동·피트니스", listOf("U13", "U01", "B09"), listOf()),
        Feature("U33", "건강·의료 보조", listOf("U17", "U32", "U14", "B04"), listOf()),
        Feature("U34", "환경음·청각 보조", listOf("B07", "U02"), listOf()),
        Feature("U35", "비상 연락", listOf("B04", "U01", "U20", "U13"), listOf()),
        Feature("U36", "음악·미디어", listOf("U03", "B06", "B09"), listOf()),
        Feature("U37", "악기·연주 보조", listOf("B07", "U22", "U13"), listOf()),
        Feature("U38", "스포츠 정보·점수판", listOf("U13", "U29", "B09"), listOf()),
        Feature("U39", "교육·학습", listOf("U22", "U17", "U05"), listOf()),
        Feature("U40", "신앙·종교", listOf("U22", "U12", "U13"), listOf()),
        Feature("U41", "게임·오락", listOf("B06", "B09", "U13"), listOf()),
        Feature("U42", "천문·자연 관찰", listOf("U01", "U11", "B07"), listOf())
    )
    val byId = features.associateBy { it.id }
    val edgeCount = features.sumOf { it.prerequisites.size }
    /** One status can belong to several design features. Never pick one as the cause. */
    fun forStatus(id: String): List<Feature> = features.filter { id in it.statusIds }
    fun upstream(id: String): List<Feature> = byId[id]?.prerequisites.orEmpty().mapNotNull(byId::get)
    fun downstream(id: String): List<Feature> = features.filter { id in it.prerequisites }
    fun descendants(id: String): Set<String> {
        val seen = linkedSetOf(id)
        val queue = ArrayDeque<String>()
        queue.add(id)
        while (queue.isNotEmpty()) {
            downstream(queue.removeFirst()).forEach { if (seen.add(it.id)) queue.add(it.id) }
        }
        return seen - id
    }
    fun search(query: String, statusTitles: Map<String, String>): List<Feature> {
        val q = query.trim()
        return features.filter { f ->
            q.isEmpty() || f.id.contains(q, ignoreCase = true) || f.title.contains(q, ignoreCase = true) ||
                f.statusIds.any { it.contains(q, ignoreCase = true) || statusTitles[it]?.contains(q, ignoreCase = true) == true }
        }
    }
    /** Compact, stable IDs only. Present means a row exists, NOT a
     * successful test. An absent conditional row is never inferred healthy. */
    fun export(presentIds: Set<String>): String = buildString {
        appendLine("[Nexus design catalog v1]")
        appendLine("features=${features.size} edges=$edgeCount relation=design-only observedEdges=unknown mappedStatusIds=${features.flatMap { it.statusIds }.distinct().size}")
        features.forEach { f ->
            fun ids(values: List<String>) = values.joinToString(",").ifEmpty { "none" }
            appendLine("featureId=${f.id} prerequisites=${ids(f.prerequisites)} mappedStatusIds=${ids(f.statusIds)} presentStatusIds=${ids(f.statusIds.filter { it in presentIds })}")
        }
        appendLine("[Nexus design catalog end]")
    }
}
