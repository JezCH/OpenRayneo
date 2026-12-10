// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * Durable task receipts (roadmap B4, audit D08), shaped after the MCP Tasks extension.
 *
 * A task the app hands to a remote executor can outlive the screen that started it, and a
 * request that is repeated after a crash must not run twice. This book is the durable answer:
 * one receipt per task ID, an immutable request fingerprint, a three-axis state (execution,
 * verification, delivery) and a small set of rules that keep a second attempt from becoming a
 * second effect.
 *
 * Nothing here holds task arguments, a result, a credential or a person. The caller passes an
 * opaque fingerprint of the arguments and an opaque result reference; the receipt only says
 * whether that exact request was already seen and how far it got.
 *
 * [ToolTaskReceipts] and [RelayTaskReceipts] are the two writers today: the phone's tool runner
 * moves the execution axis as a call runs, and the Agent outbox records a task it handed over.
 * Both reconcile what a restart left behind; the book itself still knows nothing about tools,
 * arguments or people.
 *
 * A receipt is kept for [RETENTION_MS] whatever state it reached — a finished one from the moment
 * it finished, an unfinished one from the moment it last moved — so the window is a promise about
 * the receipt and not about its outcome. After it, the same request ID is a new request.
 */
internal class TaskReceiptBook(
    private val store: DurableTextStore = DurableTextStore.None,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    enum class Execution {
        QUEUED, WAITING_DEVICE, LEASED, RUNNING, WAITING_APPROVAL, WAITING_QUOTA,
        COMPLETED, FAILED, CANCELLED, OUTCOME_UNKNOWN;

        val terminal: Boolean get() = this == COMPLETED || this == FAILED || this == CANCELLED
    }

    enum class Verification { NOT_CHECKED, VERIFIED, FAILED, UNKNOWN }

    enum class Delivery { PENDING, ACCEPTED, DELIVERED, FAILED, EXPIRED }

    /** The nine words the screen may use; the three axes never reach it raw. */
    enum class Screen {
        SUBMITTED, WORKING, NEEDS_INPUT, APPROVAL_REQUIRED, CONFIRMED_EFFECT,
        COMPLETED, FAILED, CANCELED, OUTCOME_UNKNOWN
    }

    /** What the user approved: a scope, the exact target it was approved for, and an expiry. */
    data class Approval(val scope: String, val targetFingerprint: String, val expiresAt: Long)

    data class Receipt(
        val taskId: String,
        val contextId: String,
        val executor: String,
        val fingerprint: String,
        val execution: Execution,
        val verification: Verification,
        val delivery: Delivery,
        val approval: Approval?,
        val resultRef: String?,
        val createdAt: Long,
        val updatedAt: Long,
        val finishedAt: Long?
    )

    sealed class Admission {
        /** First time this exact request is seen: the caller may execute it once. */
        data class New(val receipt: Receipt) : Admission()

        /** The same task ID with the same request was already recorded: do not execute again. */
        data class Existing(val receipt: Receipt) : Admission()

        /** The caller must not execute, and must not overwrite the recorded task. */
        data class Rejected(val code: String, val message: String) : Admission()
    }

    private val lock = Any()
    private val receipts = LinkedHashMap<String, Receipt>()
    private var receiptBroken = false

    init {
        restore()
    }

    val durable: Boolean get() = store !== DurableTextStore.None

    /** True when the stored receipts cannot be trusted; every new task is then refused. */
    val broken: Boolean get() = receiptBroken

    /**
     * Records the intent to run [taskId] once, or reports that this exact request already has a
     * receipt. The caller executes only on [Admission.New].
     *
     * A real-time round (subtitles, interpretation, wake words) may not open a receipt at all:
     * a durable write on that lane adds latency to every turn and would queue the answer behind
     * storage. [LaneContract] owns that rule; the refusal is here so no caller can slip past it.
     */
    fun open(taskId: String, contextId: String, executor: String, fingerprint: String,
             approval: Approval? = null, lane: TurnLane = TurnLane.TASK): Admission {
        val now = clock()
        if (!LaneContract.durableReceiptsAllowed(lane))
            return Admission.Rejected("realtime-lane", LaneContract.REALTIME_RECEIPT_REFUSAL)
        if (!LaneContract.approvalRequired(lane) && approval != null)
            return Admission.Rejected("realtime-lane", LaneContract.REALTIME_RECEIPT_REFUSAL)
        if (!validId(taskId) || !validId(contextId) || !validId(executor))
            return Admission.Rejected("invalid-id", "작업 ID 형식이 올바르지 않습니다")
        if (!validFingerprint(fingerprint))
            return Admission.Rejected("invalid-fingerprint", "요청 지문 형식이 올바르지 않습니다")
        synchronized(lock) {
            prune(now)
            if (receiptBroken) return Admission.Rejected("receipt-store",
                "작업 영수증을 읽을 수 없어 실행하지 않습니다 · 자동으로 지우지 않음")
            receipts[taskId]?.let { existing ->
                return if (existing.contextId == contextId && existing.executor == executor && existing.fingerprint == fingerprint)
                    Admission.Existing(existing)
                else Admission.Rejected("conflict",
                    "같은 작업 ID에 다른 요청이 기록되어 있습니다 · 실행하지 않습니다")
            }
            if (approval != null && approval.expiresAt <= now)
                return Admission.Rejected("approval-expired", "승인이 만료되었습니다 · 다시 승인을 받아야 합니다")
            // A full book must not become a wedge: finished work is forgotten first, oldest first.
            // A live or unknown outcome is never dropped to make room — time, not room-making, is
            // what retires one ([RETENTION_MS], see [prune]).
            // Eviction and admission must commit together. If the write fails, keep every
            // previously recorded request so a retry cannot become a second effect.
            val beforeEviction = if (receipts.size >= TaskReceiptCodec.MAX_RECEIPTS)
                LinkedHashMap(receipts) else null
            makeRoom()
            if (receipts.size >= TaskReceiptCodec.MAX_RECEIPTS)
                return Admission.Rejected("receipt-store",
                    "작업 영수증이 가득 찼습니다 · 끝난 영수증을 정리하기 전에는 실행하지 않습니다")
            val receipt = Receipt(taskId, contextId, executor, fingerprint,
                if (approval != null) Execution.WAITING_APPROVAL else Execution.QUEUED,
                Verification.NOT_CHECKED, Delivery.PENDING, approval, null, now, now, null)
            receipts[taskId] = receipt
            if (!persist(now)) {
                if (beforeEviction != null) {
                    receipts.clear()
                    receipts.putAll(beforeEviction)
                } else receipts.remove(taskId)
                return Admission.Rejected("receipt-store",
                    "작업 영수증을 저장할 수 없어 실행하지 않습니다 · 휴대폰 저장 공간을 확인하세요")
            }
            return Admission.New(receipt)
        }
    }

    /**
     * Moves one axis. Returns null when applied, or a fixed code when the move is not allowed.
     * A terminal execution never leaves its state; an unknown outcome only becomes completed or
     * failed through [resolveOutcomeUnknown], never through a retry.
     */
    fun transition(taskId: String, execution: Execution? = null,
                   verification: Verification? = null, delivery: Delivery? = null,
                   contentResultRef: String? = null): String? {
        val now = clock()
        synchronized(lock) {
            if (receiptBroken) return "receipt-store"
            val current = receipts[taskId] ?: return "unknown-task"
            var next = current
            if (execution != null && execution != current.execution) {
                if (current.execution.terminal) return "terminal"
                if (!allowed(current.execution, execution)) return "order"
                if (execution == Execution.RUNNING && current.execution == Execution.WAITING_APPROVAL) {
                    val approval = current.approval ?: return "approval-required"
                    if (approval.expiresAt <= now) return "approval-expired"
                }
                next = next.copy(execution = execution,
                    finishedAt = if (execution.terminal) now else next.finishedAt)
            }
            if (verification != null && verification != current.verification) {
                if (current.verification != Verification.NOT_CHECKED) return "verification-final"
                next = next.copy(verification = verification)
            }
            if (delivery != null && delivery != current.delivery) {
                if (!deliveryAllowed(current.delivery, delivery)) return "delivery-order"
                next = next.copy(delivery = delivery)
            }
            if (contentResultRef != null) {
                // Only the verified completion transaction of an admitted content mutation can bind this.
                if (!validFingerprint(contentResultRef) || current.execution != Execution.RUNNING ||
                    next.execution != Execution.COMPLETED || next.verification != Verification.VERIFIED ||
                    ContentReceiptIdentity.type(current.contextId.substringAfter(':')) == null ||
                    current.resultRef != null && current.resultRef != contentResultRef) return "result-reference"
                next = next.copy(resultRef = contentResultRef)
            }
            if (next == current) return null
            next = next.copy(updatedAt = now)
            receipts[taskId] = next
            if (!persist(now)) {
                receipts[taskId] = current
                return "receipt-store"
            }
            return null
        }
    }

    /**
     * Called when the thing a pending approval points at changed. The old approval is void and
     * the task waits for a fresh one; nothing is executed against the new target.
     */
    fun approvalTargetChanged(taskId: String, newTargetFingerprint: String): Boolean {
        if (!validFingerprint(newTargetFingerprint)) return false
        val now = clock()
        synchronized(lock) {
            if (receiptBroken) return false
            val current = receipts[taskId] ?: return false
            val approval = current.approval ?: return false
            if (approval.targetFingerprint == newTargetFingerprint) return false
            // Changing a pending approval must never reopen work that may have run.
            if (current.execution != Execution.WAITING_APPROVAL) return false
            val next = current.copy(approval = null, verification = Verification.NOT_CHECKED,
                execution = Execution.WAITING_APPROVAL, updatedAt = now, finishedAt = null)
            receipts[taskId] = next
            if (!persist(now)) {
                receipts[taskId] = current
                return false
            }
            return true
        }
    }

    /** Prepare a content reference only while the exact admitted operation is running. */
    fun bindContentIntent(taskId: String, name: String, reference: String): Boolean = synchronized(lock) {
        if (!ContentReceiptIdentity.isIntent(reference) || ContentReceiptIdentity.type(name) == null) return@synchronized false
        val current = receipts[taskId] ?: return@synchronized false
        if (current.execution != Execution.RUNNING || current.executor != "phone-tools" ||
            current.contextId !in setOf("model:" + name, "agent:" + name)) return@synchronized false
        bindResultRef(taskId, reference)
    }

    /** Bind an already admitted remote execution to its opaque result reference once. */
    fun bindResultRef(taskId: String, reference: String): Boolean {
        if (!validFingerprint(reference)) return false
        val now = clock()
        synchronized(lock) {
            if (receiptBroken) return false
            val current = receipts[taskId] ?: return false
            if (current.execution !in setOf(Execution.RUNNING, Execution.OUTCOME_UNKNOWN)) return false
            if (current.resultRef != null) return current.resultRef == reference
            receipts[taskId] = current.copy(resultRef = reference, updatedAt = now)
            if (!persist(now)) { receipts[taskId] = current; return false }
            return true
        }
    }

    /** A reviewed Pickle watch may replace only its own last observation, while RUNNING.
     * The original submit reference, ordinary one-shot result bindings, and every other
     * receipt remain immutable. A checkpoint never settles execution or verifies effects. */
    fun checkpointPickleObservation(taskId: String, observation: PickleBridgeProtocol.Observation): Boolean {
        val reference = observation.encoded
        if (observation.observedAt == null || !validFingerprint(reference) ||
            PickleBridgeProtocol.parseObservation(reference) != observation) return false
        synchronized(lock) {
            if (receiptBroken) return false
            val current = receipts[taskId] ?: return false
            if (current.execution != Execution.RUNNING || current.executor != "phone-tools" ||
                current.approval == null ||
                current.contextId !in setOf("agent:remote_mcp_call", "model:remote_mcp_call")) return false
            if (current.resultRef != null) {
                val previous = PickleBridgeProtocol.parseObservation(current.resultRef) ?: return false
                if (previous.observedAt == null || previous.reference != observation.reference) return false
            }
            val now = clock()
            receipts[taskId] = current.copy(resultRef = reference, updatedAt = now)
            if (!persist(now)) { receipts[taskId] = current; return false }
            return true
        }
    }

    /** Resolves an unknown outcome after the original task was re-queried. Never a retry. */
    fun resolveOutcomeUnknown(taskId: String, completed: Boolean, resultRef: String?): Boolean {
        val now = clock()
        synchronized(lock) {
            if (receiptBroken) return false
            val current = receipts[taskId] ?: return false
            if (current.execution != Execution.OUTCOME_UNKNOWN) return false
            // A bound execution requires its exact reference, not just the absence of a mismatch.
            // Legacy unbound relay receipts may still settle by their original task ID.
            if (current.resultRef != null && current.resultRef != resultRef) return false
            val next = current.copy(
                execution = if (completed) Execution.COMPLETED else Execution.FAILED,
                resultRef = resultRef ?: current.resultRef, updatedAt = now, finishedAt = now)
            receipts[taskId] = next
            if (!persist(now)) {
                receipts[taskId] = current
                return false
            }
            return true
        }
    }

    fun receipt(taskId: String): Receipt? = synchronized(lock) { prune(clock()); receipts[taskId] }

    fun receipts(): List<Receipt> = synchronized(lock) { prune(clock()); receipts.values.toList() }

    fun screen(receipt: Receipt): Screen = when (receipt.execution) {
        Execution.FAILED -> Screen.FAILED
        Execution.CANCELLED -> Screen.CANCELED
        Execution.OUTCOME_UNKNOWN -> Screen.OUTCOME_UNKNOWN
        Execution.WAITING_APPROVAL -> Screen.APPROVAL_REQUIRED
        Execution.WAITING_DEVICE, Execution.WAITING_QUOTA -> Screen.NEEDS_INPUT
        Execution.COMPLETED -> when (receipt.verification) {
            Verification.VERIFIED -> Screen.CONFIRMED_EFFECT
            Verification.FAILED -> Screen.FAILED
            else -> Screen.COMPLETED
        }
        Execution.QUEUED -> Screen.SUBMITTED
        Execution.LEASED, Execution.RUNNING -> Screen.WORKING
    }

    private fun allowed(from: Execution, to: Execution): Boolean = when (from) {
        Execution.QUEUED -> to in setOf(Execution.WAITING_DEVICE, Execution.LEASED, Execution.RUNNING,
            Execution.WAITING_APPROVAL, Execution.WAITING_QUOTA, Execution.FAILED, Execution.CANCELLED)
        Execution.WAITING_DEVICE -> to in setOf(Execution.LEASED, Execution.RUNNING, Execution.FAILED,
            Execution.CANCELLED)
        Execution.LEASED -> to in setOf(Execution.RUNNING, Execution.FAILED, Execution.CANCELLED,
            Execution.OUTCOME_UNKNOWN)
        Execution.RUNNING -> to in setOf(Execution.WAITING_APPROVAL, Execution.WAITING_QUOTA,
            Execution.COMPLETED, Execution.FAILED, Execution.CANCELLED, Execution.OUTCOME_UNKNOWN)
        Execution.WAITING_APPROVAL -> to in setOf(Execution.RUNNING, Execution.FAILED, Execution.CANCELLED)
        Execution.WAITING_QUOTA -> to in setOf(Execution.QUEUED, Execution.RUNNING, Execution.FAILED,
            Execution.CANCELLED)
        // Settlement is only through resolveOutcomeUnknown; ordinary transitions cannot bypass it.
        Execution.OUTCOME_UNKNOWN -> false
        Execution.COMPLETED, Execution.FAILED, Execution.CANCELLED -> false
    }

    private fun deliveryAllowed(from: Delivery, to: Delivery) = when (from) {
        Delivery.PENDING -> to in setOf(Delivery.ACCEPTED, Delivery.DELIVERED, Delivery.FAILED, Delivery.EXPIRED)
        Delivery.ACCEPTED -> to in setOf(Delivery.DELIVERED, Delivery.FAILED, Delivery.EXPIRED)
        Delivery.DELIVERED -> to == Delivery.EXPIRED
        Delivery.FAILED -> to in setOf(Delivery.PENDING, Delivery.DELIVERED, Delivery.EXPIRED)
        Delivery.EXPIRED -> false
    }

    /** Drops only finished receipts, oldest first, so the counted cap never blocks live work. */
    private fun makeRoom() {
        if (receipts.size < TaskReceiptCodec.MAX_RECEIPTS) return
        val excess = receipts.size - TaskReceiptCodec.MAX_RECEIPTS + 1
        val droppable = receipts.values.filter { it.execution.terminal }
            .sortedBy { it.finishedAt ?: it.updatedAt }
        droppable.take(excess).forEach { receipts.remove(it.taskId) }
    }

    /**
     * Drops every receipt older than the window the book promises to keep, whatever its state.
     *
     * A finished receipt is kept for [RETENTION_MS] after it finished. A receipt that never
     * finished is kept for the same window after it last moved: a task that has not moved for the
     * whole window is not live, so its unknown outcome stops being something the user could still
     * act on — and holding it forever had two costs. An all-day run of lost claims left unresolved
     * receipts that no room-making or pruning path could ever clear, so the counted cap filled with
     * receipts nobody could resolve and [open] refused every new call for good; and the screen kept
     * showing the same "대기·재확인" row with no action that would retire it. The window is
     * therefore a promise about the receipt, not about its outcome: after it, the same request ID
     * is a new request.
     */
    private fun prune(now: Long) {
        val stale = receipts.values.filter { expiresAt(it) <= now }
        if (stale.isEmpty()) return
        val beforePrune = LinkedHashMap(receipts)
        stale.forEach { receipts.remove(it.taskId) }
        if (!persist(now)) {
            receipts.clear()
            receipts.putAll(beforePrune)
        }
    }

    private fun restore() {
        val payload = try { store.read() } catch (failure: Exception) { null.also { receiptBroken = true } }
        if (payload == null) return
        val restored = try { TaskReceiptCodec.decode(payload) } catch (failure: Exception) { null }
        if (restored == null) {
            receiptBroken = true
            return
        }
        synchronized(lock) {
            restored.forEach { receipts[it.taskId] = it }
            prune(clock())
        }
    }

    private fun persist(now: Long): Boolean {
        if (store === DurableTextStore.None) return true
        if (receiptBroken) return false
        return try {
            store.write(TaskReceiptCodec.encode(now, receipts.values.toList()))
            true
        } catch (failure: Exception) {
            false
        }
    }

    private fun validId(value: String) = value.length in 1..128 && value.all { it.isLetterOrDigit() || it in ID_CHARS }

    private fun validFingerprint(value: String) = value.length in 16..128 && value.all { it.isLetterOrDigit() || it == '-' || it == '_' }

    companion object {
        /** How long any receipt is kept: the interval the receipt list states on screen. */
        const val RETENTION_MS = 30L * 24 * 60 * 60 * 1_000
        private const val DAY_MS = 24L * 60 * 60 * 1_000
        private const val ID_CHARS = "._:@-"

        /**
         * When this receipt stops being kept: [RETENTION_MS] after it finished, or after the last
         * change of one that never finished.
         */
        fun expiresAt(receipt: Receipt): Long = (receipt.finishedAt ?: receipt.updatedAt) + RETENTION_MS

        /** Whole days left before [expiresAt], never negative; 0 means it goes on the next prune. */
        fun daysLeft(expiresAt: Long, now: Long): Int =
            if (expiresAt <= 0L) 0 else ((expiresAt - now + DAY_MS - 1) / DAY_MS).coerceAtLeast(0L).toInt()

        /** Whole days a receipt is kept, as the receipt list states the window. */
        val retentionDays: Int get() = (RETENTION_MS / DAY_MS).toInt()

        /**
         * What the whole receipt list says about its own reach: how far back it goes, that the
         * end is pruning rather than a count, and that an unchecked result is never retried by
         * the app on its own. Fixed wording in one place, like [retentionLine].
         */
        fun retentionNotice(): String = "지난 ${retentionDays}일 동안의 작업 기록입니다 · " +
            "${retentionDays}일이 지난 기록은 목록에서 정리됩니다 · 결과 미확인 작업은 자동으로 다시 실행하지 않습니다"

        /**
         * What the receipt list says about when this row will be gone, or empty when there is no
         * end to state. Fixed wording: it is the app's promise, not a server message.
         */
        fun retentionLine(expiresAt: Long, now: Long): String = when {
            expiresAt <= 0L -> ""
            else -> when (val days = daysLeft(expiresAt, now)) {
                0 -> "오늘 기록에서 정리됩니다"
                else -> "${days}일 뒤 기록에서 정리됩니다"
            }
        }

        /**
         * Opaque request fingerprint for [open]. The arguments themselves never reach a receipt;
         * only this digest does, so the same request is recognised across a restart.
         */
        fun fingerprint(vararg parts: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            for (part in parts) {
                digest.update(part.toByteArray(Charsets.UTF_8))
                digest.update(0)
            }
            return digest.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        }
    }
}

/** Strict text form of [TaskReceiptBook]; anything else is corruption, not an empty book. */
internal object TaskReceiptCodec {
    const val HEADER = "openrayneo-task-receipts/1"
    const val MAX_RECEIPTS = 512

    fun encode(writtenAt: Long, receipts: List<TaskReceiptBook.Receipt>): String = buildString {
        require(receipts.size <= MAX_RECEIPTS)
        append(HEADER).append('\n')
        append("written=").append(writtenAt).append('\n')
        for (r in receipts) {
            append("task=")
            append(r.taskId).append(',').append(r.contextId).append(',').append(r.executor).append(',')
            append(r.fingerprint).append(',').append(r.execution.name).append(',')
            append(r.verification.name).append(',').append(r.delivery.name).append(',')
            append(r.approval?.scope ?: "-").append(',')
            append(r.approval?.targetFingerprint ?: "-").append(',')
            append(r.approval?.expiresAt ?: -1).append(',')
            append(r.resultRef ?: "-").append(',')
            append(r.createdAt).append(',').append(r.updatedAt).append(',').append(r.finishedAt ?: -1)
            append('\n')
        }
    }

    fun decode(payload: String): List<TaskReceiptBook.Receipt> {
        val lines = payload.split('\n')
        require(lines.firstOrNull() == HEADER) { "알 수 없는 작업 영수증 형식" }
        var written = -1L
        val out = mutableListOf<TaskReceiptBook.Receipt>()
        for (line in lines.drop(1)) {
            if (line.isBlank()) continue
            val separator = line.indexOf('=')
            require(separator > 0) { "작업 영수증 줄이 손상되었습니다" }
            val key = line.substring(0, separator)
            val value = line.substring(separator + 1)
            when (key) {
                "written" -> written = value.toLongOrNull() ?: throw IllegalArgumentException("written 값이 손상되었습니다")
                "task" -> {
                    val f = value.split(',')
                    require(f.size == 14) { "작업 영수증 항목이 손상되었습니다" }
                    require(f.none { it.contains('\r') })
                    out.add(TaskReceiptBook.Receipt(
                        taskId = f[0], contextId = f[1], executor = f[2], fingerprint = f[3],
                        execution = TaskReceiptBook.Execution.valueOf(f[4]),
                        verification = TaskReceiptBook.Verification.valueOf(f[5]),
                        delivery = TaskReceiptBook.Delivery.valueOf(f[6]),
                        approval = if (f[7] == "-" && f[8] == "-") null else TaskReceiptBook.Approval(
                            f[7], f[8], f[9].toLongOrNull() ?: throw IllegalArgumentException("승인 시각이 손상되었습니다")),
                        resultRef = f[10].takeUnless { it == "-" },
                        createdAt = f[11].toLongOrNull() ?: throw IllegalArgumentException("생성 시각이 손상되었습니다"),
                        updatedAt = f[12].toLongOrNull() ?: throw IllegalArgumentException("갱신 시각이 손상되었습니다"),
                        finishedAt = when (f[13]) {
                            "-1" -> null
                            else -> f[13].toLongOrNull()
                                ?: throw IllegalArgumentException("종료 시각이 손상되었습니다")
                        }))
                    require(out.size <= MAX_RECEIPTS) { "작업 영수증이 너무 많습니다" }
                }
                else -> throw IllegalArgumentException("알 수 없는 작업 영수증 항목: $key")
            }
        }
        require(written >= 0) { "작업 영수증에 기록 시각이 없습니다" }
        require(out.map { it.taskId }.distinct().size == out.size) { "작업 영수증 ID가 중복되었습니다" }
        return out
    }
}
