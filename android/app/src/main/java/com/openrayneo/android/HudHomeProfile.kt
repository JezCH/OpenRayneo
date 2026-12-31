// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/** Versioned lens-home presentation, separate from the stock dashboard wire settings. */
internal enum class HudHomeStyle(val wire: String, val label: String, val clockSize: Int, val valueSize: Int) {
    OPTICAL("optical", "EDITH 광학", 44, 24),
    INFORMATION("information", "정보 중심", 48, 28),
    QUIET("quiet", "간결", 56, 24);
    companion object { fun parse(wire: String) = entries.firstOrNull { it.wire == wire } }
}
internal enum class HudHomeMetric(val wire: String, val label: String) {
    WEATHER("weather", "날씨"), TASKS("tasks", "할 일"), SCHEDULE("schedule", "일정"),
    AI("ai", "AI"), WORK("work", "작업"), NAVIGATION("navigation", "내비"),
    CAPTIONS("captions", "자막"), NOTIFICATIONS("notifications", "알림 접근"),
    TIMER("timer", "시간 도구");
    companion object { fun parse(wire: String) = entries.firstOrNull { it.wire == wire } }
}
internal data class HudHomeProfile(val style: HudHomeStyle = HudHomeStyle.OPTICAL,
    val metrics: List<HudHomeMetric> = HudHomeMetric.entries.toList()) {
    init { require(metrics.size <= 9 && metrics.distinct() == metrics) }
    fun json() = JSONObject().put("schema", 1).put("style", style.wire)
        .put("metrics", JSONArray(metrics.map { it.wire }))
    fun pages(): List<List<HudHomeMetric>> = metrics.chunked(3).ifEmpty { listOf(emptyList()) }
    companion object {
        fun parse(json: JSONObject): HudHomeProfile {
            require(json.optInt("schema", -1) == 1)
            val style = requireNotNull(HudHomeStyle.parse(json.getString("style")))
            val a = json.getJSONArray("metrics")
            require(a.length() <= 9)
            val values = List(a.length()) { requireNotNull(HudHomeMetric.parse(a.getString(it))) }
            return HudHomeProfile(style, values)
        }
    }
}
internal enum class HudHomeCore(val wire: String, val label: String, val brightness: Float) {
    UNKNOWN("unknown", "AI 미확인", .55f),
    OFF("off", "AI 미설정", .55f),
    CONFIGURED("configured", "AI 설정됨", .82f),
    REQUEST("request", "AI 처리 중", 1f),
    APPROVAL("approval", "AI 승인 대기", 1f)
}
internal data class HudHomeFacts(val header: String, val priority: String,
    val values: Map<HudHomeMetric, String>, val core: HudHomeCore = HudHomeCore.UNKNOWN) {
    companion object {
        fun unavailable() = HudHomeFacts("EDITH 미연동", "상태 미확인", emptyMap())
    }
}
/** Only this bounded read-only display projection crosses the optional local SDK link.
 * No chat, names, raw notifications, locations, credentials, audio or tool arguments. */
internal data class HudHomeFrame(val profile: HudHomeProfile, val facts: HudHomeFacts) {
    fun json(): JSONObject = JSONObject().put("schema", 1).put("style", profile.style.wire)
        .put("header", facts.header).put("priority", facts.priority).put("core", facts.core.wire)
        .put("pages", JSONArray(profile.pages().map { page -> JSONArray(page.map { metric ->
            JSONObject().put("id", metric.wire).put("value", facts.values[metric] ?: "미확인")
        }) }))
}
