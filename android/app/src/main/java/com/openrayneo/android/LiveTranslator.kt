// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.os.Handler
import android.os.SystemClock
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
 * One main-queue slot for a burst of display-only partials. Finals and
 * translation agreement evidence are ordered barriers, never conflated.
 * A barrier seals the preceding slot so later words cannot overtake it.
 * The poster must enqueue asynchronously (Android Handler on main).
 */
internal class MediaCaptionCallbackDispatch(
    private val post: (() -> Unit) -> Unit,
    private val nowNanos: () -> Long = System::nanoTime
) {
    private class Slot(var action: () -> Unit, var offeredAt: Long)
    private var pending: Slot? = null
    private var coalesced = 0L
    private var lastWaitMs = 0L
    private var peakWaitMs = 0L

    @Synchronized fun partial(action: () -> Unit) {
        val at = nowNanos()
        pending?.let { it.action = action; it.offeredAt = at; coalesced++; return }
        val slot = Slot(action, at)
        pending = slot
        post {
            val next = synchronized(this) {
                if (pending === slot) pending = null
                measure(slot.offeredAt)
                slot.action
            }
            next()
        }
    }

    @Synchronized fun ordered(action: () -> Unit) {
        pending = null
        val at = nowNanos()
        post {
            synchronized(this) { measure(at) }
            action()
        }
    }

    private fun measure(at: Long) {
        lastWaitMs = (nowNanos() - at).coerceAtLeast(0L) / 1_000_000L
        peakWaitMs = maxOf(peakWaitMs, lastWaitMs)
    }

    @Synchronized fun timing(): String =
        " · main 콜백 대기=${lastWaitMs}ms 최대=${peakWaitMs}ms 중간병합=$coalesced"
}

/**
 * Korean ↔ English live interpretation on the phone. The glasses prompt page is only the window and
 * microphone: glasses PCM → ASR round (on-device by default, or the Gemini transcription lane) →
 * translation through [TranslationPort].
 * Display: top line = latest speech (partial or final), bottom line = translation of the latest final
 * sentence ("…" while pending). Only the newest final is translated and the sentence still in flight
 * is cancelled, so the glasses never fall behind. All callbacks are funnelled onto [main]; nothing is
 * stored or added to records, and this is the real-time lane: no durable receipt is written.
 */
internal class LiveTranslator(
    private val context: android.content.Context,
    private val main: Handler,
    private val show: (source: String, target: String, final: Boolean, segment: NativeCaptionSegment?, speakerLabel: String?) -> Unit,
    private val changed: () -> Unit,
    /** The translator gave up on its own (e.g. repeated ASR failures); the owner should close the window. */
    private val gaveUp: () -> Unit,
) {
    @Volatile var active = false; private set
    @Volatile var status = OFF; private set
    @Volatile var captionOnly = false; private set
    var offlineMode = false; private set
    @Volatile var mediaSessionId: String? = null; private set
    private var automaticPlaybackId: String? = null
    private val automaticInput = AutomaticCaptionInput()

    /** Keep the existing local ASR and translation route; do not silently send
     * newly admitted playback to a cloud recognizer/translator or override the
     * explicit two-channel mode. */
    @Synchronized fun automaticPlaybackBlock(): String? = when {
        !active || mediaSessionId != null || wakeActive -> "자막 세션 미준비"
        SpeechRounds.model(config) == null -> "자동 재생음에는 기기 내장 음성 인식 필요"
        nativeChannelInput != null -> "채널 분리 사용 중 · 자동 입력에는 단일 채널 필요"
        !captionOnly && !offlineMode && conversationTranslationId == null && !nativeDual ->
            "자동 재생음에는 내장 또는 휴대폰 로컬 번역 필요"
        else -> null
    }

    @Synchronized fun canAttachAutomaticPlayback(): Boolean = automaticPlaybackBlock() == null

    // Fixed vocabulary only. Never log credentials or caption text.
    @Synchronized fun automaticPlaybackConfiguration(): String =
        "engine=${SpeechRounds.engine(config)} language=${SpeechEnginePolicy.hints(config).filter { it in setOf("ko", "en", "ja", "zh") }.joinToString(",").ifBlank { "auto-or-unknown" }} " +
            "caption=$captionOnly localTranslation=$offlineMode builtInPrepared=${conversationTranslationId != null || autoKoreanSession != null} " +
            "builtInRequested=${nativeDual || autoKoreanSession != null} separateChannels=${nativeChannelInput != null} " +
            "compatible=${automaticPlaybackBlock() == null}"

    private var lastCaptionEmissionAt: Long? = null
    /** Stock HUD has only text fields; send an explicitly marked interim status
     * once when quiet, never overwrite a recent transcript or an active pause. */
    fun showAutomaticInputNotice(detail: String): Boolean {
        if (!active || nativeAudioPaused || mediaSessionId != null || wakeActive ||
            lastCaptionEmissionAt?.let { SystemClock.elapsedRealtime() - it < 5_000 } == true) return false
        val line = "[상태] " + detail
        if (captionOnly) show("", line, false, null, null)
        else show(line, "", false, null, null)
        return true
    }

    @Synchronized fun attachAutomaticPlayback(id: String): Boolean {
        if (!canAttachAutomaticPlayback() || nativeAudioPaused || automaticPlaybackId != null) return false
        automaticInput.reset()
        automaticPlaybackId = id
        return true
    }

    @Synchronized fun detachAutomaticPlayback(id: String) {
        if (automaticPlaybackId != id) return
        automaticPlaybackId = null
        automaticInput.reset()
    }

    @Synchronized fun automaticPlaybackHint(playing: Boolean, route: CaptionOutputHint) { automaticInput.hint(playing, route) }

    /** Called by the playback worker. No new ASR round, HUD or translation
     * lease is created. Intentional source suppression is not a capture error. */
    @Synchronized fun acceptAutomaticPlayback(id: String, pcm: ShortArray, count: Int): Boolean {
        if (!active || nativeAudioPaused || automaticPlaybackId != id || count !in 1..pcm.size) return false
        val frames = automaticInput.admitPlayback(FloatArray(count) { pcm[it] / 32768f }, SystemClock.elapsedRealtime())
        if (frames.isEmpty()) return true
        val target = asr ?: return false
        if (!admitLiveInput(target)) return false
        return try {
            for (frame in frames) {
                target.append(frame)
                captionProgress?.admit(frame.size, SystemClock.elapsedRealtime())
            }
            true
        } catch (error: Exception) {
            val token = generation; val epoch = roundEpoch
            main.post { asrEnded(token, epoch, error.message ?: "통합 자막 오디오 처리 실패") }
            false
        }
    }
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
    private var nativeDual = false
    private var nativePreparing = false
    private var nativePendingFinal: Pair<Long, String>? = null
    // Only the opted-in segmented local bilingual route preserves multiple
    // independent finals. Legacy latest-wins routes remain unchanged.
    private var nativeSegmentedTranslation = false
    private val nativeTranslationFinals = linkedMapOf<NativeCaptionSegment, String>()
    private var autoKoreanSession: String? = null
    val automaticKoreanCaptions get() = active && autoKoreanSession != null
    // Highest tagged utterance seen in this automatic caption session.
    private var autoCurrentOrdinal = 0L
    private var autoDraftLanguage = ""
    private var autoDraftText = ""
    private var autoDraftSubmitted = ""
    private var autoDraftShownFor = 0L
    /** A revisable translation belongs to a single utterance and language revision. */
    private var autoDraftRevision = 0L
    private var autoDraftRendered = ""
    private var mediaTranslate = false
    private var mediaLanguage = "en"
    private var mediaFinalSource = ""
    private var mediaFinalTarget = ""
    private var mediaRenderedSequence = 0L
    var mediaFinalCount = 0L; private set
    /** A new playback attempt owns its final count from the moment it opens: an earlier
     * attempt's total must not be attributed to it before ASR is even opened. */
    fun resetMediaFinals() { mediaFinalCount = 0 }
    private var mediaCallbackDispatch: MediaCaptionCallbackDispatch? = null
    @Volatile private var firstMediaSignalAt = -1L
    private var firstMediaPartialMs: Long? = null
    private var firstMediaFinalMs: Long? = null
    private var firstMediaDisplayMs: Long? = null
    private var firstMediaTranslationMs: Long? = null

    /** Main-thread snapshot. Times are relative to first accepted nonzero PCM, not true speech onset. */
    @Synchronized fun mediaTimingSummary(): String {
        if (mediaSessionId == null) return ""
        val work = asr?.timing()
        val mt = mediaTranslation.state
        return "첫 비무음 PCM 기준 · engine=${SpeechRounds.engine(config)} Nemotron=${BuildConfig.ASR_NEMOTRON_VARIANT} ASR 중간=${firstMediaPartialMs ?: -1}ms 확정=${firstMediaFinalMs ?: -1}ms 번역출력=${firstMediaTranslationMs ?: -1}ms 표시요청=${firstMediaDisplayMs ?: -1}ms" +
            (if (mediaTranslate || autoKoreanSession != null) " · MT 대기=${mt.lastQueueMs ?: -1}ms 연산=${mt.lastMs ?: -1}ms 합계=${mt.lastTotalMs ?: -1}ms 생략=${mt.skipped}" else "") +
            (work?.let { " · ASR 대기=${it.queuedSamples / 16}ms 최대=${it.peakQueuedSamples / 16}ms 처리=${it.processedSamples / 16}ms PCM작업 RTF×1000=${it.rtfPermille ?: -1} 비동기ASR연산=${it.backgroundWorkNanos / 1_000_000}ms" + (it.previewModel?.let { model -> " · 한국어미리보기=$model" } ?: "") +
                (it.precisionFinal?.let { final -> " · 정밀ASR=$final" } ?: "") } ?: "") +
            (mediaCallbackDispatch?.timing() ?: "")
    }
    private fun mediaElapsed(): Long? = firstMediaSignalAt.takeIf { mediaSessionId != null && it >= 0 }?.let {
        (android.os.SystemClock.elapsedRealtime() - it).coerceAtLeast(0L)
    }
    private fun markMediaPartial() { if (firstMediaPartialMs == null) firstMediaPartialMs = mediaElapsed() }
    private fun markMediaFinal() { if (firstMediaFinalMs == null) firstMediaFinalMs = mediaElapsed() }
    private fun markMediaTranslation() { if (firstMediaTranslationMs == null) firstMediaTranslationMs = mediaElapsed() }
    private fun emit(source: String, target: String, final: Boolean, segment: NativeCaptionSegment? = null) {
        if (target.isNotBlank() && target != "…" && firstMediaDisplayMs == null) firstMediaDisplayMs = mediaElapsed()
        lastCaptionEmissionAt = SystemClock.elapsedRealtime()
        show(source, target, final, segment, segment?.let(nativeSpeakerLabels::get))
    }
    var diagnosticPartialSeen = false; private set
    var diagnosticFinalSeen = false; private set
    var diagnosticRoundStarted = false; private set
    val diagnosticFailures get() = failures
    private var diagnosticSessionStart = -1L
    private var diagnosticFirstPartialMs = -1L
    private var diagnosticFirstFinalMs = -1L
    private var diagnosticFirstTranslationMs = -1L
    private fun diagnosticElapsed() = if (diagnosticSessionStart >= 0)
        (android.os.SystemClock.elapsedRealtime() - diagnosticSessionStart).coerceAtLeast(0L) else -1L
    private fun markDiagnosticPartial() {
        diagnosticPartialSeen = true
        if (diagnosticFirstPartialMs < 0) diagnosticFirstPartialMs = diagnosticElapsed()
    }
    private fun markDiagnosticFinal() {
        diagnosticFinalSeen = true
        if (diagnosticFirstFinalMs < 0) diagnosticFirstFinalMs = diagnosticElapsed()
    }
    val diagnosticCaptionTiming: String
        get() = "engine=${SpeechRounds.engine(config)} nativeDual=$nativeDual splitChannels=${nativeChannelInput?.channelCount ?: 0} firstPartialMs=$diagnosticFirstPartialMs firstFinalMs=$diagnosticFirstFinalMs firstNativeTranslationMs=$diagnosticFirstTranslationMs basis=session-start"

    private val translations = Executors.newSingleThreadExecutor()
    /** The translation adapter behind the port; the provider request is built there, not here. */
    private val translation: TranslationPort = ChatTranslation()
    private var config = JSONObject()
    @Volatile private var generation = 0
    val activityGeneration get() = generation
    @Volatile private var roundEpoch = 0
    @Volatile private var nativeAudioPaused = false
    @Volatile private var nativePauseEpoch = 0L
    private var asr: SpeechRound? = null
    // Audio ingress and round replacement share this monitor. A local PCM
    // gap retires the exact recognizer instead of joining discontinuous speech.
    private var inputGapRound: SpeechRound? = null
    // Guarded by the same monitor as PCM admission and round retirement.
    private var captionProgress: LocalAsrProgressWatchdog? = null
    private var secondaryCaptionProgress: LocalAsrProgressWatchdog? = null
    private var resampler = ConversationAudio()
    @Volatile private var nativeChannelInput: NativeCaptionInput? = null
    private var secondaryASR: SpeechRound? = null
    private var nativeChannelFaultPosted = false
    // Main-thread display metadata, never added to the text sent for translation.
    private val nativeSegments = NativeCaptionSegments()
    private val nativeSpeakerLabels = linkedMapOf<NativeCaptionSegment, String>()
    private var nativeSpeakerAnalysis: NativeCaptionSpeakerAnalysis? = null
    private var nativeDisplaySegment: NativeCaptionSegment? = null
    private fun retireNativeLanes() {
        secondaryASR?.cancel(); secondaryASR = null
        secondaryCaptionProgress = null
        nativeChannelInput?.reset()
        nativeSegments.retireRound()
        nativeSpeakerLabels.clear()
        nativeSpeakerAnalysis?.retire()
        nativeTranslationFinals.clear()
        if (nativeSegmentedTranslation) conversationTranslationId?.let(mediaTranslation::discardPending)
        nativeChannelFaultPosted = false
    }
    // Main-thread display state.
    private val history = ArrayDeque<Pair<String, String>>()
    @Volatile private var latestFinal = 0L
    private var sourceFinal = false
    private var sourceLine = ""
    private var targetLine = ""
    private var failures = 0
    private var restartTask: Runnable? = null
    private var bilingualDeadlineTask: Runnable? = null
    private val bilingualDisplayGate = BilingualDisplayDeadlineGate()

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
        if (SpeechEnginePolicy.experimentalKorean(SpeechRounds.engine(copy))) {
            copy.put("asrEngine", SpeechEnginePolicy.NEMOTRON)
        } else if (SpeechRounds.engine(copy) !in setOf("local", "nemotron")) {
            copy.put("asrEngine", if (LocalModels.nemotron.installed(context)) "nemotron" else "local")
        }
        return copy
    }

    fun captionConfig(settings: JSONObject): JSONObject {
        val speech = JSONObject().put("asrEngine", SpeechRounds.engine(settings))
            .put("asrLanguage", SpeechRounds.languageHints(settings))
            // A remote engine reads its key from the same saved settings the user edited.
            .put("geminiKey", settings.optString("geminiKey"))
        // Captions run on the device or on the Gemini transcription lane. The old Chinese cloud
        // lane is no longer an ASR endpoint at all.
        val engine = SpeechRounds.engine(speech)
        require(SpeechRounds.model(speech) != null || engine == SpeechEnginePolicy.GEMINI) {
            "자막은 기기 내장 음성 인식 모델 또는 Gemini 실시간 전사를 지원합니다. 음성 설정에서 엔진을 선택하세요."
        }
        require(SpeechRounds.ready(context, speech)) { SpeechRounds.missing(speech) }
        return speech
    }

    /** Must be called on the main thread. No cloud fallback in caption mode. */
    fun start(settings: JSONObject, captions: Boolean = false, local: Boolean = false, bundled: Boolean = false,
              nativeChannels: Boolean = false, nativeSegmented: Boolean = false) {
        val speech = if (captions) captionConfig(settings) else {
            validate(settings, local, bundled)
            if (local || bundled) offlineSpeech(settings) else JSONObject(SpeechRounds.bilingual(context, settings).toString()).put("asrLanguage", "ko,en")
        }
        startSpeech(speech, captions, local, bundledBilingual = bundled && !captions, nativeChannels = nativeChannels,
            nativeSegmented = nativeSegmented && bundled && !captions)
    }

    private fun bundledBilingualReady(settings: JSONObject): Boolean =
        mediaTranslation.state.readyFor(MediaTranslationRoute.BILINGUAL) &&
            SpeechRounds.ready(context, offlineSpeech(settings))

    fun canUseNativeSegmentedTranslation(settings: JSONObject, request: NativeSubtitleStart): Boolean =
        request.localDualEngine != null || bundledBilingualReady(settings)

    /** On-glasses captions use installed ASR. Translation uses the selected model. */
    fun startNativeSubtitle(settings: JSONObject, request: NativeSubtitleStart) {
        if (request.automaticKorean) {
            startAmbientKorean(settings, prepareBundled = true)
            return
        }
        val separateChannels = settings.optBoolean("nativeSeparateChannels", false)
        request.localDualEngine?.let { engine ->
            val koreanStream = SpeechEnginePolicy.koreanOnly(engine)
            val speech = JSONObject().put("asrEngine", engine).put("asrLanguage", if (koreanStream) "ko" else "ko,en")
            require(SpeechRounds.ready(context, speech)) { SpeechRounds.missing(speech) }
            val ready = mediaTranslation.state.readyFor(MediaTranslationRoute.BILINGUAL)
            startSpeech(speech, captions = false, local = false, bundledBilingual = ready,
                nativeDualMode = true, nativeChannels = separateChannels, nativeSegmented = request.segmentedPresentation)
            if (!ready && active) {
                val token = generation
                nativePreparing = true
                try {
                    mediaTranslation.prepare(MediaTranslationRoute.BILINGUAL) {
                        if (token == generation && active && nativeDual) {
                            nativePreparing = false
                            if (mediaTranslation.state.readyFor(MediaTranslationRoute.BILINGUAL)) {
                                val id = java.util.UUID.randomUUID().toString()
                                mediaTranslation.begin(id, MediaTranslationRoute.BILINGUAL)
                                conversationTranslationId = id
                                if (nativeSegmentedTranslation) {
                                    nativeTranslationFinals.toList().forEach { (segment, text) ->
                                        submitNativeSegment(token, segment, text)
                                    }
                                }
                                nativePendingFinal?.let { (sequence, text) -> submitNativeDual(token, sequence, text) }
                            } else {
                                nativePendingFinal = null
                                nativeTranslationFinals.clear()
                            }
                            status = listening(); changed()
                        }
                    }
                } catch (_: Exception) {
                    nativePreparing = false
                    nativePendingFinal = null
                    nativeTranslationFinals.clear()
                    status = listening(); changed()
                }
            }
            return
        }
        if (!request.captions) {
            // Use the already prepared built-in bilingual engine where possible;
            // otherwise preserve the previously configured online model route.
            val bundled = bundledBilingualReady(settings)
            start(settings, bundled = bundled, nativeChannels = separateChannels, nativeSegmented = request.segmentedPresentation)
            return
        }
        val language = request.languageHint?.takeUnless { it == "auto" }
            ?: SpeechRounds.languageHints(settings)
        val preferred = JSONObject(settings.toString()).put("asrLanguage", language)
        val engine = SpeechRounds.engine(preferred)
        val available = SpeechRounds.availability(context, preferred)
        // Japanese and Chinese captions need a multilingual engine. The automatic choice is the
        // non-Chinese one (Gemini transcription lane, then Nemotron); SenseVoice is used only when
        // the user saved it explicitly, never as a silent default.
        if (language in setOf("zh", "ja")) {
            val chosen = if (engine == SpeechEnginePolicy.SENSEVOICE_LEGACY) engine
                else if (LocalModels.senseVoice.installed(context)) SpeechEnginePolicy.SENSEVOICE_LEGACY
                else SpeechEnginePolicy.captionEngine(language, available)
            startSpeech(mediaCaptionConfig(language, credentials = settings).put("asrEngine", chosen).put("asrLanguage", language),
                captions = true, local = false, nativeChannels = separateChannels)
            return
        }
        if (SpeechRounds.model(preferred) == null || !SpeechRounds.ready(context, preferred) ||
            (SpeechEnginePolicy.koreanOnly(engine) && language != "ko")) {
            preferred.put("asrEngine", when {
                language == "ko" && LocalModels.zipformer.installed(context) -> SpeechEnginePolicy.KOREAN_STREAM
                LocalModels.senseVoice.installed(context) -> SpeechEnginePolicy.SENSEVOICE_LEGACY
                LocalModels.nemotron.installed(context) -> SpeechEnginePolicy.NEMOTRON
                else -> SpeechEnginePolicy.captionEngine(language, available)
            })
        }
        startSpeech(captionConfig(preferred), captions = true, local = false, nativeChannels = separateChannels)
    }

    /** Reuse the installed ASR; never change the user's everyday ASR settings or fall back to cloud. */
    fun mediaCaptionConfig(language: String, koreanModel: KoreanMediaModel = KoreanMediaModel.DEFAULT,
                           twoPass: Boolean = false, credentials: JSONObject = JSONObject(),
                           translateToKorean: Boolean = false): JSONObject {
        require(language in setOf("auto", "en", "ja", "zh", "ko"))
        require(koreanModel == KoreanMediaModel.DEFAULT || language == "ko" || (language == "auto" && !twoPass))
        val requiresTags = SpeechEnginePolicy.requiresTaggedCaption(language, translateToKorean, twoPass,
            koreanModel != KoreanMediaModel.DEFAULT)
        if (requiresTags) require(LocalModels.senseVoice.installed(context)) {
            "자동 언어 감지·한국어 번역용 SenseVoice 모델을 먼저 준비하세요"
        }
        if (language == "auto" && koreanModel != KoreanMediaModel.DEFAULT) {
            require(LocalModels.koreanPreviewModels(koreanModel).first().installed(context)) { "선택한 한국어 스트리밍 모델을 먼저 준비하세요" }
        }
        require(!twoPass || language == "auto")
        require(!twoPass || LocalModels.nemotron.installed(context)) { "고속 2단계 인식용 Nemotron 모델을 먼저 준비하세요" }
        val engine = koreanModel.engine?.takeIf { language == "ko" } ?: when {
            requiresTags -> SpeechEnginePolicy.SENSEVOICE_LEGACY
            language == "ko" && LocalModels.zipformer.installed(context) -> SpeechEnginePolicy.KOREAN_STREAM
            language == "ko" && LocalModels.zipformer72.installed(context) -> SpeechEnginePolicy.KOREAN_STREAM_72
            language == "ko" && LocalModels.zipformer174.installed(context) -> SpeechEnginePolicy.KOREAN_STREAM_174
            // Fixed English has no need for SenseVoice language detection. Keep the automatic
            // route on the installed language-tagged engine (including optional two-pass).
            language == "en" && LocalModels.nemotron.installed(context) -> SpeechEnginePolicy.NEMOTRON
            LocalModels.senseVoice.installed(context) -> SpeechEnginePolicy.SENSEVOICE_LEGACY
            LocalModels.nemotron.installed(context) -> SpeechEnginePolicy.NEMOTRON
            else -> SpeechEnginePolicy.captionEngine(language, SpeechRounds.availability(context, credentials))
        }
        val speech = JSONObject().put("asrEngine", engine).put("asrLanguage", if (language == "auto") "" else language)
        if (engine == SpeechEnginePolicy.GEMINI) speech.put("geminiKey", credentials.optString("geminiKey"))
        require(SpeechRounds.ready(context, speech)) { SpeechRounds.missing(speech) }
        return speech.put("mediaTwoPass", twoPass).put("mediaKoreanPreview", koreanModel.name)
    }
    fun startMediaCaption(id: String, options: MediaCaptionOptions, credentials: JSONObject = JSONObject()) =
        startSpeech(mediaCaptionConfig(options.language, options.koreanModel, options.twoPass, credentials,
            translateToKorean = options.translateToKorean).put("mediaAdaptiveInterim", true).put("mediaRawPcm", !options.enhancePlayback)
            .put("mediaTranslationDrafts", MediaTranslationRoute.required(options.language, options.translateToKorean)), true, false, id,
        MediaTranslationRoute.required(options.language, options.translateToKorean), options.language,
        autoKorean = options.language == MediaTranslationRoute.AUTO && options.translateToKorean)

    fun startAmbientKorean(credentials: JSONObject = JSONObject(), prepareBundled: Boolean = false) =
        startSpeech(mediaCaptionConfig(MediaTranslationRoute.AUTO, credentials = credentials, translateToKorean = true)
            .put("ambientKoreanPreview", true)
            .put("mediaAdaptiveInterim", true)
            .put("mediaTranslationDrafts", true), true, false, autoKorean = true,
            prepareAutoKorean = prepareBundled)

    private fun startSpeech(speech: JSONObject, captions: Boolean, local: Boolean, mediaId: String? = null,
                            translateMedia: Boolean = false, mediaSourceLanguage: String = "en",
                            wakeOptions: KoreanWakeOptions? = null, wakeCallback: ((String) -> Unit)? = null,
                            keywordWake: Boolean = false, bundledBilingual: Boolean = false, autoKorean: Boolean = false,
                            nativeDualMode: Boolean = false, nativeChannels: Boolean = false,
                            nativeSegmented: Boolean = false, prepareAutoKorean: Boolean = false) {
        // Only LocalASR currently delivers authoritative detected-language callbacks.
        // Do not start an apparently active automatic translation that discards every
        // untagged interim and cannot route foreign-language finals.
        require(!autoKorean || SpeechRounds.engine(speech) == SpeechEnginePolicy.SENSEVOICE_LEGACY) {
            "자동 한국어 자막에 언어 판별 결과를 제공하는 SenseVoice 모델이 필요합니다"
        }
        stop()
        nativeDual = nativeDualMode
        nativeSegmentedTranslation = nativeSegmented
        conversationTranslationId = if (bundledBilingual) java.util.UUID.randomUUID().toString() else null
        autoKoreanSession = if (autoKorean) mediaId ?: java.util.UUID.randomUUID().toString() else null
        autoCurrentOrdinal = 0L
        resetAutoDraft(); autoDraftShownFor = 0L
        mediaTranslate = translateMedia && !autoKorean
        mediaLanguage = mediaSourceLanguage
        mediaFinalSource = ""; mediaFinalTarget = ""; mediaRenderedSequence = 0
        if (mediaId != null) {
            mediaFinalCount = 0
            firstMediaSignalAt = -1L
            firstMediaPartialMs = null; firstMediaFinalMs = null; firstMediaDisplayMs = null; firstMediaTranslationMs = null
        }
        diagnosticPartialSeen = false; diagnosticFinalSeen = false; diagnosticRoundStarted = false
        diagnosticSessionStart = android.os.SystemClock.elapsedRealtime()
        diagnosticFirstPartialMs = -1L; diagnosticFirstFinalMs = -1L; diagnosticFirstTranslationMs = -1L
        synchronized(this) {
            nativeAudioPaused = false
            mediaSessionId = mediaId
            captionOnly = captions
            offlineMode = local && !captions
            // Keep PCM/VAD moving during speculative local decoding in live
            // captions; wake and playback retain their own admission policies.
            config = JSONObject(speech.toString()).put("liveCaptionAsyncInterim",
                mediaId == null && wakeOptions == null && !keywordWake)
            // Separate streams reuse the installed local model. Never create an extra cloud ASR
            // or reinterpret a phone playback stream as glasses microphone channels.
            nativeChannelInput = if (nativeChannels && mediaId == null && SpeechRounds.model(speech) != null)
                NativeCaptionInput() else null
            nativeSegments.resetSession()
            nativeSpeakerLabels.clear()
            nativeDisplaySegment = null
            generation++
            resampler = ConversationAudio()
        }
        history.clear(); latestFinal = 0; sourceLine = ""; targetLine = ""; sourceFinal = false; failures = 0
        // The glasses START cannot wait for a cold bundled model load. Only its
        // automatic Korean route may start tagged local ASR with an unleased MT
        // engine; foreign finals use the existing original-text fallback until ready.
        val coldAutoKorean = autoKorean && prepareAutoKorean &&
            !mediaTranslation.state.readyFor(MediaTranslationRoute.AUTO)
        try {
            if (!coldAutoKorean) autoKoreanSession?.let { mediaTranslation.begin(it, MediaTranslationRoute.AUTO) }
            if (mediaTranslate) mediaTranslation.begin(checkNotNull(mediaId), mediaLanguage)
            conversationTranslationId?.let { mediaTranslation.begin(it, MediaTranslationRoute.BILINGUAL) }
        } catch (error: Exception) {
            stop(error.message ?: "자막·번역 시작 실패")
            throw error
        }
        synchronized(this) { active = true }
        if (wakeOptions != null) {
            wakeWindow = KoreanWakeWindow(android.os.SystemClock.elapsedRealtime(), wakeOptions)
            wakeAction = wakeCallback
            keywordWakeOptions = wakeOptions.takeIf { keywordWake }
        }
        status = if (coldAutoKorean) "내장 번역 준비 중 · 원문 우선" else listening()
        openASR()
        // A microphone subtitle/translation page must not open after a failed
        // initial ASR submission. active alone includes the recovery window.
        // Retire that attempt and its scheduled retry before the caller can
        // dispatch a HUD start. This is submission, not engine-ready evidence.
        if (mediaId == null && wakeOptions == null && !keywordWake &&
            (!active || !diagnosticRoundStarted)) {
            val reason = "자막·번역 ASR 시작 요청 실패"
            stop(reason)
            error(reason)
        }
        if (coldAutoKorean) prepareNativeAutoKorean()
        changed()
    }

    /** Reuse the existing local model worker; never restart ASR, HUD or peer SID.
     * Only the still-active initiating generation may acquire the eventual lease. */
    private fun prepareNativeAutoKorean() {
        val id = autoKoreanSession ?: return
        val token = generation
        nativePreparing = true
        try {
            mediaTranslation.prepare(MediaTranslationRoute.AUTO) {
                if (!active || generation != token || autoKoreanSession != id) return@prepare
                nativePreparing = false
                if (mediaTranslation.state.readyFor(MediaTranslationRoute.AUTO)) {
                    try {
                        mediaTranslation.begin(id, MediaTranslationRoute.AUTO)
                    } catch (error: Exception) {
                        stop(error.message ?: "자동 한국어 번역 시작 실패")
                        gaveUp()
                        return@prepare
                    }
                }
                status = listening(); changed()
            }
        } catch (_: Exception) {
            nativePreparing = false
            status = listening(); changed()
        }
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
    /** Existing service tick; healthy silence is not a stalled ASR worker. */
    fun poll(now: Long) {
        if (wakeWindow?.expired(now) == true) { stop("한국어 호출 대기 종료"); gaveUp(); return }
        val fault = synchronized(this) {
            if (!active || nativeAudioPaused) return
            val round = asr ?: return
            if (inputGapRound === round) return // an admitted input-gap error already owns recovery
            val progress = captionProgress ?: return
            val primaryFault = round.timing()?.let { progress.check(now, it) }
            val secondaryFault = if (primaryFault == null)
                secondaryASR?.timing()?.let { secondaryCaptionProgress?.check(now, it) }
            else null
            primaryFault ?: secondaryFault
        } ?: return
        // A blocked JNI owner cannot be interrupted safely. Do not queue
        // repeated new rounds behind it; end this explicit capture visibly.
        val reason = when (fault.name) {
            "INITIALIZATION" -> "기기 자막 ASR 초기화 완료 미확인"
            else -> "기기 자막 ASR 입력 처리 진행 없음"
        }
        stop(reason)
        gaveUp()
    }

    /** Must be called on the main thread. [reason] stays visible as the status after stopping. */
    fun stop(reason: String? = null) {
        val wasActive: Boolean
        val oldMedia = mediaSessionId
        lastCaptionEmissionAt = null
        synchronized(this) {
            wasActive = active
            active = false
            nativeAudioPaused = false
            mediaSessionId = null
            automaticPlaybackId = null
            automaticInput.reset()
            mediaCallbackDispatch = null
            generation++; roundEpoch++
            asr?.cancel(); asr = null
            retireNativeLanes(); nativeChannelInput = null
            inputGapRound = null; captionProgress = null
        }
        nativeDisplaySegment = null
        restartTask?.let(main::removeCallbacks); restartTask = null
        bilingualDisplayGate.cancel()
        bilingualDeadlineTask?.let(main::removeCallbacks); bilingualDeadlineTask = null
        translation.cancel()
        offline.cancel()
        autoKoreanSession?.let(mediaTranslation::end)
        autoKoreanSession = null
        autoCurrentOrdinal = 0L
        resetAutoDraft(); autoDraftShownFor = 0L
        if (oldMedia != null) mediaTranslation.end(oldMedia)
        conversationTranslationId?.let(mediaTranslation::end)
        conversationTranslationId = null
        if (nativePreparing) mediaTranslation.cancelPreparation()
        nativePreparing = false; nativeDual = false; nativePendingFinal = null
        nativeSegmentedTranslation = false
        mediaTranslate = false; mediaFinalSource = ""; mediaFinalTarget = ""; mediaRenderedSequence = 0
        wakeWindow = null; wakeAction = null; keywordWakeOptions = null
        history.clear(); sourceLine = ""; targetLine = ""
        if (wasActive || reason != null) { status = reason ?: if (captionOnly) "실시간 자막 꺼짐" else OFF; changed() }
    }

    /** Same admitted glasses-microphone subtitle SID, new ASR round on resume.
     * Reuse the configured engine, retire hypotheses and queued translation.
     * Phone playback and realtime hints do not use this entrypoint. */
    fun setNativeAudioPaused(paused: Boolean) {
        synchronized(this) {
            if (!active || mediaSessionId != null || nativeAudioPaused == paused) return
            nativeAudioPaused = paused
            automaticInput.reset()
            if (paused) {
                nativePauseEpoch++
                roundEpoch++
                latestFinal = maxOf(latestFinal, autoCurrentOrdinal) + 1
                asr?.cancel(); asr = null
                retireNativeLanes()
                inputGapRound = null; captionProgress = null
                mediaCallbackDispatch = null
            }
        }
        if (paused) {
            restartTask?.let(main::removeCallbacks); restartTask = null
            bilingualDisplayGate.cancel()
            bilingualDeadlineTask?.let(main::removeCallbacks); bilingualDeadlineTask = null
            translation.cancel()
            offline.cancel()
            conversationTranslationId?.let(mediaTranslation::discardPending)
            // Auto Korean uses a separate translation session on the same
            // microphone page. Pause retires its pending work too, without
            // releasing the prepared model or the accepted peer SID.
            autoKoreanSession?.let(mediaTranslation::discardPending)
            autoCurrentOrdinal = latestFinal
            autoDraftShownFor = 0L
            nativeDisplaySegment = null
            nativePendingFinal = null
            sourceFinal = false; sourceLine = ""; targetLine = ""
            resetAutoDraft()
            status = listening()
            changed()
        } else {
            failures = 0
            status = listening()
            openASR()
        }
    }

    // Must run under the same monitor as accept()/acceptMedia().
    // Do not resume a discontinuous local round when its queue drains.
    private fun admitLiveInput(target: SpeechRound): Boolean {
        if (inputGapRound === target) return false
        if (target.liveInputOverloaded()) {
            inputGapRound = target
            val token = generation
            val epoch = roundEpoch
            main.post { asrEnded(token, epoch, "기기 음성 인식 처리 지연 · 입력 누락으로 세션 재연결") }
            return false
        }
        return target.canAcceptAudio()
    }

    /** Called on the audio worker with 48 kHz PCM from the glasses prompt page. */
    @Synchronized fun accept(left: ShortArray, right: ShortArray) {
        if (!active || nativeAudioPaused || mediaSessionId != null) return
        val input = nativeChannelInput
        if (input != null) {
            val primary = asr ?: return
            if (nativeChannelFaultPosted) return
            val token = generation; val epoch = roundEpoch
            try {
                val lanes = input.convert(left, right)
                if (lanes.size == 2 && secondaryASR == null) {
                    val second = SpeechRounds.create(context, config,
                        { text, begin, end, finalId, _ -> main.post {
                            if (epoch == roundEpoch) finished(token, text, lane = 2, finalId = finalId,
                                beginMS = begin, endMS = end)
                        } },
                        { message -> main.post { asrEnded(token, epoch, "채널 2: $message") } },
                        { main.post { asrEnded(token, epoch, null) } },
                        { text -> main.post { if (epoch == roundEpoch) interim(token, text, lane = 2) } })
                    secondaryASR = second
                    secondaryCaptionProgress = if (captionProgress != null)
                        LocalAsrProgressWatchdog(android.os.SystemClock.elapsedRealtime()) else null
                    second.start()
                }
                val second = secondaryASR
                check(primary.canAcceptAudio() && (second == null || second.canAcceptAudio())) {
                    "채널별 인식 대기열이 가득 찼습니다"
                }
                val now = android.os.SystemClock.elapsedRealtime()
                primary.append(lanes[0])
                captionProgress?.admit(lanes[0].size, now)
                if (lanes.size == 2) {
                    checkNotNull(second).append(lanes[1])
                    secondaryCaptionProgress?.admit(lanes[1].size, now)
                }
            } catch (error: Exception) {
                nativeChannelFaultPosted = true
                main.post { asrEnded(token, epoch, error.message ?: "채널별 음성 입력 실패") }
            }
            return
        }
        // Legacy mode remains one mixed stream; separated mode never averages the inputs.
        val mixed = if (right.size == left.size) ShortArray(left.size) { ((left[it].toInt() + right[it].toInt()) / 2).toShort() } else left
        val samples = resampler.convert(mixed)
        val frames = if (automaticPlaybackId != null) automaticInput.admitAmbient(samples, SystemClock.elapsedRealtime()) else listOf(samples)
        if (frames.isEmpty()) return
        val target = asr ?: return
        // Stay live: the remote round admits only a bounded, current-session
        // startup buffer and fails explicitly on overflow; local ASR may refuse.
        if (!admitLiveInput(target)) return
        try {
            for (frame in frames) {
                target.append(frame)
                captionProgress?.admit(frame.size, android.os.SystemClock.elapsedRealtime())
            }
        } catch (error: Exception) {
            val token = generation; val epoch = roundEpoch
            main.post { asrEnded(token, epoch, error.message ?: "ASR 오디오 전송 실패") }
        }
    }

    /** Device-playback PCM is already mono 16 kHz; never run the glasses 48 kHz resampler. */
    @Synchronized fun acceptMedia(id: String, pcm: ShortArray, count: Int, nonzero: Boolean = false): Boolean {
        if (!active || mediaSessionId != id || count !in 1..pcm.size) return false
        val target = asr ?: return false
        if (!admitLiveInput(target)) return false
        val first = nonzero && firstMediaSignalAt < 0
        if (first) firstMediaSignalAt = android.os.SystemClock.elapsedRealtime()
        return try {
            target.append(FloatArray(count) { pcm[it] / 32768f })
            captionProgress?.admit(count, android.os.SystemClock.elapsedRealtime())
            true
        }
        catch (error: Exception) {
            val token = generation; val epoch = roundEpoch
            if (first) firstMediaSignalAt = -1L
            main.post { asrEnded(token, epoch, error.message ?: "미디어 ASR 오디오 처리 실패") }
            false
        }
    }

    /** Must be called on the main thread (service onDestroy). */
    fun close() {
        stop(); nativeSpeakerAnalysis?.close(); nativeSpeakerAnalysis = null
        mediaTranslation.close(); offline.close(); translations.shutdownNow(); translation.cancel()
    }

    private fun openASR() {
        if (!active || nativeAudioPaused) return
        val token = generation
        val epoch = ++roundEpoch
        try {
            val round = synchronized(this) {
                if (!active || nativeAudioPaused || token != generation) return
                resampler = ConversationAudio()
                nativeChannelInput?.reset()
                nativeChannelFaultPosted = false
                val primaryLane = if (nativeChannelInput != null) 1 else 0
                // Reuse the main caption mailbox for single-lane display-only
                // partials. Separate native lanes retain ordered callbacks: a
                // partial from one speaker must not replace another lane's work.
                val callbackDispatch = MediaCaptionCallbackDispatch({ action -> main.post { action() } })
                mediaCallbackDispatch = callbackDispatch
                val plainCaption = nativeChannelInput == null && captionOnly &&
                    !wakeActive && !mediaTranslate && autoKoreanSession == null
                fun deliver(partial: Boolean = false, action: () -> Unit) {
                    if (partial) callbackDispatch.partial(action)
                    else callbackDispatch.ordered(action)
                }
                val keyword = keywordWakeOptions
                val next = if (keyword != null) KoreanKeywordRound(context, config, keyword,
                    { text, _, _, _, _ -> main.post { if (epoch == roundEpoch) finished(token, text) } },
                    { message -> main.post { asrEnded(token, epoch, message) } },
                    { message -> main.post { if (epoch == roundEpoch && token == generation && wakeActive) { status = message; changed() } } })
                else SpeechRounds.create(context, config,
                    { text, begin, end, finalId, _ -> deliver {
                        if (epoch == roundEpoch) finished(token, text, lane = primaryLane, finalId = finalId,
                            beginMS = begin, endMS = end)
                    } },
                    { message -> deliver { asrEnded(token, epoch, message) } },
                    { deliver { asrEnded(token, epoch, null) } },
                    { text -> deliver(partial = plainCaption) { if (epoch == roundEpoch) interim(token, text, lane = primaryLane) } })
                if (autoKoreanSession != null) {
                    val ordinalBase = maxOf(latestFinal, autoCurrentOrdinal)
                    val bound = next.bindCaptionResults(final = { text, lang, ordinal ->
                        deliver { if (epoch == roundEpoch) finished(token, text, lang, autoOrdinal = ordinalBase + ordinal) }
                    }, partial = { text, lang, ordinal ->
                        val utterance = ordinalBase + ordinal
                        deliver(partial = lang == "ko" || lang.isBlank()) {
                            if (epoch == roundEpoch && token == generation && active && autoKoreanSession != null &&
                                text.isNotBlank() && utterance > latestFinal && utterance >= autoCurrentOrdinal) {
                                if (utterance > autoCurrentOrdinal) {
                                    autoCurrentOrdinal = utterance
                                    resetAutoDraft()
                                }
                                markMediaPartial()
                                if (lang == "ko") {
                                    resetAutoDraft()
                                    markDiagnosticPartial()
                                    heard()
                                    // A recognized next utterance is not necessarily visible.
                                    autoDraftShownFor = utterance
                                    emit("한국어 자막", clip(text, TARGET_LIMIT), false)
                                } else if (lang.isBlank()) {
                                    // Genuine multilingual stream text, not a guessed
                                    // Korean translation. Never invent a language route.
                                    resetAutoDraft()
                                    markDiagnosticPartial()
                                    heard()
                                    autoDraftShownFor = utterance
                                    emit("언어 확인 중 · 원문", clip(text, TARGET_LIMIT), false)
                                } else {
                                    if (lang in setOf("en", "ja", "zh")) offerAutoDraft(token, epoch, text, lang, utterance)
                                    else resetAutoDraft()
                                }
                            }
                        }
                    })
                    check(bound) { "자동 자막 엔진에 언어·발화 순번 계약이 없습니다" }
                }
                inputGapRound = null
                // Only display-only local captions; the existing cloud and
                // wake paths retain their own lifecycle and timeout policies.
                captionProgress = if (captionOnly && !wakeActive && keyword == null &&
                    SpeechRounds.model(config) != null)
                    LocalAsrProgressWatchdog(android.os.SystemClock.elapsedRealtime()) else null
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
            if (token != generation || epoch != roundEpoch || !active || nativeAudioPaused) return
            roundEpoch++ // Invalidate duplicate terminal and late transcript callbacks before cancel().
            if (autoKoreanSession != null || mediaTranslate) {
                // A displayed unfinished sentence belongs to the retired ASR round.
                // Do not let the next round reuse its utterance number, or an
                // ambient commitment can reject new speech as a rewrite. Keep
                // already completed finals eligible if no unfinished text was shown.
                val abandoned = if (autoKoreanSession != null) autoCurrentOrdinal.takeIf { it > latestFinal }
                    else CaptionDraftBoundary.abandonedOrdinal(latestFinal, autoDraftShownFor, false)
                abandoned?.let { retired ->
                    latestFinal = retired
                    mediaRenderedSequence = maxOf(mediaRenderedSequence, retired)
                    autoDraftShownFor = 0L
                    // Do not replay an older translated pair over the abandoned draft.
                    mediaFinalSource = ""; mediaFinalTarget = ""
                    // Every queued job belongs to this old round and is now
                    // below the rendered boundary. Retain the translation engine
                    // and session; an executing JNI call is not interrupted.
                    (autoKoreanSession ?: mediaSessionId)?.let(mediaTranslation::discardPending)
                }
            }
            resetAutoDraft()
            asr?.cancel(); asr = null
            retireNativeLanes()
            inputGapRound = null; captionProgress = null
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
        nativeAudioPaused -> "안경에서 일시정지 · 음성 인식 중지"
        wakeActive -> "한국어 호출 대기"
        autoKoreanSession != null -> when {
            nativePreparing -> "내장 번역 준비 중 · 원문 우선"
            !mediaTranslation.state.readyFor(MediaTranslationRoute.AUTO) -> "내장 번역 미준비 · 원문 표시"
            else -> "언어 자동 감지 · 한국어 자막"
        }
        mediaTranslate && mediaTranslation.state.phase == LocalMediaTranslationPhase.ERROR -> "내장 번역 오류 · 원문 표시"
        mediaTranslate -> "휴대폰 재생음 · 내장 한국어 번역"
        mediaSessionId != null -> "휴대폰 재생음 · 로컬 원문 자막"
        captionOnly -> "듣는 중 · 로컬 자막"
        nativeDual && conversationTranslationId == null -> if (nativePreparing) "한영 번역 모델 준비 중 · 원문 표시" else "한영 번역 준비 안 됨 · 원문 표시"
        conversationTranslationId != null -> if (mediaTranslation.state.phase == LocalMediaTranslationPhase.ERROR) "내장 통역 오류 · 원문 표시" else "듣는 중 · 내장 한영 통역"
        offlineMode -> "듣는 중 · 오프라인 한영 번역"
        else -> LISTENING
    }
    private fun displaySource(limit: Int): String {
        // Reserve space for the legacy HUD label, but keep the transcript raw.
        val labelLength = nativeDisplaySegment?.let { "채널 ${it.channel} · ".length } ?: 0
        return clip(sourceLine, limit - labelLength)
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
        } else if (captionOnly) emit(if (mediaSessionId != null) "미디어 원문 자막" else "실시간 자막", displaySource(TARGET_LIMIT), sourceFinal, nativeDisplaySegment)
        else emit(displaySource(SOURCE_LIMIT), targetLine, sourceFinal && targetLine != "…", nativeDisplaySegment)
    }

    /** SenseVoice already filters the configured language. The legacy
     * ko/en noise heuristic must not discard explicitly requested CJK captions. */
    private fun rejectSpeech(text: String): Boolean {
        if (mediaSessionId != null) return false
        if (captionOnly && !wakeActive && SpeechRounds.languageHints(config) in setOf("zh", "ja")) return false
        return misheard(text)
    }

    private fun interim(token: Int, text: String, lane: Int = 0) {
        if (token != generation || !active || wakeActive || autoKoreanSession != null || rejectSpeech(text) ||
            (lane != 0 && text.isBlank())) return
        nativeDisplaySegment = if (nativeChannelInput?.channelCount == 2 && lane in 1..2)
            nativeSegments.partial(lane) else null
        if (text.isNotBlank()) markMediaPartial()
        markDiagnosticPartial()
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
        autoDraftRevision++
        autoDraftLanguage = ""; autoDraftText = ""; autoDraftSubmitted = ""; autoDraftRendered = ""
    }

    /** Translate the actual current hypothesis immediately. Agreement is not
     * a prerequisite for provisional output; final recognition stays authoritative. */
    private fun offerAutoDraft(token: Int, epoch: Int, text: String, language: String,
                               utterance: Long = latestFinal + 1L) {
        val automatic = autoKoreanSession != null
        val id = autoKoreanSession ?: mediaSessionId?.takeIf { mediaTranslate } ?: return
        val route = if (automatic) MediaTranslationRoute.AUTO else mediaLanguage
        val current = text.trim().replace(Regex("\\s+"), " ")
        if (autoDraftLanguage != language) resetAutoDraft()
        autoDraftLanguage = language
        autoDraftText = current
        if (current == autoDraftSubmitted || !CaptionText.readyMediaDraft(current, language)) return
        val revision = autoDraftRevision
        if (mediaTranslation.submitDraft(id, route, language, current, if (automatic) utterance else null) { result ->
                val sameSession = if (automatic) autoKoreanSession == id else mediaTranslate && mediaSessionId == id && mediaLanguage == route
                val ownsUtterance = if (automatic) autoCurrentOrdinal == utterance && latestFinal < utterance
                    else latestFinal + 1L == utterance
                if (!active || token != generation || epoch != roundEpoch || !sameSession ||
                    !ownsUtterance || autoDraftRevision != revision || autoDraftLanguage != language ||
                    !CaptionText.draftStillSupported(autoDraftText, current, language)) return@submitDraft
                val translated = result.getOrNull()?.trim()?.takeIf { it.isNotBlank() } ?: return@submitDraft
                // A supported earlier hypothesis may be the first readable translation.
                // Do not wait for the newest submission to complete, and never splice an
                // older target prefix onto a corrected source (including ambient input).
                autoDraftShownFor = utterance
                if (translated == autoDraftRendered) return@submitDraft
                autoDraftRendered = translated
                markMediaTranslation()
                emit(if (automatic) "한국어 자막 · 임시" else clip(current, SOURCE_LIMIT),
                    clip(translated, TARGET_LIMIT), false)
            }) {
            autoDraftSubmitted = current
        }
    }

    /** A completed translation belongs to its exact final utterance, not merely its ASR session.
     * An accepted partial starts a new display hypothesis even before latestFinal advances. */
    private fun ownsConversationFinal(token: Int, sequence: Long, text: String): Boolean =
        conversationFinalOwnsDisplay(active, generation, token, latestFinal, sequence, sourceFinal, sourceLine, text)

    private fun finished(token: Int, text: String, detectedLanguage: String? = null, lane: Int = 0,
                         finalId: String = "", beginMS: Long = 0L, endMS: Long = 0L,
                         autoOrdinal: Long? = null) {
        if (token != generation || !active || (lane != 0 && text.isBlank())) return
        if (mediaSessionId != null && text.isNotBlank()) { markMediaFinal(); mediaFinalCount++; changed() }
        if (keywordWakeOptions == null) heard()
        // Automatic captions use the actual SenseVoice language tag, not the legacy ko/en filter.
        val autoId = autoKoreanSession
        if (autoId != null) {
            if (text.isBlank()) return
            markDiagnosticFinal()
            val sequence = autoOrdinal ?: return
            if (sequence <= latestFinal) return
            latestFinal = sequence
            val language = detectedLanguage.orEmpty()
            val korean = language == "ko" || (language.isBlank() && isKorean(text))
            // Correct the still-visible prior Korean caption without disturbing
            // a newer untranslated hypothesis. Never target a historical slot.
            if (sequence < maxOf(mediaRenderedSequence, autoDraftShownFor)) return
            if (sequence >= autoCurrentOrdinal) {
                autoCurrentOrdinal = sequence
                resetAutoDraft()
            }
            if (korean) {
                mediaRenderedSequence = sequence
                emit("한국어 자막", clip(text, TARGET_LIMIT), true)
                changed()
                return
            }
            fun showOriginalFallback(label: String) {
                // Never overwrite a newer displayed partial/final with a late translation error.
                if (sequence <= mediaRenderedSequence || sequence < autoDraftShownFor) return
                mediaRenderedSequence = sequence
                emit(label, clip(text, TARGET_LIMIT), true)
            }
            if (language !in setOf("en", "ja", "zh")) {
                status = "지원하지 않는 원문 언어 · 한국어/영어/일본어/중국어 지원"
                showOriginalFallback("언어 미확인 · 원문")
                changed()
                return
            }
            val pauseEpoch = nativePauseEpoch
            val accepted = mediaTranslation.submitAuto(autoId, language, text, mediaSessionId != null, sequence) { result ->
                // The same autoKoreanSession survives peer pause/resume.
                // Session ID alone cannot authorize an old in-flight final.
                if (token != generation || !active || nativeAudioPaused || pauseEpoch != nativePauseEpoch ||
                    autoKoreanSession != autoId || sequence <= mediaRenderedSequence || sequence < autoDraftShownFor) return@submitAuto
                val translated = result.getOrNull()?.takeIf { it.isNotBlank() }
                if (translated != null) {
                    mediaRenderedSequence = sequence
                    markMediaTranslation()
                    emit("한국어 자막", clip(translated, TARGET_LIMIT), true)
                } else {
                    if (result.exceptionOrNull() is MediaCaptionWaitExpired) {
                        status = "한국어 번역 대기 초과 · 최신 자막 우선"
                        showOriginalFallback("번역 대기 초과 · 원문")
                    } else {
                        status = "한국어 번역 실패 · 내장 모델 확인"
                        showOriginalFallback("번역 실패 · 원문")
                    }
                }
                changed()
            }
            if (!accepted) {
                status = if (nativePreparing) "내장 번역 준비 중 · 원문 우선" else "한국어 번역 준비 실패 · 내장 모델 확인"
                showOriginalFallback(if (nativePreparing) "번역 준비 중 · 원문" else "번역 대기 · 원문")
                changed()
            }
            return
        }
        // Preserve the ko/en noise filter except for explicit CJK captions.
        if (rejectSpeech(text)) return
        markDiagnosticFinal()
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
                    markMediaTranslation()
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
        nativeDisplaySegment = if (nativeChannelInput?.channelCount == 2 && lane in 1..2) {
            nativeSegments.final(lane, finalId) ?: return
        } else null
        nativeDisplaySegment?.let { requestNativeSpeaker(token, it, beginMS, endMS) }
        if (captionOnly) { sourceFinal = true; sourceLine = text; render(); return }
        if (text.isBlank()) return
        sourceFinal = true
        val sequence = ++latestFinal
        val segment = nativeDisplaySegment
        if (nativeSegmentedTranslation && segment != null) {
            sourceLine = text; targetLine = "…"
            render() // ASR final is still a wire partial until translation completes.
            if (nativeTranslationFinals.size >= 4) {
                status = "다화자 번역 대기 한도 초과 · 원문만 표시"; changed()
                return
            }
            nativeTranslationFinals[segment] = text
            if (conversationTranslationId != null) submitNativeSegment(token, segment, text)
            else if (!nativePreparing) {
                nativeTranslationFinals.remove(segment)
                status = "내장 번역 준비 안 됨 · 원문 표시"; changed()
            }
            return
        }
        val from = if (isKorean(text)) "Korean" else "English"
        val to = if (from == "Korean") "English" else "Korean"
        sourceLine = text; targetLine = if (nativeDual) "" else "…"
        render()
        if (nativeDual) {
            submitNativeDual(token, sequence, text)
            return
        }
        val localId = conversationTranslationId
        if (localId != null) {
            submitBuiltInBilingual(token, sequence, text, localId, expectNativeDual = false)
            return
        }
        if (offlineMode) {
            offline.translate(text, to) { result ->
                if (!ownsConversationFinal(token, sequence, text)) return@translate
                sourceLine = text
                result.fold({ translated -> targetLine = clip(translated, TARGET_LIMIT); render() },
                    { targetLine = "(로컬 번역 실패)"; render(); status = "로컬 번역 실패 · 모델 서버 확인"; changed() })
            }
            return
        }
        val context = history.toList()
        val snapshot = config
        val pauseEpoch = nativePauseEpoch
        // A newer final supersedes the sentence still being translated: cancel it instead of
        // letting the glasses fall behind (blueprint §6.4 rule 2).
        translation.cancel()
        translations.execute {
            // Skip sentences already superseded by a newer final: only the latest translation is ever shown.
            if (token != generation || nativeAudioPaused || pauseEpoch != nativePauseEpoch || sequence != latestFinal) return@execute
            val profile = runCatching { checkNotNull(AiModelSelection.endpoint(snapshot)) { "선택 모델 연결 필요" } }
            val result = profile.mapCatching { chosen ->
                translation.translate(TranslationPort.Request(chosen, text, from, to, context))
            }
            main.post {
                if (token != generation || !active || nativeAudioPaused || pauseEpoch != nativePauseEpoch) return@post
                result.fold({ translated ->
                    history.addLast(text to translated); while (history.size > 3) history.removeFirst()
                    if (ownsConversationFinal(token, sequence, text)) { targetLine = clip(translated, TARGET_LIMIT); status = listening(); render(); changed() }
                }, { error ->
                    if (ownsConversationFinal(token, sequence, text)) {
                        targetLine = "(번역 실패)"; render()
                        status = "번역 실패: ${error.message ?: error.javaClass.simpleName}"
                        changed()
                    }
                })
            }
        }
    }

    /** ASR timestamps belong to the same resampled round. Never substitute
     * a recent window when the exact interval has been overwritten.
     * Final captions are not held back while classification runs. */
    private fun requestNativeSpeaker(token: Int, segment: NativeCaptionSegment, beginMS: Long, endMS: Long) {
        val epoch = roundEpoch
        val samples = synchronized(this) {
            nativeChannelInput?.speakerClip(segment.channel, beginMS, endMS)
        } ?: return
        val analyzer = nativeSpeakerAnalysis ?: NativeCaptionSpeakerAnalysis(context, main)
            .also { nativeSpeakerAnalysis = it }
        analyzer.classify(samples) { label ->
            if (!active || nativeAudioPaused || token != generation || epoch != roundEpoch || label == null) return@classify
            nativeSpeakerLabels[segment] = label
            while (nativeSpeakerLabels.size > 32) nativeSpeakerLabels.remove(nativeSpeakerLabels.keys.first())
            if (nativeDisplaySegment == segment && sourceFinal) {
                render()
                changed()
            }
        }
    }

    /** Segment-owned local translation. Unlike the legacy latest-wins path,
     * completing A after partial B updates A, never B's source/translation.
     * All accepted waiting work is bounded; an unavailable translation is
     * not a fabricated final. Session/round retirement clears the map. */
    private fun submitNativeSegment(token: Int, segment: NativeCaptionSegment, text: String) {
        if (nativeTranslationFinals[segment] != text) return
        val id = conversationTranslationId ?: return
        val accepted = mediaTranslation.submitSegmentBilingual(id, isKorean(text), text) { result ->
            if (!active || token != generation || nativeAudioPaused || conversationTranslationId != id ||
                nativeTranslationFinals[segment] != text) return@submitSegmentBilingual
            nativeTranslationFinals.remove(segment)
            val translated = result.getOrNull()?.takeIf { it.isNotBlank() }
            if (translated == null) {
                status = "내장 다화자 번역 실패 · 원문 표시"; changed()
                return@submitSegmentBilingual
            }
            val target = clip(translated, TARGET_LIMIT)
            if (diagnosticFirstTranslationMs < 0) diagnosticFirstTranslationMs = diagnosticElapsed()
            // Do not mutate the latest ASR hypothesis when finishing another lane.
            // Keep render state consistent if this is still the current utterance.
            if (nativeDisplaySegment == segment) targetLine = target
            emit(clip(text, SOURCE_LIMIT), target, true, segment)
            status = listening(); changed()
        }
        if (!accepted) {
            nativeTranslationFinals.remove(segment)
            status = "내장 다화자 번역 대기 실패 · 원문 표시"; changed()
        }
    }

    private fun ownsBilingualDisplay(token: Int, pauseEpoch: Long, sequence: Long, text: String,
                                     id: String, expectNativeDual: Boolean): Boolean =
        !nativeAudioPaused && pauseEpoch == nativePauseEpoch &&
            nativeDual == expectNativeDual && conversationTranslationId == id &&
            ownsConversationFinal(token, sequence, text)

    private fun showBilingualTimeout(expectNativeDual: Boolean) {
        if (!expectNativeDual) targetLine = "(내장 통역 지연)"
        status = if (expectNativeDual) "내장 한영 번역 지연 · 원문 표시" else listening()
        render(); changed()
    }

    /** Shared built-in bilingual submission with a 15 s display deadline across normal and nativeDual paths. */
    private fun submitBuiltInBilingual(token: Int, sequence: Long, text: String,
                                       id: String, expectNativeDual: Boolean) {
        val pauseEpoch = nativePauseEpoch
        val displayTicket = bilingualDisplayGate.arm(BILINGUAL_DISPLAY_DEADLINE_MS)
        bilingualDeadlineTask?.let(main::removeCallbacks)
        val deadlineTask = object : Runnable {
            override fun run() {
                if (bilingualDeadlineTask === this) bilingualDeadlineTask = null
                if (!bilingualDisplayGate.expire(displayTicket)) return
                if (!ownsBilingualDisplay(token, pauseEpoch, sequence, text, id, expectNativeDual)) return
                showBilingualTimeout(expectNativeDual)
            }
        }
        bilingualDeadlineTask = deadlineTask
        main.postDelayed(deadlineTask, BILINGUAL_DISPLAY_DEADLINE_MS)
        val accepted = mediaTranslation.submitBilingual(id, isKorean(text), text) { result ->
            if (!ownsBilingualDisplay(token, pauseEpoch, sequence, text, id, expectNativeDual)) return@submitBilingual
            if (!bilingualDisplayGate.complete(displayTicket)) {
                if (bilingualDisplayGate.expire(displayTicket)) {
                    if (bilingualDeadlineTask === deadlineTask) {
                        main.removeCallbacks(deadlineTask)
                        bilingualDeadlineTask = null
                    }
                    showBilingualTimeout(expectNativeDual)
                }
                return@submitBilingual
            }
            if (bilingualDeadlineTask === deadlineTask) {
                main.removeCallbacks(deadlineTask)
                bilingualDeadlineTask = null
            }
            sourceLine = text
            val translated = result.getOrNull()?.takeIf { it.isNotBlank() }?.let { clip(it, TARGET_LIMIT) }
            if (expectNativeDual) {
                targetLine = translated.orEmpty()
                if (targetLine.isNotBlank() && diagnosticFirstTranslationMs < 0) diagnosticFirstTranslationMs = diagnosticElapsed()
                status = if (targetLine.isBlank()) "내장 한영 번역 실패 · 원문 표시" else listening()
            } else {
                targetLine = translated ?: "(내장 통역 실패)"
                status = listening()
            }
            render(); changed()
        }
        if (!accepted) {
            bilingualDisplayGate.cancel(displayTicket)
            if (bilingualDeadlineTask === deadlineTask) {
                main.removeCallbacks(deadlineTask)
                bilingualDeadlineTask = null
            }
            if (!expectNativeDual) targetLine = "(내장 통역 실패)"
            status = if (expectNativeDual) "내장 한영 번역 대기 실패 · 원문 표시" else listening()
            if (!expectNativeDual) render()
            changed()
        }
    }

    /** Keep one final while loading. Do not replace a newer live hypothesis with an old translation. */
    private fun submitNativeDual(token: Int, sequence: Long, text: String) {
        if (!nativeDual || !ownsConversationFinal(token, sequence, text)) return
        val id = conversationTranslationId
        if (id == null) {
            nativePendingFinal = if (nativePreparing) sequence to text else null
            return
        }
        nativePendingFinal = null
        submitBuiltInBilingual(token, sequence, text, id, expectNativeDual = true)
    }

    companion object {
        private const val OFF = "실시간 번역 꺼짐"
        private const val LISTENING = "듣는 중 · 한국어 ↔ 영어"
        private const val MAX_FAILURES = 5
        private const val SOURCE_LIMIT = 80
        private const val TARGET_LIMIT = 120
        internal const val BILINGUAL_DISPLAY_DEADLINE_MS = 15_000L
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

/** Pure display-ownership contract shared by online, offline and native bilingual finals. */
internal fun conversationFinalOwnsDisplay(active: Boolean, generation: Int, token: Int,
                                          latestFinal: Long, sequence: Long, sourceFinal: Boolean,
                                          sourceLine: String, text: String): Boolean =
    active && generation == token && latestFinal == sequence && sourceFinal && sourceLine == text

/** Bounds built-in bilingual display waiting to 15 s across normal and nativeDual paths. */
internal class BilingualDisplayDeadlineGate(
    private val nowUptimeMs: () -> Long = { SystemClock.uptimeMillis() }
) {
    private var ticket = 0L
    private var expiredTicket = 0L
    private var deadlineAtMs = 0L

    fun arm(timeoutMs: Long = LiveTranslator.BILINGUAL_DISPLAY_DEADLINE_MS): Long {
        ticket++
        expiredTicket = 0L
        deadlineAtMs = nowUptimeMs() + timeoutMs
        return ticket
    }

    fun expire(armedTicket: Long): Boolean {
        if (armedTicket <= 0L || armedTicket != ticket || expiredTicket == armedTicket) return false
        expiredTicket = armedTicket
        return true
    }

    fun complete(armedTicket: Long): Boolean {
        if (armedTicket <= 0L || armedTicket != ticket || expiredTicket == armedTicket) return false
        if (nowUptimeMs() >= deadlineAtMs) return false
        ticket++
        return true
    }

    fun cancel(armedTicket: Long? = null) {
        if (armedTicket != null && armedTicket != ticket) return
        ticket++
        expiredTicket = 0L
        deadlineAtMs = 0L
    }
}

/** Actual decoder PCM shape owns the lane count; no inferred wearer identity.
 * Separate filter histories reuse the recording engine's resampler. A shape
 * change ends the round instead of silently relabelling or mixing speech. */
internal class NativeCaptionInput {
    @Volatile var channelCount = 0; private set
    private var filters = List(2) { ConversationAudio() }
    private var speakerAudio: List<NativeCaptionAudioWindow>? = null
    fun reset() {
        channelCount = 0
        filters = List(2) { ConversationAudio() }
        speakerAudio = null
    }
    fun convert(left: ShortArray, right: ShortArray): List<FloatArray> {
        require(left.isNotEmpty() && (right.isEmpty() || right.size == left.size)) { "안경 PCM 채널 길이 불일치" }
        val count = if (right.isEmpty()) 1 else 2
        check(channelCount == 0 || channelCount == count) { "안경 음성 채널 수 변경 · 인식 라운드 재시작" }
        channelCount = count
        if (count == 1) return listOf(filters[0].convert(left))
        val lanes = listOf(filters[0].convert(left), filters[1].convert(right))
        val windows = speakerAudio ?: List(2) { NativeCaptionAudioWindow() }.also { speakerAudio = it }
        lanes.forEachIndexed { index, samples -> windows[index].append(samples) }
        return lanes
    }

    fun speakerClip(channel: Int, beginMS: Long, endMS: Long): FloatArray? =
        speakerAudio?.getOrNull(channel - 1)?.clip(beginMS, endMS)
}

/** Bounded volatile PCM, indexed by the exact 16 kHz ASR sample clock. */
internal class NativeCaptionAudioWindow {
    private val samples = FloatArray(20 * 16000)
    private var through = 0L
    fun append(pcm: FloatArray) {
        var first = 0
        while (first < pcm.size) {
            val index = (through % samples.size).toInt()
            val count = minOf(pcm.size - first, samples.size - index)
            pcm.copyInto(samples, index, first, first + count)
            first += count; through += count
        }
    }
    fun clip(beginMS: Long, endMS: Long): FloatArray? {
        if (beginMS < 0 || endMS <= beginMS || endMS - beginMS !in 800L..15000L ||
            endMS > through / 16) return null
        val first = beginMS * 16
        val last = endMS * 16
        if (first < maxOf(0L, through - samples.size)) return null
        val length = (last - first).toInt()
        val result = FloatArray(length)
        val index = (first % samples.size).toInt()
        val prefix = minOf(length, samples.size - index)
        samples.copyInto(result, 0, index, index + prefix)
        if (prefix < length) samples.copyInto(result, prefix, 0, length - prefix)
        return result
    }
}

/** Per-lane hypothesis identity. ASR's opaque task:index identifies a final,
 * not its text. Interleaved channels must not share the current hypothesis.
 * IDs increase across ASR recovery/pause within the same phone session. */
internal class NativeCaptionSegments {
    private var next = 0L
    private val open = arrayOfNulls<NativeCaptionSegment>(2)
    private val completed = linkedSetOf<Pair<Int, String>>()
    fun partial(channel: Int): NativeCaptionSegment {
        require(channel in 1..2)
        val index = channel - 1
        return open[index] ?: NativeCaptionSegment(++next, channel).also { open[index] = it }
    }
    fun final(channel: Int, asrId: String): NativeCaptionSegment? {
        require(channel in 1..2)
        if (asrId.isNotBlank()) {
            if (!completed.add(channel to asrId)) return null
            if (completed.size > 128) completed.remove(completed.first())
        }
        val segment = partial(channel)
        open[channel - 1] = null
        return segment
    }
    fun retireRound() {
        open.fill(null)
        completed.clear()
    }
    fun resetSession() { retireRound(); next = 0 }
}
