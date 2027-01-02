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
    private val koreanMonth = Regex("([0-9]{4})년[ \\t]*([0-9]{1,2})월")
    private val isoMonth = Regex("[0-9]{4}-[0-9]{2}")
    private val koreanYear = Regex("([0-9]{4})년")
    private val isoMonthCue = isoMonth.pattern + "(?![0-9]|-[0-9])"
    // The shorter calendar units must not backtrack into the prefix of a full date.
    // Keep capture groups out of the shared cue: range parsers rely on three groups.
    private val dateCue = "오늘|어제|그제|그저께|이번[ \\t]*주|지난[ \\t]*주|이번[ \\t]*달|지난[ \\t]*달|" +
        koreanDate.pattern.replace("(", "(?:") + "|" + isoDate.pattern + "|" +
        koreanMonth.pattern.replace("(", "(?:") + "(?![ \\t]*[0-9]+일)|" +
        isoMonthCue + "|" + koreanYear.pattern.replace("(", "(?:") + "(?![ \\t]*[0-9]+월)"
    private val leading = Regex("^($dateCue)(에는|에도|부터의|까지의|이후의|이전의|부터|까지|이후|이전|말고|하고|은|는|에|의|도|와|과|랑)?(?:[ \\t]+(.*))?$")
    // Only two complete, same-granularity calendar endpoints form an inclusive range.
    private val tildeRange = Regex("^($dateCue)[ \\t]*[~～〜∼][ \\t]*($dateCue)[ \\t]+(.+)$")
    private val fromToRange = Regex("^($dateCue)[ \\t]*부터[ \\t]*($dateCue)[ \\t]*까지[ \\t]+(.+)$")
    // A compact range must not silently become an unscoped lexical search.
    private val leadingRange = Regex("^(?:$dateCue)[ \\t]*(?:[,，.~～〜∼–—−-]|부터|까지|이후|이전|말고|(?:하고|와|과|랑)[ \\t]*(?:$dateCue))")
    private val unsupportedDateCue = "내일모레|내일|모레|글피|명일|익일|다음[ \\t]*(?:주말|주|달|해)|(?:이번|지난)[ \\t]*주말|지난[ \\t]*해|지난해|내년|작년|재작년"
    // A Unicode separator must never bypass a recognized date scope; valid ranges are parsed first.
    private val invalidDateBoundary = Regex("^(?:$dateCue|$unsupportedDateCue)(?:에는|에도|부터의|까지의|이후의|이전의|부터|까지|이후|이전|말고|하고|은|는|에|의|도|와|과|랑)?(?:[\\p{Z}\\s]*[\\p{P}\\p{S}]|[ \\t]*[\\p{Z}\\s&&[^ \\t]])")
    // Unsupported relative date cues in leading position must fail closed instead of falling back to unscoped search.
    private val unsupportedLeadingCue = Regex(
        "^(?:$unsupportedDateCue)" +
            "(?:[ \\t]*(?:[,，.~～〜∼–—−-]|부터|까지|이후|이전|말고)|(?:에는|에도|하고|은|는|에|의|도|와|과|랑)?(?:[ \\t]*[,，.]|[ \\t]+|$))"
    )
    // A second date cue, range, contrast, or quotation can change what the leading date means.
    private val ambiguous = Regex("오늘|어제|그제|그저께|내일|모레|지난[ \\t]*(주|달)|이번[ \\t]*(주|달)|다음[ \\t]*(주|달)|[0-9]+[ \\t]*(일|월|년|주)|"
        + isoDate.pattern + "|" + isoMonthCue + "|말고|제외|비교|이후|이전|부터|까지|[\"'“”‘’「」『』]")
    private val unsupportedSuffixes = setOf("부터의", "까지의", "이후의", "이전의", "부터", "까지", "이후", "이전", "말고", "하고", "와", "과", "랑")

    private fun hasLeadingDateCore(text: String): Boolean =
        leading.matches(text) || leadingRange.containsMatchIn(text) ||
            invalidDateBoundary.containsMatchIn(text) || unsupportedLeadingCue.containsMatchIn(text)

    /** A recognized date request must not turn into an unrestricted search when it is ambiguous. */
    fun hasLeadingDate(question: String): Boolean = question.trim().let { text ->
        hasLeadingDateCore(text) || MemoryRecencyPolicy.leadingTopic(text)?.let(::hasLeadingDateCore) == true
    }

    fun resolve(question: String, now: Long, zone: ZoneId = ZoneId.systemDefault()): Window? {
        // A leading recency cue must not hide a recognized calendar restriction.
        // Parse the date first, then preserve recency ranking within that window.
        val input = question.trim()
        val latestDate = MemoryRecencyPolicy.leadingTopic(input)?.takeIf(::hasLeadingDateCore)
        val text = latestDate ?: input
        val range = tildeRange.matchEntire(text) ?: fromToRange.matchEntire(text)
        if (range == null && invalidDateBoundary.containsMatchIn(text)) return null
        val match = range ?: leading.matchEntire(text) ?: return null
        val query = match.groupValues[3].trim()
        if (query.isBlank() || ambiguous.containsMatchIn(query) ||
            (range == null && match.groupValues[2] in unsupportedSuffixes)) return null
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val first = bounds(match.groupValues[1], today) ?: return null
        val last = if (range != null) bounds(range.groupValues[2], today) ?: return null else first
        if (first.unit != last.unit || first.start > last.start) return null
        fun millis(date: LocalDate) = date.atStartOfDay(zone).toInstant().toEpochMilli()
        return Window(if (latestDate != null) "최신 $query" else query, millis(first.start), minOf(millis(last.end), now))
    }

    private enum class Granularity { DAY, WEEK, MONTH, YEAR }
    private data class Bounds(val start: LocalDate, val end: LocalDate, val unit: Granularity)
    private fun bounds(date: String, today: LocalDate): Bounds? {
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val first = today.withDayOfMonth(1)
        return when (date.replace(Regex("[ \\t]+"), "")) {
            "오늘" -> Bounds(today, today.plusDays(1), Granularity.DAY)
            "어제" -> Bounds(today.minusDays(1), today, Granularity.DAY)
            "그제", "그저께" -> Bounds(today.minusDays(2), today.minusDays(1), Granularity.DAY)
            "이번주" -> Bounds(monday, monday.plusWeeks(1), Granularity.WEEK)
            "지난주" -> Bounds(monday.minusWeeks(1), monday, Granularity.WEEK)
            "이번달" -> Bounds(first, first.plusMonths(1), Granularity.MONTH)
            "지난달" -> Bounds(first.minusMonths(1), first, Granularity.MONTH)
            else -> {
                // Explicit absolute month/year are the same local calendar scopes as relative dates.
                // Reject invalid/future scopes; never fall back to an unrestricted search.
                val month = koreanMonth.matchEntire(date)
                val year = koreanYear.matchEntire(date)
                if (month != null || isoMonth.matches(date) || year != null) {
                    val start = try {
                        when {
                            month != null -> LocalDate.of(month.groupValues[1].toInt(), month.groupValues[2].toInt(), 1)
                            year != null -> LocalDate.of(year.groupValues[1].toInt(), 1, 1)
                            else -> LocalDate.parse("$date-01")
                        }
                    } catch (_: DateTimeException) { return null }
                    if (start.year < 1 || start > today) return null
                    return if (year != null) Bounds(start, start.plusYears(1), Granularity.YEAR)
                    else Bounds(start, start.plusMonths(1), Granularity.MONTH)
                }
                val day = try {
                    val korean = koreanDate.matchEntire(date)
                    if (korean != null) LocalDate.of(korean.groupValues[1].toInt(), korean.groupValues[2].toInt(), korean.groupValues[3].toInt())
                    else LocalDate.parse(date)
                } catch (_: DateTimeException) { return null }
                if (day.year < 1 || day > today) return null
                Bounds(day, day.plusDays(1), Granularity.DAY)
            }
        }
    }
}
