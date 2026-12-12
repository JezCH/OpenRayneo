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
    // The actual server reply, not just the local settings, must establish
    // the reviewed workspace, provider and approval boundary. Keep the existing
    // single-workspace policy; refuse extra writable roots and pre-enabled network.
    data class WorkerContract(val workspace: String, val sandboxJson: String) {
        fun applyTo(params: JSONObject): JSONObject = params.put("cwd", workspace)
            .put("approvalPolicy", "on-request").put("approvalsReviewer", "user")
            // Workspace-only delegation must not inherit implicit writable temporary roots.
            // Preserve the reviewed server policy (including any stricter read restrictions),
            // but narrow both temporary-directory exceptions on the actual turn request.
            .put("sandboxPolicy", JSONObject(sandboxJson)
                .put("excludeTmpdirEnvVar", true).put("excludeSlashTmp", true))
            .put("serviceTier", "default")
    }
    fun workerContract(reply: JSONObject, configuredWorkspace: String): WorkerContract? {
        val workspace = reply.optString("cwd")
        if (configuredWorkspace.isBlank() || workspace != configuredWorkspace || workspace.any { it.isISOControl() }) return null
        if (reply.optString("modelProvider") != "openai" || reply.optString("approvalPolicy") != "on-request" ||
            reply.optString("approvalsReviewer") != "user") return null
        val sandbox = reply.optJSONObject("sandbox") ?: return null
        if (sandbox.optString("type") != "workspaceWrite" || sandbox.opt("networkAccess") != false) return null
        val roots = sandbox.optJSONArray("writableRoots") ?: return null
        if ((0 until roots.length()).any { roots.opt(it) != workspace }) return null
        return WorkerContract(workspace, sandbox.toString())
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
