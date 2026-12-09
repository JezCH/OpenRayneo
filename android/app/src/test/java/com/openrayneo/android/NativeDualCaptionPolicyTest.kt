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
