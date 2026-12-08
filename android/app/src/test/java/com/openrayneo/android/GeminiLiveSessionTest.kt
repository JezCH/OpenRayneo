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
        s.connecting(); s.onOpen()
        assertEquals(1, sent.size)
        assertTrue(sent.first().startsWith("{\"setup\""))
        assertTrue(s.canAcceptAudio())
        assertFalse(s.readyForReplay())
        s.onServerMessage("""{"setupComplete":{}}""")
        assertTrue(s.canAcceptAudio())
        assertTrue(s.readyForReplay())
        assertEquals(1, sent.size)
    }

    @Test fun startupAudioIsCopiedAndFlushedInOrderOnlyAfterSetup() {
        val s = session()
        s.connecting()
        val first = FloatArray(1600) { 0.25f }
        s.append(first); first.fill(0f)
        s.onOpen()
        s.append(FloatArray(1600) { -0.5f })
        assertEquals(1, sent.size)
        s.onServerMessage("""{"setupComplete":{}}""")
        assertEquals(2, audioFrames().size)
        assertTrue(audioFrames()[0].contentEquals(Pcm16.bytes(FloatArray(1600) { 0.25f })))
        assertTrue(audioFrames()[1].contentEquals(Pcm16.bytes(FloatArray(1600) { -0.5f })))
        s.onServerMessage("""{"setupComplete":{}}""")
        assertEquals(2, audioFrames().size)
        s.onServerMessage("""{"serverContent":{"inputTranscription":{"text":"시험"}}}""")
        assertEquals(Triple("시험", 0L, 200L), finals.single())
    }

    @Test fun startupOverflowFailsWithoutUploadingOrRetrying() {
        val s = session(); s.connecting(); s.onOpen()
        s.append(FloatArray(64000)); s.append(FloatArray(1))
        assertFalse(s.canAcceptAudio())
        s.onServerMessage("""{"setupComplete":{}}""")
        s.setupTimeout()
        assertEquals(1, failures.size)
        assertTrue(audioFrames().isEmpty())
    }

    @Test fun timeoutAndStopBeforeSetupDoNotReleaseDeferredAudio() {
        val s = session(); s.connecting(); s.onOpen(); s.append(FloatArray(1600))
        s.setupTimeout(); s.onServerMessage("""{"setupComplete":{}}""")
        assertEquals(1, failures.size)
        val stopped = session(); stopped.connecting(); stopped.onOpen(); stopped.append(FloatArray(1600))
        stopped.finish(); stopped.onServerMessage("""{"setupComplete":{}}""")
        assertEquals(2, failures.size)
        assertTrue(audioFrames().isEmpty())
    }

    @Test fun refusalAndSetupInSameFrameNeverUploadBufferedAudio() {
        val s = session(); s.connecting(); s.onOpen(); s.append(FloatArray(1600))
        s.onServerMessage("""{"setupComplete":{},"error":{"code":429}}""")
        assertEquals(1, failures.size)
        assertTrue(audioFrames().isEmpty())
    }

    @Test fun terminalSignalWithSetupNeverReleasesStartupAudio() {
        val s = session(); s.connecting(); s.onOpen(); s.append(FloatArray(1600))
        s.onServerMessage("""{"setupComplete":{},"goAway":{"timeLeft":"0s"}}""")
        assertEquals(1, failures.size)
        assertEquals(0, completed)
        assertTrue(audioFrames().isEmpty())
        assertFalse(s.readyForReplay())
    }

    @Test fun oneHundredMillisecondsIsOneFrame() {
        val s = session()
        s.connecting(); s.onOpen(); s.onServerMessage("""{"setupComplete":{}}""")
        s.append(FloatArray(1599) { 0.1f })
        assertTrue(audioFrames().isEmpty())
        s.append(FloatArray(1) { 0.1f })
        assertEquals(1, audioFrames().size)
        assertEquals(3200, audioFrames().single().size)
    }

    @Test fun finishFlushesTheRemainderAndAsksForFinalization() {
        val s = session()
        s.connecting(); s.onOpen(); s.onServerMessage("""{"setupComplete":{}}""")
        s.append(FloatArray(1000) { 0f })
        s.finish()
        assertEquals(1, audioFrames().size)
        assertEquals(2000, audioFrames().single().size)
        assertTrue(sent.last().contains("\"audioStreamEnd\":true"))
        assertFalse(s.canAcceptAudio())
    }

    @Test fun aFinalWithoutOffsetsUsesTheAudioClock() {
        val s = session()
        s.connecting(); s.onOpen(); s.onServerMessage("""{"setupComplete":{}}""")
        s.append(FloatArray(16000) { 0f })
        s.onServerMessage("""{"serverContent":{"inputTranscription":{"text":"첫 문장","languageCode":"ko-KR"}}}""")
        assertEquals(Triple("첫 문장", 0L, 1000L), finals.single())
        s.onServerMessage("""{"serverContent":{"inputTranscription":{"text":"둘째","languageCode":"ko-KR"}}}""")
        assertEquals(1000L, finals[1].second)
    }

    @Test fun interimsAreForwardedButNeverFinalized() {
        val s = session()
        s.connecting(); s.onOpen(); s.onServerMessage("""{"setupComplete":{}}""")
        s.onServerMessage("""{"serverContent":{"interimInputTranscription":{"text":"안녕"}}}""")
        s.onServerMessage("""{"serverContent":{"interimInputTranscription":{"text":"안녕하세요"}}}""")
        assertEquals(listOf("안녕", "안녕하세요"), interims)
        assertTrue(finals.isEmpty())
    }

    @Test fun aFinishedTurnCompletesOnceAndStopsTakingAudio() {
        val s = session()
        s.connecting(); s.onOpen(); s.onServerMessage("""{"setupComplete":{}}""")
        s.onServerMessage("""{"serverContent":{"inputTranscription":{"text":"끝"},"turnComplete":true}}""")
        s.onServerMessage("""{"serverContent":{"turnComplete":true}}""")
        assertEquals(1, completed)
        assertFalse(s.canAcceptAudio())
        s.append(FloatArray(1600))
        assertEquals(0, audioFrames().size) // a closed round takes no more audio
    }

    @Test fun aGoAwayEndsTheRoundSoTheCallerReopensIt() {
        val s = session()
        s.connecting(); s.onOpen(); s.onServerMessage("""{"setupComplete":{}}""")
        s.onServerMessage("""{"goAway":{"timeLeft":"2s"}}""")
        assertEquals(1, completed)
    }

    @Test fun aQuotaErrorFailsWithAnExplanationNotARetry() {
        val s = session()
        s.connecting(); s.onOpen(); s.onServerMessage("""{"setupComplete":{}}""")
        s.onServerMessage("""{"error":{"code":429}}""")
        assertEquals(1, failures.size)
        assertTrue(failures.single().contains("무료 한도"))
        assertFalse(s.canAcceptAudio())
    }

    @Test fun aCloseAfterFinishIsACompletionButACloseBeforeSetupIsAFailure() {
        val done = session()
        done.connecting(); done.onOpen()
        done.onServerMessage("""{"setupComplete":{}}""")
        done.finish()
        done.onClosed(1000, "done")
        assertEquals(1, completed)

        val broken = session()
        broken.connecting(); broken.onOpen()
        broken.onClosed(1011, "server")
        assertEquals(1, failures.size)
    }

    @Test fun cancelStopsEverythingSilently() {
        val s = session()
        s.connecting(); s.onOpen(); s.onServerMessage("""{"setupComplete":{}}""")
        s.cancel()
        assertFalse(s.canAcceptAudio())
        s.onServerMessage("""{"serverContent":{"turnComplete":true}}""")
        assertEquals(0, completed)
        assertTrue(failures.isEmpty())
    }
}
