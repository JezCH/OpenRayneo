// SPDX-License-Identifier: MIT
// Adapted from epoko77-ai/im-not-ai at 06e8c3d63007343b04bc2640420b551dce3d27c0:
// quick-rules.md (A-8, C-8, D-1/D-2, E-7, G-1/G-2), metrics_v2.py,
// verify_change_rate.py and verify_gates.py (P2/P5), lexical_layer.py, lexicon.json.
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


    // Only the four inspected high-priority entries, not the full 197-entry lexicon.
    // Match hints are advisory; no unconditional search/replace.
    private data class LexicalRule(val id: String, val pattern: Regex, val exclude: Regex?, val hint: String)
    private val lexicalRules = listOf(
        LexicalRule("WEB-018", Regex("""(?:로|으로)\s?읽(?:힌다|힙니다|혀|히는|힐|혔|히며|히고|히기)"""), Regex("""책|소설|글자|문자|바코드|QR|센서|카드|스캐너|발음|음독|훈독|한자"""), "해석된다·보인다를 '~로 읽힌다'로 쓸 때. 유지: 실제 읽기(글자·카드·센서), 비평에서 한 번 쓴 해석."),
        LexicalRule("WEB-024", Regex("""까닭"""), null, "설명·업무 글에서 '이유' 대신 '까닭'을 쓸 때. 유지: 문학적 산문, 인용, 옛글."),
        LexicalRule("ISS-001", Regex("""다음\s?걸음"""), Regex("""발걸음|내딛|걸었|걸어가|한\s?걸음"""), "'다음 단계'라는 뜻으로 '다음 걸음'을 쓸 때(영어 next step 직역). 유지: 실제로 걷는 걸음을 말할 때."),
        LexicalRule("ISS-003", Regex("""(?:범위|요구\s?사항|스펙|사양|일정|버전|결정|설계|계획)(?:을|를)?\s?잠[그가갔근글급]"""), null, "범위·일정·결정을 '잠그다'로 쓸 때(lock in 직역). 유지: 파일·계정·화면을 실제로 잠그는 경우."),
    )

    fun lexicalHints(source: String): String {
        val outside = quotes.replace(source) { " ".repeat(it.value.length) }
        val hits = lexicalRules.filter { rule ->
            rule.pattern.findAll(outside).any { m ->
                val window = outside.substring((m.range.first - 12).coerceAtLeast(0),
                    (m.range.last + 13).coerceAtMost(outside.length))
                rule.exclude?.containsMatchIn(window) != true
            }
        }
        if (hits.isEmpty()) return ""
        return "\n[어휘 점검] 아래 항목은 원문에서 확인된 후보입니다. 문맥에 맞을 때만 고치고 기계적으로 치환하지 마세요. " +
            hits.joinToString(" / ") { it.id + ": " + it.hint }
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

    fun assess(source: String, edited: String): Verdict {
        if (source.isBlank() || edited.isBlank() || source.length > 2000 || edited.length > 6000)
            return Verdict.REJECT
        if (source.trim() == edited.trim()) return Verdict.ACCEPT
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
