// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** The clipboard limit covers the entire UTF-8 report, not just the raw log. */
internal object DiagnosticClipboard {
    const val LIMIT = 150_000
    fun bytes(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    data class Evidence(val text: String, val originalLines: Int, val retainedLines: Int, val omittedSections: Int)

    private fun lines(report: String): List<String> =
        if (report.isEmpty()) emptyList() else report.trimEnd('\n').split('\n')

    /** Keep section context, then user-labelled observations, then distribute
     * remaining bytes across sections and their earliest/latest observations.
     * Never split a line or Unicode character; account for newline bytes. */
    fun boundEvidence(report: String, budget: Int): Evidence {
        require(budget >= 0)
        val rows = lines(report)
        val normalized = if (rows.isEmpty()) "" else rows.joinToString("\n", postfix = "\n")
        if (bytes(normalized) <= budget) return Evidence(normalized, rows.size, rows.size, 0)
        val sections = mutableListOf<MutableList<Int>>()
        rows.forEachIndexed { index, row ->
            if (sections.isEmpty() || row.startsWith("condition=") || row.startsWith("[")) sections.add(mutableListOf())
            sections.last().add(index)
        }
        val costs = rows.map { bytes(it) + 1 }
        val chosen = BooleanArray(rows.size)
        var remaining = budget
        fun keep(index: Int) {
            if (!chosen[index] && costs[index] <= remaining) {
                chosen[index] = true
                remaining -= costs[index]
            }
        }
        sections.forEach { keep(it.first()) }
        val visible = sections.filter { chosen[it.first()] }
        visible.forEach { section ->
            section.forEach { index ->
                if (rows[index].startsWith("feature=") || " | link-user-observation | " in rows[index]) keep(index)
            }
        }
        val width = visible.maxOfOrNull { it.size } ?: 0
        for (offset in 0 until width) {
            visible.forEach { section ->
                val distance = offset / 2
                val position = if (offset % 2 == 0) distance else section.lastIndex - distance
                if (position in section.indices) keep(section[position])
            }
            if (remaining == 0) break
        }
        val retained = chosen.count { it }
        return Evidence(buildString { rows.forEachIndexed { i, row -> if (chosen[i]) appendLine(row) } },
            rows.size, retained, sections.size - visible.size)
    }

    /** Prefix contains current issues AND the retained problem index. Suffix
     * contains scope/privacy and the existing report end marker. Neither may
     * be silently truncated. Manifest bodyBytes covers prefix and raw evidence
     * before the manifest; totalBytes covers the complete UTF-8 string. */
    fun assemble(prefix: String, evidence: String, suffix: String, historyAvailable: Boolean, budget: Int = LIMIT): String {
        require(budget >= 1024)
        val count = lines(evidence).size
        val history = if (historyAvailable) "available" else "missing-or-invalid"
        fun manifest(body: Int, total: Int, retained: Int, omitted: Int, sections: Int) =
            "[Clipboard manifest v1] limitBytes=$budget bodyBytes=$body totalBytes=$total rawLines=$count retainedLines=$retained omittedLines=$omitted omittedSections=$sections protected=complete historyIndex=$history\n"
        // Reserve the maximum length of numeric fields, including the manifest itself.
        val reserve = bytes(manifest(budget, budget, count, count, count))
        val capacity = budget - bytes(prefix) - bytes(suffix) - reserve
        if (capacity < 0) {
            // This is NOT a complete diagnostic report. Keep the report identity
            // but never emit a success/end marker for a lost protected index.
            val identity = prefix.lineSequence().take(3).joinToString("\n", postfix = "\n")
            val notice = "[Clipboard incomplete] protected=overflow limitBytes=$budget rawLines=$count\n" +
                "현재 문제·누적 이력이 복사 한도를 초과했습니다. 진단 파일·상세 이력에서 전체 보고서를 저장해 주세요.\n"
            return (identity + notice).takeIf { bytes(it) <= budget } ?: notice
        }
        val bounded = boundEvidence(evidence, capacity)
        val body = prefix + bounded.text
        val bodyBytes = bytes(body)
        val omitted = bounded.originalLines - bounded.retainedLines
        val suffixBytes = bytes(suffix)
        // The total field is self-inclusive. Its decimal length converges in
        // at most a few iterations, without guessing or truncating any content.
        var total = bodyBytes + suffixBytes + bytes(manifest(bodyBytes, budget, bounded.retainedLines, omitted, bounded.omittedSections))
        while (true) {
            val metadata = manifest(bodyBytes, total, bounded.retainedLines, omitted, bounded.omittedSections)
            val result = body + metadata + suffix
            val measured = bytes(result)
            check(measured <= budget)
            if (measured == total) return result
            total = measured
        }
    }
}
