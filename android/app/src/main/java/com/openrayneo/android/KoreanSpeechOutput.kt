// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioAttributes
import android.os.Handler
import android.util.Log
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener

/** Explicit playback only; never select a network voice or persist spoken text. Main-thread owner. */
internal class KoreanSpeechOutput(private val context: Context, private val main: Handler, private val changed: () -> Unit,
                                   private val allowed: () -> Boolean = { true }) {
    var status = "음성 출력 대기"; private set
    val speaking: Boolean get() = playback != null
    // The busy owner also covers engine startup and inter-utterance preparation.
    // This read-only presentation fact is an engine callback, not measured PCM.
    val enginePlaybackStarted: Boolean get() = playback?.started == true
    private var generation = 0L
    private var closed = false
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private var playback: Playback? = null
    // A silent, text-free engine lease, never an audio owner. Main-thread only.
    private var preparation: Preparation? = null

    private inner class Preparation {
        var engine: TextToSpeech? = null
        var ready = false
        var claimed: Playback? = null
        val expiry = Runnable { if (preparation === this) cancelPreparation() }
    }

    /** Called only for an admitted, explicitly configured future voice turn.
     * No text, synthesis, audio focus, route override or playback is started here. */
    fun prepare() {
        if (closed || playback != null || preparation != null) return
        val warm = Preparation()
        preparation = warm
        main.postDelayed(warm.expiry, 20_000L)
        try {
            warm.engine = TextToSpeech(context) { result -> main.post { prepared(warm, result) } }
        } catch (_: Exception) {
            cancelPreparation()
        }
    }

    fun cancelPreparation() {
        val warm = preparation ?: return
        preparation = null
        main.removeCallbacks(warm.expiry)
        val engine = warm.engine
        warm.engine = null
        runCatching { engine?.shutdown() }
    }

    private fun prepared(warm: Preparation, result: Int) {
        // If speak claimed the still-starting engine, only the playback
        // owner may use it. Late or duplicate callbacks cannot start sound.
        warm.claimed?.let { p -> initialize(p, result); return }
        if (closed || preparation !== warm || warm.ready) return
        val engine = warm.engine ?: return
        if (result != TextToSpeech.SUCCESS || !selectOfflineVoice(engine)) {
            cancelPreparation()
            return
        }
        warm.ready = true
        main.removeCallbacks(warm.expiry)
        main.postDelayed(warm.expiry, 30_000L)
    }

    private inner class Playback(val token: Long, val parts: List<String>, val rate: Float,
                                 val pitch: Float, val headphonesOnly: Boolean, val requestCurrent: () -> Boolean) {
        var engine: TextToSpeech? = null
        var timeout: Runnable? = null
        var partIndex = 0
        var utterance: String? = null
        var started = false
        var initializing = true
        var receiverRegistered = false
        var callbackRegistered = false
        val routeWatch = object : Runnable {
            override fun run() {
                if (!owns(this@Playback)) return
                try {
                    verifyRoute(this@Playback)
                } catch (e: Exception) {
                    // 경로 검증 예외는 메인 스레드 크래시·감시 중단 대신 fail-closed로 재생을 중지한다.
                    Log.w("KoreanSpeechOutput", "routeWatch failed", e)
                    finish(this@Playback, "출력 경로 확인 중 오류가 발생해 음성을 중지했습니다")
                    return
                }
                if (owns(this@Playback)) main.postDelayed(this, 250L)
            }
        }
        val deviceCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(devices: Array<out AudioDeviceInfo>) { verifyRoute(this@Playback) }
            override fun onAudioDevicesRemoved(devices: Array<out AudioDeviceInfo>) { verifyRoute(this@Playback) }
        }
        val noisy = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && headphonesOnly && owns(this@Playback))
                    finish(this@Playback, "이어폰 연결이 해제되어 음성을 중지했습니다")
            }
        }
    }

    private fun owns(p: Playback): Boolean = !closed && playback === p
    private fun current(p: Playback, id: String?): Boolean =
        owns(p) && id != null && p.utterance == id

    private fun safeRoute(): Boolean = runCatching {
        val routes = audio.getAudioDevicesForAttributes(attributes)
        routes.isNotEmpty() && routes.all { it.type in setOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET) }
    }.getOrDefault(false)

    private fun verifyRoute(p: Playback): Boolean {
        if (!owns(p)) return false
        if (!runCatching { p.requestCurrent() }.getOrDefault(false))
            finish(p, "현재 응답의 재생 권한이 만료되어 음성을 중지했습니다")
        else if (!allowed()) finish(p, "다른 음성·기록 기능이 시작되어 재생을 중지했습니다")
        else if (p.headphonesOnly && !safeRoute()) finish(p, "이어폰 출력 경로가 변경되어 음성을 중지했습니다")
        return owns(p)
    }

    fun speak(text: String, rate: Float = 1f, pitch: Float = 1f, headphonesOnly: Boolean = true,
              requestCurrent: () -> Boolean = { true }) {
        check(!closed && allowed() && runCatching { requestCurrent() }.getOrDefault(false)) { "현재 음성 출력 권한을 확인하세요" }
        val parts = SpeechOutputPlan.chunks(text, TextToSpeech.getMaxSpeechInputLength())
        require(rate.isFinite() && pitch.isFinite()) { "음성 속도와 높이를 확인하세요" }
        // Validate the new request before replacing a current playback. Retire its
        // resources silently, then publish the new state once.
        playback?.let { finish(it, "음성 재생 교체", notify = false) }
        if (headphonesOnly && !safeRoute()) {
            cancelPreparation()
            status = "이어폰 미디어 출력을 확인하세요. 스피커로 자동 재생하지 않습니다"
            changed(); return
        }
        val p = Playback(++generation, parts, rate.coerceIn(0.75f, 1.5f),
            pitch.coerceIn(0.75f, 1.25f), headphonesOnly, requestCurrent)
        playback = p
        status = "한국어 오프라인 음성 준비 중"
        changed()
        if (!verifyRoute(p)) return
        if (p.headphonesOnly) {
            try {
                context.registerReceiver(p.noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), Context.RECEIVER_NOT_EXPORTED)
                p.receiverRegistered = true
                audio.registerAudioDeviceCallback(p.deviceCallback, main); p.callbackRegistered = true
            } catch (_: Exception) { finish(p, "이어폰 경로 감시를 시작하지 못했습니다"); return }
        }
        main.post(p.routeWatch)
        armTimeout(p, 20_000L, null)
        val warm = preparation
        if (warm != null && warm.engine != null) {
            // Move the single engine into the existing playback owner.
            // No second initialization when the answer arrives during warm-up.
            preparation = null
            main.removeCallbacks(warm.expiry)
            p.engine = warm.engine
            warm.engine = null
            warm.claimed = p
            if (warm.ready) initialize(p, TextToSpeech.SUCCESS)
            return
        }
        cancelPreparation()
        try {
            p.engine = TextToSpeech(context) { result -> main.post { initialize(p, result) } }
        } catch (_: Exception) {
            finish(p, "휴대폰 TTS 엔진을 시작하지 못했습니다")
        }
    }

    private fun armTimeout(p: Playback, delay: Long, id: String?) {
        p.timeout?.let { main.removeCallbacks(it) }
        val timer = object : Runnable {
            override fun run() {
                if (owns(p) && p.timeout === this && p.utterance == id)
                    finish(p, if (id == null) "음성 엔진 초기화 제한 시간 초과" else
                        "음성 재생 ${p.partIndex + 1}/${p.parts.size} 구간 제한 시간 초과 · 이후 재생 중지")
            }
        }
        p.timeout = timer
        main.postDelayed(timer, delay)
    }

    private fun selectOfflineVoice(tts: TextToSpeech): Boolean {
        val voice = runCatching { tts.voices.orEmpty().filter { it.locale.language == "ko" && !it.isNetworkConnectionRequired &&
            TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty() }
            .sortedWith(compareByDescending<android.speech.tts.Voice> { it.locale.country == "KR" }.thenByDescending { it.quality }).firstOrNull() }.getOrNull()
        return voice != null && runCatching { tts.setVoice(voice) }.getOrDefault(TextToSpeech.ERROR) == TextToSpeech.SUCCESS
    }

    private fun initialize(p: Playback, result: Int) {
        // A second or delayed init callback cannot restart an utterance.
        if (!owns(p) || !p.initializing) return
        val tts = p.engine ?: return
        p.initializing = false
        if (result != TextToSpeech.SUCCESS) { finish(p, "휴대폰 TTS 엔진을 초기화하지 못했습니다"); return }
        if (!verifyRoute(p)) return
        if (!selectOfflineVoice(tts)) {
            finish(p, "설치된 오프라인 한국어 음성이 없습니다. 휴대폰 TTS 설정에서 한국어 음성을 설치하세요."); return
        }
        if (runCatching { tts.setSpeechRate(p.rate) == TextToSpeech.SUCCESS &&
                tts.setPitch(p.pitch) == TextToSpeech.SUCCESS }.getOrDefault(false).not()) {
            finish(p, "음성 속도 또는 높이를 적용하지 못했습니다"); return
        }
        if (!verifyRoute(p)) return
        if (runCatching { tts.setAudioAttributes(attributes) }.getOrDefault(TextToSpeech.ERROR) != TextToSpeech.SUCCESS) {
            finish(p, "음성 출력 속성을 적용하지 못해 재생하지 않습니다"); return
        }
        val listener = object : UtteranceProgressListener() {
            override fun onStart(id: String?) { main.post {
                if (!current(p, id) || p.started || !verifyRoute(p)) return@post
                p.started = true
                status = "한국어 음성 재생 중 · ${p.partIndex + 1}/${p.parts.size}"; changed()
            } }
            override fun onDone(id: String?) { main.post {
                if (!current(p, id)) return@post
                if (!p.started) { finish(p, "음성 시작 응답이 없어 재생 결과를 확인할 수 없습니다"); return@post }
                if (!verifyRoute(p)) return@post
                p.utterance = null
                p.timeout?.let { main.removeCallbacks(it) }; p.timeout = null
                p.partIndex++
                next(p, tts)
            } }
            override fun onError(id: String?) { main.post {
                if (current(p, id)) finish(p, "한국어 음성 재생 실패 · ${p.partIndex + 1}/${p.parts.size} 구간")
            } }
            override fun onStop(id: String?, interrupted: Boolean) { main.post {
                if (current(p, id)) finish(p, "음성 재생이 중단되었습니다 · ${p.partIndex + 1}/${p.parts.size} 구간")
            } }
        }
        if (runCatching { tts.setOnUtteranceProgressListener(listener) }.getOrDefault(TextToSpeech.ERROR) != TextToSpeech.SUCCESS) {
            finish(p, "음성 재생 상태를 감시할 수 없어 재생하지 않습니다"); return
        }
        next(p, tts)
    }

    private fun next(p: Playback, tts: TextToSpeech) {
        if (!verifyRoute(p)) return
        while (p.partIndex < p.parts.size && p.parts[p.partIndex].isBlank()) p.partIndex++
        if (p.partIndex >= p.parts.size) {
            finish(p, "음성 엔진 재생 완료 · ${p.parts.size}개 구간")
            return
        }
        val id = "ko-${p.token}-${p.partIndex}"
        p.utterance = id
        p.started = false
        status = "한국어 음성 준비 중 · ${p.partIndex + 1}/${p.parts.size}"
        changed()
        if (!verifyRoute(p) || !current(p, id)) return
        armTimeout(p, SpeechOutputPlan.timeoutMillis(p.parts[p.partIndex].length, p.rate), id)
        if (runCatching { tts.speak(p.parts[p.partIndex], TextToSpeech.QUEUE_FLUSH, null, id) }
                .getOrDefault(TextToSpeech.ERROR) != TextToSpeech.SUCCESS)
            finish(p, "한국어 음성 재생 실패 · ${p.partIndex + 1}/${p.parts.size} 구간")
    }

    /** Only the owner may publish a terminal outcome or release its resources.
     * Retire before stopping the engine; late callbacks then do nothing. */
    private fun finish(p: Playback, message: String, notify: Boolean = true) {
        if (playback !== p) return
        playback = null
        main.removeCallbacks(p.routeWatch)
        p.timeout?.let { main.removeCallbacks(it) }; p.timeout = null
        if (p.callbackRegistered) { runCatching { audio.unregisterAudioDeviceCallback(p.deviceCallback) }; p.callbackRegistered = false }
        if (p.receiverRegistered) { runCatching { context.unregisterReceiver(p.noisy) }; p.receiverRegistered = false }
        val previous = p.engine
        p.engine = null
        p.utterance = null
        runCatching { previous?.stop() }
        runCatching { previous?.shutdown() }
        status = message
        if (notify) changed()
    }
    fun stop() { cancelPreparation(); playback?.let { finish(it, "음성 재생을 중지했습니다") } }
    fun close() { closed = true; cancelPreparation(); playback?.let { finish(it, "음성 출력 종료", notify = false) } }
}
