package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeFinalAsrOrderTest {
    private class H {
        data class Pending(val type: Int, val body: JSONObject, val claim: () -> Boolean, val done: (Result<Unit>) -> Unit)
        val writes = java.util.ArrayDeque<Pending>()
        val sent = mutableListOf<Pair<Int, Int>>()
        val failures = mutableListOf<String>()
        var wakes = 0
        var packets = 0
        var failSync = false
        val transport = GlassesVoiceTransport({ bytes, claim, done ->
            val msg = ProtocolCodec.StreamDecoder().append(bytes).single().decodedMessage
            if (failSync) {
                failSync = false
                throw IllegalStateException("synthetic synchronous write failure")
            }
            writes.add(Pending(msg.type, JSONObject(msg.json.orEmpty()), claim, done))
        }, { wakes++ }, {}, {}, { packets++ }, {}, { failures.add(it) })
        fun peer(type: Int, body: String = "{}") = transport.receive(
            ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0d, 1, type, body)).single())
        fun wake() : String {
            peer(1, """{"rc":1}""")
            return checkNotNull(transport.wakeId)
        }
        fun take(type: Int, rc: Int? = null): Pending {
            assertEquals("only a single next stage is queued", 1, writes.size)
            val item = writes.removeFirst()
            assertEquals(type, item.type)
            if (rc != null) assertEquals(rc, item.body.optInt("rc"))
            assertTrue(item.claim())
            sent.add(item.type to item.body.optInt("rc", -1))
            return item
        }
        fun done(type: Int, rc: Int? = null, success: Boolean = true) =
            take(type, rc).done(if (success) Result.success(Unit) else Result.failure(IllegalStateException("synthetic transport error")))
        fun start(): String {
            val wake = wake()
            transport.start(ConversationSource.NATIVE)
            done(2, 1); done(9, 1)
            return wake
        }
        fun final(wake: String) { transport.asr("question", wake) }
        fun drainAsr() {
            done(4, 1)
            val transcript = take(5)
            assertEquals("question", transcript.body.optString("text"))
            assertTrue(transcript.body.optBoolean("final"))
            transcript.done(Result.success(Unit))
            done(4, 2); done(9, 3)
        }
        fun drainAnswer() {
            done(2, 2); done(9, 3); done(32); done(12)
        }
    }
    @Test fun eachValidFinalStageWaitsForThePreviousWrite() {
        val h = H(); val wake = h.start()
        h.final(wake); h.drainAsr()
        assertTrue(h.writes.isEmpty()); assertTrue(h.failures.isEmpty())
    }
    @Test fun failureAtEveryFinalStageCannotQueueTailOrAnswer() {
        for (errorAt in 0..3) {
            val h = H(); val wake = h.start(); h.final(wake)
            assertTrue(h.transport.reply("fast answer", "question", wake))
            val sequence = listOf(4 to 1, 5 to null, 4 to 2, 9 to 3)
            for ((index, pair) in sequence.withIndex()) {
                h.done(pair.first, pair.second, success = index != errorAt)
                if (index == errorAt) break
            }
            assertTrue(h.writes.isEmpty())
            assertEquals(1, h.failures.size)
            assertFalse(h.transport.reply("retry", "question", wake))
            h.peer(11); assertEquals(1, h.wakes)
        }
    }
    @Test fun failedSocketWriteCannotClaimAlreadyQueuedTailBeforeMainCallback() {
        val h = H(); val wake = h.start(); h.final(wake)
        assertTrue(h.transport.reply("fast answer", "question", wake))
        // RayneoConnection posts the failure to main after the worker throws.
        // A serial worker can reach the next queued write before main observes it.
        val first = h.writes.removeFirst()
        assertEquals(4, first.type)
        assertTrue(first.claim())
        assertTrue("no unconfirmed transcript/answer tail may be admitted",
            h.writes.none { it.claim() })
        first.done(Result.failure(IllegalStateException("socket failed before callback")))
        assertTrue(h.writes.isEmpty())
        assertFalse(h.transport.reply("retry", "question", wake))
    }
    @Test fun synchronousFailureDoesNotQueueTailOrAcceptAnswer() {
        val h = H(); val wake = h.start(); h.failSync = true
        h.final(wake)
        assertEquals(1, h.failures.size)
        assertTrue(h.writes.isEmpty())
        assertFalse(h.transport.reply("answer", "question", wake))
    }
    @Test fun fastAnswerReservesOneReplyAndWaitsForTranscriptTail() {
        val h = H(); val wake = h.start(); h.final(wake)
        assertTrue(h.transport.reply("answer", "question", wake))
        assertFalse(h.transport.reply("duplicate", "question", wake))
        assertFalse(h.transport.hasSubmittedReply(wake))
        h.peer(11); assertEquals(1, h.wakes)
        h.drainAsr(); h.drainAnswer()
        assertTrue(h.transport.hasSubmittedReply(wake))
        h.peer(11); assertEquals(2, h.wakes)
    }
    @Test fun lateOrdinaryAnswerAfterCompletedTranscriptStillWorks() {
        val h=H(); val wake=h.start()
        h.final(wake); h.drainAsr(); assertTrue(h.writes.isEmpty())
        assertTrue(h.transport.reply("normal", "question", wake))
        h.drainAnswer(); h.peer(11); assertEquals(2,h.wakes)
    }
    @Test fun newWakeInvalidatesDeferredTranscriptAndAnswer() {
        val h=H(); val old=h.start(); h.final(old)
        assertTrue(h.transport.reply("old", "question", old))
        val pending=h.take(4,1)
        val next=h.wake(); assertNotEquals(old,next)
        pending.done(Result.success(Unit))
        assertTrue(h.writes.isEmpty())
        assertFalse(h.transport.reply("stale","question",old))
    }
    @Test fun physicalExitInvalidatesDeferredTranscriptAndAnswer() {
        val h=H(); val wake=h.start(); h.final(wake)
        assertTrue(h.transport.reply("old", "question", wake))
        val pending=h.take(4,1)
        h.peer(8,"""{"rc":1}"""); pending.done(Result.success(Unit))
        assertTrue(h.writes.isEmpty()); assertFalse(h.transport.nativeActive)
    }
    @Test fun disconnectedInvalidatesDeferredTranscriptAndAnswer() {
        val h=H(); val wake=h.start(); h.final(wake)
        assertTrue(h.transport.reply("old","question",wake))
        val pending=h.take(4,1); h.transport.disconnected()
        pending.done(Result.success(Unit)); assertTrue(h.writes.isEmpty())
        assertFalse(h.transport.nativeActive)
    }
    @Test fun revokedAnswerAllowanceIsRecheckedAtActualPayloadClaim() {
        val h=H(); val wake=h.start(); h.final(wake)
        var allowed=true
        assertTrue(h.transport.reply("answer","question",wake,responseAllowed={allowed}))
        h.drainAsr(); h.done(2,2); h.done(9,3)
        val payload=h.writes.removeFirst(); assertEquals(32,payload.type)
        allowed=false; assertFalse(payload.claim())
        payload.done(Result.failure(IllegalStateException("revoked")))
        assertTrue(h.writes.isEmpty()); assertFalse(h.transport.hasSubmittedReply(wake))
    }
    @Test fun finalBlocksMoreAudioAndPartialImmediately() {
        val h=H(); val wake=h.start(); h.final(wake)
        val bytes=ProtocolCodec.display(0x0d,1,3,"{}",byteArrayOf(1,2))
        h.transport.receive(ProtocolCodec.StreamDecoder().append(bytes).single())
        h.transport.partial("late",wake)
        assertEquals(0,h.packets)
        h.drainAsr(); assertTrue(h.writes.isEmpty())
    }
    @Test fun legacyReplyWithoutFinalAsrUsesExistingSequence() {
        val h=H(); val wake=h.wake()
        assertTrue(h.transport.reply("answer","question",wake))
        h.drainAnswer(); h.peer(11); assertEquals(2,h.wakes)
    }
}
