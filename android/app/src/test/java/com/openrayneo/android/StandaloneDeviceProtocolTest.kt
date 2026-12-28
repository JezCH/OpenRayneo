// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class StandaloneDeviceProtocolTest {
    @Test fun stock609HostSnapshotUsesVerifiedVersionsAndOnlyImplementedFeatures() {
        val expected = linkedMapOf(
            "app.navigation.main" to "1.0.0.0",
            "app.aisubtitle.segment" to "1.0.0.1",
            "app.conversationassist.main" to "1.0.0.1",
            "app.recorder.isolation" to "1.0.0.0")
        val all = buildHostCapabilitySnapshot(true, true, true, true)
        assertEquals(expected, all)
        assertEquals(emptyMap<String, String>(), buildHostCapabilitySnapshot(false, false, false, false))
        assertEquals(mapOf("app.recorder.isolation" to "1.0.0.0"),
            buildHostCapabilitySnapshot(false, false, false, true))
        assertEquals(expected - "app.aisubtitle.segment" - "app.conversationassist.main",
            buildHostCapabilitySnapshot(true, false, false, true))
        assertFalse(all.containsKey("app.workpal.main"))
        assertFalse(all.containsKey("app.muse.main"))
        for (reply in listOf(true, false)) {
            val bytes = ProtocolCodec.hostCapabilities(1, reply, all)
            val decoded = ProtocolCodec.StreamDecoder().append(bytes).single()
            assertEquals(expected, checkNotNull(ProtocolCodec.decodeCapabilities(decoded)).capabilities)
            // Existing BLE single-chunk fallback must account for the entire frame.
            assertEquals(if (reply) 198 else 187, bytes.size)
            assertTrue(bytes.size > 160 - 3)
            assertTrue(bytes.size <= 512 - 3)
        }
    }

    @Test fun singingCanJoinTwoExactCurrentCueFinalsWithoutSearchingOtherSongs() {
        val timeline = TimedLyrics.parse("[00:01] 푸른 하늘 위로 날아가\n[00:02] 새로운 아침을 기다려\n[00:03] 멀리 있는 별을 바라봐")
        val start = timeline.singingCues[0].byteOffset
        val next = timeline.singingCues[1].byteOffset
        fun tracker() = TimedLyrics.SingingTracker(timeline, start)
        val split = tracker()
        assertNull(split.matchFinal("푸른 하늘", 100L))
        assertEquals(next, split.matchFinal("위로 날아가", 1_200L)?.byteOffset)
        assertEquals(timeline.singingCues[2].byteOffset, split.matchFinal("새로운 아침을 기다려", 2_000L)?.byteOffset)
        val stale = tracker()
        assertNull(stale.matchFinal("푸른 하늘", 100L))
        assertNull(stale.matchFinal("위로 날아가", 4_101L))
        val unrelated = tracker()
        assertNull(unrelated.matchFinal("푸른 하늘", 100L))
        assertNull(unrelated.matchFinal("일상 대화", 200L))
        assertNull(unrelated.matchFinal("위로 날아가", 300L))
        val seek = tracker()
        assertNull(seek.matchFinal("푸른 하늘", 100L))
        seek.seek(start)
        assertNull(seek.matchFinal("위로 날아가", 200L))
        val duplicate = tracker()
        assertNull(duplicate.matchFinal("푸른 하늘", 100L))
        assertNull(duplicate.matchFinal("푸른 하늘", 200L))
        assertNull(duplicate.matchFinal("위로 날아가", 300L))
        val reversed = tracker()
        assertNull(reversed.matchFinal("푸른 하늘", 200L))
        assertNull(reversed.matchFinal("위로 날아가", 100L))
        val repeated = TimedLyrics.parse("[00:01] 푸른 하늘 위로 날아가\n[00:02] 푸른 하늘 위로 날아가\n[00:03] 새로운 아침을 기다려")
        val ambiguous = TimedLyrics.SingingTracker(repeated, repeated.singingCues[0].byteOffset)
        assertNull(ambiguous.matchFinal("푸른 하늘", 100L))
        assertNull(ambiguous.matchFinal("위로 날아가", 200L))
        val joined = tracker()
        assertEquals(timeline.singingCues[2].byteOffset,
            joined.matchFinal("푸른 하늘 위로 날아가 새로운 아침을 기다려", 100L)?.byteOffset)
        assertNull(joined.matchFinal("푸른 하늘 위로 날아가 새로운 아침을 기다려", 200L))
        val repeatedPair = TimedLyrics.parse("[00:01] 푸른 하늘 위로 날아가\n[00:02] 새로운 아침을 기다려\n[00:03] 다른 노래를 부르는 밤\n[00:04] 푸른 하늘 위로 날아가\n[00:05] 새로운 아침을 기다려")
        assertNull(TimedLyrics.SingingTracker(repeatedPair, repeatedPair.singingCues[0].byteOffset)
            .matchFinal("푸른 하늘 위로 날아가 새로운 아침을 기다려", 100L))
        val wrongAnchor = tracker()
        assertNull(wrongAnchor.matchFinal("새로운 아침을 기다려 멀리 있는 별을 바라봐", 100L))
        val oneCueConflict = TimedLyrics.parse("[00:01] 푸른 하늘 위로 날아가\n[00:02] 새로운 아침을 기다려\n[00:03] 멀리 있는 별을 바라봐\n[00:04] 푸른 하늘 위로 날아가 새로운 아침을 기다려")
        assertNull(TimedLyrics.SingingTracker(oneCueConflict, oneCueConflict.singingCues[0].byteOffset)
            .matchFinal("푸른 하늘 위로 날아가 새로운 아침을 기다려", 100L))
        val bundle = TimedLyrics.bundle("[00:01] 푸른 하늘 위로 날아가\n[00:02] 새로운 아침을 기다려",
            TimedLyrics.Mode.TRANSLATED, "[00:01] blue sky and fly away\n[00:02] wait for morning").timeline
        val translated = TimedLyrics.SingingTracker(bundle, bundle.singingCues[0].byteOffset)
        assertNull(translated.matchFinal("blue sky", 100L))
        assertNull(translated.matchFinal("and fly away", 200L))
    }


    @Test fun multilingualLyricsKeepPrimaryTimeAndExactUtf8Offsets() {
        val raw = "[00:01.00] 첫 번째\n[00:02.00] 두 번째\n[00:03.00] 세 번째"
        val translation = "[00:01.00] first\n[00:02.20] second\n[00:08.00] unmatched"
        val pronunciation = "[00:01.00] cheot\n[00:03.00] se"
        val bundle = TimedLyrics.bundle(raw, TimedLyrics.Mode.ALL, translation, pronunciation)
        assertEquals(TimedLyrics.Coverage(2, 3, 1), bundle.translation)
        assertEquals(TimedLyrics.Coverage(2, 3, 0), bundle.pronunciation)
        assertEquals("·", bundle.timeline.cueAt(999).text)
        assertEquals("첫 번째\ncheot\nfirst", bundle.timeline.cueAt(1000).text)
        assertEquals("두 번째\nsecond", bundle.timeline.cueAt(2200).text)
        assertEquals("세 번째\nse", bundle.timeline.cueAt(3000).text)
        for (cue in bundle.timeline.cues) {
            val bytes = bundle.timeline.text.toByteArray(Charsets.UTF_8)
            assertEquals(cue.text, bytes.copyOfRange(cue.byteOffset,
                cue.byteOffset + cue.text.toByteArray(Charsets.UTF_8).size).toString(Charsets.UTF_8))
        }
        val ambiguous = TimedLyrics.bundle("[00:01.00] A\n[00:01.40] B\n[00:03.00] C",
            TimedLyrics.Mode.TRANSLATED, "[00:01.20] unclear\n[00:03.00] clear")
        assertEquals(TimedLyrics.Coverage(1, 3, 1), ambiguous.translation)
        assertEquals("A", ambiguous.timeline.cueAt(1000).text)
        assertEquals("B", ambiguous.timeline.cueAt(1400).text)
        assertTrue(runCatching { TimedLyrics.bundle(raw, TimedLyrics.Mode.TRANSLATED, "[00:08.00] no match") }.isFailure)
        assertEquals(TimedLyrics.parse(raw).text, TimedLyrics.bundle(raw, TimedLyrics.Mode.ORIGINAL, "ignored").timeline.text)
    }

    @Test fun mediaSearchPreservesLiteralQueriesAndOnlyStructuresExplicitLabels() {
        val p = LocalMediaPolicy
        assertEquals(LocalMediaPolicy.SearchSpec("아이유의 밤편지"), p.searchSpec("아이유의 밤편지"))
        assertEquals(LocalMediaPolicy.SearchSpec("A / B (Live)"), p.searchSpec("A / B (Live)"))
        assertEquals(LocalMediaPolicy.SearchSpec("아이유", artist = "아이유"), p.searchSpec("가수: 아이유"))
        assertEquals(LocalMediaPolicy.SearchSpec("밤편지 (Live)", title = "밤편지 (Live)"), p.searchSpec("곡: 밤편지 (Live)"))
        val exact = LocalMediaPolicy.SearchSpec("아이유 밤편지", artist = "아이유", title = "밤편지")
        assertEquals(exact, p.searchSpec("가수: 아이유 / 곡: 밤편지"))
        assertEquals(exact, p.searchSpec("가수：아이유/곡：밤편지"))
        assertEquals(exact, p.searchTarget("음악 검색 재생 가수: 아이유 / 곡: 밤편지")?.let(p::searchSpec))
        assertNull(p.searchSpec("가수: "))
        assertNull(p.searchSpec("가수: 아이유 / 곡: "))
        assertNull(p.searchSpec("곡: 밤편지 / 가수: 아이유"))
        assertNull(p.searchSpec("가수: 아이유 / 곡: 밤편지 / 곡: 다른곡"))
        assertNull(p.searchTarget("음악 검색 재생 가수: 아이유 / 곡: 밤편지 하지 마"))
        assertNull(p.parse("음악 검색 재생 가수: 아이유 / 곡: "))
        assertNull(p.parse("아이유의 밤편지"))
    }

    @Test fun mediaClockNeverRewindsToAnExpiredOrInvalidPlayingSample() {
        fun position(base: Long = 1_000L, duration: Long = 600_000L, playing: Boolean = true,
                     observedAt: Long = 10_000L, now: Long = 12_000L, speed: Float = 1f) =
            LocalMediaPolicy.playbackPosition(base, duration, playing, observedAt, now, speed)
        assertEquals(3_000L, position())
        assertEquals(5_000L, position(speed = 2f))
        assertEquals(1_000L, position(playing = false, now = 310_001L))
        assertEquals(1_000L, position(speed = 0f))
        assertEquals(2_500L, position(duration = 2_500L))
        assertEquals(301_000L, position(now = 310_000L))
        assertEquals(-1L, position(now = 310_001L))
        assertEquals(-1L, position(observedAt = 0L))
        assertEquals(-1L, position(now = 9_999L))
        assertEquals(-1L, position(speed = Float.NaN))
        assertEquals(-1L, position(speed = Float.POSITIVE_INFINITY))
        assertEquals(-1L, position(speed = -1f))
        assertEquals(-1L, position(base = -1L))
        // A fresh seek is authoritative even when it moves backward.
        assertEquals(100L, position(base = 100L, observedAt = 12_000L))
    }


    @Test fun nativeAnswerRejectsLateMicAndWaitsForPeerCompletion() {
        val p = NativeAnswerTurnPolicy
        assertTrue(p.acceptAudio(true, "wake1", null, false))
        assertFalse(p.acceptAudio(true, "wake1", "wake1", false))
        assertFalse(p.acceptAudio(true, "wake1", "wake1", true))
        assertFalse(p.acceptAudio(true, "wake1", null, true))
        // Reply correlation/one-shot completion is tested on NativeReplyCompletion.
        assertTrue(p.acceptAudio(true, "wake2", null, false))
        assertFalse(p.acceptAudio(false, "wake2", null, false))
        assertFalse(p.acceptAudio(true, null, null, false))
    }
    @Test fun nativeReplyCompletionNeedsAllWritesAndOnePeerSignal() {
        val reply = NativeReplyCompletion("wake-1")
        assertFalse(reply.peerCompleted("old"))
        assertFalse(reply.peerCompleted(""))
        assertFalse(reply.peerCompleted("wake1"))
        assertFalse(reply.allWritten)
        for (type in listOf(2, 9, 32)) assertFalse(reply.written(type, true))
        assertFalse(reply.allWritten)
        assertFalse(reply.written(12, true)) // premature same-SID signal was not latched
        assertTrue(reply.allWritten)
        assertTrue(reply.peerCompleted("wake1"))
        assertFalse(reply.peerCompleted("wake1"))
        assertFalse(reply.written(12, true))
        val legacy = NativeReplyCompletion("wake-2")
        for (type in listOf(2, 9, 32, 12)) assertFalse(legacy.written(type, true))
        assertTrue(legacy.peerCompleted(""))
        assertFalse(legacy.peerCompleted(""))
    }
    @Test fun nativePeerExitBeforeCaptureClosesWakeWithoutStoppingOtherAudio() {
        val ledger = NativeWakeOwnership()
        var uncaptured = 0
        var nativeEnds = 0
        lateinit var transport: GlassesVoiceTransport
        transport = GlassesVoiceTransport({ _, claim, done -> if (claim()) done(Result.success(Unit)) },
            { ledger.arrive(transport.wakeId!!, 100L) }, {}, { if (it) nativeEnds++ }, {}, {}, { fail(it) },
            uncapturedPeerExit = { uncaptured++; ledger.peerExit() })
        fun peer(type: Int, json: String = "{}") {
            transport.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0d, 1, type, json)).single())
        }
        peer(1, """{"rc":1}""")
        val first = transport.wakeId!!
        assertTrue(ledger.beginOpening(first, 110L))
        peer(8)
        assertEquals(1, uncaptured)
        assertFalse(ledger.capture(first, 120L))
        assertFalse(transport.peerVoiceOpen)
        peer(8)
        assertEquals(1, uncaptured)
        transport.start(ConversationSource.ALWAYS_ON)
        peer(1, """{"rc":1}""")
        peer(8)
        assertEquals(2, uncaptured)
        assertEquals(0, nativeEnds)
        assertEquals(ConversationSource.ALWAYS_ON, transport.source)
    }
    @Test fun refusedNewWakeCanReleaseClaimWhileOldNativeCaptureDrains() {
        val writes = mutableListOf<Pair<Int, Int>>()
        val transport = GlassesVoiceTransport({ bytes, claim, done ->
            if (claim()) {
                val m = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(bytes).single().payload)
                writes += m.type to org.json.JSONObject(m.json!!).optInt("rc", -1)
                done(Result.success(Unit))
            }
        }, {}, {}, {}, {}, {}, { fail(it) })
        fun wake() {
            transport.receive(ProtocolCodec.StreamDecoder().append(
                ProtocolCodec.display(0x0d, 1, 1, """{"rc":1}""")).single())
        }
        wake()
        val old = transport.wakeId!!
        transport.start(ConversationSource.NATIVE)
        assertFalse(transport.releaseUnclaimedWake(old))
        wake()
        val refused = transport.wakeId!!
        assertFalse(transport.releaseUnclaimedWake(old))
        assertTrue(transport.releaseUnclaimedWake(refused))
        assertFalse(transport.nativeActive)
        assertTrue(transport.peerVoiceOpen) // local refusal is not physical exit
        assertNull(transport.wakeId)
        val before = writes.toList()
        transport.stop()
        assertEquals(before, writes) // retired local teardown sends no stop to peer
        assertNull(transport.source)
        wake()
        val current = transport.wakeId!!
        transport.start(ConversationSource.NATIVE)
        assertFalse(transport.releaseUnclaimedWake(refused))
        assertTrue(transport.ownsCurrentNativeCapture())
        assertEquals(current, transport.wakeId)
    }
    @Test fun stockExitRequiresParsedBodyBeforeRetiringPeerPage() {
        var exits = 0
        val transport = GlassesVoiceTransport({ _, claim, done -> if (claim()) done(Result.success(Unit)) },
            {}, {}, {}, {}, {}, { fail(it) }, uncapturedPeerExit = { exits++ })
        fun peer(type: Int, json: String) =
            ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0d, 1, type, json)).single()
        transport.receive(peer(1, """{"rc":1}"""))
        assertTrue(transport.releaseUnclaimedWake())
        val offer = checkNotNull(transport.unclaimedPeerExitOffer)
        val absent = ProtocolCodec.Frame(0x0d, 1, byteArrayOf(8, 1, 16, 8))
        val invalid = listOf(absent) + listOf("", "null", "[]", "{", """{"rc":"bad"}""",
            """{"rc":1.5}""", """{"rc":true}""").map { peer(8, it) }
        for (frame in invalid) {
            assertNull(StockAssistantExit.decode(frame.decodedMessage))
            transport.receive(frame)
            assertTrue(transport.peerVoiceOpen)
            assertEquals(offer, transport.unclaimedPeerExitOffer)
            assertEquals(0, exits)
        }
        val valid = peer(8, "{}")
        assertEquals(0, StockAssistantExit.decode(valid.decodedMessage))
        transport.receive(valid)
        assertFalse(transport.peerVoiceOpen)
        assertEquals(1, exits)
        for (code in listOf(1, 2, 15, 28, 99)) {
            transport.receive(peer(1, """{"rc":1}"""))
            assertTrue(transport.releaseUnclaimedWake())
            val terminal = peer(8, """{"rc":$code}""")
            assertEquals(code, StockAssistantExit.decode(terminal.decodedMessage))
            transport.receive(terminal)
            assertFalse(transport.peerVoiceOpen)
        }
        assertEquals(6, exits)
    }

    @Test fun explicitRecoveryExitIsOnceOnlyAndNeverInventsPeerExit() {
        data class Pending(val frame: ByteArray, val claim: () -> Boolean, val done: (Result<Unit>) -> Unit)
        val writes = mutableListOf<Pending>()
        var exits = 0
        var completed = 0
        val transport = GlassesVoiceTransport({ frame, claim, done -> writes += Pending(frame, claim, done) },
            {}, {}, {}, {}, {}, { fail(it) }, uncapturedPeerExit = { exits++ })
        fun peer(type: Int, json: String = "{}") {
            transport.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0d, 1, type, json)).single())
        }
        peer(1, """{"rc":1}""")
        assertFalse(transport.canRequestUnclaimedPeerExit)
        assertTrue(transport.releaseUnclaimedWake())
        assertTrue(transport.canRequestUnclaimedPeerExit)
        assertTrue(transport.requestUnclaimedPeerExit { assertTrue(it); completed++ })
        assertFalse(transport.requestUnclaimedPeerExit { fail("duplicate") })
        val sent = writes.single()
        val frame = ProtocolCodec.StreamDecoder().append(sent.frame).single()
        assertEquals(0x0d, frame.protocol)
        assertEquals(7, frame.decodedMessage.type)
        assertEquals(1, org.json.JSONObject(frame.decodedMessage.json!!).getInt("rc"))
        assertTrue(sent.claim())
        sent.done(Result.success(Unit))
        assertEquals(1, completed)
        assertTrue(transport.peerVoiceOpen)
        assertFalse(transport.nativeActive)
        assertEquals(0, exits)
        peer(8, """{"rc":1}""")
        assertEquals(1, exits)
        assertFalse(transport.peerVoiceOpen)
        assertFalse(transport.canRequestUnclaimedPeerExit)
    }

    @Test fun queuedRecoveryCannotCrossWakeSharedActivityPeerExitOrLink() {
        for (boundary in listOf("wake", "shared", "exit", "link", "external", "other-audio")) {
            val claims = mutableListOf<() -> Boolean>()
            val callbacks = mutableListOf<(Result<Unit>) -> Unit>()
            val transport = GlassesVoiceTransport({ _, claim, done -> claims += claim; callbacks += done },
                {}, {}, {}, {}, {}, { fail(it) })
            fun peer(type: Int, json: String = "{}") {
                transport.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0d, 1, type, json)).single())
            }
            peer(1, """{"rc":1}""")
            transport.releaseUnclaimedWake()
            assertTrue(transport.requestUnclaimedPeerExit { fail("stale completion") })
            when (boundary) {
                "wake" -> peer(1, """{"rc":1}""")
                "shared" -> peer(1, """{"rc":7,"mode":2}""")
                "exit" -> peer(8)
                "link" -> transport.disconnected()
                "external" -> transport.invalidateUnclaimedPeerExit()
                "other-audio" -> transport.start(ConversationSource.ALWAYS_ON)
            }
            assertFalse(boundary, claims.first()())
            callbacks.first()(Result.success(Unit))
            assertFalse(boundary, transport.canRequestUnclaimedPeerExit)
        }
    }

    @Test fun recoveryRejectsStaleOfferAndDoesNotRetryUncertainWrite() {
        var writes = 0
        val transport = GlassesVoiceTransport({ _, claim, done ->
            assertTrue(claim()); writes++
            done(Result.failure(IllegalStateException("uncertain write")))
        }, {}, {}, {}, {}, {}, { fail(it) })
        fun wake() {
            transport.receive(ProtocolCodec.StreamDecoder().append(
                ProtocolCodec.display(0x0d, 1, 1, """{"rc":1}""")).single())
            assertTrue(transport.releaseUnclaimedWake())
        }
        wake()
        val old = checkNotNull(transport.unclaimedPeerExitOffer)
        wake()
        val current = checkNotNull(transport.unclaimedPeerExitOffer)
        assertNotEquals(old, current)
        assertFalse(transport.requestUnclaimedPeerExit(old) { fail("stale offer") })
        assertTrue(transport.requestUnclaimedPeerExit(current) { assertFalse(it) })
        assertEquals(1, writes)
        assertTrue(transport.peerVoiceOpen)
        assertNull(transport.unclaimedPeerExitOffer)
        assertFalse(transport.requestUnclaimedPeerExit(current) { fail("retry") })
    }

    @Test fun stockSharedCaptionWakeDoesNotReplaceOrdinaryAssistantOrMatchingHeldMenu() {
        fun request(code: Int, mode: Int) = StockAssistantWake.decode(
            ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0d, 1, 1,
                """{"rc":$code,"mode":$mode}""")).single().decodedMessage)!!
        for (code in 1..6) {
            assertTrue(request(code, 2).admitsExistingAssistant)
            assertFalse(request(code, 2).preservesHeldMenu(0x13))
        }
        assertFalse(request(7, 2).admitsExistingAssistant)
        assertTrue(request(7, 2).preservesHeldMenu(0x13))
        assertFalse(request(7, 2).preservesHeldMenu(0x17))
        assertFalse(request(7, 2).preservesHeldMenu(null))
        for (mode in listOf(0, 1, 3, 99)) assertFalse(request(7, mode).preservesHeldMenu(0x13))
        assertFalse(request(8, 2).admitsExistingAssistant)
    }

    @Test fun nativeTypeThreeUsesBinaryWithoutJsonButStillRequiresCurrentCapture() {
        var wakes = 0
        val packets = mutableListOf<ByteArray>()
        val transport = GlassesVoiceTransport({ _, claim, done -> if (claim()) done(Result.success(Unit)) },
            { wakes++ }, {}, {}, { packets.add(it) }, {}, { fail(it) })
        fun peer(type: Int, json: String, bytes: ByteArray? = null) {
            transport.receive(ProtocolCodec.StreamDecoder().append(
                ProtocolCodec.display(0x0d, 1, type, json, bytes)).single())
        }
        val packet = byteArrayOf(1, 2, 3)
        // Same classifier used by the FULL-transition held-wake path. An early
        // audio packet is not a control that may invalidate an authenticated wake.
        fun decoded(type: Int, json: String, bytes: ByteArray? = null) =
            ProtocolCodec.StreamDecoder().append(
                ProtocolCodec.display(0x0d, 1, type, json, bytes)).single().decodedMessage
        assertTrue(StockAssistantWake.isAudio(decoded(3, "", packet)))
        assertTrue(StockAssistantWake.isAudio(decoded(3, "opaque metadata", packet)))
        for (type in listOf(1, 8, 11, 161, 163, 165))
            assertFalse(StockAssistantWake.isAudio(decoded(type, "{}")))
        peer(3, "", packet)
        assertTrue(packets.isEmpty())
        peer(1, """{"rc":1}""")
        val id = checkNotNull(transport.wakeId)
        transport.start(ConversationSource.NATIVE)
        peer(1, """{"rc":7,"mode":2}""")
        assertEquals(1, wakes)
        assertEquals(id, transport.wakeId)
        peer(3, "", packet)
        peer(3, "{}", packet)
        peer(3, "opaque metadata", packet)
        peer(3, "", byteArrayOf())
        assertEquals(3, packets.size)
        packets.forEach { assertArrayEquals(packet, it) }
        transport.asr("finished", id)
        peer(3, "", packet)
        assertEquals(3, packets.size)
        peer(8, "{}")
        peer(3, "", packet)
        assertEquals(3, packets.size)
    }

    @Test fun nativeTransportReplayOldExitThenNewWakeBeforeCaptureStop() {
        val writes = mutableListOf<Pair<Int, Int>>()
        var exits = 0
        var packets = 0
        val transport = GlassesVoiceTransport({ bytes, claim, done ->
            if (claim()) {
                val m = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(bytes).single().payload)
                writes += m.type to org.json.JSONObject(m.json!!).optInt("rc", -1)
                done(Result.success(Unit))
            }
        }, {}, {}, { if (it) exits++ }, { packets++ }, {}, { fail(it) })
        fun peer(type: Int, json: String = "{}", audio: ByteArray? = null) {
            transport.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0d, 1, type, json, audio)).single())
        }
        peer(1, """{"rc":1}""")
        val oldWake = transport.wakeId
        transport.start(ConversationSource.NATIVE)
        peer(8)
        assertEquals(1, exits)
        peer(1, """{"rc":1}""")
        val newWake = transport.wakeId
        assertNotEquals(oldWake, newWake)
        peer(3, audio = byteArrayOf(1))
        assertEquals("new wake cannot feed the old decoder", 0, packets)
        val before = writes.toList()
        transport.stop() // deferred teardown of the old capture
        assertEquals(before, writes)
        assertEquals(newWake, transport.wakeId)
        assertTrue(transport.nativeActive)
        assertTrue(transport.peerVoiceOpen)
        assertNull(transport.source)
        transport.start(ConversationSource.NATIVE)
        assertTrue(transport.ownsCurrentNativeCapture())
        peer(3, audio = byteArrayOf(1))
        assertEquals(1, packets)
        transport.stop()
        assertEquals(listOf(2 to 2, 7 to 1), writes.takeLast(2))
        assertFalse(transport.nativeActive)
        assertTrue(transport.peerVoiceOpen) // local stop is not a physical exit
        val stopped = writes.toList()
        transport.stop()
        assertEquals(stopped, writes)
        peer(8)
        assertFalse(transport.peerVoiceOpen)
    }
    @Test fun ownedNormalExitSurvivesStartingAnotherAudioSourceBeforeSppDrains() {
        data class Pending(val type: Int, val claim: () -> Boolean)
        val writes = java.util.ArrayDeque<Pending>()
        val transport = GlassesVoiceTransport({ bytes, claim, _ ->
            val m = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(bytes).single().payload)
            writes.addLast(Pending(m.type, claim))
        }, {}, {}, {}, {}, {}, { fail(it) })
        fun peer(type: Int, json: String = "{}") {
            transport.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0d, 1, type, json)).single())
        }
        peer(1, """{"rc":1}""")
        transport.start(ConversationSource.NATIVE)
        writes.clear()
        transport.stop()
        assertEquals(listOf(2, 7), writes.map { it.type })
        assertNull(transport.unclaimedPeerExitOffer)
        // Starting Always-On before SPP drains must not revoke the owned type7 exit.
        transport.start(ConversationSource.ALWAYS_ON)
        val queued = writes.toList()
        assertTrue(queued.first { it.type == 7 }.claim())
        // A fresh peer type1 still invalidates any older un-drained owned exit.
        transport.stop()
        writes.clear()
        peer(1, """{"rc":1}""")
        transport.start(ConversationSource.NATIVE)
        writes.clear()
        transport.stop()
        val pendingExit = writes.last { it.type == 7 }
        peer(1, """{"rc":1}""")
        assertFalse(pendingExit.claim())
        // Explicit peer-page replacement (e.g. native navigation type1 or link teardown) also revokes owned exit.
        transport.start(ConversationSource.NATIVE)
        writes.clear()
        transport.stop()
        val replacedExit = writes.last { it.type == 7 }
        transport.invalidatePeerPageExit()
        assertFalse(replacedExit.claim())
    }
    @Test fun nativeTransportReplayEarlyLegacyCompletionBeforeWriteCallback() {
        data class Pending(val type: Int, val claim: () -> Boolean, val done: (Result<Unit>) -> Unit)
        val writes = java.util.ArrayDeque<Pending>()
        var wakes = 0
        val transport = GlassesVoiceTransport({ bytes, claim, done ->
            val m = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(bytes).single().payload)
            writes.addLast(Pending(m.type, claim, done))
        }, { wakes++ }, {}, {}, {}, {}, { fail(it) })
        fun peer(type: Int, json: String = "{}") {
            transport.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0d, 1, type, json)).single())
        }
        fun take(type: Int): Pending {
            val pending = writes.removeFirst()
            assertEquals(type, pending.type)
            assertTrue(pending.claim())
            return pending
        }
        peer(1, """{"rc":1}""")
        val wake = transport.wakeId!!
        transport.start(ConversationSource.NATIVE)
        take(2).done(Result.success(Unit))
        take(9).done(Result.success(Unit))
        assertTrue(transport.reply("answer", "question", wake))
        assertFalse(transport.reply("duplicate", "question", wake))
        assertEquals(1, writes.size)
        take(2).done(Result.success(Unit))
        assertEquals(1, writes.size)
        take(9).done(Result.success(Unit))
        val payload = take(32) // serial writer starts answer; callback not yet posted
        assertTrue(writes.isEmpty()) // finish is not yet admitted
        peer(11, "") // real empty protobuf message field, not a JSON object
        assertEquals(1, wakes)
        payload.done(Result.success(Unit))
        assertEquals(1, wakes)
        take(12).done(Result.success(Unit))
        assertEquals(2, wakes)
        assertNotEquals(wake, transport.wakeId)
        peer(11)
        assertEquals(2, wakes)
        assertTrue(writes.isEmpty())
    }
    @Test fun nativeCompletionAcceptsOnlyAbsentOrValidOptionalSidAfterAnswerAdmission() {
        val valid = listOf<String?>(null, "", "{}", """{"sid":""}""")
        val invalid = listOf("opaque", " ", """{"sid":null}""", """{"sid":7}""",
            """{"sid":true}""", """{"sid":" "}""", """{"sid":"old"}""")
        for (legacy in valid + listOf("exact")) {
            var wakes = 0
            val transport = GlassesVoiceTransport({ _, claim, done -> if (claim()) done(Result.success(Unit)) },
                { wakes++ }, {}, {}, {}, {}, { fail(it) })
            fun peer(json: String?) {
                val bytes = if (json == null) ProtocolCodec.frame(0x0d, 1, byteArrayOf(8, 1, 16, 11))
                    else ProtocolCodec.display(0x0d, 1, 11, json)
                transport.receive(ProtocolCodec.StreamDecoder().append(bytes).single())
            }
            transport.receive(ProtocolCodec.StreamDecoder().append(
                ProtocolCodec.display(0x0d, 1, 1, """{"rc":1}""")).single())
            val wake = checkNotNull(transport.wakeId)
            val exact = org.json.JSONObject().put("sid", wake.replace("-", "").lowercase()).toString()
            peer(exact)
            assertEquals(1, wakes)
            assertTrue(transport.reply("answer", "question", wake))
            invalid.forEach { peer(it); assertEquals(1, wakes) }
            peer(if (legacy == "exact") exact else legacy)
            assertEquals(2, wakes)
            peer(if (legacy == "exact") exact else legacy)
            assertEquals(2, wakes)
        }
    }

    @Test fun stockPrompterAudioDoesNotRequireJsonOrAuthorizeAnUnownedDocument() {
        val owned = TeleprompterState(active = "script-a", smartFollow = true)
        val packet = byteArrayOf(1, 2, 3)
        fun frame(json: String, data: ByteArray = packet) = ProtocolCodec.StreamDecoder().append(
            ProtocolCodec.display(0x14, 1, 9, json, data)).single()
        val absent = ProtocolCodec.StreamDecoder().append(ProtocolCodec.frame(0x14, 1,
            WireFields.integer(1, 1) + WireFields.integer(2, 9) + WireFields.bytes(4, packet))).single()
        val valid = listOf(absent, frame(""), frame("{}"), frame("""{"did":""}"""), frame("""{"did":"script-a"}"""))
        val invalid = listOf(frame("opaque"), frame(" "), frame("""{"did":"script-b"}"""),
            frame("""{"did":null}"""), frame("""{"did":5}"""), frame("""{"did":true}"""))
        val inactive = listOf(owned.copy(active = null), owned.copy(smartFollow = false),
            owned.copy(paused = true), owned.copy(busy = true))
        for (f in valid) {
            assertTrue(TeleprompterAudioIngress.hasAudio(f))
            assertTrue(TeleprompterAudioIngress.owns(f, owned, true))
            assertFalse(TeleprompterAudioIngress.owns(f, owned, false))
            inactive.forEach { assertFalse(TeleprompterAudioIngress.owns(f, it, true)) }
        }
        invalid.forEach {
            assertTrue(TeleprompterAudioIngress.hasAudio(it))
            assertFalse(TeleprompterAudioIngress.owns(it, owned, true))
        }
        val empty = frame("", byteArrayOf())
        val ack = frame("").copy(acknowledgement = true)
        listOf(empty, ack, frame("").copy(protocol = 0x13)).forEach {
            assertFalse(TeleprompterAudioIngress.hasAudio(it))
            assertFalse(TeleprompterAudioIngress.owns(it, owned, true))
        }
        // The unowned audio activity must still reach the existing HUD-yield
        // boundary, even if metadata is empty or not valid JSON.
        val external = mutableListOf<String>()
        val display = GlassesDisplay({ _, _, _ -> fail("unexpected write") },
            { _, _ -> }, {}, {}, { _, _ -> }, { _, _ -> }, { external.add(it) })
        (valid + invalid).forEach { display.receive(it, "SPP") }
        assertEquals(valid.size + invalid.size, external.size)
        display.receive(empty, "SPP")
        display.receive(ack, "SPP")
        assertEquals(valid.size + invalid.size, external.size)

        // R08 (#812): the common request receiver sees the same frames first.
        // Audio metadata is not a device-request reply, so empty or invalid JSON
        // must neither throw (which would end the shared receive path before
        // display.receive) nor be observed as a request/reply body.
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        // Handler is never touched on the type-9 path; avoid the Android stub constructor.
        val handler = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, android.os.Handler::class.java) as android.os.Handler
        val requests = GlassesRequests(handler, { _, _, _ -> fail("unexpected write") })
        val observed = mutableListOf<Pair<Int, Int>>()
        requests.observe = { protocol, type, _ -> observed.add(protocol to type) }
        val externalViaCommon = mutableListOf<String>()
        val commonDisplay = GlassesDisplay({ _, _, _ -> fail("unexpected write") },
            { _, _ -> }, {}, {}, { _, _ -> }, { _, _ -> }, { externalViaCommon.add(it) })
        (valid + invalid).forEach {
            requests.receive(it, "SPP")
            commonDisplay.receive(it, "SPP")
        }
        assertTrue(observed.isEmpty())
        assertEquals(valid.size + invalid.size, externalViaCommon.size)
        // The guard is only for type 9: another 0x14 message with a valid JSON body is still observed.
        val control = ProtocolCodec.StreamDecoder().append(
            ProtocolCodec.display(0x14, 1, 1, """{"did":"script-a"}""")).single()
        requests.receive(control, "SPP")
        assertEquals(listOf(0x14 to 1), observed)
    }

    @Test fun nativeIncomingPageCannotBypassItsOwnStartReplyWrite() {
        for (hint in listOf(false, true)) for (success in listOf(false, true)) {
            val sid = "reply-gate"
            val protocol = if (hint) 0x17 else 0x13
            val page = PageSession(1, PageMode.PROMPT, PagePhase.STARTING, PageContent("caption", ""),
                nativeSubtitle = if (hint) null else NativeSubtitleStart(sid, "classic", "ko-KR", "", "ahead"),
                nativeHint = if (hint) NativeHintStart(sid, "auto", "", "ahead", mode = "classic") else null)
            data class Pending(val type: Int, val claim: () -> Boolean, val done: (Result<Unit>) -> Unit)
            val writes = java.util.ArrayDeque<Pending>()
            val tasks = mutableListOf<Runnable>()
            val signals = mutableListOf<PageSignal>()
            val audio = mutableListOf<List<Byte>>()
            val display = GlassesDisplay({ bytes, claim, done ->
                writes.addLast(Pending(ProtocolCodec.StreamDecoder().append(bytes).single().decodedMessage.type, claim, done))
            }, { task, _ -> tasks.add(task) }, { tasks.remove(it) }, {},
                { _, signal -> signals.add(signal) }, { _, packet -> audio.add(packet.toList()) }, { fail(it) })
            fun peer(type: Int, body: String, binary: ByteArray? = null) {
                display.receive(ProtocolCodec.StreamDecoder().append(
                    ProtocolCodec.display(protocol, 1, type, body, binary)).single(), "SPP")
            }
            display.start(page)
            val reply = writes.removeFirst()
            assertEquals(2, reply.type)
            assertEquals(1, tasks.size)
            peer(2, """{"sid":"$sid","code":1}""")
            peer(4, """{"sid":"$sid","seq":1}""", byteArrayOf(1, 2))
            peer(4, """{"sid":"$sid","seq":1}""", byteArrayOf(1, 2))
            peer(2, """{"sid":"$sid","code":0}""")
            assertTrue(signals.isEmpty())
            assertTrue(audio.isEmpty())
            assertEquals(1, tasks.size)
            assertTrue(reply.claim())
            reply.done(if (success) Result.success(Unit) else Result.failure(IllegalStateException("write failed")))
            if (success) {
                assertTrue(signals.first() is PageSignal.AudioAwaitingPeer)
                assertEquals(1, signals.count { it is PageSignal.AudioAwaitingPeer })
                assertFalse(signals.any { it is PageSignal.AudioAccepted })
                assertEquals(listOf(listOf<Byte>(1, 2)), audio)
                assertTrue(signals.last() == PageSignal.Settling)
            } else {
                assertTrue(signals.single() is PageSignal.Failed)
                assertTrue(audio.isEmpty())
                assertTrue(tasks.isEmpty())
            }
        }
    }

    @Test fun nativeStartPrefixOverflowNeverAdmitsTruncatedAudio() {
        for (hint in listOf(false, true)) for (byteLimit in listOf(false, true)) {
            val sid = "early-overflow"
            val protocol = if (hint) 0x17 else 0x13
            val page = PageSession(1, PageMode.PROMPT, PagePhase.STARTING, PageContent("caption", ""),
                nativeSubtitle = if (hint) null else NativeSubtitleStart(sid, "classic", "ko-KR", "", "ahead"),
                nativeHint = if (hint) NativeHintStart(sid, "auto", "", "ahead", mode = "classic") else null)
            val signals = mutableListOf<PageSignal>()
            val received = mutableListOf<ByteArray>()
            val scheduled = mutableListOf<Runnable>()
            val diagnostics = mutableListOf<String>()
            var reply: ((Result<Unit>) -> Unit)? = null
            var claimReply: (() -> Boolean)? = null
            val display = GlassesDisplay({ _, claim, done ->
                claimReply = claim
                reply = done
            }, { task, _ -> scheduled.add(task) }, { scheduled.remove(it) }, {},
                { _, signal -> signals.add(signal) }, { _, packet -> received.add(packet) }, { fail(it) })
            display.diagnostic = { diagnostics.add(it) }
            fun pcm(seq: Int, bytes: Int, peerSid: String = sid) = display.receive(
                ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(protocol, 1, 4,
                    """{"sid":"$peerSid","seq":$seq}""", ByteArray(bytes) { 1 })).single(), "SPP")
            display.start(page)
            val count = if (byteLimit) 8 else 16
            val bytes = if (byteLimit) 4096 else 1
            for (seq in 1..count) pcm(seq, bytes)
            pcm(count, bytes) // duplicate at the exact bound is harmless
            pcm(count + 1, 1, "unrelated-sid")
            assertTrue(signals.isEmpty())
            assertTrue(received.isEmpty())
            assertTrue(checkNotNull(claimReply).invoke())
            pcm(count + 1, 1)
            assertTrue(signals.single() is PageSignal.Failed)
            assertEquals(1, diagnostics.count { it == "native-start audio buffer overflow" })
            assertTrue(scheduled.isEmpty())
            assertFalse(checkNotNull(claimReply).invoke())
            checkNotNull(reply).invoke(Result.success(Unit)) // late completion cannot resurrect capture
            assertTrue(received.isEmpty())
            assertEquals(1, signals.size)
            pcm(count + 2, 1)
            assertEquals(1, signals.size)
        }
    }

    @Test fun nativePauseBeforeReplyCompletionDoesNotAdmitOrReplayAudio() {
        for (hint in listOf(false, true)) for (resumedBeforeWrite in listOf(false, true)) {
            val sid = "early-pause"
            val protocol = if (hint) 0x17 else 0x13
            val page = PageSession(1, PageMode.PROMPT, PagePhase.STARTING, PageContent("caption", ""),
                nativeSubtitle = if (hint) null else NativeSubtitleStart(sid, "classic", "ko-KR", "", "ahead"),
                nativeHint = if (hint) NativeHintStart(sid, "auto", "", "ahead", mode = "classic") else null)
            val signals = mutableListOf<PageSignal>()
            val received = mutableListOf<Byte>()
            val scheduled = mutableListOf<Runnable>()
            var reply: ((Result<Unit>) -> Unit)? = null
            val display = GlassesDisplay({ _, claim, done ->
                assertTrue(claim())
                reply = done
            }, { task, _ -> scheduled.add(task) }, { scheduled.remove(it) }, {},
                { _, signal -> signals.add(signal) }, { _, packet -> received.add(packet.single()) }, { fail(it) })
            display.mayResumeNativeAudio = { it == page.id }
            fun control(reason: Int) = display.receive(ProtocolCodec.StreamDecoder().append(
                ProtocolCodec.display(protocol, 1, 3, """{"sid":"$sid","reason_code":$reason}""")).single(), "SPP")
            fun pcm(seq: Int) = display.receive(ProtocolCodec.StreamDecoder().append(
                ProtocolCodec.display(protocol, 1, 4, """{"sid":"$sid","seq":$seq}""", byteArrayOf(seq.toByte()))).single(), "SPP")
            display.start(page)
            pcm(1)
            control(8)
            pcm(2)
            if (resumedBeforeWrite) {
                control(9)
                pcm(3)
            }
            assertTrue(signals.isEmpty())
            assertTrue(received.isEmpty())
            assertEquals(1, scheduled.size)
            checkNotNull(reply).invoke(Result.success(Unit))
            if (resumedBeforeWrite) {
                assertTrue(signals.first() is PageSignal.AudioAwaitingPeer)
                assertEquals(listOf<Byte>(3), received)
            } else {
                assertEquals(listOf(PageSignal.NativePaused), signals)
                assertTrue(scheduled.isEmpty())
                pcm(3)
                assertTrue(received.isEmpty())
                control(9)
                assertTrue(signals.last() is PageSignal.NativeResumed)
                pcm(4)
                assertEquals(listOf<Byte>(4), received)
            }
        }
    }

    @Test fun terminalControlStillRetiresIncomingPageBeforeStartReplyCompletes() {
        val page = PageSession(1, PageMode.PROMPT, PagePhase.STARTING, PageContent("caption", ""),
            nativeSubtitle = NativeSubtitleStart("ended-sid", "classic", "ko-KR", "", "ahead"))
        val signals = mutableListOf<PageSignal>()
        var claim: (() -> Boolean)? = null
        var done: ((Result<Unit>) -> Unit)? = null
        val display = GlassesDisplay({ _, guard, callback -> claim = guard; done = callback },
            { _, _ -> }, {}, {}, { _, signal -> signals.add(signal) }, { _, _ -> fail("audio") }, { fail(it) })
        display.start(page)
        display.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x13, 1, 3,
            """{"sid":"ended-sid","reason_code":1}""")).single(), "SPP")
        assertTrue(signals.single() is PageSignal.PeerSubtitleClosed)
        assertFalse(checkNotNull(claim).invoke())
        checkNotNull(done).invoke(Result.success(Unit))
        assertEquals(1, signals.size)
    }

    @Test fun normalReasonOneEndBeforeAcceptReleasesLeaseForRerun() {
        // Subtitle: peer reason-1 racing our START_REPLY completion releases the
        // local lease exactly like the same frame after acceptance, so an
        // explicit rerun is admitted instead of yielding until link loss.
        val subtitle = NativeSubtitleStart("race-sid", "classic", "ko-KR", "", "ahead")
        val page = PageSession(1, PageMode.PROMPT, PagePhase.STARTING, PageContent("caption", ""),
            nativeSubtitle = subtitle)
        val signals = mutableListOf<PageSignal>()
        val display = GlassesDisplay({ _, _, _ -> }, { _, _ -> }, {}, {},
            { _, signal -> signals.add(signal) }, { _, _ -> }, { fail(it) })
        display.start(page)
        display.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x13, 1, 3,
            """{"sid":"race-sid","reason_code":1}""")).single(), "SPP")
        assertEquals(PageSignal.PeerSubtitleClosed, signals.single())
        val released = GlassesCoordinator.reduce(
            GlassesState(intent = DisplayIntent.Translation, link = LinkState(LinkPhase.FULL), session = page),
            GlassesEvent.SessionSignal(page.id, signals.single())).state
        assertEquals(DisplayOwnership.APP, released.ownership)
        assertEquals(DisplayIntent.Idle, released.intent)
        assertNull(released.session)
        assertTrue(released.canSelectPhoneCaption(peerVoiceOpen = false))

        // Hint: the same race keeps the ended evidence usable (no yield error),
        // while non-normal reasons before acceptance stay conservative failures.
        val hint = NativeHintStart("race-hint-sid", "auto", "", "ahead", mode = "classic")
        val hintPage = PageSession(2, PageMode.PROMPT, PagePhase.STARTING, PageContent("caption", ""),
            nativeHint = hint)
        val hintSignals = mutableListOf<PageSignal>()
        val hintDisplay = GlassesDisplay({ _, _, _ -> }, { _, _ -> }, {}, {},
            { _, signal -> hintSignals.add(signal) }, { _, _ -> }, { fail(it) })
        hintDisplay.start(hintPage)
        hintDisplay.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x17, 1, 3,
            """{"sid":"race-hint-sid","reason_code":1}""")).single(), "SPP")
        val ended = hintSignals.single() as PageSignal.Ended
        assertNull(ended.message)
        assertTrue(ended.nativeHintClosed)
        val yielded = GlassesCoordinator.reduce(
            GlassesState(intent = DisplayIntent.PromptStandby, link = LinkState(LinkPhase.FULL), session = hintPage),
            GlassesEvent.SessionSignal(hintPage.id, ended)).state
        assertEquals(DisplayOwnership.YIELDED, yielded.ownership)
        assertNull(yielded.error)
        assertTrue(yielded.nativeHintEnded)
        assertTrue(yielded.canSelectPhoneCaption(peerVoiceOpen = false))
        val reselected = GlassesCoordinator.reduce(yielded, GlassesEvent.ReselectAfterNativeHint).state
        assertEquals(DisplayOwnership.APP, reselected.ownership)
        assertEquals(DisplayIntent.Idle, reselected.intent)
    }

    @Test fun nativeMicSubtitlePauseDropsQueuedContentAndResumesSameSid() {
        data class Pending(val type: Int, val claim: () -> Boolean, val done: (Result<Unit>) -> Unit)
        val writes = java.util.ArrayDeque<Pending>()
        val scheduled = mutableListOf<Runnable>()
        val signals = mutableListOf<PageSignal>()
        val subtitle = NativeSubtitleStart("pause-sid", "classic", "ko-KR", "", "ahead")
        val page = PageSession(1, PageMode.PROMPT, PagePhase.STARTING, PageContent("caption", ""),
            nativeSubtitle = subtitle)
        val display = GlassesDisplay({ bytes, claim, done ->
            writes.addLast(Pending(ProtocolCodec.StreamDecoder().append(bytes).single().decodedMessage.type, claim, done))
        }, { task, _ -> scheduled.add(task) }, { scheduled.remove(it) }, {},
            { _, signal -> signals.add(signal) }, { _, _ -> }, { fail(it) })
        display.mayResumeNativeAudio = { it == page.id }
        fun control(reason: Int) = display.receive(ProtocolCodec.StreamDecoder().append(
            ProtocolCodec.display(0x13, 1, 3, """{"sid":"pause-sid","reason_code":$reason}""")).single(), "SPP")
        fun settle() { val tasks = scheduled.toList(); scheduled.clear(); tasks.forEach { it.run() } }
        display.start(page)
        val start = writes.removeFirst()
        assertEquals(2, start.type)
        assertTrue(start.claim())
        start.done(Result.success(Unit))
        settle()
        display.update(page.id, PageContent("caption", "before pause", final = false))
        val prior = writes.removeFirst()
        assertEquals(5, prior.type)
        display.update(page.id, PageContent("caption", "queued before pause", final = true))
        control(8)
        assertTrue(signals.contains(PageSignal.NativePaused))
        assertFalse(prior.claim())
        display.update(page.id, PageContent("caption", "late paused text", final = true))
        control(9)
        assertTrue(signals.any { it is PageSignal.NativeResumed })
        settle()
        assertTrue(writes.isEmpty())
        prior.done(Result.failure(IllegalStateException("superseded")))
        display.update(page.id, PageContent("caption", "new speech", final = true))
        val fresh = writes.removeFirst()
        assertEquals(5, fresh.type)
        assertTrue(fresh.claim())
        fresh.done(Result.success(Unit))
        assertTrue(writes.isEmpty())
    }

    @Test fun nativeReplyTailWaitsForSuccessAndNeverCrossesWakeBoundary() {
        data class Pending(val type: Int, val claim: () -> Boolean, val done: (Result<Unit>) -> Unit)
        for (failedType in listOf(2, 9, 32, 12)) {
            val writes = java.util.ArrayDeque<Pending>()
            var wakes = 0
            var failures = 0
            val transport = GlassesVoiceTransport({ bytes, claim, done ->
                val m = ProtocolCodec.StreamDecoder().append(bytes).single().decodedMessage
                writes.addLast(Pending(m.type, claim, done))
            }, { wakes++ }, {}, {}, {}, {}, { failures++ })
            fun peer(type: Int, json: String = "{}") {
                transport.receive(ProtocolCodec.StreamDecoder().append(
                    ProtocolCodec.display(0x0d, 1, type, json)).single())
            }
            peer(1, """{"rc":1}""")
            val wake = checkNotNull(transport.wakeId)
            assertTrue(transport.reply("answer", "question", wake))
            for (type in listOf(2, 9, 32, 12)) {
                assertEquals(1, writes.size)
                val pending = writes.removeFirst()
                assertEquals(type, pending.type)
                assertTrue(pending.claim())
                assertTrue(writes.isEmpty())
                if (type == failedType) {
                    pending.done(Result.failure(IllegalStateException("write failed")))
                    peer(11)
                    assertTrue(writes.isEmpty())
                    assertEquals(1, failures)
                    assertEquals(1, wakes)
                    break
                }
                pending.done(Result.success(Unit))
            }
        }

        val writes = java.util.ArrayDeque<Pending>()
        val transport = GlassesVoiceTransport({ bytes, claim, done ->
            val m = ProtocolCodec.StreamDecoder().append(bytes).single().decodedMessage
            writes.addLast(Pending(m.type, claim, done))
        }, {}, {}, {}, {}, {}, { fail(it) })
        fun wake() = transport.receive(ProtocolCodec.StreamDecoder().append(
            ProtocolCodec.display(0x0d, 1, 1, """{"rc":1}""")).single())
        wake()
        val old = checkNotNull(transport.wakeId)
        assertTrue(transport.reply("old", "question", old))
        val pending = writes.removeFirst()
        assertTrue(pending.claim())
        wake()
        assertNotEquals(old, transport.wakeId)
        pending.done(Result.success(Unit))
        assertTrue(writes.isEmpty())
    }

    @Test fun nativeHintPreservesPartialAndFinalAcrossCoordinatorAndWire() {
        val hint = NativeHintStart("native-hint-test", "auto", "", "ahead", mode = "classic")
        val initial = GlassesState(link = LinkState(LinkPhase.FULL))
        var current = GlassesCoordinator.reduce(initial, GlassesEvent.StartNativeHint(hint)).state
        val page = checkNotNull(current.session)
        val scheduled = mutableListOf<Runnable>()
        val results = mutableListOf<org.json.JSONObject>()
        val display = GlassesDisplay({ bytes, claim, done ->
            assertTrue(claim())
            val frame = ProtocolCodec.StreamDecoder().append(bytes).single()
            assertEquals(0x17, frame.protocol)
            val message = ProtocolCodec.message(frame.payload)
            if (message.type == 5) results.add(org.json.JSONObject(checkNotNull(message.json)))
            done(Result.success(Unit))
        }, { task, _ -> scheduled.add(task) }, { scheduled.remove(it) }, {}, { _, _ -> }, { _, _ -> }, {})
        display.start(page)
        scheduled.toList().forEach { it.run() }
        fun publish(final: Boolean) {
            val transition = GlassesCoordinator.reduce(current,
                GlassesEvent.StandbyText(TranslationView("AI 힌트", "같은 문장", final)))
            current = transition.state
            val update = transition.effects.filterIsInstance<GlassesEffect.UpdatePage>().single()
            assertEquals(final, update.content.final)
            display.update(update.id, update.content)
        }
        publish(false)
        publish(true) // Identical text is still a distinct final result.
        assertEquals(listOf(0, 1), results.map { it.getInt("status") })
        assertTrue(results.all { it.getInt("mode") == 4 && it.getString("sid") == hint.sid &&
            it.getJSONObject("content").getString("target_translation") == "같은 문장" })
        // The old phone-owned prompt remains a complete display, not a native hint.
        val phone = GlassesCoordinator.reduce(initial, GlassesEvent.OpenStandby).state
        val generic = GlassesCoordinator.reduce(phone,
            GlassesEvent.StandbyText(TranslationView("AI 힌트", "작성 중", final = false))).state
        assertTrue(checkNotNull(generic.session).content.final)
    }

    @Test fun playbackPartialReplacementCannotStarveWritesAndStillHonorsSessionFence() {
        val subtitle = NativeSubtitleStart.phone("ko-KR")
        val page = PageSession(1, PageMode.PROMPT, PagePhase.STARTING, PageContent("media", ""),
            receivesGlassesAudio = false, nativeSubtitle = subtitle)
        data class Queued(val type: Int, val text: String, val claim: () -> Boolean, val done: (Result<Unit>) -> Unit)
        val writes = ArrayDeque<Queued>()
        val scheduled = mutableListOf<Runnable>()
        val display = GlassesDisplay({ bytes, claim, done ->
            val frame = ProtocolCodec.StreamDecoder().append(bytes).single()
            val message = ProtocolCodec.message(frame.payload)
            val body = org.json.JSONObject(checkNotNull(message.json))
            writes.addLast(Queued(message.type, body.optJSONObject("content")?.optString("source_transcript").orEmpty(), claim, done))
        }, { task, _ -> scheduled.add(task) }, { scheduled.remove(it) }, {}, { _, _ -> }, { _, _ -> }, {})
        display.start(page)
        val start = writes.removeFirst()
        assertEquals(1, start.type)
        assertTrue(start.claim())
        start.done(Result.success(Unit))
        val reply = """{"sid":"${subtitle.sid}","code":1}"""
        display.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x13, 1, 2, reply)).single(), "SPP")
        scheduled.toList().forEach { it.run() }
        assertTrue(writes.isEmpty())
        fun offer(text: String, final: Boolean = false) =
            display.update(page.id, PageContent("media", text, final = final))
        fun rejected(write: Queued) {
            assertFalse(write.claim())
            write.done(Result.failure(IllegalStateException("not submitted")))
        }
        fun accepted(write: Queued, text: String) {
            assertEquals(5, write.type)
            assertEquals(text, write.text)
            assertTrue(write.claim())
            write.done(Result.success(Unit))
        }
        offer("one")
        val one = writes.removeFirst()
        offer("two")
        rejected(one)
        val two = writes.removeFirst()
        offer("three")
        accepted(two, "two") // continuous updates cannot cancel the replacement too
        val three = writes.removeFirst()
        offer("four")
        rejected(three) // successful progress renews one replacement opportunity
        val four = writes.removeFirst()
        offer("five", final = true)
        accepted(four, "four")
        val five = writes.removeFirst()
        offer("six")
        accepted(five, "five") // finals are not replaceable
        val six = writes.removeFirst()
        display.reset()
        assertFalse(six.claim()) // never override session ownership
        six.done(Result.failure(IllegalStateException("retired")))
        assertTrue(writes.isEmpty())
    }

    @Test fun acceptedPlaybackReasonThreeIsPeerInterruptionNotLocalCaptureFailure() {
        val subtitle = NativeSubtitleStart.phone("ko-KR")
        val page = PageSession(1, PageMode.PROMPT, PagePhase.STARTING, PageContent("media", ""),
            receivesGlassesAudio = false, nativeSubtitle = subtitle)
        val events = mutableListOf<PageSignal>()
        val display = GlassesDisplay({ _, claim, done -> if (claim()) done(Result.success(Unit)) },
            { _, _ -> }, {}, {}, { _, signal -> events += signal }, { _, _ -> }, {})
        fun peer(type: Int, sid: String, field: String) {
            val json = """{"sid":"$sid",$field}"""
            display.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x13, 1, type, json)).single(), "SPP")
        }
        display.start(page)
        peer(2, subtitle.sid, """"code":1""")
        val count = events.size
        peer(3, "old-sid", """"reason_code":3""")
        assertEquals(count, events.size)
        peer(3, subtitle.sid, """"reason_code":3""")
        val ended = events.last() as PageSignal.Ended
        assertEquals(3, ended.mediaPeerEndReason)
        assertNull(ended.message)
        val previous = GlassesState(intent = DisplayIntent.Translation, link = LinkState(LinkPhase.FULL),
            session = page.copy(phase = PagePhase.READY), mediaCaptionMode = true)
        val reduced = GlassesCoordinator.reduce(previous, GlassesEvent.SessionSignal(page.id, ended)).state
        assertEquals(DisplayOwnership.YIELDED, reduced.ownership)
        assertEquals(DisplayIntent.Idle, reduced.intent)
        assertNull(reduced.session)
        assertNull(reduced.error)
        assertFalse(reduced.mediaCaptionMode)
        assertTrue(reduced.canReselectMediaSubtitle)
        assertTrue(reduced.canSelectPhoneCaption(false))
        assertFalse(reduced.canSelectPhoneCaption(true))
        val nextSubtitle = NativeSubtitleStart.phone("ko-KR", "en-US")
        val switched = GlassesCoordinator.reduce(reduced, GlassesEvent.StartNativeSubtitle(nextSubtitle))
        assertEquals(DisplayOwnership.APP, switched.state.ownership)
        assertFalse(switched.state.mediaCaptionMode)
        assertEquals(nextSubtitle, switched.state.session?.nativeSubtitle)
        assertTrue(switched.effects.any { it is GlassesEffect.StartPage })
        assertFalse(switched.state.canSelectPhoneCaption(false))
        val reselected = GlassesCoordinator.reduce(reduced, GlassesEvent.ReselectAfterMediaSubtitle).state
        assertEquals(DisplayOwnership.APP, reselected.ownership)
        assertFalse(reselected.mediaSubtitleInterrupted)
        assertNull(reselected.session) // no page started by reselect
        val external = GlassesCoordinator.reduce(reduced, GlassesEvent.ExternalPage("new external page")).state
        assertFalse(external.canReselectMediaSubtitle)
        assertFalse(external.canSelectPhoneCaption(false))
        assertFalse(reduced.copy(nativeNavigationClosePending = true).canSelectPhoneCaption(false))
        assertFalse(reduced.copy(link = LinkState(LinkPhase.CONNECTING)).canSelectPhoneCaption(false))
        assertEquals(DisplayOwnership.YIELDED,
            GlassesCoordinator.reduce(external, GlassesEvent.ReselectAfterMediaSubtitle).state.ownership)
        val lost = GlassesCoordinator.reduce(reduced, GlassesEvent.LinkChanged(LinkState(LinkPhase.DISCONNECTED))).state
        assertFalse(lost.mediaSubtitleInterrupted)
        // Rejection before start acceptance must still be treated as failure.
        display.start(page)
        peer(3, subtitle.sid, """"reason_code":3""")
        val rejected = events.last() as PageSignal.Ended
        assertNull(rejected.mediaPeerEndReason)
        assertNotNull(rejected.message)
    }
    @Test fun staleCaptureStopCannotCloseFreshPeerWake() {
        assertTrue(NativeAnswerTurnPolicy.sameWake("old", "old"))
        assertFalse(NativeAnswerTurnPolicy.sameWake("old", "new"))
        assertFalse(NativeAnswerTurnPolicy.sameWake(null, "new"))
        assertFalse(NativeAnswerTurnPolicy.sameWake(null, null))
    }
    @Test fun nativeLegacyCompletionCanRaceMainThreadWriteCallbacks() {
        val reply = NativeReplyCompletion("wake-race")
        assertFalse(reply.peerCompleted(""))
        reply.answerWriteClaimed()
        // Real type11 can arrive before the type32 or type12 callback.
        assertFalse(reply.peerCompleted(""))
        assertFalse(reply.written(2, true))
        assertFalse(reply.written(9, true))
        assertFalse(reply.written(32, true))
        assertTrue(reply.written(12, true))
        assertFalse(reply.peerCompleted(""))
        val failed = NativeReplyCompletion("wake-failure")
        failed.answerWriteClaimed()
        assertFalse(failed.peerCompleted(""))
        assertFalse(failed.written(32, false))
        assertFalse(failed.written(12, true))
        assertFalse(failed.allWritten)
    }
    @Test fun automaticReconnectRetiresOldYieldWithoutRestartingOldPage() {
        val prior = GlassesState(link = LinkState(LinkPhase.FULL), ownership = DisplayOwnership.YIELDED,
            nativeNavigationClosePending = true, error = "old link close timeout")
        val lost = GlassesCoordinator.reduce(prior, GlassesEvent.LinkChanged(LinkState(LinkPhase.CONNECTING)))
        assertEquals(DisplayOwnership.APP, lost.state.ownership)
        assertFalse(lost.state.nativeNavigationClosePending)
        assertNull(lost.state.error)
        assertNull(lost.state.session)
        val full = GlassesCoordinator.reduce(lost.state, GlassesEvent.LinkChanged(LinkState(LinkPhase.FULL)))
        assertEquals(DisplayIntent.Idle, full.state.intent)
        assertFalse(full.effects.any { it is GlassesEffect.StartPage })
        val requested = GlassesCoordinator.reduce(full.state, GlassesEvent.ReserveNativeNavigation)
        assertEquals(DisplayIntent.NativeNavigation, requested.state.intent)
        val newPeer = GlassesCoordinator.reduce(lost.state, GlassesEvent.ExternalPage("new peer page")).state
        val newFull = GlassesCoordinator.reduce(newPeer, GlassesEvent.LinkChanged(LinkState(LinkPhase.FULL))).state
        assertEquals(DisplayOwnership.YIELDED, newFull.ownership)
        assertEquals(DisplayIntent.Idle, GlassesCoordinator.reduce(newFull, GlassesEvent.ReserveNativeNavigation).state.intent)
    }
    @Test fun partialNavigationCapabilityRetriesOnlyOnceWithoutInventingRaster() {
        val partial = NativeNavigationCapabilities(true, false, true, true)
        assertTrue(partial.shouldRetryIncompleteRaster(1))
        assertFalse(partial.shouldRetryIncompleteRaster(2))
        assertFalse(partial.copy(maps = false).shouldRetryIncompleteRaster(1))
        assertFalse(partial.copy(phoneGuidance = false).shouldRetryIncompleteRaster(1))
        assertNull(partial.raster)
    }
    @Test fun nativeReplyWriteFailureCannotAdvanceEvenWithCorrelatedCompletion() {
        val reply = NativeReplyCompletion("wake-3")
        assertFalse(reply.peerCompleted("wake3"))
        assertFalse(reply.written(2, true))
        assertFalse(reply.written(9, false))
        assertTrue(reply.failed)
        assertFalse(reply.allWritten)
        assertFalse(reply.written(32, true))
        assertFalse(reply.written(12, true))
        assertFalse(reply.peerCompleted("wake3"))
    }
    @Test fun explicitPeerPairingResultIsNotRegistrationOrMalformedTraffic() {
        assertEquals(true, ProtocolCodec.initialPairingAccepted(byteArrayOf(22, 0, 1, 0)))
        assertEquals(true, ProtocolCodec.initialPairingAccepted(byteArrayOf(22, 0, 2, 0, 1)))
        assertEquals(false, ProtocolCodec.initialPairingAccepted(byteArrayOf(22, 0, 1, 1)))
        assertEquals(false, ProtocolCodec.initialPairingAccepted(byteArrayOf(22, 0, 0)))
        assertEquals(false, ProtocolCodec.initialPairingAccepted(byteArrayOf(22, 0, 2, -1, 0)))
        assertNull(ProtocolCodec.initialPairingAccepted(byteArrayOf(23, 0, 1, 2)))
        assertNull(ProtocolCodec.initialPairingAccepted(byteArrayOf(22, 0, 2, 1)))
        assertNull(ProtocolCodec.initialPairingAccepted(byteArrayOf()))
    }
    @Test fun onlyCurrentInitialBleRejectionStopsTheConnection() {
        for (accepted in listOf(null, true, false)) for (ble in listOf(false, true))
            for (started in listOf(false, true)) for (ready in listOf(false, true))
                assertEquals(accepted == false && ble && started && !ready,
                    ProtocolCodec.shouldRejectInitialPairing(accepted, ble, started, ready))
    }
    @Test fun nativeOfflineInventoryNeverTreatsMissingItemsOrMismatchedCountAsEmpty() {
        fun parse(json: String, type: Int = 12) = NativeOfflineRecordingList.parse(type, org.json.JSONObject(json))
        assertNull(parse("""{"action":2,"total_items":0}"""))
        assertNull(parse("""{"action":2,"total_items":1,"items":[]}"""))
        assertNull(parse("""{"action":1,"items":[]}"""))
        assertNull(parse("""{"action":"2","items":[]}"""))
        assertNull(parse("""{"action":2,"items":[]}""", 5))
        assertEquals(0, parse("""{"action":2,"total_items":0,"items":[]}""")?.reportedTotal)
        val unknown = checkNotNull(parse("""{"items":[]}"""))
        assertTrue(unknown.items.isEmpty())
        assertNull(unknown.reportedTotal)
        assertNull(parse("""{"items":[{"uuid":"a"},{"uuid":"a"}]}"""))
        assertNull(parse("""{"items":[{"uuid":7}]}"""))
        assertNull(parse("""{"items":[{"uuid":" "}]}"""))
        assertNull(parse("""{"items":[null]}"""))
        val list = checkNotNull(parse("""{"action":2,"total_items":5,"items":[{"uuid":"a","offlineSize":240},{"uuid":"b","offlineSize":"480"},{"uuid":"c","offlineSize":1.5},{"uuid":"d","offlineSize":0},{"uuid":"e"}]}"""))
        assertEquals(5, list.reportedTotal)
        assertEquals(listOf(240L, null, null, null, null), list.items.map { it.reportedBytes })
        assertEquals(listOf("a", "b", "c", "d", "e"), list.items.map { it.uuid })
    }

    @Test fun recorderControlIsOnlyARefreshHintAndReportRequiresExactNumbers() {
        for (type in listOf(1, 4, 8, 9)) {
            for (action in listOf(1, 2)) {
                assertTrue(NativeRecorderState.controlHint(type, action))
                assertEquals(NativeRecorderState.UNKNOWN, NativeRecorderState.fromReport(type, action, 3))
            }
        }
        for (action in listOf(null, "2", true, 1.5, 2.5, 0, 3)) {
            assertFalse(NativeRecorderState.controlHint(1, action))
            assertEquals(NativeRecorderState.UNKNOWN, NativeRecorderState.fromReport(5, action, 3))
        }
        for (type in listOf(3, 5, 6, 7, 10, 12, 14))
            assertFalse(NativeRecorderState.controlHint(type, 2))
        for (state in listOf(null, "3", true, 3.5, 4294967299L, -1, 4))
            assertEquals(NativeRecorderState.UNKNOWN, NativeRecorderState.fromReport(5, 2, state))
        assertEquals(NativeRecorderState.RECORDING, NativeRecorderState.fromReport(5, 2, 1))
        assertEquals(NativeRecorderState.PAUSED, NativeRecorderState.fromReport(5, 2, 2))
        assertEquals(NativeRecorderState.IDLE, NativeRecorderState.fromReport(5, 2, 3))
    }

    @Test fun recorderReadbackDemandCannotBeSettledByAnOlderControlRound() {
        val demand = RecorderReadbackDemand()
        assertFalse(demand.pending)
        demand.hint()
        val first = demand.revision
        demand.hint()
        demand.complete(first, true)
        assertTrue(demand.pending)
        demand.complete(demand.revision, false)
        assertTrue(demand.pending)
        demand.complete(demand.revision, true)
        assertFalse(demand.pending)
        demand.hint()
        assertTrue(demand.pending)
        demand.reset()
        assertFalse(demand.pending)
    }

    @Test fun nativeRecorderStateIsNotLifeLogOrSocketState() {
        assertEquals(NativeRecorderState.RECORDING, NativeRecorderState.from(1))
        assertEquals(NativeRecorderState.PAUSED, NativeRecorderState.from(2))
        assertEquals(NativeRecorderState.IDLE, NativeRecorderState.from(3))
        for (code in listOf(null, -1, 0, 4, 255)) assertEquals(NativeRecorderState.UNKNOWN, NativeRecorderState.from(code))
        assertTrue(NativeRecorderState.RECORDING.occupied)
        assertTrue(NativeRecorderState.PAUSED.occupied)
        assertFalse(NativeRecorderState.IDLE.occupied)
        assertFalse(NativeRecorderState.UNKNOWN.occupied)
    }
    @Test fun firmwareVersionRequestUsesEmptyFieldsExactlyAsUpstream() {
        val f = ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x09, 1, 1, "", byteArrayOf())).single()
        assertEquals(0x09, f.protocol)
        assertArrayEquals(byteArrayOf(8, 1, 16, 1, 26, 0, 34, 0), f.payload)
    }
    @Test fun reciprocalCapabilityCodecRoundTripsCompleteVersionedSnapshots() {
        // Fixture names, not production advertisements.
        val entries = mapOf("test.feature.one" to "1.2.3.4", "test.feature.two" to "2.0.0.0")
        for (reply in listOf(true, false)) {
            val frame = ProtocolCodec.StreamDecoder().append(ProtocolCodec.hostCapabilities(1, reply, entries)).single()
            val parsed = checkNotNull(ProtocolCodec.decodeCapabilities(frame))
            assertEquals(if (reply) 2 else 3, parsed.type)
            assertEquals(if (reply) "OK" else null, parsed.result)
            assertEquals(entries, parsed.capabilities)
        }
        fun parse(json: String) = ProtocolCodec.decodeCapabilities(
            ProtocolCodec.Frame(6, 1, json.toByteArray(Charsets.UTF_8)))
        assertEquals(1, parse("""{"type":1}""")?.type)
        assertEquals(emptyMap<String, String>(), parse("""{"type":2,"ret":"OK","capabilities":[]}""")?.capabilities)
        assertEquals("TEMP_UNAVAILABLE", parse("""{"type":2,"ret":"TEMP_UNAVAILABLE","capabilities":[]}""")?.result)
        for (invalid in listOf(
            """{"type":1,"extra":1}""",
            """{"type":"1"}""",
            """{"type":3,"capabilities":[["test.feature.one","1.0.0.0"]]}""",
            """{"type":3,"capabilities":[{"test.feature.one":"1.0"}]}""",
            """{"type":3,"capabilities":[{"test.feature.one":1}]}""",
            """{"type":3,"capabilities":[{"test.feature.one":"1.0.0.0"},{"test.feature.one":"2.0.0.0"}]}""",
            """{"type":3,"capabilities":[{"test.feature.one":"1.0.0.0","test.feature.two":"1.0.0.0"}]}""",
            """{"type":2,"ret":"TEMP_UNAVAILABLE","capabilities":[{"test.feature.one":"1.0.0.0"}]}""",
            """{"type":2,"ret":"UNKNOWN","capabilities":[]}""",
            """{"type":3,"capabilities":[]} trailing"""
        )) assertNull(invalid, parse(invalid))
        assertNull(ProtocolCodec.decodeCapabilities(ProtocolCodec.Frame(6, 1, ByteArray(8193))))
    }

    @Test fun capabilityAndRecordingVisibilityUseSeparateWireContracts() {
        val capability = ProtocolCodec.StreamDecoder().append(ProtocolCodec.emptyCapabilityReply(0x6900)).single()
        assertEquals(6, capability.protocol)
        val query = ProtocolCodec.StreamDecoder().append(ProtocolCodec.capabilityQuery(0x6901)).single()
        assertEquals(6, query.protocol)
        assertEquals("""{"type":1}""", query.payload.toString(Charsets.UTF_8))
        assertEquals("""{"type":2,"ret":"OK","capabilities":[]}""", capability.payload.toString(Charsets.UTF_8))
        for (visible in listOf(true, false)) {
            val f = ProtocolCodec.StreamDecoder().append(ProtocolCodec.recordingVisibility(0x6800, visible)).single()
            assertEquals(0x0e, f.protocol)
            val msg = ProtocolCodec.message(f.payload)
            assertEquals(14, msg.type)
            assertEquals("""{"isAppForeground":$visible}""", msg.json)
            assertArrayEquals(byteArrayOf(), msg.audio)
        }
    }

    @Test fun distinguishReadbackFromTransportAndPartialReplies() {
        assertEquals(DeviceReadback.FAILED, DeviceReadback.from(false, false))
        assertEquals(DeviceReadback.STATUS_ONLY, DeviceReadback.from(true, false))
        assertEquals(DeviceReadback.SETTINGS_ONLY, DeviceReadback.from(false, true))
        assertEquals(DeviceReadback.VERIFIED, DeviceReadback.from(true, true))
        assertEquals(1.toByte(), ProtocolCodec.pairingIntent(false))
        assertEquals(2.toByte(), ProtocolCodec.pairingIntent(true))
    }
    @Test fun manualExistingBondUsesReconnectAndFreshRegistrationRemainsSeparate() {
        assertEquals(2.toByte(), ProtocolCodec.pairingIntentForLink(false, true))
        assertEquals(2.toByte(), ProtocolCodec.pairingIntentForLink(true, true))
        assertEquals(1.toByte(), ProtocolCodec.pairingIntentForLink(false, false))
        assertTrue(runCatching { ProtocolCodec.pairingIntentForLink(true, false) }.isFailure)
        assertEquals(2, ProtocolCodec.pairingStatus(byteArrayOf(23, 0, 1, 2)))
        assertEquals(1, ProtocolCodec.pairingStatus(byteArrayOf(22, 0, 1, 1)))
        assertNull(ProtocolCodec.pairingStatus(byteArrayOf(23, 0, 2, 2)))
        // Exact observed upstream raw notification, not a synthetic TLV.
        assertEquals(listOf(2, 0), ProtocolCodec.pairingStatusBytes(byteArrayOf(0x17, 0, 2, 2, 0)))
        assertEquals(2, ProtocolCodec.pairingStatus(byteArrayOf(0x17, 0, 2, 2, 0)))
        assertEquals(listOf(1, 255), ProtocolCodec.pairingStatusBytes(byteArrayOf(22, 0, 2, 1, -1)))
        assertNull(ProtocolCodec.pairingStatusBytes(byteArrayOf(31, 0, 1, 2)))
        assertNull(ProtocolCodec.pairingStatusBytes(byteArrayOf(23, 0, 1, 2, 0)))
    }
    @Test fun crownWakeUsesVerifiedGamesAndPreservesReportedUnsupportedSelection() {
        val policy = CrownWakePolicy
        assertEquals(listOf(0, 1, 2, 3, 4, 5), policy.choices(0, "1.0.7.15").map { it.first })
        for (version in listOf(null, "1.0.7.22", "1.0.7.14")) {
            assertEquals(listOf(0, 1, 2, 3), policy.choices(0, version).map { it.first })
            assertFalse(policy.canSelect(4, 0, version))
            assertFalse(policy.canSelect(5, 0, version))
            assertTrue(policy.canSelect(4, 4, version))
            assertTrue(policy.canSelect(5, 5, version))
            assertTrue(policy.choices(4, version).any { it.first == 4 && it.second.contains("지원 미확인") })
            assertTrue(policy.choices(5, version).any { it.first == 5 && it.second.contains("지원 미확인") })
        }
        assertFalse(policy.canSelect(6, 0, "1.0.7.15"))
        assertTrue(policy.canSelect(6, 6, "1.0.7.15"))
        assertTrue(policy.choices(6, null).any { it.first == 6 && it.second.contains("호스트 미지원") })
        assertTrue(policy.canSelect(0, 6, null))
        assertFalse(policy.canSelect(7, 0, "1.0.7.15"))
        assertFalse(policy.canSelect(-1, -1, "1.0.7.15"))
        assertTrue(policy.canSelect(4, 0, "1.0.7.15"))
        assertTrue(policy.canSelect(5, 0, "1.0.7.15"))
    }
    @Test fun rewindBatchRequiresExactSequenceAndBinaryLength() {
        val id = "rewind-test"
        fun packet(number: Int, finish: Boolean, bytes: ByteArray = ByteArray(240)): NativeLiveRewind.Packet =
            NativeLiveRewind.Packet(id, number, 1, finish, bytes)
        val batch = NativeLiveRewind.Batch(id)
        assertEquals(NativeLiveRewind.Admission.WAITING, batch.accept(packet(0, false)))
        assertEquals(NativeLiveRewind.Admission.DUPLICATE, batch.accept(packet(0, false)))
        assertEquals(NativeLiveRewind.Admission.INVALID, batch.accept(packet(2, true)))
        assertEquals(NativeLiveRewind.Admission.COMPLETE, batch.accept(packet(1, true)))
        assertEquals(2, batch.frames().size)
        assertEquals(NativeLiveRewind.Admission.INVALID, batch.accept(packet(2, true)))
        assertEquals(NativeLiveRewind.Admission.INVALID, NativeLiveRewind.Batch(id).accept(packet(0, true, ByteArray(239))))
        assertEquals(NativeLiveRewind.Admission.INVALID, NativeLiveRewind.Batch(id).accept(packet(0, true).copy(frameCount = 17)))
        assertEquals(NativeLiveRewind.Admission.INVALID, NativeLiveRewind.Batch(id).accept(packet(1, true)))
        assertFalse(CrownWakePolicy.canSelect(6, 0, "1.0.7.15"))
        assertTrue(CrownWakePolicy.canSelect(6, 0, "1.0.7.15", true))
        assertFalse(CrownWakePolicy.canSelect(6, 0, "1.0.7.22", true))
        assertFalse(CrownWakePolicy.choices(0, null, true).any { it.first == 6 })
    }
    @Test fun rewindRetiredIdAndQueuedResultStayBoundToTheOriginalSession() {
        val ids = NativeLiveRewind.RetiredIds()
        fun control(id: String, type: Int = 4): ProtocolCodec.Message =
            ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(NativeLiveRewind.BUSINESS, 1, type,
                org.json.JSONObject().put("id", id).toString())).single().decodedMessage
        val cancelled = NativeLiveRewind.cancelId(control("cancelled-before-audio"))
        assertEquals("cancelled-before-audio", cancelled)
        ids.remember(checkNotNull(cancelled))
        assertTrue("cancelled-before-audio" in ids)
        assertFalse("different-task" in ids)
        assertNull(NativeLiveRewind.cancelId(control("invalid id")))
        assertNull(NativeLiveRewind.cancelId(control("different-task", type = 2)))
        assertTrue(NativeLiveRewind.resultCurrent(false, 24_999L, 25_000L))
        assertFalse(NativeLiveRewind.resultCurrent(false, 25_000L, 25_000L))
        assertFalse(NativeLiveRewind.resultCurrent(true, 1L, 25_000L))
        repeat(32) { ids.remember("later-$it") }
        assertFalse("cancelled-before-audio" in ids)
        assertTrue("later-31" in ids)
        ids.clear()
        assertFalse("later-31" in ids)
    }
    @Test fun queuedPrivateResultRequiresFreshOwnerPermissionAndUnexpiredTicket() {
        val check = NativeLiveRewind.Companion::confirmWrite
        var live = true
        val immediate: (() -> Unit) -> Boolean = { action -> action(); true }
        assertTrue(check({ live }, immediate, { true }, 250))
        assertFalse(check({ live }, immediate, { false }, 250))
        assertFalse(check({ live }, immediate, { error("owner unavailable") }, 250))
        assertFalse(check({ live }, { false }, { true }, 250))
        assertFalse(check({ live }, { true }, { true }, 0))
        assertFalse(check({ live }, { action -> action(); live = false; true }, { true }, 250))
        assertFalse(check({ live }, immediate, { true }, 250))
    }
    @Test fun calendarLockRequiresMatchingCreationAndCurrentFieldsNotOnlyId() {
        fun row(id: Long, created: Long, title: String = "회의") = org.json.JSONObject()
            .put("eventID", id).put("createTime", created).put("title", title)
            .put("startTime", 1796601600L).put("endTime", 1796605200L)
        val original = row(7L, 1796600000000L)
        val claims = mapOf(7L to setOf(checkNotNull(PhoneCalendarSync.signature(original))))
        assertEquals(setOf(7L), PhoneCalendarSync.matchingManagedIds(claims, listOf(original)))
        assertEquals(setOf(7L), PhoneCalendarSync.matchingManagedIds(claims, listOf(row(7L, 1796600000L))))
        assertTrue(PhoneCalendarSync.matchingManagedIds(claims, listOf(row(7L, 1796600000000L, "수정됨"))).isEmpty())
        assertTrue(PhoneCalendarSync.matchingManagedIds(claims, listOf(row(7L, 1796600001000L))).isEmpty())
        assertTrue(PhoneCalendarSync.matchingManagedIds(claims, listOf(row(8L, 1796600000000L))).isEmpty())
        assertTrue(PhoneCalendarSync.matchingManagedIds(claims, emptyList()).isEmpty())
        assertTrue(PhoneCalendarSync.matchingManagedIds(claims, listOf(org.json.JSONObject().put("eventID", 8L).put("createTime", 1796600000000L))).isEmpty())
        // A claimed ID on a row missing fingerprint fields must not throw:
        // signature is null, the ID never locks, and the row stays foreign.
        val incompleteClaimed = org.json.JSONObject().put("eventID", 7L).put("createTime", 1796600000000L)
        assertNull(PhoneCalendarSync.signature(incompleteClaimed))
        assertTrue(PhoneCalendarSync.matchingManagedIds(claims, listOf(incompleteClaimed)).isEmpty())
        val noTitleClaimed = org.json.JSONObject().put("eventID", 7L).put("createTime", 1796600000000L)
            .put("startTime", 1796601600L).put("endTime", 1796605200L)
        assertNull(PhoneCalendarSync.signature(noTitleClaimed))
        assertTrue(PhoneCalendarSync.matchingManagedIds(claims, listOf(noTitleClaimed)).isEmpty())
        assertNull(PhoneCalendarSync.signature(org.json.JSONObject().put("eventID", "not-an-id")
            .put("createTime", 1796600000000L).put("title", "회의")
            .put("startTime", 1796601600L).put("endTime", 1796605200L)))
        assertTrue(PhoneCalendarSync.matchingManagedIds(claims, listOf(org.json.JSONObject()
            .put("createTime", 1796600000000L).put("title", "회의")
            .put("startTime", 1796601600L).put("endTime", 1796605200L))).isEmpty())
    }
    @Test fun calendarSyncKeepsIncompleteRowsForeignAndReadBackFailClosed() {
        fun complete(id: Long, title: String = "회의") = org.json.JSONObject()
            .put("eventID", id).put("createTime", 1796600000000L).put("title", title)
            .put("startTime", 1796601600L).put("endTime", 1796605200L)
        fun withoutId(row: org.json.JSONObject) = row.apply { remove("eventID") }
        fun copy(row: org.json.JSONObject) = org.json.JSONObject(row.toString())
        val owned = complete(7L)
        val foreignComplete = complete(8L)
        val missingId = withoutId(complete(9L))
        val badId = complete(10L).put("eventID", "not-an-id")
        val incompleteClaimed = org.json.JSONObject().put("eventID", 11L).put("createTime", 1796600000000L)
        val actual = listOf(owned, foreignComplete, missingId, badId, incompleteClaimed)
        // Foreign/used split must not throw on rows without a parseable
        // eventID: they stay foreign/preserved, the owned row stays out,
        // and every parseable ID is reserved against collision.
        val (foreign, used) = PhoneCalendarSync.foreignAndUsedIds(actual, setOf(7L))
        assertEquals(4, foreign.size)
        assertTrue(missingId in foreign)
        assertTrue(badId in foreign)
        assertTrue(incompleteClaimed in foreign)
        assertFalse(owned in foreign)
        assertEquals(setOf(7L, 8L, 11L), used)
        // Complete rows: exact read-back confirms; a changed owned row
        // (signature) or foreign row (fields) does not, and an observed
        // row that lost its eventID neither throws nor confirms.
        val outgoing = listOf(complete(7L), complete(8L))
        assertTrue(PhoneCalendarSync.readBackConfirmed(outgoing, outgoing.map { copy(it) }, setOf(7L)))
        assertFalse(PhoneCalendarSync.readBackConfirmed(outgoing,
            listOf(complete(7L, "수정됨"), copy(complete(8L))), setOf(7L)))
        assertFalse(PhoneCalendarSync.readBackConfirmed(outgoing,
            listOf(copy(complete(7L)), withoutId(complete(8L))), setOf(7L)))
        // Incomplete claimed-ID row: exact preservation confirms, but both
        // sides fingerprint-null (null == null) must not confirm a change.
        val incompleteOutgoing = listOf(complete(7L), incompleteClaimed)
        assertTrue(PhoneCalendarSync.readBackConfirmed(incompleteOutgoing,
            listOf(copy(complete(7L)), copy(incompleteClaimed)), setOf(7L)))
        assertFalse(PhoneCalendarSync.readBackConfirmed(incompleteOutgoing,
            listOf(copy(complete(7L)), copy(incompleteClaimed).put("startTime", 1796601600L)), setOf(7L)))
        // Missing eventID likewise: only exact preservation confirms.
        val noIdOutgoing = listOf(complete(7L), missingId)
        assertTrue(PhoneCalendarSync.readBackConfirmed(noIdOutgoing,
            listOf(copy(complete(7L)), copy(missingId)), setOf(7L)))
        assertFalse(PhoneCalendarSync.readBackConfirmed(noIdOutgoing,
            listOf(copy(complete(7L)), copy(missingId).put("title", "변경")), setOf(7L)))
        assertFalse(PhoneCalendarSync.readBackConfirmed(noIdOutgoing,
            listOf(copy(complete(7L))), setOf(7L)))
        // Duplicate identical outgoing rows need distinct observed copies:
        // one preserved copy must not confirm both sides when the other
        // copy changed at the same observed size (#751 review P3).
        val duplicateForeign = listOf(complete(8L), complete(8L))
        assertTrue(PhoneCalendarSync.readBackConfirmed(duplicateForeign,
            duplicateForeign.map { copy(it) }, setOf(7L)))
        assertFalse(PhoneCalendarSync.readBackConfirmed(duplicateForeign,
            listOf(copy(complete(8L)), complete(8L, "수정됨")), setOf(7L)))
        val duplicateOwned = listOf(complete(7L), complete(7L))
        assertTrue(PhoneCalendarSync.readBackConfirmed(duplicateOwned,
            duplicateOwned.map { copy(it) }, setOf(7L)))
        assertFalse(PhoneCalendarSync.readBackConfirmed(duplicateOwned,
            listOf(copy(complete(7L)), complete(7L, "수정됨")), setOf(7L)))
        val duplicateIncomplete = listOf(incompleteClaimed, copy(incompleteClaimed))
        assertTrue(PhoneCalendarSync.readBackConfirmed(duplicateIncomplete,
            duplicateIncomplete.map { copy(it) }, setOf(7L)))
        assertFalse(PhoneCalendarSync.readBackConfirmed(duplicateIncomplete,
            listOf(copy(incompleteClaimed), copy(incompleteClaimed).put("startTime", 1796601600L)), setOf(7L)))
        val duplicateNoId = listOf(missingId, copy(missingId))
        assertTrue(PhoneCalendarSync.readBackConfirmed(duplicateNoId,
            duplicateNoId.map { copy(it) }, setOf(7L)))
        assertFalse(PhoneCalendarSync.readBackConfirmed(duplicateNoId,
            listOf(copy(missingId), copy(missingId).put("title", "변경")), setOf(7L)))
        // Pre-send unchanged shortcut must also be a multiset: a duplicate
        // identical row on the device must not collapse into the single
        // outgoing copy (the old set comparison reported it unchanged and
        // never sent the list that would remove the duplicate).
        assertFalse(PhoneCalendarSync.sameRowMultiset(
            listOf(copy(complete(7L)), copy(complete(7L))), listOf(complete(7L))))
        assertTrue(PhoneCalendarSync.sameRowMultiset(
            listOf(copy(complete(7L)), copy(complete(7L))), listOf(complete(7L), complete(7L))))
        assertTrue(PhoneCalendarSync.sameRowMultiset(
            listOf(copy(complete(8L)), copy(complete(7L))), listOf(complete(7L), complete(8L))))
        assertFalse(PhoneCalendarSync.sameRowMultiset(
            listOf(copy(complete(7L))), listOf(complete(7L, "수정됨"))))
        assertFalse(PhoneCalendarSync.sameRowMultiset(
            listOf(copy(complete(7L))), listOf(complete(7L), complete(8L))))
        // Row equality is content equality, not toString() key order: a
        // device returning the same keys in another order is still the
        // same row (#754 review P3), at any depth, with multiplicity.
        fun reordered() = org.json.JSONObject()
            .put("endTime", 1796605200L).put("startTime", 1796601600L).put("title", "회의")
            .put("createTime", 1796600000000L).put("eventID", 7L)
        assertTrue(PhoneCalendarSync.sameRowMultiset(listOf(reordered()), listOf(complete(7L))))
        assertTrue(PhoneCalendarSync.sameRowMultiset(
            listOf(copy(complete(7L)), reordered()), listOf(complete(7L), complete(7L))))
        assertFalse(PhoneCalendarSync.sameRowMultiset(
            listOf(reordered(), reordered()), listOf(complete(7L))))
        val nestedA = complete(7L).put("meta", org.json.JSONObject().put("a", 1).put("b", 2))
        val nestedB = complete(7L).put("meta", org.json.JSONObject().put("b", 2).put("a", 1))
        val nestedChanged = complete(7L).put("meta", org.json.JSONObject().put("b", 2).put("a", 3))
        assertTrue(PhoneCalendarSync.sameRowMultiset(listOf(nestedB), listOf(nestedA)))
        assertFalse(PhoneCalendarSync.sameRowMultiset(listOf(nestedChanged), listOf(nestedA)))
        // Number notation must not matter: a device returning 7.0-style
        // values where the outgoing row has integers is the same row
        // (#755 review P3). Value equality, still type-sensitive.
        val numericDouble = complete(7L).put("startTime", 1796601600.0)
        assertTrue(PhoneCalendarSync.sameRowMultiset(listOf(numericDouble), listOf(complete(7L))))
        assertTrue(PhoneCalendarSync.sameRowMultiset(
            listOf(numericDouble, copy(complete(7L))), listOf(complete(7L), complete(7L))))
        assertFalse(PhoneCalendarSync.sameRowMultiset(
            listOf(numericDouble, numericDouble), listOf(complete(7L))))
        val nestedNumA = complete(7L).put("meta", org.json.JSONObject().put("a", 1))
        val nestedNumB = complete(7L).put("meta", org.json.JSONObject().put("a", 1.0))
        val nestedNumChanged = complete(7L).put("meta", org.json.JSONObject().put("a", 2.0))
        val nestedStringA = complete(7L).put("meta", org.json.JSONObject().put("a", "1"))
        val nestedBoolA = complete(7L).put("meta", org.json.JSONObject().put("a", true))
        assertTrue(PhoneCalendarSync.sameRowMultiset(listOf(nestedNumB), listOf(nestedNumA)))
        assertFalse(PhoneCalendarSync.sameRowMultiset(listOf(nestedNumChanged), listOf(nestedNumA)))
        assertFalse(PhoneCalendarSync.sameRowMultiset(listOf(nestedStringA), listOf(nestedNumA)))
        assertFalse(PhoneCalendarSync.sameRowMultiset(listOf(nestedBoolA), listOf(nestedNumA)))
        // The same value equality applies to incomplete-row exact
        // preservation in read-back: notation alone does not break it.
        val incompleteNumeric = copy(incompleteClaimed).put("createTime", 1796600000000.0)
        assertTrue(PhoneCalendarSync.readBackConfirmed(
            listOf(incompleteClaimed), listOf(incompleteNumeric), setOf(7L)))
        assertFalse(PhoneCalendarSync.readBackConfirmed(
            listOf(incompleteClaimed),
            listOf(copy(incompleteClaimed).put("createTime", 1796600000001.0)), setOf(7L)))
    }
    @Test fun expiredRecurringMasterUntilStopsBlockingCalendarFallback() {
        // The widened fallback window starts one day before the seven-day window.
        val low = java.time.LocalDate.of(2026, 12, 19).atStartOfDay(java.time.ZoneOffset.UTC)
            .toInstant().toEpochMilli()
        val day = 86_400_000L
        // UNTIL bounds recurrence starts, so a short event that ended long
        // before the window is expired in every UNTIL form.
        assertTrue(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20260101T000000Z", null, "PT1H", 0, 0, low))
        assertTrue(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20260101T000000", "", "PT1H", 0, 0, low))
        assertTrue(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=DAILY;UNTIL=20260101", null, "P1D", 0, 0, low))
        // A valid DTEND-DTSTART range is a trustworthy bound without DURATION.
        assertTrue(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20260101T000000Z", null, null, day, day + 3_600_000L, low))
        // PR #743 P2 counterexample: last start Dec 15 with P7D ends Dec 22,
        // inside the window, so the master must stay ambiguous.
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20261215T000000Z", null, "P7D", 0, 0, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20261215T000000Z", null, "P1W", 0, 0, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20261215T000000Z", null, null, day, day + 7 * day, low))
        // Genuinely expired short final occurrence, and the exact boundary:
        // UNTIL + duration + two-day margin must be strictly before low.
        assertTrue(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20261215T000000Z", null, "P1D", 0, 0, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20261216T000000Z", null, "P1D", 0, 0, low))
        // UNTIL inside the window or inside the zone/DST margin stays ambiguous.
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20261218T000000Z", null, "PT1H", 0, 0, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20261218T000000", null, "PT1H", 0, 0, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20261225T000000Z", null, "PT1H", 0, 0, low))
        // Re-review 14:20 KST P2 1: DTSTART after UNTIL is itself a possible
        // first occurrence, so expiry must use max(UNTIL, DTSTART). A DTSTART
        // inside the window stays ambiguous even with an old UNTIL, while a
        // DTSTART still provably before the window remains expired.
        val dec15 = java.time.LocalDate.of(2026, 12, 15).atStartOfDay(java.time.ZoneOffset.UTC)
            .toInstant().toEpochMilli()
        val dec17 = java.time.LocalDate.of(2026, 12, 17).atStartOfDay(java.time.ZoneOffset.UTC)
            .toInstant().toEpochMilli()
        val dec20 = java.time.LocalDate.of(2026, 12, 20).atStartOfDay(java.time.ZoneOffset.UTC)
            .toInstant().toEpochMilli()
        assertTrue(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20260101T000000Z", null, "PT1H", dec15, dec15 + 3_600_000L, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20260101T000000Z", null, "PT1H", dec17, dec17 + 3_600_000L, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20260101T000000Z", null, "PT1H", dec20, dec20 + 3_600_000L, low))
        // Re-review 14:20 KST P2 2: spaced RRULE keys must not bypass
        // duplicate-UNTIL or COUNT+UNTIL detection.
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20260101T000000Z; UNTIL=20261225T000000Z", null, "PT1H", 0, 0, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=DAILY; COUNT=10;UNTIL=20260101T000000Z", null, "PT1H", 0, 0, low))
        // PR #743 re-review P3 residue: a part whose key is only whitespace
        // trims to an empty key, so the rule is malformed and stays ambiguous
        // even when its UNTIL alone would be long expired. A merely spaced
        // real key still parses after trimming.
        assertTrue(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY; UNTIL=20260101T000000Z", null, "PT1H", 0, 0, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY; =x;UNTIL=20260101T000000Z", null, "PT1H", 0, 0, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;\t=x;UNTIL=20260101T000000Z", null, "PT1H", 0, 0, low))
        // Malformed or conflicting rules never prove expiry.
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20260230T000000Z", null, "PT1H", 0, 0, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20260101T000000Z;UNTIL=20261225T000000Z", null, "PT1H", 0, 0, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;FREQ=DAILY;UNTIL=20260101T000000Z", null, "PT1H", 0, 0, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=DAILY;COUNT=10;UNTIL=20260101T000000Z", null, "PT1H", 0, 0, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=not-a-date", null, "PT1H", 0, 0, low))
        // Unknown duration: missing, unparseable, or negative stays ambiguous
        // even when UNTIL is long past.
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20260101T000000Z", null, null, 0, 0, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20260101T000000Z", null, "garbage", 0, 0, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20260101T000000Z", null, "-P7D", 0, 0, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20260101T000000Z", null, "P", 0, 0, low))
        // Open-ended and RDATE-bearing rules never prove expiry.
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY", null, "PT1H", 0, 0, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore("FREQ=WEEKLY;UNTIL=20260101T000000Z", "20261225T090000Z", "PT1H", 0, 0, low))
        assertFalse(PhoneCalendarSync.recurringMasterExpiredBefore(null, null, "PT1H", 0, 0, low))
    }
    @Test fun stockScheduleSuggestionMatchesOneTypedUidAndDoesNotTreatOtherActionsAsApproval() {
        val uid = "0123456789abcdef0123456789abcdef"
        val policy = NativeScheduleSuggestion
        val approval = FollowUpPolicy.Approval("회의", 1796601600L, 1796605200L)
        val offer = policy.offer(uid, approval, java.time.ZoneId.of("Asia/Seoul"))
        assertEquals(uid, offer.getString("suggestUID"))
        assertEquals(1, offer.getInt("type"))
        assertEquals(1, offer.getInt("suggestType"))
        assertEquals("회의", offer.getString("title"))
        val withdrawal = policy.withdraw(uid)
        assertEquals(2, withdrawal.getInt("type"))
        assertEquals(uid, withdrawal.getString("suggestUID"))
        assertEquals(policy.CALENDAR, withdrawal.getInt("suggestType"))
        assertEquals(3, withdrawal.length())
        assertFalse(withdrawal.has("title"))
        assertFalse(withdrawal.has("cmd"))
        val withdrawFrame = ProtocolCodec.StreamDecoder().append(
            ProtocolCodec.display(policy.BUSINESS, 10, policy.OFFER, withdrawal.toString(), byteArrayOf())).single()
        assertEquals(policy.BUSINESS, withdrawFrame.protocol)
        val withdrawMessage = ProtocolCodec.message(withdrawFrame.payload)
        assertEquals(policy.OFFER, withdrawMessage.type)
        assertEquals(2, org.json.JSONObject(withdrawMessage.json!!).getInt("type"))
        assertNull(policy.parse(withdrawMessage))
        fun wire(body: String) = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(
            ProtocolCodec.display(0x15, 9, 0x22, body, byteArrayOf())).single().payload)
        val valid = """{"suggestUID":"$uid","suggestType":1,"cmd":1}"""
        val action = policy.parse(wire(valid))!!
        assertEquals(policy.ADD, action.command)
        assertEquals(NativeScheduleSuggestion.Disposition.ACCEPT, policy.disposition(uid, action, 100L, 101L, true, true))
        assertEquals(NativeScheduleSuggestion.Disposition.REJECT, policy.disposition(uid, action, 101L, 101L, true, true))
        assertEquals(NativeScheduleSuggestion.Disposition.REJECT, policy.disposition(uid, action, 100L, 101L, true, false))
        assertEquals(NativeScheduleSuggestion.Disposition.IGNORE, policy.disposition(uid, action, 100L, 101L, false, true))
        assertEquals(NativeScheduleSuggestion.Disposition.IGNORE, policy.disposition("ffffffffffffffffffffffffffffffff", action, 100L, 101L, true, true))
        assertTrue(policy.matches(uid, action, 100L, 101L))
        assertFalse(policy.matches(uid, action, 101L, 101L))
        assertFalse(policy.matches("ffffffffffffffffffffffffffffffff", action, 100L, 101L))
        assertEquals(policy.IGNORE, policy.parse(wire(valid.replace("\"cmd\":1", "\"cmd\":2")))?.command)
        assertNull(policy.parse(wire(valid.replace("\"cmd\":1", "\"cmd\":3"))))
        assertNull(policy.parse(wire(valid.replace("\"cmd\":1", "\"cmd\":1.5"))))
        assertNull(policy.parse(wire(valid.replace("\"suggestType\":1", "\"suggestType\":2"))))
        assertEquals(0, policy.result(uid, true).getInt("code"))
        assertEquals(1, policy.result(uid, false).getInt("code"))
    }
    @Test fun stockDashboardWorkSnapshotUsesArrayAndExactResultCode() {
        val row = DashboardWorkSnapshot.Entry("실제 작업 · 승인 대기", "pending")
        val command = DashboardWorkSnapshot.command(listOf(row), "12-09 16:00", "1796799600")
        val payload = command.getJSONObject("payload")
        val item = payload.getJSONArray("data").getJSONObject(0)
        assertEquals("workpal", item.getString("type"))
        val task = item.getJSONArray("data").getJSONObject(0)
        assertEquals("edith-work-status", task.getString("taskId"))
        assertEquals("EDITH 12-09 16:00 조회", task.getString("title"))
        assertEquals(row.name, task.getJSONArray("subtasks").getJSONObject(0).getString("name"))
        assertEquals("pending", task.getJSONArray("subtasks").getJSONObject(0).getString("status"))
        assertEquals(0, DashboardWorkSnapshot.data(emptyList(), "").length())
        // Stock dashboard mode and style are independent numeric fields.
        val layout = StockDashboardLayout.update(2, listOf(1, 7, 9), 4)
        assertEquals(2, layout.getInt("simple_mode"))
        assertEquals(4, layout.getInt("style"))
        assertFalse(layout.has("widget_enable"))
        assertFalse(StockDashboardLayout.update(2, listOf(1)).has("style"))
        assertTrue(StockDashboardLayout.matches(layout, 2, listOf(1, 7, 9), 4))
        assertFalse(StockDashboardLayout.matches(layout, 2, listOf(1, 7, 9), 3))
        assertNull(StockDashboardLayout.read(org.json.JSONObject(layout.toString()).put("style", "4")))
        assertNull(StockDashboardLayout.read(org.json.JSONObject(layout.toString()).put("style", 5)))
        assertNull(StockDashboardLayout.read(org.json.JSONObject(layout.toString()).put("simple_mode", 1.5)))
        assertNull(StockDashboardLayout.read(org.json.JSONObject(layout.toString()).put("widgets", org.json.JSONArray(listOf(1, 1)))))
        fun ack(code: Any) = org.json.JSONObject().put("cmd", DashboardWorkSnapshot.COMMAND)
            .put("payload", org.json.JSONObject().put("code", code))
        assertEquals(0, DashboardWorkSnapshot.code(ack(0)))
        assertEquals(1, DashboardWorkSnapshot.code(ack(1)))
        assertNull(DashboardWorkSnapshot.code(ack("0")))
        assertNull(DashboardWorkSnapshot.code(ack(0.5)))
        assertNull(DashboardWorkSnapshot.code(ack(2)))
        assertNull(DashboardWorkSnapshot.code(org.json.JSONObject().put("cmd", DashboardWorkSnapshot.COMMAND)
            .put("payload", org.json.JSONObject().put("value", 0))))
    }
    @Test fun bleControlAllowsOnlyReadAndExplicitWakeEnable() {
        assertTrue(ProtocolCodec.allowedBleLauncher(1, "request_general_status", 0, 0, ""))
        assertFalse(ProtocolCodec.allowedBleLauncher(1, "request_general_status", 1, 0, ""))
        assertFalse(ProtocolCodec.allowedBleLauncher(1, "request_general_settings", 0, 0, ""))
        assertTrue(ProtocolCodec.allowedBleLauncher(4, "request_general_settings", 0, 0, ""))
        assertTrue(ProtocolCodec.allowedBleLauncher(16, "set_ai_state", 1, 0, ""))
        assertTrue(ProtocolCodec.allowedBleLauncher(16, "set_ai_voice_wakeup", 1, 0, ""))
        assertFalse(ProtocolCodec.allowedBleLauncher(16, "set_ai_voice_wakeup", 0, 0, ""))
        assertFalse(ProtocolCodec.allowedBleLauncher(16, "set_ai_voice_wakeup", "1", 0, ""))
        assertFalse(ProtocolCodec.allowedBleLauncher(5, "privacy_config", 1, 0, ""))
        assertFalse(ProtocolCodec.allowedBleLauncher(16, "set_ai_state", 1, 0, "unexpected"))
        assertFalse(ProtocolCodec.allowedBleLauncher(4, "request_general_settings", 1, 0, ""))
    }
    @Test fun hostVisibilityUsesDocumentedRawCommand() {
        for (visible in listOf(true, false)) {
            val frame = ProtocolCodec.StreamDecoder().append(ProtocolCodec.hostVisibility(0x6800, visible)).single()
            assertEquals(0x10, frame.protocol)
            assertArrayEquals(byteArrayOf(0x1f, 0, 1, if (visible) 2 else 1), frame.payload)
            assertFalse(frame.acknowledgement)
        }
    }
    @Test fun independentDeviceCommandDoesNotEnableAmbientAuthorization() {
        val q = "안경 배터리 알려줘"
        assertEquals(LocalDeviceQuery.Kind.BATTERY, LocalDeviceQuery.parseExplicit(q)?.kind)
        assertEquals(LocalDeviceQuery.Kind.BATTERY, LocalDeviceQuery.parse(q, ConversationSource.NATIVE, false)?.kind)
        assertNull(LocalDeviceQuery.parse(q, ConversationSource.ALWAYS_ON, false))
        assertNull(LocalDeviceQuery.parse(q, ConversationSource.REALTIME, false))
        assertNull(LocalDeviceQuery.parse(q, ConversationSource.NATIVE, true))
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_SET, LocalDeviceQuery.parseExplicit("안경 밝기 5단계로 설정해줘")?.kind)
        assertNull(LocalDeviceQuery.parseExplicit("배터리"))
        assertNull(LocalDeviceQuery.parseExplicit("배터리가"))
        assertEquals(LocalDeviceQuery.Kind.BATTERY, LocalDeviceQuery.parseExplicit("베터리 얼마야")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BATTERY, LocalDeviceQuery.parseExplicit("배터리가 얼마나 남았어?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BATTERY, LocalDeviceQuery.parseExplicit("안경 밧데리 잔량 알려주세요")?.kind)
        assertNull(LocalDeviceQuery.parseExplicit("휴대폰 배터리 얼마야"))
        assertNull(LocalDeviceQuery.parseExplicit("배터리 얼마야 그리고 메일 보내줘"))
        assertNull(LocalDeviceQuery.parse("베터리 얼마야", ConversationSource.ALWAYS_ON, false))
        assertNull(LocalDeviceQuery.parse("베터리 얼마야", ConversationSource.NATIVE, true))
    }

    @Test fun nativeTypeNineWaitsForTypeTwoWriteAndSkipsAfterFailureOrExit() {
        val failures = mutableListOf<String>()
        val writes = mutableListOf<Pair<Int, Int>>()
        val pendingDone = mutableListOf<(Result<Unit>) -> Unit>()
        val transport = GlassesVoiceTransport({ bytes, claim, done ->
            if (claim()) {
                val m = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(bytes).single().payload)
                writes += m.type to org.json.JSONObject(m.json!!).optInt("rc", -1)
                pendingDone += done
            }
        }, {}, {}, {}, {}, {}, { failures += it })
        fun wake() {
            transport.receive(ProtocolCodec.StreamDecoder().append(
                ProtocolCodec.display(0x0d, 1, 1, """{"rc":1}""")).single())
        }
        fun peerExit() {
            transport.receive(ProtocolCodec.StreamDecoder().append(
                ProtocolCodec.display(0x0d, 1, 8, """{"rc":1}""")).single())
        }

        // 1. Failed type 2 local write must not send type 9.
        wake()
        transport.start(ConversationSource.NATIVE)
        assertEquals(listOf(2 to 1), writes)
        pendingDone.removeAt(0)(Result.failure(IllegalStateException("write failed")))
        assertEquals(listOf(2 to 1), writes)

        assertEquals(1, failures.size)
        assertTrue(failures.single().contains("write failed"))
        failures.clear()
        transport.disconnected()

        // 2. Peer exit while type 2 write is in flight must suppress type 9 even if write succeeds later.
        writes.clear()
        wake()
        transport.start(ConversationSource.NATIVE)
        assertEquals(listOf(2 to 1), writes)
        peerExit()
        pendingDone.removeAt(0)(Result.success(Unit))
        assertEquals(listOf(2 to 1), writes)

        assertTrue(failures.isEmpty())
        transport.disconnected()

        // 3. Successful type 2 write on an active matching wake sends type 9 once.
        writes.clear()
        wake()
        transport.start(ConversationSource.NATIVE)
        assertEquals(listOf(2 to 1), writes)
        pendingDone.removeAt(0)(Result.success(Unit))
        assertEquals(listOf(2 to 1, 9 to 1), writes)
        pendingDone.removeAt(0)(Result.success(Unit))
        assertEquals(listOf(2 to 1, 9 to 1), writes)
        assertTrue(failures.isEmpty())
    }
}
