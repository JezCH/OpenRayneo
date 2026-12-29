// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.math.BigDecimal
import java.util.Locale

/** Detect a narrow, comparable final-translation quantity contradiction.
 * Not an ASR verifier or a general number parser. Unknown or ambiguous forms
 * pass through unchanged; never correct a value or retry a provider here. */
internal object TranslationQuantityCheck {
    private const val NUMBER = "[+\\-−]?[0-9]+(?:[.,][0-9]+)*"
    private const val LEFT = "(?<![A-Za-z0-9_.,+\\-−])"
    private const val RIGHT = "(?![A-Za-z0-9_²³])"
    private val decimal = Regex("[+-]?(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:\\.[0-9]+)?")
    private val digit = Regex("[0-9]")
    private val technical = Regex("$LEFT($NUMBER)\\s*(kWh|MPa|km/h|nm|mm|cm|km|kg|mg|kW|m²|m³|g|%)$RIGHT")
    private val englishDollar = Regex("$LEFT(?:(?:USD\\s*|\\x24\\s*)($NUMBER)(?:\\s+(hundred|thousand|million|billion|trillion))?|($NUMBER)(?:\\s+(hundred|thousand|million|billion|trillion))?\\s*(?:dollars?|USD))(?!\\s+(?:hundred|thousand|million|billion|trillion)(?![A-Za-z]))$RIGHT", RegexOption.IGNORE_CASE)
    private val koreanDollar = Regex("$LEFT($NUMBER)\\s*(?:(억)(?:\\s*($NUMBER)\\s*(천만|백만|만))?|(십억|천만|백만|십만|만|천))?\\s*(?:미국\\s*)?달러")
    private val scales = mapOf("" to 0, "hundred" to 2, "thousand" to 3, "million" to 6, "billion" to 9, "trillion" to 12,
        "천" to 3, "만" to 4, "십만" to 5, "백만" to 6, "천만" to 7, "억" to 8, "십억" to 9)
    private data class Quantity(val unit: String, val value: BigDecimal)

    private fun number(value: String): BigDecimal? {
        val token = value.replace('−', '-')
        if (token.length > 40 || !decimal.matches(token)) return null
        return token.replace(",", "").toBigDecimalOrNull()
    }

    private fun extract(text: String): Quantity? {
        // Only compare a single explicit quantity, never pair arbitrary digits or
        // try to disambiguate ranges, dates, multiple amounts or reordered clauses.
        if (text.length > 4096) return null
        val candidates = mutableListOf<Pair<MatchResult, Quantity>>()
        for (m in technical.findAll(text)) {
            val n = number(m.groupValues[1]) ?: continue
            candidates.add(m to Quantity(m.groupValues[2], n))
        }
        for (m in englishDollar.findAll(text)) {
            val n = number(m.groupValues[1].ifEmpty { m.groupValues[3] }) ?: continue
            val power = scales[m.groupValues[2].ifEmpty { m.groupValues[4] }.lowercase(Locale.ROOT)] ?: continue
            candidates.add(m to Quantity("dollar", n.scaleByPowerOfTen(power)))
        }
        for (m in koreanDollar.findAll(text)) {
            val high = number(m.groupValues[1]) ?: continue
            val lowText = m.groupValues[3]
            val power = scales[m.groupValues[2].ifEmpty { m.groupValues[5] }] ?: continue
            val value = if (lowText.isEmpty()) high.scaleByPowerOfTen(power) else {
                val low = number(lowText) ?: continue
                val lowPower = scales[m.groupValues[4]] ?: continue
                val lowValue = low.scaleByPowerOfTen(lowPower)
                // A compound amount is supported only in unambiguous positive integer form
                // whose low part stays below the high unit (e.g. 1억5천만, never 1억10천만).
                if (high.signum() < 0 || m.groupValues[1].startsWith("-") || m.groupValues[1].startsWith("−") ||
                    high.stripTrailingZeros().scale() > 0 || low.signum() < 0 ||
                    lowValue >= BigDecimal(10).pow(power) || low.stripTrailingZeros().scale() > 0) continue
                high.scaleByPowerOfTen(power).add(lowValue)
            }
            candidates.add(m to Quantity("dollar", value))
        }
        val (match, quantity) = candidates.singleOrNull() ?: return null
        if (digit.containsMatchIn(text.substring(0, match.range.first)) ||
            digit.containsMatchIn(text.substring(match.range.last + 1))) return null
        return quantity
    }

    fun contradicts(source: String, translated: String): Boolean {
        val a = extract(source) ?: return false
        val b = extract(translated) ?: return false
        return a.unit == b.unit && a.value.compareTo(b.value) != 0
    }

    fun checked(source: String, translated: String): String {
        check(!contradicts(source, translated)) { "번역 수치 불일치 · 원문 확인" }
        return translated
    }
}
