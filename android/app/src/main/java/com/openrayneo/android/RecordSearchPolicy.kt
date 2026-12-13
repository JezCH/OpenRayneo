// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.text.BreakIterator
import java.text.Normalizer
import java.util.Locale

/** Local, explicit record-library search. No AI request, index persistence or data export. */
internal object RecordSearchPolicy {
    private const val WINDOW = 160
    private fun nfc(text: String) = Normalizer.normalize(text, Normalizer.Form.NFC)
    private data class Span(val start: Int, val end: Int) // UTF-16, end exclusive
    private data class Hit(val label: String, val text: String, val span: Span) {
        fun render(): String {
            var start = (span.start - 40).coerceAtLeast(0)
            if (start > 0 && start < text.length && text[start].isLowSurrogate()) start--
            var end = (maxOf(start.toLong() + WINDOW, span.end.toLong() + 20)).coerceAtMost(text.length.toLong()).toInt()
            if (end < text.length && end > 0 && text[end - 1].isHighSurrogate()) end--
            return label + (if (start > 0) "…" else "") + text.substring(start, end) + if (end < text.length) "…" else ""
        }
    }

    fun prepare(query: String, includeDailyAggregates: Boolean = true) = Search(query, includeDailyAggregates)
    fun matches(record: ConversationRecord, people: Map<String, VoicePerson>, query: String): Boolean =
        prepare(query).matches(record, people)
    fun excerpt(record: ConversationRecord, people: Map<String, VoicePerson>, query: String): String =
        prepare(query).excerpt(record, people)

    internal class Search(private val query: String, private val includeDailyAggregates: Boolean = true) {
        private val normalized = nfc(query)
        // Unicode Hangul leading-consonant mapping; see toss/es-hangul getChoseong
        // (MIT, 0ecc91ee2e3f130824d726595ad246c859f88656). Match source syllables
        // directly instead of deleting non-Hangul characters or changing offsets.
        private val initialPhrase: Regex? = run {
            val initials = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
            val indices = normalized.map { ch ->
                if (ch in '\u1100'..'\u1112') ch - '\u1100' else initials.indexOf(ch)
            }
            if (indices.size !in 2..12 || indices.any { it < 0 }) null
            else Regex(indices.joinToString("[ \t]?") { index ->
                val first = '가' + index * 588
                "[$first-${first + 587}]"
            })
        }
        private fun spacing(term: String): Regex? {
            val compact = term.filterNot { it == ' ' || it == '\t' }
            if (compact.length !in 4..32 || compact.any { it !in '가'..'힣' }) return null
            return Regex(compact.map { Regex.escape(it.toString()) }.joinToString("[ \\t]*"))
        }
        private val flexiblePhrase = spacing(normalized)
        private val terms = normalized.split(Regex("[ \\t]+")).filter { it.isNotBlank() }.distinct()
            .takeIf { words -> normalized.length <= 160 && words.size in 2..8 &&
                words.all { it.length in 2..32 && it.all { c -> c in '가'..'힣' || c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' } } }
            ?.map { spacing(it) ?: Regex(Regex.escape(it), RegexOption.IGNORE_CASE) }.orEmpty()

        fun matches(record: ConversationRecord, people: Map<String, VoicePerson>): Boolean =
            query.isBlank() || hit(record, people) != null

        fun excerpt(record: ConversationRecord, people: Map<String, VoicePerson>): String =
            (hit(record, people) ?: Hit("제목 · ", record.title, Span(0, 0))).render()

        private fun literal(text: String, term: String): Span? = text.indexOf(term, ignoreCase = true)
            .takeIf { it >= 0 }?.let { Span(it, it + term.length) }

        /** All terms must fit in one source field and one bounded passage, never across records. */
        private fun cooccurrence(text: String): Span? {
            if (terms.isEmpty()) return null
            val positions = terms.map { it.find(text) ?: return null }.toMutableList()
            while (true) {
                val first = positions.indices.minBy { positions[it].range.first }
                val start = positions[first].range.first
                val end = positions.maxOf { it.range.last + 1 }
                if (end - start <= WINDOW) return Span(start, end)
                positions[first] = terms[first].find(text, start + 1) ?: return null
            }
        }

        /** Map canonical Hangul (including decomposed jamo) back to complete original clusters. */
        private fun rawSpan(raw: String, canonical: String, span: Span): Span? {
            if (raw == canonical) return span
            val boundaries = BreakIterator.getCharacterInstance(Locale.ROOT)
            boundaries.setText(raw)
            var left = boundaries.first()
            var right = boundaries.next()
            var offset = 0
            var start = -1
            while (right != BreakIterator.DONE) {
                val piece = nfc(raw.substring(left, right))
                if (!canonical.startsWith(piece, offset)) return null
                val next = offset + piece.length
                if (start < 0 && span.start < next) start = left
                if (start >= 0 && span.end <= next) return Span(start, right)
                offset = next
                left = right
                right = boundaries.next()
            }
            return null
        }

        private fun find(text: String, relaxed: Boolean, person: Boolean = false): Span? {
            if (!relaxed) return literal(text, query)
            val canonical = nfc(text)
            val match = literal(canonical, normalized)
                ?: initialPhrase?.find(canonical)?.let { Span(it.range.first, it.range.last + 1) }
                ?: if (person) null else flexiblePhrase?.find(canonical)?.let { Span(it.range.first, it.range.last + 1) }
                ?: if (person) null else cooccurrence(canonical)
            return match?.let { rawSpan(text, canonical, it) }
        }

        private fun hit(record: ConversationRecord, people: Map<String, VoicePerson>): Hit? {
            if (query.isBlank()) return null
            // Preserve literal precedence across the whole record before admitting relaxed matches.
            for (relaxed in listOf(false, true)) {
                for (segment in record.segments) find(segment.text, relaxed)?.let { return Hit("원문 · ", segment.text, it) }
                for (segment in record.segments) {
                    val person = segment.personId?.let(people::get) ?: continue
                    if (find(person.name, relaxed, person = true) != null)
                        return Hit("인물 · " + person.name + " · ", segment.text, Span(0, 0))
                }
                for (memory in record.memories) {
                    val subject = find(memory.subject, relaxed)
                    val span = subject ?: find(memory.text, relaxed)?.let { Span(it.start + memory.subject.length + 3, it.end + memory.subject.length + 3) }
                    if (span != null) return Hit("기억 · " + if (record.summaryStale) "(갱신 필요) " else "", memory.subject + " · " + memory.text, span)
                }
                // Notes are authored separately from speech. Exclude reserved follow-up payloads.
                for (note in record.derived) {
                    if (note.kind != "note" || note.id.startsWith(FollowUpPolicy.PREFIX)) continue
                    find(note.text, relaxed)?.let {
                        val label = if (note.agent == "phone-user") "내 메모" else "연결된 메모"
                        val status = if (note.stale || note.sourceRevision != record.revision) " (원본 변경)" else ""
                        return Hit("$label$status · ", note.text, it)
                    }
                }
                find(record.summary, relaxed)?.let { return Hit(if (record.summaryStale) "이전 요약 · " else "요약 · ", record.summary, it) }
                for (summary in record.summaries) {
                    // A day-end summary can describe multiple record modes. Keep it out of type-scoped hits.
                    if (!includeDailyAggregates && summary.kind == "day_end") continue
                    find(summary.text, relaxed)?.let {
                        return Hit(if (summary.stale) "이전 요약 · " else "요약 · ", summary.text, it)
                    }
                }
                find(record.title, relaxed)?.let { return Hit("제목 · ", record.title, it) }
            }
            return null
        }
    }
}
