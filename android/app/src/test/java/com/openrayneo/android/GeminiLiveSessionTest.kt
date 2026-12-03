// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * The session state machine without a socket: audio must not be sent before `setupComplete`,
 * a chunk is exactly the documented 100 ms, and a turn ends exactly once.
 */
class GeminiLiveSessionTest {
    private val speech = requireNotNull(CapabilityRegistry.bundled.speech("gemini-transcribe-live"))
    private val sent = mutableListOf<String>()
    private val interims = mutableListOf<String>()
    private val finals = mutableListOf<Triple<String, Long, Long>>()
    private var completed = 0
    private val failures = mutableListOf<String>()

    private fun session(languageCodes: List<String> = emptyList()) = GeminiLiveSession(speech, languageCodes,
        send = { sent.add(it) },
        listener = object : GeminiLiveSession.Listener {
            override fun onInterim(text: String, language: String) { interims.add(text) }
            override fun onFinal(text: String, language: String, startMillis: Long, endMillis: Long) {
                finals.add(Triple(text, startMillis, endMillis))
            }
            override fun onCompleted() { completed++ }
            override fun onFailed(message: String) { failures.add(message) }
        })

    private fun audioFrames() = sent.filter { it.contains("\"realtimeInput\"") && it.contains("\"audio\"") }
        .map { Base64.getDecoder().decode(JSONObject(it).getJSONObject("realtimeInput").getJSONObject("audio").getString("data")) }

    @Test fun nothingIsSentBeforeTheSocketOpens() {
        val s = session()
        s.append(FloatArray(1600) { 0.5f })
        assertTrue(sent.isEmpty())
        assertFalse(s.canAcceptAudio())
    }

    @Test fun theFirstFrameIsSetupAndAudioWaitsForSetupComplete() {
        val s = session(listOf("ko-KR"))
        s.onOpen()
        assertEquals(1, sent.size)
        assertTrue(sent.first().startsWith("{\"setup\""))
        s.onServerMessage("""{"setupComplete":{}}""")
        assertTrue(s.canAcceptAudio())
        assertEquals(1, sent.size)
    }

    @Test fun oneHundredMillisecondsIsOneFrame() {
        val s = session()
        s.onOpen(); s.onServerMessage("""{"setupComplete":{}}""")
        s.append(FloatArray(1599) { 0.1f })
        assertTrue(audioFrames().isEmpty())
        s.append(FloatArray(1) { 0.1f })
        assertEquals(1, audioFrames().size)
        assertEquals(3200, audioFrames().single().size)
    }

    @Test fun finishFlushesTheRemainderAndAsksForFinalization() {
        val s = session()
        s.onOpen(); s.onServerMessage("""{"setupComplete":{}}""")
        s.append(FloatArray(1000) { 0f })
        s.finish()
        assertEquals(1, audioFrames().size)
        assertEquals(2000, audioFrames().single().size)
        assertTrue(sent.last().contains("\"audioStreamEnd\":true"))
        assertFalse(s.canAcceptAudio())
    }

    @Test fun aFinalWithoutOffsetsUsesTheAudioClock() {
        val s = session()
        s.onOpen(); s.onServerMessage("""{"setupComplete":{}}""")
        s.append(FloatArray(16000) { 0f })
        s.onServerMessage("""{"serverContent":{"inputTranscription":{"text":"첫 문장","languageCode":"ko-KR"}}}""")
        assertEquals(Triple("첫 문장", 0L, 1000L), finals.single())
        s.onServerMessage("""{"serverContent":{"inputTranscription":{"text":"둘째","languageCode":"ko-KR"}}}""")
        assertEquals(1000L, finals[1].second)
    }

    @Test fun interimsAreForwardedButNeverFinalized() {
        val s = session()
        s.onOpen(); s.onServerMessage("""{"setupComplete":{}}""")
        s.onServerMessage("""{"serverContent":{"interimInputTranscription":{"text":"안녕"}}}""")
        s.onServerMessage("""{"serverContent":{"interimInputTranscription":{"text":"안녕하세요"}}}""")
        assertEquals(listOf("안녕", "안녕하세요"), interims)
        assertTrue(finals.isEmpty())
    }

    @Test fun aFinishedTurnCompletesOnceAndStopsTakingAudio() {
        val s = session()
        s.onOpen(); s.onServerMessage("""{"setupComplete":{}}""")
        s.onServerMessage("""{"serverContent":{"inputTranscription":{"text":"끝"},"turnComplete":true}}""")
        s.onServerMessage("""{"serverContent":{"turnComplete":true}}""")
        assertEquals(1, completed)
        assertFalse(s.canAcceptAudio())
        s.append(FloatArray(1600))
        assertEquals(0, audioFrames().size) // a closed round takes no more audio
    }

    @Test fun aGoAwayEndsTheRoundSoTheCallerReopensIt() {
        val s = session()
        s.onOpen(); s.onServerMessage("""{"setupComplete":{}}""")
        s.onServerMessage("""{"goAway":{"timeLeft":"2s"}}""")
        assertEquals(1, completed)
    }

    @Test fun aQuotaErrorFailsWithAnExplanationNotARetry() {
        val s = session()
        s.onOpen(); s.onServerMessage("""{"setupComplete":{}}""")
        s.onServerMessage("""{"error":{"code":429}}""")
        assertEquals(1, failures.size)
        assertTrue(failures.single().contains("무료 한도"))
        assertFalse(s.canAcceptAudio())
    }

    @Test fun aCloseAfterFinishIsACompletionButACloseBeforeSetupIsAFailure() {
        val done = session()
        done.onOpen()
        done.onServerMessage("""{"setupComplete":{}}""")
        done.finish()
        done.onClosed(1000, "done")
        assertEquals(1, completed)

        val broken = session()
        broken.onOpen()
        broken.onClosed(1011, "server")
        assertEquals(1, failures.size)
    }

    @Test fun cancelStopsEverythingSilently() {
        val s = session()
        s.onOpen(); s.onServerMessage("""{"setupComplete":{}}""")
        s.cancel()
        assertFalse(s.canAcceptAudio())
        s.onServerMessage("""{"serverContent":{"turnComplete":true}}""")
        assertEquals(0, completed)
        assertTrue(failures.isEmpty())
    }
}
