// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.text.Normalizer
import java.util.Locale

/** Explicitly user-authored procedural defaults, never execution authority. */
internal object ScopedRulePolicy {
    const val MAX_RULES = 32
    const val MAX_TRIGGER = 60
    const val MAX_INSTRUCTION = 250
    const val MAX_ATTACH = 3
    data class Rule(val id: String, val revision: String, val trigger: String, val instruction: String)
    data class Selection(val rules: List<Rule>, val more: Boolean)
    private val uuid = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    fun validId(value: String) = uuid.matches(value)
    private fun normalize(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).trim().replace(Regex("\\s+"), " ")
    fun validDraft(trigger: String, instruction: String) =
        trigger.trim().length in 2..MAX_TRIGGER && trigger.any(Char::isLetter) &&
            !trigger.any { it == '\n' || it == '\r' } && instruction.trim().length in 1..MAX_INSTRUCTION
    fun validate(rules: List<Rule>): List<Rule> {
        require(rules.size <= MAX_RULES && rules.map { it.id }.distinct().size == rules.size)
        require(rules.all { validId(it.id) && validId(it.revision) && it.trigger == it.trigger.trim() &&
            it.instruction == it.instruction.trim() && validDraft(it.trigger, it.instruction) })
        require(rules.map { normalize(it.trigger) }.distinct().size == rules.size) { "같은 적용 키워드의 기준을 수정하세요" }
        return rules.toList()
    }
    fun edit(current: List<Rule>, id: String?, trigger: String, instruction: String,
             newId: () -> String): List<Rule> {
        val key = trigger.trim()
        val value = instruction.trim()
        require(validDraft(key, value))
        val old = id?.let { selected -> checkNotNull(current.firstOrNull { it.id == selected }) }
        if (old != null && old.trigger == key && old.instruction == value) return current
        val next = Rule(old?.id ?: newId(), newId(), key, value)
        return validate(if (old == null) current + next else current.map { if (it.id == old.id) next else it })
    }
    fun approved(rules: List<Rule>, revisions: Map<String, String>) =
        rules.filter { revisions[it.id] == it.revision }
    private fun matches(trigger: String, question: String): Boolean {
        val key = normalize(trigger)
        if (key.isEmpty()) return false
        // Korean requests also attach particles to Latin acronyms and numeric identifiers.
        // Keep a finite particle list and both token boundaries; never allow arbitrary suffixes.
        val suffix = if (key.last() in '가'..'힣' || key.last() in 'a'..'z' || key.last() in '0'..'9')
            "(?:에서는|에서도|에서만|에게서도|에게서만|에게서|에게는|에게도|에게만|으로는|으로도|으로만|" +
                "로는|로도|로만|에는|에도|에만|까지는|까지도|까지만|부터는|부터도|부터만|" +
                "에서|에게|으로|까지|부터|은|는|이|가|을|를|의|에|도|와|과|로|만|마다)?" else ""
        return Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(key) + suffix +
            "(?![\\p{L}\\p{N}])").containsMatchIn(normalize(question))
    }
    fun select(rules: List<Rule>, revisions: Map<String, String>, question: String): Selection {
        val matching = approved(rules, revisions).filter { matches(it.trigger, question) }
            .sortedWith(compareByDescending<Rule> { normalize(it.trigger).length }.thenBy { it.id })
        return Selection(matching.take(MAX_ATTACH), matching.size > MAX_ATTACH)
    }
}
