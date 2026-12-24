// SPDX-License-Identifier: Apache-2.0
// 제안 코드 · OpenRayneo android/app/src/main/java/com/openrayneo/android/CaptionText.kt (신규)
// 의존성 없음(순수 Kotlin) → JVM 단위테스트 가능. 알고리즘은 work/caption-lab/algorithms.py로 검증(12/12).
package com.openrayneo.android

/**
 * 자막 텍스트의 결정적 후처리.
 *
 * sherpa-onnx 트랜스듀서 결과의 `tokens`에는 단어 시작 표시 `▁`가 들어 있다.
 * v2.0.1의 `result.text`가 한글 사이 공백을 지우는 문제(#4128)를 문자열 diff로 추정하지 않고,
 * 토큰에서 직접 문장을 만든다. 모델·버전이 바뀌어도 같은 규칙이 적용된다.
 */
internal object CaptionText {
    private const val WORD_START = '\u2581' // ▁
    private const val SENTENCE_PUNCT = ".?!。？！"
    private const val CLOSERS = ")]}」』】”’"
    private const val OPENERS = "([{「『【“‘"

    /** 토큰 배열 → 한국어 문장. 문장부호 앞 공백 제거, 괄호 뒤 공백 제거, 중복 공백 축약. */
    fun fromTokens(tokens: Array<String>): String {
        val out = StringBuilder(tokens.sumOf { it.length } + 8)
        for (token in tokens) {
            for (raw in token) {
                val ch = if (raw == WORD_START) ' ' else raw
                when {
                    ch == ' ' -> if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
                    ch in SENTENCE_PUNCT || ch in CLOSERS || ch == ',' -> {
                        while (out.isNotEmpty() && out.last() == ' ') out.setLength(out.length - 1)
                        out.append(ch)
                    }
                    else -> out.append(ch)
                }
            }
        }
        return out.toString().trim().replace(Regex(" {2,}"), " ")
    }

    /** Restore only word boundaries evidenced by the recognizer's actual tokens.
     * The decoded text remains authoritative for every non-space character.
     * This preserves ITN, punctuation, names and recognition errors rather than
     * guessing a new transcription. Shared by captions and explicit voice turns. */
    fun restoreTokenSpacing(decoded: String, tokens: Array<String>): String {
        val text = decoded.trim()
        if (tokens.isEmpty() || text.none { it in '가'..'힣' }) return text
        val rebuilt = fromTokens(tokens)
        return if (rebuilt.filterNot { it == ' ' } == text.filterNot { it == ' ' }) rebuilt else text
    }

    /** 문장을 끝내지 않는 연결 어미. 뒤에 절이 이어지므로 여기서 자르면 문장이 잘린다. */
    private val CONTINUATIONS = arrayOf(
        "고", "서", "며", "면서", "면", "니까", "는데", "지만", "러", "려고", "도록",
        "다가", "거나", "든지", "든가", "자마자", "므로", "이고", "하고", "해서",
    )

    /** 종결 어미로 흔한 꼬리. 문장부호가 없을 때만 쓴다. */
    private val FINALS = arrayOf("다", "요", "까", "죠", "네", "지", "군", "냐", "니", "자", "라", "어", "아", "야")

    fun endsSentence(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (t.last() in SENTENCE_PUNCT || t.last() in CLOSERS) return true
        val core = t.trimEnd(' ', ',', '、')
        if (core.isEmpty()) return false
        if (CONTINUATIONS.any { core.endsWith(it) }) return false
        return FINALS.any { core.endsWith(it) }
    }

    /**
     * BGM 구간에서 잡음이 단어로 디코드된 가설을 버린다.
     * VAD가 최근 1.5초 안에 음성을 거의 못 봤고(speechRatio < 0.15) 토큰 평균 확률이 낮으면(<0.35)
     * 잡음으로 본다. 실제 발화는 VAD 비율이 높아 확률이 낮아도 살린다.
     */
    fun accept(text: String, tokenProbs: FloatArray, speechRatio: Float): Boolean {
        if (text.isBlank()) return false
        if (tokenProbs.isEmpty()) return true
        val mean = tokenProbs.sum() / tokenProbs.size
        return !(speechRatio < 0.15f && mean < 0.35f)
    }

    /** sherpa-onnx v2.0.1 transducer exports LogSoftmax scores through JNI
     * unchanged. Unknown/malformed scores are not evidence for deleting speech. */
    fun acceptLogProbs(text: String, logProbs: FloatArray, tokenCount: Int, speechRatio: Float): Boolean {
        if (text.isBlank()) return false
        if (speechRatio >= 0.15f || logProbs.isEmpty() || logProbs.size != tokenCount ||
            logProbs.any { !it.isFinite() || it > 0f }) return true
        val mean = logProbs.sumOf { kotlin.math.exp(it.toDouble()) } / logProbs.size
        return !(speechRatio < 0.15f && mean < 0.35)
    }

    /** 영어 절에 서술어가 있는지. EN→KO 초안을 서술어 전에 내보내면 한국어 문장이 비문이 된다. */
    private val AUX = setOf(
        "is", "are", "was", "were", "be", "been", "am", "do", "does", "did", "have", "has", "had",
        "will", "would", "can", "could", "should", "may", "might", "must", "need", "ought",
    )
    private val IRREGULAR = setOf(
        "go", "goes", "went", "gone", "get", "gets", "got", "make", "makes", "made", "take", "takes", "took",
        "see", "sees", "saw", "seen", "come", "comes", "came", "know", "knows", "knew", "think", "thinks",
        "want", "wants", "like", "likes", "look", "looks", "say", "says", "said", "give", "gives", "gave",
        "find", "finds", "found", "tell", "tells", "told", "feel", "feels", "felt", "keep", "keeps", "kept",
        "let", "put", "run", "runs", "ran", "show", "shows", "showed", "try", "tries", "tried", "use", "uses",
    )

    fun hasClauseVerb(prefix: String): Boolean {
        val words = prefix.lowercase().split(Regex("[^a-z']+")).filter { it.isNotEmpty() }
        return words.any { w -> w in AUX || w in IRREGULAR || w.endsWith("ed") || w.endsWith("ing") }
    }

    /** A recognized lexical hypothesis is eligible for a revisable draft.
     * No stable-prefix, clause, or character-count prerequisite. The MT result
     * is provisional; a subsequent source correction may replace it entirely. */
    fun readyMediaDraft(prefix: String, language: String): Boolean =
        language in setOf("en", "ja", "zh") && prefix.any(Char::isLetterOrDigit)

    /** A completed speculative translation may be displayed while the source
     * grows, but not after its underlying source has been corrected.
     * In English, do not treat the middle of a growing word as a boundary. */
    fun draftStillSupported(current: String, source: String, language: String): Boolean {
        if (source.isBlank() || !current.startsWith(source)) return false
        if (current == source || language != "en") return true
        return !source.last().isLetterOrDigit() ||
            (!current[source.length].isLetterOrDigit() && current[source.length] != '\'')
    }

    /**
     * Removes the leading part of [current] that repeats the tail of [previous].
     *
     * A streaming segment starts with the last 0.5 s of the previous one (the overlap that keeps the
     * boundary syllable), so the first hypothesis of the new segment begins with words the listener
     * already read. Only a whole-word repetition, or a character run that ends exactly on a word
     * boundary, is removed: a word genuinely repeated inside a sentence stays.
     */
    fun stripRepeatedPrefix(previous: String, current: String): String {
        val prev = previous.trim()
        val next = current.trim()
        if (prev.isEmpty() || next.isEmpty()) return next
        val prevWords = prev.split(Regex("\\s+"))
        val nextWords = next.split(Regex("\\s+"))
        var words = 0
        for (count in minOf(prevWords.size, nextWords.size) downTo 1) {
            if ((0 until count).all { i -> content(prevWords[prevWords.size - count + i]) == content(nextWords[i]) }) {
                words = count; break
            }
        }
        if (words > 0) {
            if (words == nextWords.size) return ""
            return nextWords.drop(words).joinToString(" ")
        }
        // A script written without spaces: the overlap can only be cut where no word is split.
        val left = content(prev)
        val right = content(next)
        val spaced = next.any { it.isWhitespace() }
        if (left.isEmpty() || right.isEmpty()) return next
        for (length in minOf(left.length, right.length, MAX_OVERLAP_CHARS) downTo MIN_OVERLAP_CHARS) {
            if (!left.regionMatches(left.length - length, right, 0, length)) continue
            var count = 0
            var cut = 0
            while (cut < next.length && count < length) { if (next[cut].isLetterOrDigit()) count++; cut++ }
            if (spaced && cut < next.length && next[cut].isLetterOrDigit()) return next
            return next.substring(cut).trimStart(' ', ',', '.')
        }
        return next
    }

    private fun content(text: String): String = text.lowercase().filter { it.isLetterOrDigit() }

    private const val MIN_OVERLAP_CHARS = 2
    private const val MAX_OVERLAP_CHARS = 24
}
