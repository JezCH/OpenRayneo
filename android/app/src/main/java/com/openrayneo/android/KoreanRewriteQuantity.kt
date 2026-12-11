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
    private fun tokens(pattern: Regex, text: String) = pattern.findAll(text).map {
        it.groupValues[1] to it.groupValues[2]
    }.distinct().toList()
    fun preserves(source: String, edited: String): Boolean =
        tokens(magnitude, source) == tokens(magnitude, edited) &&
            tokens(unit, source) == tokens(unit, edited)
}
