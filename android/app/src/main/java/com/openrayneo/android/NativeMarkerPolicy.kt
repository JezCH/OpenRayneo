// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Stock marker semantics: integer relative seconds, minimum five seconds
 * between durable marks; prefer device progress, otherwise the contiguous
 * received Opus prefix, not total covered bytes or wall time. */
internal object NativeMarkerPolicy {
    data class Position(val seconds: Long, val basis: String)

    /** Explicit UUIDs must match. Only an omitted/empty legacy UUID may use
     * the currently observed occupied recorder; malformed values are not omitted. */
    fun ownsRequest(action: Any?, uuid: Any?, activeUuid: String, knownOccupied: Boolean): Boolean {
        if (action != 1) return false
        if (uuid == null || uuid == "") return knownOccupied
        return uuid is String && uuid == activeUuid
    }

    fun position(reportedSeconds: Double?, elapsedMillis: Long, recording: Boolean,
                 contiguousBytes: Int): Position? {
        require(contiguousBytes >= 0)
        if (reportedSeconds != null && reportedSeconds.isFinite() && reportedSeconds in 0.0..86_400.0) {
            val elapsed = if (recording) elapsedMillis.coerceIn(0, 86_400_000L) / 1000.0 else 0.0
            return Position(kotlin.math.floor(reportedSeconds + elapsed).toLong(),
                if (elapsed > 0.0) "glasses_status_time_extrapolated" else "glasses_status_time")
        }
        if (contiguousBytes == 0) return null
        return Position(contiguousBytes.toLong() / 12_000L, "received_contiguous_opus")
    }

    /** Code 1 may be returned only after the caller durably saves the mark. */
    fun admission(lastSeconds: Long?, positionSeconds: Long): Int {
        if (positionSeconds < 0 || (lastSeconds != null && lastSeconds < 0)) return 3
        return if (lastSeconds != null &&
            (positionSeconds < lastSeconds || positionSeconds - lastSeconds < 5L)) 2 else 1
    }
}
