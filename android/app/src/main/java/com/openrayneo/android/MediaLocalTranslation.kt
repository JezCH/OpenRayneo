// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import io.github.ngoroth.offlinetranslator.mozilla.MozillaNativeRuntime
import java.util.concurrent.Executors

/** Main-thread session owner, one native worker. Media auto captions tolerate a short bounded burst;
 * other sessions retain the single latest waiting final. Speculative drafts are idle-only.
 * Bergamot preparation reads bundled assets; explicit direct MT can download its model.
 */
internal class MediaLocalTranslation(context: Context, private val main: Handler, private val changed: () -> Unit) {
    private val appContext = context.applicationContext
    private val models = MozillaMediaModels(appContext)
    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "openrayneo-local-mt") }
    private var runtime: MozillaNativeRuntime? = null // worker only
    // Guard publication/reset/cancel by lock; native work and close stay on the worker.
    private var directRuntime: io.github.ngoroth.offlinetranslator.tencent.TencentNativeRuntime? = null
    @Volatile private var closed = false
    @Volatile private var cancelPrepare = false
    @Volatile private var activeSession: String? = null
    private var preparationId = 0L // main only
    private val lock = Any()
    private val pending = java.util.ArrayDeque<Job>()
    private var draining = false
    // Worker-only, one exact draft result. Never reuse a prefix for a different final.
    private data class DraftResult(val id: String, val steps: List<String>, val text: String, val value: String)
    private var lastDraft: DraftResult? = null
    // Reject malformed/oversize input before calling Mozilla: its guarded JNI wrapper
    // disposes the entire runtime on any MozillaNativeException, including input limits.
    private class InvalidTranslationInput : IllegalArgumentException("번역 입력 제한")
    private fun validInput(text: String): Boolean {
        if (text.isBlank() || text.length > 4096 || '\u0000' in text) return false
        var i = 0
        while (i < text.length) {
            val ch = text[i++]
            if (Character.isHighSurrogate(ch)) {
                if (i >= text.length || !Character.isLowSurrogate(text[i++])) return false
            } else if (Character.isLowSurrogate(ch)) return false
        }
        return true
    }
    private data class Job(val id: String, val steps: List<String>, val text: String, val callback: (Result<String>) -> Unit,
                           val draft: Boolean = false, val mediaBurst: Boolean = false,
                           val queuedAt: Long = SystemClock.elapsedRealtime())
    var state = LocalMediaTranslationState(); private set

    fun prepare(language: String) {
        check(!closed && activeSession == null && !state.preparing) { "현재 번역 또는 모델 준비를 먼저 종료하세요" }
        require(MediaTranslationRoute.steps(language).isNotEmpty()) { "한국어 원문에는 번역 모델이 필요하지 않습니다" }
        if (state.readyFor(language)) return
        val ticket = ++preparationId
        cancelPrepare = false
        publish(LocalMediaTranslationState(LocalMediaTranslationPhase.VERIFYING, language, "설치된 번역 모델 확인 중"))
        worker.execute {
            val cancelled = { closed || cancelPrepare }
            val result = runCatching {
                releaseRuntime()
                val progress: (LocalMediaTranslationPhase, Long, Long) -> Unit = { phase, received, total ->
                    main.post {
                        if (!closed && !cancelPrepare && ticket == preparationId) publish(state.copy(
                            phase = phase, received = received, total = total,
                            detail = "내장 번역 모델 준비 중"))
                    }
                }
                val direct = language.startsWith("direct-")
                val directPath = if (direct) DirectMediaModel.prepare(appContext, cancelled, progress) else null
                val config = if (direct) emptyMap() else models.configurations(language, cancelled, progress)
                check(!cancelled()) { "번역 모델 준비 취소" }
                main.post {
                    if (!closed && !cancelPrepare && ticket == preparationId)
                        publish(state.copy(phase = LocalMediaTranslationPhase.LOADING, detail = "기기 내장 번역 엔진 로딩 중"))
                }
                if (directPath != null) {
                    val candidate = io.github.ngoroth.offlinetranslator.tencent.TencentNativeRuntime()
                    try {
                        synchronized(lock) {
                            check(!cancelled()) { "번역 모델 준비 취소" }
                            directRuntime = candidate
                        }
                        candidate.load(directPath)
                        check(!cancelled()) { "번역 모델 준비 취소" }
                    } catch (failure: Throwable) {
                        synchronized(lock) { if (directRuntime === candidate) directRuntime = null }
                        runCatching { candidate.close() }; throw failure
                    }
                } else {
                    val candidate = MozillaNativeRuntime()
                    try {
                        candidate.load(config.keys.toTypedArray(), config.values.toTypedArray())
                        check(!cancelled()) { "번역 모델 준비 취소" }
                        runtime = candidate
                    } catch (failure: Throwable) {
                        runCatching { candidate.close() }; throw failure
                    }
                }
            }
            if (cancelled() || result.isFailure) runCatching { releaseRuntime() }
            main.post {
                if (!closed && ticket == preparationId) {
                    if (cancelPrepare) {
                        // Cancel may race native completion; queue cleanup before another prepare.
                        worker.execute { lastDraft = null; runCatching { releaseRuntime() } }
                        publish(LocalMediaTranslationState(language = language, detail = "모델 준비 취소됨 · 완료된 파일은 유지"))
                    } else result.fold({
                        publish(state.copy(phase = LocalMediaTranslationPhase.READY, detail = "내장 번역 엔진 준비됨"))
                    }, { error ->
                        publish(state.copy(phase = LocalMediaTranslationPhase.ERROR, detail = preparationError(error)))
                    })
                }
            }
        }
    }

    fun cancelPreparation() {
        if (!state.preparing || closed) return
        synchronized(lock) { cancelPrepare = true; directRuntime?.cancel() }
        DirectMediaModel.cancelDownload()
        publish(state.copy(phase = LocalMediaTranslationPhase.CANCELLING, detail = "모델 준비 취소 중"))
    }

    fun release() {
        check(!closed && activeSession == null && !state.preparing) { "번역과 모델 준비를 먼저 종료하세요" }
        ++preparationId
        publish(LocalMediaTranslationState(detail = "모델 메모리 해제 · 설치 파일 유지"))
        worker.execute { lastDraft = null; runCatching { releaseRuntime() } }
    }

    fun begin(id: String, language: String) {
        check(!closed && state.readyFor(language) && activeSession == null) { "내장 번역 모델을 먼저 준비하세요" }
        synchronized(lock) { activeSession = id }
        publish(state.copy(completed = 0, skipped = 0, lastMs = null, lastQueueMs = null, peakQueueMs = 0, lastTotalMs = null, detail = if (language == MediaTranslationRoute.BILINGUAL) "내장 한영 통역 대기" else "한국어 번역 대기"))
    }

    /** Main thread. Bounded pending work; never publish an old lease. */
    fun submit(id: String, language: String, text: String, callback: (Result<String>) -> Unit): Boolean {
        require(language != MediaTranslationRoute.BILINGUAL)
        return enqueue(id, language, MediaTranslationRoute.steps(language), text, callback)
    }
    // The prepared route is the lease contract; direct media routes never leak into ambient use.
    private fun mediaRoute(language: String): String = if (state.language == "direct-$language") state.language else language
    fun submitMedia(id: String, language: String, text: String, callback: (Result<String>) -> Unit): Boolean {
        require(language in setOf("en", "ja", "zh"))
        val route = mediaRoute(language)
        return enqueue(id, route, MediaTranslationRoute.steps(route), text, callback, mediaBurst = true)
    }
    fun submitBilingual(id: String, fromKorean: Boolean, text: String, callback: (Result<String>) -> Unit): Boolean =
        enqueue(id, MediaTranslationRoute.BILINGUAL, listOf(if (fromKorean) "ko-en" else "en-ko"), text, callback)
    fun submitAuto(id: String, detected: String, text: String, callback: (Result<String>) -> Unit): Boolean =
        submitAuto(id, detected, text, false, callback)

    fun submitAuto(id: String, detected: String, text: String, mediaBurst: Boolean, callback: (Result<String>) -> Unit): Boolean {
        if (detected !in setOf("en", "ja", "zh")) return false
        val route = if (mediaBurst) mediaRoute(MediaTranslationRoute.AUTO) else MediaTranslationRoute.AUTO
        val steps = if (route.startsWith("direct-")) MediaTranslationRoute.steps(route) else MediaTranslationRoute.steps(detected)
        return enqueue(id, route, steps, text, callback, mediaBurst)
    }
    /** Best effort only: never queue a draft behind a final or another draft. A final can replace
     * an unstarted draft; an executing native call cannot be preempted safely. */
    fun submitAutoDraft(id: String, detected: String, text: String, callback: (Result<String>) -> Unit): Boolean =
        submitDraft(id, MediaTranslationRoute.AUTO, detected, text, callback)

    fun submitDraft(id: String, route: String, detected: String, text: String, callback: (Result<String>) -> Unit): Boolean {
        // Heavy autoregressive direct translation prioritizes finals until measured on device.
        if (state.language.startsWith("direct-")) return false
        if (detected !in setOf("en", "ja", "zh") || (route != MediaTranslationRoute.AUTO && route != detected) ||
            closed || activeSession != id || !state.readyFor(route) || !validInput(text)) return false
        synchronized(lock) {
            if (draining || pending.isNotEmpty()) return false
            pending.addLast(Job(id, MediaTranslationRoute.steps(detected), text, callback, draft = true))
            draining = true
        }
        worker.execute(::drain)
        return true
    }

    private fun enqueue(id: String, language: String, steps: List<String>, text: String, callback: (Result<String>) -> Unit,
                        mediaBurst: Boolean = false): Boolean {
        if (closed || activeSession != id || !state.readyFor(language) || !validInput(text)) return false
        val job = Job(id, steps, text, callback, mediaBurst = mediaBurst)
        var skipped = 0
        var schedule = false
        synchronized(lock) {
            // A not-yet-started draft is disposable. No artificial waiting or batching delay.
            if (pending.peekFirst()?.draft == true) pending.removeFirst()
            val limit = if (mediaBurst) 2 else 1
            while (pending.size >= limit) {
                if (!pending.removeFirst().draft) skipped++
            }
            pending.addLast(job)
            if (!draining) { draining = true; schedule = true }
        }
        if (skipped > 0) publish(state.copy(skipped = state.skipped + skipped, detail = "최신 문장 우선 번역"))
        if (schedule) worker.execute(::drain)
        return true
    }

    private fun drain() {
        while (true) {
            var expired = 0
            val job = synchronized(lock) {
                val now = SystemClock.elapsedRealtime()
                // Preserve brief bursts, but when newer work exists discard stale waiting finals.
                // Do not discard the last available final merely because it waited.
                while (pending.size > 1 && pending.peekFirst().mediaBurst &&
                    now - pending.peekFirst().queuedAt > MEDIA_WAIT_LIMIT_MS) {
                    pending.removeFirst(); expired++
                }
                val next = pending.pollFirst()
                if (next == null) draining = false
                next
            } ?: return
            if (closed || activeSession != job.id) continue
            if (expired > 0) {
                val count = expired
                main.post {
                    if (!closed && activeSession == job.id) publish(state.copy(skipped = state.skipped + count, detail = "오래된 대기 문장 생략"))
                }
            }
            val started = SystemClock.elapsedRealtime()
            val queueMs = (started - job.queuedAt).coerceAtLeast(0L)
            val result = runCatching {
                val cached = lastDraft?.takeIf { !job.draft && it.id == job.id && it.steps == job.steps && it.text == job.text }
                if (!job.draft) lastDraft = null
                if (cached != null) return@runCatching cached.value
                var value = job.text
                for (step in job.steps) {
                    if (closed || activeSession != job.id) throw java.util.concurrent.CancellationException()
                    if (!validInput(value)) throw InvalidTranslationInput()
                    value = if (step == "direct-ko") {
                        val direct = synchronized(lock) {
                            if (closed || activeSession != job.id) throw java.util.concurrent.CancellationException()
                            checkNotNull(directRuntime).also { it.resetCancellation() }
                        }
                        direct.translate("Korean", value)
                    } else checkNotNull(runtime).translate(step, value)
                }
                if (job.draft && value.isNotBlank()) lastDraft = DraftResult(job.id, job.steps, job.text, value)
                value
            }
            val failure = result.exceptionOrNull()
            val cancelled = failure is java.util.concurrent.CancellationException ||
                (failure is io.github.ngoroth.offlinetranslator.tencent.TencentNativeException &&
                    failure.code == "cancelled" && (closed || activeSession != job.id))
            val fatal = failure != null && !cancelled && failure !is InvalidTranslationInput
            val abandoned = if (fatal) {
                lastDraft = null
                runCatching { releaseRuntime() }
                // Notify each accepted final rather than silently erasing it on a native failure.
                synchronized(lock) { pending.toList().also { pending.clear() } }
            } else {
                if (failure != null) lastDraft = null
                emptyList()
            }
            val elapsed = SystemClock.elapsedRealtime() - started
            main.post {
                if (closed) return@post
                if (fatal && !state.preparing && state.phase == LocalMediaTranslationPhase.READY) {
                    publish(state.copy(phase = LocalMediaTranslationPhase.ERROR, detail = "내장 번역 오류 · 원문 표시 유지, 모델 다시 준비 필요"))
                }
                if (activeSession == job.id && !cancelled) {
                    if (result.isSuccess && !job.draft) publish(state.copy(completed = state.completed + 1, lastMs = elapsed,
                        lastQueueMs = queueMs, peakQueueMs = maxOf(state.peakQueueMs, queueMs), lastTotalMs = queueMs + elapsed, detail = if (state.language == MediaTranslationRoute.BILINGUAL) "기기 내장 한영 통역" else "기기 내장 한국어 번역"))
                    job.callback(result)
                }
                for (waiting in abandoned) {
                    if (activeSession == waiting.id && !waiting.draft)
                        waiting.callback(Result.failure(checkNotNull(failure)))
                }
            }
        }
    }

    fun end(id: String) {
        if (activeSession != id) return
        synchronized(lock) { activeSession = null; pending.clear(); directRuntime?.cancel() }
        worker.execute { lastDraft = null }
        if (state.phase == LocalMediaTranslationPhase.READY) publish(state.copy(detail = "내장 번역 엔진 준비됨"))
    }

    fun close() {
        synchronized(lock) {
            closed = true; cancelPrepare = true; activeSession = null
            pending.clear(); directRuntime?.cancel()
        }
        DirectMediaModel.cancelDownload()
        worker.execute { lastDraft = null; runCatching { releaseRuntime() } }
        worker.shutdown()
    }
    private companion object { const val MEDIA_WAIT_LIMIT_MS = 1500L }
    private fun releaseRuntime() {
        val old = runtime; runtime = null
        val direct = synchronized(lock) { directRuntime.also { directRuntime = null } }
        try { old?.close() } finally { direct?.close() }
    }
    private fun publish(value: LocalMediaTranslationState) { state = value; changed() }
    private fun preparationError(error: Throwable): String = when (error) {
        is io.github.ngoroth.offlinetranslator.tencent.TencentNativeException -> "Hy-MT3 번역 엔진 준비 실패 (" + error.code + ")"
        is io.github.ngoroth.offlinetranslator.mozilla.MozillaNativeException -> "내장 번역 엔진 준비 실패 (${error.code})"
        is OutOfMemoryError -> "번역 모델을 로딩할 메모리가 부족합니다"
        is java.io.IOException -> "내장 번역 모델 읽기 또는 저장 실패 · 설치 APK/저장공간 확인"
        else -> error.message?.takeIf { it.startsWith("번역") || it.startsWith("모델") } ?: "내장 번역 모델 준비 실패"
    }
}
