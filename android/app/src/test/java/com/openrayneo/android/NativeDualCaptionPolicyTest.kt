// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Test
import org.junit.Assert.*
import org.json.JSONObject

class NativeDualCaptionPolicyTest {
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
