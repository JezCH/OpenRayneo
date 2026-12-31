// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Exact, read-only schedule questions in an explicitly opened voice session. */
internal object LocalScheduleRead {
    enum class Day(val label: String, val offset: Long) { TODAY("오늘", 0), TOMORROW("내일", 1) }
    data class Entry(val title: String, val start: Long, val end: Long)
    data class PendingTodo(val title: String, val important: Boolean)
    private val endings = setOf("일정알려줘", "일정알려주세요", "일정보여줘", "일정보여주세요",
        "일정확인해줘", "일정확인해주세요", "일정뭐있어", "일정뭐있어요", "일정있어", "일정있어요", "일정목록",
        "일정목록알려줘", "일정목록보여줘", "일정목록알려주세요", "일정목록보여주세요")
    /** An explicit, read-only request; never infer a briefing from a passive transcript. */
    fun briefing(text: String): Boolean {
        if (text.length > 120 || text.any { it.isISOControl() }) return false
        val value = KoreanLanguage.normalize(text).filterNot(Char::isWhitespace)
            .trimEnd('?', '？', '.', '。', '!', '！')
            .replaceFirst(Regex("^이디스[,，]?"), "")
        return value in setOf("오늘브리핑", "오늘브리핑해줘", "오늘브리핑해줘요", "오늘브리핑해주세요",
            "오늘브리핑알려줘", "오늘브리핑알려주세요", "아침브리핑", "아침브리핑해줘", "아침브리핑해줘요",
            "아침브리핑해주세요", "아침브리핑알려줘", "아침브리핑알려주세요",
            "오늘업무브리핑해줘", "오늘업무브리핑해주세요")
    }
    /** A missing section is not a successfully observed empty list. */
    fun briefingAnswer(schedule: String?, pendingTodos: Int?, unknownTodos: Int?,
                       pendingItems: List<PendingTodo> = emptyList()): String {
        val todos = pendingTodos?.let { "기기 미완료 할 일 ${it}개" } ?: "기기 할 일 조회 미완료"
        val unknown = if (pendingTodos != null && unknownTodos != null && unknownTodos > 0)
            " · 변경 결과 미확인 ${unknownTodos}개" else ""
        val base = (schedule ?: "오늘 안경 일정 조회 미완료") + "\n" + todos + unknown
        // Only a complete, verified list can supply concrete next-action titles.
        // User-marked importance is a display preference, not permission to execute.
        if (unknownTodos != 0 || pendingTodos == null || pendingItems.size != pendingTodos || pendingItems.isEmpty()) return base
        val preview = pendingItems.sortedByDescending { it.important }.take(2).map { item ->
            val normalized = item.title.map { if (it.isISOControl()) ' ' else it }.joinToString("")
                .replace(Regex("\\s+"), " ").trim().ifBlank { "(제목 없음)" }
            val points = normalized.codePoints().limit(16).toArray()
            val title = String(points, 0, points.size) + if (normalized.codePointCount(0, normalized.length) > points.size) "…" else ""
            (if (item.important) "중요 · " else "") + title
        }
        return base + "\n" + preview.joinToString("\n") +
            if (pendingItems.size > preview.size) "\n외 ${pendingItems.size - preview.size}개" else ""
    }
    fun parse(text: String): Day? {
        if (text.length > 120 || text.any { it.isISOControl() }) return null
        val value = KoreanLanguage.normalize(text).filterNot(Char::isWhitespace)
            .trimEnd('?', '？', '.', '。', '!', '！').removePrefix("안경의").removePrefix("안경")
        return Day.values().firstOrNull { value.startsWith(it.label) && value.removePrefix(it.label) in endings }
    }
    fun answer(day: Day, entries: List<Entry>, zone: ZoneId = ZoneId.systemDefault(),
               now: LocalDate = LocalDate.now(zone)): String {
        val date = now.plusDays(day.offset)
        val from = date.atStartOfDay(zone).toEpochSecond()
        val until = date.plusDays(1).atStartOfDay(zone).toEpochSecond()
        require(entries.all { it.title.isNotBlank() && it.start < it.end })
        val rows = entries.filter { it.start < until && it.end > from }.sortedBy { it.start }
        if (rows.isEmpty()) return "안경에 저장된 ${day.label} 일정이 없습니다."
        val clock = DateTimeFormatter.ofPattern("HH:mm").withZone(zone)
        val lines = rows.take(2).map { row ->
            val time = if (row.start < from) "이전부터" else clock.format(Instant.ofEpochSecond(row.start))
            val normalized = row.title.replace(Regex("\\s+"), " ").trim()
            val points = normalized.codePoints().limit(16).toArray()
            val title = String(points, 0, points.size) + if (normalized.codePointCount(0, normalized.length) > points.size) "…" else ""
            "$time $title"
        }
        return "${day.label} 안경 일정 ${rows.size}개\n" + lines.joinToString("\n") +
            if (rows.size > 2) "\n외 ${rows.size - 2}개" else ""
    }
}
