// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.os.Handler
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Korean ↔ English live interpretation on the phone. The glasses prompt page is only the window and
 * microphone: glasses PCM → Bailian ASR (ko,en hints, interim captions) → chat-completions translation.
 * Display: top line = latest speech (partial or final), bottom line = translation of the latest final
 * sentence ("…" while pending). Only the newest final is translated, so the glasses never fall behind.
 * All callbacks are funnelled onto [main]; nothing is stored or added to records.
 */
internal class LiveTranslator(
    private val context: android.content.Context,
    private val main: Handler,
    private val show: (source: String, target: String, final: Boolean) -> Unit,
    private val changed: () -> Unit,
    /** The translator gave up on its own (e.g. repeated ASR failures); the owner should close the window. */
    private val gaveUp: () -> Unit,
) {
    @Volatile var active = false; private set
    @Volatile var status = OFF; private set
    @Volatile var captionOnly = false; private set
    var offlineMode = false; private set
    @Volatile var mediaSessionId: String? = null; private set
    private var wakeWindow: KoreanWakeWindow? = null
    private var wakeAction: ((String) -> Unit)? = null
    private var keywordWakeOptions: KoreanWakeOptions? = null
    val wakeActive get() = active && wakeWindow != null
    // Speech configuration is assigned before opening the page; expose
    // metadata only, not credentials or mutable model settings.
    fun promptLanguages(answerLocale: String): Pair<String, String> {
        check(active)
        val source = NativeSpeechLanguage.source(config)
        return source to when {
            mediaSessionId != null && mediaTranslate -> "ko-KR"
            captionOnly -> source
            else -> answerLocale
        }
    }
    val offline = OfflineTranslation(main, changed)
    val mediaTranslation = MediaLocalTranslation(context, main, changed)
    private var conversationTranslationId: String? = null
    private var autoKoreanSession: String? = null
    val automaticKoreanCaptions get() = active && autoKoreanSession != null
    private var autoKoreanPartial = false
    private var autoDraftLanguage = ""
    private var autoDraftText = ""
    private var autoDraftSubmitted = ""
    private var autoDraftAt = 0L
    private var autoDraftShownFor = 0L
    private var mediaTranslate = false
    private var mediaLanguage = "en"
    private var mediaFinalSource = ""
    private var mediaFinalTarget = ""
    private var mediaRenderedSequence = 0L
    var mediaFinalCount = 0L; private set
    @Volatile private var firstMediaSignalAt = -1L
    private var firstMediaPartialMs: Long? = null
    private var firstMediaFinalMs: Long? = null
    private var firstMediaDisplayMs: Long? = null

    /** Main-thread snapshot. Times are relative to first accepted nonzero PCM, not true speech onset. */
    @Synchronized fun mediaTimingSummary(): String {
        if (mediaSessionId == null) return ""
        val work = asr?.timing()
        return "첫 비무음 PCM 기준 · ASR 중간=${firstMediaPartialMs ?: -1}ms 확정=${firstMediaFinalMs ?: -1}ms 표시요청=${firstMediaDisplayMs ?: -1}ms" +
            (work?.let { " · ASR 대기=${it.queuedSamples / 16}ms 최대=${it.peakQueuedSamples / 16}ms 처리=${it.processedSamples / 16}ms RTF×1000=${it.rtfPermille ?: -1}" } ?: "")
    }
    private fun mediaElapsed(): Long? = firstMediaSignalAt.takeIf { mediaSessionId != null && it >= 0 }?.let {
        (android.os.SystemClock.elapsedRealtime() - it).coerceAtLeast(0L)
    }
    private fun markMediaPartial() { if (firstMediaPartialMs == null) firstMediaPartialMs = mediaElapsed() }
    private fun markMediaFinal() { if (firstMediaFinalMs == null) firstMediaFinalMs = mediaElapsed() }
    private fun emit(source: String, target: String, final: Boolean) {
        if (target.isNotBlank() && target != "…" && firstMediaDisplayMs == null) firstMediaDisplayMs = mediaElapsed()
        show(source, target, final)
    }
    var diagnosticPartialSeen = false; private set
    var diagnosticFinalSeen = false; private set
    var diagnosticRoundStarted = false; private set
    val diagnosticFailures get() = failures

    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private val translations = Executors.newSingleThreadExecutor()
    private var config = JSONObject()
    @Volatile private var generation = 0
    val activityGeneration get() = generation
    @Volatile private var roundEpoch = 0
    private var asr: SpeechRound? = null
    private var resampler = ConversationAudio()
    @Volatile private var call: Call? = null
    // Main-thread display state.
    private val history = ArrayDeque<Pair<String, String>>()
    @Volatile private var latestFinal = 0L
    private var sourceFinal = false
    private var sourceLine = ""
    private var targetLine = ""
    private var failures = 0
    private var restartTask: Runnable? = null

    /** Throws with a user-facing message when ASR or the translation model is not configured. */
    fun validate(settings: JSONObject, local: Boolean = false, bundled: Boolean = false, requirePrepared: Boolean = true) {
        val speech = if (local || bundled) offlineSpeech(settings) else SpeechRounds.bilingual(context, settings)
        require(SpeechRounds.ready(context, speech)) { SpeechRounds.missing(speech) }
        if (bundled) {
            if (requirePrepared) require(mediaTranslation.state.readyFor(MediaTranslationRoute.BILINGUAL)) { "내장 한영 통역 엔진 준비 중" }
            return
        }
        if (local) { require(offline.readyFor(settings)) { "먼저 휴대폰 로컬 번역 모델 연결을 시험하세요" }; return }
        require(AiModelSelection.endpoint(settings) != null) { "모델 선택에서 온라인 번역에 사용할 AI 연결을 설정하세요" }
    }

    private fun offlineSpeech(settings: JSONObject): JSONObject {
        val copy = JSONObject().put("asrEngine", SpeechRounds.engine(settings)).put("asrLanguage", "ko,en")
        if (SpeechRounds.engine(copy) !in setOf("local", "nemotron")) {
            copy.put("asrEngine", if (LocalModels.nemotron.installed(context)) "nemotron" else "local")
        }
        return copy
    }

    fun captionConfig(settings: JSONObject): JSONObject {
        val speech = JSONObject().put("asrEngine", SpeechRounds.engine(settings))
            .put("asrLanguage", SpeechRounds.languageHints(settings))
        require(SpeechRounds.model(speech) != null) { "자막은 기기 내장 음성 인식 모델만 지원합니다. 음성 설정에서 로컬 모델을 선택하세요." }
        require(SpeechRounds.ready(context, speech)) { SpeechRounds.missing(speech) }
        return speech
    }

    /** Must be called on the main thread. No cloud fallback in caption mode. */
    fun start(settings: JSONObject, captions: Boolean = false, local: Boolean = false, bundled: Boolean = false) {
        val speech = if (captions) captionConfig(settings) else {
            validate(settings, local, bundled)
            if (local || bundled) offlineSpeech(settings) else JSONObject(SpeechRounds.bilingual(context, settings).toString()).put("asrLanguage", "ko,en")
        }
        startSpeech(speech, captions, local, bundledBilingual = bundled && !captions)
    }

    /** On-glasses captions use installed ASR. Translation uses the selected model. */
    fun startNativeSubtitle(settings: JSONObject, request: NativeSubtitleStart) {
        if (!request.captions) {
            // Use the already prepared built-in bilingual engine where possible;
            // otherwise preserve the previously configured online model route.
            val bundled = mediaTranslation.state.readyFor(MediaTranslationRoute.BILINGUAL) &&
                SpeechRounds.ready(context, offlineSpeech(settings))
            start(settings, bundled = bundled)
            return
        }
        val language = request.languageHint?.takeUnless { it == "auto" }
            ?: SpeechRounds.languageHints(settings)
        val preferred = JSONObject(settings.toString()).put("asrLanguage", language)
        val engine = SpeechRounds.engine(preferred)
        // The installed multilingual SenseVoice already supports these
        // classic caption languages. Never route them to the Korean-only
        // stream or the current Korean/English Nemotron configuration.
        if (language in setOf("zh", "ja")) {
            startSpeech(mediaCaptionConfig(language), captions = true, local = false)
            return
        }
        if (SpeechRounds.model(preferred) == null || !SpeechRounds.ready(context, preferred) || (engine == "stream" && language != "ko")) {
            preferred.put("asrEngine", when {
                language == "ko" && LocalModels.zipformer.installed(context) -> "stream"
                LocalModels.senseVoice.installed(context) -> "local"
                LocalModels.nemotron.installed(context) -> "nemotron"
                else -> "local"
            })
        }
        startSpeech(captionConfig(preferred), captions = true, local = false)
    }

    /** Reuse the installed ASR; never change the user's everyday ASR settings or fall back to cloud. */
    fun mediaCaptionConfig(language: String, koreanModel: KoreanMediaModel = KoreanMediaModel.DEFAULT, twoPass: Boolean = false): JSONObject {
        require(language in setOf("auto", "en", "ja", "zh", "ko"))
        require(koreanModel == KoreanMediaModel.DEFAULT || language == "ko")
        require(!twoPass || language == "auto")
        require(!twoPass || LocalModels.nemotron.installed(context)) { "고속 2단계 인식용 Nemotron 모델을 먼저 준비하세요" }
        val engine = koreanModel.engine ?: when {
            language == "ko" && LocalModels.zipformer.installed(context) -> "stream"
            language in setOf("ko", "en") && LocalModels.nemotron.installed(context) -> "nemotron"
            else -> "local" // SenseVoice supports English, Japanese, Chinese and Korean.
        }
        val speech = JSONObject().put("asrEngine", engine).put("asrLanguage", if (language == "auto") "" else language)
        require(SpeechRounds.ready(context, speech)) { SpeechRounds.missing(speech) }
        return speech.put("mediaTwoPass", twoPass)
    }
    fun startMediaCaption(id: String, options: MediaCaptionOptions) = startSpeech(mediaCaptionConfig(options.language, options.koreanModel, options.twoPass).put("mediaAdaptiveInterim", true).put("mediaRawPcm", !options.enhancePlayback), true, false, id,
        MediaTranslationRoute.required(options.language, options.translateToKorean), options.language,
        autoKorean = options.language == MediaTranslationRoute.AUTO && options.translateToKorean,
        mediaRoute = options.translationRoute)

    fun startAmbientKorean() = startSpeech(mediaCaptionConfig(MediaTranslationRoute.AUTO), true, false, autoKorean = true)

    private fun startSpeech(speech: JSONObject, captions: Boolean, local: Boolean, mediaId: String? = null,
                            translateMedia: Boolean = false, mediaSourceLanguage: String = "en",
                            wakeOptions: KoreanWakeOptions? = null, wakeCallback: ((String) -> Unit)? = null,
                            keywordWake: Boolean = false, bundledBilingual: Boolean = false, autoKorean: Boolean = false,
                            mediaRoute: String? = null) {
        stop()
        conversationTranslationId = if (bundledBilingual) java.util.UUID.randomUUID().toString() else null
        autoKoreanSession = if (autoKorean) mediaId ?: java.util.UUID.randomUUID().toString() else null
        autoKoreanPartial = false
        resetAutoDraft(); autoDraftAt = 0L; autoDraftShownFor = 0L
        mediaTranslate = translateMedia && !autoKorean
        mediaLanguage = mediaSourceLanguage
        mediaFinalSource = ""; mediaFinalTarget = ""; mediaRenderedSequence = 0
        if (mediaId != null) {
            mediaFinalCount = 0
            firstMediaSignalAt = -1L
            firstMediaPartialMs = null; firstMediaFinalMs = null; firstMediaDisplayMs = null
        }
        diagnosticPartialSeen = false; diagnosticFinalSeen = false; diagnosticRoundStarted = false
        synchronized(this) {
            mediaSessionId = mediaId
            captionOnly = captions
            offlineMode = local && !captions
            config = speech
            generation++
            active = true
            resampler = ConversationAudio()
        }
        history.clear(); latestFinal = 0; sourceLine = ""; targetLine = ""; sourceFinal = false; failures = 0
        autoKoreanSession?.let { mediaTranslation.begin(it, mediaRoute ?: MediaTranslationRoute.AUTO) }
        if (mediaTranslate) mediaTranslation.begin(checkNotNull(mediaId), mediaRoute ?: mediaLanguage)
        conversationTranslationId?.let { mediaTranslation.begin(it, MediaTranslationRoute.BILINGUAL) }
        if (wakeOptions != null) {
            wakeWindow = KoreanWakeWindow(android.os.SystemClock.elapsedRealtime(), wakeOptions)
            wakeAction = wakeCallback
            keywordWakeOptions = wakeOptions.takeIf { keywordWake }
        }
        status = listening()
        openASR()
        changed()
    }

    fun startWake(settings: JSONObject, keyword: Boolean = false, action: (String) -> Unit) {
        val korean = captionConfig(JSONObject(settings.toString()).put("asrLanguage", "ko"))
        val options = KoreanWakeOptions.from(settings.optString("wakePhrases"), settings.optString("wakeSeconds"), settings.optString("wakeFollowSeconds"))
        if (keyword) require(KoreanKeywordModels.model.installed(context)) { "경량 호출 모델을 먼저 내려받으세요" }
        startSpeech(korean, true, false, wakeOptions = options, wakeCallback = action, keywordWake = keyword)
        status = if (keyword) "경량 호출 모델 준비 중" else "한국어 호출 대기 · " + options.phrases.joinToString(" / ")
        emit("한국어 호출 대기", options.phrases.first() + ", 질문하세요", false)
        changed()
    }
    fun pollWake(now: Long) {
        if (wakeWindow?.expired(now) == true) { stop("한국어 호출 대기 종료"); gaveUp() }
    }

    /** Must be called on the main thread. [reason] stays visible as the status after stopping. */
    fun stop(reason: String? = null) {
        val wasActive: Boolean
        val oldMedia = mediaSessionId
        synchronized(this) {
            wasActive = active
            active = false
            mediaSessionId = null
            generation++; roundEpoch++
            asr?.cancel(); asr = null
        }
        restartTask?.let(main::removeCallbacks); restartTask = null
        call?.cancel()
        offline.cancel()
        autoKoreanSession?.let(mediaTranslation::end)
        autoKoreanSession = null
        autoKoreanPartial = false
        resetAutoDraft(); autoDraftAt = 0L; autoDraftShownFor = 0L
        if (oldMedia != null) mediaTranslation.end(oldMedia)
        conversationTranslationId?.let(mediaTranslation::end)
        conversationTranslationId = null
        mediaTranslate = false; mediaFinalSource = ""; mediaFinalTarget = ""; mediaRenderedSequence = 0
        wakeWindow = null; wakeAction = null; keywordWakeOptions = null
        history.clear(); sourceLine = ""; targetLine = ""
        if (wasActive || reason != null) { status = reason ?: if (captionOnly) "실시간 자막 꺼짐" else OFF; changed() }
    }

    /** Called on the audio worker with 48 kHz PCM from the glasses prompt page. */
    @Synchronized fun accept(left: ShortArray, right: ShortArray) {
        if (!active || mediaSessionId != null) return
        // Bidirectional: either speaker may be on either microphone, so feed one mixed stream.
        val mixed = if (right.size == left.size) ShortArray(left.size) { ((left[it].toInt() + right[it].toInt()) / 2).toShort() } else left
        val samples = resampler.convert(mixed)
        val target = asr ?: return
        // Stay live: drop audio rather than queueing behind a slow or reconnecting ASR socket.
        if (!target.canAcceptAudio()) return
        try { target.append(samples) } catch (error: Exception) {
            val token = generation; val epoch = roundEpoch
            main.post { asrEnded(token, epoch, error.message ?: "ASR 오디오 전송 실패") }
        }
    }

    /** Device-playback PCM is already mono 16 kHz; never run the glasses 48 kHz resampler. */
    @Synchronized fun acceptMedia(id: String, pcm: ShortArray, count: Int, nonzero: Boolean = false): Boolean {
        if (!active || mediaSessionId != id || count !in 1..pcm.size) return false
        val target = asr ?: return false
        if (!target.canAcceptAudio()) return false
        val first = nonzero && firstMediaSignalAt < 0
        if (first) firstMediaSignalAt = android.os.SystemClock.elapsedRealtime()
        return try { target.append(FloatArray(count) { pcm[it] / 32768f }); true }
        catch (error: Exception) {
            val token = generation; val epoch = roundEpoch
            if (first) firstMediaSignalAt = -1L
            main.post { asrEnded(token, epoch, error.message ?: "미디어 ASR 오디오 처리 실패") }
            false
        }
    }

    /** Must be called on the main thread (service onDestroy). */
    fun close() { stop(); mediaTranslation.close(); offline.close(); translations.shutdownNow(); http.dispatcher.executorService.shutdown() }

    private fun openASR() {
        if (!active) return
        val token = generation
        val epoch = ++roundEpoch
        try {
            val round = synchronized(this) {
                if (!active || token != generation) return
                resampler = ConversationAudio()
                val keyword = keywordWakeOptions
                val next = if (keyword != null) KoreanKeywordRound(context, config, keyword,
                    { text, _, _, _, _ -> main.post { if (epoch == roundEpoch) finished(token, text) } },
                    { message -> main.post { asrEnded(token, epoch, message) } },
                    { message -> main.post { if (epoch == roundEpoch && token == generation && wakeActive) { status = message; changed() } } })
                else SpeechRounds.create(context, config,
                    { text, _, _, _, _ -> main.post { if (epoch == roundEpoch) finished(token, text) } },
                    { message -> main.post { asrEnded(token, epoch, message) } },
                    { main.post { asrEnded(token, epoch, null) } },
                    { text -> main.post { if (epoch == roundEpoch) interim(token, text) } })
                if (next is LocalASR && autoKoreanSession != null) {
                    next.detectedSentence = { text, lang ->
                        main.post { if (epoch == roundEpoch) finished(token, text, lang) }; Unit
                    }
                    next.detectedInterim = { text, lang ->
                        main.post {
                            if (epoch == roundEpoch && token == generation && active && autoKoreanSession != null) {
                                if (text.isNotBlank()) markMediaPartial()
                                if (lang == "ko") {
                                    resetAutoDraft()
                                    diagnosticPartialSeen = true
                                    autoKoreanPartial = true
                                    heard()
                                    emit("한국어 자막", clip(text, TARGET_LIMIT), false)
                                } else if (mediaSessionId != null) {
                                    if (lang in setOf("en", "ja", "zh")) offerAutoDraft(token, epoch, text, lang)
                                    else resetAutoDraft()
                                }
                            }
                        }; Unit
                    }
                }
                asr = next
                next
            }
            round.start()
            diagnosticRoundStarted = true
            changed()
        } catch (error: Exception) { asrEnded(token, epoch, error.message ?: "ASR 시작 실패") }
    }

    private fun asrEnded(token: Int, epoch: Int, message: String?) {
        synchronized(this) {
            if (token != generation || epoch != roundEpoch || !active) return
            roundEpoch++ // Invalidate duplicate terminal and late transcript callbacks before cancel().
            resetAutoDraft()
            asr?.cancel(); asr = null
        }
        if (keywordWakeOptions != null) {
            stop(message ?: "경량 호출 종료"); gaveUp(); return
        }
        // A normal end (null) just reopens; errors back off and give up after repeated failures without speech.
        if (message != null) failures++
        if (failures >= MAX_FAILURES) {
            stop("ASR 연결 실패로 ${if (captionOnly) "자막" else "번역"}을 멈췄습니다: $message")
            gaveUp()
            return
        }
        status = if (message == null) "ASR 세션 종료, 다시 연결 중…" else "$message · 다시 연결 중 ($failures/$MAX_FAILURES)…"
        changed()
        restartTask?.let(main::removeCallbacks)
        restartTask = Runnable { restartTask = null; if (token == generation && active) openASR() }
            .also { main.postDelayed(it, 1_500L * maxOf(1, failures)) }
    }

    private fun heard() {
        if (failures != 0 || status != listening()) { failures = 0; status = listening(); changed() }
    }

    private fun listening() = when {
        wakeActive -> "한국어 호출 대기"
        autoKoreanSession != null -> if (mediaTranslation.state.phase == LocalMediaTranslationPhase.ERROR) "내장 번역 오류 · 한국어 원문 인식 유지" else "언어 자동 감지 · 한국어 자막"
        mediaTranslate && mediaTranslation.state.phase == LocalMediaTranslationPhase.ERROR -> "내장 번역 오류 · 원문 표시"
        mediaTranslate -> "휴대폰 재생음 · 내장 한국어 번역"
        mediaSessionId != null -> "휴대폰 재생음 · 로컬 원문 자막"
        captionOnly -> "듣는 중 · 로컬 자막"
        conversationTranslationId != null -> if (mediaTranslation.state.phase == LocalMediaTranslationPhase.ERROR) "내장 통역 오류 · 원문 표시" else "듣는 중 · 내장 한영 통역"
        offlineMode -> "듣는 중 · 오프라인 한영 번역"
        else -> LISTENING
    }
    private fun render() {
        if (mediaTranslate) {
            // Never pair a new ASR partial with an older translated sentence.
            when {
                mediaTranslation.state.phase == LocalMediaTranslationPhase.ERROR ->
                    emit("번역 오류 · 원문", clip(sourceLine, TARGET_LIMIT), sourceFinal)
                mediaFinalTarget.isNotBlank() -> emit(clip(mediaFinalSource, SOURCE_LIMIT), clip(mediaFinalTarget, TARGET_LIMIT), true)
                else -> emit("한국어 번역 대기", clip(sourceLine, TARGET_LIMIT), false)
            }
        } else if (captionOnly) emit(if (mediaSessionId != null) "미디어 원문 자막" else "실시간 자막", clip(sourceLine, TARGET_LIMIT), sourceFinal)
        else emit(clip(sourceLine, SOURCE_LIMIT), targetLine, sourceFinal && targetLine != "…")
    }

    /** SenseVoice already filters the configured language. The legacy
     * ko/en noise heuristic must not discard explicitly requested CJK captions. */
    private fun rejectSpeech(text: String): Boolean {
        if (mediaSessionId != null) return false
        if (captionOnly && !wakeActive && SpeechRounds.languageHints(config) in setOf("zh", "ja")) return false
        return misheard(text)
    }

    private fun interim(token: Int, text: String) {
        if (token != generation || !active || wakeActive || autoKoreanSession != null || rejectSpeech(text)) return
        if (text.isNotBlank()) markMediaPartial()
        diagnosticPartialSeen = true
        heard()
        sourceFinal = false
        sourceLine = text
        if (mediaTranslate) {
            offerAutoDraft(token, roundEpoch, text, mediaLanguage)
            // A displayed draft is newer than the last rendered final, even after its final is queued.
            // Do not restore an older translation or untranslated partial while that final is pending.
            if (autoDraftShownFor > mediaRenderedSequence && mediaTranslation.state.phase != LocalMediaTranslationPhase.ERROR) return
        }
        // Do not display an earlier final's translation beside a newer partial.
        if (!captionOnly && !mediaTranslate) targetLine = "…"
        render()
    }

    private fun resetAutoDraft() {
        autoDraftLanguage = ""; autoDraftText = ""; autoDraftSubmitted = ""
    }

    /** Use only a prefix agreed by successive hypotheses, never the provisional last word.
     * CJK drafts require a punctuation boundary to avoid cutting a word/phrase arbitrarily.
     * SenseVoice uses a rolling window: if the prefix shifts, start agreement again. */
    private fun offerAutoDraft(token: Int, epoch: Int, text: String, language: String) {
        val automatic = autoKoreanSession != null
        val id = autoKoreanSession ?: mediaSessionId?.takeIf { mediaTranslate } ?: return
        val route = if (automatic) MediaTranslationRoute.AUTO else mediaLanguage
        val current = text.trim()
        val previous = autoDraftText.takeIf { autoDraftLanguage == language }.orEmpty()
        if (autoDraftLanguage != language || !current.startsWith(autoDraftSubmitted)) autoDraftSubmitted = ""
        autoDraftLanguage = language
        autoDraftText = current
        val shared = previous.commonPrefixWith(current)
        // Do not cut an agreed prefix at decimal punctuation (3.14, 1,000) or at an
        // unconfirmed trailing punctuation mark. The following character must also agree.
        val boundary = shared.indices.lastOrNull { i ->
            val c = shared[i]
            if (language == "en" && c.isWhitespace()) true
            else if (c !in ".,!?;:，。！？；、" || i + 1 >= shared.length) false
            else !(c in ".,:，" && i > 0 && shared[i - 1].isDigit() && shared[i + 1].isDigit())
        } ?: -1
        if (boundary < 0) return
        val prefix = shared.take(boundary + 1).trim()
        if (prefix.length < (if (language == "en") 24 else 12) || prefix == autoDraftSubmitted) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - autoDraftAt < 1200L) return
        val utterance = latestFinal + 1
        if (mediaTranslation.submitDraft(id, route, language, prefix) { result ->
                val sameSession = if (automatic) autoKoreanSession == id else mediaTranslate && mediaSessionId == id && mediaLanguage == route
                if (!active || token != generation || epoch != roundEpoch || !sameSession ||
                    latestFinal + 1 != utterance || autoDraftLanguage != language ||
                    !autoDraftText.startsWith(prefix) || autoDraftSubmitted != prefix) return@submitDraft
                val translated = result.getOrNull()?.takeIf { it.isNotBlank() } ?: return@submitDraft
                autoDraftShownFor = utterance
                emit(if (automatic) "한국어 자막 · 임시" else clip(prefix, SOURCE_LIMIT), clip(translated, TARGET_LIMIT), false)
            }) {
            autoDraftSubmitted = prefix
            autoDraftAt = now
        }
    }

    private fun finished(token: Int, text: String, detectedLanguage: String? = null) {
        if (token != generation || !active) return
        if (mediaSessionId != null && text.isNotBlank()) { markMediaFinal(); mediaFinalCount++; changed() }
        if (keywordWakeOptions == null) heard()
        // Automatic captions use the actual SenseVoice language tag, not the legacy ko/en filter.
        val autoId = autoKoreanSession
        if (autoId != null) {
            if (text.isBlank()) return
            diagnosticFinalSeen = true
            autoKoreanPartial = false
            resetAutoDraft()
            val sequence = ++latestFinal
            val language = detectedLanguage.orEmpty()
            if (language == "ko" || (language.isBlank() && isKorean(text))) {
                mediaRenderedSequence = sequence
                emit("한국어 자막", clip(text, TARGET_LIMIT), true)
                changed()
                return
            }
            fun showOriginalFallback(label: String) {
                // Never overwrite a newer displayed partial/final with a late translation error.
                if (mediaSessionId == null || sequence <= mediaRenderedSequence ||
                    autoKoreanPartial || autoDraftShownFor > sequence) return
                mediaRenderedSequence = sequence
                emit(label, clip(text, TARGET_LIMIT), true)
            }
            if (language !in setOf("en", "ja", "zh")) {
                status = "지원하지 않는 원문 언어 · 한국어/영어/일본어/중국어 지원"
                showOriginalFallback("언어 미확인 · 원문")
                changed()
                return
            }
            val accepted = mediaTranslation.submitAuto(autoId, language, text, mediaSessionId != null) { result ->
                if (token != generation || !active || autoKoreanSession != autoId || sequence <= mediaRenderedSequence || autoKoreanPartial || autoDraftShownFor > sequence) return@submitAuto
                val translated = result.getOrNull()?.takeIf { it.isNotBlank() }
                if (translated != null) {
                    mediaRenderedSequence = sequence
                    emit("한국어 자막", clip(translated, TARGET_LIMIT), true)
                } else {
                    status = "한국어 번역 실패 · 내장 모델 확인"
                    showOriginalFallback("번역 실패 · 원문")
                }
                changed()
            }
            if (!accepted) {
                status = "한국어 번역 준비 실패 · 내장 모델 확인"
                showOriginalFallback("번역 대기 · 원문")
                changed()
            }
            return
        }
        // Preserve the ko/en noise filter except for explicit CJK captions.
        if (rejectSpeech(text)) return
        diagnosticFinalSeen = true
        wakeWindow?.let { window ->
            val question = window.accept(text, android.os.SystemClock.elapsedRealtime())
            if (question != null) {
                val action = wakeAction
                stop("한국어 호출 인식 완료")
                gaveUp()
                action?.invoke(question)
            }
            return
        }
        if (mediaTranslate) {
            val id = mediaSessionId ?: return
            if (text.isBlank()) return
            resetAutoDraft()
            val sequence = ++latestFinal
            sourceLine = text; sourceFinal = true
            fun showFixedResult(translated: String?) {
                if (sequence <= mediaRenderedSequence || autoDraftShownFor > sequence) return
                mediaRenderedSequence = sequence
                if (translated.isNullOrBlank()) {
                    mediaFinalSource = ""; mediaFinalTarget = ""
                    emit("번역 실패 · 원문", clip(text, TARGET_LIMIT), true)
                } else {
                    mediaFinalSource = text; mediaFinalTarget = translated
                    emit(clip(text, SOURCE_LIMIT), clip(translated, TARGET_LIMIT), true)
                }
                status = listening(); changed()
            }
            val accepted = mediaTranslation.submitMedia(id, mediaLanguage, text) { result ->
                if (token != generation || !active || mediaSessionId != id) return@submitMedia
                showFixedResult(result.getOrNull())
            }
            if (!accepted) showFixedResult(null)
            return
        }
        sourceFinal = true
        if (captionOnly) { sourceLine = text; render(); return }
        if (text.isBlank()) return
        val sequence = ++latestFinal
        val from = if (isKorean(text)) "Korean" else "English"
        val to = if (from == "Korean") "English" else "Korean"
        sourceLine = text; targetLine = "…"
        render()
        val localId = conversationTranslationId
        if (localId != null) {
            val accepted = mediaTranslation.submitBilingual(localId, isKorean(text), text) { result ->
                if (token != generation || !active || conversationTranslationId != localId || sequence != latestFinal) return@submitBilingual
                sourceLine = text
                targetLine = result.getOrNull()?.takeIf { it.isNotBlank() }?.let { clip(it, TARGET_LIMIT) } ?: "(내장 통역 실패)"
                status = listening(); render(); changed()
            }
            if (!accepted) { targetLine = "(내장 통역 실패)"; status = listening(); render(); changed() }
            return
        }
        if (offlineMode) {
            offline.translate(text, to) { result ->
                if (token != generation || !active || sequence != latestFinal) return@translate
                sourceLine = text
                result.fold({ translated -> targetLine = clip(translated, TARGET_LIMIT); render() },
                    { targetLine = "(로컬 번역 실패)"; render(); status = "로컬 번역 실패 · 모델 서버 확인"; changed() })
            }
            return
        }
        val context = history.toList()
        val snapshot = config
        translations.execute {
            // Skip sentences already superseded by a newer final: only the latest translation is ever shown.
            if (token != generation || sequence != latestFinal) return@execute
            val result = runCatching { translate(token, snapshot, text, from, to, context) }
            main.post {
                if (token != generation || !active) return@post
                result.fold({ translated ->
                    history.addLast(text to translated); while (history.size > 3) history.removeFirst()
                    if (sequence == latestFinal) { sourceFinal = true; sourceLine = text; targetLine = clip(translated, TARGET_LIMIT); status = listening(); render(); changed() }
                }, { error ->
                    if (sequence == latestFinal) {
                        sourceLine = text; targetLine = "(번역 실패)"; render()
                        status = "번역 실패: ${error.message ?: error.javaClass.simpleName}"
                        changed()
                    }
                })
            }
        }
    }

    private fun translate(token: Int, settings: JSONObject, text: String, from: String, to: String, context: List<Pair<String, String>>): String {
        val profile = checkNotNull(AiModelSelection.endpoint(settings)) { "선택 모델 연결 필요" }
        val previous = if (context.isEmpty()) "" else "\nRecent conversation for context only (do not translate it again):\n" +
            context.joinToString("\n") { (source, target) -> "- $source => $target" }
        val system = "You are a live interpreter between Korean and English shown on smart glasses. " +
            "Translate the user's utterance from $from to $to. Output only the translation in natural spoken $to, " +
            "with no quotes, notes, romanization or explanations. Keep names and numbers accurate.$previous"
        val messages = JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", text))
        val request = SelectedModelTransport.request(profile, messages)
        val current = http.newCall(request); call = current
        // stop() may have run between the generation check and assigning the call.
        if (token != generation) current.cancel()
        return current.execute().use { response ->
            SelectedModelTransport.read(response).text.trim('"').ifBlank { error("빈 번역 결과") }
        }
    }

    companion object {
        private const val OFF = "실시간 번역 꺼짐"
        private const val LISTENING = "듣는 중 · 한국어 ↔ 영어"
        private const val MAX_FAILURES = 5
        private const val SOURCE_LIMIT = 80
        private const val TARGET_LIMIT = 120
        fun clip(text: String, limit: Int): String { val value = text.trim(); return if (value.length <= limit) value else "…" + value.takeLast(limit - 1) }
        /** True when the text has no Hangul or Latin letters but does have CJK ideographs or kana. */
        fun misheard(text: String) = text.none { it in '가'..'힣' || it in 'a'..'z' || it in 'A'..'Z' } &&
            text.any { it in '一'..'鿿' || it in '㐀'..'䶿' || it in '぀'..'ヿ' }
        /** Hangul share of letters decides the direction; mixed or Latin-only utterances count as English. */
        fun isKorean(text: String): Boolean {
            val hangul = text.count { it in '가'..'힣' || it in 'ㄱ'..'ㆎ' }
            val latin = text.count { it in 'a'..'z' || it in 'A'..'Z' }
            return hangul > 0 && hangul * 2 >= latin
        }
    }
}
