// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.time.DateTimeException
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

    private val koreanDate = Regex("([0-9]{4})년[ \\t]*([0-9]{1,2})월[ \\t]*([0-9]{1,2})일")
    private val isoDate = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
    private val dateCue = "오늘|어제|그제|그저께|이번[ \\t]*주|지난[ \\t]*주|이번[ \\t]*달|지난[ \\t]*달|${koreanDate.pattern.replace("(", "(?:")}|" + isoDate.pattern
    private val leading = Regex("^($dateCue)(에는|에도|부터의|까지의|이후의|이전의|부터|까지|이후|이전|말고|하고|은|는|에|의|도|와|과|랑)?(?:[ \\t]+(.*))?$")
    // A compact range must not silently become an unscoped lexical search.
    private val leadingRange = Regex("^(?:$dateCue)[ \\t]*(?:[~～〜∼–—−-]|부터|까지|이후|이전|말고|(?:하고|와|과|랑)[ \\t]*(?:$dateCue))")
    // A second date cue, range, contrast, or quotation can change what the leading date means.
    private val ambiguous = Regex("오늘|어제|그제|그저께|내일|모레|지난[ \\t]*(주|달)|이번[ \\t]*(주|달)|다음[ \\t]*(주|달)|[0-9]+[ \\t]*(일|월|년|주)|"
        + isoDate.pattern + "|말고|제외|비교|이후|이전|부터|까지|[\"'“”‘’「」『』]")
    private val unsupportedSuffixes = setOf("부터의", "까지의", "이후의", "이전의", "부터", "까지", "이후", "이전", "말고", "하고", "와", "과", "랑")

    /** A recognized date request must not turn into an unrestricted search when it is ambiguous. */
    fun hasLeadingDate(question: String): Boolean = question.trim().let { leading.matches(it) || leadingRange.containsMatchIn(it) }

    fun resolve(question: String, now: Long, zone: ZoneId = ZoneId.systemDefault()): Window? {
        val match = leading.matchEntire(question.trim()) ?: return null
        val query = match.groupValues[3].trim()
        if (query.isBlank() || match.groupValues[2] in unsupportedSuffixes || ambiguous.containsMatchIn(query)) return null
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val first = today.withDayOfMonth(1)
        val date = match.groupValues[1]
        val (start, end) = when (date.replace(Regex("[ \\t]+"), "")) {
            "오늘" -> today to today.plusDays(1)
            "어제" -> today.minusDays(1) to today
            "그제", "그저께" -> today.minusDays(2) to today.minusDays(1)
            "이번주" -> monday to monday.plusWeeks(1)
            "지난주" -> monday.minusWeeks(1) to monday
            "이번달" -> first to first.plusMonths(1)
            "지난달" -> first.minusMonths(1) to first
            else -> {
                val day = try {
                    val korean = koreanDate.matchEntire(date)
                    if (korean != null) LocalDate.of(korean.groupValues[1].toInt(), korean.groupValues[2].toInt(), korean.groupValues[3].toInt())
                    else LocalDate.parse(date)
                } catch (_: DateTimeException) { return null }
                if (day.year < 1 || day > today) return null
                day to day.plusDays(1)
            }
        }
        fun millis(date: LocalDate) = date.atStartOfDay(zone).toInstant().toEpochMilli()
        return Window(query, millis(start), minOf(millis(end), now))
    }
}
