// SPDX-License-Identifier: MIT
// Adapted from epoko77-ai/im-not-ai at 06e8c3d63007343b04bc2640420b551dce3d27c0:
// quick-rules.md (A-8, C-8, D-1/D-2, E-7, G-1/G-2), metrics_v2.py,
// verify_change_rate.py and verify_gates.py (P2/P5).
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
    private val quotes = Regex(""""[^"\r\n]+"|“[^”\r\n]+”""")
    private val whitespace = Regex("""\s+""")

    internal fun thresholds(source: String): Pair<Double, Double> {
        val compact = whitespace.replace(source, "")
        val n = compact.codePointCount(0, compact.length)
        val t = ((n - 150) / 250.0).coerceIn(0.0, 1.0)
        return (0.55 - 0.25 * t) to (0.75 - 0.25 * t)
    }

    /** SequenceMatcher-style longest contiguous matching blocks (autojunk disabled).
     *  Bounded by the explicit draft route; no model, native dependency or network call. */
    internal fun changeRate(source: String, edited: String): Double {
        val a = source.trim().codePoints().toArray()
        val b = edited.trim().codePoints().toArray()
        if (a.isEmpty() && b.isEmpty()) return 0.0
        val work = ArrayDeque<IntArray>()
        work.add(intArrayOf(0, a.size, 0, b.size))
        val positions = b.indices.groupBy { b[it] }
        var matched = 0
        while (work.isNotEmpty()) {
            val (alo, ahi, blo, bhi) = work.removeLast()
            var bestI = alo
            var bestJ = blo
            var best = 0
            var prev = emptyMap<Int, Int>()
            for (i in alo until ahi) {
                val next = HashMap<Int, Int>()
                for (j in positions[a[i]].orEmpty()) {
                    if (j < blo) continue
                    if (j >= bhi) break
                    val k = (prev[j - 1] ?: 0) + 1
                    next[j] = k
                    // Strict improvement preserves earliest source/target tie order.
                    if (k > best) {
                        bestI = i - k + 1
                        bestJ = j - k + 1
                        best = k
                    }
                }
                prev = next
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

    fun assess(source: String, edited: String): Verdict {
        if (source.isBlank() || edited.isBlank() || source.length > 2000 || edited.length > 6000)
            return Verdict.REJECT
        if (!DraftRewriteFacts.preserves(source, edited)) return Verdict.REJECT
        val originalQuotes = quoteCounts(source)
        val newQuotes = quoteCounts(edited)
        if (originalQuotes.any { (quote, count) -> (newQuotes[quote] ?: 0) < count })
            return Verdict.REJECT
        // A coarse document-level P5 gate, not upstream's sentence alignment or semantic verification.
        if (deontic.countIn(edited) < deontic.countIn(source) || hedge.countIn(edited) < hedge.countIn(source))
            return Verdict.REJECT
        if (antithesis.countIn(source) >= 5 && antithesis.countIn(edited) == 0) return Verdict.REJECT
        val (warn, abort) = thresholds(source)
        val n = source.trim().codePointCount(0, source.trim().length)
        val m = edited.trim().codePointCount(0, edited.trim().length)
        // Reject impossible similarity before allocating match maps.
        if (1.0 - 2.0 * minOf(n, m) / (n + m) >= abort) return Verdict.REJECT
        val change = changeRate(source, edited)
        return when {
            change >= abort -> Verdict.REJECT
            change >= warn -> Verdict.REVIEW
            else -> Verdict.ACCEPT
        }
    }
}
