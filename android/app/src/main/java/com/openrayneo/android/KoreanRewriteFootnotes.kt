// SPDX-License-Identifier: MIT
// Adapted from epoko77-ai/im-not-ai@06e8c3d63007343b04bc2640420b551dce3d27c0, scripts/checks.py (footnotes).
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

/** Source fidelity checks for explicit prose rewriting, not a citation fact checker. */
internal object KoreanRewriteFootnotes {
    private val defLine = Regex("""^\s*\d{1,3}\)\s""")
    private val inline = Regex("""(?<=\S)(?<![(\d])(?<!\d\.)(\d{1,3})\)""")
    private val label = Regex("""(?:^|(?<=\s))(\d{1,3})\)\s""")
    private val numeric = Regex("""\d+(?:[.,]\d+)*""")
    private val superscript = Regex("""(?<![A-Za-z0-9])([⁰¹²³⁴⁵⁶⁷⁸⁹]{1,3})⁾?""")
    private val bracket = Regex("""(?<=\S)\[(\d{1,3})\]""")
    private val definitionPrefix = Regex("""^\s*\d{1,3}\)\s*""")
    private val ws = Regex("""\s+""")
    private val superDigits = "⁰¹²³⁴⁵⁶⁷⁸⁹"
    private enum class Kind { INLINE, SUPERSCRIPT, BRACKET }
    private data class Marker(val id: String, val anchor: String?, val kind: Kind)
    private data class Snapshot(val markers: List<Marker>, val references: Set<String>,
                                val definitions: Map<String, List<String>>)

    private fun snapshot(text: String): Snapshot {
        val markers = mutableListOf<Marker>()
        val refs = mutableSetOf<String>()
        val defs = linkedMapOf<String, MutableList<String>>()
        // Track absolute offsets without losing CR/LF or blank lines.
        var offset = 0
        for (line in text.split('\n')) {
            if (defLine.containsMatchIn(line)) {
                val labels = label.findAll(line).toList()
                labels.forEachIndexed { i, mark ->
                    val end = labels.getOrNull(i + 1)?.range?.first ?: line.length
                    val content = line.substring(mark.range.first, end)
                        .replaceFirst(definitionPrefix, "").trim().replace(ws, " ")
                    defs.getOrPut(mark.groupValues[1]) { mutableListOf() }.add(content)
                }
            } else {
                fun add(id: String, pos: Int, kind: Kind) {
                    val absolute = offset + pos
                    val anchor = numeric.findAll(text.substring((absolute - 50).coerceAtLeast(0), absolute))
                        .lastOrNull()?.value
                    markers += Marker(id, anchor, kind)
                    refs += id
                }
                inline.findAll(line).forEach { match ->
                    add(match.groupValues[1], match.groups[1]?.range?.first ?: match.range.first, Kind.INLINE)
                }
                superscript.findAll(line).forEach { match ->
                    add(match.groupValues[1].map { superDigits.indexOf(it) }.joinToString(""),
                        match.range.first, Kind.SUPERSCRIPT)
                }
                bracket.findAll(line).forEach { add(it.groupValues[1], it.range.first, Kind.BRACKET) }
            }
            offset += line.length + 1
        }
        return Snapshot(markers, refs, defs)
    }

    fun preserves(source: String, edited: String): Boolean {
        val before = snapshot(source)
        val after = snapshot(edited)
        // Preserve every cited definition, including repeated IDs. A matching
        // definition introduced in the output is also a citation, not a list.
        val protectedDefs = before.definitions.filterKeys { it in before.references }
        val editedDefs = after.definitions.filterKeys { it in after.references }
        if (protectedDefs != editedDefs) return false
        // Bracket/superscript forms may be indices or units. Require a
        // matching cited definition before treating them as citations.
        fun protectedMarkers(snapshot: Snapshot) = snapshot.markers
            .filter { it.kind == Kind.INLINE || it.id in protectedDefs }
            .groupBy { it.id to it.kind }
        val oldMarkers = protectedMarkers(before)
        val newMarkers = protectedMarkers(after)
        if (oldMarkers.keys != newMarkers.keys) return false
        for ((id, originals) in oldMarkers) {
            val replacements = newMarkers.getValue(id)
            // Stricter than upstream's aggregate count: no duplicate/lost per-ID markers.
            if (originals.size != replacements.size) return false
            if (originals.zip(replacements).any { (a, b) ->
                    a.anchor != null && a.anchor != b.anchor
                }) return false
        }
        return true
    }
}
