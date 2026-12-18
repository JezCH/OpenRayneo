// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** UTF-16 size matches the notification path. Never silently discard the rest. */
internal object ExternalHudText {
    const val MAX_INPUT = 4000
    const val PAGE_LENGTH = 100
    private val graphemes = Regex("\\X")

    private fun normalize(input: String) = input.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()

    fun pages(input: String): List<String> = pages(input, PAGE_LENGTH)

    /** Reserve space for a repeated context label inside the same wire limit. */
    fun pages(input: String, pageLength: Int): List<String> {
        require(input.length <= MAX_INPUT)
        require(pageLength in 2..PAGE_LENGTH)
        return paginate(normalize(input), pageLength)
    }

    private fun paginate(clean: String, pageLength: Int = PAGE_LENGTH): List<String> {
        if (clean.isBlank()) return emptyList()
        // Preserve extended grapheme clusters, including decomposed Hangul and emoji.
        val boundaries = graphemes.findAll(clean).map { it.range.last + 1 }.toList()
        // Prefer a complete sentence when the final portion of the page permits it.
        // Locale-aware sentence boundaries avoid treating a decimal point as a sentence.
        val sentences = java.text.BreakIterator.getSentenceInstance(java.util.Locale.KOREAN)
            .apply { setText(clean) }
        val sentenceEnds = generateSequence(sentences.first()) {
            sentences.next().takeIf { it != java.text.BreakIterator.DONE }
        }.toSet()
        val result = mutableListOf<String>()
        var start = 0
        while (start < clean.length) {
            val limit = minOf(start + pageLength, clean.length)
            // A single pathological cluster can exceed the wire limit. Only then
            // fall back to a code-point-safe split; never discard the remaining text.
            var end = boundaries.lastOrNull { it > start && it <= limit } ?: limit
            if (end < clean.length && Character.isHighSurrogate(clean[end - 1]) && Character.isLowSurrogate(clean[end])) end--
            if (end < clean.length) {
                // Prefer a nearby word boundary without turning long words into
                // lots of short pages or altering the original spaces.
                val word = boundaries.lastOrNull { it >= start + pageLength - minOf(20, pageLength / 5) && it <= end &&
                    clean[it - 1].isWhitespace() && !clean[it].isWhitespace() }
                val sentence = boundaries.lastOrNull {
                    it >= start + pageLength - minOf(30, pageLength * 3 / 10) && it <= end && it in sentenceEnds &&
                        clean.substring(start, it).isNotBlank()
                }
                if (sentence != null) end = sentence
                else if (word != null && clean.substring(start, word).isNotBlank()) end = word
            }
            val page = clean.substring(start, end)
            if (page.isNotBlank()) result.add(page)
            start = end
        }
        return result
    }
    // Saved manuscripts use the same HUD page policy in bounded, grapheme-safe chunks.
    // Version 2 normalizes the entire manuscript once; prior page indices must not be reused.
    const val READER_VERSION = 2
    const val READER_MAX_BYTES = 100_000
    fun readerPages(input: String): List<String> {
        require(input.indices.none { i ->
            input[i].isHighSurrogate() && (i == input.lastIndex || !input[i + 1].isLowSurrogate()) ||
                input[i].isLowSurrogate() && (i == 0 || !input[i - 1].isHighSurrogate())
        }) { "잘못된 유니코드 문자가 있습니다." }
        require(input.length <= READER_MAX_BYTES && input.toByteArray(Charsets.UTF_8).size <= READER_MAX_BYTES) { "읽기 원고는 UTF-8 100,000바이트 이하만 지원합니다." }
        val clean = normalize(input)
        val result = mutableListOf<String>()
        var start = 0
        var end = 0
        for (match in graphemes.findAll(clean)) {
            val next = match.range.last + 1
            require(next - match.range.first <= MAX_INPUT) { "지원하지 않는 긴 문자 조합입니다." }
            if (next - start > MAX_INPUT) {
                result.addAll(paginate(clean.substring(start, end)))
                start = end
            }
            end = next
        }
        if (end > start) result.addAll(paginate(clean.substring(start, end)))
        return result
    }

    fun validPage(text: String): Boolean = text.isNotBlank() && text.length <= PAGE_LENGTH && text.none { it.isISOControl() }
}

/** Transport write result is not a firmware acknowledgement or visible HUD confirmation. */
internal data class ExternalHudTransfer(
    val page: Int = -1,
    val phase: Phase = Phase.IDLE,
) {
    enum class Phase { IDLE, WRITING, WRITTEN, FAILED }
    val busy: Boolean get() = phase == Phase.WRITING
    val label: String get() = when (phase) {
        Phase.IDLE -> ""
        Phase.WRITING -> "통신 쓰기 대기 중"
        Phase.WRITTEN -> "통신 쓰기 완료 · 안경 표시 미확인"
        Phase.FAILED -> "통신 쓰기 실패 또는 연결 변경 · 자동 재전송 없음"
    }
    fun complete(success: Boolean): ExternalHudTransfer =
        if (!busy) this else copy(phase = if (success) Phase.WRITTEN else Phase.FAILED)
}
