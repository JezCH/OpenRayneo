// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * What a long record must still say after its summary has been written in parts.
 *
 * Splitting a transcript into several requests is what makes a real recording summarizable at all
 * on a free tier, but every part is summarized on its own, so a sentence the answer compresses
 * away is gone from the summary even though it is still in the record. Repeated compaction loses
 * exactly the wrong things: measured on real sessions, instructions about how to work survive at
 * 35.9% and prohibitions at 36.8% while feature requests survive at 93.8%, and a mechanical
 * extraction keeps details at 79.1% where an LLM rewrite keeps 16.0%.
 *
 * So the two kinds of sentence that must never depend on a model's compression are taken out of
 * the transcript mechanically, verbatim, with the utterance they came from: a constraint (하지 마,
 * 빼고, 반드시, … 전에) and an identifier (URL, path, file name, code, amount, date, phone). This
 * runs no model, invents nothing — every quote is a slice of the original sentence — and is
 * appended to the merged summary, so the answer can be checked against the record.
 */
internal object SummaryConservation {
    enum class Kind(val title: String) { CONSTRAINT("제약"), IDENTIFIER("식별자") }

    /** One kept sentence and the utterance it was said in. */
    data class Item(val kind: Kind, val sourceId: String, val quote: String)

    data class Extracted(val items: List<Item>, val omitted: Int)

    /** How many kept sentences one summary may list; the rest is counted, never silently lost. */
    const val MAX_ITEMS = 30

    /** A clause longer than this is quoted around its marker instead of whole. */
    const val MAX_QUOTE = 160

    private val prohibitions = listOf(
        "하지 마", "하지마", "하지 말", "하지말", "안 돼", "안돼", "안 됨", "안됨", "금지",
        "불가", "말고", "빼고", "제외", "없이", "없어야", "하지 않", "쓰지 않",
    )
    private val obligations = listOf("반드시", "꼭 ", "필수", "해야", "하여야", "까지 제출", "까지 보내", "까지 마무리", "까지 완료")
    // A short instruction can specify an output format without an obligation verb. Keep these
    // narrow standalone forms as evidence, never as permission or a confirmed user rule.
    private val formatDirectives = listOf(
        Regex("^(?:보고서|답변|응답|문서|결과|설명|정리)(?:은|는|를|을)?\\s+(?:표로|존댓말로|반말로|목록으로|한국어로|영어로)(?:\\s*[,，]\\s*(?:표로|존댓말로|반말로|목록으로|한국어로|영어로))*[.!?。？！]?$"),
        Regex("^(?:숫자|수치|통계|금액|사실|주장|인용)(?:마다|은|는|를|을)?\\s+(?:출처와 함께|출처 포함|근거와 함께)[.!?。？！]?$"),
    )
    private val identifiers = listOf(
        Regex("https?://\\S+"),
        Regex("[\\w.+-]+@[\\w-]+\\.[\\w.]+"),
        Regex("[A-Za-z]:\\\\[^\\s\"']+"),
        Regex("(?:/[\\w.-]+){2,}/?"),
        Regex("[\\w가-힣()\\[\\]-]+\\.(?:pdf|docx?|xlsx?|pptx?|hwp|hwpx|zip|7z|png|jpe?g|apk|kt|java|md|txt|json|csv|xml|ya?ml)\\b",
            RegexOption.IGNORE_CASE),
        Regex("\\b[A-Z]{2,}[_-]?\\d{2,}\\b"),
        Regex("\\d[\\d,]*(?:\\.\\d+)?\\s*(?:원|만원|억원|억|달러|USD|KRW|%|퍼센트)"),
        Regex("\\d{4}[-./]\\d{1,2}[-./]\\d{1,2}"),
        Regex("\\d{1,2}월\\s*\\d{1,2}일"),
        Regex("\\d{1,2}시(?:\\s*\\d{1,2}분)?"),
        Regex("0\\d{1,2}[- ]?\\d{3,4}[- ]?\\d{4}"),
    )

    /**
     * The constraints and identifiers of [segments], in transcript order. Constraints come first
     * when there are more than [limit], because a prohibition that is compressed away changes what
     * the record means; identifiers can be found again in the record.
     */
    fun extract(segments: List<SpeechSegment>, limit: Int = MAX_ITEMS): Extracted {
        val found = LinkedHashMap<String, Item>()
        for (segment in segments) {
            for (clause in clauses(segment.text)) {
                val quote = normalize(clause)
                if (quote.isEmpty()) continue
                val isConstraint = prohibitions.any { quote.contains(it) } || obligations.any { quote.contains(it) } ||
                    formatDirectives.any { it.matches(quote) }
                val key = segment.id + "\u0000" + quote
                if (isConstraint) {
                    found[key] = Item(Kind.CONSTRAINT, segment.id, quote)
                } else if (!found.containsKey(key) && identifiers.any { it.containsMatchIn(quote) }) {
                    found[key] = Item(Kind.IDENTIFIER, segment.id, quote)
                }
            }
        }
        // Repeated identical quotes must not consume the quota for distinct later evidence.
        val ordered = found.values.distinctBy { it.kind to it.quote }
        val kept = if (ordered.size <= limit) ordered else
            (ordered.filter { it.kind == Kind.CONSTRAINT } + ordered.filter { it.kind == Kind.IDENTIFIER }).take(limit)
        return Extracted(kept, ordered.size - kept.size)
    }

    /**
     * The block appended to a summary written in parts. [labelOf] names the utterance (its time
     * and speaker) so a reader can find the sentence again; the exact segment id is kept with the
     * quote in [Item] and in the memories the answer cites.
     */
    fun render(extracted: Extracted, labelOf: (String) -> String?): String? {
        if (extracted.items.isEmpty()) return null
        return buildString {
            append(HEADER)
            for (item in extracted.items) {
                append("\n- ")
                val label = labelOf(item.sourceId)
                if (label != null) { append('['); append(label); append("] ") }
                append(item.kind.title).append(" · \"").append(item.quote).append('"')
            }
            if (extracted.omitted > 0) append("\n- 그 밖 ").append(extracted.omitted).append("건은 기록 원문에 그대로 있습니다")
        }
    }

    /** Attach evidence without another model call; the original transcript stays authoritative. */
    fun appendTo(summary: String, segments: List<SpeechSegment>, labelOf: (String) -> String?): String =
        render(extract(segments), labelOf)?.let { summary.trimEnd() + "\n\n" + it } ?: summary

    /** The line that starts the appended block, so a reader (and [narrative]) can tell it apart. */
    const val HEADER = "원문 그대로 보존 (요약문에서 빠질 수 있는 제약·식별자):"
    private const val LEGACY_HEADER = "원문 그대로 보존 (나눠 요약하며 요약문에서 빠질 수 있는 제약·식별자):"

    /**
     * A summary without the block it appended, which is what another summary reads.
     *
     * A day summary is written from the summaries of its records; carrying each record's block into
     * the day's request would spend tokens on quotes the day appends again, once, from the day's own
     * speech — and a model reading them would be free to paraphrase them, which is exactly what the
     * block exists to prevent.
     */
    fun narrative(summary: String): String {
        if (!summary.contains(HEADER) && !summary.contains(LEGACY_HEADER)) return summary.trim()
        val lines = summary.lines()
        val kept = ArrayList<String>(lines.size)
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            // Running summaries can contain one evidence block per committed part.
            // Strip only that block, not the narrative of the following part.
            if ((line == HEADER || line == LEGACY_HEADER) &&
                lines.getOrNull(i + 1)?.startsWith("- ") == true) {
                i++
                while (i < lines.size && lines[i].startsWith("- ")) i++
                if (i < lines.size && lines[i].isBlank() && kept.lastOrNull()?.isBlank() == true) i++
            } else {
                kept += line
                i++
            }
        }
        return kept.joinToString("\n").trim()
    }

    /** Sentences of one utterance; a quote never crosses a sentence the speaker ended. */
    private fun clauses(text: String): List<String> = text.split(sentenceBreak)
        .flatMap { it.split("·") }
        .map { bounded(it.trim()) }
        .filter { it.length >= 2 }

    /**
     * A full stop only ends a sentence when a space follows it: `example.org/report.pdf` is one
     * clause, not three, and an identifier must never be cut in half by the splitter.
     */
    private val sentenceBreak = Regex("[.!?。？！]+\\s+|\\n")

    /** Keeps a long clause quotable, around the part that made it worth keeping. */
    private fun bounded(clause: String): String {
        if (clause.length <= MAX_QUOTE) return clause
        val marker = (prohibitions + obligations).map { clause.indexOf(it) }.filter { it >= 0 }.minOrNull()
            ?: identifiers.mapNotNull { regex -> regex.find(clause)?.range?.first }?.minOrNull()
        val start = if (marker == null) 0 else (marker - 40).coerceAtLeast(0)
        return clause.substring(start, minOf(clause.length, start + MAX_QUOTE)).trim()
    }

    private fun normalize(text: String) = text.replace(Regex("\\s+"), " ").trim()
}
