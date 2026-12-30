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
    private const val KOREAN_TAIL = "(?=$|[^가-힣A-Za-z0-9]|(?:은|는|이|가|을|를|의|에|에서|와|과|도|만|으로|로|보다|부터|까지|쯤|가량|정도|이상|이하|미만|초과|짜리|밖에|이다|입니다|이에요|예요|다|이었다|였다|이고|이며|인|이라고|라고|이라|이면|인데)(?=$|[^가-힣A-Za-z0-9]))"
    private val decimal = Regex("[+-]?(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:\\.[0-9]+)?")
    private val digit = Regex("[0-9]")
    private val rateTail = Regex("""^\s*(?:per[\s-]|/|당|매)""", RegexOption.IGNORE_CASE)
    private val redundantDollarTail = Regex("""^\s*(?:dollars?|USD)(?![A-Za-z])""", RegexOption.IGNORE_CASE)
    private val technical = Regex("$LEFT($NUMBER)\\s*(kWh|MPa|km/h|nm|mm|cm|km|kg|mg|kW|m²|m³|g|%)(?!\\s*(?:per[\\s-]|/|당|매))$RIGHT")
    private val englishWordUnit = Regex("$LEFT($NUMBER)\\s*(kilometres?|kilometers?|kilograms?|millimetres?|millimeters?|centimetres?|centimeters?|nanometres?|nanometers?|milligrams?|kilowatts?|metres?|meters?|grams?)(?!\\s*(?:per[\\s-]|/|당|매))$RIGHT", RegexOption.IGNORE_CASE)
    private val koreanWordUnit = Regex("$LEFT($NUMBER)\\s*(킬로그램|키로그램|밀리그램|킬로미터|키로미터|밀리미터|센티미터|나노미터|킬로와트|그램|미터)(?!\\s*(?:매|/|당))$KOREAN_TAIL")
    private val englishDollar = Regex("$LEFT(?:(?:USD\\s*|\\x24\\s*)($NUMBER)(?:\\s+(hundred|thousand|million|billion|trillion))?|($NUMBER)(?:\\s+(hundred|thousand|million|billion|trillion))?\\s*(?:dollars?|USD))(?!\\s+(?:hundred|thousand|million|billion|trillion)(?![A-Za-z]))(?!\\s*(?:per[\\s-]|/|당|매))$RIGHT", RegexOption.IGNORE_CASE)
    private val koreanDollar = Regex("$LEFT($NUMBER)\\s*(?:(억)(?:\\s*($NUMBER)\\s*(천만|백만|만))?|(십억|천만|백만|십만|만|천))?\\s*(?:미국\\s*)?달러(?!\\s*(?:매|/|당))$KOREAN_TAIL")
    private val scales = mapOf("" to 0, "hundred" to 2, "thousand" to 3, "million" to 6, "billion" to 9, "trillion" to 12,
        "천" to 3, "만" to 4, "십만" to 5, "백만" to 6, "천만" to 7, "억" to 8, "십억" to 9)
    private val wordUnits = mapOf("kilometre" to "km", "kilometer" to "km", "metre" to "m", "meter" to "m",
        "kilogram" to "kg", "gram" to "g", "milligram" to "mg", "millimetre" to "mm", "millimeter" to "mm",
        "centimetre" to "cm", "centimeter" to "cm", "nanometre" to "nm", "nanometer" to "nm", "kilowatt" to "kW")
    private val koreanWordUnits = mapOf("킬로그램" to "kg", "키로그램" to "kg", "밀리그램" to "mg", "그램" to "g", "킬로미터" to "km", "키로미터" to "km",
        "미터" to "m", "밀리미터" to "mm", "센티미터" to "cm", "나노미터" to "nm", "킬로와트" to "kW")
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
        for (m in englishWordUnit.findAll(text)) {
            val n = number(m.groupValues[1]) ?: continue
            val unit = wordUnits[m.groupValues[2].lowercase(Locale.ROOT).removeSuffix("s")] ?: continue
            candidates.add(m to Quantity(unit, n))
        }
        for (m in koreanWordUnit.findAll(text)) {
            val n = number(m.groupValues[1]) ?: continue
            val unit = koreanWordUnits[m.groupValues[2]] ?: continue
            candidates.add(m to Quantity(unit, n))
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
        val tail = text.substring(match.range.last + 1)
        // A currency prefix can match before a redundant suffix (USD 5 dollars/hour).
        // Check the remaining text too, including mixed-language and uppercase rates.
        val rateContext = if (quantity.unit == "dollar") redundantDollarTail.replaceFirst(tail, "") else tail
        if (rateTail.containsMatchIn(rateContext)) return null
        if (digit.containsMatchIn(text.substring(0, match.range.first)) || digit.containsMatchIn(tail)) return null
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
