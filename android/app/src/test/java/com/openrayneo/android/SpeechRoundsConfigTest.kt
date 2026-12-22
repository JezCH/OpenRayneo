// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** SpeechRounds config resolution: engine choice and language hints, the pure part of round creation. */
class SpeechRoundsConfigTest {
    @Test fun unsetEngineIsKoreanOnDeviceStreaming() {
        assertEquals(SpeechEnginePolicy.KOREAN_STREAM, SpeechRounds.engine(JSONObject()))
    }

    @Test fun blankAndWhitespaceEngineFallBackToKorean() {
        assertEquals(SpeechEnginePolicy.KOREAN_STREAM, SpeechRounds.engine(JSONObject().put("asrEngine", "")))
        assertEquals(SpeechEnginePolicy.KOREAN_STREAM, SpeechRounds.engine(JSONObject().put("asrEngine", "  ")))
    }

    @Test fun savedRunnableEnginesArePreserved() {
        for (id in listOf(SpeechEnginePolicy.KOREAN_STREAM_72, SpeechEnginePolicy.KOREAN_STREAM_174,
            SpeechEnginePolicy.NEMOTRON, SpeechEnginePolicy.GEMINI, SpeechEnginePolicy.SENSEVOICE_LEGACY)) {
            assertEquals(id, SpeechRounds.engine(JSONObject().put("asrEngine", id)))
        }
    }

    @Test fun removedCloudIdResolvesToKoreanNotANetworkEngine() {
        val engine = SpeechRounds.engine(JSONObject().put("asrEngine", "cloud"))
        assertEquals(SpeechEnginePolicy.KOREAN_STREAM, engine)
        assertNotEquals(SpeechEnginePolicy.GEMINI, engine)
    }

    @Test fun unknownEngineNeverReachesCreateBranch() {
        assertEquals(SpeechEnginePolicy.KOREAN_STREAM, SpeechRounds.engine(JSONObject().put("asrEngine", "totally-unknown")))
    }

    @Test fun languageHintsDefaultToKoreanWhenAbsent() {
        assertEquals("ko", SpeechRounds.languageHints(JSONObject()))
    }

    @Test fun explicitLanguageHintsPassThrough() {
        assertEquals("en", SpeechRounds.languageHints(JSONObject().put("asrLanguage", "en")))
        assertEquals("ko,en", SpeechRounds.languageHints(JSONObject().put("asrLanguage", "ko,en")))
    }

    @Test fun presentButEmptyLanguageHintStaysEmptyNotKorean() {
        assertEquals("", SpeechRounds.languageHints(JSONObject().put("asrLanguage", "")))
    }
}
