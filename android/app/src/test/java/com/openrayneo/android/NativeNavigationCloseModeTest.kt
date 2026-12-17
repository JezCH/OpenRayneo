// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeNavigationCloseModeTest {
    private val sid = "00000000-0000-0000-0000-000000000001"
    private val otherSid = "00000000-0000-0000-0000-000000000002"

    private fun session() = NativeNavigationStartup.Session(
        NativeNavigationStartup.Parameters(
            NativeNavigationStartup.Profile.VECTOR_TILE, 1, "ko-KR", "KR", 1, 0,
            "overseas", "test"
        ), sid
    ).also { it.startFrame(1) }

    private fun reply(code: Int, id: String = sid, mode: Long = 0L) =
        ProtocolCodec.Message(2, JSONObject().put("sid", id).put("code", code).toString(),
            null, version = 1, mode = mode)

    private fun end(id: String = sid, mode: Long = 0L, reason: Int = 1) =
        ProtocolCodec.Message(3, JSONObject().put("sid", id).put("reason_code", reason).toString(),
            null, version = 1, mode = mode)

    @Test fun rejectedDefaultModeStartStillCorrelatesTerminalAfterLocalClose() {
        val s = session()
        s.receive(reply(4))
        assertEquals(NativeNavigationStartup.Session.Phase.REJECTED, s.phase)
        assertFalse(s.startAccepted)
        assertFalse(s.glassReady)
        assertNotNull(s.closeFrame(2))
        assertEquals(NativeNavigationStartup.Session.Phase.ENDED, s.phase)
        assertEquals(1, s.peerEndReason(end()))
        assertFalse(s.startAccepted)
    }

    @Test fun unrelatedOrInvalidRejectionCannotAuthorizeDefaultModeEnd() {
        val wrongSid = session()
        wrongSid.receive(reply(4, otherSid))
        assertNull(wrongSid.peerEndReason(end()))
        val wrongCode = session()
        wrongCode.receive(reply(53))
        assertNull(wrongCode.peerEndReason(end()))
        val wrongSequence = session()
        wrongSequence.receive(reply(4).copy(sequence = 1L))
        assertNull(wrongSequence.peerEndReason(end()))
        val wrongMode = session()
        wrongMode.receive(reply(4, mode = 1L))
        assertNull(wrongMode.peerEndReason(end()))
    }

    @Test fun terminalStillRequiresExactSidVersionSequenceReasonAndJsonOnly() {
        val s = session()
        s.receive(reply(4))
        assertNull(s.peerEndReason(end(otherSid)))
        assertNull(s.peerEndReason(end(reason = 17)))
        assertNull(s.peerEndReason(end().copy(version = 2)))
        assertNull(s.peerEndReason(end().copy(sequence = 1L)))
        assertNull(s.peerEndReason(end().copy(audio = byteArrayOf(1))))
        assertNull(s.peerEndReason(end().copy(mode = 1L)))
    }

    @Test fun explicitModeTwoRejectionDoesNotAuthorizeDefaultMode() {
        val s = session()
        s.receive(reply(4, mode = 2L))
        assertEquals(NativeNavigationStartup.Session.Phase.REJECTED, s.phase)
        assertNull(s.peerEndReason(end()))
        assertEquals(1, s.peerEndReason(end(mode = 2L)))
    }

    @Test fun invalidSuccessProfileDoesNotAuthorizeDefaultMode() {
        val s = session()
        s.receive(reply(0))
        assertFalse(s.startAccepted)
        assertNull(s.peerEndReason(end()))
    }
}
