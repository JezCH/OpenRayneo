// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** #805 P3 follow-ups: a correlated peer END that ends the session via
 * receive() must latch its confirmed reason (never guessed from a local
 * close), and the first confirmed reason is pinned against duplicate ENDs. */
class NativeNavigationEndReasonTest {
    private val sid = "00000000-0000-0000-0000-000000000001"
    private val otherSid = "00000000-0000-0000-0000-000000000002"

    private fun session() = NativeNavigationStartup.Session(
        NativeNavigationStartup.Parameters(
            NativeNavigationStartup.Profile.VECTOR_TILE, 1, "ko-KR", "KR", 1, 0,
            "overseas", "test"
        ), sid
    ).also { it.startFrame(1) }

    private fun end(id: String = sid, reason: Int = 2, mode: Long = 2L) =
        ProtocolCodec.Message(3, JSONObject().put("sid", id).put("reason_code", reason).toString(),
            null, version = 1, mode = mode)

    @Test fun peerEndLatchesConfirmedReasonAtEndedTransition() {
        val s = session()
        assertNull(s.confirmedPeerEndReason)
        s.receive(end(reason = 2))
        assertEquals(NativeNavigationStartup.Session.Phase.ENDED, s.phase)
        assertEquals(2, s.confirmedPeerEndReason)
        assertTrue(OfflineNativeRoute.mayRestartAfterEnd(
            checkNotNull(s.confirmedPeerEndReason), true, true))
    }

    @Test fun duplicatePeerEndCannotOverwriteConfirmedReason() {
        val eligibleFirst = session()
        eligibleFirst.receive(end(reason = 2))
        eligibleFirst.receive(end(reason = 5))
        assertEquals(2, eligibleFirst.confirmedPeerEndReason)

        val terminalFirst = session()
        terminalFirst.receive(end(reason = 5))
        terminalFirst.receive(end(reason = 2))
        assertEquals(5, terminalFirst.confirmedPeerEndReason)
        assertFalse(OfflineNativeRoute.mayRestartAfterEnd(
            checkNotNull(terminalFirst.confirmedPeerEndReason), true, true))
    }

    @Test fun localCloseAloneLeavesReasonUnconfirmed() {
        val s = session()
        assertNotNull(s.closeFrame(2))
        assertEquals(NativeNavigationStartup.Session.Phase.ENDED, s.phase)
        assertNull(s.confirmedPeerEndReason)
    }

    @Test fun invalidPeerEndDoesNotLatchConfirmedReason() {
        for (invalid in listOf(
            end(id = otherSid, reason = 2),
            end(reason = 0),
            end(reason = 8),
            end(reason = 17),
            end(reason = 2, mode = 1L)
        )) {
            val s = session()
            s.receive(invalid)
            assertNull("message=$invalid", s.confirmedPeerEndReason)
            assertEquals(NativeNavigationStartup.Session.Phase.STARTING, s.phase)
        }
    }
}
