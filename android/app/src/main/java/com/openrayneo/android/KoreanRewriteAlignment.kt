// SPDX-License-Identifier: MIT
// Adapted from epoko77-ai/im-not-ai@06e8c3d63007343b04bc2640420b551dce3d27c0, scripts/restore_modality.py.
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

/** One bounded sentence alignment for both modality validation and local restoration. */
internal object KoreanRewriteAlignment {
    private val boundary = Regex("""(?<=[.!?。])\s+|\n""")
    private val nonWord = Regex("""[^\p{L}\p{N}_]""")
    private val space = Regex("""\s+""")
    // A restoration is not a sanitizer: never replace a slice through protected
    // syntax or quotations. Keep the original safety verdict for such drafts.
    private val complex = Regex("""["'“”‘’「」『』]|[\u0060~]|\[|\]|<|>|https?://|www\.|(?m)^\s*(?:#{1,6}\s|[-*+]\s|\d+[.)]\s)""")
    data class Sentence(val text: String, val start: Int, val end: Int,
                        val bigrams: Map<Long, Int>, val size: Int)
    data class Pairing(val before: Sentence?, val after: Sentence?, val similarity: Double)
    data class Restoration(val text: String, val restored: Int, val skipped: Int)

    private fun sentences(text: String): List<Sentence> {
        val out = ArrayList<Sentence>()
        fun add(from: Int, to: Int) {
            var start = from
            var end = to
            while (start < end && text[start].isWhitespace()) start++
            while (end > start && text[end - 1].isWhitespace()) end--
            if (start == end) return
            val value = text.substring(start, end)
            val letters = value.codePoints().filter { Character.isLetterOrDigit(it) }.toArray()
            val counts = HashMap<Long, Int>()
            for (i in 0 until letters.lastIndex) {
                val key = (letters[i].toLong() shl 32) or letters[i + 1].toLong()
                counts[key] = (counts[key] ?: 0) + 1
            }
            out.add(Sentence(value, start, end, counts, (letters.size - 1).coerceAtLeast(0)))
        }
        var start = 0
        for (m in boundary.findAll(text)) {
            add(start, m.range.first)
            start = m.range.last + 1
        }
        add(start, text.length)
        return out
    }

    private fun similarity(a: Sentence, b: Sentence): Double {
        if (a.size == 0 || b.size == 0) return 0.0
        val (small, large) = if (a.bigrams.size <= b.bigrams.size)
            a.bigrams to b.bigrams else b.bigrams to a.bigrams
        val shared = small.entries.sumOf { (key, count) -> minOf(count, large[key] ?: 0) }
        return 2.0 * shared / (a.size + b.size)
    }

    fun align(source: String, edited: String): List<Pairing>? {
        if (source.length > 2000 || edited.length > 6000) return null
        val before = sentences(source)
        val after = sentences(edited)
        val n = before.size
        val m = after.size
        if (n == 0 || m == 0 || n.toLong() * m > 16_384) return null
        val gap = -0.4
        val score = Array(n + 1) { DoubleArray(m + 1) }
        val sims = Array(n) { DoubleArray(m) }
        for (i in 1..n) score[i][0] = score[i - 1][0] + gap
        for (j in 1..m) score[0][j] = score[0][j - 1] + gap
        for (i in 1..n) for (j in 1..m) {
            val sim = similarity(before[i - 1], after[j - 1])
            sims[i - 1][j - 1] = sim
            score[i][j] = maxOf(score[i - 1][j - 1] + sim,
                score[i - 1][j] + gap, score[i][j - 1] + gap)
        }
        val pairs = ArrayList<Pairing>()
        var i = n
        var j = m
        while (i > 0 || j > 0) {
            val sim = if (i > 0 && j > 0) sims[i - 1][j - 1] else 0.0
            if (i > 0 && j > 0 &&
                kotlin.math.abs(score[i][j] - (score[i - 1][j - 1] + sim)) < 1e-9) {
                pairs.add(Pairing(before[--i], after[--j], sim))
            } else if (i > 0 && kotlin.math.abs(score[i][j] - (score[i - 1][j] + gap)) < 1e-9) {
                pairs.add(Pairing(before[--i], null, 0.0))
            } else {
                pairs.add(Pairing(null, after[--j], 0.0))
            }
        }
        return pairs.asReversed()
    }

    private fun tokens(text: String) = space.split(text).map { nonWord.replace(it, "") }
        .filter { it.isNotEmpty() }.toSet()

    private fun splitPiece(before: Sentence, after: Sentence, piece: Sentence): Boolean {
        if (tokens(piece.text).intersect(tokens(before.text)).count { it.length > 1 } >= 2) return true
        if (piece.size == 0) return false
        val shared = piece.bigrams.entries.sumOf { (key, count) ->
            val lost = ((before.bigrams[key] ?: 0) - (after.bigrams[key] ?: 0)).coerceAtLeast(0)
            minOf(count, lost)
        }
        return shared >= 2 && shared.toDouble() / piece.size >= 0.2
    }

    private fun unique(text: String, value: String): Boolean {
        val first = text.indexOf(value)
        return first >= 0 && text.indexOf(value, first + 1) == -1
    }

    /**
     * Port of restore_modality.py's local rollback with stronger phone-draft
     * boundaries: no CLI metadata, protected syntax, or automatic cliche removal.
     * Never use the replacement without the complete existing fidelity gate.
     */
    fun restore(source: String, edited: String, loses: (String, String) -> Boolean): Restoration {
        if (complex.containsMatchIn(source) || complex.containsMatchIn(edited))
            return Restoration(edited, 0, 0)
        val pairs = align(source, edited) ?: return Restoration(edited, 0, 0)
        val replacements = ArrayList<Pair<Sentence, String>>()
        var skipped = 0
        for ((index, pair) in pairs.withIndex()) {
            val before = pair.before ?: continue
            val after = pair.after ?: continue
            if (!loses(before.text, after.text)) continue
            val neighbors = listOfNotNull(pairs.getOrNull(index - 1), pairs.getOrNull(index + 1))
            val mergeGap = neighbors.any { it.before != null && it.after == null }
            val splitGap = neighbors.any { it.before == null && it.after?.let { piece ->
                splitPiece(before, after, piece)
            } == true }
            val foreign = (tokens(after.text) - tokens(before.text)).count { it.length > 1 }
            val merged = mergeGap || splitGap || (after.text.length >= before.text.length * 1.6 && foreign >= 3)
            // Unique on both sides, reject exact substring ambiguity and preserve
            // all separators by replacing right-to-left at original offsets.
            if (pair.similarity < 0.35 || merged ||
                !unique(source, before.text) || !unique(edited, after.text)) {
                skipped++
                continue
            }
            replacements.add(after to before.text)
        }
        // A partial repair is allowed only when every detected loss was safe;
        // otherwise return the unchanged model output for the normal gate.
        // Unlike the upstream CLI, a phone draft cannot establish that an
        // unrelated inserted or deleted sentence is legitimate. Do not promote
        // such output to a repaired result, even when the local loss is clear.
        if (pairs.any { it.before == null || it.after == null || it.similarity < 0.35 })
            return Restoration(edited, 0, skipped + replacements.size)
        if (skipped > 0 || replacements.isEmpty()) return Restoration(edited, 0, skipped)
        val result = StringBuilder(edited)
        for ((after, value) in replacements.asReversed()) result.replace(after.start, after.end, value)
        return Restoration(result.toString(), replacements.size, 0)
    }
}
