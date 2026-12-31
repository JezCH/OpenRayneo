// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import org.json.JSONObject

/** Android local-ASR adapter for the existing macOS type-9 audio / type-8 progress protocol. */
internal class TeleprompterFollow(private val context: Context,
    private val send: (String, Int, Int, () -> Boolean, (Result<Unit>) -> Unit) -> Unit,
    private val status: (String, Int, Int) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private class Session(val id: String, val matcher: TeleprompterSpeechMatcher, val lines: IntArray,
                          val config: JSONObject, val allowed: () -> Boolean,
                          val singing: TimedLyrics.SingingTracker? = null) {
        @Volatile var round: SpeechRound? = null
        var resampler = ConversationAudio()
        @Volatile var epoch = 0L
        @Volatile var paused = true
        var offset = 0
        var pending: Int? = null
        var sending = false
        var manualSending = false
        var scheduled = false
        var lastSend = -200L
        var started = 0L
    }
    @Volatile private var active: Session? = null
    private val audio = PromptAudio { left, _ ->
        val s = active
        val round = s?.round
        if (s != null && round != null && active === s) {
            try {
                check(round.canAcceptAudio()) { "기기 ASR 처리 지연" }
                round.append(s.resampler.convert(left))
            } catch (error: Exception) {
                val epoch = s.epoch
                main.post { if (current(s, epoch)) suspend("따라 읽기 중지: ${error.message ?: "음성 처리 실패"}") }
            }
        }
    }
    companion object {
        const val MAX_BYTES = 100_000
        fun validate(context: Context, config: JSONObject, text: String) {
            require(text.isNotBlank() && text.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) { "따라 읽기 원고는 100,000 UTF-8 바이트 이하로 지정하세요" }
            check(SpeechRounds.model(config) != null && SpeechRounds.ready(context, config)) { "음성 설정에서 설치된 기기 내장 ASR을 먼저 선택하세요" }
        }
        private fun lines(text: String): IntArray {
            val paint = TextPaint().apply { textSize = 22f }
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, 492)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).build()
            // Same nominal width/font as macOS; actual firmware wrapping remains device-dependent.
            val result = IntArray(layout.lineCount.coerceAtLeast(1))
            var last = 0; var bytes = 0
            for (i in 0 until layout.lineCount) {
                val start = layout.getLineStart(i).let { if (it > 0 && it < text.length && text[it].isLowSurrogate()) it - 1 else it }
                bytes += text.substring(last, start).toByteArray(Charsets.UTF_8).size
                result[i] = bytes; last = start
            }
            return result
        }
    }
    fun start(id: String, text: String, config: JSONObject, initialOffset: Int = 0,
              singing: TimedLyrics? = null, allowed: () -> Boolean) {
        validate(context, config, text)
        stop()
        val s = Session(id, TeleprompterSpeechMatcher(text), lines(text), JSONObject(config.toString()), allowed,
            singing?.let { TimedLyrics.SingingTracker(it, initialOffset) })
        s.offset = initialOffset.coerceIn(0, s.matcher.totalBytes)
        s.matcher.seek(s.offset)
        active = s
        resume()
    }
    fun accept(packet: ByteArray) { if (active?.round != null && packet.isNotEmpty()) audio.accept(packet) }
    private fun current(s: Session, epoch: Long) = active === s && s.epoch == epoch && !s.paused
    fun pause(offset: Int? = null) {
        val s = active ?: return
        suspend("따라 읽기 일시정지")
        // A peer's smart-scroll offset can fall inside a lyric block. Preserve
        // the last phone-sent cue in singing mode rather than guessing a new anchor.
        if (offset != null && s.singing == null) { s.offset = offset.coerceIn(0, s.matcher.totalBytes); s.matcher.seek(s.offset) }
        status("따라 읽기 일시정지", s.offset, s.matcher.totalBytes)
    }
    fun suspend(reason: String) {
        val s = active ?: return
        s.paused = true; s.epoch++; s.pending = null; s.sending = false; s.manualSending = false; s.scheduled = false; s.matcher.seek(s.offset); s.singing?.seek(s.offset)
        val old = s.round; s.round = null; old?.cancel(); audio.stop()
        status(reason, s.offset, s.matcher.totalBytes)
    }
    fun resume() {
        val s = active ?: return
        if (!s.paused || s.manualSending) return
        if (!s.allowed()) { status("따라 읽기 재개 조건 미충족", s.offset, s.matcher.totalBytes); return }
        s.epoch++; val epoch = s.epoch; s.paused = false; s.resampler = ConversationAudio()
        try {
            val round = SpeechRounds.create(context, s.config,
                { text, _, _, _, _ -> onSpeech(s, epoch, text, true) },
                { error -> main.post { if (current(s, epoch)) suspend("따라 읽기 ASR 실패: $error") } },
                { main.post { if (current(s, epoch)) suspend("따라 읽기 ASR 종료") } },
                { text -> onSpeech(s, epoch, text, false) })
            s.round = round; round.start(); audio.start(1); s.started = SystemClock.elapsedRealtime()
            status(if (s.singing != null) "가사 따라가기: 안경 음성 대기" else "따라 읽기: 안경 음성 대기", s.offset, s.matcher.totalBytes)
            tick(s, epoch)
        } catch (error: Exception) { suspend("따라 읽기 시작 실패: ${error.message}") }
    }
    private fun tick(s: Session, epoch: Long) {
        main.postDelayed({
            if (!current(s, epoch)) return@postDelayed
            // A throwing allowed()/audio read must stop this follow session, not
            // crash the main thread and the whole bridge with it.
            try {
                if (!s.allowed()) { suspend("따라 읽기 중지: 화면 또는 연결 변경"); return@postDelayed }
                val a = audio.state
                val now = SystemClock.elapsedRealtime()
                if (a.error != null || now - (a.lastAudio.takeIf { it > 0 } ?: s.started) > 10_000L) {
                    suspend(a.error ?: "따라 읽기 음성 수신 없음. 일시정지 후 재개하세요")
                    return@postDelayed
                }
                tick(s, epoch)
            } catch (error: Exception) {
                if (current(s, epoch)) runCatching { suspend("따라 읽기 점검 실패: ${error.message}") }
            }
        }, 500L)
    }
    /** A deliberate one-cue correction uses the same document and transport.
     * Retire the old ASR epoch before the write, so delayed final text cannot
     * advance from the newly selected position. Never retry an uncertain write. */
    fun stepSinging(delta: Int) {
        val s = checkNotNull(active) { "가사 음성 세션이 없습니다." }
        val tracker = checkNotNull(s.singing) { "음성 따라 가사에서만 사용할 수 있습니다." }
        check(s.allowed() && !s.sending && !s.manualSending && s.pending == null) { "현재 가사 전송 또는 표시 권한을 확인하세요." }
        val target = checkNotNull(tracker.adjacentOffset(s.offset, delta)) { "이동할 가사 줄이 없습니다." }
        suspend("가사 위치 수동 보정 중")
        val epoch = s.epoch
        s.manualSending = true
        val permitted = { active === s && s.epoch == epoch && s.paused && s.manualSending && s.allowed() }
        try {
            send(s.id, target, target, permitted) { result ->
                if (active !== s || s.epoch != epoch || !s.manualSending) return@send
                s.manualSending = false
                if (result.isFailure || !s.allowed()) {
                    suspend("가사 수동 위치 전송 미확인 · 재개 또는 종료 전 상태 확인")
                } else {
                    s.offset = target; s.matcher.seek(target); tracker.seek(target)
                    s.lastSend = SystemClock.elapsedRealtime()
                    status("가사 위치 수동 전송됨 (표시 미확인)", target, s.matcher.totalBytes)
                    resume()
                }
            }
        } catch (error: Exception) {
            if (active === s && s.epoch == epoch) suspend("가사 수동 위치 전송 미확인 · 상태 확인")
            throw error
        }
    }
    private fun onSpeech(s: Session, epoch: Long, text: String, final: Boolean) {
        val receivedAt = SystemClock.elapsedRealtime()
        main.post {
            if (!current(s, epoch) || !s.allowed()) return@post
            // Keep singing anchored to the last completed transfer; do not
            // advance again while the previous cue is still pending.
            if (s.singing != null && (!final || s.sending || s.pending != null)) return@post
            val match = (if (s.singing != null) s.singing.matchFinal(text, receivedAt) else s.matcher.match(text, final)) ?: return@post
            if (match.byteOffset <= s.offset) return@post
            s.pending = match.byteOffset
            pump(s, epoch)
        }
    }
    private fun pump(s: Session, epoch: Long) {
        if (!current(s, epoch) || !s.allowed() || s.sending || s.scheduled || s.pending == null) return
        val delay = (200L - (SystemClock.elapsedRealtime() - s.lastSend)).coerceAtLeast(0L)
        if (delay > 0) {
            s.scheduled = true
            main.postDelayed({ if (current(s, epoch)) { s.scheduled = false; pump(s, epoch) } }, delay)
            return
        }
        val offset = checkNotNull(s.pending); s.pending = null; s.sending = true; s.lastSend = SystemClock.elapsedRealtime()
        send(s.id, if (s.singing != null) offset else TeleprompterSpeechMatcher.pageStart(s.lines, offset), offset, { current(s, epoch) && s.allowed() }) { result ->
            if (!current(s, epoch)) return@send
            s.sending = false
            if (result.isFailure) suspend("따라 읽기 위치 전송 실패: ${result.exceptionOrNull()?.message}")
            else { s.offset = offset; status(if (s.singing != null) "가사 위치 전송됨 (표시 미확인)" else "따라 읽기 위치 전송됨 (표시 미확인)", offset, s.matcher.totalBytes); pump(s, epoch) }
        }
    }
    fun stop() {
        val s = active; active = null
        s?.let { it.epoch++; val old = it.round; it.round = null; old?.cancel() }
        audio.stop(); main.removeCallbacksAndMessages(null)
    }
    fun close() { stop(); audio.close() }
}
