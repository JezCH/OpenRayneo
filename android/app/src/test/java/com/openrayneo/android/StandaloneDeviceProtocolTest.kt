// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class StandaloneDeviceProtocolTest {
    @Test fun replyCoachVoicePreferenceIsExplicitAndCannotEnableCapture() {
        val p = ReplyCoachPolicy
        val work = p.preferenceCommand("응답 제안 업무 모드로 바꿔줘")!!
        assertEquals(p.SCENE_KEY, work.key)
        assertEquals("work", work.value)
        assertEquals("auto", p.preferenceCommand("응답 제안 일반 모드")?.value)
        assertEquals("personal", p.preferenceCommand("응답 제안 관계 모드로 설정해줘")?.value)
        assertEquals("social", p.preferenceCommand("응답 제안 모임 모드!")?.value)
        assertEquals(p.COUNT_KEY, p.preferenceCommand("응답 제안 후보 세 개로 바꿔줘")?.key)
        assertEquals("3", p.preferenceCommand("응답 제안 후보 세 개로 바꿔줘")?.value)
        assertEquals("2", p.preferenceCommand("응답 제안 초안 2개")?.value)
        for (bad in listOf("응답 제안 켜줘", "업무 모드", "응답 제안 업무 모드?", "응답 제안 업무 모드 하지 마",
            "응답 제안 업무 모드라고 말했어", "응답 제안 4개", "응답 제안 업무 모드 그리고 녹음", "응답 제안\n업무 모드"))
            assertNull(bad, p.preferenceCommand(bad))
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
    @Test fun voicePacketEvidenceUsesActualDurationAndExactDecoderTimestamp() {
        val twenty = byteArrayOf(0x08)
        val sixty = byteArrayOf(0x18)
        assertEquals(20_000L, VoicePacketActivity.durationUs(twenty))
        assertEquals(60_000L, VoicePacketActivity.durationUs(sixty))
        assertTrue(runCatching { VoicePacketActivity.durationUs(byteArrayOf(3)) }.isFailure)
        val ledger = VoicePacketActivity.Ledger()
        ledger.admit(0L, 60_000L, false)
        // A dropped packet cannot shift the flag of the next decoded packet.
        ledger.admit(60_000L, 20_000L, true)
        assertEquals(true, ledger.take(60_000L, 960))
        assertNull(ledger.take(60_000L, 960))
        assertNull(ledger.take(0L, 960))
        assertNull(ledger.take(80_000L, 960))
        ledger.admit(80_000L, 60_000L, false)
        ledger.clear()
        assertNull(ledger.take(80_000L, 2880))
        assertNull(VoicePacketActivity.mask("0", true, 3))
        assertNull(VoicePacketActivity.mask(8L, true, 3))
        assertNull(VoicePacketActivity.mask(null, false, 3))
        assertEquals(listOf(null, null), VoicePacketActivity.batch(List(2) { 60_000L },
            VoicePacketActivity.mask(null, false, 2), 0L, false))
        assertEquals(listOf(false), VoicePacketActivity.legacy(0, 0, listOf(60_000L)))
        assertEquals(listOf(true), VoicePacketActivity.legacy(1, 0, listOf(60_000L)))
        assertEquals(listOf(true), VoicePacketActivity.legacy(0, 1, listOf(60_000L)))
        assertEquals(listOf(null), VoicePacketActivity.legacy(null, 0, listOf(60_000L)))
        assertEquals(listOf(null), VoicePacketActivity.legacy("0", 0, listOf(60_000L)))
        assertEquals(listOf(null), VoicePacketActivity.legacy(2, 0, listOf(60_000L)))
        assertEquals(listOf(null, null), VoicePacketActivity.legacy(0, 0, listOf(60_000L, 60_000L)))
        assertEquals(listOf(null), VoicePacketActivity.legacy(0, 0, listOf(0L)))
        assertEquals(listOf(false, true, true, true, true), VoicePacketActivity.batch(List(5) { 60_000L }, 16L, 0L, true))
        assertEquals(listOf(null, null), VoicePacketActivity.batch(List(2) { 60_000L }, 0L, 0L, false))
        assertEquals(listOf(null, null), VoicePacketActivity.batch(List(2) { 60_000L }, null, 0L, true))

        // Replay the actual transport: cached bytes are never live PCM, and
        // only an exact locally issued round in this capture can mark its recording unverified.
        var task = ""
        var cache = 0
        var live = 0
        val roundEvents = mutableListOf<String>()
        val boundaryDiagnostics = mutableListOf<String>()
        val transport = GlassesVoiceTransport({ bytes, claim, done ->
            if (claim()) {
                val m = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(bytes).single().payload)
                if (m.type == 162) task = org.json.JSONObject(m.json!!).getString("taskId")
                done(Result.success(Unit))
            }
        }, {}, { roundEvents += "A1" }, { ended -> roundEvents += if (ended) "native-end" else "A5" },
            { live++; roundEvents += "audio" }, { _, _ -> live++; roundEvents += "audio" }, { fail(it) },
            diagnostic = { if (it.startsWith("rx life_log_continuity ")) boundaryDiagnostics += it },
            unverifiedLifeContinuity = { cache++ })
        fun peer(type: Int, body: org.json.JSONObject, bytes: ByteArray? = null) {
            transport.receive(ProtocolCodec.StreamDecoder().append(
                ProtocolCodec.display(0x0d, 1, type, body.toString(), bytes)).single())
        }
        transport.start(ConversationSource.ALWAYS_ON)
        assertFalse(transport.hasActiveLifeRound())
        peer(161, org.json.JSONObject())
        assertTrue(transport.hasActiveLifeRound())
        assertTrue(task.isNotBlank())
        peer(164, org.json.JSONObject().put("taskId", "previous"), byteArrayOf(1))
        peer(164, org.json.JSONObject(), byteArrayOf(1))
        peer(164, org.json.JSONObject().put("taskId", task).put("isFinish", true))
        assertEquals(0, cache)
        peer(164, org.json.JSONObject().put("taskId", task), byteArrayOf(1))
        assertEquals(1, cache)
        assertEquals(0, live)

        val packet = ByteArray(240).apply { this[0] = 0x08 }
        fun batch(mode: Int) = org.json.JSONObject().put("mode", mode).put("frameCount", 1)
            .put("vpuMask", 1).put("vadMask", 0)
        peer(163, batch(1).put("taskId", "previous"), packet)
        assertEquals(0, live)
        assertEquals(1, cache)
        peer(163, batch(1), packet)
        peer(163, batch(0).put("taskId", 123), packet)
        assertEquals(3, cache)
        assertEquals(0, live)
        peer(163, batch(1).put("taskId", task), packet)
        peer(163, batch(0).put("taskId", task), packet)
        peer(163, org.json.JSONObject().put("vpu", 1).put("vad", 0), packet)
        assertEquals(3, live)
        assertEquals(3, cache)
        peer(165, org.json.JSONObject().put("taskId", task))
        assertFalse(transport.hasActiveLifeRound())
        peer(164, org.json.JSONObject().put("taskId", task), byteArrayOf(1))
        assertEquals(4, cache) // late A4, same still-consented all-day record
        val retired = task
        // Immediate next wake after a tail burst/exit must have a distinct
        // identity. The actual decoder's worker drain needs device validation.
        peer(161, org.json.JSONObject())
        assertTrue(transport.hasActiveLifeRound())
        assertNotEquals(retired, task)
        peer(164, org.json.JSONObject().put("taskId", retired).put("isFinish", true))
        assertEquals(4, cache) // terminal marker alone does not prove bytes
        peer(164, org.json.JSONObject().put("taskId", retired), byteArrayOf(2))
        assertEquals(5, cache)
        assertEquals(3, live)
        repeat(2) { peer(163, batch(1).put("taskId", retired), packet) }
        assertEquals(7, cache) // same-record late audio is evidence, not PCM
        assertEquals(3, live)
        assertEquals(listOf("rx life_log_continuity reason=late_live_round"), boundaryDiagnostics)
        peer(165, org.json.JSONObject().put("taskId", retired))
        assertTrue(transport.hasActiveLifeRound())
        peer(165, org.json.JSONObject().put("taskId", org.json.JSONObject.NULL))
        peer(165, org.json.JSONObject().put("taskId", 42))
        assertTrue(transport.hasActiveLifeRound())
        assertEquals(9, cache)
        assertEquals(listOf("rx life_log_continuity reason=late_live_round",
            "rx life_log_continuity reason=invalid_exit_identity"), boundaryDiagnostics)
        peer(163, batch(0).put("taskId", task), packet)
        peer(165, org.json.JSONObject().put("taskId", task))
        assertEquals(listOf("A1", "audio", "audio", "audio", "A5", "A1", "audio", "A5"), roundEvents)
        val stopped = task
        // Late live packet with no currently open round also belongs to
        // the same record, until actual capture consent ends.
        peer(163, batch(0).put("taskId", stopped), packet)
        assertEquals(10, cache)
        assertEquals(2, boundaryDiagnostics.size)
        transport.stop()
        assertFalse(transport.hasActiveLifeRound())
        peer(164, org.json.JSONObject().put("taskId", stopped), byteArrayOf(1))
        peer(163, batch(0).put("taskId", stopped), packet)
        assertEquals(10, cache)
        transport.start(ConversationSource.ALWAYS_ON)
        peer(161, org.json.JSONObject())
        peer(164, org.json.JSONObject().put("taskId", stopped), byteArrayOf(1))
        peer(164, org.json.JSONObject().put("taskId", retired), byteArrayOf(1))
        peer(163, batch(1).put("taskId", retired), packet)
        assertEquals(10, cache) // prior record cannot mark the new one
        val disconnected = task
        peer(165, org.json.JSONObject().put("taskId", disconnected))
        transport.disconnected()
        transport.start(ConversationSource.ALWAYS_ON)
        peer(161, org.json.JSONObject())
        peer(164, org.json.JSONObject().put("taskId", disconnected), byteArrayOf(1))
        peer(163, batch(1).put("taskId", disconnected), packet)
        assertEquals(10, cache)
        assertEquals(4, live)
        peer(165, org.json.JSONObject()) // legacy absent-ID exit remains valid
        assertFalse(transport.hasActiveLifeRound())
        transport.stop()
    }
    @Test fun a4ObservationFoldsChunksAndDoesNotTreatFinishAsRecoveredAudio() {
        var task = ""
        var uncertain = 0
        val events = mutableListOf<String>()
        val transport = GlassesVoiceTransport({ bytes, claim, done ->
            if (claim()) {
                val m = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(bytes).single().payload)
                if (m.type == 162) task = org.json.JSONObject(m.json!!).getString("taskId")
                done(Result.success(Unit))
            }
        }, {}, {}, {}, { fail("A4 is not live PCM") }, { _, _ -> fail("A4 is not live PCM") }, { fail(it) },
            diagnostic = { if (it.startsWith("rx life_log_cache ")) events += it },
            unverifiedLifeContinuity = { uncertain++ })
        fun peer(type: Int, body: org.json.JSONObject = org.json.JSONObject(), bytes: ByteArray? = null) =
            transport.receive(ProtocolCodec.StreamDecoder().append(
                ProtocolCodec.display(0x0d, 1, type, body.toString(), bytes)).single())
        fun cached(id: String, size: Int = 0, finish: Any? = null) =
            peer(164, org.json.JSONObject().put("taskId", id).apply {
                if (finish != null) put("isFinish", finish)
            }, if (size > 0) ByteArray(size) else null)
        transport.start(ConversationSource.ALWAYS_ON)
        peer(161)
        val first = task
        repeat(50) { cached(first, 240) }
        assertEquals(1, events.size)
        cached(first, finish = "true")
        assertTrue(events.last().contains("phase=invalid_finish"))
        cached(first, finish = true)
        assertTrue(events.last().contains("phase=finish_with_observed_bytes"))
        assertTrue(events.last().contains("observedChunks=50 observedBytes=12000"))
        repeat(5) { cached(first, finish = true) }
        assertEquals(3, events.size)
        peer(165, org.json.JSONObject().put("taskId", first))
        peer(161)
        cached(first, 10)
        assertTrue(events.last().contains("owner=retired-current-record phase=bytes_after_finish"))
        cached(first, 20)
        assertEquals(4, events.size)
        cached(task, finish = true)
        assertTrue(events.last().contains("phase=finish_without_observed_bytes"))
        cached(task, 5)
        assertTrue(events.last().contains("phase=bytes_after_finish"))
        repeat(20) { cached("foreign", 100) }
        assertEquals(7, events.size)
        assertEquals(53, uncertain)
        assertTrue(events.all { it.contains("recovery=unverified") && !it.contains(first) })
        transport.stop()
        transport.start(ConversationSource.ALWAYS_ON)
        peer(161)
        cached(first, 240)
        assertEquals(53, uncertain)
        assertTrue(events.last().contains("phase=unowned"))
        transport.stop()
    }
    @Test fun reconnectLifeWakeIsOneShotFreshAndLinkScoped() {
        val hold = LifeReconnectWake<String>()
        hold.offer(7L, 100L, "actual A1")
        hold.offer(7L, 19_900L, "duplicate")
        assertNull(hold.take(7L, 20_100L)) // duplicate cannot extend deadline
        hold.offer(7L, 21_000L, "actual A1")
        assertNull(hold.take(8L, 21_001L))
        assertNull(hold.take(7L, 21_002L)) // wrong-link consumption retires it
        hold.offer(8L, 30_000L, "observed")
        val opening = requireNotNull(hold.take(8L, 30_001L))
        hold.clear() // prior consent ticket cancelled during start
        hold.restore(opening)
        assertEquals("observed", hold.take(8L, 30_100L)?.control)
        assertNull(hold.take(8L, 30_101L))
        hold.offer(8L, 31_000L, "revoked")
        hold.clear()
        assertNull(hold.take(8L, 31_001L))
        hold.offer(8L, 40_000L, "stale opening")
        val stale = hold.detach()
        hold.restore(stale)
        hold.offer(8L, 60_001L, "duplicate during opening")
        assertNull(hold.take(8L, 60_002L))
    }
    @Test fun reconnectFirstNonemptyRoundHasUnverifiedTimeAndNextRoundIsNormal() {
        var task = ""
        val rounds = mutableListOf<String>()
        var packets = 0
        val transport = GlassesVoiceTransport({ bytes, claim, done ->
            if (claim()) {
                val m = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(bytes).single().payload)
                if (m.type == 162) task = org.json.JSONObject(m.json!!).getString("taskId")
                done(Result.success(Unit))
            }
        }, {}, { rounds += "normal" }, {}, {}, { _, _ -> packets++ }, { fail(it) },
            beginReconnectRound = { rounds += "unverified" })
        fun peer(type: Int, body: org.json.JSONObject = org.json.JSONObject(), audio: ByteArray? = null) {
            transport.receive(ProtocolCodec.StreamDecoder().append(
                ProtocolCodec.display(0x0d, 1, type, body.toString(), audio)).single())
        }
        fun exit() = peer(165, org.json.JSONObject().put("taskId", task))
        fun audio() = peer(163, org.json.JSONObject().put("taskId", task).put("mode", 1).put("frameCount", 1),
            ByteArray(240).apply { this[0] = 0x08 })
        transport.start(ConversationSource.ALWAYS_ON, reconnectRecord = true)
        peer(161); exit() // no valid audio: do not consume first-round uncertainty
        peer(161); audio(); audio(); exit()
        peer(161); audio(); exit()
        assertEquals(listOf("unverified", "unverified", "normal"), rounds)
        assertEquals(3, packets)
        transport.stop()
        transport.start(ConversationSource.ALWAYS_ON)
        peer(161)
        assertEquals("normal", rounds.last())
        transport.stop()
    }
    @Test fun reconnectA2DeadlineAppliesAtSocketAdmissionAndA8RequiresWrite() {
        data class Pending(val type: Int, val claim: () -> Boolean, val done: (Result<Unit>) -> Unit)
        val pending = java.util.ArrayDeque<Pending>()
        val events = mutableListOf<String>()
        var now = 19_999L
        val transport = GlassesVoiceTransport({ bytes, claim, done ->
            val message = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(bytes).single().payload)
            pending.addLast(Pending(message.type, claim, done))
        }, {}, { events += "begin" }, { events += "end" }, {}, { _, _ -> }, { fail(it) },
            unverifiedLifeContinuity = { events += "uncertain" }, lifeClock = { now })
        fun wake() = ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0d, 1, 161, "{}")).single()
        fun deliver(type: Int, success: Boolean) {
            val next = pending.removeFirst()
            assertEquals(type, next.type)
            assertEquals(success, next.claim())
            next.done(if (success) Result.success(Unit) else Result.failure(RayneoConnection.WriteNotSubmitted()))
        }
        transport.start(ConversationSource.ALWAYS_ON)
        deliver(20, true)
        transport.receiveReconnectWake(wake(), 20_000L)
        assertEquals(1, pending.size) // no A8 until A2 write success
        now = 20_000L
        deliver(162, false)
        assertTrue(pending.isEmpty())
        assertFalse(transport.hasActiveLifeRound())
        assertEquals(ConversationSource.ALWAYS_ON, transport.source)
        assertEquals(listOf("begin", "uncertain", "end"), events)
        transport.receiveReconnectWake(wake(), 20_000L)
        assertTrue(pending.isEmpty())
        now = 21_000L
        transport.receiveReconnectWake(wake(), 22_000L)
        deliver(162, true)
        deliver(168, true)
        assertTrue(transport.hasActiveLifeRound())
        transport.stop()
        deliver(20, true)
    }
    @Test fun lifeLogSwitchResultRequiresExactNumericSuccess() {
        val failures = mutableListOf<String>()
        val transport = GlassesVoiceTransport({ _, claim, done -> if (claim()) done(Result.success(Unit)) },
            {}, {}, {}, {}, { _, _ -> }, { failures += it })
        transport.start(ConversationSource.ALWAYS_ON)
        fun result(payload: String) {
            val frame = ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0f, 1, 21,
                """{"cmd":"life_log_switch_result","payload":$payload}""")).single()
            transport.receive(frame)
        }
        result("""{"value":0}""")
        assertTrue(failures.isEmpty())
        result("""{"value":"0"}""")
        result("""{"value":0.5}""")
        result("""{}""")
        assertEquals(3, failures.size)
        assertTrue(failures.all { it.contains("응답 형식 미확인") })
        result("""{"value":1}""")
        result("""{"value":2}""")
        result("""{"value":4}""")
        assertTrue(failures[3].contains("마이크 권한"))
        assertTrue(failures[4].contains("안경 접힘"))
        assertTrue(failures[5].contains("설정 적용 실패"))
    }
    @Test fun lifeLogTailWatermarkCannotSettleLaterRoundOrUnfinishedStop() {
        val tail = LifeLogTailFence()
        assertFalse(tail.pending()) // armed but no admitted audio
        tail.admit(); tail.admit()
        val firstExit = tail.watermark()
        assertTrue(tail.pending()) // A5 observed; EOS not yet completed
        tail.admit() // next A1 is already queued
        tail.settle(firstExit)
        assertTrue(tail.pending()) // earlier EOS must not settle next round
        tail.settle(tail.watermark())
        assertFalse(tail.pending())
        tail.admit()
        assertTrue(tail.pending()) // explicit stop/disconnect before EOS
        tail.reset()
        assertFalse(tail.pending()) // new generation, no inherited evidence
    }
    @Test fun lifeLogExitResultPreservesUncertaintyWithoutStoppingAnotherRound() {
        var task = ""
        val events = mutableListOf<String>()
        val diagnostics = mutableListOf<String>()
        val transport = GlassesVoiceTransport({ bytes, claim, done ->
            if (claim()) {
                val m = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(bytes).single().payload)
                if (m.type == 162) task = org.json.JSONObject(m.json!!).getString("taskId")
                done(Result.success(Unit))
            }
        }, {}, { events += "begin" }, { events += "end" }, {}, { _, _ -> }, { fail(it) },
            diagnostic = { if (it.startsWith("rx life_log_continuity ")) diagnostics += it },
            unverifiedLifeContinuity = { events += "uncertain" })
        fun peer(type: Int, body: org.json.JSONObject = org.json.JSONObject()) {
            transport.receive(ProtocolCodec.StreamDecoder().append(
                ProtocolCodec.display(0x0d, 1, type, body.toString())).single())
        }
        transport.start(ConversationSource.ALWAYS_ON)
        peer(161)
        peer(165, org.json.JSONObject().put("taskId", "foreign").put("rc", 9))
        assertEquals(listOf("begin"), events)
        // AP sendAbort payload is rc-only. Preserve the owned legacy exit.
        peer(165, org.json.JSONObject().put("rc", 9))
        assertEquals(listOf("begin", "uncertain", "end"), events)
        assertFalse(transport.hasActiveLifeRound())
        assertEquals(ConversationSource.ALWAYS_ON, transport.source)
        val retired = task
        peer(161)
        peer(165, org.json.JSONObject().put("taskId", retired).put("rc", 9))
        assertTrue(transport.hasActiveLifeRound())
        assertEquals(listOf("begin", "uncertain", "end", "begin", "uncertain"), events)
        peer(165, org.json.JSONObject().put("taskId", task).put("rc", 0))
        assertEquals("end", events.last())
        peer(161)
        peer(165, org.json.JSONObject().put("taskId", task).put("rc", "0"))
        assertEquals(listOf("begin", "uncertain", "end", "begin", "uncertain", "end",
            "begin", "uncertain", "end"), events)
        peer(161)
        peer(165) // absent rc is a legacy terminal observation, not proof of loss
        assertEquals(listOf("rx life_log_continuity reason=peer_abnormal_exit",
            "rx life_log_continuity reason=invalid_exit_code"), diagnostics)
        val beforeStop = events.toList()
        transport.stop()
        transport.start(ConversationSource.ALWAYS_ON)
        peer(165, org.json.JSONObject().put("taskId", retired).put("rc", 9))
        assertEquals(beforeStop, events)
        transport.stop()
    }
    @Test fun lifeAudioRequiresCurrentA2AdmissionNotLocalCompletion() {
        data class Pending(val type: Int, val claim: () -> Boolean, val done: (Result<Unit>) -> Unit)
        val writes = java.util.ArrayDeque<Pending>()
        val events = mutableListOf<String>()
        var task = ""
        val transport = GlassesVoiceTransport({ bytes, claim, done ->
            val m = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(bytes).single().payload)
            if (m.type == 162) task = org.json.JSONObject(m.json!!).getString("taskId")
            writes.addLast(Pending(m.type, claim, done))
        }, {}, {}, {}, {}, { _, _ -> events += "audio" }, { fail(it) },
            unverifiedLifeContinuity = { events += "uncertain" })
        fun peer(type: Int, body: org.json.JSONObject = org.json.JSONObject(), bytes: ByteArray? = null) =
            transport.receive(ProtocolCodec.StreamDecoder().append(
                ProtocolCodec.display(0x0d, 1, type, body.toString(), bytes)).single())
        fun audio(owned: Boolean = true) = peer(163,
            org.json.JSONObject().apply { if (owned) put("taskId", task).put("mode", 0).put("frameCount", 1) },
            ByteArray(240).apply { this[0] = 0x08 })
        fun pop(type: Int): Pending = writes.removeFirst().also { assertEquals(type, it.type) }
        fun finish(type: Int) { val item = pop(type); assertTrue(item.claim()); item.done(Result.success(Unit)) }
        transport.start(ConversationSource.ALWAYS_ON)
        finish(20)
        peer(161)
        val a2 = pop(162)
        audio(); audio(false)
        assertEquals(listOf("uncertain", "uncertain"), events)
        assertTrue(a2.claim())
        audio() // legitimate peer response before local callback
        assertEquals("audio", events.last())
        a2.done(Result.success(Unit)); finish(168)
        peer(165, org.json.JSONObject().put("rc", 0))
        peer(161)
        val retired = pop(162)
        peer(165, org.json.JSONObject().put("rc", 0))
        peer(161)
        assertFalse(retired.claim())
        retired.done(Result.failure(RayneoConnection.WriteNotSubmitted()))
        val oldA8 = pop(168)
        assertFalse(oldA8.claim())
        oldA8.done(Result.failure(RayneoConnection.WriteNotSubmitted()))
        audio()
        assertEquals("uncertain", events.last())
        finish(162); audio(); finish(168)
        assertEquals(listOf("uncertain", "uncertain", "audio", "uncertain", "audio"), events)
    }
    @Test fun lifeAudioRequiresExactSuppliedFrameCountAndBinaryPayload() {
        for (invalid in listOf<Any>("1", 1.5, org.json.JSONObject.NULL, 0, 32)) {
            val events = mutableListOf<String>()
            var task = ""
            val transport = GlassesVoiceTransport({ bytes, claim, done ->
                val m = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(bytes).single().payload)
                if (m.type == 162) task = org.json.JSONObject(m.json!!).getString("taskId")
                if (claim()) done(Result.success(Unit))
            }, {}, {}, {}, {}, { _, _ -> events += "audio" }, { events += "failure" },
                unverifiedLifeContinuity = { events += "uncertain" })
            fun peer(type: Int, body: org.json.JSONObject, audio: ByteArray? = null) =
                transport.receive(ProtocolCodec.StreamDecoder().append(
                    ProtocolCodec.display(0x0d, 1, type, body.toString(), audio)).single())
            transport.start(ConversationSource.ALWAYS_ON)
            peer(161, org.json.JSONObject())
            peer(163, org.json.JSONObject().put("taskId", task).put("frameCount", invalid), ByteArray(240))
            assertEquals(listOf("uncertain", "failure"), events)
        }
        val events = mutableListOf<String>()
        var task = ""
        val transport = GlassesVoiceTransport({ bytes, claim, done ->
            val m = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(bytes).single().payload)
            if (m.type == 162) task = org.json.JSONObject(m.json!!).getString("taskId")
            if (claim()) done(Result.success(Unit))
        }, {}, {}, {}, {}, { _, _ -> events += "audio" }, { events += "failure" },
            unverifiedLifeContinuity = { events += "uncertain" })
        transport.start(ConversationSource.ALWAYS_ON)
        transport.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0d, 1, 161, "{}")).single())
        // Absent legacy count still infers a complete 240-byte packet.
        transport.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0d, 1, 163, "{}", ByteArray(240))).single())
        transport.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0d, 1, 163,
            org.json.JSONObject().put("taskId", task).put("frameCount", 1).toString())).single())
        assertEquals(listOf("audio", "uncertain", "failure"), events)
    }
    @Test fun invalidLifeLogFrameMarksContinuityBeforeTerminalFailure() {
        var task = ""
        val events = mutableListOf<String>()
        val transport = GlassesVoiceTransport({ bytes, claim, done ->
            if (claim()) {
                val m = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(bytes).single().payload)
                if (m.type == 162) task = org.json.JSONObject(m.json!!).getString("taskId")
                done(Result.success(Unit))
            }
        }, {}, {}, {}, { events += "audio" }, { _, _ -> events += "audio" }, { events += "failure" },
            unverifiedLifeContinuity = { events += "uncertain" })
        transport.start(ConversationSource.ALWAYS_ON)
        transport.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0d, 1, 161, "{}")).single())
        fun malformed(id: String) = transport.receive(ProtocolCodec.StreamDecoder().append(
            ProtocolCodec.display(0x0d, 1, 163, org.json.JSONObject().put("taskId", id).put("frameCount", 1).toString(), byteArrayOf(1))).single())
        malformed("retired")
        assertTrue(events.isEmpty())
        malformed(task)
        assertEquals(listOf("uncertain", "failure"), events)
    }
    @Test fun voiceGateKeepsUnknownAudioAndUsesSampleBasedHangover() {
        val gate = VoiceGate()
        fun pcm(n: Int) = ConversationPCM(listOf(FloatArray(n) { 1f }))
        assertEquals(960, gate.apply(pcm(960), null).channels[0].count { it == 1f })
        assertEquals(960, gate.apply(pcm(960), true).channels[0].count { it == 1f })
        assertEquals(8000, gate.apply(pcm(9000), false).channels[0].count { it == 1f })
        assertEquals(0, gate.apply(pcm(320), false).channels[0].count { it == 1f })
        gate.apply(pcm(320), true)
        gate.clearBoundary()
        assertEquals(0, gate.apply(pcm(960), false).channels[0].count { it == 1f })
        assertTrue(gate.summary().contains("미확인 구간 원본 통과"))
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
        assertFalse(p.advance(true, "answer1", null, " "))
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
        for (type in listOf(2, 9)) assertFalse(reply.written(type, true))
        reply.answerWriteClaimed()
        assertFalse(reply.peerCompleted("wake1"))
        assertFalse(reply.written(32, true))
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
            { ledger.arrive(transport.wakeId!!, 100L) }, {}, { if (it) nativeEnds++ }, {}, { _, _ -> }, { fail(it) },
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
        }, {}, {}, {}, {}, { _, _ -> }, { fail(it) })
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
        }, {}, {}, { if (it) exits++ }, { packets++ }, { _, _ -> }, { fail(it) })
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
        }, { wakes++ }, {}, {}, {}, { _, _ -> }, { fail(it) })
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
    @Test fun nativeCompletionDoesNotReusePrematureOrMalformedPeerEvent() {
        val writes = java.util.ArrayDeque<Pair<() -> Boolean, (Result<Unit>) -> Unit>>()
        var wakes = 0
        val transport = GlassesVoiceTransport({ _, claim, done -> writes.addLast(claim to done) },
            { wakes++ }, {}, {}, {}, { _, _ -> }, { fail(it) })
        fun peer(type: Int, json: String) {
            transport.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x0d, 1, type, json)).single())
        }
        fun drain() {
            while (writes.isNotEmpty()) {
                val (claim, done) = writes.removeFirst()
                assertTrue(claim())
                done(Result.success(Unit))
            }
        }
        peer(1, """{"rc":1}""")
        val wake = transport.wakeId!!
        val sid = wake.replace("-", "").lowercase()
        transport.start(ConversationSource.NATIVE)
        drain()
        assertTrue(transport.reply("answer", "question", wake))
        val correlated = org.json.JSONObject().put("sid", sid).toString()
        peer(11, correlated)
        drain()
        assertEquals(1, wakes)
        assertEquals(wake, transport.wakeId)
        for (bad in listOf("""{"sid":" "}""", """{"sid":null}""", """{"sid":true}""",
            """{"sid":17}""", """{"sid":[]}""", """{"sid":{}}""", """{"sid":"other"}""")) {
            peer(11, bad)
            assertEquals(1, wakes)
            assertEquals(wake, transport.wakeId)
        }
        peer(11, correlated)
        assertEquals(2, wakes)
        assertNotEquals(wake, transport.wakeId)
        peer(11, correlated)
        assertEquals(2, wakes)
        assertTrue(writes.isEmpty())
    }

}
