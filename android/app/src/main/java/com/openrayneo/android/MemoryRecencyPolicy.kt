// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Explicit latest-record requests prefer newer evidence, not presumed newer facts. */
internal object MemoryRecencyPolicy {
    private val leading = Regex("^(?:가장[ \\t]*최근|제일[ \\t]*최근|최신)[ \\t]+(.+)$")
    private val ambiguous = Regex("말고|제외|비교|이전|이후|부터|까지|오늘|어제|그제|내일|지난[ \\t]*(주|달)|이번[ \\t]*(주|달)|[\"'“”‘’「」『』]")

    fun leadingTopic(question: String): String? = leading.matchEntire(question.trim())?.groupValues?.get(1)?.trim()
        ?.takeIf { it.isNotBlank() }

    fun topic(question: String): String? = leadingTopic(question)?.takeIf { !ambiguous.containsMatchIn(it) }

    data class Rank(val coverage: Int, val score: Int, val start: Long)
    /** Keep topic coverage and the ordinary-context minimum ahead of recency. */
    fun order(minScore: Int): Comparator<Rank> = compareByDescending<Rank> { it.coverage }
        .thenByDescending { it.score >= minScore }.thenByDescending { it.start }.thenByDescending { it.score }
}
