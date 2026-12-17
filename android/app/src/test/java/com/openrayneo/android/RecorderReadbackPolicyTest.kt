// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

/** An unread glasses recorder (0x0e) must never read as "free", and one lost reply
 * must not disable the stock start gate for the whole connection. */
class RecorderReadbackPolicyTest {
    @Test fun unknownIsNeitherFreeNorOccupied() {
        assertEquals(RecorderReadbackPolicy.Admission.UNCONFIRMED, RecorderReadbackPolicy.admission(NativeRecorderState.UNKNOWN))
        assertEquals(RecorderReadbackPolicy.Admission.FREE, RecorderReadbackPolicy.admission(NativeRecorderState.IDLE))
        assertEquals(RecorderReadbackPolicy.Admission.OCCUPIED, RecorderReadbackPolicy.admission(NativeRecorderState.RECORDING))
        assertEquals(RecorderReadbackPolicy.Admission.OCCUPIED, RecorderReadbackPolicy.admission(NativeRecorderState.PAUSED))
        assertFalse(NativeRecorderState.UNKNOWN.confirmed)
        assertFalse(NativeRecorderState.UNKNOWN.occupied)
        assertTrue(NativeRecorderState.IDLE.confirmed && NativeRecorderState.RECORDING.confirmed)
    }
    @Test fun deviceReportDecodingIsUnchanged() {
        assertEquals(NativeRecorderState.RECORDING, NativeRecorderState.from(1))
        assertEquals(NativeRecorderState.PAUSED, NativeRecorderState.from(2))
        assertEquals(NativeRecorderState.IDLE, NativeRecorderState.from(3))
        assertEquals(NativeRecorderState.UNKNOWN, NativeRecorderState.from(0))
        assertEquals(NativeRecorderState.UNKNOWN, NativeRecorderState.from(9))
        assertEquals(NativeRecorderState.UNKNOWN, NativeRecorderState.from(null))
    }
    @Test fun readbackIsBoundedAndStopsOnAConfirmedState() {
        assertEquals(2_000L, RecorderReadbackPolicy.nextDelayMs(NativeRecorderState.UNKNOWN, 0))
        assertEquals(5_000L, RecorderReadbackPolicy.nextDelayMs(NativeRecorderState.UNKNOWN, 1))
        assertEquals(12_000L, RecorderReadbackPolicy.nextDelayMs(NativeRecorderState.UNKNOWN, 2))
        assertNull(RecorderReadbackPolicy.nextDelayMs(NativeRecorderState.UNKNOWN, 3))
        assertNull(RecorderReadbackPolicy.nextDelayMs(NativeRecorderState.UNKNOWN, -1))
        assertEquals(19_000L, RecorderReadbackPolicy.exhaustedAfterMs)
        listOf(NativeRecorderState.IDLE, NativeRecorderState.RECORDING, NativeRecorderState.PAUSED).forEach {
            assertNull(RecorderReadbackPolicy.nextDelayMs(it, 0))
        }
    }

    @Test fun anExhaustedReadIsNotStillReading() {
        assertEquals(RecorderReadbackPolicy.Standing.READING,
            RecorderReadbackPolicy.standing(NativeRecorderState.UNKNOWN, scheduled = true))
        assertEquals(RecorderReadbackPolicy.Standing.UNREAD,
            RecorderReadbackPolicy.standing(NativeRecorderState.UNKNOWN, scheduled = false))
        assertEquals(RecorderReadbackPolicy.Standing.CONFIRMED,
            RecorderReadbackPolicy.standing(NativeRecorderState.IDLE, scheduled = false))
        // The screen must not claim a read that is not running once the sequence has ended.
        val reading = RecorderReadbackPolicy.waitReason(NativeRecorderState.UNKNOWN, scheduled = true)
        val unread = RecorderReadbackPolicy.waitReason(NativeRecorderState.UNKNOWN, scheduled = false)
        assertTrue(reading.startsWith("안경 녹음 상태 확인"))
        assertTrue(unread.startsWith("안경 녹음 상태 미확인"))
        assertFalse(unread.contains("다시 읽는 중"))
        assertTrue(unread.contains("다시 시도"))
    }

    @Test fun markerRequestsKeepExplicitAndLegacyUuidSeparate() {
        val id = "current-uuid"
        assertTrue(NativeMarkerPolicy.ownsRequest(1, id, id, true))
        assertTrue(NativeMarkerPolicy.ownsRequest(1, id, id, false)) // existing code3 path
        for (missing in listOf(null, "")) {
            assertTrue(NativeMarkerPolicy.ownsRequest(1, missing, id, true))
            assertFalse(NativeMarkerPolicy.ownsRequest(1, missing, id, false))
        }
        for (malformed in listOf(" ", "other-uuid", 42, true, org.json.JSONObject.NULL)) {
            assertFalse(NativeMarkerPolicy.ownsRequest(1, malformed, id, true))
            assertFalse(NativeMarkerPolicy.ownsRequest(1, malformed, id, false))
        }
        for (action in listOf(null, 2, "1", 1.0)) {
            assertFalse(NativeMarkerPolicy.ownsRequest(action, id, id, true))
        }
    }

    @Test fun aWaitingStartAsksAgainInsideItsOwnBudget() {
        // The automatic sequence for the connection may be spent; a waiting start has its own,
        // bounded budget, and it never turns into a poll.
        assertEquals(2_000L, RecorderReadbackPolicy.startWaitDelayMs(0))
        assertEquals(6_000L, RecorderReadbackPolicy.startWaitDelayMs(1))
        assertEquals(10_000L, RecorderReadbackPolicy.startWaitDelayMs(2))
        assertNull(RecorderReadbackPolicy.startWaitDelayMs(3))
        assertNull(RecorderReadbackPolicy.startWaitDelayMs(-1))
        assertEquals(RecorderReadbackPolicy.MAX_START_WAIT_READS, 3)
    }
}
