// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Structured listener outcome; UI notices may contain private error details. */
internal enum class EndpointFailure { BIND_FAILED, SETTINGS_FAILED, LISTENER_FAILED, LAN_BIND_FAILED, LOOPBACK_RESTORE_FAILED }
internal data class AgentServerState(val enabled: Boolean = false, val port: Int = 0,
    val notice: String = "로컬 Agent 엔드포인트 꺼짐", val pollSeen: Boolean = false, val pollRecent: Boolean = false,
    /** Record sync only: this session has the plaintext LAN listener open (A08). */
    val lanExposed: Boolean = false,
    val failure: EndpointFailure? = null,
    val exchangeFailed: Boolean = false, val audioTransferFailed: Boolean = false) {
    val receiverStatus: String get() = when {
        !enabled -> "연결 설정 필요"
        pollRecent -> "외부 Agent 수신 요청 확인 · 모델 응답 별도 확인"
        pollSeen -> "최근 수신 요청 없음 · 작업 중일 수 있음"
        else -> "엔드포인트 켜짐 · 외부 Agent 수신 대기"
    }
}
/** Explicitly enabled, loopback-only API. No model credentials, raw audio or voice vectors are returned. */
internal class LocalAgentServer(private val main: Handler, private val settings: AppSettings, private val changed: () -> Unit,
    private val status: () -> JSONObject, private val records: () -> JSONArray,
    private val execute: (String, JSONObject, () -> Boolean, (Result<JSONObject>) -> Unit, ContentMutationPrepared?) -> Unit,
    private val harness: () -> DshRelay,
    private val recordAPI: (String, String, JSONObject) -> JSONObject?,
    private val taskReceipts: ToolTaskReceipts,
    private val preparePc: (String, String) -> JSONObject,
    private val stopPc: (String) -> Unit,
    private val executePc: (JSONObject, () -> Boolean, () -> Unit, (Result<JSONObject>) -> Unit) -> Unit,
    private val contentTarget: () -> ContentReceiptIdentity.Target? = { null }) {
    data class Review(val id: String, val name: String, val arguments: String, val expiresAt: Long)
    data class Receipt(val id: String, val name: String, val status: String, val detail: String, val createdAt: Long,
        val kind: AiWorkQueuePolicy.Kind = AiWorkQueuePolicy.Kind.HISTORY, val canCancelRemaining: Boolean = false,
        val origin: String = "기기 도구",
        /** When this row leaves the list, as the receipt book computes it; no end = a live task. */
        val expiresAt: Long = Long.MAX_VALUE,
        val contentResultRef: String? = null,
        val canDismissAttention: Boolean = false,
        val attentionDismissed: Boolean = false) {
        val attentionKey: String get() = "$origin:$id:$createdAt"
    }
    private data class Task(val name: String, val args: JSONObject, val approval: Boolean,
        val channel: ToolTaskReceipts.Channel,
        /** The id the caller was answered with; equal to [receiptId] whenever the call is recorded. */
        val id: String = UUID.randomUUID().toString(), val createdAt: Long = System.currentTimeMillis(),
        val startedAt: Long = SystemClock.elapsedRealtime(),
        @Volatile var cancelled: Boolean = false, var state: String = "running",
        var phase: String = if (approval) SelectedWorkAuthority.AWAITING_APPROVAL else "executing",
        var result: JSONObject? = null, var error: String? = null,
        var pcSubmittedAt: Long? = null,
        val receiptId: String? = null,
        val ownerAllowed: () -> Boolean = { true }, val completion: ((Result<JSONObject>) -> Unit)? = null)
    private val tasks = linkedMapOf<String, Task>() // Main-thread owned.
    private val selectedTurns = SelectedTurnWork.Index()
    private val selectedTurnStore by lazy { settings.selectedTurnCheckpointStore() }
    private val selectedTurnCheckpoint = SelectedTurnWork.Checkpoint(
        load = {
            val stored = selectedTurnStore.readStored()
            if (!stored.keys().hasNext()) "" else {
                check(stored.opt("checkpoint") is String)
                stored.getString("checkpoint")
            }
        },
        save = { selectedTurnStore.save(JSONObject().put("checkpoint", it)) }
    )
    fun bindPcTurn(id: String, reference: String): Boolean = taskReceipts.bindPcTurn(id, reference)
    fun hasCompletedPcTurn(reference: String): Boolean = taskReceipts.hasCompletedPcTurn(reference)
    fun recoverPcTurn(reference: String, status: String) {
        val id = taskReceipts.recoverPcTurn(reference, status) ?: return
        // A live stale unknown row must not mask the recovered durable receipt.
        tasks[id]?.takeIf { it.state != "running" }?.let { tasks.remove(id) }
        changed()
    }
    val remoteMcp = RemoteMcpWorkspace(main, changed)

    /** The manual MCP workspace is intentionally not a model/HTTP-callable tool yet. */
    fun submitRemoteMcp(expectedId: String, tool: String, arguments: JSONObject): JSONObject {
        check(tasks.values.none { it.name == RemoteMcpWorkspace.TASK && it.state == "running" }) { "기존 외부 MCP 작업을 먼저 확인하세요." }
        check(remoteMcp.owns(expectedId)) { "도구 목록이 변경되었습니다. 다시 선택하세요." }
        val args = remoteMcp.proposal(tool, arguments)
        val connection = args.getString("connection_id")
        return submitTool(RemoteMcpWorkspace.TASK, args, ownerAllowed = { remoteMcp.owns(connection) })
            .also { remoteMcp.rememberTask(it.getString("id")) }
    }
    // Only the current completed, reviewed recovery may prepare another approval.
    // This is a local phone-screen action; neither HTTP nor model tools expose it.
    private fun pickleRecoveryTask(expectedConnectionId: String, expectedRecoveryId: String): Task? {
        if (remoteMcp.state.id != expectedConnectionId || !remoteMcp.owns(expectedConnectionId) ||
            remoteMcp.state.busy || remoteMcp.taskId != expectedRecoveryId ||
            remoteMcp.state.tools.none { it.name == "pickle_status" }) return null
        val task = tasks[expectedRecoveryId] ?: return null
        if (task.name != RemoteMcpWorkspace.TASK || task.state != "completed" || task.phase != "returned" ||
            !task.approval || task.args.optString("connection_id") != expectedConnectionId ||
            task.args.optString("endpoint") != remoteMcp.state.endpoint ||
            task.args.opt("tool") != "pickle_recover" ||
            task.args.optString("transport").isNotEmpty() ||
            !PickleBridgeProtocol.matches(remoteMcp.state.endpoint)) return null
        val receipt = task.receiptId?.let { taskReceipts.row(it) } ?: return null
        if (receipt.screen != TaskReceiptBook.Screen.COMPLETED) return null
        return task
    }

    fun pickleRecoveryCandidates(expectedConnectionId: String, expectedRecoveryId: String): List<PickleBridgeProtocol.RecoveryCandidate> =
        PickleBridgeProtocol.recoveryCandidates(pickleRecoveryTask(expectedConnectionId, expectedRecoveryId)?.result)

    fun submitPickleRecoveryStatus(expectedConnectionId: String, expectedRecoveryId: String, candidateId: String): JSONObject {
        val task = checkNotNull(pickleRecoveryTask(expectedConnectionId, expectedRecoveryId)) {
            "복구 업무 또는 연결이 변경되었습니다. 다시 조회하세요."
        }
        val args = checkNotNull(PickleBridgeProtocol.recoveryLookupArguments(task.args, task.result, candidateId)) {
            "확인 가능한 복구 후보가 아닙니다. 다시 조회하세요."
        }
        return submitRemoteMcp(expectedConnectionId, "pickle_status", args)
    }

    fun trackedPickleTasks(): List<ToolTaskReceipts.TrackedPickle> =
        if (remoteMcp.state.id.isEmpty()) emptyList() else taskReceipts.trackedPickleTasks(remoteMcp.state.endpoint)

    fun remoteMcpTask(): JSONObject? {
        val id = remoteMcp.taskId
        if (id.isBlank()) return null
        return tasks[id]?.takeIf { it.name == RemoteMcpWorkspace.TASK }?.let {
            // Local reviewed workspace only. The external task API still excludes this task.
            taskJSON(it).put("targetEndpoint", it.args.optString("endpoint")).put("targetTool", it.args.optString("tool"))
                .put("targetTransport", it.args.optString("transport"))
                .apply {
                    // A repeated read uses the prior approved local arguments, never a ticket
                    // returned by the remote readback. This view is not exposed via HTTP or model.
                    if (it.state == "completed" && it.phase == "returned" &&
                        it.args.optString("transport") == "webhook-post" &&
                        MuseReadbackPolicy.repeatRoute(it.args.optString("endpoint"), it.args.optString("tool")) != null) {
                        val arguments = it.args.optJSONObject("arguments")
                        val ticket = arguments?.opt("ticket") as? String
                        if (arguments?.length() == 1 && ticket != null) {
                            put("targetConnectionId", it.args.optString("connection_id"))
                            put("approvedReadbackTicket", ticket)
                        }
                    }
                }
        } ?: taskReceipts.row(id)?.takeIf { it.name == RemoteMcpWorkspace.TASK }?.let(::receiptJSON)
    }
    fun refreshRemoteMcp(expectedId: String) {
        check(tasks.values.none { it.name == RemoteMcpWorkspace.TASK && it.state == "running" }) { "기존 외부 MCP 작업을 먼저 확인하세요." }
        remoteMcp.refreshCatalog(expectedId)
    }
    fun selectRemoteMcp(expectedId: String, key: String?, targetId: String? = null) {
        check(tasks.values.none { it.name == RemoteMcpWorkspace.TASK && it.state == "running" }) { "기존 외부 MCP 작업을 먼저 확인하세요." }
        remoteMcp.select(expectedId, key, targetId)
    }
    fun registerRemoteWebhook(draft: RemoteMcpClient.WebhookDraft) {
        check(tasks.values.none { it.name == RemoteMcpWorkspace.TASK && it.state == "running" }) { "기존 외부 도구 작업을 먼저 확인하세요." }
        remoteMcp.registerWebhook(draft)
    }
    fun setRemoteMcpMultiCatalog(expectedId: String, enabled: Boolean) {
        check(tasks.values.none { it.name == RemoteMcpWorkspace.TASK && it.state == "running" }) { "기존 외부 MCP 작업을 먼저 확인하세요." }
        remoteMcp.setMultiCatalog(expectedId, enabled)
    }
    fun disconnectRemoteMcp(expectedId: String) {
        check(remoteMcp.owns(expectedId)) { "현재 MCP 연결이 변경되었습니다." }
        val running = tasks.values.filter { it.name == RemoteMcpWorkspace.TASK && it.state == "running" }
        check(running.all { it.args.optString("connection_id") == expectedId }) { "다른 서버의 작업을 먼저 확인하세요." }
        running.forEach { end(it, "외부 MCP 연결 종료") }
        // Ending an executing task may already have disconnected this connection.
        if (remoteMcp.owns(expectedId)) remoteMcp.disconnect(expectedId)
    }
    private val reviewMs = 40_000L
    private val taskMs = 120_000L
    // Observation only: never extend the original approval or submission deadline.
    private val pcObservationMs = 60 * 60 * 1_000L
    private fun observationCurrent(task: Task, now: Long = SystemClock.elapsedRealtime()): Boolean =
        task.pcSubmittedAt?.let { now - it < pcObservationMs } ?: (now - task.startedAt < taskMs)
    val reviews: List<Review> get() = tasks.values.filter { it.state == "running" && it.phase == SelectedWorkAuthority.AWAITING_APPROVAL &&
        it.ownerAllowed() && SystemClock.elapsedRealtime() - it.startedAt < reviewMs }.map {
        Review(it.id, it.name, it.args.toString(2), it.createdAt + reviewMs)
    }
    // Recent receipts contain only the operation name and status, not private arguments/results.
    // Live tasks answer from memory; a task that outlived its process answers from its durable
    // receipt, so a restart does not hide work that may already have happened.
    private fun receiptRows(): List<Receipt> {
        val storedRows = taskReceipts.rows(Int.MAX_VALUE)
        val storedById = storedRows.associateBy { it.id }
        val live = tasks.values.filter {
            // An ordinary read is visible while it runs, not retained as history.
            (it.state == "running" || it.approval || it.receiptId != null) &&
                it.phase != SelectedWorkAuthority.AWAITING_APPROVAL
        }
            .map { task ->
                val result = task.result
                val verification = ToolTaskReceipts.verificationOf(result, task.name)
                val delivery = ToolTaskReceipts.deliveryOf(result)
                val navigationAccepted = task.name == "native_navigation_start" && result != null &&
                    result.opt("acceptedNewRoute") == true && result.opt("started") != true && result.opt("pending") == true
                val stored = task.receiptId?.let { storedById[it] }
                val report = stored?.pickleReport
                val status = when {
                    report != null -> report.label
                    stored?.pickleStatus != null && task.state == "completed" &&
                        delivery != TaskReceiptBook.Delivery.FAILED && verification != TaskReceiptBook.Verification.FAILED ->
                        checkNotNull(stored.pickleStatus)
                    navigationAccepted -> "요청 접수 · 안내 시작 미확인"
                    task.phase == "executing" && task.name == PcDelegation.TASK ->
                        if (task.pcSubmittedAt != null) "PC 응답 대기 · 작업 결과 미확인" else "PC 실행 조건 확인 중"
                    task.phase == "executing" -> "실행 중"
                    task.phase == "not_executed" -> "미실행"
                    task.phase == "outcome_unknown" -> "결과 미확인"
                    task.phase == "failed" -> "실패"
                    task.name == PcDelegation.TASK && result?.has("pcStatus") == true -> PcDelegation.status(result)
                    result?.opt("duplicate") == true -> "중복 요청 · 재조회 필요"
                    delivery == TaskReceiptBook.Delivery.FAILED -> "전송 안 됨"
                    verification == TaskReceiptBook.Verification.VERIFIED -> when {
                        task.name in setOf("timer_start", "timer_control") -> "휴대폰 타이머 변경 확인"
                        result?.has("readBack") == true && ContentReceiptIdentity.type(task.name) == 0 -> "현재 일정 요청값 재조회 일치"
                        result?.has("readBack") == true -> "기기 재조회 확인"
                        result?.opt("persisted") == true -> "로컬 저장 확인"
                        else -> "효과 확인"
                    }
                    verification == TaskReceiptBook.Verification.FAILED -> "효과 실패"
                    result?.opt("queued") == true -> "전송 대기열 등록 · 표시 미확인"
                    verification == TaskReceiptBook.Verification.UNKNOWN -> "기기 결과 미확인"
                    else -> "도구 응답 반환 · 결과 별도 확인"
                }
                val executing = task.state == "running" && task.phase == "executing"
                val cancel = canCancelRemaining(task)
                val baseAttention = !navigationAccepted && (task.phase == "outcome_unknown" || result?.opt("duplicate") == true ||
                    verification == TaskReceiptBook.Verification.UNKNOWN || verification == TaskReceiptBook.Verification.FAILED ||
                    delivery == TaskReceiptBook.Delivery.FAILED)
                val attention = stored?.queueAttention(baseAttention) ?: baseAttention
                val detail = when {
                    report != null -> report.detail
                    stored?.pickleDetail != null && task.state == "completed" ->
                        listOfNotNull(stored.pickleDetail,
                            "전송 안 됨".takeIf { delivery == TaskReceiptBook.Delivery.FAILED },
                            "효과 실패".takeIf { verification == TaskReceiptBook.Verification.FAILED }).joinToString(" · ")
                    task.name == PcDelegation.TASK && task.phase == "outcome_unknown" ->
                        "PC 실행기에서 결과 확인 · 자동 재실행하지 않습니다."
                    task.name == PcDelegation.TASK && task.phase == "not_executed" -> task.error.orEmpty()
                    task.phase == "outcome_unknown" -> "이미 실행된 변경이 있을 수 있습니다. 재조회하세요."
                    task.name == "native_navigation_start" -> result?.optString("status").orEmpty()
                    else -> ""
                }
                Receipt(task.id, task.name, status, detail, stored?.createdAt ?: task.createdAt,
                    AiWorkQueuePolicy.liveKind(executing, attention), cancel,
                    origin = AgentTaskScope.label(task.name),
                    expiresAt = stored?.expiresAt ?: Long.MAX_VALUE,
                    contentResultRef = stored?.contentResultRef,
                    canDismissAttention = attention && task.state != "running")
            }
        // The existing book is bounded. Do not discard an older unknown outcome
        // merely because more recent completed calls were made.
        val durable = storedRows.filter { row -> tasks.values.none { it.id == row.id || it.receiptId == row.id } }
            .map { row ->
                val unresolved = AiReceiptKind.unresolved(row.screen)
                // A completed start-call receipt cannot prove or track the later navigation session.
                // Keep the receipt in history, not in the active/review queue indefinitely.
                val navigationReceipt = row.name == "native_navigation_start" &&
                    row.screen == TaskReceiptBook.Screen.COMPLETED
                val kind = AiReceiptKind.toolRow(row.screen, row.name, row.queueAttention(row.needsAttention))
                val pcStatus = if (row.name == PcDelegation.TASK) when (row.screen) {
                    TaskReceiptBook.Screen.COMPLETED -> if (row.pcTurnBound) "PC 서버 완료 보고 · 실제 효과 별도 확인"
                        else "PC 응답 반환 · 종료 상태 및 효과 별도 확인"
                    TaskReceiptBook.Screen.FAILED -> "PC 서버 실패 또는 중지 보고 · 실제 효과 별도 확인"
                    else -> null
                } else null
                val pickleStatus = row.pickleStatus
                val pickleDetail = row.pickleDetail
                Receipt(row.id, row.name, pickleStatus ?: pcStatus ?: if (navigationReceipt) "요청 반환 · 현재 길 안내 상태 별도 확인"
                    else if (ContentReceiptIdentity.isScheduleObservation(row.contentResultRef) && row.verification == TaskReceiptBook.Verification.VERIFIED)
                        "현재 일정 요청값 재조회 일치" else statusOf(row.screen),
                    if (unresolved) listOf(pickleDetail ?: row.detail, "현재 실행 제어가 확인되지 않았습니다 · 작업 상태를 재조회하세요").filter { it.isNotBlank() }.joinToString(" · ")
                    else if (pickleDetail != null && (row.delivery == TaskReceiptBook.Delivery.FAILED ||
                        row.verification == TaskReceiptBook.Verification.FAILED)) listOf(pickleDetail, row.detail).filter { it.isNotBlank() }.joinToString(" · ")
                    else pickleDetail ?: row.detail, row.createdAt, kind, origin = AgentTaskScope.label(row.name), expiresAt = row.expiresAt,
                    contentResultRef = row.contentResultRef,
                    canDismissAttention = kind == AiWorkQueuePolicy.Kind.ATTENTION && !unresolved)
            }
        // Read the separate relay book too, without exposing its fingerprint,
        // question, result, or an unverified per-task remote cancel action.
        val relay = AgentRelayReceipts.current().rows(Int.MAX_VALUE).map { row ->
            val execution = row.execution
            val status = when (execution) {
                TaskReceiptBook.Execution.QUEUED -> "접수 기록 · Agent 수신 미확인"
                TaskReceiptBook.Execution.LEASED, TaskReceiptBook.Execution.RUNNING -> "Agent 수신 기록 · 완료 미확인"
                TaskReceiptBook.Execution.WAITING_APPROVAL -> "승인 대기 기록"
                TaskReceiptBook.Execution.WAITING_DEVICE, TaskReceiptBook.Execution.WAITING_QUOTA -> "대기 기록"
                TaskReceiptBook.Execution.COMPLETED -> "Agent 완료 보고 · 실제 효과 별도 확인"
                TaskReceiptBook.Execution.FAILED -> "Agent 실패 보고"
                TaskReceiptBook.Execution.CANCELLED -> "취소 기록 · 미실행"
                TaskReceiptBook.Execution.OUTCOME_UNKNOWN -> "결과 미확인"
            }
            val attention = !execution.terminal
            val detail = when {
                execution == TaskReceiptBook.Execution.OUTCOME_UNKNOWN -> "이미 실행된 작업일 수 있습니다. 결과를 재조회하세요. 자동 재실행하지 않습니다."
                attention -> "요청 영수증 기준 · 현재 원격 실행 제어는 확인되지 않았습니다."
                row.delivery != TaskReceiptBook.Delivery.DELIVERED && execution == TaskReceiptBook.Execution.COMPLETED -> "완료 보고 기록 · 답변 전달 미확인"
                else -> ""
            }
            Receipt(row.taskId, "외부 Agent 요청", status, detail, row.createdAt,
                AiReceiptKind.relayRow(execution), origin = "외부 Agent",
                expiresAt = TaskReceiptBook.expiresAt(row),
                canDismissAttention = execution == TaskReceiptBook.Execution.OUTCOME_UNKNOWN)
        }
        return live + durable + relay
    }

    val receipts: List<Receipt> get() {
        val dismissed = settings.dismissedReceiptAttention()
        val projected = receiptRows().map { row ->
            if (row.kind == AiWorkQueuePolicy.Kind.ATTENTION && row.canDismissAttention && row.attentionKey in dismissed)
                row.copy(kind = AiWorkQueuePolicy.Kind.HISTORY, attentionDismissed = true)
            else row
        }
        return AiWorkQueuePolicy.visible(projected, { it.kind }, { it.createdAt }, { it.expiresAt })
    }

    /** Acknowledge the notification only; never resolve, retry, cancel or delete a receipt. */
    fun dismissReceiptAttention(keys: Set<String>) {
        val current = receipts
        val eligible = current.filter { it.kind == AiWorkQueuePolicy.Kind.ATTENTION && it.canDismissAttention }
            .mapTo(mutableSetOf()) { it.attentionKey }
        val selected = keys.intersect(eligible)
        if (selected.isEmpty()) return
        val retained = receiptRows().mapTo(mutableSetOf()) { it.attentionKey }
        settings.saveDismissedReceiptAttention(settings.dismissedReceiptAttention().intersect(retained) + selected)
        changed()
    }

    fun restoreReceiptAttention(key: String) {
        if (receipts.none { it.attentionKey == key && it.attentionDismissed }) return
        settings.saveDismissedReceiptAttention(settings.dismissedReceiptAttention() - key)
        changed()
    }
    // The same queue feeds the phone UI and explicit spoken/text work-status
    // questions. Only fixed labels and state words, never arguments or results.
    fun workStatus(): String {
        val pending = reviews
        val rows = receipts
        val active = rows.filter { it.kind == AiWorkQueuePolicy.Kind.ACTIVE }
        val attention = rows.filter { it.kind == AiWorkQueuePolicy.Kind.ATTENTION }
        val latest = rows.firstOrNull { it.kind == AiWorkQueuePolicy.Kind.HISTORY }
        val recent = (pending.map { SelectedToolApproval.label(it.name) + " · 승인 대기" } +
            active.map { SelectedToolApproval.label(it.name) + " · " + it.status } +
            attention.map { SelectedToolApproval.label(it.name) + " · " + it.status }).take(3)
        return AiWorkQueuePolicy.statusText(pending.size, active.size, attention.size, recent,
            latest?.let { SelectedToolApproval.label(it.name) + " · " + it.status },
            remoteSummary = taskReceipts.pickleStatusSummary())
    }
    // Lookup only the exact admitted operation IDs. Never substitute the
    // globally newest receipt or recover a mutation from the summary.
    fun selectedTurnStatus(turnId: String? = null): String? {
        val current = if (turnId == null) selectedTurns.latest() else selectedTurns.find(turnId)
        val turn = current ?: selectedTurnCheckpoint.restore(turnId) { op ->
            taskReceipts.selectedTurnReference(op.id, op.name) == op.receiptKey
        } ?: return null
        if (turn.restored) return SelectedTurnWork.summary(turn) { id ->
            val op = turn.operations.single { it.id == id }
            if (taskReceipts.selectedTurnReference(id, op.name) != op.receiptKey) null
            else taskReceipts.row(id)?.takeIf { it.name == op.name }?.let(::durableReceiptStatus)
        }
        val visible = receipts.associateBy { it.id }
        val pending = reviews.mapTo(mutableSetOf()) { it.id }
        return SelectedTurnWork.summary(turn) { id ->
            when {
                id in pending -> "승인 대기"
                visible[id] != null -> visible[id]?.status
                tasks[id]?.let { it.state == "running" && it.phase == SelectedWorkAuthority.AWAITING_APPROVAL } == true ->
                    "승인 유효성 확인 필요"
                else -> taskReceipts.row(id)?.let(::durableReceiptStatus) ?: tasks[id]?.let { task ->
                    when (task.phase) {
                        "returned" -> "조회 응답 반환"
                        "failed" -> "실패"
                        "not_executed" -> "미실행"
                        "outcome_unknown" -> "결과 미확인"
                        "executing" -> "실행 중"
                        else -> null
                    }
                }
            }
        }
    }

    private fun durableReceiptStatus(row: ToolTaskReceipts.Row): String =
        if (row.name == "native_navigation_start" && row.screen == TaskReceiptBook.Screen.COMPLETED)
            "요청 반환 · 현재 길 안내 상태 별도 확인"
        else if (row.delivery == TaskReceiptBook.Delivery.FAILED) "전송 안 됨"
        else if (row.verification == TaskReceiptBook.Verification.FAILED) "효과 실패"
        else if (row.screen == TaskReceiptBook.Screen.COMPLETED && row.pickleStatus != null)
            checkNotNull(row.pickleStatus)
        else if (row.verification == TaskReceiptBook.Verification.UNKNOWN) "효과 미확인"
        else statusOf(row.screen)

    private fun canCancelRemaining(task: Task): Boolean =
        AiWorkQueuePolicy.canCancel(task.approval ||
            (task.receiptId != null && CompanionTools.mutates(task.name)),
            task.state == "running", task.phase == "executing")

    private fun statusOf(screen: TaskReceiptBook.Screen) = when (screen) {
        TaskReceiptBook.Screen.SUBMITTED -> "접수"
        TaskReceiptBook.Screen.WORKING -> "실행 중"
        TaskReceiptBook.Screen.NEEDS_INPUT -> "확인 필요"
        TaskReceiptBook.Screen.APPROVAL_REQUIRED -> "승인 대기"
        TaskReceiptBook.Screen.CONFIRMED_EFFECT -> "효과 확인"
        TaskReceiptBook.Screen.COMPLETED -> "완료 · 효과 미확인"
        TaskReceiptBook.Screen.FAILED -> "실패"
        TaskReceiptBook.Screen.CANCELED -> "취소 · 미실행"
        TaskReceiptBook.Screen.OUTCOME_UNKNOWN -> "결과 미확인"
    }
    private fun end(task: Task, reason: String) {
        if (task.state != "running") return
        val executing = task.phase == "executing" && (task.name != PcDelegation.TASK || task.pcSubmittedAt != null)
        val pcChecking = task.name == PcDelegation.TASK && task.phase == "executing" && task.pcSubmittedAt == null
        task.cancelled = true; task.state = "cancelled"
        task.phase = if (executing) "outcome_unknown" else "not_executed"
        task.error = reason + if (executing && task.name == PcDelegation.TASK)
            " · PC 작업이 계속될 수 있습니다. PC 실행기에서 현재 상태를 확인하세요."
            else if (executing) " · 이미 실행된 변경은 취소되지 않을 수 있습니다. 재조회하세요." else " · 실행하지 않았습니다."
        if (executing && task.name == RemoteMcpWorkspace.TASK) remoteMcp.cancel(task.args.optString("request_id"))
        if (pcChecking) stopPc(task.args.optString("request_id"))
        task.receiptId?.let { taskReceipts.ended(it, executed = executing) }
        changed()
        task.completion?.invoke(Result.failure(IllegalStateException(task.error ?: "업무 요청 취소")))
    }
    fun cancelReviewExecution(id: String) {
        val task = tasks[id] ?: throw IllegalStateException(expiredReviewMessage(id))
        expire(task)
        check(canCancelRemaining(task)) {
            "현재 취소할 수 있는 실행 중 작업이 아닙니다. 작업 결과를 확인하세요."
        }
        val stopSubmittedPc = task.name == PcDelegation.TASK && task.pcSubmittedAt != null
        end(task, "사용자가 남은 실행을 취소함")
        if (stopSubmittedPc) stopPc(task.args.optString("request_id"))
    }
    /**
     * B4: an approval is bound to the process it was granted in. When the id only resolves to a
     * receipt, the review is gone and the record is what says so — the durable word is reported,
     * not a generic "no such request".
     */
    private fun expiredReviewMessage(id: String): String =
        if (taskReceipts.row(id) != null) "재시작으로 승인이 만료되었습니다 · 다시 요청하세요"
        else "요청이 없거나 만료되었습니다"
    /**
     * The glasses link changed or was released. One EDITH keeps running on the phone, so only the
     * work whose tool reaches the glasses is ended here ([AgentTaskScope]); phone-only work keeps
     * its own permission gate and reports its own result. A task that already executed is still
     * ended as an unknown outcome and never re-run, exactly as before.
     */
    fun cancelDeviceBound(reason: String) = endMatching(reason, AgentTaskScope.Cause.LINK_LOSS)
    /** Explicit legacy phone stop or Agent endpoint closure: every live task ends, phone-only included. */
    fun cancelOutstanding(reason: String) = endMatching(reason, AgentTaskScope.Cause.ENDPOINT_CLOSED)
    private fun endMatching(reason: String, cause: AgentTaskScope.Cause) {
        tasks.values.toList().filter { AgentTaskScope.cancels(cause, it.name) }.forEach { end(it, reason) }
    }
    private fun expire(task: Task) {
        if (task.state != "running") return
        val age = SystemClock.elapsedRealtime() - task.startedAt
        val withdrawn = SelectedWorkAuthority.withdrawnWithTurn(task.phase, task.ownerAllowed())
        if (withdrawn || !observationCurrent(task) ||
            (task.phase == SelectedWorkAuthority.AWAITING_APPROVAL && age >= reviewMs)) end(task, "요청 시간 만료 또는 취소")
    }
    fun review(id: String, approve: Boolean) {
        val task = tasks[id] ?: throw IllegalStateException(expiredReviewMessage(id))
        expire(task)
        check(task.state == "running" && task.phase == SelectedWorkAuthority.AWAITING_APPROVAL) { "이미 처리되었거나 만료된 요청입니다" }
        if (!approve) { end(task, "사용자가 거절함"); return }
        task.phase = "executing"; changed()
        executeTask(task)
    }
    private fun executeTask(task: Task) {
        // The tool's own permission for this call: its stop and deadline, and the proposing turn
        // only while the call is still a proposal ([SelectedWorkAuthority]).
        val allowed = {
            SelectedWorkAuthority.keepsRunning(task.phase, task.ownerAllowed(), task.cancelled,
                SystemClock.elapsedRealtime() - task.startedAt, taskMs)
        }
        val originalContentTarget = if (ContentReceiptIdentity.type(task.name) != null) contentTarget() else null
        val pickleSubmit = task.name == RemoteMcpWorkspace.TASK && PickleBridgeProtocol.isSubmission(task.args)
        val pickleObserve = task.name == RemoteMcpWorkspace.TASK && PickleBridgeProtocol.isSavedStatus(task.args)
        val pickleRecovery = task.name == RemoteMcpWorkspace.TASK &&
            PickleBridgeProtocol.recoveryStatusReference(task.args) != null
        fun finish(result: Result<JSONObject>) {
            if (task.state != "running") return
            val maySettle = if (task.name == PcDelegation.TASK && task.pcSubmittedAt != null)
                !task.cancelled && observationCurrent(task) else allowed()
            if (!maySettle) { end(task, "요청 시간 만료 또는 취소"); return }
            if (task.name == PcDelegation.TASK && task.pcSubmittedAt == null && result.isFailure) {
                end(task, result.exceptionOrNull()?.message ?: "PC 실행 조건 미확인")
                return
            }
            // A returned tool value is not a committed receipt. If settlement
            // fails, stop this turn without reporting success or running the tool again.
            val settlementError = if (result.isSuccess) {
                if ((pickleSubmit || pickleObserve || pickleRecovery) && task.receiptId == null) "receipt-required"
                else task.receiptId?.let { id ->
                    if (pickleSubmit && !taskReceipts.bindPickleSubmission(id, task.args, result.getOrNull()))
                        "result-reference"
                    else if (pickleObserve && !taskReceipts.bindPickleObservation(id, task.args, result.getOrNull()))
                        "result-reference"
                    else if (pickleRecovery && !taskReceipts.bindPickleRecovery(id, task.args, result.getOrNull()))
                        "result-reference"
                    else {
                        val ref = if (originalContentTarget != null) ToolTaskReceipts.contentReference(
                            id, task.name, originalContentTarget, contentTarget(), result.getOrNull()) else null
                        taskReceipts.completed(id, result.getOrNull(), ref)
                    }
                }
            } else null
            if (settlementError != null) {
                task.state = "failed"; task.phase = "outcome_unknown"; task.result = null
                val message = "실행 영수증 저장 미확인 · 이미 변경되었을 수 있습니다 · 재조회하세요 · 자동 재실행 금지"
                task.error = message
                // Best effort only: if storage still fails, the previously committed
                // RUNNING receipt remains and restart reconciliation must not replay it.
                task.receiptId?.let { taskReceipts.ended(it, executed = true) }
                changed()
                task.completion?.invoke(Result.failure(IllegalStateException(message)))
                return
            }
            task.state = if (result.isSuccess) "completed" else "failed"
            task.result = result.getOrNull(); task.error = result.exceptionOrNull()?.message
            task.phase = if (result.isFailure && (task.approval || task.receiptId != null)) "outcome_unknown" else if (result.isFailure) "failed" else "returned"
            if (result.isFailure) task.receiptId?.let { id ->
                // An approved call that failed may already have reached the device: unknown, not failed.
                if (task.approval || CompanionTools.requiresReview(task.name)) taskReceipts.ended(id, executed = true)
                else taskReceipts.failed(id)
            }
            changed()
            // Only an actual executor failure, after owner/expiry checks, may become
            // model-visible recovery data. Rejection, cancellation and approval failures
            // are handled elsewhere and must remain terminal. HTTP task state stays failed.
            val reported = if (result.isFailure && !task.approval &&
                CompanionTools.allowsReadRecovery(task.name))
                Result.failure(RecoverableToolReadFailure()) else result
            task.completion?.invoke(reported)
        }
        if (!allowed()) { end(task, "요청 시간 만료 또는 취소"); return }
        // The durable receipt decides whether this call may still run: an approval that expired
        // while the phone slept, or a receipt that already finished, stops here.
        if ((pickleSubmit || pickleRecovery) && (task.receiptId == null || !taskReceipts.pickleTrackingReady())) {
            task.phase = "not_executed"
            end(task, "피클 업무 영수증을 저장할 수 없어 실행하지 않습니다.")
            return
        }
        if (pickleObserve && (task.receiptId == null || !taskReceipts.canObservePickle(task.args))) {
            task.phase = "not_executed"
            end(task, "저장된 피클 업무를 확인할 수 없습니다. 기존 ID 또는 복구 도구를 선택하세요.")
            return
        }
        val refused = task.receiptId?.let { taskReceipts.started(it) }
        if (refused != null) { task.phase = "not_executed"; end(task, "승인이 만료되었거나 이미 종료된 요청"); return }
        changed() // Running is observable even when no separate review was needed.
        try {
            if (task.name == RemoteMcpWorkspace.TASK) {
                val proposal = JSONObject(task.args.toString())
                val checkpoint: ((JSONObject) -> Boolean)? =
                    if (pickleObserve && proposal.opt("tool") == PickleBridgeProtocol.WATCH) {
                        val id = checkNotNull(task.receiptId)
                        val save: (JSONObject) -> Boolean = { result ->
                            allowed() && taskReceipts.checkpointPickleObservation(id, proposal, result)
                        }
                        save
                    } else null
                remoteMcp.execute(proposal, allowed, ::finish, checkpoint)
            }
            else if (task.name == PcDelegation.TASK) executePc(JSONObject(task.args.toString()), allowed, {
                // Synchronous WebSocket enqueue evidence, not server acceptance.
                // This callback is main-thread owned and follows the successful send.
                check(task.state == "running" && task.pcSubmittedAt == null)
                task.pcSubmittedAt = SystemClock.elapsedRealtime()
                main.postDelayed({ expire(task) }, pcObservationMs)
                changed()
            }, ::finish)
            else {
                val id = task.receiptId
                val prepare: ContentMutationPrepared? = if (id != null && ContentReceiptIdentity.type(task.name) != null) {
                    { target, row ->
                        check(allowed() && originalContentTarget != null && originalContentTarget == target) {
                            "작업 대상 안경 또는 권한이 변경되었습니다"
                        }
                        taskReceipts.prepareContent(id, task.name, target, row)
                    }
                } else null
                execute(task.name, JSONObject(task.args.toString()), allowed, ::finish, prepare)
            }
        }
        catch (error: Exception) { finish(Result.failure(error)) }
    }
    private fun canonical(value: Any?): String = ToolTaskReceipts.canonical(value)

    private fun submitTool(name: String, args: JSONObject, ownerAllowed: () -> Boolean = { true },
                           completion: ((Result<JSONObject>) -> Unit)? = null,
                           channel: ToolTaskReceipts.Channel = ToolTaskReceipts.Channel.EXTERNAL_AGENT,
                           explicitlyAuthorized: Boolean = false,
                           origin: SelectedTurnWork.Origin? = null): JSONObject {
        check(ownerAllowed()) { "업무 요청 취소" }
        // Do not expand the external Agent's existing exact-memory contract.
        require(name != "memory_reference" || !args.has("matchMode") || channel == ToolTaskReceipts.Channel.SELECTED_MODEL) {
            "외부 Agent는 기존 정확 검색을 사용하세요"
        }
        tasks.values.toList().forEach(::expire)
        tasks.entries.removeAll { it.value.state != "running" && SystemClock.elapsedRealtime() - it.value.startedAt > taskMs }
        val approval = SelectedToolApproval.requiresReview(name,
            selectedModel = channel == ToolTaskReceipts.Channel.SELECTED_MODEL,
            explicitlyAuthorized = explicitlyAuthorized)
        val requestId = args.optString("request_id")
        if (CompanionTools.mutates(name)) require(requestId.isNotBlank()) { "쓰기 작업에는 고정 request_id가 필요합니다" }
        if (requestId.isNotBlank()) {
            require(requestId.length <= 128) { "request_id는 128자 이하여야 합니다" }
            val prior = tasks.values.firstOrNull { it.args.optString("request_id") == requestId }
            if (prior != null) {
                // Live reuse must observe the same channel boundary as the durable receipt.
                check(prior.channel == channel && prior.name == name && canonical(prior.args) == canonical(args)) {
                    "같은 request_id에 다른 작업을 제출할 수 없습니다"
                }
                check(completion == null) { "중복 직접 도구 요청" }
                expire(prior)
                return taskJSON(prior)
            }
        }
        check(tasks.size < 32) { "대기 중인 작업이 너무 많습니다. 잠시 후 다시 시도하세요" }
        if (approval) {
            require(args.toString().length <= 16_384) { "휴대폰에서 검토 가능한 요청 길이를 초과했습니다" }
            check(tasks.values.count { it.state == "running" && it.phase == "awaiting_approval" } < 4) { "승인 대기 요청이 너무 많습니다" }
        }
        // B4/D08: the durable receipt is the authority for "was this exact request already seen",
        // so a retry after a restart answers with what happened instead of acting twice. Only work
        // that can change something, or that the caller gave a stable ID to, is recorded: a plain
        // read is repeatable by definition and would only fill the book.
        val identity = ToolTaskIdentity.of(requestId,
            recorded = requestId.isNotBlank() || CompanionTools.requiresReview(name),
            fresh = UUID.randomUUID().toString())
        val receiptId = identity.receiptId
        // B4: a recorded call is answered under the key it is stored under. The id in this answer
        // is the only handle the caller keeps, so it must be the receipt's own id: after a restart
        // the live map is empty and only that id can find what the receipt says happened.
        if (receiptId != null) {
            val admission = taskReceipts.admit(receiptId, channel, name, args,
                if (approval) System.currentTimeMillis() + reviewMs else null)
            when (admission) {
                is ToolTaskReceipts.Admission.Rejected -> error(admission.message)
                is ToolTaskReceipts.Admission.Existing -> {
                    val answered = receiptJSON(admission.row)
                    // A completion caller must always get an answer: the work is already recorded,
                    // so it is told what happened rather than left waiting.
                    completion?.invoke(Result.success(answered))
                    return answered
                }
                is ToolTaskReceipts.Admission.New -> Unit
            }
        }
        val task = Task(name, JSONObject(args.toString()), approval, channel = channel, id = identity.id,
            ownerAllowed = ownerAllowed, completion = completion, receiptId = receiptId)
        tasks[task.id] = task
        if (channel == ToolTaskReceipts.Channel.SELECTED_MODEL && origin != null) {
            val key = receiptId?.let { taskReceipts.selectedTurnReference(it, name) }
            val turn = selectedTurns.admit(origin, task.id, name, key)
            if (key != null && turn != null) selectedTurnCheckpoint.remember(turn)
        }
        main.postDelayed({ expire(task) }, reviewMs)
        main.postDelayed({ expire(task) }, taskMs)
        if (approval) changed() else executeTask(task)
        return taskJSON(task)
    }
    /** A task that outlived its process answers from its receipt: same fields, no re-execution. */
    private fun receiptJSON(row: ToolTaskReceipts.Row) = JSONObject()
        .put("id", row.id).put("state", row.state).put("phase", row.phase)
        .put("screen", row.screen.name.lowercase()).put("duplicate", true).put("durable", true)
        .put("result", JSONObject.NULL).put("error", row.detail)
    /** Direct model tasks use exactly the same approvals, receipts and device
     * permission gate, without opening the external Agent HTTP listener. */
    fun selectedTool(name: String, args: JSONObject, valid: () -> Boolean,
                     completion: (Result<JSONObject>) -> Unit): () -> Unit {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        var taskId: String? = null // Main-thread owned.
        val allowed = { !cancelled.get() && valid() }
        main.post {
            try {
                check(allowed()) { "업무 요청 취소" }
                val cleanArgs = JSONObject(args.toString())
                val authorized = cleanArgs.remove(SelectedToolApproval.INTERNAL_KEY) == true
                val origin = SelectedTurnWork.Origin.takeFrom(cleanArgs)
                if (name == PcDelegation.TASK) {
                    require(origin != null && cleanArgs.keys().asSequence().toSet() == setOf("text"))
                    check(tasks.values.none { it.name == PcDelegation.TASK && it.state == "running" }) { "기존 PC 위임 작업을 먼저 확인하세요." }
                    val proposal = preparePc(cleanArgs.getString("text"), "pc:" + origin.id)
                    taskId = submitTool(PcDelegation.TASK, proposal, allowed, completion,
                        ToolTaskReceipts.Channel.SELECTED_MODEL, origin = origin).getString("id")
                    return@post
                }
                if (name == RemoteMcpTurn.OFFER) {
                    require(origin != null && cleanArgs.keys().asSequence().toSet() == setOf("transport"))
                    val transport = RemoteMcpTurn.Transport.decode(cleanArgs.opt("transport"))
                    completion(Result.success(remoteMcp.aiOffer(AiModelSelection.direct(settings.read()), origin, transport)))
                    return@post
                }
                if (name == RemoteMcpTurn.CALL) {
                    require(origin != null && cleanArgs.keys().asSequence().toSet() == setOf("offer_id", "tool", "arguments", "transport"))
                    check(tasks.values.none { it.name == RemoteMcpWorkspace.TASK && it.state == "running" }) { "기존 외부 MCP 작업을 먼저 확인하세요." }
                    val transport = RemoteMcpTurn.Transport.decode(cleanArgs.opt("transport"))
                    val proposal = remoteMcp.aiProposal(cleanArgs, AiModelSelection.direct(settings.read()), origin, transport)
                    val owner = { allowed() && remoteMcp.ownsGrant(proposal, AiModelSelection.direct(settings.read())) }
                    taskId = submitTool(RemoteMcpWorkspace.TASK, proposal, owner, completion,
                        ToolTaskReceipts.Channel.SELECTED_MODEL, origin = origin).getString("id")
                    remoteMcp.rememberTask(checkNotNull(taskId))
                    return@post
                }
                // Missing current-position intent is not an external-code review task.
                if (!SelectedToolApproval.canSubmitSelected(name, authorized)) throw SelectedLocationIntentMissing()
                taskId = submitTool(name, cleanArgs, allowed, completion,
                    ToolTaskReceipts.Channel.SELECTED_MODEL, explicitlyAuthorized = authorized,
                    origin = origin).getString("id")
            } catch (error: Exception) { completion(Result.failure(error)) }
        }
        return {
            // The turn that proposed this call will not hear its answer. A call that still waited
            // for the user's review is withdrawn with the turn; work the user already approved
            // keeps its own permission and finishes with a receipt ([SelectedWorkAuthority]).
            cancelled.set(true)
            main.post {
                taskId?.let { id -> tasks[id]?.let { task ->
                    if (SelectedWorkAuthority.proposedByTurn(task.phase)) end(task, "선택 모델 업무 중지")
                } }
            }
            Unit
        }
    }
    private val network = Executors.newFixedThreadPool(3)
    private val slots = java.util.concurrent.Semaphore(8)
    private val clients = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    @Volatile private var socket: ServerSocket? = null
    @Volatile private var token = ""
    var state = AgentServerState(); private set
    // A valid long poll demonstrates a receiver, not an authenticated model account or successful inference.
    // 45 seconds allows the existing 20-second long poll, client backoff, and ordinary scheduling delays.
    private val pollExpiry = Runnable {
        if (state.enabled && state.pollRecent) { state = state.copy(pollRecent = false); changed() }
    }
    private fun noteReceiverPoll(owner: ServerSocket, authorized: String?) {
        main.post {
            if (socket !== owner || owner.isClosed || authorized != "Bearer $token" || !state.enabled) return@post
            main.removeCallbacks(pollExpiry)
            main.postDelayed(pollExpiry, 45_000L)
            if (!state.pollRecent) { state = state.copy(pollSeen = true, pollRecent = true); changed() }
        }
    }
    fun hasOutstanding(): Boolean = tasks.values.any { it.state == "running" }
    // The listener instance is an opaque identity, not the remote Agent account.
    fun memoryReceiverIdentity(): Any? = socket?.takeUnless { it.isClosed }
    fun tokenForUser(): String = token
    fun start() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (socket != null) return
        val config = settings.editStored { current ->
            check(AiModelSelection.legacy(current)) { "현재 모델은 직접 연결 방식입니다" }
            if (current.optString("localAgentToken").isBlank())
                current.put("localAgentToken", Base64.encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) },
                    Base64.NO_WRAP or Base64.URL_SAFE))
        }
        token = config.getString("localAgentToken")
        val port = config.optInt("localAgentPort", 8766)
        val server = try {
            require(port in 1024..65535) { "로컬 포트 범위 오류" }
            ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"))
        } catch (error: Exception) {
            token = ""
            state = AgentServerState(notice = "AI 연결 포트 $port 사용 불가 · 기존 연결 앱을 확인하세요", failure = EndpointFailure.BIND_FAILED)
            changed()
            throw error
        }
        try {
            settings.editStored { current ->
                check(AiModelSelection.legacy(current) && current.optString("localAgentToken") == token &&
                    current.optInt("localAgentPort", 8766) == port) { "AI 연결 설정이 변경되었습니다 · 다시 연결하세요" }
                current.put("localAgentEnabled", true)
            }
        } catch (error: Exception) {
            server.close(); token = ""
            state = AgentServerState(notice = "AI 연결 설정 저장 실패", failure = EndpointFailure.SETTINGS_FAILED); changed()
            throw error
        }
        socket = server
        state = AgentServerState(true, server.localPort, "로컬에서만 수신 · 요청에는 전용 Bearer 토큰 필요"); changed()
        network.execute {
            try { while (!server.isClosed) { val client = server.accept(); if (!slots.tryAcquire()) client.close() else {
                clients.add(client); network.execute { try { handle(client, server) } finally { clients.remove(client); client.close(); slots.release() } }
            } } }
            catch (_: java.io.IOException) {
                if (!server.isClosed) main.post {
                    // A retired acceptor cannot stop its replacement.
                    if (socket === server && !server.isClosed) {
                        state = state.copy(notice = "Agent 엔드포인트 중단", failure = EndpointFailure.LISTENER_FAILED)
                        changed()
                        stop(failure = EndpointFailure.LISTENER_FAILED)
                    }
                }
            }
        }
    }
    fun stop(persistSetting: Boolean = true, failure: EndpointFailure? = null) {
        if (persistSetting) settings.editStored { it.put("localAgentEnabled", false) }
        socket?.close(); socket = null; token = ""
        main.removeCallbacks(pollExpiry)
        clients.forEach { it.close() }; clients.clear()
        cancelOutstanding("Agent 연결 종료 또는 토큰 변경"); tasks.clear()
        remoteMcp.disconnectAll()
        state = if (failure == null) AgentServerState() else AgentServerState(notice = "Agent 엔드포인트 중단", failure = failure)
        changed()
    }
    fun rotate() { stop(); settings.editStored { it.remove("localAgentToken") }; start() }
    private fun handle(client: Socket, owner: ServerSocket) = client.use { connection ->
        connection.soTimeout = 5_000
        var code = 200
        // The receipt whose finished answer this response carries, if any. It is marked delivered
        // only once the bytes were written: a GET that built a body the caller never received, or a
        // readback of a task that has not finished, is not a delivery.
        var handedOver: String? = null
        var authorizeHarnessHandoff: ((JSONObject) -> Boolean)? = null
        val response: JSONObject = try {
            val input = BufferedInputStream(connection.getInputStream())
            fun line(): String {
                val out = java.io.ByteArrayOutputStream()
                while (true) { val b = input.read(); require(b >= 0) { "HTTP 헤더가 끝나지 않음" }; if (b == 10) break; out.write(b); require(out.size() <= 8192) }
                return out.toString(Charsets.US_ASCII.name()).trimEnd('\r')
            }
            val request = line().split(' '); require(request.size == 3)
            val headers = mutableMapOf<String, String>(); var headerBytes = 0
            while (true) { val value = line(); headerBytes += value.length; require(headerBytes <= 16384); if (value.isEmpty()) break
                require(value.contains(':')); headers[value.substringBefore(':').lowercase()] = value.substringAfter(':').trim() }
            if (socket !== owner || owner.isClosed || token.isEmpty() || headers["authorization"] != "Bearer $token") { code = 401; JSONObject().put("error", "Bearer 토큰이 유효하지 않음") }
            else if (headers.containsKey("origin")) { code = 403; JSONObject().put("error", "웹 페이지의 교차 출처 호출은 허용하지 않음") }
            else {
                require(!headers.containsKey("transfer-encoding")) { "다음을 사용하세요: Content-Length" }
                val length = headers["content-length"]?.toInt() ?: 0; require(length in 0..262144)
                val bytes = input.readNBytes(length); require(bytes.size == length)
                val body = if (bytes.isEmpty()) JSONObject() else JSONObject(bytes.toString(Charsets.UTF_8))
                val authorized = headers["authorization"]
                if (request[0] == "GET" && request[1] == "/v1/harness/next") {
                    noteReceiverPoll(owner, authorized)
                    val relay = harness()
                    val stillAuthorized = { socket === owner && !owner.isClosed && authorized == "Bearer $token" }
                    authorizeHarnessHandoff = { payload -> relay.authorizeHandoff(payload, stillAuthorized) }
                    relay.next(memoryFenceClient = headers["x-openrayneo-memory-fence"] == "1", authorized = stillAuthorized)
                } else mainResult {
                    check(socket === owner && !owner.isClosed && authorized == "Bearer $token") { "Agent 엔드포인트가 닫혔거나 토큰이 변경됨" }
                    tasks.values.toList().forEach(::expire)
                    tasks.entries.removeAll { it.value.state != "running" && SystemClock.elapsedRealtime() - it.value.startedAt > taskMs }
                    val path = request[1]
                    when {
                        path.substringBefore('?').startsWith("/v1/records") || path.startsWith("/v1/conversations/") || path.startsWith("/v1/conversations?") ->
                            recordAPI(request[0], path, body) ?: JSONObject().put("error", "해당 기록 엔드포인트가 없음").also { code = 404 }
                        path == "/v1/mcp" -> {
                            // Same explicitly enabled loopback listener, Bearer, Origin rejection,
                            // and main-thread task approval/receipt path as the existing Agent API.
                            val reply = LocalMcpTools.handle(request[0], headers["mcp-protocol-version"], body,
                                submit = { name, args -> submitTool(name, args) },
                                lookup = { id ->
                                    val live = tasks[id]
                                    if (live != null) {
                                        check(live.name !in setOf(RemoteMcpWorkspace.TASK, PcDelegation.TASK)) { "작업이 없거나 만료됨" }
                                        if (live.state == "completed" || live.state == "failed") handedOver = live.receiptId
                                        taskJSON(live)
                                    } else {
                                        val row = taskReceipts.row(id)?.takeIf { it.name !in setOf(RemoteMcpWorkspace.TASK, PcDelegation.TASK) } ?: error("작업이 없거나 만료됨")
                                        if (row.state in ANSWERED_STATES) handedOver = id
                                        receiptJSON(row)
                                    }
                                })
                            code = reply.status
                            reply.body ?: JSONObject()
                        }
                        request[0] == "GET" && path == "/v1/status" -> status()
                        request[0] == "GET" && path == "/v1/tools" -> JSONObject().put("tools", CompanionTools.definitions())
                        request[0] == "GET" && path == "/v1/conversations" -> JSONObject().put("items", records())
                        request[0] == "GET" && path == "/v1/harness/requests" -> JSONObject().put("items", harness().list())
                        request[0] == "GET" && path == "/v1/tasks" -> JSONObject().put("items", JSONArray(
                            tasks.values.filter { it.name !in setOf(RemoteMcpWorkspace.TASK, PcDelegation.TASK) }.map { taskJSON(it).put("createdAt", it.createdAt) } +
                                taskReceipts.rows().filter { row -> row.name !in setOf(RemoteMcpWorkspace.TASK, PcDelegation.TASK) &&
                                    tasks.values.none { it.id == row.id || it.receiptId == row.id } }
                                    .map { receiptJSON(it).put("createdAt", it.createdAt) }))
                        request[0] == "GET" && path.startsWith("/v1/harness/requests/") -> harness().status(path.substringAfterLast('/'))
                        request[0] == "POST" && path.startsWith("/v1/harness/requests/") -> harness().update(path.substringAfterLast('/'), body)
                        request[0] == "GET" && path.startsWith("/v1/tasks/") -> {
                            val id = path.substringAfterLast('/')
                            val live = tasks[id]
                            if (live != null) {
                                check(live.name !in setOf(RemoteMcpWorkspace.TASK, PcDelegation.TASK)) { "작업이 없거나 만료됨" }
                                // Only a finished task's answer is what the caller came for. A readback
                                // of a running task says nothing about delivery, so it is not marked.
                                if (live.state == "completed" || live.state == "failed") handedOver = live.receiptId
                                taskJSON(live)
                            } else {
                                val row = taskReceipts.row(id)?.takeIf { it.name !in setOf(RemoteMcpWorkspace.TASK, PcDelegation.TASK) } ?: error("작업이 없거나 만료됨")
                                if (row.state in ANSWERED_STATES) handedOver = id
                                receiptJSON(row)
                            }
                        }
                        request[0] == "POST" && path.startsWith("/v1/tasks/") && path.endsWith("/cancel") -> {
                            val id = path.removeSuffix("/cancel").substringAfterLast('/')
                            val task = tasks[id]
                            if (task != null) {
                                check(task.name !in setOf(RemoteMcpWorkspace.TASK, PcDelegation.TASK)) { "작업이 없거나 만료됨" }
                                end(task, "요청 취소"); taskJSON(task)
                            } else receiptJSON(checkNotNull(taskReceipts.row(id)?.takeIf { it.name !in setOf(RemoteMcpWorkspace.TASK, PcDelegation.TASK) }) { "작업이 없거나 만료됨" })
                        }
                        request[0] == "POST" && path == "/v1/tools/call" -> {
                            val name = body.getString("name"); val args = body.optJSONObject("arguments") ?: JSONObject()
                            require((0 until CompanionTools.definitions().length()).any { CompanionTools.definitions().getJSONObject(it).getJSONObject("function").getString("name") == name }) { "알 수 없는 도구" }
                            submitTool(name, args)
                        }
                        else -> { code = 404; JSONObject().put("error", "해당 API 엔드포인트가 없음") }
                    }
                }
            }
        } catch (error: Exception) { code = 400; JSONObject().put("error", error.message ?: "요청이 완료되지 않음") }
        var bytes = if (code == 202) byteArrayOf() else response.toString().toByteArray(Charsets.UTF_8)
        try { connection.getOutputStream().apply {
            val admitted = authorizeHarnessHandoff?.invoke(response) != false
            if (!admitted) bytes = JSONObject().put("request", JSONObject.NULL).toString().toByteArray(Charsets.UTF_8)
            val reason = when (code) { 200 -> "OK"; 202 -> "Accepted"; 405 -> "Method Not Allowed"; else -> "Error" }
            val allow = if (code == 405) "Allow: POST\r\n" else ""
            write("HTTP/1.1 $code $reason\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n${allow}\r\n".toByteArray(Charsets.US_ASCII))
            // Header has no private data. Close without a body if revoked.
            if (admitted && authorizeHarnessHandoff?.invoke(response) == false) return@use
            write(bytes); flush()
            // The answer left the app: the delivery axis can now say the caller has it.
            handedOver?.let { taskReceipts.noteDelivered(it) }
        } } catch (_: java.io.IOException) { /* Client closed its own request: nothing was delivered. */ }
    }
    private fun mainResult(action: () -> JSONObject): JSONObject {
        val latch = CountDownLatch(1); var result: Result<JSONObject>? = null
        val deadline = SystemClock.elapsedRealtime() + 5_000
        main.post {
            result = runCatching {
                check(SystemClock.elapsedRealtime() < deadline) { "HTTP 요청 대기 시간 만료 · 실행하지 않음" }
                action()
            }; latch.countDown()
        }
        check(latch.await(5, TimeUnit.SECONDS)) { "메인 서비스 응답 시간 초과 · 실행 결과 미확인" }; return checkNotNull(result).getOrThrow()
    }
    private fun taskJSON(task: Task) = JSONObject().put("id", task.id).put("state", task.state)
        .put("phase", task.phase).put("result", task.result).put("error", task.error)
        .apply { if (task.phase == SelectedWorkAuthority.AWAITING_APPROVAL) put("approvalRequired", true).put("approvalExpiresAt", task.createdAt + reviewMs) }
    fun close() { stop(false); remoteMcp.close(); network.shutdownNow() }

    private companion object {
        /** The four states in which a receipt is an answer to the caller rather than an interim note. */
        val ANSWERED_STATES = setOf("completed", "failed", "outcome_unknown", "cancelled")
    }
}
