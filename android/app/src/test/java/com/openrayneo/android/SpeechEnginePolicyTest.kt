// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which engine runs, and which one can never run. Two rules are pinned here:
 *  - no Chinese engine is chosen automatically (the user's 0원·비중국계 condition), and
 *  - a Chinese engine cannot be reached by a stored setting either (04 개발 로드맵, 2026-12-02:
 *    중국계 AI는 로컬·수동·보조 모델까지 금지). SenseVoice and Bailian are blocked, so a saved
 *    `local`/`cloud` resolves to the Korean on-device default instead of running.
 */
class SpeechEnginePolicyTest {
    private val none = SpeechEnginePolicy.Availability(emptySet(), geminiKey = false)
    private val device = SpeechEnginePolicy.Availability(setOf("zipformer-ko", "nemotron-multilingual"), false)
    private val withGemini = SpeechEnginePolicy.Availability(emptySet(), geminiKey = true)
    private val everything = SpeechEnginePolicy.Availability(
        setOf("zipformer-ko", "nemotron-multilingual", "sensevoice"), geminiKey = true)

    @Test fun anUnsetSettingIsKoreanOnDevice() {
        assertEquals("stream", SpeechEnginePolicy.engine(""))
        assertEquals("stream", SpeechEnginePolicy.engine("   "))
    }

    @Test fun aKnownEngineIsPreserved() {
        assertEquals("stream", SpeechEnginePolicy.engine("stream"))
        assertEquals("stream72", SpeechEnginePolicy.engine("stream72"))
        assertEquals("stream174", SpeechEnginePolicy.engine("stream174"))
        assertEquals("nemotron", SpeechEnginePolicy.engine("nemotron"))
        assertEquals("gemini", SpeechEnginePolicy.engine(" gemini "))
    }

    @Test fun aSavedChineseEngineIsNotHonoured() {
        assertEquals("stream", SpeechEnginePolicy.engine("local"))
        assertEquals("stream", SpeechEnginePolicy.engine("cloud"))
        assertEquals("stream", SpeechEnginePolicy.engine("  cloud  "))
    }

    @Test fun anUnknownStoredValueStillFailsClosedToTheKoreanDefault() {
        assertEquals("stream", SpeechEnginePolicy.engine("whisper"))
        assertEquals("stream", SpeechEnginePolicy.engine("qwen-audio"))
    }

    @Test fun onlyBlockedValuesAreReportedAsReplaced() {
        assertEquals("cloud", SpeechEnginePolicy.replaced("cloud"))
        assertEquals("local", SpeechEnginePolicy.replaced("local"))
        assertNull(SpeechEnginePolicy.replaced("stream"))
        assertNull(SpeechEnginePolicy.replaced("whisper"))
        assertNull(SpeechEnginePolicy.replaced(""))
    }

    @Test fun aReplacedEngineIsExplainedAndNothingElseIs() {
        assertEquals(true, SpeechEnginePolicy.replacedNotice("cloud")?.contains("중국계") == true)
        assertEquals(true, SpeechEnginePolicy.replacedNotice("local")?.contains("기기 내장 한국어") == true)
        assertNull(SpeechEnginePolicy.replacedNotice("stream"))
        assertNull(SpeechEnginePolicy.replacedNotice("gemini"))
    }

    @Test fun bilingualPrefersNemotronThenGeminiThenADownload() {
        assertEquals("nemotron", SpeechEnginePolicy.bilingualEngine("stream", device))
        assertEquals("gemini", SpeechEnginePolicy.bilingualEngine("stream", withGemini))
        assertEquals("nemotron", SpeechEnginePolicy.bilingualEngine("stream", none))
        // A saved Chinese engine is not carried into the bilingual choice either.
        assertEquals("nemotron", SpeechEnginePolicy.bilingualEngine("local", device))
    }

    @Test fun koreanCaptionsUseTheStreamingModelOrTheExplicitKoreanChoice() {
        assertEquals("stream", SpeechEnginePolicy.captionEngine("ko", device))
        assertEquals("stream72", SpeechEnginePolicy.captionEngine("ko", device, koreanModel = "stream72"))
        assertEquals("stream", SpeechEnginePolicy.captionEngine("ko", none))
        // A Korean model id that names a blocked engine cannot open a caption round.
        assertEquals("stream", SpeechEnginePolicy.captionEngine("ko", device, koreanModel = "local"))
    }

    @Test fun englishCaptionsPreferNemotronThenGemini() {
        assertEquals("nemotron", SpeechEnginePolicy.captionEngine("en", device))
        assertEquals("gemini", SpeechEnginePolicy.captionEngine("en", withGemini))
        assertEquals("nemotron", SpeechEnginePolicy.captionEngine("en", none))
    }

    @Test fun japaneseAndChineseCaptionsNeverSelectAChineseModel() {
        assertEquals("gemini", SpeechEnginePolicy.captionEngine("ja", none))
        assertEquals("gemini", SpeechEnginePolicy.captionEngine("zh", none))
        assertEquals("nemotron", SpeechEnginePolicy.captionEngine("ja", device))
        assertEquals("gemini", SpeechEnginePolicy.captionEngine("ja", withGemini))
        assertEquals("gemini", SpeechEnginePolicy.captionEngine("auto", none))
    }

    @Test fun noAutomaticChoiceEverReturnsAChineseEngine() {
        val matrix = listOf(
            none, device, withGemini, everything,
            SpeechEnginePolicy.Availability(setOf("sensevoice"), false),
            SpeechEnginePolicy.Availability(setOf("sensevoice"), true))
        for (available in matrix) for (language in listOf("ko", "en", "ja", "zh", "auto")) {
            val engine = SpeechEnginePolicy.captionEngine(language, available)
            assertFalse("caption $language with $available", SpeechEnginePolicy.blocked(engine))
            val bilingual = SpeechEnginePolicy.bilingualEngine("stream", available)
            assertFalse("bilingual with $available", SpeechEnginePolicy.blocked(bilingual))
        }
    }

    @Test fun everySavableValueResolvesToANonBlockedEngine() {
        val stored = listOf("", "  ", "stream", "stream72", "stream174", "nemotron", "gemini",
            "local", "cloud", "LOCAL", "bailian", "sensevoice", "qwen-audio-3.1-asr-flash-message")
        for (value in stored) {
            assertFalse("saved '$value'", SpeechEnginePolicy.blocked(SpeechEnginePolicy.engine(value)))
        }
    }

    @Test fun theGeminiRequirementIsExplainedOnlyWhenTheKeyIsMissing() {
        assertEquals("먼저 음성 설정에서 Gemini API Key를 입력하세요",
            SpeechEnginePolicy.requirement("gemini", none))
        assertNull(SpeechEnginePolicy.requirement("gemini", withGemini))
        assertNull(SpeechEnginePolicy.requirement("stream", none))
    }

    @Test fun aBlockedEngineIsNeverDescribedAsAvailable() {
        assertTrue(SpeechEnginePolicy.requirement("local", device)!!.contains("중국계"))
        assertTrue(SpeechEnginePolicy.requirement("cloud", withGemini)!!.contains("중국계"))
        assertTrue(SpeechEnginePolicy.blocked("local"))
        assertTrue(SpeechEnginePolicy.blocked("cloud"))
        assertFalse(SpeechEnginePolicy.blocked("stream"))
        assertFalse(SpeechEnginePolicy.blocked("gemini"))
    }

    @Test fun hintsMapToTheBcp47CodesTheCloudEngineExpects() {
        assertEquals("ko-KR", SpeechEnginePolicy.bcp47("ko"))
        assertEquals("en-US", SpeechEnginePolicy.bcp47("en"))
        assertEquals("zh-CN", SpeechEnginePolicy.bcp47("zh"))
        assertEquals("de-DE", SpeechEnginePolicy.bcp47("de-DE"))
    }

    @Test fun theSettingsListOffersOnlyNonChineseEngines() {
        val options = SpeechEnginePolicy.options().map { it.first }
        assertEquals(listOf("stream", "nemotron", "gemini"), options)
        assertFalse(options.any { SpeechEnginePolicy.blocked(it) })
        assertEquals("zipformer-ko", SpeechEnginePolicy.deviceEngineId("stream"))
        assertNull(SpeechEnginePolicy.deviceEngineId("gemini"))
        // The blocked legacy ids have no device model behind them any more.
        assertNull(SpeechEnginePolicy.deviceEngineId("local"))
    }
}
