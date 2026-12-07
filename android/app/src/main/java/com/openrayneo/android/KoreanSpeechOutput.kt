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
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener

/** Explicit playback only; never select a network voice or persist spoken text. Main-thread owner. */
internal class KoreanSpeechOutput(private val context: Context, private val main: Handler, private val changed: () -> Unit,
                                   private val allowed: () -> Boolean = { true }) {
    var status = "음성 출력 대기"; private set
    var speaking = false; private set
    private var engine: TextToSpeech? = null
    private var generation = 0
    private var closed = false
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private var guard = false
    private var receiverRegistered = false
    private var callbackRegistered = false
    private var timeout: Runnable? = null
    private fun safeRoute(): Boolean = runCatching {
        val routes = audio.getAudioDevicesForAttributes(attributes)
        routes.isNotEmpty() && routes.all { it.type in setOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET) }
    }.getOrDefault(false)
    private fun verifyRoute() {
        if (!speaking) return
        if (!allowed()) fail("다른 음성·기록 기능이 시작되어 재생을 중지했습니다")
        else if (guard && !safeRoute()) fail("이어폰 출력 경로가 변경되어 음성을 중지했습니다")
    }
    private val routeWatch = object : Runnable {
        override fun run() {
            verifyRoute()
            if (speaking) main.postDelayed(this, 250)
        }
    }
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(devices: Array<out AudioDeviceInfo>) = verifyRoute()
        override fun onAudioDevicesRemoved(devices: Array<out AudioDeviceInfo>) = verifyRoute()
    }
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && speaking && guard)
                fail("이어폰 연결이 해제되어 음성을 중지했습니다")
        }
    }
    fun speak(text: String, rate: Float = 1f, pitch: Float = 1f, headphonesOnly: Boolean = true) {
        check(!closed && allowed()) { "현재 음성 출력 권한을 확인하세요" }
        val parts = SpeechOutputPlan.chunks(text, TextToSpeech.getMaxSpeechInputLength())
        stop()
        guard = headphonesOnly
        if (guard && !safeRoute()) { fail("이어폰 미디어 출력을 확인하세요. 스피커로 자동 재생하지 않습니다"); return }
        val token = ++generation
        speaking = true; status = "한국어 오프라인 음성 준비 중"; changed()
        if (guard) {
            try {
                context.registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), Context.RECEIVER_NOT_EXPORTED)
                receiverRegistered = true
                audio.registerAudioDeviceCallback(deviceCallback, main); callbackRegistered = true
            } catch (_: Exception) { fail("이어폰 경로 감시를 시작하지 못했습니다"); return }
        }
        main.post(routeWatch)
        var partIndex = 0
        var currentId: String? = null
        var started = false
        fun current(id: String?): Boolean = !closed && speaking && token == generation && id != null && id == currentId
        fun armTimeout(delay: Long, id: String?) {
            timeout?.let { main.removeCallbacks(it) }
            timeout = Runnable {
                if (token == generation && speaking && currentId == id)
                    fail(if (id == null) "음성 엔진 초기화 제한 시간 초과" else
                        "음성 재생 ${partIndex + 1}/${parts.size} 구간 제한 시간 초과 · 이후 재생 중지")
            }.also { main.postDelayed(it, delay) }
        }
        fun next(tts: TextToSpeech) {
            if (closed || token != generation || !speaking) return
            verifyRoute()
            if (token != generation || !speaking) return
            // A blank-only segment carries no audible content; no synthetic
            // utterance or invented success callback is needed for whitespace.
            while (partIndex < parts.size && parts[partIndex].isBlank()) partIndex++
            if (partIndex >= parts.size) {
                stop(); status = "음성 엔진 재생 완료 · ${parts.size}개 구간"; changed()
                return
            }
            val id = "ko-$token-$partIndex"
            currentId = id
            started = false
            status = "한국어 음성 준비 중 · ${partIndex + 1}/${parts.size}"
            changed()
            armTimeout(SpeechOutputPlan.timeoutMillis(parts[partIndex].length, rate), id)
            if (runCatching { tts.speak(parts[partIndex], TextToSpeech.QUEUE_FLUSH, null, id) }
                    .getOrDefault(TextToSpeech.ERROR) != TextToSpeech.SUCCESS)
                fail("한국어 음성 재생 실패 · ${partIndex + 1}/${parts.size} 구간")
        }
        // The engine must acknowledge the exact attributes used for route
        // prediction. An unavailable/failed engine must never fall back to audio.
        armTimeout(20_000L, null)
        try {
        engine = TextToSpeech(context) { result -> main.post {
            if (closed || token != generation) return@post
            val tts = engine ?: return@post
            if (result != TextToSpeech.SUCCESS) { fail("휴대폰 TTS 엔진을 초기화하지 못했습니다"); return@post }
            val voice = runCatching { tts.voices.orEmpty().filter { it.locale.language == "ko" && !it.isNetworkConnectionRequired &&
                TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty() }
                .sortedWith(compareByDescending<android.speech.tts.Voice> { it.locale.country == "KR" }.thenByDescending { it.quality }).firstOrNull() }.getOrNull()
            if (voice == null || tts.setVoice(voice) != TextToSpeech.SUCCESS) {
                fail("설치된 오프라인 한국어 음성이 없습니다. 휴대폰 TTS 설정에서 한국어 음성을 설치하세요."); return@post
            }
            if (tts.setSpeechRate(rate.coerceIn(0.75f, 1.5f)) != TextToSpeech.SUCCESS ||
                tts.setPitch(pitch.coerceIn(0.75f, 1.25f)) != TextToSpeech.SUCCESS) {
                fail("음성 속도 또는 높이를 적용하지 못했습니다"); return@post
            }
            if (guard && !safeRoute()) { fail("이어폰 출력이 확인되지 않아 재생하지 않습니다"); return@post }
            if (runCatching { tts.setAudioAttributes(attributes) }.getOrDefault(TextToSpeech.ERROR) != TextToSpeech.SUCCESS) {
                fail("음성 출력 속성을 적용하지 못해 재생하지 않습니다"); return@post
            }
            val listener = object : UtteranceProgressListener() {
                override fun onStart(id: String?) { main.post {
                    if (!current(id)) return@post
                    verifyRoute()
                    if (current(id)) { started = true; status = "한국어 음성 재생 중 · ${partIndex + 1}/${parts.size}"; changed() }
                } }
                override fun onDone(id: String?) { main.post {
                    if (!current(id)) return@post
                    if (!started) { fail("음성 시작 응답이 없어 재생 결과를 확인할 수 없습니다"); return@post }
                    // Retire the exact utterance before advancing. A delayed or
                    // duplicated callback from it cannot advance the new part.
                    currentId = null
                    timeout?.let { main.removeCallbacks(it) }; timeout = null
                    partIndex++
                    next(tts)
                } }
                override fun onError(id: String?) { main.post {
                    if (current(id)) fail("한국어 음성 재생 실패 · ${partIndex + 1}/${parts.size} 구간")
                } }
                override fun onStop(id: String?, interrupted: Boolean) { main.post {
                    if (current(id)) fail("음성 재생이 중단되었습니다 · ${partIndex + 1}/${parts.size} 구간")
                } }
            }
            if (runCatching { tts.setOnUtteranceProgressListener(listener) }.getOrDefault(TextToSpeech.ERROR) != TextToSpeech.SUCCESS) {
                fail("음성 재생 상태를 감시할 수 없어 재생하지 않습니다"); return@post
            }
            next(tts)
        } }
        } catch (_: Exception) {
            fail("휴대폰 TTS 엔진을 시작하지 못했습니다"); return
        }
    }
    private fun fail(message: String) { stop(); status = message; changed() }
    fun stop() {
        generation++
        main.removeCallbacks(routeWatch)
        timeout?.let { main.removeCallbacks(it) }
        timeout = null
        guard = false
        if (callbackRegistered) { runCatching { audio.unregisterAudioDeviceCallback(deviceCallback) }; callbackRegistered = false }
        if (receiverRegistered) { runCatching { context.unregisterReceiver(noisy) }; receiverRegistered = false }
        val previous = engine
        engine = null
        // Cleanup each operation independently, even if the engine has died.
        runCatching { previous?.stop() }
        runCatching { previous?.shutdown() }
        speaking = false; status = "음성 출력 대기"; changed()
    }
    fun close() { closed = true; stop() }
}
