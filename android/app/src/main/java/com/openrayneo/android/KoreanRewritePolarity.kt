// SPDX-License-Identifier: Apache-2.0
// Conservative local review signal for the fidelity contract in im-not-ai's humanize-finalizer.
package com.openrayneo.android

/** Surface signal only: a changed negation count warrants review, not an inferred truth value. */
internal object KoreanRewritePolarity {
    private val marker = Regex("""(?<![가-힣A-Za-z0-9])(?:안|못)(?=\s|[.!?,;:]|$)|(?<![가-힣A-Za-z0-9])못(?:하|해|했)|지\s*(?:않|못(?:하|해|했))|없|아니|아닌|아닐|아닙|아녔|금지|(?<![가-힣A-Za-z0-9])불가(?=능|하|한|함|합|했|해|\s|[.!?,;:]|$)""")
    fun count(text: String): Int = marker.findAll(text).count()
    fun changed(before: String, after: String): Boolean = count(before) != count(after)
}
