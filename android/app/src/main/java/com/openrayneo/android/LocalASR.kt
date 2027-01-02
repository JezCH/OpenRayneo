// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import android.os.Environment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.k2fsa.sherpa.onnx.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** One ASR round over 16 kHz mono PCM; timestamps are milliseconds from the first appended sample. */
internal interface SpeechRound : StreamingAsrPort {
    /** Native-only local VAD evidence; other engines retain the conservative hold. */
    fun nativeQuietEvidence(): NativeSpeechEndpoint.QuietEvidence? = null
    /** Optional tagged caption contract, bound before start(). An empty interim
     * language means real recognized text but no trusted language evidence yet.
     * Final language comes from the authoritative recognizer. */
    fun bindCaptionResults(final: (String, String, Long) -> Unit,
                           partial: (String, String, Long) -> Unit): Boolean = false
}

/** Content-free local inference measurements; queue excludes the currently executing chunk. */
internal data class AsrWorkTiming(val queuedSamples: Int, val peakQueuedSamples: Int,
                                  val processedSamples: Long, val workNanos: Long,
                                  val backgroundWorkNanos: Long = 0L, val previewModel: String? = null,
                                  val initialized: Boolean = false,
                                  val precisionFinal: String? = null) {
    val rtfPermille: Long? get() = if (processedSamples > 0) (workNanos.toDouble() * 16_000_000.0 / 1_000_000_000.0 / processedSamples).toLong() else null
}
internal class AsrWorkMeter(private val queued: AtomicInteger) {
    private val peak = AtomicInteger()
    @Volatile private var initialized = false
    fun prepared() { initialized = true }
    @Volatile private var done = AsrWorkTiming(0, 0, 0L, 0L)
    fun enqueued(samples: Int) {
        val size = queued.addAndGet(samples)
        peak.updateAndGet { maxOf(it, size) }
    }
    fun processed(samples: Int, startNanos: Long) {
        val old = done
        done = AsrWorkTiming(0, 0, old.processedSamples + samples, old.workNanos + (System.nanoTime() - startNanos).coerceAtLeast(0L))
    }
    fun snapshot(): AsrWorkTiming = done.copy(queuedSamples = queued.get(), peakQueuedSamples = peak.get(), initialized = initialized)
}

/** Monotonic observation of local worker progress, independent of text/VAD.
 * Silence can legitimately produce no text. Only outstanding work, unfinished
 * initialization or an explicitly requested terminal drain can time out here.
 * Does not assert the cause or interrupt a native inference call. */
internal class LocalAsrProgressWatchdog(private val openedAt: Long,
    private val initializationMs: Long = 30_000L, private val stallMs: Long = 20_000L,
    private val finalizationMs: Long = 30_000L) {
    enum class Fault { INITIALIZATION, PROCESSING, FINALIZATION }
    private var ready = false
    private var submitted = 0L
    private var processed = 0L
    private var lastProgress = openedAt
    private var finishAt: Long? = null
    fun beginFinish(now: Long) {
        if (finishAt == null) finishAt = now
    }
    fun admit(samples: Int, now: Long) {
        require(samples >= 0)
        if (submitted == processed && samples > 0) lastProgress = now
        submitted += samples
    }
    fun check(now: Long, timing: AsrWorkTiming): Fault? {
        if (!timing.initialized && !ready) {
            return if (now - openedAt >= initializationMs) Fault.INITIALIZATION else null
        }
        if (!ready) { ready = true; lastProgress = now }
        val done = timing.processedSamples.coerceIn(0L, submitted)
        if (done > processed) { processed = done; lastProgress = now }
        if (submitted <= processed) {
            // A live idle round is healthy, but after finish() the terminal
            // callback is outstanding even when all PCM has been consumed.
            // Start its budget no earlier than the last observed PCM progress.
            val finish = finishAt
            if (finish != null)
                return if (now - maxOf(finish, lastProgress) >= finalizationMs) Fault.FINALIZATION else null
            lastProgress = now
            return null
        }
        return if (now - lastProgress >= stallMs) Fault.PROCESSING else null
    }
}



/**
 * Chooses the ASR engine from config key "asrEngine": "stream" (Korean streaming zipformer, the
 * default), "nemotron" (multilingual streaming), "gemini" (Gemini 3.5 transcribe-live over
 * WebSocket) or "local" (SenseVoice, sentence by sentence).
 *
 * The automatic choices live in [SpeechEnginePolicy]: an unset configuration is on-device Korean and
 * never a Chinese engine. An explicitly saved on-device engine is preserved; the old Bailian cloud
 * id no longer reaches any network endpoint and resolves to the Korean on-device engine.
 */
internal object SpeechRounds {
    fun engine(config: JSONObject): String = SpeechEnginePolicy.engine(config.optString("asrEngine"))
    fun languageHints(config: JSONObject): String = if (config.has("asrLanguage")) config.optString("asrLanguage") else "ko"

    /** Registry ids of the on-device models that are ready right now. */
    fun installedIds(context: Context): Set<String> = buildSet {
        if (LocalModels.zipformer.installed(context)) add("zipformer-ko")
        if (LocalModels.zipformer72.installed(context)) add("zipformer-ko-72m")
        if (LocalModels.zipformer174.installed(context)) add("zipformer-ko-174m")
        if (LocalModels.nemotron.installed(context)) add("nemotron-multilingual")
        if (LocalModels.senseVoice.installed(context)) add("sensevoice")
    }

    fun availability(context: Context, config: JSONObject) = SpeechEnginePolicy.Availability(
        installedIds(context), geminiKey = config.optString("geminiKey").isNotBlank())

    fun model(config: JSONObject): LocalModel<*>? = when (engine(config)) {
        SpeechEnginePolicy.SENSEVOICE_LEGACY -> LocalModels.senseVoice
        SpeechEnginePolicy.KOREAN_STREAM -> LocalModels.zipformer
        SpeechEnginePolicy.KOREAN_STREAM_72 -> LocalModels.zipformer72
        SpeechEnginePolicy.KOREAN_STREAM_174 -> LocalModels.zipformer174
        SpeechEnginePolicy.NEMOTRON -> LocalModels.nemotron
        else -> null
    }

    /** A Korean-only choice never silently switches to a cloud ASR. */
    fun bilingual(context: Context, config: JSONObject): JSONObject {
        val engine = engine(config)
        if (!SpeechEnginePolicy.koreanOnly(engine)) return config
        val chosen = SpeechEnginePolicy.bilingualEngine(engine, availability(context, config))
        return JSONObject(config.toString()).put("asrEngine", chosen)
    }

    /** One language hint fixes the language (locale codes as in the model card); otherwise the model detects it. */
    private fun nemotronLanguage(config: JSONObject): String {
        val hints = languageHints(config).split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return when (hints.singleOrNull()) { "ko" -> "ko-KR"; "en" -> "en-US"; else -> "auto" }
    }

    /** Whether the configured engine can run now: a Gemini key, or an installed on-device model. */
    fun ready(context: Context, config: JSONObject): Boolean = when (engine(config)) {
        SpeechEnginePolicy.GEMINI -> config.optString("geminiKey").isNotBlank()
        else -> model(config)?.installed(context) == true
    }

    fun missing(config: JSONObject): String = when (engine(config)) {
        SpeechEnginePolicy.GEMINI -> "먼저 음성 설정에서 Gemini API Key를 입력하세요"
        else -> "먼저 음성 설정에서 기기 ASR 모델(${model(config)?.title ?: LocalModels.zipformer.title})을 내려받으세요"
    }

    fun create(context: Context, config: JSONObject,
               sentence: (String, Long, Long, String, List<SpeechWord>) -> Unit,
               failed: (String) -> Unit, completed: () -> Unit, interim: ((String) -> Unit)? = null): SpeechRound =
        create(context, config, sentence, failed, completed, interim, null)

    fun create(context: Context, config: JSONObject,
               sentence: (String, Long, Long, String, List<SpeechWord>) -> Unit,
               failed: (String) -> Unit, completed: () -> Unit, interim: ((String) -> Unit)?,
               nativeActivity: ((Boolean) -> Unit)?, nativeVocabulary: List<String> = emptyList()): SpeechRound =
        when (engine(config)) {
            SpeechEnginePolicy.SENSEVOICE_LEGACY -> LocalASR(context, config, sentence, failed, completed, interim, nativeActivity)
            SpeechEnginePolicy.KOREAN_STREAM -> StreamASR(context, LocalModels.zipformer, null, sentence, failed, completed, interim, nativeActivity, mediaPlayback = config.optBoolean("mediaAdaptiveInterim"), rawPlayback = config.optBoolean("mediaRawPcm"))
            SpeechEnginePolicy.KOREAN_STREAM_72 -> StreamASR(context, LocalModels.zipformer72, null, sentence, failed, completed, interim, nativeActivity, mediaPlayback = config.optBoolean("mediaAdaptiveInterim"), rawPlayback = config.optBoolean("mediaRawPcm"), nativeVocabulary = nativeVocabulary)
            SpeechEnginePolicy.KOREAN_STREAM_174 -> StreamASR(context, LocalModels.zipformer174, null, sentence, failed, completed, interim, nativeActivity, mediaPlayback = config.optBoolean("mediaAdaptiveInterim"), rawPlayback = config.optBoolean("mediaRawPcm"), nativeVocabulary = nativeVocabulary)
            SpeechEnginePolicy.NEMOTRON -> StreamASR(context, LocalModels.nemotron, nemotronLanguage(config), sentence, failed, completed, interim, nativeActivity, mediaPlayback = config.optBoolean("mediaAdaptiveInterim"), rawPlayback = config.optBoolean("mediaRawPcm"), mediaTranslationDrafts = config.optBoolean("mediaTranslationDrafts") && languageHints(config) == "en")
            SpeechEnginePolicy.GEMINI -> GeminiLiveAsr(config, sentence, failed, completed, interim)
            // [engine] only returns a known id, so nothing reaches this branch; the non-Chinese
            // on-device default is the only safe thing to run if it ever did.
            else -> StreamASR(context, LocalModels.zipformer, null, sentence, failed, completed, interim, nativeActivity)
        }
}

/**
 * A model bundled in the APK, or an existing downloaded/copied model. Resolve the file-backed
 * native runtime on its worker without network or storage permission; loaded while rounds use it and freed after a
 * minute idle. Each model is confined to its serial owner; SenseVoice has its own owner.
 */
internal class LocalModel<T>(val title: String, val size: String, private val folderName: String,
    /** Folder name of the official sherpa-onnx archive, looked up under [LocalModels.SHARED_ROOT] so copied files survive reinstalls. */
    val sharedName: String, private val base: String,
    private val files: List<Pair<String, Float>>, private val load: (File) -> T, private val free: (T) -> Unit,
    private val owner: ScheduledExecutorService = LocalModels.executor) {
    var downloading by mutableStateOf(false); private set
    var progress by mutableStateOf(0f); private set
    var message by mutableStateOf<String?>(null); private set
    private var loaded: T? = null
    private var users = 0
    private var idle: ScheduledFuture<*>? = null

    private fun folder(context: Context) = File(context.filesDir, folderName)
    private fun complete(dir: File) = files.all { (name, _) -> File(dir, name).length() > 0 }
    val sharedFolder get() = File(Environment.getExternalStorageDirectory(), "${LocalModels.SHARED_ROOT}/$sharedName")
    /** The copied folder (needs all-files access) wins over the in-app download. */
    fun location(context: Context): File? =
        sharedFolder.takeIf { Environment.isExternalStorageManager() && complete(it) } ?: folder(context).takeIf(::complete)
    private fun assetRoot() = "bundled-speech/$folderName"
    private fun manifest(context: Context): JSONObject? = runCatching {
        context.assets.open("${assetRoot()}/manifest.json").bufferedReader().use { JSONObject(it.readText()) }
    }.getOrNull()?.takeIf { manifest ->
        val entries = manifest.optJSONObject("files") ?: return@takeIf false
        files.all { (name, _) -> entries.optJSONObject(name)?.optLong("size", 0L)?.let { it > 0 } == true }
    }
    fun bundled(context: Context) = manifest(context) != null
    fun installed(context: Context) = bundled(context) || location(context) != null
    fun shared(context: Context) = location(context) == sharedFolder

    /** Worker only. Verify the signed manifest's bytes before native loading, even when
     * the revision marker and lengths still match. Repair only the app-generated private
     * cache from signed APK assets; never overwrite a copied/downloaded model. */
    fun resolveForUse(context: Context): File {
        val manifest = manifest(context) ?: return checkNotNull(location(context)) { "$title 모델이 없습니다. 설치 APK를 확인하세요." }
        val entries = manifest.getJSONObject("files")
        val revision = manifest.getString("revision")
        val expected = files.associate { (name, _) ->
            val entry = entries.getJSONObject(name)
            name to ModelFileIntegrity.Expected(entry.getLong("size"), entry.getString("sha256"))
        }
        val destination = File(context.noBackupFilesDir, "bundled-speech/$folderName")
        val marker = File(destination, ".revision")
        fun valid(dir: File, name: String): Boolean =
            runCatching { ModelFileIntegrity.matches(File(dir, name), expected.getValue(name)) }.getOrDefault(false)
        // Hash only at model acquisition (not on every frame, readiness check or UI render).
        // A marker is useful provenance, but never proves that the file's bytes survived.
        val missing = expected.keys.filterNot { valid(destination, it) }
        if (missing.isEmpty()) return destination
        // Preserve all user-supplied files. Try both locations rather than trusting a
        // nonempty shared folder ahead of a byte-identical internal download.
        val existing = listOfNotNull(sharedFolder.takeIf { Environment.isExternalStorageManager() }, folder(context))
        existing.firstOrNull { dir -> expected.keys.all { valid(dir, it) } }?.let { return it }
        check(destination.isDirectory || destination.mkdirs()) { "내장 음성 모델 저장 폴더를 만들 수 없습니다" }
        val needed = missing.sumOf { expected.getValue(it).size }
        check(destination.usableSpace > needed + 16L * 1024 * 1024) { "내장 음성 모델을 준비할 저장 공간이 부족합니다" }
        for (name in missing) {
            val target = File(destination, name)
            val part = File.createTempFile("voice-", ".part", destination)
            try {
                context.assets.open("${assetRoot()}/$name").use { input -> part.outputStream().use { input.copyTo(it) } }
                check(ModelFileIntegrity.matches(part, expected.getValue(name))) { "내장 음성 모델 무결성 오류: $name" }
                check(part.renameTo(target)) { "내장 음성 모델 저장 실패: $name" }
            } finally { part.delete() }
        }
        marker.writeText(revision)
        return destination
    }
    val fileNames get() = files.map { it.first }

    /** In-app copy that can move to the shared folder (all-files access granted, shared copy not complete yet). */
    fun movable(context: Context) = Environment.isExternalStorageManager() && !complete(sharedFolder) && complete(folder(context))

    /** Downloads into the shared folder when all-files access is granted (a backup that survives reinstalls), else app storage. */
    fun download(context: Context) {
        if (bundled(context)) { message = "$title 설치 APK에 포함됨 · 별도 다운로드 불필요"; return }
        if (downloading) return
        downloading = true; progress = 0f; message = "내려받는 중…"
        Thread {
            try {
                val dir = (if (Environment.isExternalStorageManager()) sharedFolder else folder(context)).apply { mkdirs() }
                val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
                var before = 0f
                files.forEach { (name, weight) ->
                    val target = File(dir, name)
                    if (target.length() == 0L) {
                        val part = File(dir, "$name.part")
                        http.newCall(Request.Builder().url(base + name).build()).execute().use { response ->
                            check(response.isSuccessful) { "HTTP ${response.code}" }
                            val body = checkNotNull(response.body)
                            val total = body.contentLength()
                            var done = 0L; var shown = 0L
                            body.byteStream().use { input -> part.outputStream().use { output ->
                                val buffer = ByteArray(1 shl 16)
                                while (true) {
                                    val count = input.read(buffer); if (count < 0) break
                                    output.write(buffer, 0, count); done += count
                                    if (total > 0 && done - shown > 1_000_000) { shown = done; progress = before + weight * done / total }
                                }
                            } }
                            check(total <= 0 || done == total) { "파일이 덜 받아졌습니다: $name" }
                        }
                        check(part.renameTo(target)) { "파일 저장 실패: $name" }
                    }
                    before += weight; progress = before
                }
                progress = 1f; message = "$title 모델 준비됨 (${dir.absolutePath})"
            } catch (error: Exception) {
                message = "모델 내려받기 실패: ${error.message ?: error.javaClass.simpleName}"
            } finally { downloading = false }
        }.apply { isDaemon = true }.start()
    }

    /** Explicit user move: preserve existing conflicting backups and verify every byte
     * of the complete destination before releasing any internal original. */
    fun moveToShared(context: Context) {
        if (downloading) return
        downloading = true; progress = 0f; message = "공용 폴더로 옮기는 중…"
        Thread {
            try {
                val source = folder(context); val target = sharedFolder
                check(Environment.isExternalStorageManager()) { "공용 폴더 접근 권한이 필요합니다" }
                check(target.isDirectory || target.mkdirs()) { "공용 모델 폴더를 만들 수 없습니다" }
                val expected = files.associate { (name, _) -> name to ModelFileIntegrity.describe(File(source, name)) }
                // Detect conflicting existing targets before copying any files.
                expected.forEach { (name, info) ->
                    val to = File(target, name)
                    check(!to.exists() || ModelFileIntegrity.matches(to, info)) {
                        "공용 폴더의 기존 모델이 원본과 다릅니다: $name · 두 파일 모두 보존"
                    }
                }
                val total = expected.values.sumOf { it.size }.coerceAtLeast(1L)
                var done = 0L
                expected.forEach { (name, info) ->
                    val before = done
                    ModelFileIntegrity.copyBackup(File(source, name), File(target, name), info) { count ->
                        done += count; progress = done.toFloat() / total
                    }
                    done = before + info.size; progress = done.toFloat() / total
                }
                check(expected.all { (name, info) ->
                    ModelFileIntegrity.matches(File(source, name), info) && ModelFileIntegrity.matches(File(target, name), info)
                }) { "복사 검증 중 모델 파일이 변경되었습니다 · 내부 원본 보존" }
                // This is the existing explicit move action, never an automatic cleanup.
                var removed = true
                files.forEach { (name, _) -> if (!File(source, name).delete()) removed = false }
                source.delete()
                progress = 1f
                message = if (removed) "$title 모델을 ${target.absolutePath}로 옮겼습니다"
                    else "$title 공용 복사 검증 완료 · 일부 내부 원본은 보존됨"
            } catch (error: Exception) {
                message = "옮기기 실패: ${error.message ?: error.javaClass.simpleName}"
            } finally { downloading = false }
        }.apply { isDaemon = true }.start()
    }

    /** Executor thread only. Resident: load now and stay; otherwise free at once when unused. */
    fun settle(context: Context, resident: Boolean) {
        idle?.cancel(false); idle = null
        if (resident) {
            if (loaded == null && installed(context)) {
                try { loaded = load(resolveForUse(context)); message = "$title 모델을 메모리에 올려 둠" }
                catch (error: Exception) { message = "$title 모델 불러오기 실패: ${error.message ?: error.javaClass.simpleName}" }
            }
        } else if (users == 0) { loaded?.let(free); loaded = null }
    }

    /** Executor thread only. A round calls this once when it starts using the model. */
    fun acquire(context: Context): T {
        idle?.cancel(false); idle = null
        val model = loaded ?: run {
            val dir = resolveForUse(context)
            load(dir).also { loaded = it }
        }
        users++
        return model
    }
    /** Optional live preview may borrow an already loaded model, never load or hash one on the PCM worker. Executor thread only. */
    fun acquireIfLoaded(): T? {
        val model = loaded ?: return null
        idle?.cancel(false); idle = null
        users++
        return model
    }
    /** Executor thread only. The last user leaving schedules the release. */
    fun releaseUser() {
        users = (users - 1).coerceAtLeast(0)
        if (users == 0 && loaded != null && LocalModels.resident !== this) {
            idle?.cancel(false)
            idle = owner.schedule(Runnable { if (users == 0) { loaded?.let(free); loaded = null }; idle = null }, 60, TimeUnit.SECONDS)
        }
    }
}

internal object LocalModels {
    /** The model kept in memory between rounds (the configured on-device engine), or null. */
    @Volatile var resident: LocalModel<*>? = null; private set
    /**
     * Keeps the configured engine's model loaded so a wake never waits for a multi-second load, and frees the
     * others (setting "asrKeepLoaded", default on). Call on service start and after settings are saved.
     */
    fun keepResident(context: Context, config: JSONObject) {
        val native = SpeechEnginePolicy.nativeOverride(config.optString(SpeechEnginePolicy.NATIVE_ENGINE_KEY))
        // Keep at most one chosen resident target. An explicit, installed native model
        // gets priority while automatic native questions are enabled; other modes load
        // their own configured model on demand. Missing models are not auto-downloaded.
        val preferred = if (native != null && config.optBoolean("nativeAutoAnswer") &&
            SpeechRounds.ready(context, SpeechEnginePolicy.nativeConfig(config)))
            SpeechEnginePolicy.nativeConfig(config) else config
        val target = if (config.optString("asrKeepLoaded", "true") != "false") SpeechRounds.model(preferred) else null
        executor.execute {
            resident = target
            senseVoiceExecutor.execute { senseVoice.settle(context.applicationContext, senseVoice === target) }
            val streaming = listOf(zipformer, nemotron, zipformer72, zipformer174)
            // Release unused previous streaming models before loading the new
            // resident model. Active users and the chosen resident are preserved.
            streaming.filter { it !== target }.forEach { it.settle(context.applicationContext, false) }
            streaming.firstOrNull { it === target }?.settle(context.applicationContext, true)
        }
    }
    /** Copy official model folders here (e.g. from a PC over USB): /sdcard/OpenRayneo/models/<archive folder>/ */
    const val SHARED_ROOT = "OpenRayneo/models"
    /** Streaming models and PCM/VAD state remain on this serial worker. */
    val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { Thread(it, "local-asr").apply { isDaemon = true } }
    /** One owner for ALL SenseVoice load, decode, and release. No shared native handle is
     * decoded concurrently or released while an asynchronous language check is running. */
    val senseVoiceExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { Thread(it, "sensevoice-asr").apply { isDaemon = true } }

    private fun spec(id: String): CapabilityRegistry.Speech =
        requireNotNull(CapabilityRegistry.bundled.speech(id)) { "능력 레지스트리에 음성 엔진이 없습니다: $id" }

    /**
     * Title, size, folder names and the Hugging Face repository/revision come from the capability
     * registry, so a moved or re-pinned upstream model is a registry edit (blueprint §8.6).
     */
    private fun <T> deviceModel(id: String, files: List<Pair<String, Float>>,
                                load: (File) -> T, free: (T) -> Unit,
                                owner: ScheduledExecutorService = executor): LocalModel<T> {
        val speech = spec(id)
        val device = requireNotNull(speech.device) { "기기 음성 엔진이 아닙니다: $id" }
        return LocalModel(speech.label, device.size, device.folder, device.sharedName, device.baseUrl, files, load, free, owner)
    }

    /** SenseVoice int8 (zh/en/ja/ko/yue), automatic language detection; rounds filter by their language hints. */
    val senseVoice = deviceModel("sensevoice",
        // Model first, so progress tracks the large file.
        listOf("model.int8.onnx" to 0.99f, "tokens.txt" to 0.01f), { dir ->
            val threads = BuildConfig.ASR_SENSEVOICE_THREADS.takeIf { it > 0 }
                ?: minOf(4, maxOf(2, Runtime.getRuntime().availableProcessors() / 2))
            OfflineRecognizer(null, OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(File(dir, "model.int8.onnx").absolutePath, "", useInverseTextNormalization = true),
                    tokens = File(dir, "tokens.txt").absolutePath, numThreads = threads)))
        }, { it.release() }, owner = senseVoiceExecutor)

    /** Korean-only streaming zipformer transducer (KsponSpeech recipe); int8 encoder/joiner, fp32 decoder as in upstream examples. */
    val zipformer = deviceModel("zipformer-ko",
        listOf("encoder-epoch-99-avg-1.int8.onnx" to 0.9f, "decoder-epoch-99-avg-1.onnx" to 0.06f,
            "joiner-epoch-99-avg-1.int8.onnx" to 0.03f, "tokens.txt" to 0.01f), { dir ->
            OnlineRecognizer(null, OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = File(dir, "encoder-epoch-99-avg-1.int8.onnx").absolutePath,
                        decoder = File(dir, "decoder-epoch-99-avg-1.onnx").absolutePath,
                        joiner = File(dir, "joiner-epoch-99-avg-1.int8.onnx").absolutePath),
                    tokens = File(dir, "tokens.txt").absolutePath, numThreads = 2, modelType = "zipformer"),
                // Close a sentence after 0.8 s of silence once something was said (default 1.4 s), and cap it at 15 s.
                endpointConfig = EndpointConfig(rule2 = EndpointRule(true, 0.8f, 0.0f), rule3 = EndpointRule(false, 0.0f, 15.0f)),
                enableEndpoint = true))
        }, { it.release() })

    /** Optional Korean playback trials: immutable upstream revision; reuse existing download integrity checks.
     * Match the author's CPU reference: 320ms chunk, 80 mel bins, modified beam search, eight paths.
     * Automatic captions may use an installed candidate only as a Korean preview;
     * SenseVoice still owns language detection and final correction.
     * Repository, revision, folder and label come from the capability registry. */
    // Same executor as the loaded trial recognizers. Snapshot the token table at
    // model load, not from a potentially different directory during a later wake.
    private val trialVocabularies = java.util.WeakHashMap<OnlineRecognizer, Set<String>>()
    fun trialVocabulary(model: OnlineRecognizer): Set<String> = trialVocabularies[model].orEmpty()

    private fun trialZipformer(id: String): LocalModel<OnlineRecognizer> {
        val encoder = "encoder-epoch-99-avg-1-chunk-16-left-128.int8.onnx"
        val decoder = "decoder-epoch-99-avg-1-chunk-16-left-128.int8.onnx"
        val joiner = "joiner-epoch-99-avg-1-chunk-16-left-128.int8.onnx"
        return deviceModel(id,
            listOf(encoder to 0.96f, decoder to 0.02f, joiner to 0.019f, "tokens.txt" to 0.001f), { dir ->
                OnlineRecognizer(null, OnlineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                    modelConfig = OnlineModelConfig(
                        transducer = OnlineTransducerModelConfig(
                            encoder = File(dir, encoder).absolutePath,
                            decoder = File(dir, decoder).absolutePath,
                            joiner = File(dir, joiner).absolutePath),
                        tokens = File(dir, "tokens.txt").absolutePath, numThreads = 2, modelingUnit = "cjkchar"),
                    endpointConfig = EndpointConfig(rule2 = EndpointRule(true, 0.8f, 0.0f), rule3 = EndpointRule(false, 0.0f, 15.0f)),
                    enableEndpoint = true, decodingMethod = "modified_beam_search",
                    maxActivePaths = BuildConfig.ASR_ZIPFORMER_BEAM_PATHS)).also { model ->
                    val tokens = File(dir, "tokens.txt")
                    // Invalid/missing vocabulary disables biasing, not ordinary recognition.
                    trialVocabularies[model] = runCatching {
                        require(tokens.length() in 1L..512_000L)
                        tokens.useLines { lines ->
                            lines.mapNotNull { line ->
                                val entry = line.trim().split(Regex("\\s+"))
                                entry.firstOrNull()?.takeIf { entry.size == 2 && (entry[1].toIntOrNull() ?: 0) > 0 }
                            }.toSet()
                        }
                    }.getOrDefault(emptySet())
                }
            }, { model -> trialVocabularies.remove(model); model.release() })
    }

    val zipformer72 = trialZipformer("zipformer-ko-72m")
    val zipformer174 = trialZipformer("zipformer-ko-174m")

    // One preview model per round. Default favors the smaller installed 320ms model;
    // users may explicitly choose the larger model. No implicit downloads.
    fun koreanPreviewModels(choice: KoreanMediaModel): List<LocalModel<OnlineRecognizer>> = when (choice) {
        KoreanMediaModel.FAST -> listOf(zipformer72, zipformer, zipformer174)
        KoreanMediaModel.ACCURATE -> listOf(zipformer174, zipformer, zipformer72)
        KoreanMediaModel.DEFAULT -> listOf(zipformer72, zipformer174, zipformer)
    }

    /**
     * NVIDIA Nemotron 3.5 ASR Streaming 0.6B, multilingual (ko-KR, en-US, ...), 560 ms chunks, int8.
     * k2-fsa publishes it only as a tar.bz2, so the in-app download uses a Hugging Face mirror of the same
     * four files (sizes match the official listing); copying the official archive's folder works too.
     */
    val nemotron = deviceModel("nemotron-multilingual",
        listOf("encoder.int8.onnx" to 0.96f, "decoder.int8.onnx" to 0.02f, "joiner.int8.onnx" to 0.015f, "tokens.txt" to 0.005f), { dir ->
            OnlineRecognizer(null, OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = File(dir, "encoder.int8.onnx").absolutePath,
                        decoder = File(dir, "decoder.int8.onnx").absolutePath,
                        joiner = File(dir, "joiner.int8.onnx").absolutePath),
                    tokens = File(dir, "tokens.txt").absolutePath, numThreads = BuildConfig.ASR_NEMOTRON_THREADS),
                endpointConfig = EndpointConfig(rule2 = EndpointRule(true, 0.8f, 0.0f), rule3 = EndpointRule(false, 0.0f, 15.0f)),
                enableEndpoint = true))
        }, { it.release() })

    /** Streaming GTCRN speech enhancement (bundled asset); one instance per round because it keeps state. */
    fun denoiser(context: Context) = OnlineSpeechDenoiser(context.assets, OnlineSpeechDenoiserConfig(OfflineSpeechDenoiserModelConfig(
        gtcrn = OfflineSpeechDenoiserGtcrnModelConfig("voice-models/gtcrn-simple.onnx"), numThreads = 1)))
}

/**
 * On-device round: streaming GTCRN removes background noise, silero VAD cuts sentences on the cleaned
 * audio, and SenseVoice decodes each one (non-streaming).
 * With [interim] set, the unfinished utterance is re-decoded about once a second for live captions.
 * Callbacks run on [LocalModels.executor]; callers post onto their own threads as with the cloud round.
 */
internal class LocalASR(private val context: Context, config: JSONObject,
    private val sentence: (String, Long, Long, String, List<SpeechWord>) -> Unit,
    private val failed: (String) -> Unit, private val completed: () -> Unit,
    private val interim: ((String) -> Unit)? = null,
    private val nativeActivity: ((Boolean) -> Unit)? = null) : SpeechRound {
    private val task = UUID.randomUUID().toString()
    // Set before start(); other ASR consumers retain their existing callback contract.
    private var detectedSentence: ((String, String, Long) -> Unit)? = null
    private var detectedInterim: ((String, String, Long) -> Unit)? = null
    override fun bindCaptionResults(final: (String, String, Long) -> Unit,
                                    partial: (String, String, Long) -> Unit): Boolean {
        detectedSentence = final
        detectedInterim = partial
        return true
    }
    private val adaptiveMediaInterim = config.optBoolean("mediaAdaptiveInterim")
    // Live glass captions share the inference owner but must not block the
    // PCM/VAD worker on every speculative SenseVoice decode. Recording and
    // wake rounds keep their existing contracts.
    private val liveAsyncInterim = config.optBoolean("liveCaptionAsyncInterim") &&
        !adaptiveMediaInterim && interim != null
    private val mediaTwoPass = config.optBoolean("mediaTwoPass")
    private val rawPlayback = adaptiveMediaInterim && config.optBoolean("mediaRawPcm")
    private val allowed = SpeechRounds.languageHints(config).split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    private val executor = LocalModels.executor
    private val queued = AtomicInteger()
    private val workMeter = AsrWorkMeter(queued)
    private val backgroundWork = AtomicLong()
    @Volatile private var previewStatus: String? = null
    // Content-free final latency samples, owned by the existing precision worker.
    private val finalLatencies = LongArray(128)
    private var finalCount = 0L
    private var htpCount = 0L
    private var qnnTrial: QnnFinalTrial? = null
    private var qnnWarmRequested = false
    @Volatile private var finalTiming: String? = null
    override fun timing() = workMeter.snapshot().copy(backgroundWorkNanos = backgroundWork.get(),
        previewModel = previewStatus, precisionFinal = finalTiming)
    @Volatile private var ended = false
    @Volatile private var finishing = false
    // Executor-thread state.
    private var vad: Vad? = null
    private var denoiser: OnlineSpeechDenoiser? = null
    // One acquisition lease per round. Native load, decode and release all
    // remain on the existing SenseVoice owner, including a cancelled cold start.
    private var recognizerTask: FutureTask<OfflineRecognizer>? = null
    private val window = FloatArray(WINDOW)
    private var windowSize = 0
    private var index = 0
    private val recent = ArrayDeque<FloatArray>()
    private var live = FloatArray(MAX_LIVE)
    private var liveSize = 0
    private var liveDecodedAt = 0
    private var adaptiveStep = MEDIA_FIRST_STEP
    private val interimGate = CaptionInterimGate()
    // SenseVoice remains the language authority and final correction. Use an existing
    // Korean streaming model for early hypotheses when the utterance is identified as Korean.
    private val ambientKoreanPreview = config.optBoolean("ambientKoreanPreview") &&
        (liveAsyncInterim || adaptiveMediaInterim) && allowed.isEmpty() && !mediaTwoPass
    private val koreanPreview = (adaptiveMediaInterim || ambientKoreanPreview) && allowed.isEmpty() && !mediaTwoPass
    // Fixed-language SenseVoice playback has no streaming preview. Its speculative
    // decode used to block the same PCM/VAD owner despite the independent model owner.
    private val fixedMediaAsyncInterim = CaptionSenseVoiceScheduling.fixedMediaAsync(
        adaptiveMediaInterim, interim != null, allowed.isNotEmpty(), mediaTwoPass)
    private val previewChoice = KoreanMediaModel.entries.firstOrNull { it.name == config.optString("mediaKoreanPreview") } ?: KoreanMediaModel.DEFAULT
    private var previewAttempted = false
    private var audioPosition = 0L
    private val previewLanguage = KoreanPreviewLanguage()
    private var carriedLanguage = false
    @Volatile private var previewEpoch = 0L
    private var interimInFlight = false
    // Tagged automatic captions can publish a later utterance while the previous
    // one is being corrected. Keep finals ordered on the existing model owner.
    // Other caption/recording consumers retain their legacy ordered contract.
    private var segmentOrdinal = 1L
    private var lastTaggedInterimOrdinal = 0L
    private val taggedCaptions get() = detectedInterim != null && detectedSentence != null
    private data class FinalSegment(val epoch: Long, val ordinal: Long, val start: Long,
                                    val samples: FloatArray, val evidenceAt: Long)
    private data class FinalWork(val task: FutureTask<Pair<String, String>?>,
                                 val segment: FinalSegment, val overlap: Boolean)
    private var pendingFinal: FinalWork? = null
    private val waitingFinals = ArrayDeque<FinalSegment>()
    private var previewSource: LocalModel<OnlineRecognizer>? = null
    private val leadingMultilingual get() = taggedCaptions && previewSource === LocalModels.nemotron
    private var streamingModel: OnlineRecognizer? = null
    private var streamingPass: OnlineStream? = null
    private var streamingText = ""
    private var precisePrefix = ""
    private var preciseAt = 0
    private var liveOriginShifted = false
    private var confirmedLanguage = ""
    private var languageCheckedAt = 0
    private var streamingSuppressed = false
    private var nativeSpeaking = false
    private var nativeLastVoiceEndFrame: Long? = 0L
    @Volatile private var nativeQuiet: NativeSpeechEndpoint.QuietEvidence? = null
    override fun nativeQuietEvidence() = nativeQuiet
    private var previousText = ""
    private var boundary = FloatArray(0)
    private val mediaBoundary = MediaCaptionBoundary()

    override fun start() { executor.execute { if (!ended) attempt { prepare(); workMeter.prepared() } } }
    override fun canAcceptAudio() = !ended && !finishing && queued.get() < MAX_QUEUED
    override fun liveInputOverloaded() = !ended && !finishing && queued.get() >= MAX_QUEUED
    override fun append(samples: FloatArray) {
        if (ended || finishing) return
        // Same contract as the cloud round: a backlog fails the round so the caller pauses and backfills later.
        check(queued.get() + samples.size <= MAX_BACKLOG) { "기기 ASR 대기 오디오가 15초를 넘어 이번 라운드를 중지했습니다" }
        workMeter.enqueued(samples.size)
        executor.execute {
            queued.addAndGet(-samples.size)
            if (!ended) attempt {
                val started = System.nanoTime()
                feed(samples)
                workMeter.processed(samples.size, started)
            }
        }
    }
    override fun finish() {
        if (ended || finishing) return
        finishing = true
        executor.execute {
            if (ended) return@execute
            attempt {
                val detector = prepare()
                denoiser?.let { windows(detector, it.flush().samples) }
                if (windowSize > 0) { detector.acceptWaveform(window.copyOf(windowSize)); windowSize = 0 }
                detector.flush(); drain(detector)
                while (pendingFinal != null) completePendingFinal(wait = true)
                if (!ended) { ended = true; release(); completed() }
            }
        }
    }
    override fun cancel() { if (!ended) { ended = true; executor.execute { release() } } }

    private fun attempt(work: () -> Unit) {
        try { work() } catch (error: Exception) {
            if (!ended) { ended = true; release(); failed("기기 ASR 실패: ${error.message ?: error.javaClass.simpleName}") }
        }
    }
    private fun prepare(): Vad {
        vad?.let { return it }
        // Non-caption callers keep their original synchronous initialization.
        if (!taggedCaptions) preparePrecision().get()
        if (mediaTwoPass && streamingModel == null) {
            streamingModel = LocalModels.nemotron.acquire(context)
            previewSource = LocalModels.nemotron
        }
        // Default automatic captions prefer the already supported multilingual
        // stream, not a Korean-only model asked to transcribe unknown speech.
        // Explicit Korean preview selection and missing-model fallback stay intact.
        if (taggedCaptions && koreanPreview && previewChoice == KoreanMediaModel.DEFAULT &&
            streamingModel == null && LocalModels.nemotron.installed(context)) {
            runCatching { LocalModels.nemotron.acquire(context) }.getOrNull()?.let { model ->
                streamingModel = model
                previewSource = LocalModels.nemotron
                previewAttempted = true
                previewStatus = "nemotron-multilingual"
            }
        }
        if (koreanPreview && streamingModel == null && acquireKoreanPreview(loadedOnly = true)) {
            previewAttempted = true
        }
        // Streaming acquisition is prioritized; precision initialization must
        // never block PCM/VAD in a tagged caption round.
        if (taggedCaptions) preparePrecision()
        if (!rawPlayback && denoiser == null) denoiser = LocalModels.denoiser(context)
        // A slightly longer silence keeps short pauses inside one sentence instead of decoding fragments.
        return Vad(context.assets, VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig("voice-models/silero-vad.onnx", minSilenceDuration = 0.5f, maxSpeechDuration = 8f),
            sampleRate = 16000, numThreads = 1)).also { vad = it }
    }
    private fun preparePrecision(): FutureTask<OfflineRecognizer> {
        recognizerTask?.let { return it }
        val task = FutureTask { LocalModels.senseVoice.acquire(context) }
        recognizerTask = task
        LocalModels.senseVoiceExecutor.execute {
            task.run()
            if (taggedCaptions) executor.execute {
                // Observe initialization failure even if no further PCM arrives.
                if (!ended && recognizerTask === task) attempt { task.get() }
            }
        }
        return task
    }

    private fun release() {
        pendingFinal?.task?.cancel(false); pendingFinal = null
        waitingFinals.clear()
        resetStreamingPass()
        if (streamingModel != null) { streamingModel = null; previewSource?.releaseUser(); previewSource = null }
        vad?.release(); vad = null
        denoiser?.release(); denoiser = null
        recognizerTask?.let { lease ->
            recognizerTask = null
            // The queued acquire (if still running) completes before this release.
            // A failed acquire never increments the model's user count.
            LocalModels.senseVoiceExecutor.execute {
                qnnTrial?.close()
                qnnTrial = null
                if (runCatching { lease.get() }.isSuccess) LocalModels.senseVoice.releaseUser()
            }
        }
    }

    private fun feed(samples: FloatArray) {
        val detector = prepare()
        windows(detector, denoiser?.run(samples, 16000)?.samples ?: samples)
    }

    private fun windows(detector: Vad, samples: FloatArray) {
        var first = 0
        while (first < samples.size) {
            val count = minOf(WINDOW - windowSize, samples.size - first)
            samples.copyInto(window, windowSize, first, first + count)
            windowSize += count; first += count
            if (windowSize == WINDOW) {
                val chunk = window.copyOf()
                audioPosition += chunk.size
                detector.acceptWaveform(chunk); windowSize = 0
                val speaking = nativeActivity != null && detector.isSpeechDetected()
                if (speaking && !nativeSpeaking) {
                    nativeQuiet = null; nativeLastVoiceEndFrame = null
                    nativeSpeaking = true; nativeActivity?.invoke(true)
                }
                // A ready final has priority over an expensive speculative re-decode.
                if (interim != null) {
                    if ((!adaptiveMediaInterim && !liveAsyncInterim) || detector.empty()) track(detector, chunk)
                    else {
                        // A streaming hypothesis already available at the boundary must reach
                        // the HUD before the expensive full-segment correction. Do not run a
                        // second offline partial decode or delay finalization under load.
                        if (streamingPass != null && queued.get() < STREAMING_BACKLOG_LIMIT) {
                            val decoded = feedStreamingPass(chunk)
                            publishStreamingInterim(decoded)
                        }
                        remember(chunk)
                    }
                }
                drain(detector)
                if (nativeActivity != null && !finishing) {
                    nativeQuiet = if (speaking) null else nativeLastVoiceEndFrame?.let {
                        NativeSpeechEndpoint.QuietEvidence(it, audioPosition)
                    }
                }
                if (!speaking && nativeSpeaking) { nativeSpeaking = false; nativeActivity?.invoke(false) }
            }
        }
    }

    /** Keeps the audio of the utterance in progress (with a short lead-in) and decodes it periodically. */
    private fun track(detector: Vad, chunk: FloatArray) {
        if (detector.isSpeechDetected()) {
            var leadDecoded = false
            if (liveSize == 0) {
                liveOriginShifted = false
                recent.forEach(::keep); liveDecodedAt = 0
                // Long previous utterances must not delay the first partial of a new one.
                // Keep the queue guard and recalculate the cadence from actual inference cost.
                if (adaptiveMediaInterim || ambientKoreanPreview) adaptiveStep = MEDIA_FIRST_STEP
                else if (liveAsyncInterim) adaptiveStep = INTERIM_STEP
                // Do not create a second recognizer stream or replay its lead-in when already behind.
                if (streamingModel != null && queued.get() >= STREAMING_BACKLOG_LIMIT) streamingSuppressed = true
                // Multilingual streaming starts on the first VAD speech window
                // with the existing lead-in. No offline language gate or sample
                // minimum precedes the model's own isReady() decoder.
                if (mediaTwoPass || leadingMultilingual) streamingModel?.takeUnless { streamingSuppressed }?.let { model ->
                    try {
                        streamingPass = model.createStream()
                        checkNotNull(streamingPass).setOption("language", "auto")
                        recent.forEach { if (feedStreamingPass(it)) leadDecoded = true }
                    } catch (error: Exception) {
                        if (!taggedCaptions) throw error
                        disableKoreanPreview()
                    }
                }
            }
            keep(chunk)
            // Keep the previous final ordered, but do not make the next streaming
            // encoder wait for it. A short lease is based on actual prior SenseVoice
            // Korean evidence, never on the Korean model's guessed script alone.
            completePendingFinal(wait = false)
            val seed = koreanPreview && !leadingMultilingual && streamingPass == null && streamingModel != null &&
                previewLanguage.canCarry(audioPosition)
            val seeded = if (seed) startKoreanPreview("ko", 0, carried = true) else false
            // If combined inference cannot keep pace, retain the baseline final path for this utterance.
            if (streamingPass != null && queued.get() >= STREAMING_BACKLOG_LIMIT) suppressStreamingPass()
            val streamingDecoded = if (seeded) streamingText.isNotBlank()
                else feedStreamingPass(chunk) || leadDecoded
            if (pendingFinal != null && !taggedCaptions) { remember(chunk); return }
            // Publish the freshly recognized text before potentially expensive language recheck.
            // It is provisional; a recheck or final may correct it immediately afterwards.
            publishStreamingInterim(streamingDecoded)
            // Confirm language with SenseVoice, not guessed script or removed Nemotron tags.
            // Recheck occasionally for language changes; final always decodes the entire VAD segment.
            val useStreaming = streamingPass != null && confirmedLanguage in MEDIA_LANGUAGES && streamingText.isNotBlank()
            val step = if (useStreaming && !leadingMultilingual) maxOf(adaptiveStep, LANGUAGE_RECHECK_STEP)
                else if (adaptiveMediaInterim || liveAsyncInterim) adaptiveStep else INTERIM_STEP
            val queueLimit = if (adaptiveMediaInterim || ambientKoreanPreview) MEDIA_QUEUE_LIMIT else INTERIM_STEP
            // A delayed language check must not leave the preview silent for another
            // full four-second interval. Fall back to a fresh full-window interim.
            val languageAgeLimit = KoreanPreviewLanguage.validFor(carriedLanguage, checking = true)
            if (koreanPreview && !leadingMultilingual && streamingPass != null && liveSize - languageCheckedAt > languageAgeLimit) {
                suppressStreamingPass()
                liveDecodedAt = (liveSize - adaptiveStep).coerceAtLeast(0)
            }
            val checkLanguageOnly = koreanPreview && !leadingMultilingual && streamingPass != null && confirmedLanguage == "ko" && (carriedLanguage || streamingText.isNotBlank())
            val checkInterval = if (checkLanguageOnly && !carriedLanguage && !liveOriginShifted && liveSize <= REWRITE_MAX_AUDIO)
                maxOf(REWRITE_INTERVAL, adaptiveStep) else KoreanPreviewLanguage.recheckAt(carriedLanguage)
            val due = if (checkLanguageOnly) liveSize - languageCheckedAt >= checkInterval
                else liveSize - liveDecodedAt >= if (koreanPreview) adaptiveStep else step
            if (due && queued.get() < queueLimit) {
                if (taggedCaptions || koreanPreview || liveAsyncInterim || fixedMediaAsyncInterim) {
                    // Only one optional inference job is outstanding; PCM/VAD
                    // advances independently on its existing worker.
                    requestAsyncInterim(checkLanguageOnly)
                    remember(chunk)
                    return
                }
                liveDecodedAt = liveSize
                val started = System.nanoTime()
                val result = decode(live.copyOfRange(maxOf(0, liveSize - MAX_INTERIM), liveSize))
                if (adaptiveMediaInterim) {
                    val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                    // A healthy queue can afford a faster partial cadence. Under pressure retain
                    // the previous one-third compute budget and final-first scheduling.
                    val samplesPerMs = if (queued.get() < MEDIA_QUEUE_LIMIT) 32L else 48L
                    adaptiveStep = (elapsedMs * samplesPerMs).coerceIn(MEDIA_FIRST_STEP.toLong(), MEDIA_MAX_STEP.toLong()).toInt()
                }
                if (streamingPass != null) {
                    val detected = result?.second.orEmpty()
                    // Never re-label an accumulated stream after a language change.
                    val firstLanguage = confirmedLanguage.isBlank()
                    if (!firstLanguage && detected != confirmedLanguage) suppressStreamingPass()
                    confirmedLanguage = if (streamingSuppressed) "" else detected
                    languageCheckedAt = liveSize
                    if (result != null && (firstLanguage || streamingSuppressed || confirmedLanguage !in MEDIA_LANGUAGES || streamingText.isBlank())) publishInterim(result, freshDecode = true)
                } else if (result != null) publishInterim(result, freshDecode = true)
            }
        } else {
            liveSize = 0
            interimGate.reset()
            resetStreamingPass()
        }
        remember(chunk)
    }

    private fun publishStreamingInterim(freshDecode: Boolean) {
        // Never emit a cached catch-up prefix or use an indefinitely stale language tag.
        if (pendingFinal != null && !taggedCaptions) return
        if (leadingMultilingual) {
            if (!freshDecode || streamingText.isBlank()) return
            // Sherpa strips Nemotron language tags. Do not infer a translation
            // route from script or an unrelated previous utterance.
            if (confirmedLanguage.isBlank()) {
                publishInterim(streamingText to "", freshDecode = true)
            } else if (confirmedLanguage == "ko" && precisePrefix.isNotBlank() &&
                !liveOriginShifted && liveSize - languageCheckedAt in 0..KoreanPreviewLanguage.RECHECK) {
                val merged = KoreanPartialRewrite.merge(streamingText, precisePrefix)
                // An ambiguous merge returns the untouched streaming hypothesis.
                // Keep real precision evidence rather than assigning its Korean
                // tag to unrelated (potentially switched-language) text.
                val supported = if (merged != streamingText || streamingText.startsWith(precisePrefix)) merged
                    else precisePrefix
                publishInterim(supported to "ko", freshDecode = true)
            }
            // Foreign translation is based on actual tagged precision results,
            // not on relabelling the multilingual decoder's accumulated text.
            return
        }
        val validFor = KoreanPreviewLanguage.validFor(carriedLanguage, interimInFlight)
        if (freshDecode && confirmedLanguage in MEDIA_LANGUAGES && streamingText.isNotBlank() &&
            liveSize - languageCheckedAt in 0..validFor) {
            val text = if (koreanPreview && confirmedLanguage == "ko" && precisePrefix.isNotBlank() && !liveOriginShifted)
                KoreanPartialRewrite.merge(streamingText, precisePrefix) else streamingText
            publishInterim(text to confirmedLanguage, freshDecode = true)
        }
    }

    /** Only one optional decode can be in flight. A boundary invalidates it before
     * queued native work starts, and prevents a late result from replacing a new segment. */
    private fun requestAsyncInterim(languageOnly: Boolean) {
        if (interimInFlight || (pendingFinal != null && !taggedCaptions)) return
        val lease = checkNotNull(recognizerTask)
        // Cold initialization does not consume the optional-decode slot or
        // advance liveDecodedAt. The next PCM window can retry on the same audio.
        if (!lease.isDone) return
        val multilingual = leadingMultilingual
        if (multilingual && waitingFinals.isNotEmpty()) return
        val epoch = previewEpoch
        val checkedAt = liveSize
        val evidenceAt = audioPosition
        // Reuse scheduled language checks for actual in-utterance correction.
        // Keep the prefix short and one optional decode outstanding; longer
        // checks retain the original recent-audio path.
        val limit = if (multilingual) MAX_LIVE
            else if (languageOnly && (liveOriginShifted || checkedAt > REWRITE_MAX_AUDIO)) LANGUAGE_CHECK_WINDOW
            else if (languageOnly) REWRITE_MAX_AUDIO else MAX_INTERIM
        val fullSnapshot = !liveOriginShifted && checkedAt <= limit
        val audio = live.copyOfRange(maxOf(0, checkedAt - limit), checkedAt)
        interimInFlight = true
        liveDecodedAt = checkedAt
        LocalModels.senseVoiceExecutor.execute {
            val started = System.nanoTime()
            val result = runCatching {
                if (ended || previewEpoch != epoch) null else decodeOnOwner(lease.get(), audio)
            }
            val elapsed = (System.nanoTime() - started).coerceAtLeast(0L)
            backgroundWork.addAndGet(elapsed)
            executor.execute {
                interimInFlight = false
                if (koreanPreview && !ended && previewEpoch != epoch && !languageOnly) {
                    // The closed segment still owns this hypothesis. Its ordinal
                    // lets the HUD reject it if a newer utterance is already visible.
                    val final = pendingFinal
                    val recognized = result.getOrNull()
                    if (final != null && final.segment.epoch == epoch && !final.task.isDone && recognized?.second == "ko") {
                        deliverCaptionInterim(recognized, final.segment.ordinal)
                    }
                }
                if (!ended && previewEpoch == epoch) attempt {
                    if (multilingual) {
                        val samplesPerMs = if (queued.get() < MEDIA_QUEUE_LIMIT) 32L else 48L
                        adaptiveStep = (elapsed / 1_000_000L * samplesPerMs)
                            .coerceIn(MEDIA_FIRST_STEP.toLong(), MEDIA_MAX_STEP.toLong()).toInt()
                        val recognized = result.getOrThrow()
                        if (fullSnapshot && !liveOriginShifted && recognized != null) {
                            confirmedLanguage = recognized.second
                            languageCheckedAt = checkedAt
                            if (recognized.second == "ko") {
                                preciseAt = checkedAt
                                precisePrefix = recognized.first
                                if (streamingText.isBlank()) publishInterim(recognized, freshDecode = true)
                                else publishStreamingInterim(true)
                            } else {
                                preciseAt = 0; precisePrefix = ""
                                publishInterim(recognized, freshDecode = true)
                            }
                        }
                    } else if ((liveAsyncInterim && !koreanPreview) || fixedMediaAsyncInterim) {
                        // Fixed-language playback keeps its 640ms initial cadence;
                        // ambient plain captions retain their one-second minimum.
                        // Preserve the prior adaptive compute budget under load.
                        val samplesPerMs = if (queued.get() < MEDIA_QUEUE_LIMIT) 32L else 48L
                        val minimum = if (fixedMediaAsyncInterim) MEDIA_FIRST_STEP else INTERIM_STEP
                        adaptiveStep = (elapsed / 1_000_000L * samplesPerMs)
                            .coerceIn(minimum.toLong(), MEDIA_MAX_STEP.toLong()).toInt()
                        result.getOrThrow()?.let { publishInterim(it, freshDecode = true) }
                    } else if (languageOnly) {
                        if (streamingPass != null && confirmedLanguage == "ko") {
                            val recognized = result.getOrNull()
                            val detected = recognized?.second
                            rememberLanguage(detected, evidenceAt)
                            if (detected == "ko") {
                                languageCheckedAt = checkedAt
                                carriedLanguage = false
                                // A carried stream may still be catching up. When the
                                // check covered the whole utterance, its real words
                                // are usable now, without another model call.
                                if (fullSnapshot && !liveOriginShifted && recognized != null) {
                                    if (checkedAt >= preciseAt) {
                                        preciseAt = checkedAt
                                        precisePrefix = recognized.first
                                    }
                                    if (streamingText.isBlank()) publishInterim(recognized, freshDecode = true)
                                    else publishStreamingInterim(true)
                                }
                                // Bound the next optional check by its actual compute cost.
                                val samplesPerMs = if (queued.get() < MEDIA_QUEUE_LIMIT) 32L else 48L
                                adaptiveStep = (elapsed / 1_000_000L * samplesPerMs)
                                    .coerceIn(MEDIA_FIRST_STEP.toLong(), MEDIA_MAX_STEP.toLong()).toInt()
                            } else {
                                suppressStreamingPass()
                                if (fullSnapshot && recognized != null) {
                                    // Early carried-language verification already
                                    // decoded the complete current buffer. Reuse it
                                    // instead of immediately decoding it a second time.
                                    publishInterim(recognized, freshDecode = true)
                                    val samplesPerMs = if (queued.get() < MEDIA_QUEUE_LIMIT) 32L else 48L
                                    adaptiveStep = (elapsed / 1_000_000L * samplesPerMs)
                                        .coerceIn(MEDIA_FIRST_STEP.toLong(), MEDIA_MAX_STEP.toLong()).toInt()
                                    liveDecodedAt = checkedAt
                                } else {
                                    // A tail-only language check is not a full
                                    // transcript; schedule the original full path.
                                    liveDecodedAt = (liveSize - adaptiveStep).coerceAtLeast(0)
                                }
                            }
                        }
                    } else {
                        val samplesPerMs = if (queued.get() < MEDIA_QUEUE_LIMIT) 32L else 48L
                        adaptiveStep = (elapsed / 1_000_000L * samplesPerMs)
                            .coerceIn(MEDIA_FIRST_STEP.toLong(), MEDIA_MAX_STEP.toLong()).toInt()
                        val recognized = result.getOrThrow()
                        rememberLanguage(recognized?.second, evidenceAt)
                        recognized?.let { recognized ->
                            publishInterim(recognized, freshDecode = true)
                            if (startKoreanPreview(recognized.second, checkedAt) && fullSnapshot && !liveOriginShifted) {
                                preciseAt = checkedAt
                                precisePrefix = recognized.first
                                publishStreamingInterim(true)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun rememberLanguage(language: String?, at: Long) {
        if (!koreanPreview) return
        previewLanguage.observe(language, at)
    }

    /** Existing model owner only. Warm borrowing never hashes or loads model files. */
    private fun acquireKoreanPreview(loadedOnly: Boolean): Boolean {
        if (streamingModel != null) return true
        for (candidate in LocalModels.koreanPreviewModels(previewChoice)) {
            val model = if (loadedOnly) candidate.acquireIfLoaded()
                else {
                    if (!candidate.installed(context)) continue
                    runCatching { candidate.acquire(context) }.getOrNull()
                }
            if (model != null) {
                streamingModel = model
                previewSource = candidate
                previewStatus = when (candidate) {
                    LocalModels.zipformer72 -> "zipformer72"
                    LocalModels.zipformer174 -> "zipformer174"
                    else -> "zipformer"
                }
                return true
            }
        }
        return false
    }

    /** Returns true if the current PCM buffer was replayed into a new stream.
     * A carried language is provisional and must be checked after 640 ms of live
     * audio, even if the model has not emitted a word yet. The first cold model
     * acquisition still occurs only after actual SenseVoice recognition. */
    private fun startKoreanPreview(language: String, checkedAt: Int, carried: Boolean = false): Boolean {
        if (!koreanPreview || leadingMultilingual || language != "ko" || streamingSuppressed || streamingPass != null ||
            liveSize > KOREAN_PREVIEW_START_LIMIT || queued.get() >= MEDIA_QUEUE_LIMIT) return false
        if (!previewAttempted && !carried) {
            previewAttempted = true
            if (!acquireKoreanPreview(loadedOnly = ambientKoreanPreview)) previewStatus = "fallback"
        }
        val model = streamingModel?.takeIf { queued.get() < MEDIA_QUEUE_LIMIT } ?: return false
        try {
            streamingPass = model.createStream()
            confirmedLanguage = "ko"
            carriedLanguage = carried
            languageCheckedAt = checkedAt
            feedStreamingPass(live.copyOfRange(0, liveSize))
            return streamingPass != null
        } catch (error: Exception) {
            disableKoreanPreview()
            return false
        }
    }

    private fun publishInterim(result: Pair<String, String>, freshDecode: Boolean) {
        // Provisional MT now consumes the first actual lexical hypothesis, not
        // repeated evidence for a stable prefix. Preserve the fresh-decode gate.
        if ((adaptiveMediaInterim || ambientKoreanPreview) && !interimGate.offer(result, false, freshDecode)) return
        deliverCaptionInterim(result, segmentOrdinal)
        // Only after a genuine first partial has been handed to its existing
        // callback. Binding/preparing the optional HTP service must not block
        // the PCM worker or the CPU precision recognizer's initial acquisition.
        if (taggedCaptions && BuildConfig.ASR_QNN_FINAL_TRIAL && !qnnWarmRequested &&
            QnnFinalTrial.supportedDevice() && result.first.isNotBlank()) {
            qnnWarmRequested = true
            LocalModels.senseVoiceExecutor.execute {
                if (!ended) {
                    val trial = qnnTrial ?: QnnFinalTrial(context.applicationContext).also { qnnTrial = it }
                    trial.warm()
                }
            }
        }
    }

    // Reject stale callbacks before the main-thread mailbox can coalesce
    // them over a more recent utterance. The UI checks ownership again.
    private fun deliverCaptionInterim(result: Pair<String, String>, ordinal: Long) {
        val callback = detectedInterim
        if (callback != null) {
            if (ordinal < lastTaggedInterimOrdinal) return
            lastTaggedInterimOrdinal = ordinal
            callback(result.first, result.second, ordinal)
        } else interim?.invoke(result.first)
    }

    private fun feedStreamingPass(chunk: FloatArray): Boolean = try {
        decodeStreamingPass(chunk)
    } catch (error: Exception) {
        if (!koreanPreview && !leadingMultilingual) throw error
        disableKoreanPreview()
        false
    }

    // The experimental preview must not take the established SenseVoice path down.
    private fun disableKoreanPreview() {
        streamingPass?.let { runCatching { it.release() } }; streamingPass = null
        suppressStreamingPass()
        previewSource?.releaseUser(); previewSource = null; streamingModel = null
        previewAttempted = true
        previewStatus = "fallback"
        liveDecodedAt = (liveSize - adaptiveStep).coerceAtLeast(0)
    }

    private fun decodeStreamingPass(chunk: FloatArray): Boolean {
        val model = streamingModel ?: return false
        val stream = streamingPass ?: return false
        stream.acceptWaveform(chunk, 16000)
        var decoded = false
        while (model.isReady(stream)) { model.decode(stream); decoded = true }
        if (decoded) {
            val result = model.getResult(stream)
            val text = result.text.trim()
            val rebuilt = if (koreanPreview && !leadingMultilingual && result.tokens.isNotEmpty()) CaptionText.fromTokens(result.tokens) else text
            streamingText = if (rebuilt.filterNot { it == ' ' } == text.filterNot { it == ' ' }) rebuilt else text
        }
        return decoded
    }

    private fun resetStreamingPass() {
        previewEpoch++
        streamingPass?.release(); streamingPass = null
        streamingText = ""; precisePrefix = ""; preciseAt = 0; confirmedLanguage = ""; languageCheckedAt = 0; streamingSuppressed = false; carriedLanguage = false
    }

    private fun suppressStreamingPass() {
        resetStreamingPass()
        streamingSuppressed = true
    }

    private fun remember(chunk: FloatArray) {
        recent.addLast(chunk); while (recent.size > LEAD_WINDOWS) recent.removeFirst()
    }

    /** Appends to the in-progress buffer; past [MAX_LIVE] the oldest half is dropped. */
    private fun keep(chunk: FloatArray) {
        if (liveSize + chunk.size > MAX_LIVE) {
            val half = MAX_LIVE / 2
            live.copyInto(live, 0, liveSize - half, liveSize); liveSize = half; liveDecodedAt = 0
            liveOriginShifted = true; precisePrefix = ""; preciseAt = 0
            if (koreanPreview) suppressStreamingPass()
        }
        chunk.copyInto(live, liveSize); liveSize += chunk.size
    }

    private fun drain(detector: Vad) {
        while (!detector.empty()) {
            // Only the tagged latest-wins caption route may have deferred finals.
            // Retain every admitted segment, with bounded backpressure under overload.
            if (taggedCaptions && !finishing) {
                completePendingFinal(wait = false)
                if (waitingFinals.size >= MAX_WAITING_CAPTION_FINALS) completePendingFinal(wait = true)
            } else {
                while (pendingFinal != null) completePendingFinal(wait = true)
            }
            if (ended) return
            val segment = detector.front(); detector.pop()
            if (nativeActivity != null && !finishing) {
                val end = segment.start.toLong() + segment.samples.size
                if (end in 1L..audioPosition) nativeLastVoiceEndFrame = maxOf(nativeLastVoiceEndFrame ?: 0L, end)
            }
            val work = FinalSegment(previewEpoch, segmentOrdinal++, segment.start.toLong(), segment.samples, audioPosition)
            liveSize = 0; liveDecodedAt = 0; interimGate.reset()
            resetStreamingPass()
            if ((taggedCaptions || koreanPreview || liveAsyncInterim || fixedMediaAsyncInterim) && !finishing) {
                if (pendingFinal != null) waitingFinals.addLast(work) else submitFinal(work)
            } else {
                val overlap = finalOverlap(work.start)
                val audio = if (overlap.isEmpty()) work.samples else overlap + work.samples
                emitFinal(decodeFinal(audio), work.start, work.samples, overlap.isNotEmpty(), work.evidenceAt, work.ordinal)
            }
        }
    }

    private fun finalOverlap(begin: Long): FloatArray = when {
        interim == null -> FloatArray(0)
        adaptiveMediaInterim -> mediaBoundary.prefixFor(begin)
        else -> boundary
    }

    // Compute replay only after the preceding final has updated mediaBoundary.
    // Never speculate on previous text or change the contiguous-audio contract.
    private fun submitFinal(segment: FinalSegment) {
        val overlap = finalOverlap(segment.start)
        val audio = if (overlap.isEmpty()) segment.samples else overlap + segment.samples
        val lease = checkNotNull(recognizerTask)
        val task = FutureTask<Pair<String, String>?> {
            val started = System.nanoTime()
            try { if (ended) null else decodeFinalOnOwner(lease.get(), audio) }
            finally { backgroundWork.addAndGet((System.nanoTime() - started).coerceAtLeast(0L)) }
        }
        val work = FinalWork(task, segment, overlap.isNotEmpty())
        pendingFinal = work
        LocalModels.senseVoiceExecutor.execute {
            task.run()
            executor.execute {
                if (!ended && pendingFinal === work) attempt { completePendingFinal(wait = false) }
            }
        }
    }

    private fun completePendingFinal(wait: Boolean) {
        val work = pendingFinal ?: return
        if (!wait && !work.task.isDone) return
        pendingFinal = null
        val result = work.task.get()
        if (!ended) {
            val segment = work.segment
            emitFinal(result, segment.start, segment.samples, work.overlap, segment.evidenceAt, segment.ordinal)
            if (waitingFinals.isNotEmpty()) submitFinal(waitingFinals.removeFirst())
            // Legacy consumers still release a hypothesis only after its predecessor.
            if (!taggedCaptions && streamingPass != null && liveSize > 0) publishStreamingInterim(true)
        }
    }

    private fun emitFinal(result: Pair<String, String>?, segmentStart: Long, samples: FloatArray, overlap: Boolean, evidenceAt: Long, ordinal: Long) {
        rememberLanguage(result?.second, evidenceAt)
        // A previous final may disprove the tentative language of a stream already
        // warming up for the next segment. Never publish that stream afterwards.
        if (carriedLanguage && result?.second != "ko" &&
            (!taggedCaptions || !previewLanguage.canCarry(audioPosition))) {
            suppressStreamingPass()
            liveDecodedAt = (liveSize - adaptiveStep).coerceAtLeast(0)
        }
        if (result == null) {
            if (adaptiveMediaInterim) mediaBoundary.remember(segmentStart, samples, "")
            return
        }
        val (text, lang) = result
        val emitted = when {
            !overlap -> text
            adaptiveMediaInterim -> mediaBoundary.removeReplay(previousText, text)
            else -> CaptionText.stripRepeatedPrefix(previousText, text)
        }
        if (interim != null) {
            if (adaptiveMediaInterim) mediaBoundary.remember(segmentStart, samples, emitted)
            else boundary = samples.takeLast(minOf(OVERLAP_SAMPLES, samples.size)).toFloatArray()
        }
        if (emitted.isEmpty()) return
        previousText = emitted
        val begin = segmentStart * 1000 / 16000
        val callback = detectedSentence
        if (callback != null) callback(emitted, lang, ordinal)
        else sentence(emitted, begin, begin + samples.size * 1000L / 16000, "$task:${index++}", emptyList())
    }

    /** Returns null for empty results or a detected language outside the configured hints (noise is often read as zh). */
    private fun decode(samples: FloatArray): Pair<String, String>? {
        val lease = checkNotNull(recognizerTask)
        return LocalModels.senseVoiceExecutor.submit<Pair<String, String>?> { decodeOnOwner(lease.get(), samples) }.get()
    }

    private fun decodeFinal(samples: FloatArray): Pair<String, String>? {
        val lease = checkNotNull(recognizerTask)
        return LocalModels.senseVoiceExecutor.submit<Pair<String, String>?> {
            decodeFinalOnOwner(lease.get(), samples)
        }.get()
    }

    /** Only authoritative final work may use HTP; partials and language
     * checks still use the existing CPU recognizer and worker. */
    private fun decodeFinalOnOwner(recognizer: OfflineRecognizer, samples: FloatArray): Pair<String, String>? {
        val started = System.nanoTime()
        var backend = "cpu"
        try {
            if (taggedCaptions && BuildConfig.ASR_QNN_FINAL_TRIAL) {
                if (!QnnFinalTrial.supportedDevice()) backend = "cpu-device"
                else if (!QnnFinalTrial.accepts(samples.size)) backend = "cpu-length"
                else {
                    val trial = qnnTrial ?: QnnFinalTrial(context.applicationContext).also { qnnTrial = it }
                    val result = trial.decode(samples)
                    val usable = result?.takeIf { (text, lang) ->
                        text.isNotBlank() && lang in MEDIA_LANGUAGES &&
                            (allowed.isEmpty() || lang in allowed || ("ko" in allowed && text.any { it in '가'..'힣' }))
                    }
                    if (usable != null) {
                        backend = "htp-v73"
                        htpCount++
                        return usable
                    }
                    backend = if (result != null) "cpu-qnn-result" else trial.status
                }
            }
            // The original array includes overlap. Never truncate or substitute
            // a padded copy when the experiment cannot produce a valid final.
            return decodeOnOwner(recognizer, samples)
        } finally {
            if (taggedCaptions) {
                val elapsed = (System.nanoTime() - started).coerceAtLeast(0L) / 1_000_000
                finalLatencies[(finalCount % finalLatencies.size).toInt()] = elapsed
                finalCount++
                val n = minOf(finalCount, finalLatencies.size.toLong()).toInt()
                val ordered = finalLatencies.copyOf(n).sortedArray()
                val p95 = ordered[((95 * n + 99) / 100 - 1).coerceAtLeast(0)]
                finalTiming = "$backend · final=$elapsed ms · P95(last $n)=$p95 ms · HTP=$htpCount/$finalCount"
            }
        }
    }

    /** Called only on senseVoiceExecutor, including final decode and language checks. */
    private fun decodeOnOwner(recognizer: OfflineRecognizer, samples: FloatArray): Pair<String, String>? {
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples, 16000)
            recognizer.decode(stream)
            val result = recognizer.getResult(stream)
            val text = result.text.trim()
            val lang = result.lang.removePrefix("<|").removeSuffix("|>")
            if (text.isEmpty()) return null
            // The language tag can be wrong on noisy audio; Hangul text is still Korean speech.
            val hangul = "ko" in allowed && text.any { it in '가'..'힣' }
            if (allowed.isNotEmpty() && lang.isNotEmpty() && lang !in allowed && !hangul) return null
            return text to lang
        } finally { stream.release() }
    }

    private companion object {
        const val MAX_WAITING_CAPTION_FINALS = 2
        const val WINDOW = 512
        const val LEAD_WINDOWS = 8
        const val INTERIM_STEP = 16000
        const val MEDIA_FIRST_STEP = 10240 // 640 ms of 16 kHz audio
        const val MEDIA_QUEUE_LIMIT = 4000 // 250 ms of waiting audio
        const val MEDIA_MAX_STEP = 48000 // 3 s under sustained inference load
        const val STREAMING_BACKLOG_LIMIT = 16000 // 1 s waiting PCM: fall back for this utterance
        const val LANGUAGE_RECHECK_STEP = 64000 // 4 s; final language still comes from the full segment
        const val LANGUAGE_CHECK_WINDOW = 32000 // only recent 2 s for long-utterance language recheck
        const val REWRITE_MAX_AUDIO = 64000 // <=4 s whole-prefix acoustic correction
        const val REWRITE_INTERVAL = 32000 // 2 s minimum between confirmed-language checks
        const val KOREAN_PREVIEW_START_LIMIT = 32000 // do not replay a long old utterance to start a preview
        val MEDIA_LANGUAGES = setOf("ko", "en", "ja", "zh")
        const val MAX_LIVE = 16000 * 12
        const val MAX_QUEUED = 16000 * 8
        const val MAX_BACKLOG = 16000 * 15
        const val MAX_INTERIM = 16000 * 6
        const val OVERLAP_SAMPLES = 8000 // 0.5 s at 16 kHz
    }
}

/**
 * On-device streaming round: GTCRN denoising feeds the Korean zipformer continuously. Partial text is
 * reported on every change (it can still be corrected while the sentence goes on), and the endpoint rule
 * closes the sentence. Callbacks run on [LocalModels.executor].
 */
internal class StreamASR(private val context: Context, private val source: LocalModel<OnlineRecognizer>,
    /** Per-stream "language" option (Nemotron); null for single-language models. */
    private val language: String?,
    private val sentence: (String, Long, Long, String, List<SpeechWord>) -> Unit,
    private val failed: (String) -> Unit, private val completed: () -> Unit,
    private val interim: ((String) -> Unit)? = null,
    private val nativeActivity: ((Boolean) -> Unit)? = null,
    private val mediaPlayback: Boolean = false,
    private val rawPlayback: Boolean = false,
    private val mediaTranslationDrafts: Boolean = false,
    private val nativeVocabulary: List<String> = emptyList()) : SpeechRound {
    private val task = UUID.randomUUID().toString()
    private val executor = LocalModels.executor
    private val queued = AtomicInteger()
    private val workMeter = AsrWorkMeter(queued)
    override fun timing() = workMeter.snapshot()
    @Volatile private var ended = false
    @Volatile private var finishing = false
    // Executor-thread state.
    private var recognizer: OnlineRecognizer? = null
    private var stream: OnlineStream? = null
    private var denoiser: OnlineSpeechDenoiser? = null
    // Model input includes denoiser flush output and synthetic tail silence.
    // Source frames are the original 16 kHz PCM admitted to this round.
    private var sourceFrames = 0L
    private var fed = 0L
    private var sentenceStart = 0L
    private var nativeVad: Vad? = null
    private val nativeWindow = FloatArray(512)
    private var nativeWindowSize = 0
    private var nativeSpeaking = false
    private var nativeActivityPublished = false
    private var nativeLastVoiceEndFrame: Long? = 0L
    @Volatile private var nativeQuiet: NativeSpeechEndpoint.QuietEvidence? = null
    override fun nativeQuietEvidence() = nativeQuiet
    private var partial = ""
    private var index = 0
    // Caption segmentation: the model's blank-run endpoint is only a hint here.
    private val endpointing = mediaPlayback
    // Fixed-English translation should not accumulate an 18-second streaming segment:
    // retain the 8-second ceiling of the existing SenseVoice media route.
    private val endpoint = CaptionEndpoint(maxSegmentSeconds = if (mediaTranslationDrafts) 8f else 18f)
    private val mediaInterimGate = CaptionInterimGate()
    private val overlapChunks = ArrayDeque<FloatArray>()
    private var overlapSamples = 0
    private var dedupeTail = ""
    private var dedupeFromOverlap = false
    private var speechWindows = 0
    private var allWindows = 0

    override fun start() { executor.execute { if (!ended) attempt { prepare(); workMeter.prepared() } } }
    override fun canAcceptAudio() = !ended && !finishing && queued.get() < MAX_QUEUED
    override fun liveInputOverloaded() = !ended && !finishing && queued.get() >= MAX_QUEUED
    override fun append(samples: FloatArray) {
        if (ended || finishing) return
        check(queued.get() + samples.size <= MAX_BACKLOG) { "기기 ASR 대기 오디오가 15초를 넘어 이번 라운드를 중지했습니다" }
        workMeter.enqueued(samples.size)
        executor.execute {
            queued.addAndGet(-samples.size)
            if (!ended) attempt {
                val started = System.nanoTime()
                sourceFrames += samples.size
                prepare(); accept(denoiser?.run(samples, 16000)?.samples ?: samples)
                workMeter.processed(samples.size, started)
            }
        }
    }
    override fun finish() {
        if (ended || finishing) return
        finishing = true
        executor.execute {
            if (ended) return@execute
            attempt {
                prepare()
                // An explicit native turn must drain the same decoder state through
                // inputFinished(). A synthetic tail is not another live sentence boundary.
                val terminalDrain = nativeActivity != null && !mediaPlayback
                denoiser?.let { accept(it.flush().samples, terminalDrain) }
                // Trailing silence lets the last frames through the encoder before input ends.
                accept(FloatArray(TAIL), terminalDrain)
                val current = checkNotNull(stream); val model = checkNotNull(recognizer)
                current.inputFinished()
                while (model.isReady(current)) model.decode(current)
                val result = model.getResult(current)
                close(displayed(recognizedText(result)), result.ysProbs, result.tokens.size)
                ended = true; release(); completed()
            }
        }
    }
    override fun cancel() { if (!ended) { ended = true; executor.execute { release() } } }

    private fun attempt(work: () -> Unit) {
        try { work() } catch (error: Exception) {
            if (!ended) { ended = true; release(); failed("기기 ASR 실패: ${error.message ?: error.javaClass.simpleName}") }
        }
    }
    private fun prepare() {
        if (stream != null) return
        val model = recognizer ?: source.acquire(context).also { recognizer = it }
        if (!(mediaPlayback && rawPlayback) && denoiser == null) denoiser = LocalModels.denoiser(context)
        // Playback captions measure silence on the same VAD windows, so it is created for media too.
        if ((mediaPlayback || nativeActivity != null) && nativeVad == null) nativeVad = Vad(context.assets, VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig("voice-models/silero-vad.onnx", minSilenceDuration = 0.5f, maxSpeechDuration = 60f),
            sampleRate = 16000, numThreads = 1))
        val hotwords = if (nativeActivity != null && !mediaPlayback && nativeVocabulary.isNotEmpty())
            SpeechEnginePolicy.nativeHotwords(nativeVocabulary, LocalModels.trialVocabulary(model)) else ""
        // Blank uses the original no-context-graph path; never pass unsupported tokens.
        stream = (if (hotwords.isEmpty()) model.createStream() else model.createStream(hotwords)).also(::configure)
    }
    private fun release() {
        stream?.release(); stream = null
        nativeVad?.release(); nativeVad = null
        denoiser?.release(); denoiser = null
        if (recognizer != null) { recognizer = null; source.releaseUser() }
    }

    private fun observeVoice(samples: FloatArray) {
        val detector = nativeVad ?: return
        var first = 0
        while (first < samples.size) {
            val count = minOf(nativeWindow.size - nativeWindowSize, samples.size - first)
            samples.copyInto(nativeWindow, nativeWindowSize, first, first + count)
            nativeWindowSize += count; first += count
            if (nativeWindowSize == nativeWindow.size) {
                detector.acceptWaveform(nativeWindow); nativeWindowSize = 0
                val wasSpeaking = nativeSpeaking
                nativeSpeaking = detector.isSpeechDetected()
                if (nativeActivity != null && nativeSpeaking && !wasSpeaking) {
                    nativeQuiet = null; nativeLastVoiceEndFrame = null
                }
                while (!detector.empty()) {
                    if (nativeActivity != null && !finishing) {
                        val segment = detector.front()
                        val end = segment.start.toLong() + segment.samples.size
                        if (end in 1L..minOf(fed + first, sourceFrames))
                            nativeLastVoiceEndFrame = maxOf(nativeLastVoiceEndFrame ?: 0L, end)
                    }
                    detector.pop()
                }
                if (nativeActivity != null && !finishing) {
                    nativeQuiet = if (nativeSpeaking) null else nativeLastVoiceEndFrame?.let {
                        NativeSpeechEndpoint.QuietEvidence(it, minOf(fed + first, sourceFrames))
                    }
                }
                if (endpointing) {
                    endpoint.voice(nativeSpeaking, fed + first)
                    allWindows++
                    if (nativeSpeaking) speechWindows++
                }
                if (nativeSpeaking && !nativeActivityPublished) { nativeActivityPublished = true; nativeActivity?.invoke(true) }
            }
        }
    }

    private fun accept(samples: FloatArray, terminalDrain: Boolean = false) {
        if (samples.isEmpty()) return
        observeVoice(samples)
        val current = checkNotNull(stream); val model = checkNotNull(recognizer)
        current.acceptWaveform(samples, 16000); fed += samples.size
        rememberOverlap(samples)
        var decoded = false
        while (model.isReady(current)) { model.decode(current); decoded = true }
        // Do not publish a late interim or reset before the final inputFinished decode.
        // Ordinary queued source PCM still follows the live policy, even after finish() is queued.
        if (terminalDrain) {
            if (!nativeSpeaking && nativeActivityPublished) { nativeActivityPublished = false; nativeActivity?.invoke(false) }
            return
        }
        // Sherpa-ONNX 2.0.1 transducer GetResult reads decoder state, and
        // IsEndpoint reads processed frames / trailing blanks. Neither advances
        // on PCM admission alone. Reuse the playback fast path for all ordinary
        // streaming rounds. Explicit native activity also observes independent
        // VAD changes and must still evaluate its boundary on every input.
        if (nativeActivity == null && !decoded) return
        val result = model.getResult(current)
        val text = displayed(recognizedText(result))
        // A freshly decoded identical streaming hypothesis is valid agreement evidence once,
        // just like the SenseVoice media path. Original captions still suppress repeats.
        if (text.isNotEmpty() && (if (mediaTranslationDrafts) mediaInterimGate.offer(text to "en", false, decoded) else text != partial)) {
            partial = text; interim?.invoke(text)
        }
        val hinted = model.isEndpoint(current)
        // Explicit native speech shares the caption VAD evidence, but not playback
        // overlap, learned pauses, or synthetic sentence endings. A blank-token
        // run alone must not reset the decoder while the wearer is still speaking.
        val boundary = when {
            endpointing -> endpoint.decide(fed, hinted, text) != null
            nativeActivity != null -> NativeSpeechEndpoint.streamBoundary(hinted, nativeSpeaking, fed - sentenceStart)
            else -> hinted
        }
        if (boundary) {
            val emitted = close(text, result.ysProbs, result.tokens.size)
            startNextSegment(model, current, emitted)
        }
        if (!nativeSpeaking && nativeActivityPublished) { nativeActivityPublished = false; nativeActivity?.invoke(false) }
    }

    /** Removes the part of this hypothesis that only repeats the previous segment's overlap tail. */
    private fun displayed(text: String): String =
        if (dedupeFromOverlap) CaptionText.stripRepeatedPrefix(dedupeTail, text) else text

    /** Keeps the last 0.5 s fed to the stream so the next segment can start with it. */
    private fun rememberOverlap(samples: FloatArray) {
        if (!endpointing) return
        overlapChunks.addLast(samples.copyOf())
        overlapSamples += samples.size
        while (overlapChunks.size > 1 && overlapSamples - overlapChunks.first().size >= OVERLAP) {
            overlapSamples -= overlapChunks.removeFirst().size
        }
    }

    private fun overlapAudio(): FloatArray {
        val all = FloatArray(overlapSamples)
        var at = 0
        for (chunk in overlapChunks) { chunk.copyInto(all, at); at += chunk.size }
        return if (all.size <= OVERLAP) all else all.copyOfRange(all.size - OVERLAP, all.size)
    }

    /** Opens the next segment, re-feeding the boundary overlap so its first syllable is not lost. */
    private fun startNextSegment(model: OnlineRecognizer, current: OnlineStream, emitted: String) {
        model.reset(current); configure(current)
        partial = ""
        mediaInterimGate.reset()
        var start = fed
        if (endpointing && overlapSamples > 0) {
            val audio = overlapAudio()
            current.acceptWaveform(audio, 16000)
            start = fed - audio.size
            dedupeTail = emitted
            dedupeFromOverlap = emitted.isNotEmpty()
        } else {
            dedupeFromOverlap = false
        }
        sentenceStart = start
        endpoint.reset(start)
        speechWindows = 0; allWindows = 0
    }
    /** Sherpa v2.0.1 may remove spaces between Hangul in transducer result.text (#4128).
     * Reuse the caption restoration in explicit native turns too. Only token-evidenced
     * spaces may change; ordinary archive/backfill behavior remains unchanged.
     * Do not activate playback endpointing or overlap/deduplication for native speech. */
    private fun recognizedText(result: OnlineRecognizerResult): String =
        if (mediaPlayback || nativeActivity != null) CaptionText.restoreTokenSpacing(result.text, result.tokens)
        else result.text.trim()
    /** The language must be set before audio; set it again after each reset in case reset clears options. */
    private fun configure(stream: OnlineStream) { language?.let { stream.setOption("language", it) } }

    /** Ends the segment. @return the text the listener saw (empty when the noise gate dropped it). */
    private fun close(text: String, logProbs: FloatArray, tokenCount: Int): String {
        // A BGM stretch the decoder read as words has low VAD coverage and low token confidence.
        val speechRatio = if (allWindows > 0) speechWindows.toFloat() / allWindows else 1f
        val beginMS = minOf(sentenceStart, sourceFrames) / 16
        val endMS = minOf(fed, sourceFrames) / 16
        // Padding is valid model input, not recorded speech. Never publish a
        // range beyond the actual audio or invent a new padding-only sentence.
        val emitted = if (endMS > beginMS && text.isNotEmpty() && CaptionText.acceptLogProbs(text, logProbs, tokenCount, speechRatio)) text else ""
        if (emitted.isNotEmpty())
            sentence(emitted, beginMS, endMS, "$task:${index++}", emptyList())
        sentenceStart = fed; partial = ""
        speechWindows = 0; allWindows = 0
        return emitted
    }

    private companion object {
        const val MAX_QUEUED = 16000 * 8
        const val MAX_BACKLOG = 16000 * 15
        const val TAIL = 16000 * 6 / 10
        const val OVERLAP = 8000 // 0.5 s at 16 kHz
    }
}
