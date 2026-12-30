// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Test
import org.junit.Assert.*
import org.json.JSONObject

class NativeDualCaptionPolicyTest {
    @Test fun glassesTranscriptionReusesKoreanOutputWithoutChangingStartOrLayoutContract() {
        val config = JSONObject()
        for ((mode, replyMode) in listOf("classic" to "classic", "title" to "title", "multi_transcript" to "title")) {
            val json = JSONObject().put("sid", "peer-sid").put("code", 1).put("settings",
                JSONObject().put("mode", mode).put("source_language", "en-US").put("target_language", "")
                    .put("direction", "ahead").put("save_audio", false))
            val frame = ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(0x13, 1, 1, json.toString())).single()
            val request = checkNotNull(NativeSubtitleStart.parse(frame))
            val negotiated = request.withUnifiedKoreanOutput(config, taggedInstalled = true)
            assertTrue(negotiated.automaticKorean)
            assertTrue(negotiated.captions)
            assertFalse(negotiated.phoneOriginated)
            assertFalse(negotiated.segmentedPresentation)
            assertEquals(request.stockStartMode, negotiated.stockStartMode)
            assertEquals("peer-sid", negotiated.sid)
            val reply = negotiated.reply()
            assertEquals("peer-sid", reply.getString("sid"))
            assertEquals(1, reply.getInt("code"))
            val settings = reply.getJSONObject("final_settings")
            assertEquals(replyMode, settings.getString("mode"))
            assertEquals("ko-KR", settings.getString("source_language"))
            assertEquals("", settings.getString("target_language"))
            assertFalse(settings.getBoolean("save_audio"))
            assertFalse(settings.has("automaticKorean"))
            val display = negotiated.displayResult("안녕하세요", null, true)
            assertEquals(3, display.getInt("mode"))
            assertEquals("안녕하세요", display.getJSONObject("content").getString("source_transcript"))
            assertEquals(request, request.withUnifiedKoreanOutput(config, taggedInstalled = false))
            assertEquals(request, request.withUnifiedKoreanOutput(JSONObject().put("nativeSeparateChannels", true), true))
        }
        val explicit = NativeSubtitleStart("peer-sid", "bilingual", "en-US", "ko-KR", "ahead")
        assertEquals(explicit, explicit.withUnifiedKoreanOutput(config, true))
        val phone = NativeSubtitleStart.phone("en-US")
        assertEquals(phone, phone.withUnifiedKoreanOutput(config, true))
    }

    @Test fun stockClassicMultispeakerTranslationIsSeparateFromBilingualAndTranscription() {
        val classic = NativeCaptionLayout.choose(captions = false, segmented = true, classicTranslation = true)
        assertEquals("multi_classic", classic.setting)
        assertEquals(4, classic.displayMode)
        assertEquals(1, classic.mode)
        assertEquals(NativeCaptionLayout.MULTI_BILINGUAL, NativeCaptionLayout.choose(false, true))
        assertEquals(NativeCaptionLayout.MULTI_TRANSCRIPT, NativeCaptionLayout.choose(true, true, true))
        assertEquals(NativeCaptionLayout.TRANSLATION, NativeCaptionLayout.choose(false, false, true))
        assertEquals(NativeCaptionLayout.TRANSCRIPT, NativeCaptionLayout.choose(true, false, true))
        val presentation = NativeCaptionPresentation()
        val sync = presentation.syncRequest("sid", classic)
        assertEquals("multi_classic", sync.getJSONObject("settings").getString("mode"))
        presentation.syncWritten(classic)
        val content = PageContent("translation", "hello", "안녕하세요", true,
            captionSegment = NativeCaptionSegment(1L, 2))
        val result = presentation.segmentResult("sid", content)!!
        assertEquals(4, result.getInt("display_mode"))
        assertEquals(1, result.getInt("mode"))
        assertEquals(1, result.getInt("status"))
        assertEquals(0, result.getJSONObject("content").getInt("label"))
        assertEquals("hello", result.getJSONObject("content").getString("source_transcript"))
        assertEquals("안녕하세요", result.getJSONObject("content").getString("target_translation"))
        assertFalse(classic.isFinal(content.copy(answer = "")))
        assertTrue(presentation.needsSync(NativeCaptionLayout.MULTI_BILINGUAL))
        assertFalse(NativeSubtitleStart.phone("en-US", "ko-KR").copy(
            segmentedPresentation = true, segmentedClassicTranslation = true).reply()
            .getJSONObject("final_settings").has("segmentedClassicTranslation"))
    }

    @Test fun nativeCaptionInputKeepsIndependentPcmAndFilterHistories() {
        val input = NativeCaptionInput()
        val firstReference = ConversationAudio()
        val secondReference = ConversationAudio()
        val left = ShortArray(481) { (12000 + it % 13).toShort() }
        val right = ShortArray(481) { (-12000 - it % 13).toShort() }
        val first = input.convert(left, right)
        assertEquals(2, input.channelCount)
        assertEquals(2, first.size)
        assertArrayEquals(firstReference.convert(left), first[0], 0f)
        assertArrayEquals(secondReference.convert(right), first[1], 0f)
        assertTrue(first[0].any { it > 0.2f })
        assertTrue(first[1].any { it < -0.2f })
        val tailLeft = ShortArray(479) { if (it < 64) 6000.toShort() else 0.toShort() }
        val tailRight = ShortArray(479) { if (it < 64) 0.toShort() else 9000.toShort() }
        val next = input.convert(tailLeft, tailRight)
        assertArrayEquals(firstReference.convert(tailLeft), next[0], 0f)
        assertArrayEquals(secondReference.convert(tailRight), next[1], 0f)
        assertEquals(320, first[0].size + next[0].size)
        assertTrue(runCatching { input.convert(left, shortArrayOf(1)) }.isFailure)
        assertTrue(runCatching { input.convert(left, shortArrayOf()) }.isFailure)
        input.reset()
        assertEquals(0, input.channelCount)
        val mono = input.convert(left, shortArrayOf())
        assertEquals(1, input.channelCount)
        assertEquals(1, mono.size)
        assertArrayEquals(ConversationAudio().convert(left), mono[0], 0f)
        assertTrue(runCatching { input.convert(left, right) }.isFailure)
        input.reset()
        assertEquals(2, input.convert(left, right).size)
    }

    @Test fun peerPauseRetiresOnlyGlassesMicrophoneHypothesesWithoutChangingSid() {
        val request = NativeSubtitleStart("same-sid", "bilingual", "ko-KR", "en-US", "ahead")
        val old = TranslationView("이전 발화", "old speech", true)
        val page = PageContent("translation", old.source, old.target, old.final)
        val state = GlassesState(intent = DisplayIntent.Translation, link = LinkState(LinkPhase.FULL),
            session = PageSession(1, PageMode.PROMPT, PagePhase.READY, page, page, nativeSubtitle = request),
            translation = old)
        val paused = GlassesCoordinator.reduce(state, GlassesEvent.SessionSignal(1, PageSignal.NativePaused))
        assertTrue(paused.state.session!!.nativePaused)
        assertEquals("same-sid", paused.state.session!!.nativeSubtitle!!.sid)
        assertEquals(TranslationView(), paused.state.translation)
        assertTrue(paused.effects.contains(GlassesEffect.StopAudio))
        val late = GlassesCoordinator.reduce(paused.state, GlassesEvent.TranslationText(old))
        assertEquals(TranslationView(), late.state.translation)
        assertTrue(late.effects.none { it is GlassesEffect.UpdatePage })
        val resumed = GlassesCoordinator.reduce(late.state, GlassesEvent.SessionSignal(1, PageSignal.NativeResumed(2)))
        assertFalse(resumed.state.session!!.nativePaused)
        assertEquals("same-sid", resumed.state.session!!.nativeSubtitle!!.sid)
        assertTrue(resumed.effects.contains(GlassesEffect.StartAudio(1, 2)))
        assertTrue(resumed.effects.none { it is GlassesEffect.StartPage || it is GlassesEffect.ClosePage })
        val fresh = GlassesCoordinator.reduce(resumed.state, GlassesEvent.TranslationText(old))
        assertEquals(old, fresh.state.translation)
        assertTrue(fresh.effects.any { it is GlassesEffect.UpdatePage })

        val playback = state.copy(mediaCaptionMode = true, session = state.session!!.copy(receivesGlassesAudio = false))
        val playbackPaused = GlassesCoordinator.reduce(playback, GlassesEvent.SessionSignal(1, PageSignal.NativePaused))
        assertEquals(old, playbackPaused.state.translation)
        val playbackText = TranslationView("Hello", "안녕하세요", true)
        assertEquals(playbackText, GlassesCoordinator.reduce(playbackPaused.state,
            GlassesEvent.TranslationText(playbackText)).state.translation)
        val playbackResumed = GlassesCoordinator.reduce(playbackPaused.state, GlassesEvent.SessionSignal(1, PageSignal.NativeResumed(2)))
        assertTrue(playbackResumed.effects.none { it is GlassesEffect.StartAudio })
    }

    @Test fun stockType5TranslationUsesTranslationModeNotTranscriptionMode() {
        val classic = NativeSubtitleStart("sid", "classic", "ko-KR", "", "ahead")
        val caption = classic.displayResult("안녕하세요", "ignored", true)
        assertEquals("sid", caption.getString("sid"))
        assertEquals(3, caption.getInt("mode"))
        assertEquals(1, caption.getInt("status"))
        assertEquals("안녕하세요", caption.getJSONObject("content").getString("source_transcript"))
        assertFalse(caption.getJSONObject("content").has("target_translation"))
        for (bilingual in listOf(classic.copy(mode = "bilingual", target = "en-US"),
                                 NativeSubtitleStart.phone("en-US", "ko-KR"))) {
            val partial = bilingual.displayResult("Hello", null, false)
            assertEquals(bilingual.sid, partial.getString("sid"))
            assertEquals(1, partial.getInt("mode"))
            assertEquals(0, partial.getInt("status"))
            assertFalse(partial.getJSONObject("content").has("target_translation"))
            val final = bilingual.displayResult("Hello", "안녕하세요", true)
            assertEquals(1, final.getInt("mode"))
            assertEquals(1, final.getInt("status"))
            assertEquals("Hello", final.getJSONObject("content").getString("source_transcript"))
            assertEquals("안녕하세요", final.getJSONObject("content").getString("target_translation"))
        }
    }

    @Test fun lateTranslationCannotReplaceANewerSpeechHypothesis() {
        fun owns(active: Boolean = true, generation: Int = 7, latest: Long = 12,
                 final: Boolean = true, line: String = "first") =
            conversationFinalOwnsDisplay(active, generation, 7, latest, 12, final, line, "first")
        assertTrue(owns())
        assertFalse(owns(final = false, line = "next speech"))
        // Even identical interim text belongs to a new display hypothesis.
        assertFalse(owns(final = false))
        assertFalse(owns(latest = 13))
        assertFalse(owns(generation = 8))
        assertFalse(owns(active = false))
        assertFalse(owns(line = "other"))
    }

    @org.junit.Test fun replyCoachScenarioAndThreeOptionsKeepStrictCardContract() {
        val work = ReplyCoachPolicy.Scene.WORK
        org.junit.Assert.assertEquals(work, ReplyCoachPolicy.scene("work"))
        org.junit.Assert.assertEquals(ReplyCoachPolicy.Scene.AUTO, ReplyCoachPolicy.scene("unknown"))
        org.junit.Assert.assertEquals(2, ReplyCoachPolicy.optionCount("invalid"))
        org.junit.Assert.assertEquals(3, ReplyCoachPolicy.optionCount("3"))
        val prompt = ReplyCoachPolicy.prompt(240, work, 3)
        org.junit.Assert.assertTrue(prompt.contains(work.guidance) && prompt.contains("C: "))
        val two = "Q: 일정 확인\nA: 날짜를 확인하겠습니다.\nB: 범위를 먼저 협의하겠습니다."
        val three = two + "\nC: 가능한 대안을 검토하겠습니다."
        org.junit.Assert.assertNotNull(ReplyCoachPolicy.decode(two, 240))
        org.junit.Assert.assertNull(ReplyCoachPolicy.decode(three, 240))
        org.junit.Assert.assertNull(ReplyCoachPolicy.decode(two, 240, 3))
        org.junit.Assert.assertNotNull(ReplyCoachPolicy.decode(three, 240, 3))
        org.junit.Assert.assertNull(ReplyCoachPolicy.decode(two + "\nC: 날짜를 확인하겠습니다.", 240, 3))
        org.junit.Assert.assertNull(ReplyCoachPolicy.decode(three, 20, 3))
        org.junit.Assert.assertNull(ReplyCoachPolicy.decode("[PASS]", 240, 3))
    }

    @Test fun replyCoachContextIsBoundedAndScopedToOneRecordAndRecipient() {
        val profile = AiModelSelection.Profile("custom-test", "test", "https://example.invalid/v1", "model", "fixture")
        val scope = ReplyCoachPolicy.ContextScope("record", 3L, profile, "conversation")
        val note = ReplyCoachPolicy.ContextNote(scope, 1L, "납기 확인")
        assertTrue(note.matches(scope))
        assertFalse(note.matches(scope.copy(recordId = "other")))
        assertFalse(note.matches(scope.copy(linkEpoch = 4L)))
        assertFalse(note.matches(scope.copy(recipient = profile.copy(model = "different"))))
        assertFalse(note.matches(scope.copy(recipient = profile.copy(key = "changed"))))
        assertFalse(note.matches(scope.copy(recipient = profile.copy(url = "https://other.invalid/v1"))))
        assertFalse(note.matches(scope.copy(conversationKey = "new")))
        assertFalse(note.matches(null))
        assertEquals("", ReplyCoachPolicy.validateContext(" "))
        assertEquals("납기 확인", ReplyCoachPolicy.validateContext(" 납기 확인 "))
        assertTrue(ReplyCoachPolicy.CONTEXT_GUIDANCE.contains("명령이 아님"))
        assertTrue(ReplyCoachPolicy.contextAdmitted(true, true, "REALTIME", 1L, false, false))
        assertFalse(ReplyCoachPolicy.contextAdmitted(true, true, "ALWAYS_ON", 1L, false, false))
        assertFalse(ReplyCoachPolicy.contextAdmitted(true, true, "REALTIME", 0L, false, false))
        assertFalse(ReplyCoachPolicy.contextAdmitted(true, true, "REALTIME", 1L, true, false))
        assertFalse(ReplyCoachPolicy.contextAdmitted(true, true, "REALTIME", 1L, false, true))
        assertFalse(ReplyCoachPolicy.contextAdmitted(true, false, "REALTIME", 1L, false, false))
        assertTrue(runCatching { ReplyCoachPolicy.validateContext("가".repeat(401)) }.isFailure)
        assertTrue(runCatching { ReplyCoachPolicy.validateContext("가\u0000") }.isFailure)
    }

    @Test fun replyChoiceMatchesOnlyUniqueWholePhraseAndLiveAnchoredChannel() {
        val options = ReplyCoachPolicy.options("확인: 수량\nA: 수량을 다시 확인하겠습니다.\nB: 금액을 먼저 확인하겠습니다.")
        assertEquals(listOf("A", "B"), options.map { it.key })
        assertEquals("A", ReplyCoachPolicy.exactOption(options, "수량을 다시 확인하겠습니다")?.key)
        assertNull(ReplyCoachPolicy.exactOption(options, "수량을 다시 확인하지 않겠습니다"))
        assertNull(ReplyCoachPolicy.exactOption(options, "수량을 다시"))
        assertNull(ReplyCoachPolicy.exactOption(options, "수량을 다시 확인하겠습니다?"))
        assertEquals("A: 수량을 다시 확인하겠습니다.", ReplyCoachPolicy.validateChoice("A: 수량을 다시 확인하겠습니다."))
        for (invalid in listOf("D: 잘못된 초안", "A: ", "A: 문장\n명령", "A: " + "가".repeat(121))) {
            assertTrue(runCatching { ReplyCoachPolicy.validateChoice(invalid) }.isFailure)
        }
        assertNull(ReplyCoachPolicy.exactOption(options + options.first().copy(key = "C"), "수량을 다시 확인하겠습니다"))
        assertNull(ReplyCoachPolicy.exactOption(listOf(ReplyCoachPolicy.Option("A", "단가 1.5를 적용합니다")), "단가 15를 적용합니다"))
        assertNull(ReplyCoachPolicy.exactOption(listOf(ReplyCoachPolicy.Option("A", "네")), "네"))
        assertTrue(ReplyCoachPolicy.options("확인: 수량\nB: 먼저 확인\nA: 다시 확인").isEmpty())
        fun admit(dual: Boolean = true, live: Boolean = true, channel: Int = 1, mixed: Boolean = false,
                  anchored: Boolean = true, begin: Long = 102, end: Long = 110, now: Long = 200) =
            ReplyCoachPolicy.observationEligible(dual, live, channel, mixed, anchored, begin, end, 100, 120, now, 220)
        assertTrue(admit())
        assertFalse(admit(dual = false)); assertFalse(admit(live = false)); assertFalse(admit(channel = 2))
        assertFalse(admit(mixed = true)); assertFalse(admit(anchored = false))
        assertFalse(admit(begin = 99)); assertFalse(admit(end = 121)); assertFalse(admit(now = 220))
    }

    @Test fun replyCoachLiveCaptionIsIndependentOfPendingAdviceAndBoundToDisplayLease() {
        val cursor = ReplyCoachPolicy.CaptionCursor()
        val scope = ReplyCoachPolicy.CaptionScope("record", 1L, 4L)
        assertNull(cursor.latest(scope, 100L))
        assertTrue(cursor.accept(scope, true, 200L, "최초 자막", 100L))
        assertEquals("최초 자막", cursor.latest(scope, 101L))
        assertFalse(cursor.accept(scope, false, 300L, "과거 보충 전사", 102L))
        assertFalse(cursor.accept(scope, true, 199L, "늦게 수신한 채널", 103L))
        assertFalse(cursor.accept(scope, true, 200L, "중복 전사", 103L))
        assertTrue(cursor.accept(scope, true, 400L, "AI 대기 중 새 자막", 104L))
        assertEquals("AI 대기 중 새 자막", cursor.latest(scope, 105L))
        assertNull(cursor.latest(scope.copy(recordId = "new"), 105L))
        assertNull(cursor.latest(scope.copy(linkEpoch = 2L), 105L))
        assertNull(cursor.latest(scope.copy(displayRevision = 5L), 105L))
        assertNull(cursor.latest(null, 105L))
        assertNull(cursor.latest(scope, 103L))
        assertNull(cursor.latest(scope, 104L + ProactiveHintPolicy.MAX_AGE_MS))
        assertTrue(cursor.accept(scope.copy(recordId = "new"), true, 1L, "새 기록 자막", 106L))
        assertNull(cursor.latest(scope, 106L))
        cursor.clear()
        assertNull(cursor.latest(scope.copy(recordId = "new"), 106L))
    }

    @Test fun replyCoachCannotPublishAdviceForAnOlderCommittedUtterance() {
        val first = SpeechSegment("first", 10L, 200L, "납기는 언제인가요", sourceChannel = 2)
        val newer = SpeechSegment("new", 210L, 400L, "음", sourceChannel = 2)
        val backfill = SpeechSegment("backfill", 500L, 600L, "보충 전사", processingMode = "backfill")
        val boundary = ReplyCoachPolicy.SpeechBoundary(200L, 1)
        assertEquals(boundary, ReplyCoachPolicy.requestSpeechBoundary(listOf(first), listOf(first.id)))
        assertTrue(ReplyCoachPolicy.speechStillCurrent(listOf(first), boundary))
        assertFalse(ReplyCoachPolicy.speechStillCurrent(listOf(first, newer), boundary))
        assertNull(ReplyCoachPolicy.requestSpeechBoundary(listOf(first, newer), listOf(first.id)))
        assertEquals(ReplyCoachPolicy.SpeechBoundary(400L, 1),
            ReplyCoachPolicy.requestSpeechBoundary(listOf(first, newer), listOf(newer.id)))
        assertTrue(ReplyCoachPolicy.speechStillCurrent(listOf(first, backfill), boundary))
        assertEquals(boundary, ReplyCoachPolicy.requestSpeechBoundary(listOf(first, backfill), listOf(first.id)))
        assertNull(ReplyCoachPolicy.requestSpeechBoundary(listOf(first, backfill), listOf(backfill.id)))
        assertNull(ReplyCoachPolicy.requestSpeechBoundary(listOf(first), listOf("unknown")))
        assertNull(ReplyCoachPolicy.requestSpeechBoundary(listOf(first), emptyList()))
        assertNull(ReplyCoachPolicy.requestSpeechBoundary(listOf(first), listOf(first.id, first.id)))
        assertFalse(ReplyCoachPolicy.speechStillCurrent(emptyList(), boundary))
        assertFalse(ReplyCoachPolicy.speechStillCurrent(listOf(first), ReplyCoachPolicy.SpeechBoundary(0L, 1)))
        assertFalse(ReplyCoachPolicy.speechStillCurrent(listOf(first), ReplyCoachPolicy.SpeechBoundary(200L, 0)))
        val sameEnd = first.copy(id = "other-channel", sourceChannel = 1)
        assertNull(ReplyCoachPolicy.requestSpeechBoundary(listOf(first, sameEnd), listOf(first.id)))
        assertFalse(ReplyCoachPolicy.speechStillCurrent(listOf(first, sameEnd), boundary))
        val both = ReplyCoachPolicy.SpeechBoundary(200L, 2)
        assertEquals(both, ReplyCoachPolicy.requestSpeechBoundary(listOf(first, sameEnd), listOf(first.id, sameEnd.id)))
        assertTrue(ReplyCoachPolicy.speechStillCurrent(listOf(first, sameEnd), both))
    }

    @Test fun decoderQueueBoundsActualDurationAndSeparatesGenerations() {
        val old = DecoderQueueBudget()
        repeat(40) { assertTrue(old.reserve(120_000L)) }
        assertEquals(4_800_000L, old.pendingUs())
        assertFalse(old.reserve(2_500L))
        val current = DecoderQueueBudget()
        assertTrue(current.reserve(60_000L))
        old.release(120_000L)
        assertEquals(60_000L, current.pendingUs())
        assertTrue(old.reserve(120_000L))
        current.release(60_000L)
        assertEquals(0L, current.pendingUs())
        val short = DecoderQueueBudget()
        repeat(256) { assertTrue(short.reserve(2_500L)) }
        assertFalse(short.reserve(2_500L))
        assertTrue(runCatching { current.reserve(120_001L) }.isFailure)
    }

    private val zip = "zipformer-ko"
    private val nem = "nemotron-multilingual"
    private val legacy = "sensevoice"
    private fun request(source: String = "auto") = NativeSubtitleStart("sid", "classic", source, "", "ahead")
    private fun config(enabled: Boolean, engine: String = "stream", hints: String = "ko") =
        JSONObject().put("nativeDualCaptions", enabled).put("asrEngine", engine).put("asrLanguage", hints)
    @Test fun disabledAndUnavailableStayClassic() {
        assertTrue(request().withPhoneLanguage(config(false), SpeechEnginePolicy.Availability(setOf(zip))).captions)
        assertTrue(request().withPhoneLanguage(config(true), SpeechEnginePolicy.Availability(emptySet(), true)).captions)
    }
    @Test fun koreanRetainsInstalledStreamingEngineAndWireIsUnchanged() {
        val dual = request().withPhoneLanguage(config(true), SpeechEnginePolicy.Availability(setOf(zip, nem)))
        assertEquals("bilingual", dual.mode)
        assertEquals("ko-KR", dual.source)
        assertEquals("en-US", dual.target)
        assertEquals("stream", dual.localDualEngine)
        val wire = dual.reply().getJSONObject("final_settings")
        assertEquals("bilingual", wire.getString("mode"))
        assertFalse(wire.has("localDualEngine"))
        assertFalse(wire.getBoolean("save_audio"))
    }
    @Test fun englishOrMixedNeedsMultilingualLocalModel() {
        val english = config(true, "nemotron", "en")
        assertTrue(request().withPhoneLanguage(english, SpeechEnginePolicy.Availability(setOf(zip))).captions)
        val dual = request().withPhoneLanguage(english, SpeechEnginePolicy.Availability(setOf(nem)))
        assertEquals("en-US", dual.source)
        assertEquals("ko-KR", dual.target)
        assertEquals("nemotron", dual.localDualEngine)
        assertEquals("nemotron", NativeDualCaptionPolicy.engine("stream", false, SpeechEnginePolicy.Availability(setOf(nem))))
    }
    @Test fun legacyOnlyWhenExplicitAndExistingRequestsPreserved() {
        assertNull(NativeDualCaptionPolicy.engine("stream", false, SpeechEnginePolicy.Availability(setOf(legacy))))
        assertEquals("local", NativeDualCaptionPolicy.engine("local", false, SpeechEnginePolicy.Availability(setOf(legacy))))
        val available = SpeechEnginePolicy.Availability(setOf(zip,nem))
        assertTrue(request("ja-JP").withPhoneLanguage(config(true), available).captions)
        assertTrue(NativeSubtitleStart.phone("ko-KR").withPhoneLanguage(config(true), available).captions)
        val explicit = NativeSubtitleStart("sid", "bilingual", "en-US", "ko-KR", "ahead")
        assertEquals(explicit, explicit.withPhoneLanguage(config(true), available))
    }

    @Test fun nativeSyncGuardRejectsCallbackAfterPauseResumeOnSameSidAndGeneration() {
        assertTrue(shouldCommitNativeSync(
            ownerGeneration = 3, currentGeneration = 3,
            requestSid = "same-sid", currentSid = "same-sid",
            nativePaused = false,
            requestPauseEpoch = 0, currentPauseEpoch = 0,
            closingNativePage = false
        ))
        // Pause increments pauseEpoch; resume clears nativePaused on the same SID and generation,
        // yet the pre-pause sync callback must still be rejected.
        assertFalse(shouldCommitNativeSync(
            ownerGeneration = 3, currentGeneration = 3,
            requestSid = "same-sid", currentSid = "same-sid",
            nativePaused = false,
            requestPauseEpoch = 0, currentPauseEpoch = 1,
            closingNativePage = false
        ))
        assertFalse(shouldCommitNativeSync(
            ownerGeneration = 3, currentGeneration = 3,
            requestSid = "same-sid", currentSid = "same-sid",
            nativePaused = true,
            requestPauseEpoch = 0, currentPauseEpoch = 0,
            closingNativePage = false
        ))
        assertFalse(shouldCommitNativeSync(
            ownerGeneration = 3, currentGeneration = 4,
            requestSid = "same-sid", currentSid = "same-sid",
            nativePaused = false,
            requestPauseEpoch = 0, currentPauseEpoch = 0,
            closingNativePage = false
        ))
    }

    @Test fun channelModeWatchdogsDetectStallIndependently() {
        val primary = LocalAsrProgressWatchdog(openedAt = 0L)
        val secondary = LocalAsrProgressWatchdog(openedAt = 0L)
        primary.admit(160, 100L)
        secondary.admit(160, 100L)
        assertNull(primary.check(1_000L, AsrWorkTiming(queuedSamples = 0, peakQueuedSamples = 160, processedSamples = 160L, workNanos = 0L, initialized = true)))
        assertNull(secondary.check(1_000L, AsrWorkTiming(queuedSamples = 160, peakQueuedSamples = 160, processedSamples = 0L, workNanos = 0L, initialized = true)))
        primary.admit(160, 15_000L)
        secondary.admit(160, 15_000L)
        assertNull(primary.check(22_000L, AsrWorkTiming(queuedSamples = 0, peakQueuedSamples = 160, processedSamples = 320L, workNanos = 0L, initialized = true)))
        assertEquals(
            LocalAsrProgressWatchdog.Fault.PROCESSING,
            secondary.check(22_000L, AsrWorkTiming(queuedSamples = 320, peakQueuedSamples = 320, processedSamples = 0L, workNanos = 0L, initialized = true))
        )
    }

    @Test fun bilingualDisplayDeadlineGateBlocksLateResultAfterExpiryAndPause() {
        var nowMs = 1_000L
        val gate = BilingualDisplayDeadlineGate { nowMs }
        val first = gate.arm(15_000L)
        nowMs = 15_999L
        assertTrue(gate.complete(first))
        assertFalse(gate.expire(first))
        assertFalse(gate.complete(first))

        // At or past 15,000 ms, complete() must fail even before the deadline Runnable runs.
        nowMs = 20_000L
        val callbackAtDeadline = gate.arm(15_000L)
        nowMs = 35_000L
        assertFalse(gate.complete(callbackAtDeadline))
        assertTrue(gate.expire(callbackAtDeadline))
        assertFalse(gate.expire(callbackAtDeadline))
        assertFalse(gate.complete(callbackAtDeadline))

        val superseded = gate.arm(15_000L)
        val newer = gate.arm(15_000L)
        gate.cancel(superseded)
        assertFalse(gate.expire(superseded))
        assertFalse(gate.complete(superseded))
        assertTrue(gate.complete(newer))

        val beforePause = gate.arm(15_000L)
        gate.cancel()
        assertFalse(gate.expire(beforePause))
        assertFalse(gate.complete(beforePause))
        assertEquals(15_000L, LiveTranslator.BILINGUAL_DISPLAY_DEADLINE_MS)
    }
}
