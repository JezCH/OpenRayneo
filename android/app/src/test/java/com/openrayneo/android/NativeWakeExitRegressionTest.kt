// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The actual transport must keep an already approved normal exit through a
 * broken type-1 control body. A valid replacement or real exit retires it. */
class NativeWakeExitRegressionTest {
    private data class Pending(val type: Int, val rc: Int, val claim: () -> Boolean,
                               val done: (Result<Unit>) -> Unit)
    private class Harness {
        private val pending = ArrayDeque<Pending>()
        val written = mutableListOf<Pair<Int, Int>>()
        val errors = mutableListOf<String>()
        val recoveryResults = mutableListOf<Boolean>()
        var wakes = 0
        val transport = GlassesVoiceTransport({ bytes, claim, done ->
            val m = ProtocolCodec.StreamDecoder().append(bytes).single().decodedMessage
            pending.addLast(Pending(m.type, JSONObject(m.json!!).optInt("rc"), claim, done))
        }, { wakes++ }, {}, {}, {}, {}, { errors += it })

        fun receive(type: Int, json: String?) {
            val bytes = if (json == null) {
                require(type == 1)
                ProtocolCodec.frame(0x0d, 1, byteArrayOf(8, 1, 16, 1))
            } else ProtocolCodec.display(0x0d, 1, type, json)
            transport.receive(ProtocolCodec.StreamDecoder().append(bytes).single())
        }
        fun wake() = receive(1, """{"rc":1}""")

        fun drain() {
            while (pending.isNotEmpty()) {
                val write = pending.removeFirst()
                if (write.claim()) {
                    written += write.type to write.rc
                    write.done(Result.success(Unit))
                } else write.done(Result.failure(IllegalStateException("retired")))
            }
        }
        fun explicitExit() {
            wake()
            transport.declineUnownedWake()
            assertTrue(transport.requestUnclaimedPeerExit { recoveryResults += it })
        }
        fun ownedExit() {
            wake()
            transport.start(ConversationSource.NATIVE)
            drain()
            assertEquals(listOf(2 to 1, 9 to 1), written)
            written.clear()
            transport.stop()
        }
    }

    private fun verifyExplicitExit(body: String?) {
        val h = Harness()
        h.explicitExit()
        val result = runCatching { h.receive(1, body) }
        h.drain()
        assertEquals("body=$body", listOf(7 to 1), h.written)
        assertTrue("invalid wake must not throw", result.isSuccess)
        assertEquals(listOf(true), h.recoveryResults)
        assertEquals(1, h.wakes)
        assertTrue("SPP write is not a peer exit", h.transport.peerVoiceOpen)
        assertTrue(h.errors.isEmpty())
    }

    private fun verifyOwnedExit(body: String?) {
        val h = Harness()
        h.ownedExit()
        val result = runCatching { h.receive(1, body) }
        h.drain()
        assertEquals("body=$body", listOf(2 to 2, 7 to 1), h.written)
        assertTrue(result.isSuccess)
        assertEquals(1, h.wakes)
        assertTrue(h.transport.peerVoiceOpen)
        assertTrue(h.errors.isEmpty())
    }

    @Test fun explicitExitSurvivesOmittedWakeBody() = verifyExplicitExit(null)
    @Test fun explicitExitSurvivesEmptyWakeBody() = verifyExplicitExit("")
    @Test fun explicitExitSurvivesBrokenWakeBody() = verifyExplicitExit("{broken")
    @Test fun explicitExitSurvivesArrayWakeBody() = verifyExplicitExit("[1]")
    @Test fun ownedExitSurvivesOmittedWakeBody() = verifyOwnedExit(null)
    @Test fun ownedExitSurvivesEmptyWakeBody() = verifyOwnedExit("")
    @Test fun ownedExitSurvivesBrokenWakeBody() = verifyOwnedExit("{broken")
    @Test fun ownedExitSurvivesArrayWakeBody() = verifyOwnedExit("[1]")

    @Test fun validNewWakeAndSharedPageStillRetireOldExplicitExit() {
        for (body in listOf("""{"rc":1}""", """{"rc":7,"mode":2}""")) {
            val h = Harness()
            h.explicitExit()
            h.receive(1, body)
            h.drain()
            assertTrue(h.written.isEmpty())
            assertTrue(h.recoveryResults.isEmpty())
        }
    }

    @Test fun peerExitOrDisconnectionRetiresOldOwnedExit() {
        for (disconnect in listOf(false, true)) {
            val h = Harness()
            h.ownedExit()
            if (disconnect) h.transport.disconnected() else h.receive(8, """{"rc":1}""")
            h.drain()
            assertFalse(h.written.any { it.first == 7 })
            assertFalse(h.transport.peerVoiceOpen)
        }
    }

    @Test fun fractionalWakeDoesNotCancelExplicitExit() =
        verifyExplicitExit("""{"rc":1.5,"mode":1}""")

    @Test fun overflowingWakeDoesNotCancelOwnedExit() =
        verifyOwnedExit("""{"rc":4294967297,"mode":1}""")

    @Test fun invalidModeDoesNotCancelExplicitExit() =
        verifyExplicitExit("""{"rc":1,"mode":2.5}""")

    @Test fun malformedFieldTypesDoNotCancelOwnedExit() {
        for (body in listOf("""{"rc":true}""", """{"rc":"invalid"}""", """{"rc":1,"mode":[]}"""))
            verifyOwnedExit(body)
    }

    @Test fun malformedWakeDoesNotOpenCaptureOrExposeDecodedWake() {
        for (body in listOf("""{"rc":1.5}""", """{"rc":4294967297}""", """{"rc":"1.25"}""",
            """{"rc":1,"mode":2.5}""", """{"rc":7,"mode":2.25}""")) {
            val message = ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0d,1,1,body)).single()
            assertNull(StockAssistantWake.decode(message.decodedMessage))
            val h = Harness()
            h.receive(1,body)
            h.drain()
            assertEquals(0,h.wakes)
            assertFalse(h.transport.peerVoiceOpen)
        }
    }

    @Test fun validIntegralAndMissingFieldsKeepExistingMeaning() {
        for ((body, expected) in listOf(
            """{"rc":1}""" to StockAssistantWake(1,0),
            """{"rc":"6","mode":"2"}""" to StockAssistantWake(6,2),
            """{"rc":7.0,"mode":2.0}""" to StockAssistantWake(7,2),
            """{"rc":8,"mode":0}""" to StockAssistantWake(8,0),
            """{"rc":null,"mode":null}""" to StockAssistantWake(0,0),
            """{}""" to StockAssistantWake(0,0)
        )) {
            val message = ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0d,1,1,body)).single()
            assertEquals(expected,StockAssistantWake.decode(message.decodedMessage))
        }
    }
}
