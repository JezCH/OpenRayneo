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
}
