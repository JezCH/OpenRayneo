// SPDX-License-Identifier: MIT
// Adapted from epoko77-ai/im-not-ai@06e8c3d63007343b04bc2640420b551dce3d27c0, scripts/checks.py (register and headings).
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

/** Fidelity checks adapted from upstream checks.py. No authorship inference. */
internal object KoreanRewriteStructure {
    enum class Verdict { ACCEPT, REVIEW, REJECT }
    private val whitespace = Regex("""\s+""")
    private val headingPrefix = Regex("""^(?:#{1,6}\s+|[ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩⅪⅫ]+\.\s*|\d{1,2}\.\s+|\(\d{1,2}\)\s*|제\d+[장절]\s*)""")
    private val markdownHeading = Regex("""^#{1,6}\s+""")
    private val proseEnding = Regex("""(?:다|요|음|함|까)\s*[.?!]$""")
    private val headingDecoration = Regex("""[\u200d\u20e3\ufe0f\u25a0-\u25ff\u2600-\u27bf\u2b00-\u2bff\x{1f000}-\x{1faff}]""")
    private val headingCliche = Regex("""\s*(?:에\s?(?:대한|관한)\s?(?:고찰|소고|단상|탐구|소론)|에\s?대하여|[:：]\s?(?:고찰|소고))\s*([?？]?)$""")
    private val hayeot = Regex("하였")
    private val haess = Regex("했")
    private val sentenceEnd = Regex("""[.?!…]+(?=\s|$)""")
    private val hayeotConn = Regex("""하였(?:고|으며|으나|으니|으므로|는데|지만)""")
    private val yoEnding = Regex("""(?<![필중개수주소강동풍])요\s*(?:[.?!…]|$)""", RegexOption.MULTILINE)
    private val cliches = listOf(
        Regex("""기록적인\s*성과"""), Regex("""괄목할\s*만한"""),
        Regex("""로\s*평가(?:된다|받|되)"""), Regex("주목받"), Regex("""크게\s*기여"""),
        Regex("""중요한\s*역할을\s*(?:한다|했다|할)"""), Regex("""시사하는\s*바가\s*크"""), Regex("""의미가\s*크다""")
    )
    // A closing fence may be longer, but must use the same character.
    private val fencedCode = Regex("(?m)^ {0,3}((`|~)\\2{2,}+)[^\\n]*\\n[\\s\\S]*?(?:^ {0,3}\\1\\2*[ \\t]*$|\\z)")
    private val tickRun = Regex("`+")
    // Upstream CLI finalizer appends this metadata; phone edits return only prose.
    private val summaryBlock = Regex("""<!--\s*HUMANIZE-SUMMARY\b[\s\S]*?(?:-->|\z)""")
    private val quotes = Regex(""""[^"]+"|“[^”]+”|‘[^’]+’|「[^」]+」|『[^』]+』|(?<![A-Za-z0-9])'[^'\n]+'(?![A-Za-z0-9])""")

    private fun norm(text: String) = whitespace.replace(text.trim(), " ")
    private fun Regex.count(text: String) = findAll(text).count()
    private fun mask(regex: Regex, text: String) = regex.replace(text) { m ->
        m.value.map { if (it == '\n') '\n' else ' ' }.joinToString("")
    }
    // Match whole runs by length, without backtracking across long malformed input.
    // Do not pair inline delimiters across a fenced block.
    private fun inlineRanges(text: String, start: Int, end: Int): List<IntRange> {
        val runs = tickRun.findAll(text.substring(start, end)).map { it.range }.toList()
        val next = IntArray(runs.size) { -1 }
        val lastByLength = HashMap<Int, Int>()
        for (i in runs.indices.reversed()) {
            val length = runs[i].last - runs[i].first + 1
            next[i] = lastByLength.put(length, i) ?: -1
        }
        val spans = ArrayList<IntRange>()
        var i = 0
        while (i < runs.size) {
            val j = next[i]
            if (j < 0) { i++; continue }
            spans.add((start + runs[i].first)..(start + runs[j].last))
            i = j + 1
        }
        return spans
    }

    internal fun codeRanges(text: String): List<IntRange> {
        val spans = ArrayList<IntRange>()
        var start = 0
        for (fence in fencedCode.findAll(text)) {
            spans.addAll(inlineRanges(text, start, fence.range.first))
            spans.add(fence.range)
            start = fence.range.last + 1
        }
        spans.addAll(inlineRanges(text, start, text.length))
        return spans
    }

    internal fun maskRanges(text: String, spans: List<IntRange>): String {
        if (spans.isEmpty()) return text
        val chars = text.toCharArray()
        for (span in spans) for (i in span) if (chars[i] != '\n') chars[i] = ' '
        return String(chars)
    }

    internal fun maskCode(text: String): String = maskRanges(text, codeRanges(text))
    private fun codes(text: String): List<String> = codeRanges(text).map { text.substring(it) }
    private fun withoutCode(text: String) = maskCode(text)
    private fun quoteCounts(text: String) = quotes.findAll(withoutCode(text))
        .map { it.value }.groupingBy { it }.eachCount()
    private fun body(text: String) = mask(quotes, withoutCode(text))
    // Adapt the upstream humanize_asserts.register_of contract for short drafts.
    // Unknown endings and mixed registers are not forced into a speech level.
    private enum class Register { FORMAL, POLITE, PLAIN }
    private val registerSplit = Regex("""[.!?…\n]+""")
    private val plainEnding = Regex("""(?:[했았었였겠한된있없인난온간렸왔친낸본둔준쓴든른는]다|[가-힣](?:한다|된다|이다|하다|되다))$""")
    private fun register(text: String): Register? {
        val observed = mutableSetOf<Register>()
        for (part in registerSplit.split(text)) {
            val s = part.trim().trimEnd('"', '\'', '”', '’', '》', '」', '』', ')', ']').trimEnd()
            val stem = s.getOrNull(s.length - 3)
            val formal = (s.endsWith("니다") || s.endsWith("니까")) &&
                stem != null && stem in '가'..'힣' && (stem.code - 0xAC00) % 28 == 17
            val previous = s.getOrNull(s.length - 2)
            val polite = previous != null && previous in '가'..'힣' &&
                (s.endsWith("죠") || (s.endsWith("요") && previous !in "필중개수주소강동풍"))
            when {
                formal -> observed.add(Register.FORMAL)
                polite -> observed.add(Register.POLITE)
                plainEnding.containsMatchIn(s) -> observed.add(Register.PLAIN)
            }
            if (observed.size > 1) return null
        }
        return observed.singleOrNull()
    }

    private fun headingKey(line: String) = norm(headingCliche.replace(norm(headingDecoration.replace(line, ""))) { it.groupValues[1] })
    private fun headings(text: String): List<String> = text.lineSequence().map { it.trim() }.filter { line ->
        headingPrefix.containsMatchIn(line) &&
            (markdownHeading.containsMatchIn(line) || (line.length <= 50 && !proseEnding.containsMatchIn(line))) &&
            headingPrefix.replaceFirst(line, "").isNotBlank()
    }.map(::headingKey).toList()

    fun assess(source: String, edited: String): Verdict {
        if (codes(source) != codes(edited)) return Verdict.REJECT
        // Preserve an existing literal summary, but reject newly injected metadata.
        if (summaryBlock.findAll(withoutCode(source)).map { it.value }.toList() !=
            summaryBlock.findAll(withoutCode(edited)).map { it.value }.toList()) return Verdict.REJECT
        // Preserve all original quotations, including single-quote forms.
        // Code is already protected exactly; exclude it from quote matching.
        val oldQuotes = quoteCounts(source)
        val newQuotes = quoteCounts(edited)
        if (oldQuotes.any { (quote, count) -> (newQuotes[quote] ?: 0) < count }) return Verdict.REJECT
        // Compare headings in order, including duplicates and Markdown depth.
        // For short phone drafts, explicit Markdown headings are always structural.
        val a = headings(mask(fencedCode, source))
        val b = headings(mask(fencedCode, edited))
        if (a != b) return Verdict.REVIEW
        val before = body(source)
        val after = body(edited)
        val originalRegister = register(before)
        val editedRegister = register(after)
        if (originalRegister != null && editedRegister != null && originalRegister != editedRegister)
            return Verdict.REVIEW
        val oldH = hayeot.count(before)
        val newH = hayeot.count(after)
        val newSentences = sentenceEnd.count(after) - sentenceEnd.count(before)
        val splitConnections = (hayeotConn.count(before) - hayeotConn.count(after)).coerceAtLeast(0)
        val allowed = if (oldH > 0 && !haess.containsMatchIn(before))
            (newSentences - splitConnections).coerceAtLeast(0) else 0
        if (newH - oldH > allowed) return Verdict.REVIEW
        val oldYo = yoEnding.count(before)
        val newYo = yoEnding.count(after)
        if (oldYo >= 3 && newYo * 2 < oldYo) return Verdict.REVIEW
        if (cliches.any { it.count(after) > it.count(before) }) return Verdict.REVIEW
        return Verdict.ACCEPT
    }
}
