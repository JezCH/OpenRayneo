// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which engine runs by default. The rule is that no Chinese engine is ever chosen automatically. */
class SpeechEnginePolicyTest {
    @Test fun localAsrWatchdogSeparatesInitializationWorkAndSilence() {
        fun meter(done: Long = 0L, ready: Boolean = false) =
            AsrWorkTiming(0, 0, done, 0L, initialized = ready)
        val cold = LocalAsrProgressWatchdog(0L)
        cold.admit(16000, 0L)
        assertNull(cold.check(29_999L, meter()))
        assertEquals(LocalAsrProgressWatchdog.Fault.INITIALIZATION, cold.check(30_000L, meter()))
        val running = LocalAsrProgressWatchdog(0L)
        running.admit(16000, 0L)
        assertNull(running.check(10_000L, meter(ready = true)))
        assertNull(running.check(29_999L, meter(ready = true)))
        assertEquals(LocalAsrProgressWatchdog.Fault.PROCESSING, running.check(30_000L, meter(ready = true)))
        assertNull(running.check(31_000L, meter(16000, true)))
        // No outstanding PCM, no result text required, however long the silence.
        assertNull(running.check(100_000L, meter(16000, true)))
        running.admit(16000, 101_000L)
        assertNull(running.check(120_999L, meter(16000, true)))
        assertEquals(LocalAsrProgressWatchdog.Fault.PROCESSING, running.check(121_000L, meter(16000, true)))
        assertNull(running.check(122_000L, meter(24000, true)))
        assertNull(running.check(141_999L, meter(24000, true)))
    }

    @Test fun localAsrWatchdogKeepsFinishingRoundsBoundedWithoutTimingOutLiveSilence() {
        fun meter(done: Long = 0L, ready: Boolean = true) =
            AsrWorkTiming(0, 0, done, 0L, initialized = ready)
        val idle = LocalAsrProgressWatchdog(0L)
        assertNull(idle.check(100_000L, meter()))
        assertNull(idle.check(200_000L, meter()))
        idle.beginFinish(201_000L)
        assertNull(idle.check(230_999L, meter()))
        idle.beginFinish(230_999L) // duplicate finish cannot renew the deadline
        assertEquals(LocalAsrProgressWatchdog.Fault.FINALIZATION, idle.check(231_000L, meter()))
        val queued = LocalAsrProgressWatchdog(0L)
        queued.admit(32000, 0L)
        assertNull(queued.check(0L, meter()))
        queued.beginFinish(1_000L)
        assertNull(queued.check(19_999L, meter()))
        assertEquals(LocalAsrProgressWatchdog.Fault.PROCESSING, queued.check(20_000L, meter()))
        val draining = LocalAsrProgressWatchdog(0L)
        draining.admit(32000, 0L)
        assertNull(draining.check(0L, meter()))
        draining.beginFinish(1_000L)
        assertNull(draining.check(19_000L, meter(16000)))
        assertNull(draining.check(38_000L, meter(32000)))
        assertNull(draining.check(67_999L, meter(32000)))
        assertEquals(LocalAsrProgressWatchdog.Fault.FINALIZATION, draining.check(68_000L, meter(32000)))
        val cold = LocalAsrProgressWatchdog(0L)
        cold.beginFinish(1_000L)
        assertNull(cold.check(29_999L, meter(ready = false)))
        assertEquals(LocalAsrProgressWatchdog.Fault.INITIALIZATION, cold.check(30_000L, meter(ready = false)))
        val noAudio = LocalAsrProgressWatchdog(0L)
        noAudio.beginFinish(1_000L)
        assertNull(noAudio.check(2_000L, meter()))
        assertNull(noAudio.check(31_999L, meter()))
        assertEquals(LocalAsrProgressWatchdog.Fault.FINALIZATION, noAudio.check(32_000L, meter()))
    }

    private val none = SpeechEnginePolicy.Availability(emptySet(), geminiKey = false)
    private val device = SpeechEnginePolicy.Availability(setOf("zipformer-ko", "nemotron-multilingual"), false)
    private val withGemini = SpeechEnginePolicy.Availability(emptySet(), geminiKey = true)
    private val everything = SpeechEnginePolicy.Availability(
        setOf("zipformer-ko", "nemotron-multilingual", "sensevoice"), geminiKey = true)

    @Test fun anUnsetSettingIsKoreanOnDeviceAndNoLongerCloud() {
        assertEquals("stream", SpeechEnginePolicy.engine(""))
        assertEquals("stream", SpeechEnginePolicy.engine("   "))
    }

    @Test fun anExplicitlySavedDeviceEngineIsPreserved() {
        assertEquals("local", SpeechEnginePolicy.engine("local"))
        assertEquals("gemini", SpeechEnginePolicy.engine("gemini"))
        assertEquals("nemotron", SpeechEnginePolicy.engine("nemotron"))
        val key = SpeechEnginePolicy.NATIVE_ENGINE_KEY
        val shared = org.json.JSONObject().put("asrEngine", "nemotron").put("asrLanguage", "ko,en")
        assertEquals("nemotron", SpeechEnginePolicy.nativeConfig(shared).getString("asrEngine"))
        for (engine in listOf("stream", "stream72", "stream174")) {
            shared.put(key, engine)
            val native = SpeechEnginePolicy.nativeConfig(shared)
            assertEquals(engine, native.getString("asrEngine"))
            assertEquals("ko", native.getString("asrLanguage"))
            assertEquals("nemotron", shared.getString("asrEngine"))
            assertEquals("ko,en", shared.getString("asrLanguage"))
        }
        for (invalid in listOf("", "gemini", "local", "cloud", "nemotron", "unknown")) {
            shared.put(key, invalid)
            assertNull(SpeechEnginePolicy.nativeOverride(invalid))
            assertEquals("nemotron", SpeechEnginePolicy.nativeConfig(shared).getString("asrEngine"))
            assertEquals("ko,en", SpeechEnginePolicy.nativeConfig(shared).getString("asrLanguage"))
        }
    }

    @Test fun nativeReadinessBlocksNewCaptureBeforeSuspendingRecording() {
        val policy = SpeechEnginePolicy
        val checks = mutableListOf<String>()
        val ready: (String) -> Boolean = { checks.add(it); it == "stream72" }
        assertEquals(true, policy.blocksNativeStart("stream174", false, ready))
        assertEquals(false, policy.blocksNativeStart("stream72", false, ready))
        assertEquals(false, policy.blocksNativeStart("stream174", true, ready))
        assertEquals(false, policy.blocksNativeStart("", false, ready))
        assertEquals(listOf("stream174", "stream72"), checks)
    }

    @Test fun aStoredCloudEngineNeverRunsAndIsReportedAsReplaced() {
        // The Bailian/DashScope endpoint is gone; a stored id cannot start any network ASR.
        assertEquals("stream", SpeechEnginePolicy.engine("cloud"))
        assertEquals("cloud", SpeechEnginePolicy.replaced("cloud"))
        assertNull(SpeechEnginePolicy.replaced("stream"))
        assertNull(SpeechEnginePolicy.replaced(""))
        assertEquals("stream", SpeechEnginePolicy.engine("something-unknown"))
    }

    @Test fun bilingualPrefersNemotronThenGeminiThenADownload() {
        assertEquals("nemotron", SpeechEnginePolicy.bilingualEngine("stream", device))
        assertEquals("gemini", SpeechEnginePolicy.bilingualEngine("stream", withGemini))
        assertEquals("nemotron", SpeechEnginePolicy.bilingualEngine("stream", none))
        assertEquals("local", SpeechEnginePolicy.bilingualEngine("local", device))
    }

    @Test fun koreanCaptionsUseTheStreamingModelOrTheExplicitKoreanChoice() {
        assertEquals("stream", SpeechEnginePolicy.captionEngine("ko", device))
        assertEquals("stream72", SpeechEnginePolicy.captionEngine("ko", device, koreanModel = "stream72"))
        assertEquals("stream", SpeechEnginePolicy.captionEngine("ko", none))
    }

    @Test fun automaticKoreanAndTwoPassRequireLanguageTaggedAsrButOriginalFallbackRemains() {
        val policy = SpeechEnginePolicy
        assertEquals(true, policy.requiresTaggedCaption("auto", true, false, false))
        assertEquals(true, policy.requiresTaggedCaption("auto", false, true, false))
        assertEquals(true, policy.requiresTaggedCaption("auto", false, false, true))
        assertEquals(false, policy.requiresTaggedCaption("auto", false, false, false))
        for (language in listOf("ko", "en", "ja", "zh"))
            assertEquals(false, policy.requiresTaggedCaption(language, true, false, false))
        assertEquals("nemotron", policy.captionEngine("auto", device))
        assertEquals("gemini", policy.captionEngine("auto", withGemini))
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
            assertEquals("caption $language with $available", false, engine in setOf("local", "cloud"))
            val bilingual = SpeechEnginePolicy.bilingualEngine("stream", available)
            assertEquals("bilingual with $available", false, bilingual in setOf("local", "cloud"))
        }
    }

    @Test fun theGeminiRequirementIsExplainedOnlyWhenTheKeyIsMissing() {
        assertEquals("먼저 음성 설정에서 Gemini API Key를 입력하세요",
            SpeechEnginePolicy.requirement("gemini", none))
        assertNull(SpeechEnginePolicy.requirement("gemini", withGemini))
        assertNull(SpeechEnginePolicy.requirement("stream", none))
    }

    @Test fun hintsMapToTheBcp47CodesTheCloudEngineExpects() {
        assertEquals("ko-KR", SpeechEnginePolicy.bcp47("ko"))
        assertEquals("en-US", SpeechEnginePolicy.bcp47("en"))
        assertEquals("zh-CN", SpeechEnginePolicy.bcp47("zh"))
        assertEquals("de-DE", SpeechEnginePolicy.bcp47("de-DE"))
    }

    @Test fun theSettingsListOffersTheNonChineseEnginesFirst() {
        val options = SpeechEnginePolicy.options().map { it.first }
        assertEquals(listOf("stream", "stream72", "stream174", "nemotron", "gemini", "local"), options)
        assertEquals(true, SpeechEnginePolicy.koreanOnly("stream72"))
        assertEquals(true, SpeechEnginePolicy.koreanOnly("stream174"))
        assertEquals("nemotron", SpeechEnginePolicy.bilingualEngine("stream72", withGemini))
        assertEquals("nemotron", SpeechEnginePolicy.bilingualEngine("stream174", withGemini))
        assertEquals(false, "cloud" in options)
        assertEquals("zipformer-ko", SpeechEnginePolicy.deviceEngineId("stream"))
        assertNull(SpeechEnginePolicy.deviceEngineId("gemini"))
    }
}
