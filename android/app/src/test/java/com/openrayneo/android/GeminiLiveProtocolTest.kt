// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * The Gemini Live framing, pinned to the contract in `https://ai.google.dev/api/live`:
 * setup first, raw PCM in base64 under `realtimeInput.audio`, `audioStreamEnd` for client VAD,
 * `interimInputTranscription` / `inputTranscription` for partial / final.
 */
class GeminiLiveProtocolTest {
    private val speech = requireNotNull(CapabilityRegistry.bundled.speech("gemini-transcribe-live"))

    @Test fun theEndpointCarriesTheKeyAsAQueryParameter() {
        val url = GeminiLiveProtocol.endpoint(speech, "AIza-test_key")
        assertTrue(url.startsWith("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?"))
        assertTrue(url.endsWith("key=AIza-test_key"))
    }

    @Test fun setupAsksForTextOnlyAndAutomaticDetection() {
        val setup = JSONObject(GeminiLiveProtocol.setup(speech, emptyList())).getJSONObject("setup")
        assertEquals("models/gemini-3.5-transcribe-live", setup.getString("model"))
        assertEquals("TEXT", setup.getJSONObject("generationConfig").getJSONArray("responseModalities").getString(0))
        assertEquals(0, setup.getJSONObject("inputAudioTranscription").getJSONArray("languageCodes").length())
    }

    @Test fun setupCanNarrowTheLanguage() {
        val setup = JSONObject(GeminiLiveProtocol.setup(speech, listOf("ko-KR", "en-US"))).getJSONObject("setup")
        val codes = setup.getJSONObject("inputAudioTranscription").getJSONArray("languageCodes")
        assertEquals("ko-KR", codes.getString(0))
        assertEquals("en-US", codes.getString(1))
    }

    @Test fun audioIsRawPcm16LittleEndianInBase64() {
        val pcm = byteArrayOf(0x01, 0x00, 0xff.toByte(), 0x7f)
        val frame = JSONObject(GeminiLiveProtocol.audio(pcm)).getJSONObject("realtimeInput").getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000", frame.getString("mimeType"))
        assertTrue(pcm.contentEquals(Base64.getDecoder().decode(frame.getString("data"))))
    }

    @Test fun theClientVadSignalIsAudioStreamEnd() {
        val frame = JSONObject(GeminiLiveProtocol.streamEnd()).getJSONObject("realtimeInput")
        assertTrue(frame.getBoolean("audioStreamEnd"))
    }

    @Test fun setupCompleteAndTranscriptsAreParsed() {
        val events = GeminiLiveProtocol.parse(
            """{"setupComplete":{}}""")
        assertEquals(listOf<GeminiLiveProtocol.Event>(GeminiLiveProtocol.Event.SetupComplete), events)

        val partial = GeminiLiveProtocol.parse(
            """{"serverContent":{"interimInputTranscription":{"text":"안녕하","languageCode":"ko-KR"}}}""")
        assertEquals(GeminiLiveProtocol.Event.Interim("안녕하", "ko"), partial.single())

        val final = GeminiLiveProtocol.parse(
            """{"serverContent":{"inputTranscription":{"text":"안녕하세요","languageCode":"ko-KR"}}}""")
        assertEquals(GeminiLiveProtocol.Event.Final("안녕하세요", "ko", null, null), final.single())
    }

    @Test fun oneFrameCanCarryATranscriptAndATurnEnd() {
        val events = GeminiLiveProtocol.parse(
            """{"serverContent":{"inputTranscription":{"text":"고맙습니다","languageCode":"ko-KR"},"turnComplete":true}}""")
        assertEquals(2, events.size)
        assertTrue(events[1] is GeminiLiveProtocol.Event.TurnComplete)
    }

    @Test fun offsetsBecomeMilliseconds() {
        val events = GeminiLiveProtocol.parse(
            """{"serverContent":{"inputTranscription":{"text":"x","startOffset":"1.5s","endOffset":"2.25s"}}}""")
        val final = events.single() as GeminiLiveProtocol.Event.Final
        assertEquals(1500L, final.startMillis)
        assertEquals(2250L, final.endMillis)
    }

    @Test fun goAwayAndUsageAreReported() {
        val away = GeminiLiveProtocol.parse("""{"goAway":{"timeLeft":"9.5s"}}""").single()
        assertEquals(GeminiLiveProtocol.Event.GoAway(9500L), away)
        val usage = GeminiLiveProtocol.parse("""{"usageMetadata":{"totalTokenCount":42}}""").single()
        assertEquals(GeminiLiveProtocol.Event.Usage(42), usage)
    }

    @Test fun serverErrorsMapToTheClosedSet() {
        val rate = GeminiLiveProtocol.parse("""{"error":{"code":429,"message":"quota"}}""").single()
        assertEquals(TransportFailure.RATE_LIMITED, (rate as GeminiLiveProtocol.Event.Failure).kind)
        val auth = GeminiLiveProtocol.parse("""{"error":{"code":401,"message":"key"}}""").single()
        assertEquals(TransportFailure.UNAUTHORIZED, (auth as GeminiLiveProtocol.Event.Failure).kind)
    }

    @Test fun malformedFramesDoNotCrashTheRound() {
        val events = GeminiLiveProtocol.parse("not json")
        assertEquals(TransportFailure.MALFORMED, (events.single() as GeminiLiveProtocol.Event.Failure).kind)
    }

    @Test fun blankTranscriptsAreIgnored() {
        assertTrue(GeminiLiveProtocol.parse(
            """{"serverContent":{"interimInputTranscription":{"text":"   "}}}""").isEmpty())
        assertTrue(GeminiLiveProtocol.parse("""{"usageMetadata":{}}""").isEmpty())
    }

    @Test fun anUnknownLanguageCodeStaysEmptyInsteadOfGuessing() {
        assertEquals("", GeminiLiveProtocol.language(""))
        assertEquals("", GeminiLiveProtocol.language("und"))
        assertEquals("ko", GeminiLiveProtocol.language("KO-kr"))
        assertNull(null)
    }
}
