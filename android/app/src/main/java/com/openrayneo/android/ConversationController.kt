// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal data class VoiceRequest(val text: String, val context: String, val source: ConversationSource,
    val wakeId: String? = null, val forceDsh: Boolean = true, val recordId: String? = null, val sourceRevision: Int = 1, val backfill: Boolean = false,
    val hintContext: JSONObject? = null, val lastSpeechAt: Long = 0L, val segmentIds: List<String> = emptyList(),
    val replyCoachEligible: Boolean = false, val replyCoachContextEligible: Boolean = false) {
    // Main-thread request disposition, read by the worker after the posted callback returns.
    var retainInAgentContext = true
}

/** Original channels share one frame clock; each analysis lane owns its ASR and committed cursor. */
internal class ConversationController(private val context: Context, private val settings: AppSettings,
    private val changed: () -> Unit, private val capture: (ConversationSource, Boolean) -> Unit,
    private val request: (VoiceRequest) -> Boolean?, private val transcript: (SpeechSegment, ConversationSource) -> Unit,
    private val stopped: () -> Unit) {
    /** Unfinished ASR text of the current native wake (text, wake id), on the worker thread. */
    var partial: ((String, String) -> Unit)? = null
    // Closed-vocabulary failure boundary. Do not persist exception messages or speech.
    var failureObserved: ((ConversationSource, FailureStage) -> Unit)? = null
    enum class FailureStage { ASR, LIVE_UNAVAILABLE, CAPTURE_START, BACKLOG, PROCESSING, INPUT_LOSS,
        TRANSPORT, METADATA, RAW_WRITE, REPLAY, REPORTED }
    private val gate = VoiceGate()
    @Volatile private var gating = false
    /** Glasses speech flags (one per 20 ms frame) for always-on audio; ignored unless gating is on. */
    fun voiceActivity(frames: List<Boolean?>) {
        if (gating && state.running && !closing && !replaying) {
            val token = generation
            // The batch's flags arrive before its decoder emits PCM. Order them
            // with accepted PCM on the writer, not ahead of earlier round work.
            writer.post { if (token == generation) gate.offer(frames) }
        }
    }
    /** Main calls this after stopping the decoder. Its already delivered PCM
     * still owns the previous round's flags until the writer reaches this barrier. */
    fun voiceRoundBoundary() {
        val token = generation
        writer.post { if (token == generation) gate.clearFlags() }
    }
    private val power = context.getSystemService(android.os.PowerManager::class.java)
    private val battery = context.getSystemService(android.os.BatteryManager::class.java)
    private var resourcePauseReason: String? = null
    // Battery Saver is a background scheduling policy, not a hard ban on user-started live transcription.
    // Never silently switch transcript-only sessions to raw recording. Thermal/low-battery limits remain.
    private fun resourceConstraint(liveTranscriptOnly: Boolean = false): String? = when {
        power.currentThermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE -> "기기 온도가 높음"
        power.isPowerSaveMode && !liveTranscriptOnly -> "시스템 절전 모드"
        battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) in 1..10 && !battery.isCharging -> "휴대폰 배터리 10% 이하 · 충전 필요"
        else -> null
    }
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("conversation-processing").apply { start() }
    private val worker = Handler(thread.looper)
    private val writerThread = HandlerThread("conversation-audio-store").apply { start() }
    private val writer = Handler(writerThread.looper)
    // A written summary part is a whole-record commit (serialized, encrypted, written to its file).
    // On [worker] that work stood between a capture start or the next sentence and the thread that
    // serves them; a summary of an all-day record pays it once a minute.
    private val storeThread = HandlerThread("conversation-record-store").apply { start() }
    private val store = Handler(storeThread.looper)
    private val inference = Executors.newSingleThreadExecutor()
    private val queuedSamples = AtomicInteger()
    private companion object {
        val controllerOrder = RecordControllerOrder()
    }
    val repository = ConversationRepository.shared(context)
    private val ownership = controllerOrder.acquire()
    private var startupReady = false // Worker-owned; recovery cannot overtake an earlier controller.
    val recordings = MeetingAudioStore(context)
    val modePolicy = VoiceModePolicy(context)
    @Volatile var state = ConversationState(people = repository.people, records = repository.records,
        recovery = repository.recovery); private set
    @Volatile private var generation = 0
    val activityGeneration get() = generation
    @Volatile private var closing = false
    @Volatile private var disposed = false
    private var teardownDone = false // Worker-owned; terminal save precedes teardown.
    @Volatile private var deferredProcessing = false
    @Volatile private var savingAudio = false
    @Volatile private var transcriptOnly = false
    @Volatile private var transcriptInterrupted = false
    @Volatile private var captureIncomplete = false
    @Volatile private var nativeReinvokeAudioIncomplete = false
    @Volatile private var nativeReinvokeTranscriptIncomplete = false
    private var stopWriterReady = false // Worker-owned; every retention mode waits for the writer barrier.
    @Volatile private var rawWriteFailed = false
    // Worker-owned. Retry the final metadata snapshot once, not each queued segment.
    private var metadataFailed = false
    @Volatile private var initializedGeneration = -1
    // Main-thread opening ticket: record initialization is asynchronous, while
    // another genuine wake may arrive before capture has been started.
    private var nativeOpeningGeneration = -1
    private var nativeOpeningWake: String? = null
    @Volatile private var replaying = false
    @Volatile private var liveBackfill = false
    @Volatile private var samples = 0L // Frames per channel, never interleaved short count.
    private var captureChannels = 0
    private var enrollmentChannel = 1
    private var resamplers = List(2) { ConversationAudio() }
    private val engines = mutableMapOf<Int, SpeakerEngine>()
    private val activeASR = mutableMapOf<Int, SpeechRound>()
    private data class Round(val channel: Int, val baseFrame: Long, val wake: String?, var endFrame: Long? = null,
                             val watchdog: LocalAsrProgressWatchdog? = null)
    // Controller worker only. An automatic recovery never rotates engines or
    // repeatedly queues new work behind a possibly hung native model owner.
    private var watchdogRetryUsed = false
    private var watchdogHold = false
    private val watchdogHeldRecords = linkedSetOf<String>()
    private fun holdWatchdogRecord() {
        record?.id?.let { watchdogHeldRecords.add(it) }
        while (watchdogHeldRecords.size > 128) watchdogHeldRecords.remove(watchdogHeldRecords.first())
    }
    private fun localAsrFault(reason: String, holdForManualRecovery: Boolean = true) {
        // Retire live command context before cancelling the ASR callbacks.
        agentContextGeneration++; pendingAgent.clear(); dispatching = false
        if (state.source == ConversationSource.NATIVE) {
            rejectedNativeWake = roundId; resetNativeRecognition()
        }
        if (replaying || state.source == ConversationSource.NATIVE) {
            if (holdForManualRecovery) holdWatchdogRecord()
            replayFailed = replaying
            cancelASR(); deferredProcessing = true
            if (transcriptOnly) transcriptInterrupted = true
            fail(reason, generation, FailureStage.ASR)
        } else if (transcriptOnly) {
            pauseLive(reason)
        } else {
            if (watchdogRetryUsed) { watchdogHold = true; holdWatchdogRecord() }
            else watchdogRetryUsed = true
            pauseLive(reason)
            if (watchdogHold) markPending("$reason · 자동 복구 한도 도달 · 원본 저장 유지, 종료 후 직접 보충 가능")
        }
        if (closing && stopWriterReady) completeStop()
    }
    // A superseded native ASR round is still an archive owner, not a
    // live-question owner. Its failure must not cancel the newer wake.
    // Preserve the existing incompleteness marker even when raw audio was
    // retained; do not falsely claim that the missing transcript recovered.
    private fun retireOldNativeAsr(round: SpeechRound, info: Round): Boolean {
        if (state.source != ConversationSource.NATIVE || replaying ||
            info.wake == null || info.wake == roundId || activeASR[info.channel] === round) return false
        if (rounds[round] !== info) return false
        rounds.remove(round)
        nativeReinvokeTranscriptIncomplete = true
        round.cancel()
        if (closing && stopWriterReady && rounds.isEmpty()) completeStop()
        return true
    }

    private val asrWatchdog = object : Runnable {
        override fun run() {
            if (disposed) return
            try { tick() } catch (e: Exception) {
                android.util.Log.w("ConversationController", "ASR watchdog tick failed; will retry", e)
            }
            if (!disposed) worker.postDelayed(this, 2_000L)
        }
        private fun tick() {
            if (state.running && !closing && !captureIncomplete && state.mode != ConversationMode.ENROLL) {
                val now = android.os.SystemClock.elapsedRealtime()
                // A finishing round is no longer an audio input owner, but
                // it still owns its terminal callback and the pending agent gate.
                val stalled = rounds.entries.firstNotNullOfOrNull { (round, info) ->
                    val watchdog = info.watchdog ?: return@firstNotNullOfOrNull null
                    val meter = round.timing() ?: return@firstNotNullOfOrNull null
                    watchdog.check(now, meter)?.let { Triple(round, info, it) }
                }
                if (stalled != null) {
                    val (round, info, fault) = stalled
                    val reason = "채널 ${info.channel}: " + when (fault) {
                        LocalAsrProgressWatchdog.Fault.INITIALIZATION -> "기기 ASR 초기화 완료 미확인"
                        LocalAsrProgressWatchdog.Fault.PROCESSING -> "기기 ASR 입력 처리 진행 없음"
                        LocalAsrProgressWatchdog.Fault.FINALIZATION -> "기기 ASR 마지막 전사 완료 미확인"
                    }
                    if (!retireOldNativeAsr(round, info)) localAsrFault(reason)
                }
            }
        }
    }
    private val rounds = linkedMapOf<SpeechRound, Round>()
    private val laneStarts = mutableMapOf<Int, Long>()
    private val inputThrough = mutableMapOf<Int, Long>()
    private var asrEpoch = 0
    private val summarizer = ConversationSummarizer()
    private var config = JSONObject()
    /** Realtime two-channel only: silences channel 2 while channel 1 clearly carries the wearer's voice. Worker thread. */
    @Volatile private var selfGate: SelfVoiceGate? = null
    private var record: ConversationRecord? = null
    private var roundBaseMS = 0L
    private var roundId: String? = null
    private val pendingSentences = mutableListOf<SpeechSegment>()
    private val pendingAgent = mutableListOf<SpeechSegment>()
    // A sentence final is not necessarily a native assistant turn final. Keep
    // a bounded quiet window for adjacent finals and changing partials.
    // An expired wake must never become a later command just because
    // speaker attribution or an ASR callback eventually arrives.
    private var rejectedNativeWake: String? = null
    private var nativeBatchWake: String? = null
    private var nativeBatchStart = 0L
    private var nativeBatchChange = 0L
    private var nativeBatchSize = 0
    private var nativeBatchTimer: Runnable? = null
    // One fixed writer boundary for the existing endpoint candidate, not
    // another turn/session owner. All fields are controller-worker owned.
    private class NativeDrain {
        var throughFrame: Long? = null
        var confirmationQueued = false
        var confirmed = false
    }
    private var nativeDrain: NativeDrain? = null
    private var nativePartialPending = false
    private var nativePartialAt = 0L
    private var nativeFinalHoldUntil = 0L
    private val nativeSpeechChannels = mutableSetOf<Int>()
    private var nativeSpeechChangedAt = 0L
    private fun resetNativeRecognition() {
        resetNativeBatch(); nativePartialPending = false; nativePartialAt = 0L; nativeFinalHoldUntil = 0L
        nativeSpeechChannels.clear(); nativeSpeechChangedAt = 0L
    }
    private fun resetNativeBatch() {
        nativeBatchTimer?.let(worker::removeCallbacks); nativeBatchTimer = null
        nativeBatchWake = null; nativeBatchStart = 0L; nativeBatchChange = 0L; nativeBatchSize = 0
        nativeDrain = null
    }
    @Volatile private var agentContextGeneration = 0
    private var previous = emptyList<String>()
    private var previousReply = ""
    private var dispatching = false
    private var replayFailed = false
    private var replayReadComplete = false
    private var replayStartedFromBeginning = false
    private var tail: MeetingAudioStore.GrowingReader? = null
    private var tailSamples = 0L
    private var drainTimeout: Runnable? = null
    private var lastSummaryAt = 0L
    private var lastPublished = 0L
    private var nextBackfillAt = 0L
    private var enrollmentTarget: VoicePerson? = null
    private val manualSpeakers = mutableMapOf<String, String>()
    private var activeSummary: Triple<String, String, String>? = null
    // A failed disk commit must not cause automatic paid model calls every
    // maintenance tick. A successful explicit summary retry can resume them.
    @Volatile private var summaryWritesBlocked = false // Also read after a commit on the store thread.
    private val summaryJobs = ArrayDeque<Triple<String, String, String>>()
    // Worker-owned. Why the last attempt at a day's summary did not finish, so the maintenance tick
    // can ask again only when asking could go differently ([SummaryRetryLedger]).
    private val dayRetry = SummaryRetryLedger()
    // The same question for a finished record's own summary: one of these is asked for again by the
    // maintenance tick, in the order the records were finished ([RecordSummaryResume]).
    private val recordRetry = SummaryRetryLedger(SummaryRetryLedger.Scope.RECORD)
    // Records whose remaining tail this session undertook and has not written yet: the record-end
    // pass ran and stopped short, or the record stopped while its audio was still being read. Only
    // these (and records a pass already wrote part of) are summarized again automatically; the
    // archive's older records are not swept on the first tick after an update.
    private val owedTails = LinkedHashSet<String>()
    // Worker-owned. Which days the always-on archive speaks on, kept per record until that record
    // changes: the maintenance tick used to format the day of every utterance of every record and
    // rescan them for each candidate day (a year of recordings: about thirteen seconds every fifteen
    // seconds, on the thread a capture start waits behind) ([AlwaysOnDayIndex]).
    private val dayIndex = AlwaysOnDayIndex { day(it) }
    private fun engine(channel: Int): SpeakerEngine = engines.getOrPut(channel) {
        SpeakerEngine(context, { repository.people.filter { it.mergedInto == null } },
            { settings.read().optDouble("speakerThreshold", 0.7).toFloat() }, { begin, end -> classified(channel, begin, end) })
    }
    private fun fixedSelf(channel: Int) = SpeakerChannelPolicy.fixedSelf(record!!.channelPolicy, channel) && state.mode != ConversationMode.ENROLL
    private fun lanes() = 1..(record?.audioChannels ?: 1)
    private val maintenance = object : Runnable {
        override fun run() {
            if (disposed) return
            // One failing tick must not take the process down or end the loop: the tick is the only
            // thing that resumes paused backfill, retries summaries and drains the agent queue.
            try { tick() } catch (e: Exception) {
                android.util.Log.w("ConversationController", "maintenance tick failed; will retry", e)
            }
            if (!disposed) worker.postDelayed(this, 15_000)
        }
        private fun tick() {
            if (state.running && !closing) {
                val constraint = if (savingAudio || replaying || transcriptOnly)
                    resourceConstraint(liveTranscriptOnly = transcriptOnly && !replaying) else null
                if (constraint != null && replaying) { replayFailed = true; deferredProcessing = true; stop() }
                else if (constraint != null && transcriptOnly) {
                    pauseLive(constraint)
                } else if (constraint != null) {
                    if (!deferredProcessing || liveBackfill) pauseLive(constraint)
                    resourcePauseReason = constraint
                    publish(state.copy(status = "$constraint. 원본 오디오의 모든 채널은 계속 저장되며 복구 후 채널별로 보충합니다"))
                } else if (resourcePauseReason != null) { resourcePauseReason = null; if (!watchdogRetryUsed) nextBackfillAt = 0 }
                if (System.currentTimeMillis() - lastSummaryAt > 60_000 && SummaryDispatchPolicy.autoEnabled(settings.read().optString("memoryAutoSummary"))) {
                    record?.takeIf { it.segments.isNotEmpty() && !it.processingPending }?.let { lastSummaryAt = System.currentTimeMillis(); enqueueSummary(it.id, "rolling") }
                }
                if (constraint == null && deferredProcessing && !liveBackfill && !watchdogHold && savingAudio && captureChannels > 0 && queuedSamples.get() == 0 && System.currentTimeMillis() >= nextBackfillAt && SpeechRounds.ready(context,
                        if (state.source == ConversationSource.NATIVE || watchdogRetryUsed) config else settings.read())) resumeLive()
                drainAgent()
            } else if (!closing && state.modelReady) resumePending()
            scheduleRecordSummaries()
            if (!disposed) scheduleDaySummaries(false)
        }
    }
    init { ownership.whenReady { worker.post {
        if (disposed) return@post
        try {
            engine(1)
            var recoveryFailures = 0
            repository.records.filter { it.transcriptOnly && it.endedAt == null }.forEach { interrupted ->
                // A metadata recovery failure is not a speaker model load failure.
                // Continue opening other records and keep the interrupted snapshot.
                try {
                    repository.save(interrupted.copy(endedAt = interrupted.segments.maxOfOrNull { interrupted.endTimeOf(it) } ?: interrupted.createdAt,
                        audioSamples = 0L, audioPending = false, processingPending = false, transcriptIncomplete = true))
                } catch (_: Exception) { recoveryFailures++ }
            }
            repository.records.filter { it.audioPending && !it.transcriptOnly }.forEach { interrupted ->
                // One unreadable recording is not an ASR model failure. Leave its
                // audioPending flag and ciphertext intact; never mark it recovered.
                try {
                    val id = interrupted.audioId ?: interrupted.id
                    // A missing ciphertext can never be recovered later. Keeping the
                    // pending flag would hide the saved transcript from summaries and
                    // memory forever, so report the lost audio instead of waiting.
                    val audioPresent = recordings.hasAudio(id)
                    val count = recordings.recover(id)
                    val channels = if (count > 0) recordings.channelCount(id) else interrupted.audioChannels
                    // The recovered audio can end before a transcript that was already saved.
                    val endedAt = interrupted.endedAt ?: maxOf(
                        interrupted.timelineAt((count * 1000 / 16000 - 1).coerceAtLeast(0)) + 1,
                        interrupted.segments.maxOfOrNull(interrupted::endTimeOf) ?: interrupted.createdAt)
                    repository.save(interrupted.copy(audioSamples = count, audioChannels = channels,
                        channelPolicy = if (interrupted.channelPolicy == "pending_actual_channels") SpeakerChannelPolicy.policy(interrupted.source, channels) else interrupted.channelPolicy,
                        audioPending = false, processingPending = count > 0, endedAt = endedAt,
                        audioIncomplete = interrupted.audioIncomplete || !audioPresent,
                        // A recording that never stopped cannot be completed from audio
                        // that no longer exists. Mark the cut-off transcript instead of
                        // presenting it as finished to summaries and memory.
                        transcriptIncomplete = interrupted.transcriptIncomplete || (!audioPresent && interrupted.endedAt == null)))
                } catch (_: Exception) {
                    recoveryFailures++
                }
            }
            publish(state.copy(modelReady = true, records = repository.records, people = repository.people,
                error = if (recoveryFailures > 0) "녹음 $recoveryFailures 건 복구 보류 · 원본 파일을 유지했습니다" else null,
                recordError = recoveryFailures > 0)); worker.post(maintenance); worker.post(asrWatchdog)
        } catch (error: Exception) { publish(state.copy(error = "음성 모델 로드 실패: ${error.message}", recordError = true)) }
        finally { startupReady = true }
    } } }
    @Synchronized fun start(mode: ConversationMode, source: ConversationSource, target: VoicePerson? = null, wakeId: String? = null) {
        check(!disposed) { "기록 서비스가 종료되었습니다" }
        check(!state.running && !closing) { "먼저 현재 기록을 중지하세요" }; check(state.modelReady) { state.error ?: "음성 모델이 아직 준비되지 않음" }
        val saved = settings.read()
        val native = source == ConversationSource.NATIVE && mode != ConversationMode.ENROLL
        val cfg = if (native) SpeechEnginePolicy.nativeConfig(saved) else saved
        if (native && SpeechEnginePolicy.nativeOverride(saved.optString(SpeechEnginePolicy.NATIVE_ENGINE_KEY)) != null)
            check(SpeechRounds.ready(context, cfg)) { SpeechRounds.missing(cfg) }
        val only = AudioRetentionPolicy.transcriptOnly(cfg.optString("audioRetention"), mode == ConversationMode.ENROLL)
        if (only) {
            check(SpeechRounds.model(cfg) != null) { "원본 음성 미보존 모드는 기기 내장 ASR을 선택해야 합니다" }
            check(SpeechRounds.ready(context, cfg)) { SpeechRounds.missing(cfg) }
            resourceConstraint(liveTranscriptOnly = true)?.let { reason ->
                error("기기 보호로 기록 시작 불가: $reason. " +
                    if (power.currentThermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE)
                        "휴대폰이 식은 후 다시 시작하세요." else "휴대폰을 충전한 후 다시 시작하세요.")
            }
        }
        transcriptOnly = only; transcriptInterrupted = false; captureIncomplete = false
        nativeReinvokeAudioIncomplete = false; nativeReinvokeTranscriptIncomplete = false
        val token = ++generation
        nativeOpeningGeneration = if (source == ConversationSource.NATIVE) token else -1
        nativeOpeningWake = if (source == ConversationSource.NATIVE) wakeId else null
        gating = source == ConversationSource.ALWAYS_ON && cfg.optString("glassesVoiceGate", "true") != "false"
        writer.post { gate.reset() }
        publish(state.copy(activeRecord = null, running = true, stopping = false, reprocessing = false, liveTranscriptOnly = only, mode = mode, source = source, segments = emptyList(), error = null, recordError = false,
            status = if (mode == ConversationMode.ENROLL) "등록은 지정 채널의 본인 목소리만 수집합니다" else if (only) "기기 내장 전사 · 원본 음성 미보존" else if (source == ConversationSource.REALTIME) "2채널 유지: 채널 1은 기본 본인, 채널 2는 별도 식별" else "혼합/단일 채널 오디오는 전체 화자 식별",
            enrollmentSeconds = 0f, enrollmentReady = false, enrollmentCanConfirm = false, enrollmentTotalSeconds = 0f, decodedSeconds = 0.0))
        worker.post {
            stopWriterReady = false; rawWriteFailed = false; metadataFailed = false
            watchdogRetryUsed = false; watchdogHold = false
            config = cfg; samples = 0; captureChannels = 0; roundBaseMS = 0; roundId = wakeId; rejectedNativeWake = null
            selfGate = selfGateFor(source, mode, cfg)
            liveBackfill = false; replaying = false; replayFailed = false; tail?.close(); tail = null; cancelASR()
            resourcePauseReason = if (mode == ConversationMode.ENROLL) null else resourceConstraint(liveTranscriptOnly = only)
            deferredProcessing = mode != ConversationMode.ENROLL && (!SpeechRounds.ready(context, cfg) || resourcePauseReason != null)
            pendingSentences.clear(); pendingAgent.clear(); resetNativeRecognition(); dispatching = false; manualSpeakers.clear(); laneStarts.clear(); inputThrough.clear()
            resamplers = List(2) { ConversationAudio() }; enrollmentTarget = target
            record = ConversationRecord(mode = mode, source = source, audioAnchors = listOf(AudioAnchor(0, System.currentTimeMillis())),
                channelPolicy = "pending_actual_channels", audioPending = mode != ConversationMode.ENROLL && !only,
                processingPending = AudioRetentionPolicy.backfillPending(only, deferredProcessing), transcriptOnly = only)
            savingAudio = mode != ConversationMode.ENROLL && !only
            val persisted = persistActiveRecord()
            initializedGeneration = token
            if (!persisted) return@post
            main.post { if (!disposed && token == generation && state.running && !closing) {
                // A native live question cannot be answered by historical backfill.
                // Refuse the capture before sending type2 if live recognition is unavailable,
                // regardless of whether the user permits raw audio retention.
                if ((only || native) && deferredProcessing) fail(resourcePauseReason?.let { "기기 보호로 전사 시작 불가: $it" }
                    ?: "실시간 음성 인식을 시작할 수 없습니다", token, FailureStage.LIVE_UNAVAILABLE)
                else try {
                    if (source == ConversationSource.NATIVE) {
                        val latestWake = nativeOpeningWake
                        nativeOpeningGeneration = -1; nativeOpeningWake = null
                        // Initialization is now complete. Queue the normal round
                        // barrier before enabling the decoder/transport, so its
                        // first PCM cannot overtake the latest wake's round ID.
                        if (latestWake != wakeId) nextRound(latestWake)
                    }
                    capture(source, true)
                } catch (error: Exception) { fail(error.message ?: "음성 수신 시작 실패", token, FailureStage.CAPTURE_START) }
            } }
        }
    }
    /** Main-thread only, before the initial physical capture callback. */
    fun retargetOpeningNativeWake(wake: String): Boolean {
        if (disposed || closing || !state.running || state.source != ConversationSource.NATIVE ||
            nativeOpeningGeneration != generation) return false
        nativeOpeningWake = wake
        return true
    }
    private fun prepareChannels(channels: Int, recovering: Boolean = false) {
        enrollmentChannel = if (config.optInt("audioChannel", 1) == 2 && channels == 2) 2 else 1
        val old = record!!
        val policy = if (recovering) old.channelPolicy else SpeakerChannelPolicy.policy(state.source, channels)
        record = old.copy(audioChannels = channels, channelPolicy = policy)
        // The first authorized PCM already established the actual channel count.
        // Start the same local ASR rounds now, before speaker setup and the
        // channel metadata commit, so model preparation can overlap that work.
        // The initial durable record and raw writer gates remain unchanged;
        // process() still appends PCM only after prepareChannels returns.
        if (!recovering && state.source == ConversationSource.NATIVE &&
            state.mode != ConversationMode.ENROLL && !closing && !deferredProcessing &&
            roundId != null && SpeechRounds.model(config) != null) {
            try {
                for (channel in 1..channels) {
                    if (activeASR[channel] == null) startASR(channel, laneStarts[channel] ?: roundBaseMS * 16)
                }
            } catch (error: Exception) {
                localAsrFault("기기 ASR 초기화 실패: ${error.message ?: error.javaClass.simpleName}")
            }
        }
        if (policy == SpeakerChannelPolicy.DUAL_SELF && state.mode != ConversationMode.ENROLL) repository.ensureSelf()
        val needed = if (state.mode == ConversationMode.ENROLL) listOf(enrollmentChannel) else (1..channels).filterNot(::fixedSelf)
        engines.keys.filter { it !in needed }.toList().forEach { engines.remove(it)?.close() }
        needed.forEach { channel -> engine(channel).reset(laneStarts[channel]?.times(1000)?.div(16000) ?: 0,
            meeting = true, enrollment = state.mode == ConversationMode.ENROLL, labelPrefix = "c$channel:R$asrEpoch-") }
        saveRecord()
    }
    // Admit audio and enqueue its writer task under the same monitor as stop().
    // Previously an accept could pass the closing check, then enqueue after finish().
    fun acceptsLiveInput(): Boolean =
        state.running && !closing && !replaying && !disposed && !rawWriteFailed && initializedGeneration == generation

    @Synchronized fun accept(left: ShortArray, right: ShortArray) {
        if (!state.running || replaying || rawWriteFailed || initializedGeneration != generation) return
        if (closing) {
            // Already admitted voice PCM can reach the consumer while the
            // hard stop is waiting for the decoder monitor. It is not saved.
            if ((state.source == ConversationSource.ALWAYS_ON || state.source == ConversationSource.NATIVE) &&
                !state.reprocessing && (left.isNotEmpty() || right.isNotEmpty())) {
                captureIncomplete = true
                if (transcriptOnly) transcriptInterrupted = true
            }
            return
        }
        val token = generation
        writer.post {
            if (token != generation || rawWriteFailed || (transcriptOnly && deferredProcessing)) return@post
            val count = if (right.isEmpty()) 1 else 2
            try {
                if (captureChannels == 0) {
                    captureChannels = count
                    if (savingAudio) try { recordings.start(record!!.id, count) }
                    catch (_: Exception) { failRawWrite("시작", token); return@post }
                    worker.post {
                        if (token == generation) try { prepareChannels(count) }
                        catch (error: Exception) {
                            deferredProcessing = true
                            val reason = "음성 채널 초기화 실패: ${error.message ?: error.javaClass.simpleName}"
                            if (state.mode == ConversationMode.ENROLL) fail(reason, token, FailureStage.PROCESSING) else pauseLive(reason)
                        }
                    }
                }
                check(captureChannels == count) { "같은 기록 안에서 수신 채널이 바뀌었습니다. 기록을 다시 시작하세요" }
                val pcm = ConversationPCM(if (count == 2) listOf(resamplers[0].convert(left), resamplers[1].convert(right)) else listOf(resamplers[0].convert(left)))
                val start = samples
                if (savingAudio) try { recordings.appendChannels(pcm) }
                catch (_: Exception) { failRawWrite("쓰기", token); return@post }
                // Only the live ASR/speaker path is gated; the saved recording stays raw for later backfill.
                val live = if (gating) gate.apply(pcm) else pcm
                samples += pcm.frames
                val queued = queuedSamples.addAndGet(pcm.frames)
                if (queued > 240_000 && (transcriptOnly || state.source == ConversationSource.NATIVE)) {
                    queuedSamples.addAndGet(-pcm.frames)
                    deferredProcessing = true
                    // The existing backlog limit is a live-question failure,
                    // not authorization to execute an incomplete transcript later.
                    fail(if (transcriptOnly) "전사 대기 오디오가 15초를 초과했습니다. 원본 음성이 없어 누락 구간을 복구할 수 없습니다"
                        else "음성 질문 처리 지연으로 중단했습니다. 원본은 보존되며 다시 질문할 수 있습니다", token, FailureStage.BACKLOG)
                    return@post
                }
                if (queued > 240_000 && savingAudio) deferredProcessing = true
                if (deferredProcessing || liveBackfill) {
                    queuedSamples.addAndGet(-pcm.frames)
                    if (!liveBackfill && System.currentTimeMillis() - lastPublished > 1_000) worker.post { if (!watchdogHold) markPending("모든 채널의 원본 오디오를 저장했습니다. 나중에 채널별로 보충합니다") }
                } else worker.post {
                    try { if (token == generation && !deferredProcessing) process(live, start) }
                    catch (error: Exception) { if (savingAudio) pauseLive(error.message ?: "음성 처리 보충 대기") else fail(error.message ?: if (transcriptOnly) "기기 내장 전사 실패" else "등록 실패", token, FailureStage.PROCESSING) }
                    finally { queuedSamples.addAndGet(-pcm.frames) }
                }
                if (System.currentTimeMillis() - lastPublished > 1_000) { lastPublished = System.currentTimeMillis()
                    publish(state.copy(decodedSeconds = samples / 16000.0, voiceGate = gate.summary().ifEmpty { selfGate?.summary().orEmpty() })) }
            } catch (error: Exception) { fail(error.message ?: "원본 오디오 저장 실패", token, FailureStage.PROCESSING) }
        }
    }
    private fun process(input: ConversationPCM, startFrame: Long) {
        val pcm = selfGate?.takeIf { input.channels.size == 2 }?.apply(input) ?: input
        if (state.mode == ConversationMode.ENROLL) {
            engine(enrollmentChannel).accept(pcm.channels[enrollmentChannel - 1])
            val result = engine(enrollmentChannel).enrollment()
            publish(state.copy(enrollmentSeconds = result.seconds, enrollmentReady = result.ready, enrollmentCanConfirm = result.confirmationVectors.isNotEmpty(),
                enrollmentTotalSeconds = result.totalSeconds, status = result.message)); return
        }
        pcm.channels.forEachIndexed { index, data ->
            val channel = index + 1
            val first = ((laneStarts[channel] ?: (roundBaseMS * 16)) - startFrame).coerceIn(0, data.size.toLong()).toInt()
            if (first == data.size) return@forEachIndexed
            val begin = startFrame + first; val selected = if (first == 0) data else data.copyOfRange(first, data.size)
            try {
                if (activeASR[channel] == null) startASR(channel, begin)
                if (transcriptOnly) check(activeASR[channel]?.canAcceptAudio() == true) { "기기 내장 ASR이 입력을 받지 못합니다" }
                activeASR[channel]?.let { round ->
                    round.append(selected)
                    rounds[round]?.watchdog?.admit(selected.size, android.os.SystemClock.elapsedRealtime())
                }
            } catch (error: Exception) {
                if (SpeechRounds.model(config) == null) throw error
                localAsrFault("채널 $channel: ${error.message ?: "기기 ASR 입력 실패"}")
                return
            }
            inputThrough[channel] = startFrame + data.size
            if (!fixedSelf(channel)) engine(channel).accept(selected)
        }
        drainSentences()
    }
    private fun cancelASR() {
        asrEpoch++; rounds.keys.forEach { it.cancel() }; rounds.clear(); activeASR.clear()
    }
    private fun startASR(channel: Int, baseFrame: Long) {
        val token = generation; val epoch = asrEpoch; val wake = roundId
        val info = Round(channel, baseFrame, wake, watchdog = if (SpeechRounds.model(config) != null)
            LocalAsrProgressWatchdog(android.os.SystemClock.elapsedRealtime()) else null)
        lateinit var round: SpeechRound
        // A finishing round may still contribute its final transcript. Once
        // removed from rounds, neither a duplicate terminal event nor delayed
        // text belongs to this record, even within the same generation/epoch.
        fun registered() = token == generation && epoch == asrEpoch && rounds[round] === info
        round = SpeechRounds.create(context, config, { text, begin, end, _, words -> worker.post {
            if (registered() && state.running) {
                val base = baseFrame * 1000 / 16000
                if (state.source == ConversationSource.NATIVE && wake != null && wake == roundId) {
                    nativeDrain = null
                    nativePartialPending = false
                    // Streaming recognizers also finalize at a maximum length
                    // (15s zipformer/nemotron, 12s SenseVoice). A forced cut
                    // can occur while the wearer is still speaking. Allow
                    // the next interim/final to arrive rather than executing it.
                    val cap = when (SpeechRounds.engine(config)) {
                        "local" -> 11_500L
                        "stream", "stream72", "stream174", "nemotron" -> 14_500L
                        else -> Long.MAX_VALUE
                    }
                    nativeFinalHoldUntil = if (end - begin >= cap)
                        android.os.SystemClock.elapsedRealtime() + 2_000L else 0L
                }
                val id = "${record!!.id}:c$channel:${base + begin}:${base + end}"
                pendingSentences.removeAll { it.id == id }
                pendingSentences += SpeechSegment(id, base + begin, base + end, text, roundId = wake, sourceChannel = channel,
                    words = words.map { it.copy(beginMS = base + it.beginMS, endMS = base + it.endMS) })
                drainSentences()
            }
        } }, { message -> worker.post {
            if (!registered()) return@post
            if (retireOldNativeAsr(round, info)) return@post
            rounds.remove(round)
            if (activeASR[channel] === round) activeASR.remove(channel)
            if (info.watchdog != null) localAsrFault("채널 $channel: $message")
            else if (replaying) { replayFailed = true; deferredProcessing = true; nextBackfillAt = System.currentTimeMillis() + 60_000; stop() }
            else { pauseLive("채널 $channel: $message"); if (closing && stopWriterReady) completeStop() }
        } }, { worker.post {
            if (registered()) {
                rounds.remove(round)
                drainSentences()
                val end = info.endFrame
                val localEnd = if (fixedSelf(channel)) inputThrough[channel] ?: 0 else engine(channel).analyzedThroughMS * 16
                if (end != null && localEnd >= end && pendingSentences.none { it.sourceChannel == channel && it.endMS * 16 <= end }) commitCursor(channel, end)
                if (closing && rounds.isEmpty() && stopWriterReady) completeStop()
                else if (activeASR[channel] === round) { activeASR.remove(channel); if (liveBackfill) pauseLive("채널 $channel 이번 라운드 종료, 잠시 후 계속 따라잡습니다") }
                drainAgent()
            }
        } }, if (state.source != ConversationSource.NATIVE || wake == null) null else { text -> worker.post {
            // A draining round may commit a final, but only the active wake's
            // current input owner can extend its interim or endpoint state.
            if (registered() && state.running && wake == roundId && activeASR[channel] === round) {
                if (text.isNotBlank()) {
                    nativeDrain = null
                    nativePartialPending = true
                    nativePartialAt = android.os.SystemClock.elapsedRealtime()
                    if (nativeBatchWake == wake) nativeBatchChange = nativePartialAt
                    drainAgent()
                }
                if (!disposed) partial?.invoke(text, wake)
            }
        } }, if (state.source != ConversationSource.NATIVE || wake == null) null else { speaking -> worker.post {
            if (registered() && state.running && wake == roundId && activeASR[channel] === round) {
                val changed = if (speaking) nativeSpeechChannels.add(channel) else nativeSpeechChannels.remove(channel)
                if (changed) {
                    nativeDrain = null
                    nativeSpeechChangedAt = android.os.SystemClock.elapsedRealtime()
                    if (nativeBatchWake == wake) nativeBatchChange = nativeSpeechChangedAt
                    drainAgent()
                }
            }
        } }, nativeVocabulary = if (state.source == ConversationSource.NATIVE && wake != null && !replaying && !liveBackfill)
            SpeechEnginePolicy.nativeVocabulary(config) else emptyList())
        rounds[round] = info; activeASR[channel] = round; round.start()
    }
    private fun commitCursor(channel: Int, frames: Long) {
        val old = record ?: return
        record = old.copy(processingCursors = old.processingCursors + (channel.toString() to maxOf(old.completedFrames(channel), frames)))
        saveRecord()
    }
    private fun finishRounds() {
        val now = android.os.SystemClock.elapsedRealtime()
        activeASR.forEach { (channel, round) ->
            rounds[round]?.let {
                it.endFrame = inputThrough[channel] ?: it.baseFrame
                it.watchdog?.beginFinish(now)
            }
            round.finish()
        }
        activeASR.clear()
    }
    fun nextRound(wakeId: String? = null, receivedAt: Long = System.currentTimeMillis()) {
        val token = generation
        writer.post { val base = samples; worker.post {
            if (token != generation || !state.running || closing) return@post
            record = record?.let { it.copy(audioAnchors = it.audioAnchors.filter { a -> a.offsetMS != base / 16 } + AudioAnchor(base / 16, receivedAt),
                audioIncomplete = it.audioIncomplete || nativeReinvokeAudioIncomplete,
                transcriptIncomplete = it.transcriptIncomplete || nativeReinvokeTranscriptIncomplete) }; saveRecord()
            if (liveBackfill) return@post
            // Retire the old native execution context before flushing its
            // archived sentences. A late main-thread request result must not
            // requeue the prior question into the new turn.
            if (state.source == ConversationSource.NATIVE && wakeId != roundId) {
                agentContextGeneration++; dispatching = false
                roundId = wakeId
                if (wakeId != rejectedNativeWake) rejectedNativeWake = null
                resetNativeRecognition()
                pendingAgent.removeAll { it.roundId != wakeId }
            }
            engines.values.forEach { it.beginRound(base / 16) }; drainSentences(); finishRounds(); roundId = wakeId; roundBaseMS = base / 16
            lanes().forEach { laneStarts[it] = base }
        } }
    }
    fun endRound() {
        val token = generation
        writer.post { worker.post {
            if (token == generation && state.running && !closing && !liveBackfill) {
                engines.values.forEach { it.flush() }; drainSentences(); finishRounds(); drainAgent()
            }
        } }
    }
    /** Decoder loss is before the raw writer; backfill cannot recover it.
     * Latch synchronously even if a stop is already being finalized. */
    @Synchronized fun captureInputLoss(message: String, expectedSource: ConversationSource? = null) {
        // A replay can be published before its worker sets replaying. It never
        // owns live audio, including during initialization or terminal drain.
        if (!state.running || state.reprocessing || replaying || disposed ||
            initializedGeneration != generation || (expectedSource != null && state.source != expectedSource)) return
        val token = generation
        captureIncomplete = true
        if (transcriptOnly) transcriptInterrupted = true
        main.post {
            if (token == generation && state.running && !closing) fail(message, token, FailureStage.INPUT_LOSS)
        }
    }
    /** Native reinvocation discarded un-decoded packets from the superseded wake.
     * Record history incompleteness only; never set captureIncomplete or fail the new wake. */
    @Synchronized fun noteNativeReinvokeGap() {
        if (!state.running || replaying || disposed) return
        if (transcriptOnly) nativeReinvokeTranscriptIncomplete = true else nativeReinvokeAudioIncomplete = true
    }
    @Synchronized fun transportError(message: String, expectedSource: ConversationSource) {
        // A delayed control-write failure from another transport or a retired
        // capture must not fail the current record or an offline retranscription.
        if (!state.running || closing || state.reprocessing || replaying || disposed ||
            initializedGeneration != generation || state.source != expectedSource) return
        fail(message, generation, FailureStage.TRANSPORT)
    }
    fun report(message: String) {
        failureObserved?.invoke(state.source, FailureStage.REPORTED)
        publish(state.copy(error = message, recordError = true))
    }
    private fun classified(channel: Int, begin: Long, end: Long) {
        if (state.mode == ConversationMode.ENROLL) return
        val old = record ?: return
        val source = engines[channel] ?: return
        val mapping = old.speakerPeople.toMutableMap()
        source.speakerSamples().forEach { (label, vectors) -> if (label !in mapping) {
            val evidence = source.evidence.firstOrNull { it.speaker == label && it.embedding != null && !it.mixed }
            val match = evidence?.let { source.assignment(it.beginMS, it.endMS) }
            mapping[label] = match?.personId ?: repository.rememberUnnamed(vectors).id
        } }
        record = old.copy(speakerPeople = mapping, speakerSamples = old.speakerSamples + source.speakerSamples())
    }
    private fun drainSentences() {
        val ready = pendingSentences.filter { sentence ->
            val channel = sentence.sourceChannel
            sentence.endMS * 16 <= if (fixedSelf(channel)) inputThrough[channel] ?: 0 else engine(channel).analyzedThroughMS * 16
        }.sortedWith(compareBy({ it.beginMS }, { it.sourceChannel }))
        if (ready.isEmpty()) { drainAgent(); return }
        // All these sentences are already ready in this worker turn. Commit
        // one snapshot, without adding a debounce or delaying a single final.
        val old = record ?: return
        val knownIds = old.segments.mapTo(HashSet()) { it.id }
        val added = mutableListOf<SpeechSegment>()
        val cursors = old.processingCursors.toMutableMap()
        ready.forEach { sentence ->
            val channel = sentence.sourceChannel; val channelSelf = fixedSelf(channel)
            val self = if (channelSelf) repository.ensureSelf() else null
            val groups = mutableListOf<SpeechSegment>()
            val precise = sentence.words.isNotEmpty() && sentence.words.joinToString("") { it.text } == sentence.text && sentence.words.all { it.endMS > it.beginMS }
            val units = if (precise) sentence.words.mapIndexed { i, word -> sentence.copy(id = "${sentence.id}:$i", text = word.text, beginMS = word.beginMS, endMS = word.endMS, words = listOf(word)) } else listOf(sentence)
            units.forEach { unit ->
                val match = if (channelSelf) SpeakerEngine.Assignment(speaker = "c1:本人", personId = self!!.id, stable = true, reason = "2채널 정책: 채널 1은 기본 본인")
                    else engine(channel).assignment(unit.beginMS, unit.endMS, wordLevel = precise)
                val manual = manualSpeakers[match.speaker]
                val person = manual ?: match.personId ?: record!!.speakerPeople[match.speaker].takeIf { match.stable && !match.mixed }
                val basis = when { manual != null -> "manual"; channelSelf -> "channel1_default_self"; match.mixed -> "mixed"; person != null -> "voiceprint"; else -> "unknown" }
                val attributed = unit.copy(speaker = if (match.mixed) "c$channel:混合" else match.speaker, personId = if (match.mixed) null else person,
                    stable = match.stable, mixed = match.mixed, candidates = match.candidates, matchScore = match.score, matchReason = match.reason, identityBasis = basis,
                    timelineAt = record!!.timelineAt(unit.beginMS), timelineEndAt = record!!.timelineAt((unit.endMS - 1).coerceAtLeast(unit.beginMS)) + 1,
                    timeBasis = if (record!!.audioAnchors.isEmpty()) "legacy-estimate" else "received", processingMode = if (replaying || liveBackfill) "backfill" else "live")
                val last = groups.lastOrNull()
                if (precise && last != null && last.speaker == attributed.speaker && last.personId == attributed.personId && last.mixed == attributed.mixed && record!!.anchorAt(last.beginMS) == record!!.anchorAt(attributed.beginMS))
                    groups[groups.lastIndex] = last.copy(text = last.text + attributed.text, endMS = attributed.endMS, words = last.words + attributed.words, timelineEndAt = attributed.timelineEndAt)
                else groups += attributed
            }
            groups.forEach { segment ->
                if (knownIds.add(segment.id)) {
                    added += segment
                    val key = channel.toString()
                    cursors[key] = maxOf(cursors[key] ?: old.completedFrames(channel), segment.endMS * 16)
                }
            }
        }
        pendingSentences.removeAll(ready.toSet())
        if (added.isNotEmpty()) {
            record = old.copy(segments = (old.segments + added).sortedWith(compareBy({ it.beginMS }, { it.sourceChannel })), summaryStale = true,
                processingPending = replaying || old.processingPending, processingCursors = cursors)
            // A batch is visible to the UI and Agent only after its single
            // encrypted metadata commit succeeds. Failed saves keep the
            // existing final-attempt recovery path.
            if (saveRecord()) {
                val token = generation; val source = state.source
                added.forEach { segment ->
                    if (!replaying) main.post { if (!disposed && token == generation && state.running && !rawWriteFailed) transcript(segment, source) }
                    if ((!watchdogRetryUsed || segment.processingMode != "backfill") &&
                        (source != ConversationSource.NATIVE || segment.roundId == roundId)) pendingAgent += segment
                }
            }
        }
        drainAgent()
    }
    private fun persistActiveRecord(finalAttempt: Boolean = false): Boolean {
        val old = record ?: return false
        if (old.mode == ConversationMode.ENROLL) return true
        if (metadataFailed && !finalAttempt) return false
        return try {
            // Speech only: a summary part written since this copy was taken belongs to the archive.
            record = repository.saveSpeech(old)
            true
        } catch (_: Exception) {
            metadataFailed = true
            fail("기록 정보 저장 실패 · 저장 공간과 기기 상태를 확인하세요", generation, FailureStage.METADATA)
            false
        }
    }
    private fun saveRecord(finalAttempt: Boolean = false): Boolean {
        if (!persistActiveRecord(finalAttempt)) return false
        publish(state.copy(segments = record!!.segments, records = repository.records, people = repository.people, activeRecord = record))
        return true
    }
    // Controller worker only. Wait for the fixed endpoint boundary, not
    // an empty moving queue: continuous silent PCM may always leave a chunk
    // outstanding. Local timing includes the currently executing chunk.
    private fun nativeInputPending(throughFrame: Long): Boolean = lanes().any { channel ->
        if ((inputThrough[channel] ?: roundBaseMS * 16) < throughFrame) return@any true
        val round = activeASR[channel] ?: return@any false
        val info = rounds[round] ?: return@any false
        val timing = round.timing() ?: return@any false
        !timing.initialized || timing.processedSamples < (throughFrame - info.baseFrame).coerceAtLeast(0L)
    }

    // Credit only silence that every current lane actually observed in its
    // own real PCM clock. In particular a late final or an ASR queue is not a
    // clock for the end of speech. Missing/stale/cloud evidence gets zero.
    private fun nativeVerifiedQuietMs(wake: String): Long {
        var quiet = 1_100L
        for (channel in lanes()) {
            val round = activeASR[channel] ?: return 0L
            val info = rounds[round]?.takeIf { it.wake == wake } ?: return 0L
            val timing = round.timing()?.takeIf { it.initialized } ?: return 0L
            val evidence = round.nativeQuietEvidence() ?: return 0L
            val last = pendingAgent.filter { it.sourceChannel == channel }.maxByOrNull { it.endMS }
            if (last != null && last.endMS * 16L <= info.baseFrame) return 0L
            quiet = minOf(quiet, evidence.confirmedMillis(timing.processedSamples,
                last?.let { (it.beginMS * 16L - info.baseFrame).coerceAtLeast(0L) },
                last?.let { it.endMS * 16L - info.baseFrame }))
        }
        return quiet
    }

    private fun nativeDrainReady(wake: String): Boolean {
        val token = generation; val contextToken = agentContextGeneration
        val drain = nativeDrain ?: NativeDrain().also { candidate ->
            nativeDrain = candidate
            // Order behind PCM already accepted by the writer. Later PCM
            // remains live but cannot move this candidate's drain target.
            writer.post {
                val through = samples
                worker.post {
                    if (token == generation && contextToken == agentContextGeneration &&
                        roundId == wake && nativeDrain === candidate) {
                        candidate.throughFrame = through
                        drainAgent()
                    }
                }
            }
        }
        val through = drain.throughFrame ?: return false
        if (nativeInputPending(through)) return false
        if (!drain.confirmationQueued) {
            drain.confirmationQueued = true
            // The ASR executor publishes callbacks before advancing its
            // processed-sample meter. Let already-posted speech/final
            // callbacks run before committing the candidate.
            worker.post {
                if (token == generation && contextToken == agentContextGeneration &&
                    roundId == wake && nativeDrain === drain) {
                    drain.confirmed = true
                    drainAgent()
                }
            }
        }
        return drain.confirmed
    }

    private fun drainAgent() {
        if (disposed || dispatching || pendingAgent.isEmpty() || !state.running || rawWriteFailed || metadataFailed || captureIncomplete) return
        if (state.source == ConversationSource.NATIVE) {
            // Native execution requires live recognition. A deferred or
            // closing recording may still be saved, but may not execute.
            if (closing || deferredProcessing || liveBackfill || replaying) return
            // Never combine old wake segments with a new command or include backfill.
            pendingAgent.removeAll { it.roundId != roundId || it.processingMode == "backfill" }
            val wake = roundId
            if (wake == null || pendingAgent.isEmpty() || closing) { resetNativeBatch(); return }
            if (wake == rejectedNativeWake) { pendingAgent.clear(); resetNativeBatch(); return }
            val now = android.os.SystemClock.elapsedRealtime()
            if (nativeBatchWake != wake) {
                resetNativeBatch(); nativeBatchWake = wake; nativeBatchStart = now; nativeBatchChange = now
            }
            if (nativeBatchSize != pendingAgent.size) {
                nativeDrain = null
                nativeBatchSize = pendingAgent.size; nativeBatchChange = now
            }
            // Never execute an earlier sentence while a subsequent interim
            // result is unresolved. Fail closed instead of dispatching a
            // truncated command if recognition stalls or exceeds the limit.
            val decision = NativeSpeechEndpoint.decide(now, nativeBatchStart, nativeBatchChange,
                nativePartialPending, nativePartialAt, nativeSpeechChannels.isNotEmpty(),
                nativeSpeechChangedAt, nativeFinalHoldUntil,
                attributionPending = pendingSentences.any { it.roundId == wake },
                continuationCue = NativeSpeechEndpoint.hasContinuationCue(
                    NativeSpeechEndpoint.questionText(pendingAgent.sortedWith(compareBy({ it.beginMS }, { it.sourceChannel })), record?.id)),
                verifiedQuietMs = nativeVerifiedQuietMs(wake))
            if (decision.expired) {
                pauseLive("음성 질문의 마지막 문장 인식이 완료되지 않았습니다. 다시 질문해 주세요")
                return
            }
            // Do not commit a prefix while already-admitted PCM may still
            // produce another final or a speech-active callback. Only check
            // at an otherwise eligible endpoint; reuse the existing batch
            // timer and its original 60s unresolved-turn ceiling.
            if (decision.readyAt > now) nativeDrain = null
            val inputPending = decision.readyAt <= now && !nativeDrainReady(wake)
            if (inputPending && now >= nativeBatchStart + 60_000L) {
                pauseLive("음성 질문의 마지막 입력 처리가 완료되지 않았습니다. 다시 질문해 주세요")
                return
            }
            // The writer barrier and confirmation already call drainAgent().
            // Poll only for outstanding ASR progress (which has no completion
            // callback for a silent chunk); keep the same timeout watchdog.
            val awaitingCallback = nativeDrain?.let { it.throughFrame == null || it.confirmationQueued } == true
            val readyAt = if (!inputPending) decision.readyAt else if (awaitingCallback) nativeBatchStart + 60_000L
                else minOf(now + 100L, nativeBatchStart + 60_000L)
            val delay = readyAt - now
            if (delay > 0L) {
                nativeBatchTimer?.let(worker::removeCallbacks)
                val token = generation; val contextToken = agentContextGeneration
                nativeBatchTimer = Runnable {
                    nativeBatchTimer = null
                    if (token == generation && contextToken == agentContextGeneration && roundId == wake) drainAgent()
                }.also { worker.postDelayed(it, delay) }
                return
            }
            resetNativeBatch()
            pendingAgent.sortWith(compareBy({ it.beginMS }, { it.sourceChannel }))
        }
        if (state.source == ConversationSource.ALWAYS_ON && !liveBackfill && !replaying && rounds.isNotEmpty()) return
        val input = pendingAgent.toList(); val token = generation; val source = state.source; val contextGeneration = agentContextGeneration
        val payload = modePolicy.input(source, input, repository.people, previous, previousReply).put("recordId", record?.id).put("recordRevision", record?.revision)
        val questionText = if (source == ConversationSource.NATIVE) NativeSpeechEndpoint.questionText(input, record?.id)
            else input.joinToString(" ") { it.text }
        val coachSegments = if (source == ConversationSource.REALTIME) input.map { segment ->
            ReplyCoachPolicy.Segment(segment.sourceChannel, segment.mixed,
                segment.identityBasis == "channel1_default_self" ||
                    repository.people.any { it.id == segment.personId && it.self },
                segment.processingMode == "live", segment.beginMS, segment.endMS)
        } else emptyList()
        val dualMic = record?.channelPolicy == SpeakerChannelPolicy.DUAL_SELF
        val voice = VoiceRequest(questionText, modePolicy.agentPrompt + "\n" + payload, source, input.lastOrNull()?.roundId,
            true, record?.id, record?.revision ?: 1, input.any { it.processingMode == "backfill" },
            payload, input.maxOf { it.timelineEndAt.takeIf { time -> time > 0L } ?: it.receivedAt }, input.map { it.id },
            replyCoachEligible = ReplyCoachPolicy.eligible(dualMic, coachSegments),
            replyCoachContextEligible = ReplyCoachPolicy.contextEligible(dualMic, coachSegments))
        dispatching = true; val ids = input.map { it.id }.toSet(); pendingAgent.removeAll { it.id in ids }
        main.post {
            val liveNative = source != ConversationSource.NATIVE ||
                (state.running && !closing && !deferredProcessing && !state.reprocessing)
            val accepted = if (!disposed && token == generation && contextGeneration == agentContextGeneration &&
                !captureIncomplete && liveNative) request(voice) else null
            worker.post {
                if (token != generation || contextGeneration != agentContextGeneration) return@post
                dispatching = false
                if (accepted == true) {
                    if (voice.retainInAgentContext) { previous = if (source == ConversationSource.NATIVE) listOf(questionText) else input.map { it.text }; publish(state.copy(status = "소스 채널별로 로컬 Agent에 전달함")) }
                    drainAgent()
                }
                else if (accepted == false) { pendingAgent.addAll(0, input); worker.postDelayed({ drainAgent() }, 1_000) }
            }
        }
    }
    private fun pauseLive(message: String) {
        // Background records may recover later. A native Assistant question
        // instead has a live wake owner and cannot be reconstructed into a command.
        // Reuse the existing ASR fault/stop path without treating every failure
        // as a hung model or holding the saved record for manual recovery.
        if (state.source == ConversationSource.NATIVE && !replaying && !closing) {
            localAsrFault(message, holdForManualRecovery = false)
            return
        }
        if (transcriptOnly) {
            transcriptInterrupted = true; deferredProcessing = true; cancelASR()
            fail("$message. 원본 음성이 없어 누락 구간을 복구할 수 없습니다", generation, FailureStage.ASR)
            return
        }
        cancelASR(); liveBackfill = false; deferredProcessing = true; tail?.close(); tail = null
        nextBackfillAt = System.currentTimeMillis() + 60_000; markPending("$message. 모든 채널의 원본 오디오는 보존되며 나중에 채널별로 보충합니다")
    }
    private fun markPending(message: String) {
        if (transcriptOnly) return // There is no retained audio from which to backfill.
        record?.let { if (!it.processingPending) { record = it.copy(processingPending = true); saveRecord() } }
        publish(state.copy(status = message))
    }
    private fun recoveryStart(): Long = lanes().minOf { record!!.completedFrames(it) }.coerceAtMost(samples)
    private fun beginBackfill(live: Boolean) {
        val old = record!!; check(!old.transcriptOnly) { "보충할 원본 음성이 없습니다" }
        // Keep the actual native capture's model through live recovery. Historical replay
        // still uses the ordinary saved setting and can never execute a live command.
        if (!live || (state.source != ConversationSource.NATIVE && !watchdogRetryUsed)) config = settings.read()
        cancelASR(); pendingSentences.clear()
        lanes().forEach { laneStarts[it] = old.completedFrames(it).coerceAtMost(old.audioSamples.takeIf { !old.audioPending } ?: samples); inputThrough[it] = laneStarts.getValue(it) }
        tailSamples = recoveryStart(); roundBaseMS = tailSamples / 16
        if (!live) replayStartedFromBeginning = lanes().all { old.completedFrames(it) == 0L }
        prepareChannels(old.audioChannels, recovering = true)
        tail?.close(); tail = recordings.growing(old.audioId ?: old.id, tailSamples)
        if (!live) check(tail?.channelCount == old.audioChannels) { "저장 음원 채널과 기록 정보 불일치" }
        liveBackfill = live; deferredProcessing = false
        val token = generation; val epoch = asrEpoch
        val pump = object : Runnable {
            override fun run() {
                if (token != generation || epoch != asrEpoch || closing || !state.running) return
                try {
                    if (activeASR.values.any { !it.canAcceptReplayAudio() }) { worker.postDelayed(this, 100); return }
                    val pcm = tail?.nextBlock()
                    if (pcm != null) {
                        if (!live) check(pcm.frames.toLong() <= old.audioSamples - tailSamples) { "저장 음원 길이가 기록 범위를 초과합니다" }
                        val begin = tailSamples; tailSamples += pcm.frames; if (!live) samples = tailSamples; process(pcm, begin)
                        if (token != generation || epoch != asrEpoch || closing || !state.running) return
                    }
                    else if (!live && tail?.finished == true) {
                        check(tailSamples == old.audioSamples) { "저장 음원이 기록된 전체 길이에 미달합니다" }
                        replayReadComplete = true; stop(); return
                    } else if (!live) {
                        // Historical replay never has an active writer. A partial
                        // block or missing terminator cannot become ready by polling.
                        error("저장 음원이 완전하지 않습니다 · 원본 보존")
                    }
                    if (live) {
                        val pending = samples - tailSamples > 16000
                        if (record?.processingPending != pending) { record = record?.copy(processingPending = pending); saveRecord() }
                    }
                    worker.postDelayed(this, if (pcm == null) 100 else if (live) 10 else 100)
                } catch (error: Exception) {
                    if (live) pauseLive(error.message ?: "복구 처리 실패") else { replayFailed = true; deferredProcessing = true; nextBackfillAt = System.currentTimeMillis() + 60_000; fail(error.message ?: "보충 실패", token, FailureStage.REPLAY) }
                }
            }
        }; worker.post(pump)
    }
    private fun resumeLive() {
        try { beginBackfill(true) } catch (error: Exception) {
            if (watchdogRetryUsed) { watchdogHold = true; holdWatchdogRecord() }
            pauseLive(error.message ?: "복구 초기화 실패")
        }
    }
    fun resetAgentConversation() {
        agentContextGeneration++
        worker.post { previous = emptyList(); previousReply = ""; pendingAgent.clear(); resetNativeRecognition(); dispatching = false }
    }
    fun rememberReply(question: String, reply: String) {
        val contextGeneration = agentContextGeneration
        worker.post { if (contextGeneration == agentContextGeneration) { previous = listOf(question); previousReply = reply } }
    }
    fun handoffForWake(ready: () -> Unit) { if (!state.running) main.post(ready) else { stopAfter = ready; stop() } }
    private var stopAfter: (() -> Unit)? = null
    @Synchronized fun stop() {
        if (!state.running || closing) return
        closing = true; publish(state.copy(stopping = true, status = if (transcriptOnly) "기기 내장 전사 마무리 중…" else "모든 채널을 저장하고 채널별 전사 마무리를 기다리는 중…"))
        val token = generation
        val source = state.source
        val needsCaptureClose = !state.reprocessing && !disposed
        // The worker initialization task was enqueued before stop acquired this
        // monitor. For an immediate stop, defer the writer barrier until that task
        // has initialized this generation instead of reading the previous record.
        val enqueueBarrier: () -> Unit = { writer.post {
            if (token != generation) return@post
            val count = if (rawWriteFailed) 0L else if (savingAudio && captureChannels > 0) {
                try { recordings.finish() }
                catch (_: Exception) { failRawWrite("종료", token); 0L }
            } else if (replaying) record!!.audioSamples else samples
            savingAudio = false
            worker.post {
                if (token != generation || !closing) return@post
                if (!rawWriteFailed && liveBackfill && !deferredProcessing) runCatching {
                    while (!deferredProcessing && liveBackfill && activeASR.values.all { it.canAcceptReplayAudio() }) {
                        val pcm = tail?.nextBlock() ?: break; val begin = tailSamples; tailSamples += pcm.frames; process(pcm, begin)
                    }
                }.onFailure { pauseLive(it.message ?: "마무리 후 보충 대기") }
                val pending = if (liveBackfill) deferredProcessing || tailSamples < count else deferredProcessing || record?.processingPending == true
                record = record?.copy(audioSamples = if (rawWriteFailed) 0L else AudioRetentionPolicy.storedFrames(transcriptOnly, count),
                    audioPending = rawWriteFailed, endedAt = record?.endedAt ?: System.currentTimeMillis(),
                    processingPending = AudioRetentionPolicy.backfillPending(transcriptOnly, pending || rawWriteFailed),
                    transcriptIncomplete = transcriptOnly || nativeReinvokeTranscriptIncomplete || record?.transcriptIncomplete == true,
                    audioIncomplete = (!transcriptOnly && (captureIncomplete || nativeReinvokeAudioIncomplete)) || rawWriteFailed || record?.audioIncomplete == true)
                tail?.close(); tail = null; liveBackfill = false
                stopWriterReady = true
                engines.values.forEach { it.flush() }; drainSentences(); finishRounds()
                if (rounds.isEmpty()) completeStop() else {
                    val token = generation
                    drainTimeout = Runnable { if (token == generation && closing) { cancelASR(); replayFailed = replaying; deferredProcessing = true; record = record?.copy(processingPending = AudioRetentionPolicy.backfillPending(transcriptOnly, true)); completeStop("미완료 채널은 나중에 원본 오디오에서 보충합니다") } }
                        .also { worker.postDelayed(it, 30_000) }
                }
            }
        }; Unit }
        val afterCaptureClose: () -> Unit = {
            if (initializedGeneration == token) enqueueBarrier()
            else worker.post { if (token == generation && closing) enqueueBarrier() }
            Unit
        }
        // Posting to two handlers in sequence does not order their execution.
        // Finish the physical close (and its synchronous loss notification)
        // before queuing the terminal writer barrier. Never wait under the
        // controller monitor for the decoder, which may be delivering PCM.
        if (needsCaptureClose) main.post {
            try {
                if (!disposed) capture(source, false)
            } catch (_: Exception) {
                if (token == generation && state.running) {
                    if (source == ConversationSource.ALWAYS_ON) captureInputLoss("종일 기록 종료 확인 실패")
                    report("음성 수신 종료 실패 · 기록 저장은 계속합니다")
                }
            } finally {
                afterCaptureClose()
            }
        } else afterCaptureClose()
    }
    private fun completeStop(message: String = "모든 원본 오디오와 채널별 완료된 발화를 저장함") {
        // All callers, including ASR errors and timeouts, share the same terminal barrier.
        if (!closing || !stopWriterReady) return
        drainTimeout?.let(worker::removeCallbacks); drainTimeout = null
        tail?.close(); tail = null; engines.values.forEach { it.flush() }; drainSentences()
        if (replaying && replayReadComplete && !replayFailed && !deferredProcessing &&
            !rawWriteFailed && !metadataFailed && pendingSentences.isEmpty() &&
            record?.let { row -> (1..row.audioChannels).all { channel ->
                // Completion must cover every lane, including trailing silence.
                // Do not infer completion from the last spoken sentence alone.
                (row.processingCursors[channel.toString()] ?: 0L) >= row.audioSamples
            } } == true) {
            record?.id?.let { watchdogHeldRecords.remove(it) }
            record = record?.let { row ->
                // A full replay of intact audio can resolve an earlier incomplete
                // transcript. A resumed suffix cannot establish historical gaps.
                val resolved = replayStartedFromBeginning && !row.audioIncomplete &&
                    !row.audioPending && !transcriptInterrupted && !captureIncomplete &&
                    !nativeReinvokeAudioIncomplete && !nativeReinvokeTranscriptIncomplete
                row.copy(processingPending = false,
                    transcriptIncomplete = row.transcriptIncomplete && !resolved,
                    summaryStale = row.summaryStale || (row.transcriptIncomplete && resolved))
            }
        }
        else if (replaying) { record = record?.copy(processingPending = true); nextBackfillAt = System.currentTimeMillis() + 60_000 }
        if (transcriptOnly) {
            val incomplete = transcriptInterrupted || deferredProcessing || nativeReinvokeTranscriptIncomplete || pendingSentences.isNotEmpty()
            record = record?.copy(audioSamples = 0L, audioPending = false, processingPending = false, transcriptIncomplete = incomplete)
        } else {
            if (pendingSentences.isNotEmpty()) record = record?.copy(processingPending = true)
            // A retired round may fail after the terminal writer snapshot.
            // Its historical transcript gap must still survive the final save.
            if (nativeReinvokeTranscriptIncomplete) record = record?.copy(transcriptIncomplete = true)
        }
        if ((captureIncomplete || nativeReinvokeAudioIncomplete) && !transcriptOnly) record = record?.copy(audioIncomplete = true)
        val persisted = saveRecord(finalAttempt = true); val finished = record
        val finalMessage = if (!persisted) "기록 정보 저장 실패 · 기존 저장본을 확인하세요"
        else if (rawWriteFailed) "원본 음성 저장 실패 · 복구 대기 상태로 기록했습니다"
        else if (metadataFailed) "기록 정보 저장 오류로 중단됨 · 최종 저장본을 확인하세요"
        else if ((captureIncomplete || nativeReinvokeAudioIncomplete) && !transcriptOnly) "수신·디코딩 누락 · 확보된 원본만 저장했습니다. 누락된 음성은 보충할 수 없습니다"
        else if (transcriptOnly) {
            if (finished?.transcriptIncomplete == true) "완료된 전사만 저장했습니다. 누락 구간은 원본 음성이 없어 복구할 수 없습니다"
            else "완료된 전사를 저장했습니다. 원본 음성은 보존하지 않았습니다"
        } else if (finished?.processingPending == true) "원본 오디오 저장 · 미완료 채널은 나중에 보충합니다"
        else if (nativeReinvokeTranscriptIncomplete) "원본 오디오 저장 · 이전 질문 전사 일부 미완료" else message
        // Native questions require live wake authorization through drainAgent,
        // never the record-stop fallback (which bypasses the endpoint gate).
        if (!disposed && persisted && !rawWriteFailed && !metadataFailed && !captureIncomplete &&
            state.source != ConversationSource.NATIVE && pendingAgent.isNotEmpty()) {
            val input = pendingAgent.toList(); val source = state.source
            val payload = modePolicy.input(source, input, repository.people, previous, previousReply).put("recordId", finished?.id).put("recordRevision", finished?.revision)
            val voice = VoiceRequest(input.joinToString(" ") { it.text }, modePolicy.agentPrompt + "\n" + payload, source, input.lastOrNull()?.roundId,
                true, finished?.id, finished?.revision ?: 1, input.any { it.processingMode == "backfill" },
                payload, input.maxOf { it.timelineEndAt.takeIf { time -> time > 0L } ?: it.receivedAt }, input.map { it.id })
            val contextGeneration = agentContextGeneration
            main.post { if (!disposed && contextGeneration == agentContextGeneration) request(voice) }
        }
        stopWriterReady = false
        replaying = false; pendingSentences.clear(); pendingAgent.clear(); resetNativeRecognition(); dispatching = false; engines.values.forEach { it.reset() }; manualSpeakers.clear()
        val savedSegments = if (persisted) finished?.segments.orEmpty()
            else repository.records.firstOrNull { it.id == finished?.id }?.segments.orEmpty()
        publish(state.copy(running = false, stopping = false, reprocessing = false, liveTranscriptOnly = false, segments = savedSegments, activeRecord = null, records = repository.records, status = finalMessage))
        closing = false
        if (disposed) { stopAfter = null; teardownAfterStop(); return }
        if (persisted && !rawWriteFailed && !metadataFailed && finished != null && finished.mode != ConversationMode.ENROLL &&
            (finished.segments.isNotEmpty() || (finished.processingPending && finished.audioSamples > 0L))) {
            // Remember this session's authorized summary obligation before attempting dispatch.
            // A missing endpoint, pending transcript or blocked writer can reject enqueueSummary
            // without running a pass; none of those means the record has been summarized.
            if (SummaryDispatchPolicy.autoEnabled(settings.read().optString("memoryAutoSummary"))) {
                owedTails += finished.id
                while (owedTails.size > SummaryRetryLedger.MAX_RECORDS) owedTails.remove(owedTails.first())
                if (!finished.audioPending && !finished.processingPending && finished.segments.isNotEmpty())
                    enqueueSummary(finished.id, "record_end")
            }
            if (finished.segments.isNotEmpty()) scheduleDaySummaries(finished.source == ConversationSource.ALWAYS_ON)
        }
        val continuation = stopAfter; stopAfter = null; main.post {
            if (!disposed) { if (continuation != null) continuation() else stopped() }
        }
    }
    private fun postRecordEdit(action: () -> Unit) {
        worker.post {
            if (!disposed && startupReady) action()
            else if (!disposed) report("이전 기록 마무리 후 다시 시도하세요")
        }
    }
    fun saveEnrollment(name: String, self: Boolean, contactUri: String? = null, confirmAllSamples: Boolean = false) { postRecordEdit {
        check(state.running && state.mode == ConversationMode.ENROLL && !closing)
        engine(enrollmentChannel).flush(); val assessment = engine(enrollmentChannel).enrollment()
        check(assessment.ready || confirmAllSamples && assessment.confirmationVectors.isNotEmpty()) { assessment.message }
        val person = (enrollmentTarget ?: VoicePerson(name = name, self = self, contactUri = contactUri)).copy(name = name, self = self,
            contactUri = contactUri, samples = if (assessment.ready) assessment.vectors else assessment.confirmationVectors, unnamed = false)
        repository.savePerson(person); publish(state.copy(people = repository.people, status = "${person.name}의 목소리가 이 기기에 저장됨")); stop()
    } }
    fun bind(recordId: String, speakerLabel: String, person: VoicePerson, rememberVoice: Boolean) { postRecordEdit {
        val old = record?.takeIf { it.id == recordId } ?: repository.records.first { it.id == recordId }
        repository.bindSpeakerVoice(old, speakerLabel, person, rememberVoice)
        val revised = old.copy(speakerPeople = old.speakerPeople + (speakerLabel to person.id))
        repository.saveSpeech(revised)
        if (record?.id == recordId) { record = revised; manualSpeakers[speakerLabel] = person.id }
        applyCorrection(mapOf(recordId to old.segments.filter { it.speaker == speakerLabel }.map { it.id }.toSet()), person.id)
    } }
    fun correctSpeaker(recordId: String, ids: Set<String>, personId: String?, person: VoicePerson? = null) { postRecordEdit {
        person?.let(repository::savePerson); applyCorrection(mapOf(recordId to ids), personId)
    } }
    fun correctSpeakers(selection: Map<String, Set<String>>, personId: String?) { postRecordEdit { applyCorrection(selection, personId) } }
    private fun applyCorrection(selection: Map<String, Set<String>>, personId: String?) {
        selection.forEach { (id, ids) -> repository.correctSpeaker(id, ids, personId) }
        record?.let { active -> record = repository.records.firstOrNull { it.id == active.id } ?: active }
        publish(state.copy(records = repository.records, people = repository.people, segments = record?.segments ?: state.segments, activeRecord = if (state.running) record else null))
    }
    fun renamePerson(id: String, name: String) { postRecordEdit {
        repository.savePerson(repository.people.first { it.id == id }.copy(name = name, unnamed = false))
        publish(state.copy(people = repository.people))
    } }
    fun mergePeople(sourceIds: Set<String>, targetId: String, recordIds: Set<String>) { postRecordEdit {
        repository.mergePeople(sourceIds, targetId, recordIds)
        record?.let { active -> record = repository.records.firstOrNull { it.id == active.id } ?: active }
        publish(state.copy(records = repository.records, people = repository.people))
    } }
    fun splitPerson(personId: String, newName: String, selection: Map<String, Set<String>>) { postRecordEdit {
        val person = repository.people.first { it.id == personId }
        // A split must learn only the selected historical voice samples.
        val vectors = selection.flatMap { (id, ids) ->
            val row = repository.records.first { it.id == id }
            if (row.transcriptOnly || row.audioPending || row.audioSamples == 0L) emptyList() else row.segments.filter { it.id in ids && it.personId == personId && !it.mixed && it.endMS - it.beginMS >= 800 }
                .mapNotNull { segment ->
                    val pcm = recordings.readSamples(row.audioId ?: row.id, segment.beginMS, minOf(segment.endMS, segment.beginMS + 3000), segment.sourceChannel)
                    engine(segment.sourceChannel).embedding(pcm)
                }
        }
        val created = VoicePerson(name = newName, model = person.model, samples = vectors.takeLast(20))
        repository.savePerson(created); applyCorrection(selection, created.id)
    } }
    fun correctMemory(recordId: String, sourceRevision: Int, previous: AttributedMemory, subject: String, text: String,
                      completion: (Result<Unit>) -> Unit) {
        check(!disposed) { "기록 서비스가 종료되었습니다." }
        check(worker.post {
            val result = runCatching {
                check(!disposed && startupReady) { "이전 기록 마무리 후 다시 시도하세요." }
                repository.correctMemory(recordId, sourceRevision, previous, subject, text)
                publish(state.copy(records = repository.records))
            }
            main.post { completion(result) }
        }) { "기록 서비스가 종료되었습니다." }
    }
    fun noteMarker(recordId: String, markerId: String, text: String) { postRecordEdit {
        repository.noteMarker(recordId, markerId, text); publish(state.copy(records = repository.records))
    } }
    fun saveUserMemo(recordId: String, sourceRevision: Int, previous: RecordDerived?, text: String,
                     completion: (Result<Unit>) -> Unit) {
        check(!disposed) { "기록 서비스가 종료되었습니다." }
        check(worker.post {
            val result = runCatching {
                check(!disposed && startupReady && !state.running && !state.stopping) { "현재 기록 마무리 후 다시 시도하세요." }
                repository.saveUserMemo(recordId, sourceRevision, previous, text)
                publish(state.copy(records = repository.records))
            }
            main.post { completion(result) }
        }) { "기록 서비스가 종료되었습니다." }
    }
    fun removeVoice(id: String) { postRecordEdit { repository.removeVoice(id); publish(state.copy(people = repository.people)) } }
    private fun day(time: Long) = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate().toString()
    private fun summaryConfigured(config: JSONObject) = AiModelSelection.endpoint(config) != null
    fun summarize(recordId: String) { postRecordEdit { enqueueSummary(recordId, "manual") } }
    private fun scheduleDaySummaries(includeToday: Boolean) {
        val cfg = settings.read()
        if (!SummaryDispatchPolicy.allows("day_end", cfg.optString("memoryAutoSummary")) || !summaryConfigured(cfg)) return
        val model = modelIdentity(cfg)
        val today = LocalDate.now().toString()
        dayIndex.trim(repository.records.map { it.id })
        val days = dayIndex.days(repository.records.filter { it.source == ConversationSource.ALWAYS_ON && !it.processingPending })
            .filter { includeToday || it < today }
        days.forEach { date ->
            // A day that already has a current day summary is answered before its records are
            // looked up: the archive's summarized days are the common case, and this check reads no
            // record's speech at all.
            if (repository.records.any { row -> row.summaries.any { it.kind == "day_end" && it.day == date && !it.stale } }) return@forEach
            val sources = repository.records.filter { row -> row.source == ConversationSource.ALWAYS_ON && dayIndex.covers(row, date) }
            if (sources.any { it.processingPending }) return@forEach
            // A day whose last attempt already showed that another one cannot finish — a spent free
            // window, a record summary larger than one request, an unusable model — is not asked for
            // again on this tick. Nothing else changes for it: the attempt used to flicker
            // "요약 중" and block model switching and update install every fifteen seconds.
            if (!dayRetry.eligible(date, dayFingerprint(sources, model))) return@forEach
            sources.maxByOrNull { it.createdAt }?.let { enqueueSummary(it.id, "day_end", date) }
        }
    }
    /** What a day's summary would be written from: the day's records as they stand and the model. */
    private fun dayFingerprint(sources: List<ConversationRecord>, model: String) =
        SummaryRetryLedger.fingerprint(sources.map { it.id to it.changeSequence }, model)
    /**
     * A finished record whose own summary stops short of its speech is finished here.
     *
     * The live pass stops when the record stops and the record-end pass runs once, so a pass a free
     * window ended in the middle left the record's remaining tail — and the memories it would have
     * produced — unwritten for good ([RecordSummaryResume]). The newest record is finished first,
     * because that is the one the user just made; one pass runs at a time through `drainSummaries`.
     * A record this ledger already showed impossible or spent is not asked for again until what it
     * would be written from changes.
     */
    private fun scheduleRecordSummaries() {
        val cfg = settings.read()
        if (!SummaryDispatchPolicy.allows("record_end", cfg.optString("memoryAutoSummary")) || !summaryConfigured(cfg)) return
        val model = modelIdentity(cfg)
        // Newest first, but a record this ledger already found impossible or spent does not block
        // the older ones behind it.
        val next = repository.records
            .filter { row -> RecordSummaryResume.unfinished(row, row.id in owedTails || recordRetry.entry(row.id) != null) }
            .filter { row -> recordRetry.eligible(row.id, RecordSummaryResume.fingerprint(row, model)) }
            .maxByOrNull { it.endedAt ?: it.createdAt } ?: return
        enqueueSummary(next.id, "record_end")
    }
    /**
     * Remembers why a record's own summary stopped, so the tick does not ask four times a minute for
     * something that cannot change, and puts the same closed sentence under the record's stale note.
     */
    private fun reportRecordFailure(id: String, error: Throwable) {
        val entry = noteRecordPause(id, SummaryRetryLedger.reasonOf(error)) ?: return
        val prefix = if (entry.spent) "요약을 끝내지 못했습니다" else "요약은 나중에 다시 시도할 수 있음"
        publish(state.copy(error = "$prefix: ${error.message} · ${entry.describe(System.currentTimeMillis())}"))
    }
    /** Remembers a pass that stopped without finishing this record, for the tick and for its note. */
    private fun noteRecordPause(id: String, reason: SummaryRetryLedger.Reason): SummaryRetryLedger.Entry? {
        val row = repository.records.firstOrNull { it.id == id } ?: return null
        val entry = recordRetry.record(id, reason, RecordSummaryResume.fingerprint(row, modelIdentity(settings.read())))
        publish(state.copy(recordSummaryNotes = recordRetry.notes()))
        return entry
    }
    /** A record's own summary now covers its speech, so it owes nothing and says nothing. */
    private fun forgetRecordRetry(id: String) {
        owedTails.remove(id)
        if (recordRetry.entry(id) != null) {
            recordRetry.clear(id)
            publish(state.copy(recordSummaryNotes = recordRetry.notes()))
        }
    }
    /** The selected endpoint as one value: a different provider or model is a different question. */
    private fun modelIdentity(cfg: JSONObject): String =
        AiModelSelection.endpoint(cfg)?.let { "${it.id}/${it.model}" }.orEmpty()
    private fun enqueueSummary(id: String, kind: String, date: String = "") {
        val cfg = settings.read()
        if (disposed || (summaryWritesBlocked && kind != "manual") ||
            !SummaryDispatchPolicy.allows(kind, cfg.optString("memoryAutoSummary")) || !summaryConfigured(cfg) ||
            activeSummary == Triple(id, kind, date) || summaryJobs.any { it.first == id && it.second == kind && it.third == date }) return
        summaryJobs += Triple(id, kind, date); drainSummaries()
    }
    private fun drainSummaries() {
        if (disposed || state.summarizing || summaryJobs.isEmpty()) return
        val cfg = settings.read()
        // Preferences can change while summaries wait behind an active request.
        summaryJobs.removeAll { (summaryWritesBlocked && it.second != "manual") ||
            !SummaryDispatchPolicy.allows(it.second, cfg.optString("memoryAutoSummary")) }
        if (summaryJobs.isEmpty()) return
        val (id, kind, date) = summaryJobs.removeFirst()
        val target = repository.records.firstOrNull { it.id == id } ?: return drainSummaries()
        val sources = if (kind == "day_end") repository.records.filter { row -> row.source == ConversationSource.ALWAYS_ON && dayIndex.covers(row, date) } else listOf(target)
        // A queued daily job can have become obsolete while another summary
        // was running. Do not spend another model call for an unchanged day.
        if (kind == "day_end" && (sources.none { it.id == id } || sources.any { it.processingPending } ||
            repository.records.any { row -> row.summaries.any { it.kind == "day_end" && it.day == date && !it.stale } })) return drainSummaries()
        // A day is written from what its records already say about themselves, so the day's speech
        // is not planned, measured and sent again ([DayDigest]).
        if (kind == "day_end") return runDaySummary(sources, id, date)
        if (target.segments.isEmpty()) return drainSummaries()
        // A recording that is still growing is summarized over the speech it has not covered yet;
        // the whole-record rewrite below stays for a summary the user asked for.
        if (kind == "rolling" || kind == "record_end") return runRunningSummary(target, kind, date)
        val version = target.changeSequence
        activeSummary = Triple(id, kind, date); publish(state.copy(summarizing = true))
        inference.execute {
            val result = runCatching {
                // Recheck immediately before starting the external model call.
                val currentConfig = settings.read()
                if (!disposed && SummaryDispatchPolicy.allows(kind, currentConfig.optString("memoryAutoSummary")) && summaryConfigured(currentConfig))
                    summarizer.summarize(target, repository.people, currentConfig) else null
            }
            worker.post {
                result.fold({ summarized ->
                    if (disposed || summarized == null) return@fold
                    // Any save of the record (new speech, a correction, a title) is a change; the
                    // record's own change counter says so without serializing every utterance.
                    val valid = repository.records.firstOrNull { it.id == id }?.changeSequence == version
                    if (valid) repository.records.firstOrNull { it.id == id }?.let { current ->
                        val snapshot = RecordSummary(kind, summarized.summary, recordIds = listOf(id), day = date)
                        val snapshots = current.summaries.filterNot { kind == "day_end" && it.kind == kind && it.day == date } + snapshot
                        val updated = current.copy(summary = summarized.summary,
                            memories = summarized.memories, summaryStale = false, summaries = snapshots,
                            // The user asked for this summary: it covers the record as it stands now.
                            summaryCoveredThrough = current.segments.maxOfOrNull { current.endTimeOf(it) } ?: 0L)
                        try {
                            val saved = repository.save(updated)
                            if (record?.id == id) record = saved
                            summaryWritesBlocked = false
                            // The user asked for this record's summary, and it now covers the record.
                            forgetRecordRetry(id)
                        } catch (_: Exception) {
                            // A failed summary commit must not terminate the
                            // recording worker or trigger repeated model calls.
                            summaryWritesBlocked = true
                            publish(state.copy(error = "요약 저장 실패 · 자동 요약을 중지했습니다. 저장 상태 확인 후 수동 요약을 다시 시도하세요"))
                        }
                    }
                }, { error -> publish(state.copy(error = "요약은 나중에 다시 시도할 수 있음: ${error.message}")) })
                activeSummary = null; publish(state.copy(summarizing = false, records = repository.records, activeRecord = if (state.running) record else null)); drainSummaries()
            }
        }
    }
    /**
     * A day's summary from the summaries its records already have ([DayDigest]).
     *
     * The day used to be planned and sent as one transcript of the whole day: every retry measured
     * the whole day again and the parts already paid for were lost with the process, so an all-day
     * recording was both expensive and unlikely to finish. What the model reads here is one summary
     * per record; a record whose own summary stopped short is read from its own transcript. The
     * day's constraints and identifiers are still quoted verbatim from the day's own speech.
     */
    private fun runDaySummary(sources: List<ConversationRecord>, id: String, date: String) {
        // Any save of a source record is a change; the change counter says so without serializing
        // every utterance of the day on each attempt.
        val versions = sources.associate { it.id to it.changeSequence }
        val fingerprint = dayFingerprint(sources, modelIdentity(settings.read()))
        activeSummary = Triple(id, "day_end", date); publish(state.copy(summarizing = true))
        inference.execute {
            val result = runCatching {
                val currentConfig = settings.read()
                if (!disposed && SummaryDispatchPolicy.allows("day_end", currentConfig.optString("memoryAutoSummary")) && summaryConfigured(currentConfig))
                    summarizer.summarizeDay(sources, date, repository.people, currentConfig) else null
            }
            worker.post {
                result.fold({ summary ->
                    if (disposed || summary == null) return@fold
                    fun onDay(row: ConversationRecord) = row.segments.any { day(row.timeOf(it)) == date }
                    val current = repository.records.filter { row -> row.source == ConversationSource.ALWAYS_ON && onDay(row) }
                    val valid = current.associate { it.id to it.changeSequence } == versions && current.none { it.processingPending }
                    if (valid) repository.records.firstOrNull { it.id == id }?.let { target ->
                        val snapshot = RecordSummary("day_end", summary, recordIds = sources.map { it.id }, day = date)
                        val updated = target.copy(summaries = target.summaries.filterNot { it.kind == "day_end" && it.day == date } + snapshot)
                        try {
                            val saved = repository.save(updated)
                            if (record?.id == id) record = saved
                            summaryWritesBlocked = false; dayRetry.clear(date)
                        } catch (_: Exception) {
                            summaryWritesBlocked = true
                            publish(state.copy(error = "요약 저장 실패 · 자동 요약을 중지했습니다. 저장 상태 확인 후 수동 요약을 다시 시도하세요"))
                        }
                    }
                }, { error -> reportDayFailure(date, fingerprint, error) })
                activeSummary = null; publish(state.copy(summarizing = false, records = repository.records, activeRecord = if (state.running) record else null)); drainSummaries()
            }
        }
    }
    /**
     * Tells the user once why a day's summary did not finish, and remembers when asking again could.
     * The day already carries the same records and the same model next tick, so without this the
     * maintenance tick would ask again four times a minute for as long as the reason stands.
     */
    private fun reportDayFailure(date: String, fingerprint: String, error: Throwable) {
        val entry = dayRetry.record(date, SummaryRetryLedger.reasonOf(error), fingerprint)
        val now = System.currentTimeMillis()
        val prefix = if (entry.spent) "요약을 끝내지 못했습니다" else "요약은 나중에 다시 시도할 수 있음"
        publish(state.copy(error = "$prefix: ${error.message} · ${entry.describe(now)}"))
    }
    /**
     * A live or record-end summary reads only the speech this record has not covered yet
     * ([SummaryCoverage]). Every minute of speech is read once instead of the whole record being
     * re-sent every minute, a minute without new speech makes no request at all, and each written
     * part is saved before the next one is sent, so a free limit ends the pass without losing what
     * was already paid for.
     */
    private fun runRunningSummary(input: ConversationRecord, kind: String, date: String) {
        // Nothing new was said since the last pass: no request, and no "정리 중" flicker every minute.
        if (SummaryCoverage.tail(input).empty) { forgetRecordRetry(input.id); return drainSummaries() }
        activeSummary = Triple(input.id, kind, date)
        publish(state.copy(summarizing = true, summaryProgress = SummaryProgress(kind)))
        val id = input.id
        inference.execute {
            var message: String? = null
            var stop: SummaryPacing.Reason? = null
            var done = false
            var skipped = false
            var failure: Exception? = null
            try {
                val currentConfig = settings.read()
                val outcome = if (!disposed && SummaryDispatchPolicy.allows(kind, currentConfig.optString("memoryAutoSummary")) && summaryConfigured(currentConfig))
                    summarizer.coverTail(input, repository.people, currentConfig) { part -> applyRunningPart(kind, id, part) }
                else null
                message = outcome?.message
                stop = outcome?.stop
                // Nothing left to read: the record's own summary now covers its speech.
                skipped = outcome == null
                done = outcome?.done == true
            } catch (error: Exception) {
                failure = error
            }
            // The ledger and the state are the worker's, not this thread's: the tick that reads them
            // runs there, and a record's verdict must not be written beside it from here.
            worker.post {
                // The user is told once per pass, not once per minute of a spent free tier.
                message?.let { line -> publish(state.copy(error = line)) }
                val stopped = stop
                val error = failure
                when {
                    error != null -> reportRecordFailure(id, error)
                    // No model pass ran. Keep the outstanding obligation without treating
                    // a disabled setting or unavailable endpoint as a completed summary.
                    skipped -> Unit
                    done -> forgetRecordRetry(id)
                    // A free window ended the pass after some parts landed: remember when asking
                    // again could go otherwise, and say so on the record's own line.
                    stopped != null -> reportRecordFailure(id, SummaryPacingStop(stopped, message.orEmpty()))
                    // A part was dropped because the words it was written from changed under it. The
                    // next pass reads the record as it now stands, so this waits like a transient
                    // failure but is not a failure the user needs a line about.
                    else -> noteRecordPause(id, SummaryRetryLedger.Reason.TRANSIENT)
                }
                activeSummary = null
                publish(state.copy(summarizing = false, summaryProgress = null, records = repository.records,
                    activeRecord = if (state.running) record else null))
                drainSummaries()
            }
        }
    }

    /**
     * Saves one written part of a running summary and reports whether it landed.
     *
     * The pass is waiting for this answer before it asks for the next part, and the write itself —
     * the whole record serialized, sealed and written to its file — runs on the archive's own thread
     * so that neither a capture start nor the next recognized sentence waits behind it. What is left
     * for [worker] is the record's value and the screen, which it learns about afterwards.
     */
    private fun applyRunningPart(kind: String, id: String, part: ConversationSummarizer.RunningPart): Boolean {
        val latch = CountDownLatch(1)
        var landed = false
        // A store thread that is already gone cannot take the part; the pass then stops here.
        if (!store.post {
            try {
                // Applied to the record as the archive holds it now: speech captured while the model
                // was answering is kept, and a part written from words that changed is dropped.
                val saved = repository.commit(id) { current ->
                    SummaryPartCommit.apply(current, kind,
                        SummaryPartCommit.Part(part.text, part.memories, part.coveredThrough, part.segmentIds, part.fingerprint))
                }
                landed = saved != null
                if (saved != null) {
                    summaryWritesBlocked = false
                    worker.post { if (!disposed) partLanded(saved.id, kind, part) }
                }
            } catch (_: Exception) {
                summaryWritesBlocked = true
                worker.post { if (!disposed) publish(state.copy(error = "요약 저장 실패 · 자동 요약을 중지했습니다. 저장 상태 확인 후 수동 요약을 다시 시도하세요")) }
            } finally { latch.countDown() }
        }) return false
        return latch.await(20, TimeUnit.SECONDS) && landed
    }

    /** Worker thread: the record's value and the screen, after a part landed on the store thread. */
    private fun partLanded(id: String, kind: String, part: ConversationSummarizer.RunningPart) {
        // A record whose own commit is being retried keeps the copy holding its unsaved speech.
        if (record?.id == id && !metadataFailed) record = repository.records.firstOrNull { it.id == id } ?: record
        // One line per part, so a pass waiting on a free minute window is visibly moving.
        publish(state.copy(records = repository.records, activeRecord = if (state.running) record else null,
            summaryProgress = SummaryProgress(kind, part.part, part.total)))
    }

    fun refreshRecords() { worker.post {
        record?.let { active -> record = repository.records.firstOrNull { it.id == active.id } ?: active }
        publish(state.copy(records = repository.records, people = repository.people, activeRecord = if (state.running) record else null))
    } }
    fun configurationChanged() { worker.post { if (!state.running || !watchdogRetryUsed) nextBackfillAt = 0; if (!state.running) resumePending() } }
    private fun resumePending() {
        if (disposed || !state.modelReady || state.running || closing || resourceConstraint() != null || System.currentTimeMillis() < nextBackfillAt || !SpeechRounds.ready(context, settings.read())) return
        repository.records.filter { !it.transcriptOnly && it.processingPending && !it.audioPending && it.audioSamples > 0 &&
            it.id !in watchdogHeldRecords }.minByOrNull { it.createdAt }?.let { retranscribe(it.id) }
    }
    /** Fresh per session or replay: only realtime two-channel records assume channel 1 is the wearer. */
    private fun selfGateFor(source: ConversationSource, mode: ConversationMode, cfg: JSONObject): SelfVoiceGate? =
        if (source != ConversationSource.REALTIME || mode == ConversationMode.ENROLL) null
        else cfg.optString("selfVoiceMarginDb").ifBlank { "6" }.toDoubleOrNull()?.takeIf { it > 0 }?.let { margin ->
            SelfVoiceGate(margin, cfg.optString("selfVoiceFloorDb").toDoubleOrNull() ?: -50.0,
                (cfg.optString("selfVoiceHoldMs").toIntOrNull() ?: 300) / 20)
        }
    @Synchronized fun retranscribe(recordId: String) {
        check(!disposed) { "기록 서비스가 종료되었습니다" }
        check(!state.running && !closing && state.modelReady) { "먼저 현재 기록을 중지하세요" }
        val old = repository.records.first { it.id == recordId }; require(!old.transcriptOnly && !old.audioPending && old.audioSamples > 0)
        val cfg = settings.read(); require(SpeechRounds.ready(context, cfg)) { SpeechRounds.missing(cfg) }
        transcriptOnly = false; transcriptInterrupted = false; captureIncomplete = false
        nativeReinvokeAudioIncomplete = false; nativeReinvokeTranscriptIncomplete = false
        val token = ++generation
        publish(state.copy(running = true, stopping = false, reprocessing = true, liveTranscriptOnly = false, mode = old.mode, source = old.source, status = "채널별 완료 커서에 따라 각각 보충하며 원문과 수동 수정은 유지됩니다",
            error = null, recordError = false, activeRecord = old, segments = old.segments, decodedSeconds = 0.0))
        worker.post {
            stopWriterReady = false; rawWriteFailed = false; metadataFailed = false
            watchdogRetryUsed = false; watchdogHold = false
            selfGate = selfGateFor(old.source, old.mode, cfg)
            config = cfg; samples = old.audioSamples; roundId = null; replaying = true; replayFailed = false; replayReadComplete = false; replayStartedFromBeginning = false; deferredProcessing = false; savingAudio = false
            pendingSentences.clear(); pendingAgent.clear(); manualSpeakers.clear(); inputThrough.clear(); record = old.copy(processingPending = true)
            val persisted = persistActiveRecord()
            initializedGeneration = token
            if (!persisted) return@post
            try { if (!closing) beginBackfill(false) }
            catch (error: Exception) { replayFailed = true; deferredProcessing = true; nextBackfillAt = System.currentTimeMillis() + 60_000; fail(error.message ?: "보충 초기화 실패", generation, FailureStage.REPLAY) }
        }
    }
    // Writer thread only. Latch before releasing the stream or requesting stop;
    // already queued PCM must not touch the failed file again.
    private fun failRawWrite(stage: String, token: Int) {
        if (token != generation || rawWriteFailed) return
        rawWriteFailed = true
        runCatching { recordings.abandonWrite() }
        fail("원본 음성 저장 $stage 실패 · 복구가 필요합니다", token, FailureStage.RAW_WRITE)
    }
    private fun fail(message: String, token: Int, stage: FailureStage) {
        if (token != generation || !state.running) return
        if (transcriptOnly) transcriptInterrupted = true
        failureObserved?.invoke(state.source, stage)
        publish(state.copy(error = message, recordError = true)); stop()
    }
    private fun publish(next: ConversationState) {
        state = next
        if (!disposed) main.post { if (!disposed) changed() }
    }
    @Synchronized fun close() {
        if (disposed) return
        disposed = true
        worker.removeCallbacks(maintenance); worker.removeCallbacks(asrWatchdog)
        if (state.running && !closing) stop()
        // Running/stopping records own the writer barrier and ASR completion
        // (or the existing bounded drain timeout). Only that terminal path
        // may release the engines. An idle controller can release immediately.
        worker.post { if (!state.running && !closing) teardownAfterStop() }
    }
    private fun teardownAfterStop() {
        if (teardownDone) return
        teardownDone = true
        generation++
        try {
            cancelASR(); tail?.close(); tail = null
            engines.values.forEach { it.close() }; engines.clear()
            summarizer.close(); inference.shutdownNow()
        } finally {
            worker.removeCallbacksAndMessages(null)
            // A part already being written finishes; nothing new is queued for the archive.
            storeThread.quitSafely()
            writerThread.quitSafely(); thread.quitSafely()
            ownership.release()
        }
    }
}

/**
 * Channel 1 is the wearer's mic, channel 2 the outside mic, and the wearer's own voice reaches both. When a
 * 20 ms frame is clearly louder on channel 1 than on channel 2 (by [marginDb]) and channel 1 is above a speech
 * floor, the wearer is talking, so channel 2 is silenced (plus a short hangover) and the same words are not
 * transcribed twice as someone else's. A loud outside sound raises both channels about equally, so the ratio,
 * not channel 1's level alone, decides. Channel 1 itself passes unchanged.
 */
internal class SelfVoiceGate(private val marginDb: Double,
    /** Below this channel-1 level (dBFS) the frame is silence, whatever the ratio. */
    private val floorDb: Double = -50.0,
    /** Frames (20 ms each) to keep muting after the last own-voice frame. */
    private val holdFrames: Int = 15) {
    private var hold = 0
    @Volatile private var total = 0L
    @Volatile private var muted = 0L
    fun summary() = if (total == 0L) "" else "본인 목소리로 판단해 채널 2 무음 처리: ${muted * 100 / total}% (기준 ${marginDb.toInt()} dB)"
    fun apply(pcm: ConversationPCM): ConversationPCM {
        val self = pcm.channels[0]; val outside = pcm.channels[1]
        val out = outside.copyOf()
        var start = 0
        while (start < self.size) {
            val end = minOf(start + FRAME, self.size)
            var a = 1e-10; var b = 1e-10
            for (i in start until end) { a += self[i] * self[i]; b += outside[i] * outside[i] }
            val level = 10 * kotlin.math.log10(a / (end - start))
            val ratio = 10 * kotlin.math.log10(a / b)
            if (level > floorDb && ratio >= marginDb) hold = holdFrames + 1   // this frame, then the hold
            total++
            if (hold > 0) { hold--; muted++; out.fill(0f, start, end) }
            start = end
        }
        return ConversationPCM(listOf(self, out))
    }
    private companion object {
        const val FRAME = 320        // 20 ms at 16 kHz
    }
}

/**
 * Glasses-side speech flags for always-on audio: each A3 batch carries vpuMask/vadMask with one bit per
 * 20 ms Opus frame. Frames either mask marks as speech, plus a short lead-in and hangover, pass to ASR;
 * the rest is silenced so background noise is not transcribed. Flags arrive with their batch before the
 * decoder emits its PCM, which gives the lead-in for free. Without flags, audio passes unchanged.
 */
internal class VoiceGate {
    private enum class Flag { SPEECH, SILENCE, UNKNOWN }
    private val flags = java.util.ArrayDeque<Flag>()
    // Writer-thread state.
    private var position = 0
    private var open = true
    private var hold = 0
    private var bypassRound = false
    @Volatile private var total = 0L
    @Volatile private var passed = 0L
    fun offer(frames: List<Boolean?>) {
        if (bypassRound) return
        // Evicting the oldest flags shifts all remaining masks onto earlier PCM.
        // An empty activity batch signals unsupported PCM timing. On either
        // condition, preserve speech by passing this round unfiltered.
        if (frames.isEmpty() || frames.size > MAX_PENDING - flags.size) {
            flags.clear(); bypassRound = true; open = true; hold = 0
            return
        }
        frames.forEach { flags.addLast(when (it) {
            true -> Flag.SPEECH
            false -> Flag.SILENCE
            null -> Flag.UNKNOWN
        }) }
    }
    fun reset() { clearFlags(); total = 0; passed = 0 }
    /** Writer-thread round boundary. Retain session statistics, not the old
     * frame position or speech hangover. */
    fun clearFlags() { flags.clear(); position = 0; open = true; hold = 0; bypassRound = false }
    fun summary() = if (bypassRound) "안경 음성 감지 동기화 불확실 · 현재 라운드 필터링 중지"
        else if (total == 0L) "" else "안경 음성 감지: 확인된 프레임의 ${passed * 100 / total}%를 인식에 사용"
    /** Writer thread. Returns a copy with non-speech frames zeroed. */
    fun apply(pcm: ConversationPCM): ConversationPCM {
        if (bypassRound) return pcm
        var out: List<FloatArray>? = null
        for (index in 0 until pcm.frames) {
            if (position == 0) {
                val next = flags.pollFirst()
                if (next == null || next == Flag.UNKNOWN) {
                    open = true
                    if (hold > 0) hold--
                } else {
                    total++
                    if (next == Flag.SPEECH || flags.asSequence().take(LEAD).any { it == Flag.SPEECH }) hold = HANG
                    open = hold > 0; if (hold > 0) hold--
                    if (open) passed++
                }
            }
            if (!open) {
                val muted = out ?: pcm.channels.map { it.copyOf() }.also { out = it }
                muted.forEach { it[index] = 0f }
            }
            position = (position + 1) % FRAME
        }
        return out?.let { ConversationPCM(it) } ?: pcm
    }
    private companion object {
        const val FRAME = 320       // 20 ms at 16 kHz
        const val LEAD = 10         // 200 ms before speech
        const val HANG = 25         // 500 ms after speech
        const val MAX_PENDING = 150
    }
}
