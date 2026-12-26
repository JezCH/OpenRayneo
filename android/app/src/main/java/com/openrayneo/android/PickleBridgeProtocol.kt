// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Independent implementation of the public pickle-bridge Apps Script contract:
 * https://github.com/DeclanJeon/pickle-bridge/blob/main/src/pickle_bridge/assets/Code.gs
 * Submit and status are separate. One explicitly reviewed watch may read one saved
 * task up to three times within the existing call lifetime; never re-submit, cancel
 * a remote job, or treat a sheet's claims as verification of real-world effects.
 */
internal object PickleBridgeProtocol {
    private val deployment = Regex("^/macros/s/[A-Za-z0-9_-]+/exec$")
    private val taskId = Regex("^[0-9a-fA-F]{8}$")
    private const val RECOVERY_LIMIT = 10
    const val WATCH = "pickle_watch"
    const val WATCH_LIMIT = 3
    const val WATCH_INTERVAL_SECONDS = 10
    private val savedReference = Regex("^pkl1_([0-9a-fA-F]{8})_([A-Za-z0-9_-]{43})_([A-Za-z0-9_-]{43})$")

    // Fixed-size, domain-separated hashes of the exact UTF-16 code units. The existing
    // receipt stores the ID and hashes only: no token, URL, task or result body.
    private fun digest(domain: String, value: String): String {
        val hash = java.security.MessageDigest.getInstance("SHA-256")
        hash.update(domain.toByteArray(Charsets.UTF_8)); hash.update(0)
        value.forEach { c -> hash.update((c.code ushr 8).toByte()); hash.update(c.code.toByte()) }
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(hash.digest())
    }
    // A sheet stores an all-digit ID or task text as a number, and the deployment still matches the
    // row by String(cell).trim(). The eight characters are therefore recoverable exactly while the
    // number is an eight-digit integer; a seven-digit number lost a leading zero and is not guessed
    // at. Anything else (a date cell, a decimal, an out-of-range number) stays unusable.
    private fun sheetId(value: Any?): String? = when (value) {
        is String -> value.trim().takeIf(taskId::matches)
        is Number -> value.toDouble().let { number ->
            if (number in 10_000_000.0..99_999_999.0 && number % 1.0 == 0.0) number.toLong().toString() else null
        }
        else -> null
    }
    private fun sheetText(value: Any?): String? = when (value) {
        is String -> value
        is Number -> value.toString()
        else -> null
    }

    data class TaskReference(val id: String, val endpointDigest: String, val taskDigest: String) {
        val encoded: String get() = "pkl1_${id}_${endpointDigest}_${taskDigest}"
        fun matchesEndpoint(endpoint: String): Boolean = matches(endpoint) &&
            endpointDigest == digest("pickle-endpoint-v1", endpoint)
        fun matchesTask(task: String): Boolean = task.length in 1..2000 &&
            taskDigest == digest("pickle-task-v1", "$id:$endpointDigest:$task")
        fun statusArguments(): JSONObject = JSONObject().put("id", id).put("saved_reference", encoded)
        fun watchArguments(): JSONObject = statusArguments().put("max_checks", WATCH_LIMIT)
            .put("interval_seconds", WATCH_INTERVAL_SECONDS)
    }
    fun parseReference(value: String?): TaskReference? = value?.let { savedReference.matchEntire(it) }?.let {
        TaskReference(it.groupValues[1], it.groupValues[2], it.groupValues[3])
    }
    fun isSubmission(proposal: JSONObject): Boolean = proposal.opt("tool") == "pickle_submit" &&
        proposal.optString("transport").isEmpty() && matches(proposal.optString("endpoint"))

    // Only the phone's admitted proposal and the locally wrapped, validated submit reply
    // can produce a reference. This is acceptance evidence, never effect verification.
    fun submittedReference(proposal: JSONObject, result: JSONObject?): TaskReference? {
        if (!isSubmission(proposal) || result?.opt("remoteToolError") != false || result.opt("readBack") != false) return null
        val args = proposal.optJSONObject("arguments") ?: return null
        if (runCatching { validate("pickle_submit", args) }.isFailure) return null
        val task = args.getString("task")
        val response = result.optJSONObject("remoteResponse") ?: return null
        if (response.has("isError") && response.opt("isError") != false) return null
        val data = response.optJSONObject("structuredContent") ?: return null
        val id = sheetId(data.opt("id")) ?: return null
        if (sheetText(data.opt("task")) != task) return null
        val endpointDigest = digest("pickle-endpoint-v1", proposal.getString("endpoint"))
        return TaskReference(id, endpointDigest, digest("pickle-task-v1", "$id:$endpointDigest:$task"))
    }
    fun validateEndpoint(name: String, args: JSONObject, endpoint: String) {
        if (name in setOf("pickle_status", WATCH) && args.has("saved_reference")) {
            val reference = parseReference(args.opt("saved_reference") as? String)
            require(reference != null && reference.matchesEndpoint(endpoint)) { "저장된 피클 업무의 연결 대상이 다릅니다. 실행하지 않습니다." }
        }
    }
    // A status query is a separate receipt, not a rewrite of the original submission.
    // Keep only the exact reference and a fixed server-reported status, never its body.
    enum class ReportedStatus(val wire: String, val label: String, val code: Char) {
        PENDING("pending", "대기", 'p'), RUNNING("running", "진행 중", 'r'),
        DONE("done", "완료 보고 · 효과 미검증", 'd'), FAILED("failed", "실패 또는 사용자 확인 필요 보고", 'f'),
        NEEDS_CONFIRMATION("needs_confirmation", "사용자 확인 필요", 'c'),
        UNKNOWN("unknown", "상태 미확인", 'u'), NOT_FOUND("not_found", "조회에서 미발견", 'n')
    }
    data class Observation(val reference: TaskReference, val status: ReportedStatus, val observedAt: Long? = null) {
        val encoded: String get() = reference.encoded + (observedAt?.let { "_o2_${status.code}_$it" }
            ?: "_o1_${status.wire}")
    }
    fun parseObservation(value: String?): Observation? {
        val raw = value ?: return null
        // The reference has a fixed length, but its base64url digest may itself contain "_o2_".
        val prefixLength = 101
        if (raw.length !in (prefixLength + 5)..128) return null
        val reference = parseReference(raw.substring(0, prefixLength)) ?: return null
        val suffix = raw.substring(prefixLength)
        if (suffix.startsWith("_o1_")) {
            val status = ReportedStatus.entries.singleOrNull { it.wire == suffix.substring(4) } ?: return null
            return Observation(reference, status)
        }
        if (!suffix.startsWith("_o2_") || suffix.length < 7 || suffix[5] != '_') return null
        val status = ReportedStatus.entries.singleOrNull { it.code == suffix[4] } ?: return null
        val at = suffix.substring(6).toLongOrNull()?.takeIf { it > 0 } ?: return null
        return Observation(reference, status, at).takeIf { it.encoded == raw }
    }
    fun isSavedStatus(proposal: JSONObject): Boolean = proposal.opt("tool") in setOf("pickle_status", WATCH) &&
        proposal.optString("transport").isEmpty() && matches(proposal.optString("endpoint")) &&
        proposal.optJSONObject("arguments")?.has("saved_reference") == true

    fun savedStatusReference(proposal: JSONObject): TaskReference? {
        if (!isSavedStatus(proposal)) return null
        val args = proposal.optJSONObject("arguments") ?: return null
        if (runCatching {
                val tool = proposal.getString("tool")
                validate(tool, args)
                validateEndpoint(tool, args, proposal.getString("endpoint"))
            }.isFailure) return null
        return parseReference(args.opt("saved_reference") as? String)
    }

    // An explicit exact-text lookup can recover the tracking identity after a lost submit
    // response. A reference derived from the request alone is never a saved task.
    fun recoveryStatusReference(proposal: JSONObject): TaskReference? {
        if (proposal.opt("tool") != "pickle_status" || proposal.optString("transport").isNotEmpty() ||
            !matches(proposal.optString("endpoint"))) return null
        val args = proposal.optJSONObject("arguments") ?: return null
        if (!args.has("expected_task") || runCatching { validate("pickle_status", args) }.isFailure) return null
        val id = args.getString("id")
        val task = args.getString("expected_task")
        val endpointDigest = digest("pickle-endpoint-v1", proposal.getString("endpoint"))
        return TaskReference(id, endpointDigest, digest("pickle-task-v1", "$id:$endpointDigest:$task"))
    }

    fun observedStatus(proposal: JSONObject, result: JSONObject?): Observation? {
        val reference = savedStatusReference(proposal) ?: recoveryStatusReference(proposal) ?: return null
        if (result?.opt("remoteToolError") != false || result.opt("readBack") != false) return null
        val response = result.optJSONObject("remoteResponse") ?: return null
        if (response.has("isError") && response.opt("isError") != false) return null
        val data = response.optJSONObject("structuredContent") ?: return null
        if (data.opt("id") != reference.id) return null
        val status = ReportedStatus.entries.singleOrNull { it.wire == data.opt("status") } ?: return null
        // A miss is only a report about this lookup, never proof the task did not run.
        if (status == ReportedStatus.NOT_FOUND) {
            if (data.has("task")) return null
        } else {
            val task = data.opt("task") as? String ?: return null
            if (!reference.matchesTask(task)) return null
        }
        return Observation(reference, status)
    }
    /** One approved, connection-owned observation, not a periodic service. The caller
     * supplies the real single-read transport and the existing task/cancel/deadline gate.
     * Never retry a failed read; stop on every status except pending/running. */
    fun watch(args: JSONObject, endpoint: String, allowed: () -> Boolean,
              read: (JSONObject) -> JSONObject, checkpoint: (JSONObject) -> Unit,
              pause: (Long) -> Unit = { Thread.sleep(it) }): JSONObject {
        validate(WATCH, args)
        validateEndpoint(WATCH, args, endpoint)
        val reference = checkNotNull(parseReference(args.getString("saved_reference")))
        for (checkIndex in 1..WATCH_LIMIT) {
            check(allowed()) { "피클 추적이 종료되었습니다." }
            val response = read(reference.statusArguments())
            check(allowed()) { "피클 추적이 종료되었습니다." }
            require(!response.has("isError") || response.opt("isError") == false) { "피클 조회 오류" }
            val data = checkNotNull(response.optJSONObject("structuredContent"))
            val status = ReportedStatus.entries.singleOrNull { it.wire == data.opt("status") }
                ?: error("피클 상태 형식 오류")
            // Commit each verified read before waiting or requesting the next one.
            // Storage failure stops the watch; it is not a reason to read again.
            checkpoint(response)
            check(allowed()) { "피클 추적이 종료되었습니다." }
            if (status !in setOf(ReportedStatus.PENDING, ReportedStatus.RUNNING) || checkIndex == WATCH_LIMIT) {
                val text = checkNotNull(response.optJSONArray("content")?.optJSONObject(0))
                val reason = if (status in setOf(ReportedStatus.PENDING, ReportedStatus.RUNNING))
                    "조회 한도 도달 · 아직 처리 중" else "보고 상태에 따라 추적 종료"
                text.put("text", "승인된 추적 $checkIndex/${WATCH_LIMIT}회 · $reason\n" + text.optString("text"))
                return response.put("watchChecks", checkIndex).put("watchLimit", WATCH_LIMIT)
            }
            // Check cancellation during the wait as well as immediately before the next I/O.
            repeat(WATCH_INTERVAL_SECONDS * 4) {
                check(allowed()) { "피클 추적이 종료되었습니다." }
                pause(250L)
            }
        }
        error("피클 추적 범위 오류")
    }
    private val sheetTime = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}$")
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
            "피클 작업 ID 한 건의 상태와 답변을 조회합니다. 재연결 후 저장된 업무 목록에서 참조를 선택하거나 알고 있는 정확한 기존 원문(expected_task)을 지정하세요. 저장 참조와 원문은 휴대폰에서만 대조합니다. 시트의 완료 표시는 실제 업무 효과를 검증하지 않습니다.",
            """{"type":"object","properties":{"id":{"type":"string","description":"접수 시 반환된 8자리 ID"},"expected_task":{"type":"string","description":"알고 있는 이전 업무의 정확한 원문 (선택, 추측 금지, 2000자 이하)"},"saved_reference":{"type":"string","description":"휴대폰의 저장된 업무 목록에서 선택한 참조 (선택, 추측 금지, 원문 인자와 동시 사용 불가)"}},"required":["id"],"additionalProperties":false}"""),
        RemoteMcpClient.Tool(WATCH,
            "저장된 피클 업무 한 건을 명시 승인 후 최대 3회, 응답 간 10초 간격으로 조회합니다. 대기·진행 중일 때만 다음 조회를 하며 완료·실패·확인 필요·미확인·미발견 또는 오류에서 종료합니다. 재접수·백그라운드 예약·효과 검증을 하지 않습니다.",
            """{"type":"object","properties":{"id":{"type":"string","description":"저장된 접수 ID"},"saved_reference":{"type":"string","description":"휴대폰의 저장된 업무 참조"},"max_checks":{"type":"integer","enum":[3]},"interval_seconds":{"type":"integer","enum":[10]}},"required":["id","saved_reference","max_checks","interval_seconds"],"additionalProperties":false}"""),
        RemoteMcpClient.Tool("pickle_recover",
            "ID를 잃은 경우 명시 승인 후 작업함 최근 10개 행의 원문을 휴대폰에서 읽어 입력한 업무와 정확히 같은 후보 ID·상태·시트 시각만 반환합니다. 다른 업무 본문이나 답변은 반환하지 않습니다. 후보 선택이 필요하며 자동 접수하지 않습니다.",
            """{"type":"object","properties":{"task":{"type":"string","description":"이전에 접수한 업무의 정확한 원문 (2000자 이하)"}},"required":["task"],"additionalProperties":false}""")
    )

    fun validate(name: String, args: JSONObject) {
        when (name) {
            "pickle_submit", "pickle_recover" -> {
                val task = args.opt("task") as? String ?: error("피클 요청을 입력하세요.")
                val clean = task.trim()
                require(args.length() == 1 && clean.length in 1..2000 && task == clean &&
                    task.none { it.isISOControl() && it != '\n' && it != '\t' } &&
                    clean.first() !in "=+-@") { "피클 요청은 1~2000자이며 앞뒤 공백과 수식 시작 문자를 허용하지 않습니다." }
            }
            WATCH -> {
                require(args.keys().asSequence().toSet() == setOf("id", "saved_reference", "max_checks", "interval_seconds") &&
                    args.opt("max_checks") == WATCH_LIMIT && args.opt("interval_seconds") == WATCH_INTERVAL_SECONDS) {
                    "저장된 업무 한 건, 최대 3회·10초 간격만 승인할 수 있습니다."
                }
                val reference = parseReference(args.opt("saved_reference") as? String)
                require(reference != null && reference.id == args.opt("id")) { "저장된 피클 업무 참조를 확인하세요." }
            }
            "pickle_status" -> {
                require(args.keys().asSequence().toSet() in setOf(setOf("id"), setOf("id", "expected_task"), setOf("id", "saved_reference")) &&
                    taskId.matches(args.opt("id") as? String ?: "")) { "접수 ID 8자리와 선택 업무 원문을 확인하세요." }
                if (args.has("saved_reference")) {
                    val reference = parseReference(args.opt("saved_reference") as? String)
                    require(reference != null && reference.id == args.getString("id")) { "저장된 피클 업무 참조를 확인하세요." }
                }
                if (args.has("expected_task")) {
                    val expected = args.opt("expected_task") as? String ?: error("기존 업무의 정확한 원문을 입력하세요.")
                    require(expected.length in 1..2000 && expected == expected.trim() &&
                        expected.none { it.isISOControl() && it != '\n' && it != '\t' }) { "기존 업무 원문 형식을 확인하세요." }
                }
            }
            else -> error("지원하지 않는 피클 도구입니다.")
        }
    }

    fun request(name: String, args: JSONObject, token: String): JSONObject {
        require(token.isNotEmpty()) { "피클 브리지 토큰을 입력하세요." }
        val body = JSONObject().put("token", token)
        if (name == "ping") return body.put("action", "ping")
        require(name != WATCH) { "추적은 휴대폰의 승인된 상태 조회 경로만 사용합니다." }
        validate(name, args)
        return when (name) {
            "pickle_submit" -> body.put("action", "add").put("task", args.getString("task")).put("category", "task")
            // The recovery search text stays on the phone; the existing server only supports list.
            "pickle_recover" -> body.put("action", "list").put("limit", RECOVERY_LIMIT)
            else -> body.put("action", "get").put("id", args.getString("id"))
        }
    }

    fun verifyPing(response: JSONObject) {
        check(response.opt("ok") == true && response.opt("pong") == true &&
            response.optString("sheet") == "Tasks") { "피클 브리지 연결 확인 실패 · 주소와 토큰을 확인하세요." }
    }

    fun result(name: String, args: JSONObject, response: JSONObject): JSONObject {
        require(name != WATCH) { "추적은 검증된 단일 상태 응답만 사용합니다." }
        validate(name, args)
        check(response.opt("ok") == true) { "피클 브리지 오류 · 요청 결과를 확인하세요. 자동 재전송하지 않습니다." }
        if (name == "pickle_recover") {
            return recover(args, response)
        }
        val row = response.optJSONObject("row")
        if (name == "pickle_status" && response.has("row") && response.isNull("row")) {
            return envelope(JSONObject().put("id", args.getString("id")).put("status", "not_found")
                .put("message", "작업을 찾지 못했습니다. 자동 재접수하지 않습니다."))
        }
        checkNotNull(row) { "피클 작업 응답 형식 오류 · 자동 재접수하지 않습니다." }
        val id = sheetId(row.opt("id")) ?: error("피클 작업 ID 미확인")
        if (name == "pickle_status") {
            check(id == args.getString("id")) { "피클 응답 ID 불일치" }
            if (args.has("saved_reference")) {
                val reference = checkNotNull(parseReference(args.getString("saved_reference")))
                val task = sheetText(row.opt("task"))
                check(task != null && reference.matchesTask(task)) {
                    "저장된 피클 업무의 원문 지문 불일치 · 결과를 표시하지 않습니다."
                }
            }
            if (args.has("expected_task")) check(sheetText(row.opt("task")) == args.getString("expected_task")) {
                "피클 응답의 업무 원문 불일치 · 다른 업무일 수 있습니다. 결과를 표시하지 않습니다."
            }
        }
        if (name == "pickle_submit") check(sheetText(row.opt("task")) == args.getString("task")) { "피클 접수 내용 불일치" }
        val status = statusOf(row)
        val data = JSONObject().put("id", id).put("status", status)
            .put("message", if (name == "pickle_submit") "작업함 접수 응답 · 피클 실행 완료 아님"
                else if (args.has("saved_reference")) "작업함 상태 조회 · 저장된 업무 지문 일치 · 실제 업무 효과 미확인"
                else if (args.has("expected_task")) "작업함 상태 조회 · 업무 원문 일치 · 실제 업무 효과 미확인"
                else "작업함 상태 조회 · ID만 대조 · 실제 업무 효과 미확인")
        val truncated = JSONArray()
        for ((field, limit) in listOf("task" to 2000, "reply" to 2000, "result" to 4000)) {
            val value = sheetText(row.opt(field)) ?: continue
            val bounded = value.take(limit).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
            data.put(field, bounded)
            if (bounded.length < value.length) truncated.put(field)
        }
        if (truncated.length() > 0) data.put("truncatedFields", truncated)
        return envelope(data, includeOutcome = name == "pickle_status")
    }

    private fun statusOf(row: JSONObject): String = when (row.optString("status").trim().lowercase()) {
        "pending", "대기", "대기중", "대기 중" -> "pending"
        "running", "진행중", "진행 중" -> "running"
        "done", "완료" -> "done"
        "failed", "실패" -> "failed"
        "needs_confirmation", "확인 필요", "확인필요" -> "needs_confirmation"
        else -> "unknown"
    }

    private fun recover(args: JSONObject, response: JSONObject): JSONObject {
        val rows = checkNotNull(response.optJSONArray("rows")) { "피클 최근 작업 응답 형식 오류" }
        check(rows.length() <= RECOVERY_LIMIT) { "피클 최근 작업 조회 범위 초과" }
        val all = (0 until rows.length()).map { checkNotNull(rows.optJSONObject(it)) { "피클 작업 행 형식 오류" } }
        // The upstream getTask compares String(cell).trim(), including coerced numeric cells.
        // Count such shadows conservatively, but never repair or return a malformed ID.
        val ids = all.mapNotNull { sheetId(it.opt("id"))?.lowercase() }.groupingBy { it }.eachCount()
        val matches = all.filter { sheetText(it.opt("task")) == args.getString("task") }
        val candidates = JSONArray()
        val lines = mutableListOf<String>()
        var invalid = 0
        for (row in matches) {
            val id = sheetId(row.opt("id"))
            if (id == null || ids[id.lowercase()] != 1) { invalid++; continue }
            val status = statusOf(row)
            val time = (row.opt("createdAt") as? String)?.takeIf(sheetTime::matches)
            val item = JSONObject().put("id", id).put("status", status)
            if (time != null) item.put("sheetTime", time)
            candidates.put(item)
            lines += "ID $id · ${reportedStatus(status)}" + (time?.let { " · 시트 시각 $it" } ?: "")
        }
        val summary = "최근 ${rows.length()}개 행 · 동일 요청 후보 ${candidates.length()}개 · 확인 불가 ${invalid}개"
        val message = when {
            candidates.length() == 0 -> "조회 범위에서 선택 가능한 ID 없음 · 미접수 증거 아님"
            else -> "후보 ID를 직접 확인하고 같은 업무 원문(expected_task)으로 상태 조회하세요 · 접수 성공 확정 아님"
        }
        val text = (listOf(summary, message) + lines + "자동 재접수하지 않습니다.").joinToString("\n")
        return JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
            .put("structuredContent", JSONObject().put("scanned", rows.length()).put("limit", RECOVERY_LIMIT)
                .put("candidates", candidates).put("unusableMatches", invalid).put("message", message))
    }

    data class RecoveryCandidate(val id: String, val status: ReportedStatus, val sheetTime: String?)

    // The recovery envelope is constructed locally from the bounded, exact-text scan.
    // Treat even its displayed IDs as candidates, not confirmed submission identities.
    fun recoveryCandidates(result: JSONObject?): List<RecoveryCandidate> {
        if (result?.opt("remoteToolError") != false || result.opt("readBack") != false) return emptyList()
        val response = result.optJSONObject("remoteResponse") ?: return emptyList()
        if (response.has("isError") && response.opt("isError") != false) return emptyList()
        val data = response.optJSONObject("structuredContent") ?: return emptyList()
        val rows = data.optJSONArray("candidates") ?: return emptyList()
        val scanned = data.opt("scanned") as? Int ?: return emptyList()
        if (data.opt("limit") != RECOVERY_LIMIT || scanned !in 0..RECOVERY_LIMIT ||
            rows.length() !in 1..scanned) return emptyList()
        val candidates = mutableListOf<RecoveryCandidate>()
        val seen = mutableSetOf<String>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: return emptyList()
            val id = row.opt("id") as? String ?: return emptyList()
            if (!taskId.matches(id) || !seen.add(id.lowercase())) return emptyList()
            val status = ReportedStatus.entries.singleOrNull { it.wire == row.opt("status") }
                ?.takeUnless { it == ReportedStatus.NOT_FOUND } ?: return emptyList()
            val time = (row.opt("sheetTime") as? String)?.takeIf(sheetTime::matches)
            candidates += RecoveryCandidate(id, status, time)
        }
        return candidates
    }

    // Reuse the original reviewed recovery input, not any remote task text or model guess.
    fun recoveryLookupArguments(proposal: JSONObject, result: JSONObject?, candidateId: String): JSONObject? {
        if (proposal.opt("tool") != "pickle_recover" || proposal.optString("transport").isNotEmpty() ||
            !matches(proposal.optString("endpoint"))) return null
        val args = proposal.optJSONObject("arguments") ?: return null
        if (runCatching { validate("pickle_recover", args) }.isFailure ||
            recoveryCandidates(result).none { it.id == candidateId }) return null
        return JSONObject().put("id", candidateId).put("expected_task", args.getString("task"))
    }

    // Upstream prompt.txt writes failed for both an inability to act and a question for the owner.
    private fun reportedStatus(status: String): String = when (status) {
        "failed" -> "failed (실패 또는 사용자 확인 필요)"
        "needs_confirmation" -> "needs_confirmation (사용자 확인 필요 보고)"
        else -> status
    }

    // RemoteMcpTurn.answer reads text content only (1000 chars). Keep both bounded
    // outcome excerpts there, without feeding remote content back to the model.
    private fun responseText(data: JSONObject, includeOutcome: Boolean): String {
        val summary = data.optString("message") + " · ID " + data.optString("id") + " · " + reportedStatus(data.optString("status"))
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
        if (lines.size == 1 && data.optString("status") in setOf("done", "failed", "needs_confirmation")) lines += "피클 결과 본문 없음"
        return lines.joinToString("\n")
    }

    private fun envelope(data: JSONObject, includeOutcome: Boolean = false): JSONObject = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text")
            .put("text", responseText(data, includeOutcome))))
        .put("structuredContent", data)
}
