// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class StandaloneDeviceProtocolTest {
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
        assertTrue(p.acceptAudio(true, "wake1", null, null, null))
        assertFalse(p.acceptAudio(true, "wake1", "wake1", null, null))
        assertFalse(p.acceptAudio(true, "wake1", "wake1", "answer1", null))
        assertFalse(p.acceptAudio(true, "wake1", null, "answer1", null))
        assertFalse(p.advance(true, "answer1", null, "old-answer"))
        assertTrue(p.advance(true, "answer1", null, "answer1"))
        assertTrue(p.advance(true, "answer1", null, ""))
        assertFalse(p.advance(true, "answer1", "answer1", "answer1"))
        assertFalse(p.advance(false, "answer1", null, ""))
        assertTrue(p.acceptAudio(true, "wake2", null, "answer1", "answer1"))
        assertFalse(p.acceptAudio(false, "wake2", null, "answer1", "answer1"))
        assertFalse(p.acceptAudio(true, null, null, null, null))
    }
    @Test fun nativeReplyCompletionNeedsAllWritesAndOnePeerSignal() {
        val reply = NativeReplyCompletion("wake-1")
        assertFalse(reply.peerCompleted("old"))
        assertFalse(reply.peerCompleted(""))
        assertFalse(reply.peerCompleted("wake1"))
        assertFalse(reply.allWritten)
        for (type in listOf(2, 9, 32)) assertFalse(reply.written(type, true))
        assertFalse(reply.allWritten)
        assertTrue(reply.written(12, true))
        assertTrue(reply.allWritten)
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
        assertEquals(2 to 2, writes.last()) // actual current owner can still stop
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
        take(2).done(Result.success(Unit))
        take(9).done(Result.success(Unit))
        val payload = take(32) // serial writer starts answer; callback not yet posted
        peer(11)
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
}
