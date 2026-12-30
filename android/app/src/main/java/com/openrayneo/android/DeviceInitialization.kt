// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Native recorder (0x0e), distinct from LifeLog and assistant capture (0x0d). */
internal enum class NativeRecorderState {
    UNKNOWN, RECORDING, PAUSED, IDLE;
    val occupied get() = this == RECORDING || this == PAUSED
    /** A device report is the only evidence for this state; UNKNOWN is not "free". */
    val confirmed get() = this != UNKNOWN
    val label get() = when (this) {
        UNKNOWN -> "상태 미확인"
        RECORDING -> "안경 자체 녹음 중"
        PAUSED -> "안경 자체 녹음 일시정지"
        IDLE -> "안경 자체 녹음 대기"
    }
    companion object {
        fun from(code: Int?) = when(code) {
            1 -> RECORDING; 2 -> PAUSED; 3 -> IDLE; else -> UNKNOWN
        }

        private fun exactCode(value: Any?): Int? = (value as? Number)?.toDouble()?.let {
            it.toInt().takeIf { code -> code.toDouble() == it }
        }

        // A type5 action2 device report is evidence; a control request,
        // transport success, fractional or string value is not.
        fun fromReport(type: Int, action: Any?, state: Any?): NativeRecorderState =
            if (type == 5 && exactCode(action) == 2) from(exactCode(state)) else UNKNOWN

        // Lifecycle traffic is a readback hint, never authorization to start,
        // stop or import recording. Failed controls can also require a read.
        fun controlHint(type: Int, action: Any?): Boolean =
            type in setOf(1, 4, 8, 9) && exactCode(action) in 1..2
    }
}

/** Main-thread demand for a fresh state after observed recorder activity.
 * A result issued before a newer hint cannot settle the newer demand. */
internal class RecorderReadbackDemand {
    var revision = 0L; private set
    private var settled = 0L
    val pending get() = revision != settled
    fun hint() { revision++ }
    fun complete(ticket: Long, confirmed: Boolean) {
        if (confirmed && ticket == revision) settled = ticket
    }
    fun reset() { revision = 0; settled = 0 }
}

/** Exact current-link Strix report: preserve the digits, remove only the stock label. */
private val deviceFirmwarePattern = Regex("""^(?:Strix\s+OS\s+)?([0-9]{1,9}\.[0-9]{1,9}\.[0-9]{1,9}\.[0-9]{1,9})$""")
internal fun canonicalDeviceFirmwareVersion(value: Any?): String? =
    (value as? String)?.takeIf { it.length in 1..128 }?.let {
        deviceFirmwarePattern.matchEntire(it)?.groupValues?.get(1)
    }

internal data class DeviceInitialization(
    val attempted: Boolean = false,
    val clockSent: Boolean? = null,
    val firmwareVersion: String? = null,
    val recorder: NativeRecorderState = NativeRecorderState.UNKNOWN
) {
    val clockLabel get() = when (clockSent) {
        true -> "시간 전송됨 · 적용 미확인"
        false -> "시간 전송 실패"
        null -> "시간 전송 대기"
    }
}

// Stock AP 1.0.7.15: crown plugin table (0x182340e0), wakeup_config
// reader/writer use crown_switch. This is separate from crown_config presses.
// Only expose newly researched self-contained games on the exact inspected
// firmware; Live Rewind additionally requires explicit local host admission.
internal object CrownWakePolicy {
    private val base = listOf(0 to "꺼짐", 1 to "자이로스코프", 2 to "콕 찌르기", 3 to "구슬 튕기기")
    private val games = listOf(4 to "가상 펫", 5 to "광부 게임")
    fun canSelect(value: Int, reported: Int, firmware: String?, rewindReady: Boolean = false): Boolean =
        value in 0..3 || (firmware == "1.0.7.15" && (value in 4..5 || value == 6 && rewindReady)) ||
            (value >= 0 && value == reported)

    fun choices(reported: Int, firmware: String?, rewindReady: Boolean = false): List<Pair<Int, String>> {
        val supported = base + (if (firmware == "1.0.7.15") games else emptyList()) +
            (if (firmware == "1.0.7.15" && rewindReady) listOf(6 to "최근 대화 다시 보기 (내장 전사 실험)") else emptyList())
        if (supported.any { it.first == reported } || reported < 0) return supported
        val label = if (reported == 6) "최근 대화 다시 보기 (호스트 미지원)"
            else "기기 보고값 $reported (지원 미확인)"
        return supported + (reported to label)
    }
}
