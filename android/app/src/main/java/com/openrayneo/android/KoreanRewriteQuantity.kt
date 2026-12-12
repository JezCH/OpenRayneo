// SPDX-License-Identifier: MIT
// Adapted from epoko77-ai/im-not-ai@06e8c3d63007343b04bc2640420b551dce3d27c0, checks.py and K-2 unit vocabulary.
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

/** Protect explicit numerical units in a Korean prose rewrite; not a unit converter. */
internal object KoreanRewriteQuantity {
    // Upstream checks.py _KO_UNIT_MULT: the suffix is part of the value.
    // Keep exact notation per EDITH's existing draft contract, not float normalization.
    private val magnitude = Regex("""(?<![A-Za-z\p{Nd}])([+\-−]?\p{Nd}+(?:[.,]\p{Nd}+)*)\s*([백천만억조]{1,4})(?=$|[^가-힣]|[원명개건회대세년월일시간분초가은는이을를의에와과도씩여])""")
    // Explicit measured units from the upstream K-2 measurement vocabulary.
    // Additional SI/area notation is relevant to EDITH's report drafts.
    private val unit = Regex("""(?<![A-Za-z\p{Nd}])([+\-−]?\p{Nd}+(?:[.,]\p{Nd}+)*)\s*(킬로미터|키로미터|센티미터|밀리미터|킬로그램|키로그램|밀리그램|밀리리터|미터|그램|리터|인치|피트|마일|톤|km²|km2|cm²|cm2|mm²|mm2|m²|m2|㎡|m³|m3|㎥|cm³|cm3|mm³|mm3|km|cm|mm|kg|mg|mL|ml|kWh|kW|MPa|kPa|Pa|dB|Hz|°C|℃|m|g|L|t)(?![A-Za-z0-9])""")
    // K-2's spoken numeral and colloquial measurement vocabulary. Do not
    // infer authorship from this uncalibrated signal; protect literal values.
    private val nativeNumber = """(?:열한|열두|열세|열네|열다섯|열여섯|열일곱|열여덟|열아홉|스물한|스물두|스물세|스물네|다섯|여섯|일곱|여덟|아홉|스무|스물|서른|마흔|쉰|예순|일흔|여든|아흔|한|두|세|네|열)|(?=[일이삼사오육칠팔구십백천]*[십백천])(?:[이삼사오육칠팔구]?천)?(?:[이삼사오육칠팔구]?백)?(?:[이삼사오육칠팔구]?십)?[일이삼사오육칠팔구]?"""
    private val shortUnit = """(?:센티|미리|밀리|킬로|키로)(?!미터|그램|리터|와트|바이트|암페어)"""
    private val koreanUnit = """(?:센티미터|밀리미터|킬로미터|키로미터|킬로그램|키로그램|밀리그램|밀리리터|미터|그램|리터|인치|피트|마일|톤|$shortUnit)"""
    // Require a word boundary or a complete common particle/quantity suffix.
    // For example, a meter reading is not a reference to a 미터기 device.
    private val unitTail = """(?=$|[^가-힣A-Za-z0-9]|(?:은|는|이|가|을|를|의|에|와|과|도|만|으로|로|보다|부터|까지|씩|쯤|가량|정도|이상|이하|미만|초과|당|짜리|밖에|이다|입니다|이에요|예요|다|이었다|였다|이었습니다|였습니다|이고|이며|인|이라고|라고|이라|이면|인데)(?=$|[^가-힣A-Za-z0-9]))"""
    private val spoken = Regex("""(?<![가-힣0-9])($nativeNumber)[ \t\u00a0]*($koreanUnit)$unitTail""")
    private val digitShort = Regex("""(?<![A-Za-z\p{Nd}])([+\-−]?\p{Nd}+(?:[.,]\p{Nd}+)*)[ \t\u00a0]*($shortUnit)$unitTail""")
    // Currency denomination is also a fact, even when the digits are unchanged.
    private val currency = Regex("""(?<![A-Za-z\p{Nd}])([+\-−]?\p{Nd}+(?:[.,]\p{Nd}+)*(?:[ \t\u00a0]*[백천만억조]{1,4})?)[ \t\u00a0]*(달러|유로|엔|원)$unitTail""")
    // The upstream humanize fixture protects "세 시간". Treat explicit time
    // quantities as facts too; a digit-only guard misses spoken durations.
    // Spoken single-syllable units require a space to avoid compounds such
    // as 십분 (fully), 세분 (subdivision), and 한일 (Korea/Japan or work done).
    private val spokenTime = Regex("""(?<![가-힣0-9])($nativeNumber)[ \t\u00a0]*(시간|개월|(?<=[ \t\u00a0])(?:분|초|달|시|해))$unitTail""")
    private val digitTime = Regex("""(?<![A-Za-z\p{Nd}])([+\-−]?\p{Nd}+(?:[.,]\p{Nd}+)*)[ \t\u00a0]*(시간|개월|년|월|일|분|초|달|시)$unitTail""")
    private fun tokens(pattern: Regex, text: String) = pattern.findAll(text).map {
        it.groupValues[1].filterNot { ch -> ch.isWhitespace() || ch == '\u00a0' } to it.groupValues[2]
    }.toList()
    fun preserves(source: String, edited: String): Boolean =
        tokens(magnitude, source) == tokens(magnitude, edited) &&
            tokens(unit, source) == tokens(unit, edited) &&
            tokens(spoken, source) == tokens(spoken, edited) &&
            tokens(digitShort, source) == tokens(digitShort, edited) &&
            tokens(currency, source) == tokens(currency, edited) &&
            tokens(spokenTime, source) == tokens(spokenTime, edited) &&
            tokens(digitTime, source) == tokens(digitTime, edited)
}
