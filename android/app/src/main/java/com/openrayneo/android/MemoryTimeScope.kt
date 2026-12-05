// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/** A conservative calendar scope for local memory retrieval, not a claim of fact validity. */
internal object MemoryTimeScope {
    data class Window(val query: String, val from: Long, val to: Long) {
        fun contains(start: Long, end: Long): Boolean = start >= from && end <= to && end > start
    }

    private val leading = Regex("^(오늘|어제|그제|그저께|이번[ \\t]*주|지난[ \\t]*주|이번[ \\t]*달|지난[ \\t]*달)[ \\t]+(.+)$")
    // A second date cue, range, contrast, or quotation can change what the leading date means.
    private val ambiguous = Regex("오늘|어제|그제|그저께|내일|모레|지난[ \\t]*(주|달)|이번[ \\t]*(주|달)|다음[ \\t]*(주|달)|[0-9]+[ \\t]*(일|월|년|주)|말고|제외|비교|이후|이전|부터|까지|[\"'“”‘’「」『』]")

    fun resolve(question: String, now: Long, zone: ZoneId = ZoneId.systemDefault()): Window? {
        val match = leading.matchEntire(question.trim()) ?: return null
        val query = match.groupValues[2].trim()
        if (query.isBlank() || ambiguous.containsMatchIn(query)) return null
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val first = today.withDayOfMonth(1)
        val (start, end) = when (match.groupValues[1].replace(Regex("[ \\t]+"), "")) {
            "오늘" -> today to today.plusDays(1)
            "어제" -> today.minusDays(1) to today
            "그제", "그저께" -> today.minusDays(2) to today.minusDays(1)
            "이번주" -> monday to monday.plusWeeks(1)
            "지난주" -> monday.minusWeeks(1) to monday
            "이번달" -> first to first.plusMonths(1)
            "지난달" -> first.minusMonths(1) to first
            else -> return null
        }
        fun millis(date: LocalDate) = date.atStartOfDay(zone).toInstant().toEpochMilli()
        return Window(query, millis(start), minOf(millis(end), now))
    }
}
