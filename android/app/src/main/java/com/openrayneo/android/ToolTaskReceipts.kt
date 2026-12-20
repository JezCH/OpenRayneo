// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/**
 * B4 / D08 wire: the phone's tool runner is the one place where a repeated request becomes a
 * repeated effect, so this is where the durable receipt book earns its keep.
 *
 * A tool call arrives, may wait for the user's approval, runs on the device and answers. Any step
 * can be cut short by a process death, and the caller's retry must not run the work again. The
 * rules here, in order of what they protect:
 *
 *  - The same request ID with the same arguments is admitted once and answered from the receipt
 *    afterwards, even after a restart ([Admission.Existing]).
 *  - The same request ID with different arguments is refused; the recorded task is never
 *    overwritten and never re-executed.
 *  - An approval is bound to the request it was granted for and to an expiry; a task that waited
 *    through a restart lost its approval and is recorded as cancelled, not resumed.
 *  - What was running when the process died becomes [TaskReceiptBook.Execution.OUTCOME_UNKNOWN]:
 *    it may have changed the device, so it is reported as unknown and re-queried, never re-run.
 *  - Only the receipt's own vocabulary reaches a screen; the three axes never do.
 *
 * Nothing private is stored: the arguments are a SHA-256 digest, the result is the tool's own
 * readback flags collapsed into the verification axis, and the tool name (fixed app code) is the
 * only human-readable part of a receipt.
 */
internal class ToolTaskReceipts(
    private val book: TaskReceiptBook,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    /** Who asked for the tool: the external agent endpoint, or the selected model on the phone. */
    enum class Channel(val prefix: String) {
        EXTERNAL_AGENT("agent"),
        SELECTED_MODEL("model")
    }

    /** Fixed local report: no remote text, task ID or fingerprint enters the common queue. */
    data class PickleReport(val status: PickleBridgeProtocol.ReportedStatus, val latest: Boolean,
                            val settled: Boolean) {
        val label: String get() = if (settled) "피클 서버 보고 · ${status.label}"
            else "피클 중간 조회 기록 · ${status.label}"
        val detail: String get() {
            val evidence = if (settled) "실제 업무 효과는 별도 확인 · 외부 도구 화면에서 조회"
                else "마지막 저장 관측 · 추적 전체 결과와 실제 업무 효과는 미확인"
            return if (status == PickleBridgeProtocol.ReportedStatus.FAILED)
                "$evidence · 답변에서 실패 사유 또는 사용자 확인 요청을 확인하세요 · 자동 재접수하지 않습니다"
            else evidence
        }
        val needsAttention: Boolean get() = latest && status !in setOf(
            PickleBridgeProtocol.ReportedStatus.PENDING, PickleBridgeProtocol.ReportedStatus.RUNNING)
    }

    /** One line for the phone's receipt list, whether it comes from a live task or from a file. */
    data class Row(
        val id: String,
        val name: String,
        val screen: TaskReceiptBook.Screen,
        val createdAt: Long,
        val updatedAt: Long,
        val delivery: TaskReceiptBook.Delivery = TaskReceiptBook.Delivery.PENDING,
        val verification: TaskReceiptBook.Verification = TaskReceiptBook.Verification.NOT_CHECKED,
        /** When this row leaves the receipt list ([TaskReceiptBook.RETENTION_MS] after it ended). */
        val expiresAt: Long = 0L,
        /** Fixed wording for [expiresAt], or empty when the row has no end to state. */
        val retention: String = "",
        val pcTurnBound: Boolean = false,
        val contentResultRef: String? = null,
        val pickleReport: PickleReport? = null,
        val hasLaterPickleObservation: Boolean = false,
        val pickleSubmissionAccepted: Boolean = false
    ) {
        // A completed local submit receipt only proves that the task was accepted by the bridge.
        // Both the live and restored work surfaces must keep that distinct from the remote outcome.
        val pickleStatus: String? get() = pickleReport?.label ?: when {
            screen != TaskReceiptBook.Screen.COMPLETED || !pickleSubmissionAccepted -> null
            hasLaterPickleObservation -> "피클 접수 기록 · 이후 조회 있음"
            else -> "피클 작업함 접수 · 실행 완료 아님"
        }
        val pickleDetail: String? get() = pickleReport?.detail ?: when {
            screen != TaskReceiptBook.Screen.COMPLETED || !pickleSubmissionAccepted -> null
            hasLaterPickleObservation -> "이후 업무 상태는 조회 기록에서 확인 · 실제 효과 별도 확인"
            else -> "저장된 피클 업무의 상태를 조회하세요 · 실제 효과 미확인 · 자동 재접수하지 않습니다"
        }
        val needsAttention: Boolean get() = verification == TaskReceiptBook.Verification.UNKNOWN ||
            verification == TaskReceiptBook.Verification.FAILED || delivery == TaskReceiptBook.Delivery.FAILED

        /** Only settled reads can leave attention in favor of the latest report.
         * Unresolved execution, failed verification or delivery retain the existing policy. */
        fun queueAttention(default: Boolean): Boolean {
            if (screen != TaskReceiptBook.Screen.COMPLETED ||
                verification == TaskReceiptBook.Verification.FAILED ||
                delivery == TaskReceiptBook.Delivery.FAILED) return default
            return pickleReport?.needsAttention ?: if (hasLaterPickleObservation) false else default
        }

        /**
         * Fixed guidance per screen word: never a copied server message.
         *
         * The two words that tell the user to re-read the device are the ones no in-app action
         * retires, so each of them also states when the row will be gone.
         */
        val detail: String get() = when (screen) {
            TaskReceiptBook.Screen.OUTCOME_UNKNOWN ->
                join("이미 실행된 변경이 있을 수 있습니다 · 재조회하세요 · 자동으로 다시 실행하지 않습니다", retention)
            TaskReceiptBook.Screen.CANCELED -> "실행하지 않았습니다"
            TaskReceiptBook.Screen.APPROVAL_REQUIRED -> "승인을 기다리고 있습니다"
            TaskReceiptBook.Screen.FAILED -> "실패했습니다 · 기기 상태를 다시 확인하세요"
            TaskReceiptBook.Screen.NEEDS_INPUT -> "사용자 확인이나 할당량을 기다리고 있습니다"
            // A call can succeed and still never reach the device (a refused notification).
            else -> when {
                delivery == TaskReceiptBook.Delivery.FAILED -> "기기로 전송되지 않았습니다"
                pickleSubmissionAccepted && pickleDetail != null -> join(checkNotNull(pickleDetail), retention)
                verification == TaskReceiptBook.Verification.UNKNOWN ->
                    join("효과가 확인되지 않았습니다 · 재조회하세요 · 자동으로 다시 실행하지 않습니다", retention)
                else -> ""
            }
        }
        private fun join(line: String, extra: String) = if (extra.isBlank()) line else "$line · $extra"

        /** The state word the existing HTTP task API has always used, kept for its callers. */
        val state: String get() = when (screen) {
            TaskReceiptBook.Screen.COMPLETED, TaskReceiptBook.Screen.CONFIRMED_EFFECT -> "completed"
            TaskReceiptBook.Screen.FAILED -> "failed"
            TaskReceiptBook.Screen.CANCELED -> "cancelled"
            TaskReceiptBook.Screen.OUTCOME_UNKNOWN -> "outcome_unknown"
            TaskReceiptBook.Screen.SUBMITTED -> "queued"
            else -> "running"
        }

        val phase: String get() = when (screen) {
            TaskReceiptBook.Screen.COMPLETED, TaskReceiptBook.Screen.CONFIRMED_EFFECT -> "returned"
            TaskReceiptBook.Screen.FAILED -> "failed"
            TaskReceiptBook.Screen.CANCELED -> "not_executed"
            TaskReceiptBook.Screen.OUTCOME_UNKNOWN -> "outcome_unknown"
            TaskReceiptBook.Screen.APPROVAL_REQUIRED -> "awaiting_approval"
            else -> "executing"
        }
    }

    sealed class Admission {
        /** First time this exact request is seen: the caller may execute it once. */
        data class New(val id: String) : Admission()

        /** Already recorded: answer from the receipt, never execute again. */
        data class Existing(val row: Row) : Admission()

        /** Do not execute, do not overwrite. [code] is fixed; [message] is safe to show. */
        data class Rejected(val code: String, val message: String) : Admission()
    }

    /**
     * Records the intent to run [name] with [args] under [id], or reports that this exact request
     * already has a receipt. [approvalExpiresAt] is the moment the phone's review window closes.
     */
    fun admit(id: String, channel: Channel, name: String, args: JSONObject,
              approvalExpiresAt: Long?): Admission {
        val context = channel.prefix + ":" + name
        val fingerprint = TaskReceiptBook.fingerprint(name, canonical(args))
        val approval = approvalExpiresAt?.let { TaskReceiptBook.Approval(name, fingerprint, it) }
        return when (val admission = book.open(id, context, EXECUTOR, fingerprint, approval)) {
            is TaskReceiptBook.Admission.New -> Admission.New(admission.receipt.taskId)
            is TaskReceiptBook.Admission.Existing -> Admission.Existing(row(admission.receipt))
            is TaskReceiptBook.Admission.Rejected -> Admission.Rejected(admission.code, admission.message)
        }
    }

    /**
     * Moves the task to running. Returns a fixed code when it must not run at all (an approval
     * that expired while the phone slept, or a receipt that already finished), else null.
     */
    fun started(id: String): String? {
        // Only a recorded task reaches this gate; an unrecorded read bypasses it in the caller.
        // Missing durable evidence cannot authorize an effect.
        val current = book.receipt(id) ?: return "unknown-task"
        if (current.execution == TaskReceiptBook.Execution.RUNNING) return null
        return book.transition(id, execution = TaskReceiptBook.Execution.RUNNING)
    }

    // The existing receipt contains only an opaque fingerprint, not a PC prompt,
    // reply, credential, endpoint or raw thread/turn identifier.
    fun bindPcTurn(id: String, reference: String): Boolean {
        val current = book.receipt(id) ?: return false
        return current.contextId == "model:" + PcDelegation.TASK && book.bindResultRef(id, reference)
    }
    fun hasCompletedPcTurn(reference: String): Boolean = book.receipts().filter {
        it.contextId == "model:" + PcDelegation.TASK && it.resultRef == reference
    }.singleOrNull()?.execution == TaskReceiptBook.Execution.COMPLETED

    fun recoverPcTurn(reference: String, status: String): String? {
        if (status !in setOf("completed", "failed", "interrupted")) return null
        val current = book.receipts().filter { it.contextId == "model:" + PcDelegation.TASK && it.resultRef == reference }
            .singleOrNull() ?: return null
        if (current.execution != TaskReceiptBook.Execution.OUTCOME_UNKNOWN) return null
        return current.taskId.takeIf { book.resolveOutcomeUnknown(it, status == "completed", reference) }
    }

    // Invoked only by the local executor immediately before a new mutation, not by model arguments.
    fun prepareContent(id: String, name: String, target: ContentReceiptIdentity.Target, row: JSONObject) {
        val item = contentItem(row) ?: return
        val reference = ContentReceiptIdentity.prepare(id, name, target, item) ?: return
        check(book.bindContentIntent(id, name, reference)) { "작업의 대상 참조를 저장하지 못했습니다. 변경을 전송하지 않습니다." }
    }

    data class TrackedPickle(val reference: PickleBridgeProtocol.TaskReference, val createdAt: Long,
        val lastReported: PickleBridgeProtocol.ReportedStatus? = null, val reportedAt: Long? = null,
        val observationUnsettled: Boolean = false)

    fun pickleTrackingReady(): Boolean = book.durable && !book.broken

    // Bind the verified submit response to the exact local admitted request before settlement.
    // The existing book keeps this reference across a crash between binding and completion.
    fun bindPickleSubmission(id: String, proposal: JSONObject, result: JSONObject?): Boolean {
        if (!pickleTrackingReady()) return false
        val current = book.receipt(id) ?: return false
        if (current.executor != EXECUTOR ||
            current.contextId !in setOf("agent:" + RemoteMcpWorkspace.TASK, "model:" + RemoteMcpWorkspace.TASK) ||
            current.execution != TaskReceiptBook.Execution.RUNNING ||
            current.fingerprint != TaskReceiptBook.fingerprint(RemoteMcpWorkspace.TASK, canonical(proposal))) return false
        val reference = PickleBridgeProtocol.submittedReference(proposal, result) ?: return false
        return book.bindResultRef(id, reference.encoded)
    }

    private fun isRemoteReceipt(receipt: TaskReceiptBook.Receipt): Boolean =
        receipt.executor == EXECUTOR &&
            receipt.contextId in setOf("agent:" + RemoteMcpWorkspace.TASK, "model:" + RemoteMcpWorkspace.TASK)

    // Only a retained submit identity or a completed exact-task observation can
    // authorize the next explicitly reviewed read. A miss cannot establish identity.
    private fun trackingReference(receipt: TaskReceiptBook.Receipt): PickleBridgeProtocol.TaskReference? {
        if (!isRemoteReceipt(receipt) ||
            receipt.execution !in setOf(TaskReceiptBook.Execution.COMPLETED, TaskReceiptBook.Execution.OUTCOME_UNKNOWN)) return null
        PickleBridgeProtocol.parseReference(receipt.resultRef)?.let { return it }
        if (receipt.execution != TaskReceiptBook.Execution.COMPLETED) return null
        return PickleBridgeProtocol.parseObservation(receipt.resultRef)
            ?.takeUnless { it.status == PickleBridgeProtocol.ReportedStatus.NOT_FOUND }?.reference
    }

    fun canObservePickle(proposal: JSONObject): Boolean {
        if (!pickleTrackingReady()) return false
        val reference = PickleBridgeProtocol.savedStatusReference(proposal) ?: return false
        return book.receipts().any { trackingReference(it) == reference }
    }

    fun bindPickleRecovery(id: String, proposal: JSONObject, result: JSONObject?): Boolean {
        if (!pickleTrackingReady() || PickleBridgeProtocol.recoveryStatusReference(proposal) == null) return false
        val current = book.receipt(id) ?: return false
        if (!isRemoteReceipt(current) || current.execution != TaskReceiptBook.Execution.RUNNING ||
            current.approval == null ||
            current.fingerprint != TaskReceiptBook.fingerprint(RemoteMcpWorkspace.TASK, canonical(proposal))) return false
        val observation = PickleBridgeProtocol.observedStatus(proposal, result) ?: return false
        // Return a validated miss normally, but never create a tracking identity from it.
        if (observation.status == PickleBridgeProtocol.ReportedStatus.NOT_FOUND) return current.resultRef == null
        return book.bindResultRef(id, observation.encoded)
    }

    private fun runningPickleObservation(id: String, proposal: JSONObject): TaskReceiptBook.Receipt? {
        if (!canObservePickle(proposal)) return null
        val current = book.receipt(id) ?: return null
        return current.takeIf { isRemoteReceipt(it) && it.execution == TaskReceiptBook.Execution.RUNNING &&
            it.fingerprint == TaskReceiptBook.fingerprint(RemoteMcpWorkspace.TASK, canonical(proposal)) }
    }

    // Called by the existing serialized transport worker only after a validated read.
    // The receipt book owns synchronization and atomic persistence; no UI or task map is touched here.
    fun checkpointPickleObservation(id: String, proposal: JSONObject, result: JSONObject): Boolean {
        if (proposal.opt("tool") != PickleBridgeProtocol.WATCH ||
            runningPickleObservation(id, proposal) == null) return false
        val observation = PickleBridgeProtocol.observedStatus(proposal, result) ?: return false
        return book.checkpointPickleObservation(id, observation.copy(observedAt = clock()))
    }

    fun bindPickleObservation(id: String, proposal: JSONObject, result: JSONObject?): Boolean {
        val current = runningPickleObservation(id, proposal) ?: return false
        val observation = PickleBridgeProtocol.observedStatus(proposal, result) ?: return false
        if (proposal.opt("tool") == PickleBridgeProtocol.WATCH) {
            val saved = PickleBridgeProtocol.parseObservation(current.resultRef) ?: return false
            // The final returned report must already have been saved by the same approved watch.
            return saved.observedAt != null && saved.reference == observation.reference && saved.status == observation.status
        }
        return book.bindResultRef(id, observation.encoded)
    }

    private data class StoredPickleObservation(val receiptId: String,
        val observation: PickleBridgeProtocol.Observation, val at: Long, val settled: Boolean)

    private fun storedPickleObservation(row: TaskReceiptBook.Receipt): StoredPickleObservation? {
        if (!isRemoteReceipt(row)) return null
        val observation = PickleBridgeProtocol.parseObservation(row.resultRef) ?: return null
        val settled = row.execution == TaskReceiptBook.Execution.COMPLETED
        if (!settled && (observation.observedAt == null ||
            row.execution !in setOf(TaskReceiptBook.Execution.RUNNING, TaskReceiptBook.Execution.OUTCOME_UNKNOWN))) return null
        val at = observation.observedAt ?: row.finishedAt ?: return null
        return StoredPickleObservation(row.taskId, observation, at, settled)
    }

    // Common queue and remote workspace share the same latest-observation projection.
    // A committed checkpoint proves a read, never the remote task's actual effect.
    private fun latestPickleObservations(rows: List<TaskReceiptBook.Receipt>): Map<String, StoredPickleObservation> {
        if (!pickleTrackingReady()) return emptyMap()
        val observations = linkedMapOf<String, StoredPickleObservation>()
        for (row in rows.asReversed()) {
            val stored = storedPickleObservation(row) ?: continue
            val key = stored.observation.reference.encoded
            val previous = observations[key]
            if (previous == null || stored.at > previous.at) observations[key] = stored
        }
        return observations
    }

    fun trackedPickleTasks(endpoint: String): List<TrackedPickle> {
        if (!pickleTrackingReady() || !PickleBridgeProtocol.matches(endpoint)) return emptyList()
        return trackedPickleTasks(book.receipts(), endpoint)
    }

    private fun trackedPickleTasks(snapshot: List<TaskReceiptBook.Receipt>, endpoint: String?): List<TrackedPickle> {
        val rows = snapshot.filter(::isRemoteReceipt)
        val observations = latestPickleObservations(rows)
        // Prefer the original submit date when it survives. If it does not, the
        // earliest retained matching observation is only a local tracking date.
        val identities = rows.mapNotNull { receipt ->
            val reference = trackingReference(receipt) ?: return@mapNotNull null
            if (endpoint != null && !reference.matchesEndpoint(endpoint)) return@mapNotNull null
            Triple(reference, receipt.createdAt, PickleBridgeProtocol.parseReference(receipt.resultRef) != null)
        }.sortedWith(compareByDescending<Triple<PickleBridgeProtocol.TaskReference, Long, Boolean>> { it.third }
            .thenBy { it.second }).distinctBy { it.first.encoded }
        return identities.sortedByDescending { it.second }.map { (reference, createdAt, _) ->
            val observed = observations[reference.encoded]
            TrackedPickle(reference, createdAt, observed?.observation?.status, observed?.at, observed?.settled == false)
        }
    }

    // Explicit work-status reads include retained submissions across disconnected endpoints.
    // Counts only, derived from the same distinct references as the remote workspace.
    // The result is historical evidence, not a new remote call or a live job count.
    fun pickleStatusSummary(): String? {
        if (!pickleTrackingReady()) return null
        return pickleStatusLine(trackedPickleTasks(book.receipts(), null).map { it.lastReported })
    }

    /** The tool answered; null means the completion and its evidence were committed. */
    fun completed(id: String, result: JSONObject?, contentResultRef: String? = null): String? {
        val current = book.receipt(id) ?: return "unknown-task"
        val verification = if (current.verification == TaskReceiptBook.Verification.NOT_CHECKED)
            verificationOf(result, current.contextId.substringAfter(':')) else null
        val delivery = if (current.delivery == TaskReceiptBook.Delivery.PENDING) deliveryOf(result) else null
        val execution = if (current.contextId == "model:" + PcDelegation.TASK) when (result?.optString("pcStatus")) {
            "completed" -> TaskReceiptBook.Execution.COMPLETED
            "failed", "interrupted" -> TaskReceiptBook.Execution.FAILED
            else -> TaskReceiptBook.Execution.OUTCOME_UNKNOWN
        } else TaskReceiptBook.Execution.COMPLETED
        return book.transition(id, execution = execution, verification = verification, delivery = delivery,
            contentResultRef = contentResultRef.takeUnless { ContentReceiptIdentity.isIntent(current.resultRef) })
    }

    /** The tool answered with an error and nothing was attempted on the device. */
    fun failed(id: String) {
        book.transition(id, execution = TaskReceiptBook.Execution.FAILED)
    }

    /**
     * The task stopped being live. [executed] is true only when the device call had already been
     * handed to the tool: that may have had an effect, so it becomes unknown, not failed.
     */
    fun ended(id: String, executed: Boolean) {
        val current = book.receipt(id) ?: return
        if (current.execution.terminal) return
        book.transition(id, execution = if (executed) TaskReceiptBook.Execution.OUTCOME_UNKNOWN
        else TaskReceiptBook.Execution.CANCELLED)
    }

    /**
     * The answer actually left the app for the caller. Called after the response was written, not
     * while it is being built: a response the client never received, or a state readback of a task
     * that is still running, is not a delivery.
     *
     * A tool that answered was [TaskReceiptBook.Delivery.ACCEPTED] (accepted for delivery to the
     * caller), which is not the same as the caller having it; that state settles here too. A
     * delivery the device refused ([TaskReceiptBook.Delivery.FAILED]) remains refused. Returning
     * that receipt over HTTP is not a successful device delivery; do not erase that evidence.
     */
    fun noteDelivered(id: String): Row? {
        val current = book.receipt(id) ?: return null
        // A live error response may describe a failed completion write while the
        // durable receipt is still RUNNING. It cannot settle that receipt's delivery.
        if ((current.execution.terminal || current.execution == TaskReceiptBook.Execution.OUTCOME_UNKNOWN) &&
            (current.delivery == TaskReceiptBook.Delivery.PENDING ||
                current.delivery == TaskReceiptBook.Delivery.ACCEPTED))
            book.transition(id, delivery = TaskReceiptBook.Delivery.DELIVERED)
        return row(book.receipt(id) ?: current)
    }

    /**
     * Called once, before any new call is admitted. Whatever this process did not finish is
     * closed without being run again: a call that was already executing may have changed the
     * device and is reported unknown; a call that never started never will be.
     */
    fun reconcileAfterRestart(): Int {
        var changed = 0
        for (current in book.receipts()) {
            if (current.execution.terminal) continue
            val next = if (current.execution == TaskReceiptBook.Execution.RUNNING ||
                current.execution == TaskReceiptBook.Execution.LEASED)
                TaskReceiptBook.Execution.OUTCOME_UNKNOWN else TaskReceiptBook.Execution.CANCELLED
            if (book.transition(current.taskId, execution = next) == null) changed++
        }
        return changed
    }

    /** A local readback key for the exact admitted selected-model receipt.
     * No prompt, arguments, results or permission can be recovered from this key. */
    fun selectedTurnReference(id: String, name: String): String? {
        if (!book.durable || book.broken) return null
        val receipt = book.receipt(id) ?: return null
        if (book.broken || receipt.executor != EXECUTOR || receipt.contextId != "model:$name" ||
            TaskReceiptBook.expiresAt(receipt) <= clock()) return null
        return TaskReceiptBook.fingerprint("selected-turn/1", receipt.taskId, receipt.contextId,
            receipt.executor, receipt.fingerprint, receipt.createdAt.toString())
    }

    fun row(id: String): Row? {
        val rows = book.receipts()
        val receipt = rows.firstOrNull { it.taskId == id } ?: return null
        return row(receipt, latestPickleObservations(rows))
    }

    fun rows(limit: Int = 12): List<Row> {
        val rows = book.receipts()
        val observations = latestPickleObservations(rows)
        return rows.sortedByDescending { it.createdAt }.take(limit).map { row(it, observations) }
    }

    private fun row(receipt: TaskReceiptBook.Receipt,
                    observations: Map<String, StoredPickleObservation> = emptyMap()): Row {
        val now = clock()
        val expiresAt = TaskReceiptBook.expiresAt(receipt)
        val stored = if (pickleTrackingReady()) storedPickleObservation(receipt) else null
        val report = stored?.let {
            PickleReport(it.observation.status, observations[it.observation.reference.encoded]?.receiptId == receipt.taskId, it.settled)
        }
        val submitted = if (isRemoteReceipt(receipt)) PickleBridgeProtocol.parseReference(receipt.resultRef) else null
        return Row(
            id = receipt.taskId,
            name = receipt.contextId.substringAfter(':', receipt.contextId),
            screen = book.screen(receipt),
            createdAt = receipt.createdAt,
            updatedAt = receipt.updatedAt,
            delivery = receipt.delivery,
            verification = receipt.verification,
            expiresAt = expiresAt,
            retention = TaskReceiptBook.retentionLine(expiresAt, now),
            pcTurnBound = receipt.contextId == "model:" + PcDelegation.TASK && receipt.resultRef != null,
            contentResultRef = receipt.resultRef.takeIf {
                ContentReceiptIdentity.type(receipt.contextId.substringAfter(':')) != null &&
                    ((ContentReceiptIdentity.isIntent(receipt.resultRef) &&
                        receipt.execution in setOf(TaskReceiptBook.Execution.COMPLETED, TaskReceiptBook.Execution.OUTCOME_UNKNOWN)) ||
                        (receipt.execution == TaskReceiptBook.Execution.COMPLETED &&
                            receipt.verification == TaskReceiptBook.Verification.VERIFIED))
            },
            pickleReport = report,
            hasLaterPickleObservation = submitted != null && submitted.encoded in observations,
            pickleSubmissionAccepted = submitted != null && receipt.execution == TaskReceiptBook.Execution.COMPLETED
        )
    }

    companion object {
        private const val EXECUTOR = "phone-tools"

        fun pickleStatusLine(states: List<PickleBridgeProtocol.ReportedStatus?>): String? {
            if (states.isEmpty()) return null
            val counts = states.groupingBy { it }.eachCount()
            val categories = listOf(
                null to "미조회",
                PickleBridgeProtocol.ReportedStatus.PENDING to "대기",
                PickleBridgeProtocol.ReportedStatus.RUNNING to "진행",
                PickleBridgeProtocol.ReportedStatus.NEEDS_CONFIRMATION to "확인 필요",
                PickleBridgeProtocol.ReportedStatus.DONE to "완료 보고",
                PickleBridgeProtocol.ReportedStatus.FAILED to PickleBridgeProtocol.ReportedStatus.FAILED.label,
                PickleBridgeProtocol.ReportedStatus.UNKNOWN to "미확인",
                PickleBridgeProtocol.ReportedStatus.NOT_FOUND to "미발견")
            val detail = categories.mapNotNull { (status, label) ->
                counts[status]?.let { "$label $it" }
            }.joinToString(" · ")
            return "피클 보관 업무 ${states.size}건(마지막 기록): $detail · 실시간 상태 및 효과 미검증"
        }

        private fun integer(value: Any?): Long? = when (value) {
            is Long -> value
            is Int -> value.toLong()
            else -> null
        }
        fun contentItem(row: JSONObject): ContentReceiptIdentity.Item? {
            val type = integer(row.opt("eventType"))?.takeIf { it in 0L..1L }?.toInt() ?: return null
            val id = integer(row.opt("eventID")) ?: return null
            // Full schedule replies in the examined stock firmware omit createTime.
            // Missing is not zero identity; only a schedule locator may use this sentinel.
            val created = if (type == 0 && !row.has("createTime")) 0L
                else integer(row.opt("createTime"))?.takeIf { it > 0 } ?: return null
            val title = row.opt("title") as? String ?: return null
            val state = if (type == 1) {
                val status = integer(row.opt("status"))?.takeIf { it in 0L..1L }
                val important = row.opt("isImportant") as? Boolean
                if (status == null || important == null) null else JSONArray().put(title).put(status).put(important).toString()
            } else {
                val start = integer(row.opt("startTime"))
                val end = integer(row.opt("endTime"))
                if (start == null || end == null || end <= start) null else JSONArray().put(title).put(start).put(end).toString()
            }
            return ContentReceiptIdentity.Item(type, id, created, title, row.optString("syncState") == "outcome_unknown", state)
        }

        fun contentReference(id: String, name: String, before: ContentReceiptIdentity.Target?,
                             after: ContentReceiptIdentity.Target?, result: JSONObject?): String? {
            if (result == null || ContentReceiptIdentity.type(name) == null || result.opt("readBack") != true ||
                result.opt("duplicate") == true) return null
            val eventId = integer(result.opt("eventID")) ?: return null
            val rows = result.optJSONArray("items") ?: return null
            val items = (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.let(::contentItem) }
            return ContentReceiptIdentity.bind(id, name, before, after, true, false, eventId, items)
        }

        /** Key order and quoting only: the same arguments always produce the same text. */
        fun canonical(value: Any?): String = when (value) {
            is JSONObject -> value.keys().asSequence().sorted()
                .joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
            is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
            is String -> JSONObject.quote(value)
            else -> value.toString()
        }

        /**
         * What the tool's own answer proves about the effect, and nothing more.
         *
         * Only the flags the tools already publish are read: a device re-read that matched
         * (`readBack`), a local write that was confirmed (`persisted`), a start that is no longer
         * pending (`started`). Anything else stays unchecked; a re-read that did not confirm is
         * unknown rather than failed, because the device state was not established.
         */
        fun verificationOf(result: JSONObject?, name: String? = null): TaskReceiptBook.Verification? = when {
            result == null -> null
            name in setOf("timer_start", "timer_control") -> when {
                result.opt("scope") != "phone_process" -> TaskReceiptBook.Verification.UNKNOWN
                result.opt("localApplied") == true -> TaskReceiptBook.Verification.VERIFIED
                result.opt("localApplied") == false -> TaskReceiptBook.Verification.FAILED
                else -> TaskReceiptBook.Verification.UNKNOWN
            }
            result.has("queued") && result.opt("queued") != true ->
                TaskReceiptBook.Verification.UNKNOWN
            result.has("readBack") ->
                if (result.opt("readBack") == true) TaskReceiptBook.Verification.VERIFIED
                else TaskReceiptBook.Verification.UNKNOWN
            result.has("persisted") ->
                if (result.opt("persisted") == true) TaskReceiptBook.Verification.VERIFIED
                else TaskReceiptBook.Verification.UNKNOWN
            result.has("started") -> when {
                result.has("pending") && result.opt("pending") != false -> TaskReceiptBook.Verification.UNKNOWN
                result.opt("started") == true -> TaskReceiptBook.Verification.VERIFIED
                result.opt("started") == false -> TaskReceiptBook.Verification.FAILED
                else -> TaskReceiptBook.Verification.UNKNOWN
            }
            // Queue acceptance is not a device readback or proof of display.
            result.has("queued") -> TaskReceiptBook.Verification.UNKNOWN
            else -> null
        }

        /**
         * Whether the answer left the app. A queued notification that the phone refused is a
         * failed delivery; any other answered call was at least accepted for delivery to the
         * caller, which is not the same as the caller having read it.
         */
        fun deliveryOf(result: JSONObject?): TaskReceiptBook.Delivery? = when {
            result == null -> null
            result.opt("queued") == false -> TaskReceiptBook.Delivery.FAILED
            else -> TaskReceiptBook.Delivery.ACCEPTED
        }
    }
}

/**
 * B4: the two names one tool call has — the id the caller is answered with, and the key its
 * durable receipt is stored under.
 *
 * They must be the same name. The caller keeps no other handle than the id in the first answer, so
 * a lookup, a cancel, an approval review or a retry after a restart can only find the recorded task
 * if that id is the receipt's key. A recorded call therefore answers to its key; only a call with
 * no receipt at all — a repeatable read the caller gave no request id to — keeps a fresh id, because
 * there is nothing to find later.
 */
internal data class ToolTaskIdentity(val id: String, val receiptId: String?) {
    companion object {
        /** [fresh] is minted once per submission and reused for both names when the call is recorded. */
        fun of(requestId: String, recorded: Boolean, fresh: String): ToolTaskIdentity = when {
            !recorded -> ToolTaskIdentity(fresh, null)
            requestId.isBlank() -> ToolTaskIdentity(fresh, fresh)
            else -> ToolTaskIdentity(requestId, requestId)
        }
    }
}

/**
 * One receipt book for the whole process, bound to the app's private storage before the first
 * tool call. Two books over one file would overwrite each other, so every reader and writer
 * shares this one.
 */
internal object AgentTaskReceipts {
    private const val RECEIPTS_FILE = "task_receipts.txt"

    @Volatile private var receipts = ToolTaskReceipts(TaskReceiptBook())
    @Volatile private var durable = false

    /**
     * Gives the receipts a durable home and closes whatever the previous process left open.
     * Runs once per process, before the local Agent endpoint can accept a call.
     */
    @Synchronized
    fun initialize(filesDir: java.io.File): ToolTaskReceipts {
        if (!durable) {
            receipts = ToolTaskReceipts(TaskReceiptBook(
                FileDurableTextStore(java.io.File(filesDir, RECEIPTS_FILE))))
            receipts.reconcileAfterRestart()
            durable = true
        }
        return receipts
    }
}
