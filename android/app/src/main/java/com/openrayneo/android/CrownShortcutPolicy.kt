// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Existing editable actions remain unchanged. Newer stock shortcut codes
 * may be displayed and preserved only when reported by this device; neither
 * their presence in an APK enum nor a write ACK proves the app can launch them. */
internal object CrownShortcutPolicy {
    data class Values(val direction: Int, val double: Int, val longPress: Int) {
        fun validReported() = direction in 0..1 && double >= 0 && longPress >= 0
    }

    private val legacy = listOf(0 to "어시스턴트", 1 to "홈", 2 to "방해 금지", 3 to "녹음",
        4 to "자막", 5 to "프롬프터", 6 to "종일 기록", 7 to "없음", 8 to "할 일", 9 to "실시간 힌트")
    private val reportedOnlyLabels = mapOf(11 to "업무 도우미", 12 to "라이브 자막",
        13 to "실시간 자막", 14 to "Muse")

    fun choices(reported: Int, longPress: Boolean): List<Pair<Int, String>> {
        val editable = legacy.filter { !longPress || it.first != 6 }
        if (reported < 0 || editable.any { it.first == reported }) return editable
        val label = reportedOnlyLabels[reported] ?: "기기 값 $reported"
        return editable + (reported to "$label · 현재값 유지")
    }

    private fun editable(value: Int, longPress: Boolean): Boolean =
        value in 0..9 && (!longPress || value != 6)

    /** Merge only fields actually edited against the reviewed snapshot.
     * Unedited fields use the fresh device values, including reported-only
     * shortcuts. A conflicting newer edit to the same field is never erased.
     * Unsupported values cannot be newly assigned or restored from stale UI. */
    fun target(reviewed: Values, requested: Values, fresh: Values): Values? {
        if (!reviewed.validReported() || !requested.validReported() || !fresh.validReported()) return null
        fun choose(old: Int, wanted: Int, now: Int, selectable: (Int) -> Boolean): Int? {
            if (wanted == old) return now
            if (!selectable(wanted)) return null
            return wanted.takeIf { now == old || now == wanted }
        }
        return Values(
            choose(reviewed.direction, requested.direction, fresh.direction) { it in 0..1 } ?: return null,
            choose(reviewed.double, requested.double, fresh.double) { editable(it, false) } ?: return null,
            choose(reviewed.longPress, requested.longPress, fresh.longPress) { editable(it, true) } ?: return null
        )
    }
}
