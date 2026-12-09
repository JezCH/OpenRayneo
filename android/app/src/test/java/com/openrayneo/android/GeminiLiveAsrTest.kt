// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The OkHttp glue against a local WebSocket: the first frame is `setup`, no audio goes out before
 * `setupComplete`, and a final sentence reaches the app's round callback. No network, no account.
 */
class GeminiLiveAsrTest {
    private val server = MockWebServer()
    private val frames = mutableListOf<String>()
    private var socket: WebSocket? = null
    private val sentences = mutableListOf<String>()
    private val interims = mutableListOf<String>()
    private var completed = 0
    private val failures = mutableListOf<String>()
    private val connected = CountDownLatch(1)
    private var round: GeminiLiveAsr? = null

    @Before fun setUp() {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                socket = webSocket
                connected.countDown()
            }
            override fun onMessage(webSocket: WebSocket, text: String) { frames.add(text) }
        }))
        server.start()
    }

    @After fun tearDown() {
        round?.cancel()
        runCatching { socket?.cancel() }
        runCatching { server.shutdown() }
    }

    private fun localEngine() = CapabilityRegistry.Speech(
        id = "gemini-test", label = "test",
        kind = CapabilityRegistry.SpeechKind.WEBSOCKET,
        lane = CapabilityRegistry.Lane.REALTIME,
        supplyChain = CapabilityRegistry.SupplyChain.VERIFIED,
        status = CapabilityRegistry.Status.ACTIVE,
        languages = emptyList(),
        device = null,
        remote = CapabilityRegistry.RemoteModel(
            server.url("/ws").toString().replace("http://", "ws://"),
            "models/gemini-3.5-transcribe-live", "geminiKey", 16000, 100),
        limits = CapabilityRegistry.Limits(),
        verifiedAt = "2026-12-02", sourceUrl = "https://example.test")

    private fun round(): GeminiLiveAsr = GeminiLiveAsr(
        JSONObject().put("geminiKey", "test-key").put("asrLanguage", "ko"),
        sentence = { text, _, _, _, _ -> sentences.add(text) },
        failed = { failures.add(it) },
        completed = { completed++ },
        interim = { interims.add(it) },
        clientFactory = { OkHttpClient.Builder().readTimeout(0, TimeUnit.SECONDS).build() },
        engine = localEngine())

    @Test fun theRoundSendsSetupThenGatedAudioAndDeliversAFinal() {
        val asr = round()
        round = asr
        asr.start()
        assertTrue("socket connected", connected.await(5, TimeUnit.SECONDS))
        // Give the first frame a moment to arrive at the server.
        waitUntil { frames.isNotEmpty() }
        assertTrue(frames.first().startsWith("{\"setup\""))
        assertEquals("models/gemini-3.5-transcribe-live",
            JSONObject(frames.first()).getJSONObject("setup").getString("model"))
        assertEquals("test-key", server.takeRequest().requestUrl!!.queryParameter("key"))

        // Audio before setupComplete stays in the explicit round's local buffer.
        assertTrue(asr.canAcceptAudio())
        assertTrue(!asr.canAcceptReplayAudio())
        asr.append(FloatArray(1600) { 0.5f })
        Thread.sleep(100)
        assertEquals(1, frames.size)

        socket!!.send("""{"setupComplete":{}}""")
        waitUntil { frames.size == 2 }
        assertTrue(asr.canAcceptAudio())
        assertTrue(asr.canAcceptReplayAudio())
        asr.append(FloatArray(1600) { 0.25f })
        waitUntil { frames.size == 3 }
        assertTrue(frames[1].contains("audio/pcm;rate=16000"))
        assertTrue(frames[2].contains("audio/pcm;rate=16000"))

        socket!!.send("""{"serverContent":{"interimInputTranscription":{"text":"안녕"}}}""")
        socket!!.send("""{"serverContent":{"inputTranscription":{"text":"안녕하세요","languageCode":"ko-KR"}}}""")
        waitUntil { sentences.isNotEmpty() }
        assertEquals(listOf("안녕") , interims)
        assertEquals(listOf("안녕하세요"), sentences)

        asr.finish()
        waitUntil { frames.last().contains("\"audioStreamEnd\":true") }
        socket!!.send("""{"serverContent":{"turnComplete":true}}""")
        waitUntil { completed == 1 }
        asr.cancel()
    }

    @Test fun aRoundWithoutAKeyRefusesToOpen() {
        val asr = GeminiLiveAsr(JSONObject(), { _, _, _, _, _ -> }, { failures.add(it) }, { completed++ },
            clientFactory = { OkHttpClient() }, engine = localEngine())
        val error = runCatching { asr.start() }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("Gemini API Key"))
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        throw AssertionError("condition not met within 5 s")
    }
}
