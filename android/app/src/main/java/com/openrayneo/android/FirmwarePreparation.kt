// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject

/**
 * The read strategy behind one explicit firmware preparation snapshot, apart from the
 * transport so its route rules can be exercised on the JVM.
 *
 * A05: a launcher reply carries no request id. A reply the request matcher rejects never
 * reaches [RequestCorrelation.onReply], so its dispatched attempt is retired as unanswered and
 * its 6 s lease HELDs the next attempt's reply — including the complete BLE fallback a partial
 * SPP report is meant to reach. So the matcher accepts any non-empty snapshot, the reply is
 * attributed to its attempt, and only then is its completeness judged. A snapshot that fails
 * [prefer] is still never returned: an incomplete report does not become a preparation value.
 */
internal class PreparationSnapshotRead(
    private val spp: () -> JSONObject?,
    private val ble: () -> JSONObject?
) {
    fun read(overBle: Boolean, prefer: (JSONObject) -> Boolean): JSONObject? {
        if (overBle) return ble()?.takeIf(prefer)
        val primary = spp()
        if (primary != null && prefer(primary)) return primary
        return ble()?.takeIf(prefer)
    }
}

/**
 * Complete enough to prepare the two firmware switches: microphone consent is known (an
 * explicit OFF is a complete answer that stops the preparation), and both firmware switch
 * values were reported by the device itself.
 */
internal fun preparationSnapshotComplete(snapshot: JSONObject): Boolean {
    val mic = snapshot.optJSONObject("privacyConfig")?.deviceFlag("mic_switch")
    val assistant = snapshot.optJSONObject("voiceAssistantConfig")
    return mic == false || (mic == true && assistant?.deviceFlag("enabled") != null &&
        assistant.deviceFlag("voiceWakeup") != null)
}

/**
 * The exact read/write sequence of [GlassesDeviceSettings.prepareNativeAssistant] with the
 * device operations injected, so the fail-closed boundaries are stated once and testable.
 *
 * Only the two documented firmware switches are prepared. Microphone consent off, an
 * unreported switch value, or an incomplete snapshot on both routes stops before any write;
 * nothing is authorized from the merged settings cache, and each write is confirmed only by a
 * fresh correlated read, never by an acknowledgement.
 */
internal class NativeAssistantPreparation(
    private val route: String,
    private val overBle: Boolean,
    private val read: () -> JSONObject?,
    private val write: (command: String) -> Unit
) {
    fun run(): String {
        var fresh = checkNotNull(read()) { "$route 필요한 기기 설정 회신 미확인 · 초기화하지 않았습니다." }
        check(fresh.optJSONObject("privacyConfig")?.deviceFlag("mic_switch") == true) {
            "안경 마이크 허용 상태가 꺼져 있거나 미확인입니다. 개인정보 설정을 먼저 확인하세요."
        }
        val initial = checkNotNull(fresh.optJSONObject("voiceAssistantConfig")) { "펌웨어 AI 상태 미보고 · 변경하지 않았습니다." }
        check(initial.deviceFlag("enabled") != null && initial.deviceFlag("voiceWakeup") != null) {
            "펌웨어 AI 또는 깨우기 값 미보고 · 변경하지 않았습니다."
        }
        for ((field, command) in listOf("enabled" to "set_ai_state", "voiceWakeup" to "set_ai_voice_wakeup")) {
            val current = fresh.optJSONObject("voiceAssistantConfig")?.deviceFlag(field)
                ?: error("기기 상태가 변경되어 나머지 초기화 중단")
            // AIX IO arms wake on each standby setup even if the saved flag
            // was already on. Explicit BLE experiment reasserts only wake=on.
            if (current && !(overBle && field == "voiceWakeup")) continue
            write(command)
            fresh = checkNotNull(read()) { "$route $field 변경 후 새 상태 미확인 · 나머지 초기화 중단" }
            check(fresh.optJSONObject("voiceAssistantConfig")?.deviceFlag(field) == true) {
                "$field 활성화가 재조회에서 확인되지 않아 나머지 초기화를 중단했습니다."
            }
            check(fresh.optJSONObject("privacyConfig")?.deviceFlag("mic_switch") == true) {
                "마이크 허용 상태 변경 · 초기화 중단"
            }
        }
        val final = fresh.optJSONObject("voiceAssistantConfig")
        check(final?.deviceFlag("enabled") == true && final.deviceFlag("voiceWakeup") == true) {
            "두 스위치가 동시에 활성화되었는지 확인하지 못했습니다."
        }
        return "$route 펌웨어 AI·깨우기 설정 재조회 확인 · 실제 호출 이벤트는 별도 확인하세요."
    }
}
