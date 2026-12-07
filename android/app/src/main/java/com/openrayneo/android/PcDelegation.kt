// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject

/** Explicit user delegation only; no model-proposed catalog tool, memory attachment or implicit PC execution. */
internal object PcDelegation {
    const val TASK = "pc_delegate"
    private val prefix = Regex("^(?:PC|피씨|컴퓨터)\\s*에\\s*(?:위임해(?:줘|주세요)?|위임\\s*[:：]|맡겨(?:줘|주세요)?)\\s*[:：]?\\s*(.+)$", RegexOption.IGNORE_CASE)
    fun request(text: String): String? {
        val clean = text.trim()
        if (clean.length > 2000 || clean.any { it.isISOControl() }) return null
        return prefix.matchEntire(clean)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
    }
    // Fail closed on older/ambiguous server schemas. Included quota is not
    // a promise about future billing; do not purchase, reset or enable credits.
    fun includedUsageOnly(value: JSONObject): Boolean {
        if (value.opt("ordinaryUsageAllowed") != true) return false
        val bucket = value.optJSONObject("rateLimitsByLimitId")?.optJSONObject("codex")
            ?: value.optJSONObject("rateLimits")?.takeIf { it.optString("limitId") == "codex" } ?: return false
        val credits = bucket.optJSONObject("credits") ?: return false
        return credits.opt("hasCredits") == false && credits.opt("unlimited") == false &&
            bucket.opt("spendControlReached") != true
    }
    fun status(value: JSONObject): String = when (value.optString("pcStatus")) {
            "completed" -> "PC 서버 완료 보고 · 실제 효과 별도 확인"
            "interrupted" -> "PC 서버 중지 보고 · 이미 실행된 변경은 별도 확인"
            "failed" -> "PC 서버 실패 보고 · 실제 효과 별도 확인"
            else -> "PC 결과 미확인"
        }
    fun answer(value: JSONObject): String {
        val status = status(value)
        val answer = value.optString("answer").take(1000).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
        return status + if (answer.isBlank()) "" else "\n" + answer + "\n전체 답변: PC 실행기"
    }
}
