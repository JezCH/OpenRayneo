// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10
import kotlin.math.sqrt

/** Decodes caption or prompt Opus streams. PCM is consumed on this worker, never stored or uploaded. */
internal class PromptAudio(private val consume: (ShortArray, ShortArray) -> Unit = { _, _ -> }) {
    data class State(
        val active: Boolean = false, val channels: Int = 2, val packets: Long = 0, val samples: Long = 0,
        val left: Double = 0.0, val right: Double = 0.0, val lastAudio: Long = 0,
        val receivedPackets: Long = 0,
        val dropped: Int = 0, val error: String? = null,
        // Monotonic phone-side observations only; not physical speech timestamps.
        val startedAt: Long = 0L, val firstPacketAt: Long = 0L, val firstPcmAt: Long = 0L,
        val lastPacketAt: Long = 0L, val maxPacketGapMs: Long = 0L,
        val packetRunStartedAt: Long = 0L,
        // Optional presentation-only observation, never a decoder success criterion.
        val opticalSpectrum: EdithSpectrum.Sample? = null,
    ) {
        /** Stable milestones, suitable for bounded diagnostic exports; no speech or device identifiers. */
        fun diagnosticTiming(): String {
            val receive = if (startedAt > 0L && firstPacketAt >= startedAt) firstPacketAt - startedAt else -1L
            val decode = if (firstPacketAt > 0L && firstPcmAt >= firstPacketAt) firstPcmAt - firstPacketAt else -1L
            return "startToPacketMs=$receive packetToPcmMs=$decode maxPacketGapMs=${if (receivedPackets > 1L) maxPacketGapMs else -1L}"
        }
        fun timingSummary(): String {
            if (startedAt == 0L) return "현재 디코더 측정 없음"
            val receive = if (firstPacketAt >= startedAt) "${firstPacketAt - startedAt}ms" else "대기"
            val decode = if (firstPacketAt > 0L && firstPcmAt >= firstPacketAt) "${firstPcmAt - firstPacketAt}ms" else "대기"
            val gap = if (receivedPackets > 1) "${maxPacketGapMs}ms" else "측정 전"
            return "디코더 시작→첫 패킷: $receive · 첫 패킷→첫 PCM: $decode · 최대 수신 간격: $gap"
        }
        /** Phone-side evidence only. A quiet/packet-suppressed interval is
         * not proof of a disconnected microphone or a failed decoder. */
        fun phaseAt(now: Long): AudioPhase = when {
            !active -> AudioPhase.STOPPED
            error != null -> AudioPhase.FAILED
            receivedPackets == 0L || lastPacketAt <= 0L -> AudioPhase.WAITING_PACKET
            now - lastPacketAt > 3_000L && (lastAudio == 0L || now - lastAudio > 3_000L) -> AudioPhase.WAITING_PACKET
            // A resumed packet after a quiet interval gets its own PCM wait
            // window; time spent without packets is not decoder delay.
            now - maxOf(lastAudio, packetRunStartedAt.takeIf { it > 0L } ?: firstPacketAt) > 3_000L -> AudioPhase.STALLED
            lastAudio == 0L || lastAudio < packetRunStartedAt -> AudioPhase.WAITING_PCM
            else -> AudioPhase.RECEIVING
        }
        fun summary(now: Long = SystemClock.elapsedRealtime()): String {
            when (phaseAt(now)) {
                AudioPhase.STOPPED -> return "안경 음성 수신이 중지됨"
                AudioPhase.FAILED -> return "안경 오디오: $error"
                AudioPhase.WAITING_PACKET -> return if (receivedPackets == 0L) "오디오 세션 확인됨, 첫 안경 오디오 패킷 대기"
                    else "최근 오디오 패킷 없음 · 무음/송신 대기 또는 연결 상태 확인 필요"
                AudioPhase.WAITING_PCM -> return "수신: ${receivedPackets}개 오디오 패킷, 디코딩 출력 대기"
                AudioPhase.STALLED -> return "최근 오디오 패킷 수신 · PCM 출력 지연 (원인 미확정)"
                AudioPhase.RECEIVING -> Unit
            }
            fun db(value: Double) = if (value <= 0.00001) "무음" else "${(20 * log10(value)).toInt()} dBFS"
            val levels = if (channels == 1) "안경 모노 · ${db(left)}" else "안경 스테레오 · 채널 1 ${db(left)} · 채널 2 ${db(right)}"
            return "$levels\n디코딩됨 ${samples / 48_000}초 · 버림 ${dropped}개 패킷"
        }
        fun coordinatorState(): AudioState {
            val now = SystemClock.elapsedRealtime()
            return AudioState(phaseAt(now), summary(now))
        }

    }
    private val thread = HandlerThread("glasses-opus").apply { start() }
    private val worker = Handler(thread.looper)
    private var budget = DecoderQueueBudget()
    /** Called only once for the current generation, before stop can reset the state.
     * Consumers may latch loss, but must not do I/O or restart the decoder here. */
    var onLoss: ((String) -> Unit)? = null
    @Volatile private var generation = 0
    @Volatile var state = State(); private set
    private data class OpticalLease(val session: Long, val until: Long)
    @Volatile private var opticalLease = OpticalLease(0L,0L)
    // Owned solely by the decoder worker, never by Compose.
    private var spectrumWindow: EdithSpectrum.Window? = null

    internal fun opticalState(session: Long): State {
        val current = state
        if (current.active && current.error == null && session > 0 && current.startedAt == session)
            opticalLease = OpticalLease(session,SystemClock.elapsedRealtime()+200L)
        return current
    }
    private fun releaseSpectrum() {
        spectrumWindow?.reset()
        spectrumWindow = null
    }
    private var codec: MediaCodec? = null
    private var timestamp = 0L
    private var decodeChannels = 2
    private var outputChannels = 2
    private var outputEncoding = AudioFormat.ENCODING_PCM_16BIT
    private var outputRate = 48_000
    // Worker-owned marker; a stopped generation cannot drain a new codec.
    private var tailDrainGeneration = -1
    private var tailDrainDeadlineMs = 0L
    private val info = MediaCodec.BufferInfo()
    // LifeLog retains one capture generation across ordinary peer rounds.
    // Admission is synchronized; the codec and decoded count are worker-owned.
    private var lifeLogMode = false
    private var lifeLogRoundOpen = false
    private var roundActions = 0
    private var roundFrames = 0L
    // Ingress-monitor owned. Count accepted duration even before codec input.
    private var admittedFrames = 0L

    @Synchronized fun start(channels: Int = 2, lifeLog: Boolean = false) {
        val current = ++generation
        worker.removeCallbacksAndMessages(budget)
        budget = DecoderQueueBudget()
        lifeLogMode = lifeLog; lifeLogRoundOpen = false; roundActions = 0; admittedFrames = 0L
        state = State(active = true, channels = channels, startedAt = SystemClock.elapsedRealtime())
        worker.post {
            release()
            releaseSpectrum()
            if (current != generation) return@post
            try {
                if (!lifeLog) openDecoder(channels)
            } catch (error: Exception) {
                release()
                signalLoss(current, "디코더 시작 실패: ${error.message}", dropped = false)
            }
        }
    }

    private fun openDecoder(channels: Int) {
        decodeChannels = channels
        val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        codec = decoder
        decoder.configure(glassesOpusFormat(channels), null, null, 0); decoder.start()
        timestamp = 0; roundFrames = 0
        outputChannels = channels; outputRate = 48_000; outputEncoding = AudioFormat.ENCODING_PCM_16BIT
    }

    // All three operations are submitted from the existing ingress owner.
    // Keep the next round's masks and ASR boundary behind the old round's
    // admitted packets and EOS. A hard stop still retires the entire queue.
    @Synchronized fun beginLifeLogRound(boundary: () -> Unit) {
        if (!lifeLogMode || !state.active || state.error != null || lifeLogRoundOpen) return
        lifeLogRoundOpen = true
        queueRoundAction { current ->
            release(); releaseSpectrum()
            openDecoder(1)
            roundCallback(current, boundary)
        }
    }
    @Synchronized fun lifeLogActivity(deliver: () -> Unit) {
        if (!lifeLogMode || !lifeLogRoundOpen || state.error != null) return
        queueRoundAction { current -> roundCallback(current, deliver) }
    }
    @Synchronized fun endLifeLogRound(boundary: () -> Unit) {
        if (!lifeLogMode || !lifeLogRoundOpen || state.error != null) return
        lifeLogRoundOpen = false
        queueRoundAction { current ->
            val decoder = checkNotNull(codec)
            val complete = if (timestamp == 0L) true else LifeLogRoundDrain.finish(
                SystemClock::elapsedRealtime,
                { current == generation && state.error == null },
                {
                    val index = decoder.dequeueInputBuffer(5_000)
                    if (index >= 0) decoder.queueInputBuffer(index, 0, 0, timestamp, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    index >= 0
                },
                { deadline -> drain(decoder, current, outputWaitUs = 2_000L, deadlineMs = deadline) },
                { roundFrames == timestamp * 48_000L / 1_000_000L })
            release(); releaseSpectrum()
            if (complete) roundCallback(current, boundary)
        }
    }
    /** Called under the ingress monitor; the existing packet budget is shared
     * by all rounds of this capture. Bound metadata/control tasks separately. */
    private fun queueRoundAction(action: (Int) -> Unit) {
        val current = generation
        if (roundActions >= 256) {
            signalLoss(current, "종일 기록 라운드 대기 한도 초과 · 음성 누락 가능"); return
        }
        roundActions++
        val submitted = worker.postAtTime({
            try {
                if (current == generation && state.error == null) action(current)
            } catch (error: Exception) {
                release(); releaseSpectrum()
                signalLoss(current, "종일 기록 라운드 처리 실패 · 음성 누락 가능: ${error.message}")
            } finally {
                synchronized(this) { if (current == generation) roundActions-- }
            }
        }, budget, SystemClock.uptimeMillis())
        if (!submitted) {
            roundActions--
            signalLoss(current, "종일 기록 라운드 등록 실패 · 음성 누락 가능")
        }
    }
    @Synchronized private fun roundCallback(current: Int, callback: () -> Unit) {
        if (current == generation && state.error == null) callback()
    }

    @Synchronized fun accept(packet: ByteArray) {
        if (!state.active || packet.isEmpty() || state.error != null ||
            (lifeLogMode && !lifeLogRoundOpen)) return
        val current = generation
        val now = SystemClock.elapsedRealtime()
        state = state.copy(receivedPackets = state.receivedPackets + 1,
            firstPacketAt = if (state.firstPacketAt == 0L) now else state.firstPacketAt,
            lastPacketAt = now, maxPacketGapMs = if (state.lastPacketAt == 0L) 0L else
                maxOf(state.maxPacketGapMs, now - state.lastPacketAt),
            packetRunStartedAt = if (state.lastPacketAt == 0L || now - state.lastPacketAt > 3_000L) now else state.packetRunStartedAt)
        val duration = try { opusPacketDurationUs(packet).also { require(it in 2500L..120000L) } } catch (_: Exception) {
            signalLoss(current, "잘못된 Opus 패킷 · 음성 누락 가능"); return
        }
        val reservation = budget
        val ordinaryCapture = !lifeLogMode
        if (!reservation.reserve(duration)) {
            signalLoss(current, "오디오 디코더 대기 한도 초과 · 음성 누락"); return
        }
        admittedFrames += duration * 48_000L / 1_000_000L
        val copy = packet.copyOf()
        val submitted = worker.postAtTime({
            try {
                if (current != generation || state.error != null) return@postAtTime
                val decoder = codec ?: run { signalLoss(current, "오디오 디코더 없음 · 음성 누락"); return@postAtTime }
                // RFC 6716 §2.1.2 permits mono-coded frames inside a stereo input stream.
                // Do not infer physical channel roles from the packet's TOC stereo bit.
                // A single MediaCodec TRY_AGAIN_LATER is backpressure, not
                // lost audio. Give the same not-yet-submitted packet a bounded
                // chance to acquire an input buffer without replaying a write.
                val deadline = SystemClock.elapsedRealtime() + 100L
                var index = -1
                do {
                    if (current != generation || state.error != null) return@postAtTime
                    // Before input, drain immediately available output only.
                    // Waiting for output that needs this very packet adds latency.
                    drain(decoder, current, outputWaitUs = 0L)
                    if (current != generation || state.error != null) return@postAtTime
                    index = decoder.dequeueInputBuffer(5_000)
                } while (index < 0 && SystemClock.elapsedRealtime() < deadline)
                if (index < 0) { signalLoss(current, "디코더 입력 지연 · 음성 누락"); return@postAtTime }
                if (current != generation || state.error != null) return@postAtTime
                decoder.getInputBuffer(index)!!.apply { clear(); put(copy) }
                decoder.queueInputBuffer(index, 0, copy.size, timestamp, 0)
                timestamp += duration
                publish(current) { it.copy(packets = it.packets + 1) }
                drain(decoder, current)
                if (ordinaryCapture) scheduleIdleOutputDrain(decoder, current, reservation)
            } catch (error: Exception) {
                release()
                signalLoss(current, "오디오 디코딩 실패 · 음성 누락: ${error.message}")
            } finally { reservation.release(duration) }
        }, reservation, SystemClock.uptimeMillis())
        if (!submitted) {
            reservation.release(duration)
            signalLoss(current, "오디오 처리 작업 등록 실패 · 음성 누락")
        }
    }

    /** MediaCodec may deliver the final submitted output after TRY_AGAIN_LATER,
     * with no further input packet to drive drain(). Don't block the next input,
     * submit EOS, or keep polling indefinitely. Only already submitted PCM is
     * eligible; LifeLog retains its existing ordered EOS drain. */
    private fun scheduleIdleOutputDrain(decoder: MediaCodec, current: Int, reservation: DecoderQueueBudget) {
        fun pending() = current == generation && state.active && state.error == null &&
            codec === decoder && roundFrames < timestamp * 48_000L / 1_000_000L
        if (!pending()) return
        // Extend only for a newly submitted packet, never for an idle poll.
        tailDrainDeadlineMs = SystemClock.elapsedRealtime() + 100L
        if (tailDrainGeneration == current) return
        tailDrainGeneration = current
        fun clear() { if (tailDrainGeneration == current) tailDrainGeneration = -1 }
        fun enqueue() {
            if (!pending() || SystemClock.elapsedRealtime() >= tailDrainDeadlineMs) { clear(); return }
            val submitted = worker.postAtTime({
                try {
                    if (pending() && SystemClock.elapsedRealtime() < tailDrainDeadlineMs) {
                        drain(decoder, current, outputWaitUs = 0L, deadlineMs = tailDrainDeadlineMs)
                        enqueue()
                    } else clear()
                } catch (error: Exception) {
                    clear()
                    if (current == generation && codec === decoder) {
                        release()
                        signalLoss(current, "오디오 디코딩 실패 · 음성 누락: ${error.message}")
                    }
                }
            }, reservation, SystemClock.uptimeMillis() + 5L)
            if (!submitted) clear()
        }
        enqueue()
    }

    private fun drain(decoder: MediaCodec, current: Int, outputWaitUs: Long = 1_000L,
                      deadlineMs: Long = Long.MAX_VALUE): Boolean {
        while (current == generation && state.error == null && SystemClock.elapsedRealtime() < deadlineMs) {
            val index = decoder.dequeueOutputBuffer(info, outputWaitUs)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return false
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = decoder.outputFormat
                outputChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                outputRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                outputEncoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
            } else if (index >= 0) {
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                try {
                    check(outputChannels in 1..2 && outputRate == 48_000 && outputEncoding == AudioFormat.ENCODING_PCM_16BIT) { "디코딩 출력이 요청한 PCM16 형식과 일치하지 않음" }
                    if (info.size == 0) {
                        if (eos) return true
                        continue
                    }
                    check(info.size % (2 * outputChannels) == 0) { "디코딩 PCM 프레임 길이 오류" }
                    val pcm = decoder.getOutputBuffer(index)!!.order(ByteOrder.LITTLE_ENDIAN)
                    pcm.position(info.offset); pcm.limit(info.offset + info.size)
                    val count = info.size / (2 * outputChannels)
                    val actualChannels = outputChannels
                    val left = ShortArray(count); val right = ShortArray(if (actualChannels == 2) count else 0)
                    var leftPower = 0.0; var rightPower = 0.0
                    for (i in 0 until count) {
                        left[i] = pcm.short
                        leftPower += left[i].toDouble() * left[i]
                        if (outputChannels == 2) {
                            val value = pcm.short
                            if (actualChannels == 2) { right[i] = value; rightPower += value.toDouble() * value }
                        }
                    }
                    if (current != generation || count == 0) continue
                    // Optional bounded FFT runs outside the synchronized publication.
                    // No second capture or queue of raw PCM. Failure of artwork analysis
                    // must not fail caption/recording; keep RMS and existing PCM delivery.
                    val at = SystemClock.elapsedRealtime()
                    val lease = opticalLease
                    val session = state.startedAt
                    val wanted = lease.session == session && session > 0 && at <= lease.until
                    val spectrum = if (wanted) {
                        try {
                            val window = spectrumWindow ?: EdithSpectrum.Window().also { spectrumWindow = it }
                            window.accept(left,right,at,session)
                        } catch (_: Exception) {
                            releaseSpectrum()
                            null
                        }
                    } else {
                        if (spectrumWindow != null) releaseSpectrum()
                        null
                    }
                    publish(current) {
                        if (it.error != null) return@publish it
                        val now = SystemClock.elapsedRealtime()
                        consume(left, right)
                        roundFrames += count
                        it.copy(channels = actualChannels, samples = it.samples + count, left = sqrt(leftPower / count) / 32768,
                            right = sqrt(rightPower / count) / 32768, lastAudio = now,
                            firstPcmAt = if (it.firstPcmAt == 0L) now else it.firstPcmAt,
                            opticalSpectrum = if (wanted && it.startedAt == session)
                                (spectrum ?: it.opticalSpectrum)?.takeIf { sample -> sample.fresh(now,it.startedAt) } else null,
                            error = null)
                    }
                } finally { decoder.releaseOutputBuffer(index, false) }
                if (eos) return true
            }
        }
        return false
    }

    @Synchronized fun stop(reportDiscarded: Boolean = false) {
        if (stopAndDetectDiscarded(lifeLogMode || reportDiscarded)) {
            onLoss?.invoke("녹음 종료 시 미처리 음성 있음 · 확보된 원본만 저장")
        }
    }

    /** Stops an active capture for native wake reinvocation without invoking [onLoss],
     * returning true when admitted packets had not yet been fully decoded to PCM. */
    @Synchronized fun stopForNativeReinvoke(): Boolean = stopAndDetectDiscarded(checkDiscarded = true)

    private fun stopAndDetectDiscarded(checkDiscarded: Boolean): Boolean {
        // A hard stop may discard admitted packets or buffered codec output.
        // Do not equate an empty task queue with complete PCM delivery.
        val incomplete = checkDiscarded && state.active && state.error == null &&
            admittedFrames != state.samples
        ++generation
        worker.removeCallbacksAndMessages(budget)
        budget = DecoderQueueBudget()
        lifeLogMode = false; lifeLogRoundOpen = false; roundActions = 0; admittedFrames = 0L
        state = State()
        opticalLease = OpticalLease(0L,0L)
        worker.post { release(); releaseSpectrum() }
        return incomplete
    }
    fun close(reportDiscarded: Boolean = false) { stop(reportDiscarded); thread.quitSafely() }
    // Never silently compress a lost audio interval into later PCM. Halt
    // this generation and expose the loss before its consumer finalizes.
    @Synchronized private fun signalLoss(current: Int, message: String, dropped: Boolean = true) {
        if (current != generation || !state.active || state.error != null) return
        state = state.copy(error = message, dropped = state.dropped + if (dropped) 1 else 0, opticalSpectrum = null)
        opticalLease = OpticalLease(0L,0L)
        worker.removeCallbacksAndMessages(budget)
        // Release on the decoder's serial worker, never from the ingress
        // callback. A later generation owns its own start/release sequence.
        worker.post { if (current == generation) { release(); releaseSpectrum() } }
        onLoss?.invoke(message)
    }
    @Synchronized private fun publish(current: Int, update: (State) -> State) {
        if (current == generation) state = update(state)
    }
    private fun release() { codec?.let { runCatching { it.stop() }; runCatching { it.release() } }; codec = null }

}

internal object LifeLogRoundDrain {
    private const val LIMIT_MS = 1_000L
    fun finish(now: () -> Long, current: () -> Boolean, tryEos: () -> Boolean,
               drain: (Long) -> Boolean, complete: () -> Boolean): Boolean {
        val deadline = now() + LIMIT_MS
        var submitted = false
        while (current() && now() < deadline) {
            if (!submitted) submitted = tryEos()
            if (drain(deadline)) {
                if (!current()) return false
                check(submitted && complete()) { "종일 기록 종료 PCM 길이 불일치" }
                return true
            }
        }
        if (!current()) return false
        error("종일 기록 디코더 종료 확인 지연 · 음성 누락 가능")
    }
}

internal fun glassesOpusFormat(channels: Int): MediaFormat {
    require(channels in 1..2)
    val header = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        .put("OpusHead".toByteArray(Charsets.US_ASCII)).put(1).put(channels.toByte()).putShort(0)
        .putInt(48_000).putShort(0).put(0).array()
    return MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48_000, channels).apply {
        setByteBuffer("csd-0", ByteBuffer.wrap(header))
        setByteBuffer("csd-1", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0).apply { flip() })
        setByteBuffer("csd-2", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(80_000_000).apply { flip() })
        setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
    }
}

/** RFC 6716 TOC duration shared by live and archive decoders. */
internal fun opusPacketDurationUs(packet: ByteArray, offset: Int = 0, length: Int = packet.size - offset): Long {
    require(offset >= 0 && length > 0 && offset <= packet.size - length)
    val toc = packet[offset].toInt() and 255
    val frameUs = when {
        toc and 128 != 0 -> 2_500L shl ((toc ushr 3) and 3)
        toc and 96 == 96 -> if (toc and 8 != 0) 20_000L else 10_000L
        else -> (10_000L shl ((toc ushr 3) and 3)).coerceAtMost(60_000L)
    }
    val count = when (toc and 3) {
        0 -> 1
        3 -> { require(length >= 2); packet[offset + 1].toInt() and 63 }
        else -> 2
    }
    return frameUs * count
}
