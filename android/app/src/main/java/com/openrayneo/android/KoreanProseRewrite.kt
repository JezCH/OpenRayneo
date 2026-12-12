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

import java.text.Normalizer

/** Only for an explicitly requested Korean prose edit, never captions, speech, tools or memory. */
internal object KoreanProseRewrite {
    const val INSTRUCTION = "한국어 원문의 문체만 보수적으로 다듬으세요. 번역투 이중 피동, 반복되는 대구와 결산 관용구, 불필요한 추상 표현만 문맥에 맞게 정리하세요. " +
        "한 번 쓰인 정상 표현과 의도적인 대구, 전문 용어, 원래 경어체와 문서 구조는 유지하세요. " +
        "인용문, 법률 조문, 코드, 수치·단위·날짜·고유명사·핵심 용어를 그대로 두고, 의무·추측·부정·조건의 강도를 바꾸지 마세요. " +
        "편집 전에 각 문장의 주어·목적어·보어에서 핵심 내용 명사·개념어 원형을 내부적으로 기록하세요. 앵커를 동의어로 바꾸거나 없애지 말고, 누락된 문장은 원문으로 되돌리세요. " +
        "인과·조건·시간 순서, 주체와 대상, 한정 범위, 사례와 톤의 방향을 원문과 직접 대조하고 없던 주장을 추가하지 마세요. " +
        "잘 쓰인 문장은 그대로 반환하고, 수정 여부가 애매하면 원문을 유지하세요. 진단·편집·자체 확인을 한 번에 하고 수정 본문만 반환하세요."

    enum class Verdict { ACCEPT, REVIEW, REJECT }

    private val jung = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"
    private val deonticStem = (0 until 11172).filter {
        it % 28 == 0 && jung[(it / 28) % 21] in "ㅏㅐㅓㅔㅕㅘㅙㅚㅝㅞ"
    }.map { (0xAC00 + it).toChar() }.joinToString("")
    private val deontic = Regex("""[$deonticStem]야\s*(?:한다|합니다|했다|하며|하고|하는|할|함|했어요|했어|해요|해서|해도|하지요|하죠|해|하므로|하지만|하면|하겠|하기|하였|하여)|[$deonticStem]야만|필요가\s*있|필요하다|필요합니다|필요해요|요구된다|요구됩니다|시급하다|시급합니다|바람직하다|바람직합니다|촉구한다|당부한다|[가-힣]지\s*않으면\s*안\s*(?:된다|됩니다|되며|돼|되)""")
    private val hedge = Regex("""수\s*있|것으로\s*(?:보인다|보입니다|전망|판단|추정|알려)|가능성[이도은을에]|[을ㄹ]\s*수도|수도\s*있|[로으]\s*보인다|[로으]\s*보입니다|판단된다|판단됩니다|여겨진다|여겨집니다|해석된다|추정된다|기대된다|우려된다|듯하|듯\s*싶|것\s*같(?:다|아요|습니다)|전망(?:이다|된다|한다|했다|입니다|이며|하고)|예상(?:된다|이다|한다|했다|됩니다)|단정하기|여지(?:도|가)?\s*있|배제할\s*수\s*없""")
    private val antithesis = Regex("""(?:가|이)\s*아니라|이기\s*이전에|되기\s*이전에|이기보다""")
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
        val code = KoreanRewriteStructure.codeRanges(edited)
        val spans = code + commaQuotes.findAll(KoreanRewriteStructure.maskRanges(edited, code)).map { it.range }.toList()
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


    // Adapt the NFC/line-ending portion of upstream scripts/sanitize_text.py.
    // Use a comparison copy only: never strip joiners, emoji tags, controls,
    // significant spaces, or change the user's original text or code spans.
    internal fun comparisonText(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFC)
            .replace("\r\n", "\n").replace('\r', '\n')
            .replace('\u2028', '\n').replace('\u2029', '\n')

    internal fun containsKorean(text: String): Boolean = comparisonText(text).any { it in '가'..'힣' }

    fun lexicalHints(source: String): String {
        val comparison = comparisonText(source)
        val style = KoreanRewriteMetrics.hints(comparison)
        return style + KoreanRewriteLexicon.hints(comparison, maxChars = 2400 - style.length)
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


    private fun losesModality(before: String, after: String) =
        (deontic.containsMatchIn(before) && !deontic.containsMatchIn(after)) ||
        (hedge.containsMatchIn(before) && !hedge.containsMatchIn(after))

    internal fun modalityVerdict(rawSource: String, rawEdited: String): Verdict {
        val source = comparisonText(rawSource)
        val edited = comparisonText(rawEdited)
        val oldNegation = KoreanRewritePolarity.count(source)
        val newNegation = KoreanRewritePolarity.count(edited)
        if (!deontic.containsMatchIn(source) && !hedge.containsMatchIn(source) &&
            oldNegation == 0 && newNegation == 0) return Verdict.ACCEPT
        val pairs = KoreanRewriteAlignment.align(source, edited) ?: return Verdict.REVIEW
        var review = oldNegation != newNegation
        for (pair in pairs) {
            if (KoreanRewritePolarity.changed(pair.before?.text.orEmpty(), pair.after?.text.orEmpty()))
                review = true
            val before = pair.before?.text ?: continue
            val after = pair.after?.text
            if (after == null) {
                if (deontic.containsMatchIn(before) || hedge.containsMatchIn(before)) review = true
            } else if (losesModality(before, after)) {
                if (pair.similarity >= 0.35) return Verdict.REJECT
                review = true
            }
        }
        if (deontic.countIn(edited) < deontic.countIn(source) ||
            hedge.countIn(edited) < hedge.countIn(source)) review = true
        return if (review) Verdict.REVIEW else Verdict.ACCEPT
    }

    /**
     * Local finalization for explicit HUMANIZE, never another model call.
     * Review-only lexical candidates can be recovered by the same bounded
     * alignment as modality losses. Preserve the previous result on ambiguity.
     */
    fun finalizeCandidate(source: String, edited: String): String? {
        val initial = assess(source, edited)
        if (initial == Verdict.ACCEPT) return edited
        if (source.isBlank() || edited.isBlank() || source.length > 2000 || edited.length > 6000)
            return null
        val fallback = if (initial == Verdict.REVIEW) edited else null
        // Restoration writes at exact raw offsets. Do not mix normalized
        // comparison spans with the original text when their forms differ.
        if (comparisonText(source) != source || comparisonText(edited) != edited) return fallback
        if (!DraftRewriteFacts.preserves(source, edited, strictOccurrences = true) ||
            !KoreanRewriteFootnotes.preserves(source, edited) ||
            !KoreanRewriteQuantity.preserves(source, edited)) return fallback
        val modalityLoss = modalityVerdict(source, edited) == Verdict.REJECT
        val lexicalRepair = KoreanRewriteLexicon.repairPredicate(source, edited)
        if (!modalityLoss && lexicalRepair == null) return fallback
        val restored = KoreanRewriteAlignment.restore(source, edited) { originalSentence, editedSentence ->
            (modalityLoss && losesModality(originalSentence, editedSentence)) ||
                lexicalRepair?.invoke(originalSentence, editedSentence) == true
        }
        if (restored.restored == 0) return fallback
        // Full acceptance is required; an unresolved injection, changed
        // structure, quantity, modality or excessive change cannot be hidden.
        return if (assess(source, restored.text) == Verdict.ACCEPT) restored.text else fallback
    }

    fun assess(source: String, edited: String): Verdict {
        if (source.isBlank() || edited.isBlank() || source.length > 2000 || edited.length > 6000)
            return Verdict.REJECT
        if (source.trim() == edited.trim()) return Verdict.ACCEPT
        if (!DraftRewriteFacts.preserves(source, edited, strictOccurrences = true)) return Verdict.REJECT
        if (!KoreanRewriteFootnotes.preserves(source, edited)) return Verdict.REJECT
        if (!KoreanRewriteQuantity.preserves(source, edited)) return Verdict.REJECT
        val structure = KoreanRewriteStructure.assess(source, edited)
        if (structure == KoreanRewriteStructure.Verdict.REJECT) return Verdict.REJECT
        val modality = modalityVerdict(source, edited)
        if (modality == Verdict.REJECT) return Verdict.REJECT
        val before = comparisonText(source)
        val after = comparisonText(edited)
        if (antithesis.countIn(before) >= 5 && antithesis.countIn(after) == 0) return Verdict.REJECT
        val (warn, abort) = thresholds(before)
        val n = before.trim().codePointCount(0, before.trim().length)
        val m = after.trim().codePointCount(0, after.trim().length)
        // Reject impossible similarity before allocating match maps.
        if (1.0 - 2.0 * minOf(n, m) / (n + m) >= abort) return Verdict.REJECT
        val change = changeRate(before, after)
        return when {
            change >= abort -> Verdict.REJECT
            change >= warn || modality == Verdict.REVIEW ||
                structure == KoreanRewriteStructure.Verdict.REVIEW ||
                addedConnectiveComma(before, after) ||
                KoreanRewriteLexicon.introducedPriorityIds(before, after).isNotEmpty() -> Verdict.REVIEW
            else -> Verdict.ACCEPT
        }
    }
}
