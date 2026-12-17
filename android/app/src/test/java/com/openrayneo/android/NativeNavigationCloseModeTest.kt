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

    @Test fun lateValidStartupAfterLocalCloseOnlyLearnsTerminalEncoding() {
        val rejected = session()
        assertNotNull(rejected.closeFrame(2))
        assertNull(rejected.peerEndReason(end()))
        assertTrue(rejected.observeClosingStartupMode(reply(4)))
        assertEquals(1, rejected.peerEndReason(end()))
        assertEquals(NativeNavigationStartup.Session.Phase.ENDED, rejected.phase)
        assertNull(rejected.rejectionCode)
        assertFalse(rejected.startAccepted)
        assertFalse(rejected.glassReady)
        assertNull(rejected.closeFrame(3))

        val accepted = session()
        accepted.closeFrame(2)
        val success = reply(0).copy(json = accepted.parameters.json().put("sid", sid).put("code", 0).toString())
        assertTrue(accepted.observeClosingStartupMode(success))
        assertEquals(1, accepted.peerEndReason(end()))
        assertFalse(accepted.startAccepted)
        assertFalse(accepted.glassReady)
        assertEquals(NativeNavigationStartup.Session.Phase.ENDED, accepted.phase)
    }

    @Test fun closingReadyMustHaveExactProfileRuntimeAndSid() {
        val s = session()
        s.closeFrame(2)
        val ready = ProtocolCodec.Message(4, s.parameters.profileJson().put("sid", sid)
            .put("runtime_version", "1.0").toString(), null, version = 1, mode = 0L)
        assertFalse(s.observeClosingStartupMode(ready.copy(json = s.parameters.profileJson().put("sid", sid).toString())))
        assertFalse(s.observeClosingStartupMode(ready.copy(json = s.parameters.profileJson().put("sid", otherSid)
            .put("runtime_version", "1.0").toString())))
        assertNull(s.peerEndReason(end()))
        assertTrue(s.observeClosingStartupMode(ready))
        assertEquals(1, s.peerEndReason(end()))
        assertFalse(s.glassReady)
        assertFalse(s.startAccepted)
        assertEquals(NativeNavigationStartup.Session.Phase.ENDED, s.phase)
    }

    @Test fun closingStartupRejectsInvalidRepliesAndDoesNotLearnAfterSettledRejection() {
        val s = session()
        assertFalse(s.observeClosingStartupMode(reply(4)))
        s.closeFrame(2)
        for (invalid in listOf(reply(4, otherSid), reply(53), reply(0), reply(4, mode = 1L),
            reply(4).copy(sequence = 1L), reply(4).copy(version = 2), reply(4).copy(audio = byteArrayOf(1)))) {
            assertFalse(s.observeClosingStartupMode(invalid))
            assertNull(s.peerEndReason(end()))
        }
        val alreadyRejected = session()
        alreadyRejected.receive(reply(4, mode = 2L))
        alreadyRejected.closeFrame(2)
        assertFalse(alreadyRejected.observeClosingStartupMode(reply(4)))
        assertNull(alreadyRejected.peerEndReason(end()))
    }

    @Test fun invalidSuccessProfileDoesNotAuthorizeDefaultMode() {
        val s = session()
        s.receive(reply(0))
        assertFalse(s.startAccepted)
        assertNull(s.peerEndReason(end()))
    }
}
