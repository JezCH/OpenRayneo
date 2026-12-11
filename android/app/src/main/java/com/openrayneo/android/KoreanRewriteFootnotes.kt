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
    private data class Marker(val id: String, val anchor: String?)
    private data class Snapshot(val markers: List<Marker>, val references: Set<String>,
                                val definitions: Map<String, String>)

    private fun snapshot(text: String): Snapshot {
        val markers = mutableListOf<Marker>()
        val refs = mutableSetOf<String>()
        val defs = linkedMapOf<String, String>()
        // Track absolute offsets without losing CR/LF or blank lines.
        var offset = 0
        for (line in text.split('\n')) {
            if (defLine.containsMatchIn(line)) {
                val labels = label.findAll(line).toList()
                labels.forEachIndexed { i, mark ->
                    val end = labels.getOrNull(i + 1)?.range?.first ?: line.length
                    val content = line.substring(mark.range.first, end)
                        .replaceFirst(definitionPrefix, "").trim().replace(ws, " ")
                    defs[mark.groupValues[1]] = content
                }
            } else {
                inline.findAll(line).forEach { match ->
                    val id = match.groupValues[1]
                    val pos = offset + (match.groups[1]?.range?.first ?: match.range.first)
                    val anchor = numeric.findAll(text.substring((pos - 50).coerceAtLeast(0), pos))
                        .lastOrNull()?.value
                    markers += Marker(id, anchor)
                    refs += id
                }
                superscript.findAll(line).forEach { match ->
                    refs += match.groupValues[1].map { superDigits.indexOf(it) }.joinToString("")
                }
                bracket.findAll(line).forEach { refs += it.groupValues[1] }
            }
            offset += line.length + 1
        }
        return Snapshot(markers, refs, defs)
    }

    fun preserves(source: String, edited: String): Boolean {
        val before = snapshot(source)
        val protectedDefs = before.definitions.filterKeys { it in before.references }
        if (before.markers.isEmpty() && protectedDefs.isEmpty()) return true
        val after = snapshot(edited)
        val oldMarkers = before.markers.groupBy { it.id }
        val newMarkers = after.markers.groupBy { it.id }
        if (oldMarkers.keys != newMarkers.keys) return false
        for ((id, originals) in oldMarkers) {
            val replacements = newMarkers.getValue(id)
            // Stricter than upstream's aggregate count: no duplicate/lost per-ID markers.
            if (originals.size != replacements.size) return false
            if (originals.zip(replacements).any { (a, b) ->
                    a.anchor != null && a.anchor != b.anchor
                }) return false
        }
        return protectedDefs.all { (id, content) ->
            id in after.references && after.definitions[id] == content
        }
    }
}
