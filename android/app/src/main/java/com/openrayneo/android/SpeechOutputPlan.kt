// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.text.BreakIterator
import java.util.Locale

/** Bounded, lossless segmentation of an explicitly selected answer.
 * UTF-16 limits match the Android TTS contract. Never silently truncate it. */
internal object SpeechOutputPlan {
    const val MAX_TEXT = 16_000
    private const val MAX_CHUNK = 800

    fun chunks(text: String, engineLimit: Int): List<String> {
        require(text.isNotBlank() && text.length <= MAX_TEXT) {
            "음성 출력은 한 번에 16,000자까지 지원합니다. 더 긴 답변은 나누어 선택하세요."
        }
        require(engineLimit > 0) { "TTS 입력 한도를 확인할 수 없습니다." }
        require(text.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == text) { "올바르지 않은 유니코드 답변" }
        val limit = minOf(engineLimit, MAX_CHUNK)
        val characters = BreakIterator.getCharacterInstance(Locale.KOREAN).apply { setText(text) }
        val sentences = BreakIterator.getSentenceInstance(Locale.KOREAN).apply { setText(text) }
        val result = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            val ceiling = minOf(text.length, start + limit)
            var end = if (characters.isBoundary(ceiling)) ceiling else characters.preceding(ceiling)
            require(end > start) { "한 글자 묶음이 TTS 입력 한도를 초과합니다." }
            if (end < text.length) {
                val sentence = if (sentences.isBoundary(end)) end else sentences.preceding(end)
                if (sentence > start + limit / 2 && characters.isBoundary(sentence)) end = sentence
                else {
                    var boundary = end
                    val floor = start + limit / 2
                    while (boundary > floor) {
                        if (text[boundary - 1].isWhitespace()) { end = boundary; break }
                        boundary = characters.preceding(boundary)
                    }
                }
            }
            result.add(text.substring(start, end))
            start = end
        }
        return result
    }

    fun timeoutMillis(length: Int, rate: Float): Long =
        (15_000L + (length * 450.0 / rate.toDouble().coerceIn(0.75, 1.5)).toLong()).coerceIn(20_000L, 500_000L)
}
