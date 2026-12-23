// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Stock recorder business responses, separate from transport ACKs.
 * Unknown codes, malformed identifiers and action2 replies are not requests. */
internal object NativePeerRecorderControl {
    /** Transient receipt for one already-authorized peer start, not another
     * recorder owner. Claim is IO-thread visible; settlement/buffer are main-owned.
     * A failed, revoked or retired receipt cannot be reopened by a late callback. */
    class StartReceipt<T> {
        @Volatile var claimed = false; private set
        var acknowledged = false; private set
        private var settled = false
        private val frames = ArrayList<T>()
        private var bytes = 0
        val awaiting get() = claimed && !settled
        fun claim() { claimed = true }
        fun offer(frame: T, size: Int): Boolean {
            if (!awaiting || size <= 0 || frames.size >= 512 || size > 2 * 1024 * 1024 - bytes)
                return false
            frames.add(frame)
            bytes += size
            return true
        }
        fun settle(success: Boolean): List<T> {
            if (settled) return emptyList()
            settled = true
            acknowledged = success && claimed
            val early = if (acknowledged) frames.toList() else emptyList()
            frames.clear()
            bytes = 0
            return early
        }
    }

    fun validUuid(uuid: String) = uuid.matches(Regex("[A-Za-z0-9-]{1,80}"))
    fun validSid(sid: String) = sid.matches(Regex("[0-9]{1,20}"))

    data class Request(val type: Int, val uuid: String?, val sid: String?, val mode: Int?, val code: Int?) {
        // RayNeo AI 609: handler 0x3cc9ef8; 0x3cca334 compares
        // Smi(1), normal ACK PP 0x10dd58. Missing code is only
        // accepted by explicit one-shot, never unattended admission.
        val normalAutomaticStart get() = type == 1 && code == 1 &&
            uuid?.let { validUuid(it) } == true && (mode == 1 || mode == 2)

        fun owns(activeUuid: String, knownOccupied: Boolean): Boolean =
            uuid == activeUuid || (uuid == null && type == 4 && knownOccupied)

        // Anonymous stop is only an occupied-session legacy path, not proof
        // of a request to withdraw a new start before ACK write settlement.
        fun withdrawsPendingStart(activeUuid: String, pending: Boolean): Boolean =
            pending && type == 4 && uuid == activeUuid && code in setOf(1, 2)

        fun response(activeUuid: String): Map<String, Any> = buildMap {
            put("action", 2)
            if (type != 4) put("uuid", activeUuid)
            when (type) {
                1 -> {
                    put("type", 1); put("mode", checkNotNull(mode)); put("code", 1)
                    sid?.let { put("sid", it) }
                }
                4, 8 -> put("code", code ?: 1)
                9 -> Unit
                10 -> put("mode", checkNotNull(mode))
                else -> error("unsupported recorder request")
            }
        }
    }

    fun parse(type: Int, action: Any?, uuid: Any?, sid: Any?, mode: Any?, code: Any?, startType: Any?): Request? {
        if (action != 1 || type !in setOf(1, 4, 8, 9, 10)) return null
        val id = if (uuid == null || uuid == "") null else
            (uuid as? String)?.takeIf(::validUuid) ?: return null
        if (id == null && type != 4) return null
        val session = if (sid == null || sid == "") null else
            (sid as? String)?.takeIf(::validSid) ?: return null
        val micMode = if (mode == null) null else (mode as? Int)?.takeIf { it in 1..2 } ?: return null
        val result = if (code == null) null else code as? Int ?: return null
        if (type == 1 && (micMode == null || (startType != null && startType != 1) || result !in setOf(null, 1))) return null
        if (type == 4 && result !in setOf(null, 1, 2)) return null
        if (type == 8 && result !in setOf(null, 1)) return null
        if (type == 10 && micMode == null) return null
        if (type in setOf(9, 10) && result !in setOf(null, 1)) return null
        return Request(type, id, session, micMode, result)
    }
}
