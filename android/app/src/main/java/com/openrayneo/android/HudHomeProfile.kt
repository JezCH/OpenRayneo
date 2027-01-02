// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/** Versioned lens-home presentation, separate from the stock dashboard wire settings. */
internal enum class HudHomeStyle(val wire: String, val label: String, val clockSize: Int, val valueSize: Int) {
    OPTICAL("optical", "EDITH 광학", 48, 22),
    INFORMATION("information", "정보 중심", 52, 24),
    QUIET("quiet", "간결", 56, 22);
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
// Preserve schema-1 "core" wire key: this is AI state, not an artwork requirement.
internal enum class HudHomeCore(val wire: String, val label: String) {
    UNKNOWN("unknown", "AI 미확인"),
    OFF("off", "AI 미설정"),
    CONFIGURED("configured", "AI 설정됨"),
    REQUEST("request", "AI 처리 중"),
    APPROVAL("approval", "AI 승인 대기")
}
internal fun hudHomeChannelHeading(core: HudHomeCore, priority: String): String =
    if ((core == HudHomeCore.APPROVAL && priority.contains("승인 대기")) ||
        (core == HudHomeCore.REQUEST && priority == "AI 요청 처리 중")) "통신 / AI"
    else "통신 / ${core.label}"
internal enum class HudHomeChannel(val wire: String) {
    NEUTRAL("neutral"), ACTIVE("active"), REVIEW("review"), FAULT("fault")
}
internal enum class HudHomeRecording(val wire: String, val label: String) {
    UNKNOWN("unknown", "기록 미확인"), IDLE("idle", "기록 대기"),
    RUNNING("running", "기록 세션"), STOPPING("stopping", "기록 종료 중"), RECOVERING("recovering", "기록 복구 대기")
}
/** View-only status projection. Error and approval cannot be hidden by another active session.
 * Recording has its own lane and never implies actual microphone capture. */
internal data class HudHomeChannelState(val tone: HudHomeChannel, val message: String)
internal fun hudHomeChannel(connected: Boolean, fault: Boolean, approval: Boolean, attention: Boolean,
    navigation: Boolean, captions: Boolean, requesting: Boolean, recording: HudHomeRecording): HudHomeChannelState = when {
    fault -> HudHomeChannelState(HudHomeChannel.FAULT, if (approval) "화면 오류 · 승인 대기" else "화면 오류 · 확인 필요")
    approval -> HudHomeChannelState(HudHomeChannel.REVIEW, "AI 승인 대기")
    !connected -> HudHomeChannelState(HudHomeChannel.NEUTRAL, "안경 연결 확인 필요")
    attention -> HudHomeChannelState(HudHomeChannel.REVIEW, "작업 결과 확인 필요")
    recording == HudHomeRecording.RECOVERING -> HudHomeChannelState(HudHomeChannel.REVIEW, "기록 복구 확인 필요")
    navigation -> HudHomeChannelState(HudHomeChannel.ACTIVE, "내비 세션")
    captions -> HudHomeChannelState(HudHomeChannel.ACTIVE, "자막 세션")
    requesting -> HudHomeChannelState(HudHomeChannel.ACTIVE, "AI 요청 처리 중")
    else -> HudHomeChannelState(HudHomeChannel.NEUTRAL, "현재 대기")
}
/** Recent observed schedule coverage, one bit per local clock hour, not availability.
 * No title, location, identifier or raw event timestamp crosses the developer link. */
internal data class HudHomeTimeline(val date: String, val mask: Int) {
    init { require(mask in 0..0xFFFFFF) }
    fun json() = JSONObject().put("date", date).put("mask", mask)
}
internal fun hudHomeTimeline(date: java.time.LocalDate, zone: java.time.ZoneId,
    rows: List<Pair<Long, Long>>): HudHomeTimeline? {
    // Empty existing list cannot distinguish unread from verified empty.
    if (rows.isEmpty() || rows.any { (a,b) -> a <= 0L || b <= a }) return null
    val start = date.atStartOfDay(zone).toEpochSecond()
    val end = date.plusDays(1).atStartOfDay(zone).toEpochSecond()
    // Avoid drawing an incorrect fixed clock axis on days with offset transitions.
    if (end - start != 86400L || zone.rules.nextTransition(java.time.Instant.ofEpochSecond(start - 1))
            ?.instant?.epochSecond?.let { it < end } == true) return null
    var mask = 0
    for (hour in 0 until 24) {
        val left = start + hour * 3600L
        if (rows.any { (a,b) -> a < left + 3600L && b > left }) mask = mask or (1 shl hour)
    }
    return HudHomeTimeline(date.toString(), mask)
}
internal data class HudHomeFacts(val header: String, val priority: String,
    val values: Map<HudHomeMetric, String>, val core: HudHomeCore = HudHomeCore.UNKNOWN,
    val channel: HudHomeChannel = HudHomeChannel.NEUTRAL,
    val recording: HudHomeRecording = HudHomeRecording.UNKNOWN,
    val timeline: HudHomeTimeline? = null) {
    companion object {
        fun unavailable() = HudHomeFacts("EDITH 미연동", "상태 미확인", emptyMap())
    }
}
/** Only this bounded read-only display projection crosses the optional local SDK link.
 * No chat, names, raw notifications, locations, credentials, audio or tool arguments. */
internal data class HudHomeFrame(val profile: HudHomeProfile, val facts: HudHomeFacts) {
    fun json(): JSONObject = JSONObject().put("schema", 1).put("style", profile.style.wire)
        .put("header", facts.header).put("priority", facts.priority).put("core", facts.core.wire).put("channel", facts.channel.wire).put("recording", facts.recording.wire)
        .apply {
            if (HudHomeMetric.SCHEDULE in profile.metrics) facts.timeline?.let { put("timeline", it.json()) }
        }
        .put("pages", JSONArray(profile.pages().map { page -> JSONArray(page.map { metric ->
            JSONObject().put("id", metric.wire).put("value", facts.values[metric] ?: "미확인")
        }) }))
}
