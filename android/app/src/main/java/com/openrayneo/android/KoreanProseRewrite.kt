// SPDX-License-Identifier: MIT
// Adapted from epoko77-ai/im-not-ai at 06e8c3d63007343b04bc2640420b551dce3d27c0:
// quick-rules.md (A-8, C-8, D-1/D-2, E-7, G-1/G-2), metrics_v2.py,
// verify_change_rate.py and verify_gates.py (P2/P5), lexical_layer.py, lexicon.json,
// metrics.py and restore_modality.py (sentence splitting, similarity and alignment),
// strip_injected_commas.py (C-11 review guard).
/*
MIT License

Copyright (c) 2026 epoko77-ai

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
*/
package com.openrayneo.android

/** Only for an explicitly requested Korean prose edit, never captions, speech, tools or memory. */
internal object KoreanProseRewrite {
    const val INSTRUCTION = "한국어 원문의 문체만 보수적으로 다듬으세요. 번역투 이중 피동, 반복되는 대구와 결산 관용구, 불필요한 추상 표현만 문맥에 맞게 정리하세요. " +
        "한 번 쓰인 정상 표현과 의도적인 대구, 전문 용어, 원래 경어체와 문서 구조는 유지하세요. " +
        "인용문, 법률 조문, 코드, 수치·단위·날짜·고유명사·핵심 용어를 그대로 두고, 의무·추측·부정·조건의 강도를 바꾸지 마세요. " +
        "잘 쓰인 문장은 그대로 반환하고, 수정 여부가 애매하면 원문을 유지하세요. 진단·편집·자체 확인을 한 번에 하고 수정 본문만 반환하세요."

    enum class Verdict { ACCEPT, REVIEW, REJECT }

    private val jung = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"
    private val deonticStem = (0 until 11172).filter {
        it % 28 == 0 && jung[(it / 28) % 21] in "ㅏㅐㅓㅔㅕㅘㅙㅚㅝㅞ"
    }.map { (0xAC00 + it).toChar() }.joinToString("")
    private val deontic = Regex("""[$deonticStem]야\s*(?:한다|합니다|했다|하며|하고|하는|할|함|했어요|했어|해요|해서|해도|하지요|하죠|해|하므로|하지만|하면|하겠|하기|하였|하여)|[$deonticStem]야만|필요가\s*있|필요하다|필요합니다|필요해요|요구된다|요구됩니다|시급하다|시급합니다|바람직하다|바람직합니다|촉구한다|당부한다|[가-힣]지\s*않으면\s*안\s*(?:된다|됩니다|되며|돼|되)""")
    private val hedge = Regex("""수\s*있|것으로\s*(?:보인다|보입니다|전망|판단|추정|알려)|가능성[이도은을에]|[을ㄹ]\s*수도|수도\s*있|[로으]\s*보인다|[로으]\s*보입니다|판단된다|판단됩니다|여겨진다|여겨집니다|해석된다|추정된다|기대된다|우려된다|듯하|듯\s*싶|것\s*같(?:다|아요|습니다)|전망(?:이다|된다|한다|했다|입니다|이며|하고)|예상(?:된다|이다|한다|했다|됩니다)|단정하기|여지(?:도|가)?\s*있|배제할\s*수\s*없""")
    private val antithesis = Regex("""(?:가|이)\s*아니라|이기\s*이전에|되기\s*이전에|이기보다""")
    // Stricter than upstream's attribution heuristic for short user-selected drafts.
    private val quotes = Regex(""""[^"]+"|“[^”]+”|「[^」]+」|『[^』]+』""")
    private val whitespace = Regex("""\s+""")
    // C-11 (strip_injected_commas.py): only flag edited sentences; preserve the
    // author's original punctuation and direct quotations. The phone route
    // asks for review rather than automatically deleting a possibly valid comma.
    private val connectiveComma = Regex("""(고|며|지만|면서|는데|아서|어서|여서|해서|져서),(\s)""")
    private val commaQuotes = Regex("""“[^”\n]*”|‘[^’\n]*’|"[^"\n]*"|「[^」\n]*」|『[^』\n]*』|(?<![A-Za-z0-9])'[^'\n]+'(?![A-Za-z0-9])""")
    private val commaSentenceSplit = Regex("""(?<=[.!?…])\s+""")

    internal fun addedConnectiveComma(source: String, edited: String): Boolean {
        fun norm(text: String) = whitespace.replace(text.trim(), " ")
        val original = commaSentenceSplit.split(source).map(::norm).toSet()
        val spans = commaQuotes.findAll(edited).map { it.range }.toList()
        var start = 0
        for (boundary in commaSentenceSplit.findAll(edited)) {
            val end = boundary.range.first
            val piece = edited.substring(start, end)
            if (norm(piece) !in original && connectiveComma.findAll(piece).any { match ->
                    spans.none { start + match.range.first in it }
                }) return true
            start = boundary.range.last + 1
        }
        val piece = edited.substring(start)
        return norm(piece) !in original && connectiveComma.findAll(piece).any { match ->
            spans.none { start + match.range.first in it }
        }
    }


    fun lexicalHints(source: String): String {
        val style = KoreanRewriteMetrics.hints(source)
        return style + KoreanRewriteLexicon.hints(source, maxChars = 2400 - style.length)
    }

    internal fun thresholds(source: String): Pair<Double, Double> {
        val compact = whitespace.replace(source, "")
        val n = compact.codePointCount(0, compact.length)
        if (n <= 150) return 0.55 to 0.75
        if (n >= 400) return 0.30 to 0.50
        val t = (n - 150) / 250.0
        return (0.55 + (0.30 - 0.55) * t) to (0.75 + (0.50 - 0.75) * t)
    }

    /** SequenceMatcher-style longest contiguous matching blocks (autojunk disabled).
     *  Bounded by the explicit draft route; no model, native dependency or network call. */
    internal fun changeRate(source: String, edited: String): Double {
        val a = source.trim().codePoints().toArray()
        val b = edited.trim().codePoints().toArray()
        if (a.contentEquals(b)) return 0.0
        val work = ArrayDeque<IntArray>()
        work.add(intArrayOf(0, a.size, 0, b.size))
        val positions = b.indices.groupBy { b[it] }
        var matched = 0
        while (work.isNotEmpty()) {
            val (alo, ahi, blo, bhi) = work.removeLast()
            var bestI = alo
            var bestJ = blo
            var best = 0
            // Descending target indices preserve the previous row in place.
            // Row stamps replace per-character map allocation on repetitive prose.
            val run = IntArray(bhi - blo + 1)
            val stamp = IntArray(run.size) { -2 }
            for (i in alo until ahi) {
                val matches = positions[a[i]] ?: continue
                for (index in matches.indices.reversed()) {
                    val j = matches[index]
                    if (j >= bhi) continue
                    if (j < blo) break
                    val offset = j - blo
                    val length = if (stamp[offset] == i - 1) run[offset] + 1 else 1
                    run[offset + 1] = length
                    stamp[offset + 1] = i
                    val startI = i - length + 1
                    val startJ = j - length + 1
                    if (length > best || (length == best &&
                            (startI < bestI || (startI == bestI && startJ < bestJ)))) {
                        bestI = startI
                        bestJ = startJ
                        best = length
                    }
                }
            }
            if (best == 0) continue
            matched += best
            if (alo < bestI && blo < bestJ) work.add(intArrayOf(alo, bestI, blo, bestJ))
            if (bestI + best < ahi && bestJ + best < bhi)
                work.add(intArrayOf(bestI + best, ahi, bestJ + best, bhi))
        }
        return 1.0 - 2.0 * matched / (a.size + b.size)
    }

    private fun Regex.countIn(text: String) = findAll(text).count()
    private fun quoteCounts(text: String) = quotes.findAll(text).map { it.value }.groupingBy { it }.eachCount()


    // restore_modality.py: character-bigram Dice and Needleman-Wunsch alignment.
    // Unlike the CLI, the Android draft route never silently replaces aligned sentences.
    private val sentenceSplit = Regex("""(?<=[.!?。])\s+|\n""")
    private data class Sentence(val bigrams: Map<Long, Int>, val size: Int, val duty: Boolean, val uncertain: Boolean)

    private fun sentences(text: String): List<Sentence> = sentenceSplit.split(text.trim())
        .map { it.trim() }.filter { it.isNotEmpty() }.map { sentence ->
            val letters = sentence.codePoints().filter { Character.isLetterOrDigit(it) }.toArray()
            val counts = HashMap<Long, Int>()
            for (i in 0 until letters.lastIndex) {
                val key = (letters[i].toLong() shl 32) or letters[i + 1].toLong()
                counts[key] = (counts[key] ?: 0) + 1
            }
            Sentence(counts, (letters.size - 1).coerceAtLeast(0),
                deontic.containsMatchIn(sentence), hedge.containsMatchIn(sentence))
        }

    private fun similarity(a: Sentence, b: Sentence): Double {
        if (a.size == 0 || b.size == 0) return 0.0
        val (small, large) = if (a.bigrams.size <= b.bigrams.size)
            a.bigrams to b.bigrams else b.bigrams to a.bigrams
        val shared = small.entries.sumOf { (key, count) -> minOf(count, large[key] ?: 0) }
        return 2.0 * shared / (a.size + b.size)
    }

    private fun losesModality(a: Sentence, b: Sentence) =
        (a.duty && !b.duty) || (a.uncertain && !b.uncertain)

    internal fun modalityVerdict(source: String, edited: String): Verdict {
        if (!deontic.containsMatchIn(source) && !hedge.containsMatchIn(source)) return Verdict.ACCEPT
        val before = sentences(source)
        val after = sentences(edited)
        val n = before.size
        val m = after.size
        // Keep the interactive phone route bounded; dense sentence lists need manual review.
        if (n == 0 || m == 0 || n.toLong() * m > 16_384) return Verdict.REVIEW
        val gap = -0.4
        val score = Array(n + 1) { DoubleArray(m + 1) }
        for (i in 1..n) score[i][0] = score[i - 1][0] + gap
        for (j in 1..m) score[0][j] = score[0][j - 1] + gap
        for (i in 1..n) for (j in 1..m) {
            score[i][j] = maxOf(
                score[i - 1][j - 1] + similarity(before[i - 1], after[j - 1]),
                score[i - 1][j] + gap, score[i][j - 1] + gap
            )
        }
        var i = n
        var j = m
        var review = false
        while (i > 0 || j > 0) {
            val sim = if (i > 0 && j > 0) similarity(before[i - 1], after[j - 1]) else 0.0
            if (i > 0 && j > 0 &&
                kotlin.math.abs(score[i][j] - (score[i - 1][j - 1] + sim)) < 1e-9) {
                if (losesModality(before[i - 1], after[j - 1])) {
                    if (sim >= 0.35) return Verdict.REJECT
                    review = true
                }
                i--
                j--
            } else if (i > 0 &&
                kotlin.math.abs(score[i][j] - (score[i - 1][j] + gap)) < 1e-9) {
                if (before[i - 1].duty || before[i - 1].uncertain) review = true
                i--
            } else {
                j--
            }
        }
        // Counts remain a conservative review signal for splits, merges and missed alignments.
        // They are not a hard failure: equivalent wording may use fewer markers.
        if (deontic.countIn(edited) < deontic.countIn(source) ||
            hedge.countIn(edited) < hedge.countIn(source)) review = true
        return if (review) Verdict.REVIEW else Verdict.ACCEPT
    }

    fun assess(source: String, edited: String): Verdict {
        if (source.isBlank() || edited.isBlank() || source.length > 2000 || edited.length > 6000)
            return Verdict.REJECT
        if (source.trim() == edited.trim()) return Verdict.ACCEPT
        if (!DraftRewriteFacts.preserves(source, edited)) return Verdict.REJECT
        if (!KoreanRewriteFootnotes.preserves(source, edited)) return Verdict.REJECT
        if (!KoreanRewriteQuantity.preserves(source, edited)) return Verdict.REJECT
        val structure = KoreanRewriteStructure.assess(source, edited)
        if (structure == KoreanRewriteStructure.Verdict.REJECT) return Verdict.REJECT
        val originalQuotes = quoteCounts(source)
        val newQuotes = quoteCounts(edited)
        if (originalQuotes.any { (quote, count) -> (newQuotes[quote] ?: 0) < count })
            return Verdict.REJECT
        val modality = modalityVerdict(source, edited)
        if (modality == Verdict.REJECT) return Verdict.REJECT
        if (antithesis.countIn(source) >= 5 && antithesis.countIn(edited) == 0) return Verdict.REJECT
        val (warn, abort) = thresholds(source)
        val n = source.trim().codePointCount(0, source.trim().length)
        val m = edited.trim().codePointCount(0, edited.trim().length)
        // Reject impossible similarity before allocating match maps.
        if (1.0 - 2.0 * minOf(n, m) / (n + m) >= abort) return Verdict.REJECT
        val change = changeRate(source, edited)
        return when {
            change >= abort -> Verdict.REJECT
            change >= warn || modality == Verdict.REVIEW ||
                structure == KoreanRewriteStructure.Verdict.REVIEW ||
                addedConnectiveComma(source, edited) ||
                KoreanRewriteLexicon.introducedPriorityIds(source, edited).isNotEmpty() -> Verdict.REVIEW
            else -> Verdict.ACCEPT
        }
    }
}
