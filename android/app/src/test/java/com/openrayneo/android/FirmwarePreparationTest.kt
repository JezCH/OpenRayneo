// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Explicit firmware preparation over the real route rules, with a fake device link. */
class FirmwarePreparationTest {
    /** GlassesRequests' reply bookkeeping for one preparation key, transcribed: a dispatched
     * read whose reply never arrives, or that its own matcher rejects, retires as unanswered
     * (A05); a still owed reply HELDs the next attempt's differing reply. */
    private class FakeLink {
        private val correlation = RequestCorrelation(leaseMs = 6_000L)
        private val key = RequestCorrelation.Key(0x0f, 4)
        var now = 0L
        var holds = 0; private set
        var dispatched = 0; private set
        val spp = ArrayDeque<JSONObject?>()
        val ble = ArrayDeque<JSONObject?>()

        fun read(overBle: Boolean, matches: (JSONObject) -> Boolean = { true }): JSONObject? {
            dispatched++
            correlation.begin(key)
            val reply = (if (overBle) ble else spp).removeFirstOrNull()
            if (reply == null) { correlation.unanswered(key, now); return null }
            if (!matches(reply)) { correlation.unanswered(key, now); return null }
            return when (correlation.onReply(key, now, reply.toString())) {
                RequestCorrelation.Decision.CURRENT, RequestCorrelation.Decision.CONFIRMED -> {
                    correlation.accepted(key); reply
                }
                else -> { holds++; correlation.unanswered(key, now, sawReply = true); null }
            }
        }

        fun debt(): Int = correlation.unansweredCount(key, now)
    }

    private fun settings(mic: Int?, enabled: Int? = null, wake: Int? = null): JSONObject {
        val snapshot = JSONObject()
        if (mic != null) snapshot.put("privacyConfig", JSONObject().put("mic_switch", mic))
        val assistant = JSONObject()
        if (enabled != null) assistant.put("enabled", enabled)
        if (wake != null) assistant.put("voiceWakeup", wake)
        if (assistant.length() > 0) snapshot.put("voiceAssistantConfig", assistant)
        return snapshot
    }

    private fun preparation(link: FakeLink, overBle: Boolean = false, writes: MutableList<String>) =
        NativeAssistantPreparation(route = if (overBle) "BLE" else "SPP", overBle = overBle,
            read = {
                PreparationSnapshotRead(spp = { link.read(false) }, ble = { link.read(true) })
                    .read(overBle, ::preparationSnapshotComplete)
            },
            write = { writes += it })

    @Test fun sppPartialThenBleCompletePreparesBothSwitchesWithoutReplyDebt() {
        val link = FakeLink()
        // SPP answers the first read without the firmware switch state; the device then reports
        // each newly written switch on the SPP route.
        link.spp.addAll(listOf(settings(mic = 1), settings(mic = 1, enabled = 1, wake = 0),
            settings(mic = 1, enabled = 1, wake = 1)))
        link.ble.addAll(listOf(settings(mic = 1, enabled = 0, wake = 0)))
        val writes = mutableListOf<String>()
        val result = preparation(link, writes = writes).run()
        assertEquals("SPP 펌웨어 AI·깨우기 설정 재조회 확인 · 실제 호출 이벤트는 별도 확인하세요.", result)
        assertEquals(listOf("set_ai_state", "set_ai_voice_wakeup"), writes)
        assertEquals(0, link.debt())
        assertEquals(0, link.holds)
    }

    @Test fun completenessJudgedInTheMatcherWouldHoldTheCompleteBleReply() {
        val link = FakeLink()
        link.spp.addAll(listOf(settings(mic = 1)))
        link.ble.addAll(listOf(settings(mic = 1, enabled = 0, wake = 0)))
        // The pre-fix shape: the request matcher itself rejects the partial snapshot, so no
        // reply is attributed and the dispatched attempt stays owed for its lease.
        assertNull(link.read(false, ::preparationSnapshotComplete))
        assertEquals(1, link.debt())
        // The complete fallback then arrives while that debt is live and is held, not used.
        assertNull(link.read(true, ::preparationSnapshotComplete))
        assertEquals(1, link.holds)
    }

    @Test fun microphoneConsentOffStopsBeforeAnyWrite() {
        val link = FakeLink()
        link.spp.addAll(listOf(settings(mic = 0, enabled = 0, wake = 0)))
        val writes = mutableListOf<String>()
        val failure = assertThrows(IllegalStateException::class.java) { preparation(link, writes = writes).run() }
        assertEquals("안경 마이크 허용 상태가 꺼져 있거나 미확인입니다. 개인정보 설정을 먼저 확인하세요.", failure.message)
        assertTrue(writes.isEmpty())
        // An explicit OFF is a complete answer: it neither retries the other route nor changes privacy.
        assertEquals(1, link.dispatched)
        assertEquals(0, link.debt())
    }

    @Test fun partialSnapshotOnBothRoutesFailsWithoutAnyWrite() {
        val link = FakeLink()
        link.spp.addAll(listOf(settings(mic = 1)))
        link.ble.addAll(listOf(settings(mic = 1, enabled = 1)))
        val writes = mutableListOf<String>()
        val failure = assertThrows(IllegalStateException::class.java) { preparation(link, writes = writes).run() }
        assertEquals("SPP 필요한 기기 설정 회신 미확인 · 초기화하지 않았습니다.", failure.message)
        assertTrue(writes.isEmpty())
        assertEquals(2, link.dispatched)
        // Each non-empty report was attributed before being judged, so nothing is left owed.
        assertEquals(0, link.debt())
    }

    @Test fun silentSppAttemptKeepsTheBleFallbackUnattributed() {
        val link = FakeLink()
        link.ble.addAll(listOf(settings(mic = 1, enabled = 0, wake = 0)))
        val writes = mutableListOf<String>()
        val failure = assertThrows(IllegalStateException::class.java) { preparation(link, writes = writes).run() }
        assertEquals("SPP 필요한 기기 설정 회신 미확인 · 초기화하지 않았습니다.", failure.message)
        assertTrue(writes.isEmpty())
        // A05 is not bypassed: with no SPP reply the complete BLE report cannot be attributed.
        assertEquals(1, link.holds)
        assertEquals(1, link.debt())
    }

    @Test fun writeWithoutAChangedReadbackStopsTheRemainingPreparation() {
        val link = FakeLink()
        link.spp.addAll(listOf(settings(mic = 1, enabled = 1, wake = 0), settings(mic = 1, enabled = 1, wake = 0)))
        val writes = mutableListOf<String>()
        val failure = assertThrows(IllegalStateException::class.java) { preparation(link, writes = writes).run() }
        assertEquals("voiceWakeup 활성화가 재조회에서 확인되지 않아 나머지 초기화를 중단했습니다.", failure.message)
        assertEquals(listOf("set_ai_voice_wakeup"), writes)
    }

    @Test fun explicitBleRouteReassertsOnlyWakeFromACompleteSnapshot() {
        val link = FakeLink()
        link.ble.addAll(listOf(settings(mic = 1, enabled = 1, wake = 1), settings(mic = 1, enabled = 1, wake = 1)))
        val writes = mutableListOf<String>()
        val result = preparation(link, overBle = true, writes = writes).run()
        assertEquals("BLE 펌웨어 AI·깨우기 설정 재조회 확인 · 실제 호출 이벤트는 별도 확인하세요.", result)
        assertEquals(listOf("set_ai_voice_wakeup"), writes)
        assertEquals(0, link.holds)
    }
}
