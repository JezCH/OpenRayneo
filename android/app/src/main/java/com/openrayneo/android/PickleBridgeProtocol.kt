// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Independent implementation of the public pickle-bridge Apps Script contract:
 * https://github.com/DeclanJeon/pickle-bridge/blob/main/src/pickle_bridge/assets/Code.gs
 * Submit and status are separate. Never run a polling loop, cancel a remote job,
 * or treat a sheet's claims as verification of real-world effects.
 */
internal object PickleBridgeProtocol {
    private val deployment = Regex("^/macros/s/[A-Za-z0-9_-]+/exec$")
    private val taskId = Regex("^[0-9a-fA-F]{8}$")
    fun matches(address: String): Boolean = address.trim().toHttpUrlOrNull()?.let {
        it.scheme == "https" && it.host == "script.google.com" && it.port == 443 &&
            it.username.isEmpty() && it.password.isEmpty() && it.query == null &&
            it.fragment == null && deployment.matches(it.encodedPath)
    } ?: false

    // ContentService returns its output via a one-time Google-owned URL.
    // The original POST and its credentials must never be replayed to it.
    fun resultRedirect(url: HttpUrl): Boolean =
        url.scheme == "https" && url.host == "script.googleusercontent.com" &&
            url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
            url.encodedPath == "/macros/echo" && url.fragment == null &&
            url.queryParameter("user_content_key")?.isNotBlank() == true

    fun tools(): List<RemoteMcpClient.Tool> = listOf(
        RemoteMcpClient.Tool("pickle_submit",
            "피클 작업함에 명시적으로 승인한 요청을 한 번 접수합니다. 접수는 실행 완료가 아닙니다. 반환된 ID로 나중에 상태를 확인하세요.",
            """{"type":"object","properties":{"task":{"type":"string","description":"피클에게 전달할 요청 (2000자 이하)"}},"required":["task"],"additionalProperties":false}"""),
        RemoteMcpClient.Tool("pickle_status",
            "피클 작업 ID 한 건의 상태와 답변을 조회합니다. 시트의 완료 표시는 실제 업무 효과를 검증하지 않습니다.",
            """{"type":"object","properties":{"id":{"type":"string","description":"접수 시 반환된 8자리 ID"}},"required":["id"],"additionalProperties":false}""")
    )

    fun validate(name: String, args: JSONObject) {
        when (name) {
            "pickle_submit" -> {
                val task = args.opt("task") as? String ?: error("피클 요청을 입력하세요.")
                val clean = task.trim()
                require(args.length() == 1 && clean.length in 1..2000 && task == clean &&
                    task.none { it.isISOControl() && it != '\n' && it != '\t' } &&
                    clean.first() !in "=+-@") { "피클 요청은 1~2000자이며 앞뒤 공백과 수식 시작 문자를 허용하지 않습니다." }
            }
            "pickle_status" -> require(args.length() == 1 &&
                taskId.matches(args.opt("id") as? String ?: "")) { "접수 ID 8자리를 입력하세요." }
            else -> error("지원하지 않는 피클 도구입니다.")
        }
    }

    fun request(name: String, args: JSONObject, token: String): JSONObject {
        require(token.isNotEmpty()) { "피클 브리지 토큰을 입력하세요." }
        val body = JSONObject().put("token", token)
        if (name == "ping") return body.put("action", "ping")
        validate(name, args)
        return if (name == "pickle_submit")
            body.put("action", "add").put("task", args.getString("task")).put("category", "task")
        else body.put("action", "get").put("id", args.getString("id"))
    }

    fun verifyPing(response: JSONObject) {
        check(response.opt("ok") == true && response.opt("pong") == true &&
            response.optString("sheet") == "Tasks") { "피클 브리지 연결 확인 실패 · 주소와 토큰을 확인하세요." }
    }

    fun result(name: String, args: JSONObject, response: JSONObject): JSONObject {
        check(response.opt("ok") == true) { "피클 브리지 오류 · 요청 결과를 확인하세요. 자동 재전송하지 않습니다." }
        val row = response.optJSONObject("row")
        if (name == "pickle_status" && response.has("row") && response.isNull("row")) {
            return envelope(JSONObject().put("id", args.getString("id")).put("status", "not_found")
                .put("message", "작업을 찾지 못했습니다. 자동 재접수하지 않습니다."))
        }
        checkNotNull(row) { "피클 작업 응답 형식 오류 · 자동 재접수하지 않습니다." }
        val id = row.opt("id") as? String ?: error("피클 작업 ID 미확인")
        check(taskId.matches(id)) { "피클 작업 ID 형식 오류" }
        if (name == "pickle_status") check(id == args.getString("id")) { "피클 응답 ID 불일치" }
        if (name == "pickle_submit") check(row.opt("task") == args.getString("task")) { "피클 접수 내용 불일치" }
        val status = when (row.optString("status").trim().lowercase()) {
            "pending", "대기", "대기중", "대기 중" -> "pending"
            "running", "진행중", "진행 중" -> "running"
            "done", "완료" -> "done"
            "failed", "실패" -> "failed"
            "needs_confirmation", "확인 필요", "확인필요" -> "needs_confirmation"
            else -> "unknown"
        }
        val data = JSONObject().put("id", id).put("status", status)
            .put("message", if (name == "pickle_submit") "작업함 접수 응답 · 피클 실행 완료 아님"
                else "작업함 상태 조회 · 실제 업무 효과 미확인")
        val truncated = JSONArray()
        for ((field, limit) in listOf("task" to 2000, "reply" to 2000, "result" to 4000)) {
            val value = row.opt(field) as? String ?: continue
            val bounded = value.take(limit).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
            data.put(field, bounded)
            if (bounded.length < value.length) truncated.put(field)
        }
        if (truncated.length() > 0) data.put("truncatedFields", truncated)
        return envelope(data, includeOutcome = name == "pickle_status")
    }

    // RemoteMcpTurn.answer reads text content only (1000 chars). Keep both bounded
    // outcome excerpts there, without feeding remote content back to the model.
    private fun responseText(data: JSONObject, includeOutcome: Boolean): String {
        val summary = data.optString("message") + " · ID " + data.optString("id") + " · " + data.optString("status")
        if (!includeOutcome) return summary
        val lines = mutableListOf(summary)
        val truncated = data.optJSONArray("truncatedFields")
        for ((field, label) in listOf("result" to "피클 보고 결과(미검증)", "reply" to "피클 답변(미검증)")) {
            val value = data.optString(field).map { if (it.isISOControl() && it != '\n') ' ' else it }.joinToString("").trim()
            if (value.isBlank()) continue
            val excerpt = value.take(380).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
            val upstreamTruncated = (0 until (truncated?.length() ?: 0)).any { truncated?.optString(it) == field }
            lines += "$label: $excerpt" + if (upstreamTruncated || value.length > excerpt.length) "…" else ""
        }
        if (lines.size == 1 && data.optString("status") in setOf("done", "failed")) lines += "피클 결과 본문 없음"
        return lines.joinToString("\n")
    }

    private fun envelope(data: JSONObject, includeOutcome: Boolean = false): JSONObject = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text")
            .put("text", responseText(data, includeOutcome))))
        .put("structuredContent", data)
}
