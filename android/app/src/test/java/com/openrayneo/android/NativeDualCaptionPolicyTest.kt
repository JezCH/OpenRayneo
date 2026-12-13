// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Test
import org.junit.Assert.*
import org.json.JSONObject

class NativeDualCaptionPolicyTest {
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
}
