// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture

/**
 * `gemini-3.5-transcribe-live` over the Live API WebSocket, as the non-Chinese cloud ASR lane.
 *
 * Wire contract (verified 2026-12-02, `https://ai.google.dev/gemini-api/docs/live-transcribe` and
 * `https://ai.google.dev/api/live`):
 *  - endpoint `wss://generativelanguage.googleapis.com/ws/.../BidiGenerateContent?key=…`,
 *  - the first client message is `setup`; **no audio before `setupComplete`** (the server cancels
 *    the session otherwise), so startup PCM is held locally until then,
 *  - audio is raw 16-bit little-endian PCM 16 kHz, base64 inside `realtimeInput.audio`, 100 ms per
 *    chunk (1,024–2,048 frames recommended),
 *  - `serverContent.interimInputTranscription` is the speculative partial and
 *    `serverContent.inputTranscription` the finalized sentence,
 *  - Hybrid VAD: the client sends `realtimeInput.audioStreamEnd` when its own VAD hears silence,
 *    which finalizes immediately instead of waiting for the server's silence window,
 *  - a session is short-lived: `goAway` means reconnect, and a turn ends with `turnComplete`.
 *
 * This file is split so that everything except the socket can be tested without a network:
 * [GeminiLiveProtocol] is pure framing, [GeminiLiveSession] is the state machine, and
 * [GeminiLiveAsr] is the OkHttp glue that keeps the app's [SpeechRound] contract.
 */
internal object GeminiLiveProtocol {
    const val MIME = "audio/pcm;rate=16000"

    sealed class Event {
        object SetupComplete : Event()
        data class Interim(val text: String, val language: String) : Event()
        data class Final(val text: String, val language: String, val startMillis: Long?, val endMillis: Long?) : Event()
        object TurnComplete : Event()
        data class GoAway(val millisLeft: Long) : Event()
        data class Usage(val totalTokens: Int) : Event()
        data class Failure(val kind: TransportFailure, val detail: String) : Event()
    }

    /** The documented endpoint plus the API key as a query parameter. */
    fun endpoint(speech: CapabilityRegistry.Speech, key: String): String {
        val remote = requireNotNull(speech.remote) { "원격 음성 엔진이 아닙니다: ${speech.id}" }
        require(key.isNotBlank()) { "Gemini API Key를 입력하세요" }
        val separator = if (remote.endpoint.contains('?')) '&' else '?'
        return remote.endpoint + separator + "key=" + URLEncoder.encode(key, "UTF-8")
    }

    fun setup(speech: CapabilityRegistry.Speech, languageCodes: List<String>): String {
        val remote = requireNotNull(speech.remote) { "원격 음성 엔진이 아닙니다: ${speech.id}" }
        val transcription = JSONObject()
        // An empty list is the documented way to ask for automatic language detection.
        transcription.put("languageCodes", JSONArray(languageCodes))
        return JSONObject().put("setup", JSONObject()
            .put("model", remote.model)
            // Text only: this is a transcriber, not a conversational agent.
            .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("TEXT")))
            .put("inputAudioTranscription", transcription)).toString()
    }

    fun audio(pcm16le: ByteArray): String = JSONObject().put("realtimeInput", JSONObject()
        .put("audio", JSONObject()
            .put("data", java.util.Base64.getEncoder().encodeToString(pcm16le))
            .put("mimeType", MIME))).toString()

    fun streamEnd(): String =
        JSONObject().put("realtimeInput", JSONObject().put("audioStreamEnd", true)).toString()

    /** One server frame may carry several fields; the caller applies every event in order. */
    fun parse(message: String): List<Event> {
        val root = runCatching { JSONObject(message) }.getOrElse {
            return listOf(Event.Failure(TransportFailure.MALFORMED, "Gemini 응답을 읽을 수 없습니다"))
        }
        val events = mutableListOf<Event>()
        if (root.has("setupComplete")) events += Event.SetupComplete
        root.optJSONObject("serverContent")?.let { content ->
            content.optJSONObject("interimInputTranscription")?.let { row ->
                row.optString("text").trim().takeIf { it.isNotEmpty() }?.let {
                    events += Event.Interim(it, language(row.optString("languageCode")))
                }
            }
            content.optJSONObject("inputTranscription")?.let { row ->
                row.optString("text").trim().takeIf { it.isNotEmpty() }?.let {
                    events += Event.Final(it, language(row.optString("languageCode")),
                        offsetMillis(row.opt("startOffset")), offsetMillis(row.opt("endOffset")))
                }
            }
            if (content.optBoolean("turnComplete")) events += Event.TurnComplete
        }
        root.optJSONObject("goAway")?.let { events += Event.GoAway(durationMillis(it.opt("timeLeft"))) }
        root.optJSONObject("usageMetadata")?.let { usage ->
            val total = usage.optInt("totalTokenCount", 0)
            if (total > 0) events += Event.Usage(total)
        }
        root.optJSONObject("error")?.let { error ->
            val code = error.optInt("code", 0)
            events += Event.Failure(TransportFailure.ofHttp(code) ?: TransportFailure.MALFORMED,
                "Gemini 오류 " + code)
        }
        return events
    }

    /** `ko-KR` → `ko`; an unknown, absent or "undetermined" code stays empty. */
    fun language(value: String?): String {
        val code = value?.trim()?.lowercase()?.substringBefore('-') ?: return ""
        if (code == "und" || code == "zxx" || code == "mul") return ""
        return if (code.matches(Regex("[a-z]{2,3}"))) code else ""
    }

    /** protobuf JSON `Duration` is `"1.5s"`; a JSON number is seconds as well. */
    fun durationMillis(value: Any?): Long = when (value) {
        is String -> ((value.removeSuffix("s").toDoubleOrNull() ?: 0.0) * 1000).toLong()
        is Number -> (value.toDouble() * 1000).toLong()
        is JSONObject -> ((value.optDouble("seconds", 0.0)) * 1000).toLong()
        else -> 0L
    }.coerceAtLeast(0L)

    private fun offsetMillis(value: Any?): Long? = when (value) {
        null, JSONObject.NULL -> null
        else -> durationMillis(value)
    }
}

/**
 * The state machine for one Gemini transcription session. No Android type, no socket: the caller
 * hands in [send] for outbound frames and receives events through [Listener], which is what makes
 * the audio gating, chunking and finalization testable.
 */
internal class GeminiLiveSession(
    private val speech: CapabilityRegistry.Speech,
    private val languageCodes: List<String>,
    private val send: (String) -> Unit,
    private val listener: Listener
) {
    interface Listener {
        fun onInterim(text: String, language: String)
        fun onFinal(text: String, language: String, startMillis: Long, endMillis: Long)
        fun onCompleted()
        fun onFailed(message: String)
    }

    enum class Phase { IDLE, CONNECTING, SETUP_SENT, READY, ENDING, CLOSED }

    private val chunkSamples = requireNotNull(speech.remote).let { remote ->
        if (remote.chunkMillis in 20..1000 && remote.sampleRateHz in 8000..48000)
            remote.sampleRateHz * remote.chunkMillis / 1000 else 1600
    }
    private val pending = ArrayList<Float>(chunkSamples * 2)
    // Only audio admitted to this explicit round. No cross-round pre-roll.
    private val startup = ArrayDeque<FloatArray>()
    private val startupLimit = (sampleRate() * 4).toInt()
    private var startupSamples = 0
    private fun clearAudio() { startup.clear(); startupSamples = 0; pending.clear() }
    private var emittedSamples = 0L
    private var sentenceStartSamples = 0L
    @Volatile var phase = Phase.IDLE; private set

    @Synchronized fun connecting() {
        check(phase == Phase.IDLE) { "Gemini 음성 세션을 다시 열 수 없습니다" }
        phase = Phase.CONNECTING
    }

    @Synchronized fun onOpen() {
        if (phase != Phase.CONNECTING) return
        phase = Phase.SETUP_SENT
        write(GeminiLiveProtocol.setup(speech, languageCodes))
    }

    @Synchronized fun setupTimeout() {
        if (phase == Phase.CONNECTING || phase == Phase.SETUP_SENT)
            fail("Gemini 초기 연결 시간 초과 · 미전송 음성 폐기")
    }
    @Synchronized fun transportFailed(message: String) = fail(message)

    private fun write(frame: String): Boolean = try {
        send(frame); true
    } catch (_: Exception) {
        fail("Gemini 음성 전송 실패 · 자동 재전송하지 않음"); false
    }
    private fun fail(message: String) {
        if (phase == Phase.CLOSED) return
        phase = Phase.CLOSED; clearAudio(); listener.onFailed(message)
    }

    @Synchronized fun onServerMessage(message: String) {
        if (phase == Phase.CLOSED) return
        val events = GeminiLiveProtocol.parse(message)
        // A refusal in the same frame must not trigger startup audio upload.
        events.filterIsInstance<GeminiLiveProtocol.Event.Failure>().firstOrNull()?.let {
            fail(message(it.kind)); return
        }
        if ((phase == Phase.CONNECTING || phase == Phase.SETUP_SENT) &&
            events.any { it is GeminiLiveProtocol.Event.GoAway || it is GeminiLiveProtocol.Event.TurnComplete }) {
            fail("Gemini 준비 전 세션 종료 · 미전송 음성 폐기"); return
        }
        for (event in events) {
            if (phase == Phase.CLOSED) break
            when (event) {
            is GeminiLiveProtocol.Event.SetupComplete -> if (phase == Phase.SETUP_SENT) {
                phase = Phase.READY
                while (startup.isNotEmpty() && phase == Phase.READY) {
                    val next = startup.removeFirst(); startupSamples -= next.size
                    sendAudio(next)
                }
            }
            is GeminiLiveProtocol.Event.Interim -> if (phase == Phase.READY || phase == Phase.ENDING)
                listener.onInterim(event.text, event.language)
            is GeminiLiveProtocol.Event.Final -> {
                if (phase != Phase.READY && phase != Phase.ENDING) continue
                val end = event.endMillis ?: (emittedSamples * 1000 / sampleRate())
                val start = event.startMillis ?: (sentenceStartSamples * 1000 / sampleRate())
                sentenceStartSamples = end * sampleRate() / 1000
                listener.onFinal(event.text, event.language, start, maxOf(end, start))
            }
            // The session is short-lived; a goAway or a finished turn ends this round and the
            // caller reopens it. Nothing is retried inside the socket.
            is GeminiLiveProtocol.Event.TurnComplete -> complete()
            is GeminiLiveProtocol.Event.GoAway -> complete()
            is GeminiLiveProtocol.Event.Usage -> Unit
            is GeminiLiveProtocol.Event.Failure -> Unit // handled before any upload
            }
        }
    }

    /** Accept means local admission, not permission to transmit before setup. */
    @Synchronized fun canAcceptAudio() = phase in setOf(Phase.CONNECTING, Phase.SETUP_SENT, Phase.READY)
    @Synchronized fun readyForReplay() = phase == Phase.READY
    @Synchronized fun append(samples: FloatArray) {
        if (samples.isEmpty()) return
        when (phase) {
            Phase.CONNECTING, Phase.SETUP_SENT -> {
                if (samples.size > startupLimit - startupSamples) {
                    fail("Gemini 연결 대기 음성이 4초를 초과했습니다 · 미전송 음성 폐기"); return
                }
                startup.addLast(samples.copyOf()); startupSamples += samples.size
            }
            Phase.READY -> sendAudio(samples)
            else -> Unit
        }
    }
    private fun sendAudio(samples: FloatArray) {
        // Increment the audio clock only after the corresponding chunk was
        // admitted to the socket, not when locally queued during initialization.
        var offset = 0
        while (offset < samples.size && phase == Phase.READY) {
            val count = minOf(chunkSamples - pending.size, samples.size - offset)
            repeat(count) { pending.add(samples[offset + it]) }
            offset += count
            if (pending.size == chunkSamples) {
                val chunk = pending.toFloatArray()
                if (!write(GeminiLiveProtocol.audio(Pcm16.bytes(chunk)))) return
                emittedSamples += chunk.size; pending.clear()
            }
        }
    }

    /** Flushes the last partial chunk and asks the server to finalize (Hybrid VAD). */
    @Synchronized fun finish() {
        if (phase == Phase.CONNECTING || phase == Phase.SETUP_SENT) {
            // Do not upload a deferred recording after its live owner ended.
            fail("Gemini 준비 전 음성 세션 종료 · 미전송 음성 폐기"); return
        }
        if (phase != Phase.READY) return
        if (pending.isNotEmpty()) {
            if (!write(GeminiLiveProtocol.audio(Pcm16.bytes(pending.toFloatArray())))) return
            emittedSamples += pending.size; pending.clear()
        }
        if (write(GeminiLiveProtocol.streamEnd())) phase = Phase.ENDING
    }

    @Synchronized fun onClosed(code: Int, reason: String?) {
        if (phase == Phase.CLOSED) return
        if (phase == Phase.ENDING && (code == 1000 || code == 1005)) { phase = Phase.CLOSED; listener.onCompleted(); return }
        val kind = TransportFailure.ofClose(code)
        fail(kind?.let { message(it) } ?: "Gemini 연결 종료($code)")
    }

    @Synchronized fun cancel() {
        if (phase == Phase.CLOSED) return
        phase = Phase.CLOSED
        clearAudio()
    }

    private fun complete() {
        if (phase == Phase.CLOSED) return
        if (phase != Phase.READY && phase != Phase.ENDING || pending.isNotEmpty()) {
            fail("Gemini 세션 종료 · 미전송 음성 있음 또는 준비 미확인"); return
        }
        phase = Phase.CLOSED
        clearAudio()
        listener.onCompleted()
    }

    private fun sampleRate() = requireNotNull(speech.remote).sampleRateHz.toLong()

    private fun message(kind: TransportFailure) = when (kind) {
        TransportFailure.RATE_LIMITED -> "Gemini 무료 한도에 도달했습니다 · 잠시 후 다시 연결합니다"
        TransportFailure.PAYMENT_REQUIRED -> "Gemini가 결제를 요구했습니다 · 0원 원칙에 따라 호출하지 않습니다"
        TransportFailure.PAYLOAD_TOO_LARGE -> "Gemini 요청 크기 초과 · 이번 세션을 다시 엽니다"
        TransportFailure.UNAUTHORIZED -> "Gemini API Key를 확인하세요"
        TransportFailure.INELIGIBLE -> "이 계정으로는 Gemini 음성 인식을 쓸 수 없습니다"
        TransportFailure.DEPRECATED -> "Gemini 음성 모델이 종료되었습니다 · 능력 레지스트리를 갱신하세요"
        TransportFailure.TIMEOUT -> "Gemini 응답 시간 초과 · 다시 연결합니다"
        TransportFailure.SERVER -> "Gemini 서버 오류 · 다시 연결합니다"
        TransportFailure.MALFORMED -> "Gemini 응답 형식을 읽을 수 없습니다"
        TransportFailure.BLOCKED -> "비중국계 공급망 원칙에 따라 이 경로는 실행하지 않습니다"
    }
}

/** Float samples (-1..1) to raw 16-bit little-endian PCM. */
internal object Pcm16 {
    fun bytes(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val value = (samples[i] * 32768f).toInt().coerceIn(-32768, 32767)
            out[i * 2] = (value and 0xff).toByte()
            out[i * 2 + 1] = ((value shr 8) and 0xff).toByte()
        }
        return out
    }
}

/**
 * OkHttp glue for one Gemini transcription round. It keeps the app's [SpeechRound] contract, sends
 * nothing before `setupComplete`, and never writes a durable receipt: this is the real-time lane
 * ([TurnLane.REALTIME], see [LaneContract]).
 */
internal class GeminiLiveAsr(
    config: JSONObject,
    private val sentence: (String, Long, Long, String, List<SpeechWord>) -> Unit,
    private val failed: (String) -> Unit,
    private val completed: () -> Unit,
    private val interim: ((String) -> Unit)? = null,
    private val clientFactory: () -> OkHttpClient = {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS).build()
    },
    /** Overrides the registry entry. A test supplies a local WebSocket; the app never does. */
    engine: CapabilityRegistry.Speech? = null
) : WebSocketListener(), SpeechRound {
    private val speech = engine
        ?: requireNotNull(CapabilityRegistry.bundled.speech("gemini-transcribe-live")) { "Gemini 음성 엔진 설정이 없습니다" }
    private val key = config.optString(requireNotNull(speech.remote).keyConfig).trim()
    // A fixed configuration may narrow the automatic detection; blank stays automatic.
    private val languageCodes = SpeechEnginePolicy.hints(config).map { SpeechEnginePolicy.bcp47(it) }
    private val http = clientFactory()
    @Volatile private var socket: WebSocket? = null
    @Volatile private var setupDeadline: ScheduledFuture<*>? = null
    private companion object {
        val deadlines = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "gemini-asr-deadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
    private val session = GeminiLiveSession(speech, languageCodes,
        send = { frame ->
            val current = checkNotNull(socket)
            val bytes = frame.toByteArray(Charsets.UTF_8).size.toLong()
            check(bytes <= 320_000L - current.queueSize() && current.send(frame)) { "Gemini 전송 대기 한도 초과" }
        },
        listener = object : GeminiLiveSession.Listener {
            override fun onInterim(text: String, language: String) { interim?.invoke(text) }
            override fun onFinal(text: String, language: String, startMillis: Long, endMillis: Long) {
                sentence(text, startMillis, endMillis, language, emptyList())
            }
            override fun onCompleted() { close(false); completed() }
            override fun onFailed(message: String) { close(true); failed(message) }
        })

    @Synchronized override fun start() {
        require(key.isNotEmpty()) { "먼저 음성 설정에서 Gemini API Key를 입력하세요" }
        val url = GeminiLiveProtocol.endpoint(speech, key)
        session.connecting()
        try {
            socket = http.newWebSocket(Request.Builder().url(url).build(), this)
            setupDeadline = deadlines.schedule({ session.setupTimeout() }, 8L, TimeUnit.SECONDS)
        } catch (_: Exception) {
            session.transportFailed("Gemini 초기 연결 실패")
        }
    }

    // Local admission includes bounded startup buffering. Overflow is a
    // terminal error in append(), not an unreported drop at the caller.
    override fun canAcceptAudio() = session.canAcceptAudio()
    override fun canAcceptReplayAudio() = session.readyForReplay() && (socket?.queueSize() ?: Long.MAX_VALUE) < 160_000L

    override fun append(samples: FloatArray) = session.append(samples)

    override fun finish() = session.finish()

    @Synchronized override fun cancel() { session.cancel(); close(true) }

    // Serialize socket identity checks with start(), but never hold the
    // adapter monitor across a session callback (the session owns its lock).
    private fun owns(webSocket: WebSocket) = synchronized(this) { socket === webSocket }
    override fun onOpen(webSocket: WebSocket, response: Response) {
        if (owns(webSocket)) session.onOpen()
    }
    override fun onMessage(webSocket: WebSocket, text: String) {
        if (!owns(webSocket)) return
        session.onServerMessage(text)
        if (session.phase == GeminiLiveSession.Phase.READY) setupDeadline?.cancel(false)
    }
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        if (!owns(webSocket)) return
        val kind = response?.code?.let { TransportFailure.ofHttp(it) }
        session.transportFailed(kind?.let { "Gemini 연결 실패 · HTTP ${response!!.code}" }
            ?: ("Gemini 연결 끊김: " + t.javaClass.simpleName))
    }

    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        if (owns(webSocket)) session.onClosed(code, reason)
    }

    private fun close(abort: Boolean) {
        setupDeadline?.cancel(false); setupDeadline = null
        val current = socket; socket = null
        if (abort) current?.cancel() else current?.close(1000, null)
        runCatching { http.dispatcher.executorService.shutdown() }
        runCatching { http.connectionPool.evictAll() }
    }
}
