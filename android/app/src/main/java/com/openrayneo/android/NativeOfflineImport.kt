// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteOrder
import java.io.File
import java.security.KeyStore
import java.util.BitSet
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import java.util.concurrent.Executors

/** One explicitly requested or consented completed-session offline recording.
 * No source deletion or automatic replay. Authenticated staging survives interruption.
 * Re-entry requires fresh selection and inventory; no auto replay.
 * Only authenticated, selected UUID ranges may contribute to the completed record. */
internal class NativeOfflineImport(
    context: Context, private val main: Handler, private val requests: GlassesRequests,
    private val repository: ConversationRepository, private val changed: (Boolean, String) -> Unit,
    private val refresh: () -> Unit
) {
    companion object {
        const val MAX_BYTES = 64 * 1024 * 1024
        private const val MAX_PENDING_BYTES = 2 * 1024 * 1024
        private const val MAX_PENDING_EVENTS = 512
        private const val STAGING_KEY = "openrayneo.native-recording-staging"
        private val keyLock = Any()
        internal fun stagingKey(root: File): SecretKey = synchronized(keyLock) {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(STAGING_KEY, null) as? SecretKey)?.let { return@synchronized it }
            // A missing key must not be silently replaced if old encrypted
            // pages exist, even if an earlier process did not finish decoding.
            check(root.listFiles()?.none { dir -> dir.isDirectory &&
                dir.listFiles()?.any { it.name.endsWith(".enc") || it.name.endsWith(".enc.new") } == true } == true) {
                "이전 녹음의 암호화 키를 확인할 수 없습니다"
            }
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(STAGING_KEY,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            }.generateKey()
        }
        internal fun recordingId(device: String, uuid: String): String =
            UUID.nameUUIDFromBytes(("rayneo-offline:" + device + ":" + uuid).toByteArray(Charsets.UTF_8)).toString()
        internal fun liveIdentity(id: String) = id + "-live"
        fun supports(item: NativeOfflineRecording) =
            item.uuid.matches(Regex("[A-Za-z0-9-]{1,80}")) &&
                item.reportedBytes?.let { it in 240L..MAX_BYTES.toLong() && it % 240L == 0L } == true
    }
    private val staging = File(context.noBackupFilesDir, "native-recording-staging").apply { mkdirs() }
    private val audioDirectory = context.filesDir
    private val audio = MeetingAudioStore(context.applicationContext)
    private val worker = Executors.newSingleThreadExecutor()
    private class Transfer(val item: NativeOfflineRecording, val id: String, val allowed: () -> Boolean,
                           val automaticDevice: String?, val completedCallback: (() -> Unit)?) {
        lateinit var coverage: NativeRecordingCoverage
        fun closeCoverage(checkpoint: Boolean = false, committed: Boolean = false) {
            if (::coverage.isInitialized) {
                try {
                    if (committed) coverage.discardCommitted()
                    else if (checkpoint) coverage.flush()
                } finally { coverage.close() }
            }
        }
        fun retainedBytes(): Int = if (::coverage.isInitialized) coverage.count else 0
        val attemptCoverage = BitSet()
        val size = checkNotNull(item.reportedBytes).toInt()
        var completed = false
        var fullCoverage = false
        var pendingBytes = 0
        var pendingEvents = 0
        // Bad ingress closes admission, but already accepted ranges still own
        // their queued writes. Only the worker latches an actual storage failure.
        var inputRejected: String? = null // main owner
        var writerFailed = false // worker owner
        var cleanupQueued = false
        @Volatile var dispatched = false
        var writeConfirmed = false
        @Volatile var decoding = false
        @Volatile var cancelled = false
        // A lost link closes ingress immediately, but accepted ranges still
        // belong to this explicitly selected transfer and can be checkpointed.
        @Volatile var drainAcceptedOnLinkLoss = false
        @Volatile var committing = false
        var lastProgress = SystemClock.elapsedRealtime()
        var coveredBytes = 0
        var markers = emptyList<NativeRecordingMarker>()
        var lastUi = 0L
        fun ready() = writeConfirmed && completed && fullCoverage && pendingEvents == 0
    }
    @Volatile private var active: Transfer? = null
    @Volatile private var closed = false
    val busy get() = active != null
    fun start(item: NativeOfflineRecording, device: String, allowed: () -> Boolean,
              automaticDevice: String? = null, completed: (() -> Unit)? = null) {
        check(!closed && !busy && allowed() && supports(item)) { "새 녹음 목록과 연결 상태를 확인하세요" }
        val id = recordingId(device, item.uuid)
        check(!repository.hasRecord(id)) { "이미 저장된 안경 녹음입니다" }
        check(automaticDevice == null || automaticDevice == device)
        val job = Transfer(item, id, allowed, automaticDevice, completed)
        // Raw staging plus 16 kHz stereo PCM and bounded overhead.
        val reserve = 16L * 1024 * 1024
        val pcmBytes = job.size.toLong() / 240 * 1280
        check(staging.usableSpace > job.size.toLong() + pcmBytes + reserve &&
            audioDirectory.usableSpace > pcmBytes + reserve) { "녹음 저장 공간이 부족합니다" }
        active = job
        changed(true, "암호화 녹음 저장소 확인 중")
        worker.execute {
            val prepared = runCatching {
                val identity = job.id + "-" + job.size
                val key = stagingKey(staging)
                job.coverage = NativeRecordingCoverage(job.size, File(staging, identity), identity, key)
                val liveId = liveIdentity(job.id)
                val liveDir = File(staging, liveId)
                if (File(liveDir, "coverage.enc").isFile) {
                    NativeRecordingCoverage(MAX_BYTES, liveDir, liveId, key).use {
                        it.mergeInto(job.coverage)
                        job.markers = it.loadMarkerPayload()?.let { payload ->
                            NativeRecordingMarker.parseList(JSONArray(payload.toString(Charsets.UTF_8)))
                        } ?: emptyList()
                    }
                }
                job.coverage.count
            }
            main.post {
                if (active === job && !job.cancelled && !closed) {
                    if (prepared.isFailure) fail(job, "녹음 복구 저장소 준비 실패 · 안경 원본 유지")
                    else {
                        job.coveredBytes = prepared.getOrThrow()
                        job.fullCoverage = job.coveredBytes == job.size
                        request(job, job.coveredBytes)
                    }
                }
            }
        }
    }

    private fun request(job: Transfer, recoveredBytes: Int) {
        val item = job.item
        val permitted = { !closed && active === job && !job.cancelled && job.allowed() }
        changed(true, if (recoveredBytes > 0) "이전 수신 데이터 복구 · 안경 상태 재확인 중"
            else "안경 녹음 상태와 선택한 항목 재확인 중")
        requests.withPermission(permitted) { requests.perform({
            val status = requests.request(0x0e, 5, JSONObject().put("uuid", "").put("action", 1)) { type, body ->
                NativeRecorderState.fromReport(type, body.opt("action"), body.opt("state")).confirmed
            }
            check(status != null && NativeRecorderState.fromReport(5, status.opt("action"), status.opt("state")) == NativeRecorderState.IDLE)
            val list = requests.request(0x0e, 12, JSONObject().put("action", 1)) { type, body ->
                NativeOfflineRecordingList.parse(type, body) != null
            }
            check(NativeOfflineRecordingList.parse(12, checkNotNull(list))?.items?.singleOrNull { it.uuid == item.uuid } == item) {
                "녹음 목록 또는 크기 변경 · 다시 조회하세요"
            }
            // Existing selected sync contract: send the explicit UUID and size,
            // never omit items (whole-device import), never set deleteOther.
            val body = JSONObject().put("action", 2).put("total_items", 1).put("deleteOther", false)
                .put("items", JSONArray().put(JSONObject().put("uuid", item.uuid).put("offlineSize", item.reportedBytes)))
            requests.requestWithDispatch(0x0e, 12, body, wait = false, onDispatched = { job.dispatched = true })
        }) { result ->
            if (active === job && !job.cancelled) {
                if (result.isFailure || !permitted()) fail(job, "녹음 전송 요청 실패 · 원본 유지")
                else {
                    job.writeConfirmed = true
                    job.lastProgress = SystemClock.elapsedRealtime()
                    publishReceiving(job, force = true)
                    finishIfReady(job)
                }
            }
        } }
    }
    private fun publishReceiving(job: Transfer, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (job.inputRejected != null || !job.writeConfirmed || (!force && now - job.lastUi < 1000L)) return
        job.lastUi = now
        val percentage = job.coveredBytes.toLong() * 100L / job.size
        changed(true, if (job.fullCoverage) "전체 범위 확보 · 안경 완료 신호 확인 중"
            else "안경 녹음 수신 중 · 검증된 범위 $percentage%")
    }
    fun receive(frame: ProtocolCodec.Frame) {
        val job = active ?: return
        if (job.cancelled || job.decoding || !job.dispatched || frame.protocol != 0x0e || frame.acknowledgement) return
        if (!job.allowed()) { fail(job, "녹음 상태 또는 연결 변경 · 원본 유지"); return }
        if (job.inputRejected != null) return
        val message = frame.decodedMessage
        if (message.version != 1 || message.type !in setOf(3, 6)) return
        val body = runCatching { JSONObject(message.json ?: "") }.getOrNull() ?: return
        if (body.opt("uuid") != job.item.uuid) return
        if (message.type == 6 && body.opt("completed") != true) return
        val data = if (message.type == 3) message.audio else null
        val offset = if (message.type == 3) when (val n = body.opt("offset")) {
            is Int -> n
            is Long -> n.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()
            else -> null
        } else null
        if (message.type == 3 && (data == null || data.isEmpty() || offset == null ||
                offset < 0 || offset > job.size - data.size)) {
            rejectInput(job, "녹음 데이터 범위 오류 · 원본 유지"); return
        }
        val bytes = data?.size ?: 0
        if (job.pendingEvents >= MAX_PENDING_EVENTS || bytes > MAX_PENDING_BYTES - job.pendingBytes) {
            rejectInput(job, "녹음 저장 대기 한도 초과 · 원본 유지, 다시 시도"); return
        }
        job.pendingEvents++
        job.pendingBytes += bytes
        worker.execute {
            val result = runCatching {
                if (closed || job.writerFailed || (job.cancelled && !job.drainAcceptedOnLinkLoss)) false
                else if (data != null) {
                    val from = checkNotNull(offset)
                    val added = job.coverage.add(from, data)
                    // A whole-item replay can legitimately deliver bytes from
                    // a prior checkpoint for a long time. Count unique bytes
                    // in this attempt too, not repeated copies of one packet.
                    val attemptProgress = job.attemptCoverage.nextClearBit(from) < from + data.size
                    job.attemptCoverage.set(from, from + data.size)
                    job.coverage.checkpointIfDue()
                    added || attemptProgress
                } else false
            }
            // The next FIFO task may run before the main failure callback.
            if (result.isFailure) job.writerFailed = true
            val verifiedBytes = if (result.isSuccess && !job.cancelled && !closed) job.coverage.count else 0
            main.post {
                job.pendingEvents--
                job.pendingBytes -= bytes
                if (active === job && !job.cancelled && !closed) {
                    if (result.isFailure) fail(job, "녹음 중복 내용 또는 임시 저장 오류 · 원본 유지")
                    else {
                        if (result.getOrDefault(false) || (message.type == 6 && !job.completed))
                            job.lastProgress = SystemClock.elapsedRealtime()
                        if (message.type == 6) job.completed = true
                        job.coveredBytes = verifiedBytes
                        job.fullCoverage = verifiedBytes == job.size
                        val rejected = job.inputRejected
                        if (rejected != null) {
                            if (job.pendingEvents == 0) fail(job, rejected)
                        } else {
                            publishReceiving(job)
                            finishIfReady(job)
                        }
                    }
                }
            }
        }
    }
    private fun rejectInput(job: Transfer, notice: String) {
        if (job.inputRejected != null) return
        job.inputRejected = notice
        // Do not decode or admit new ranges. Cancellation, link/permission loss
        // and service shutdown still abort the queue through the original path.
        if (job.pendingEvents == 0) fail(job, notice)
        else changed(true, "녹음 수신 오류 · 접수한 데이터 저장 중 · 안경 원본 유지")
    }
    fun poll() {
        val job = active ?: return
        if (job.decoding) return
        if (!job.allowed()) fail(job, "녹음 상태 또는 연결 변경 · 원본 유지")
        else if (SystemClock.elapsedRealtime() - job.lastProgress >= 120_000L)
            fail(job, "120초간 새 녹음 데이터 없음 · 원본 유지, 다시 조회 후 시도")
    }
    fun cancel() { active?.let {
        // Explicit cancellation also revokes a pending disconnect drain.
        it.drainAcceptedOnLinkLoss = false
        fail(it, "가져오기 중지 · 안경 원본 유지")
    } }
    fun revokeAutomatic(device: String) {
        if (active?.automaticDevice == device) cancel()
    }
    /** Once all bytes and the peer completion have been received, decoding is
     * local work. A Bluetooth disconnect alone must not discard that input. */
    fun linkLost() {
        active?.takeUnless { it.decoding }?.let {
            fail(it, "안경 연결 끊김 · 원본 유지", drainAcceptedOnLinkLoss = true)
        }
    }
    private fun fail(job: Transfer, notice: String, drainAcceptedOnLinkLoss: Boolean = false) {
        if (active !== job) return
        val accepted = synchronized(job) {
            if (job.cancelled || job.committing) false
            else {
                // Publish the drain decision before closing ingress. The FIFO
                // worker will checkpoint only ranges already admitted by receive().
                job.drainAcceptedOnLinkLoss = drainAcceptedOnLinkLoss
                job.cancelled = true
                true
            }
        }
        if (!accepted) {
            if (job.committing && !closed) changed(true, "기억 보관함 저장 확정 중")
            return
        }
        changed(true, "가져오기 정리 중 · 안경 원본 유지")
        if (!job.decoding) queueCleanup(job, notice)
    }
    private fun queueCleanup(job: Transfer, notice: String) {
        if (job.cleanupQueued) return
        job.cleanupQueued = true
        worker.execute {
            // FIFO cleanup runs after all accepted input tasks. Count actual
            // persisted coverage, not a stale UI count frozen at disconnect.
            val cleaned = runCatching { job.closeCoverage(checkpoint = true) }.isSuccess
            val retained = if (cleaned) job.retainedBytes() else 0
            main.post {
                if (active === job) {
                    active = null
                    if (!closed) changed(false, if (cleaned) {
                        if (retained > 0) "$notice · 받은 데이터 보존, 같은 항목 재선택" else notice
                    } else "녹음 복구 저장 실패 · 기존 파일과 안경 원본 유지")
                }
            }
        }
    }
    private fun finishIfReady(job: Transfer) {
        if (active !== job || job.cancelled || job.decoding || job.inputRejected != null || !job.ready()) return
        job.decoding = true
        changed(true, "전체 데이터 수신 · 음성 변환 및 암호화 저장 중")
        worker.execute {
            val audioId = UUID.randomUUID().toString()
            var started = false
            var committed = false
            var notice = "녹음 가져오기 실패 · 안경 원본 유지"
            fun running() = !closed && !job.cancelled && active === job
            try {
                check(running())
                job.coverage.flush()
                audio.start(audioId, 2); started = true
                val frames = decode(job.coverage, ::running) { pcm -> audio.appendChannels(pcm) }
                check(running())
                check(audio.finish() == frames)
                // Successful write/count alone is not proof of readable audio.
                // Verify the new encrypted file before committing its archive record.
                main.post {
                    if (active === job && running()) changed(true, "저장된 음원 무결성 확인 중")
                }
                audio.verifyCompleted(audioId, frames, 2, ::running)
                val now = System.currentTimeMillis()
                // Stock list does not prove the capture time or microphone roles.
                // Use import time and expose that in the title; do not invent speech.
                val record = ConversationRecord(id = job.id, mode = ConversationMode.DAILY,
                    title = "안경 오프라인 녹음 · 가져온 시각", createdAt = now, endedAt = now,
                    source = ConversationSource.NATIVE, audioId = audioId, audioSamples = frames,
                    audioChannels = 2, channelPolicy = SpeakerChannelPolicy.FULL_SPEAKER,
                    transcriptIncomplete = true, nativeMarkers = job.markers)
                // Cancellation and the irreversible metadata commit have one
                // explicit boundary. A later cancel cannot claim to undo it.
                synchronized(job) {
                    check(running())
                    job.committing = true
                }
                main.post {
                    if (active === job && !closed) changed(true, "기억 보관함 저장 확정 중")
                }
                committed = repository.importCompleted(record)
                notice = if (committed) "기억 보관함에 저장됨 · 전사 미실행 · 안경 원본 유지" else "이미 저장된 녹음 · 원본 유지"
            } catch (_: Exception) {
                if (job.cancelled || closed) notice = "가져오기 중지 · 안경 원본 유지"
            } finally {
                if (!committed && started) {
                    runCatching { audio.abandonWrite() }
                    if (!runCatching { audio.discardUncommittedImport(audioId) }.getOrDefault(false))
                        notice = "가져오기 실패 · 미완성 휴대폰 저장 파일 정리 필요 · 안경 원본 유지"
                }
                if (committed) {
                    val liveId = liveIdentity(job.id)
                    val liveDir = File(staging, liveId)
                    if (File(liveDir, "coverage.enc").isFile && runCatching {
                        NativeRecordingCoverage(MAX_BYTES, liveDir, liveId, stagingKey(staging)).use { it.discardCommitted() }
                    }.isFailure) notice += " · 실시간 수신 복구 파일 정리 필요"
                }
                if (runCatching { job.closeCoverage(checkpoint = !committed, committed = committed) }.isFailure)
                    notice += " · 수신 데이터 저장소 처리 실패"
                else if (!committed) notice += " · 받은 데이터 보존, 같은 항목 재선택"
                main.post {
                    if (active === job) {
                        active = null
                        if (!closed) {
                            changed(false, notice)
                            refresh()
                            if (committed) job.completedCallback?.invoke()
                        }
                    }
                }
            }
        }
    }
    fun close() {
        closed = true
        active?.let { job ->
            synchronized(job) { if (!job.committing) job.cancelled = true }
            if (!job.decoding) queueCleanup(job, "서비스 종료")
        }
        worker.shutdown()
    }

    /** Offline MediaCodec drain with EOS. The live decoder's dropping queue is
     * deliberately not used for an archive. Preserve independent channel filters. */
    private fun decode(source: NativeRecordingCoverage, running: () -> Boolean, consume: (ConversationPCM) -> Unit): Long {
        val format = glassesOpusFormat(2)
        val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        try {
            decoder.configure(format, null, null, 0); decoder.start()
            val filters = List(2) { ConversationAudio() }
            val info = MediaCodec.BufferInfo()
            var offset = 0
            var eosIn = false
            var eosOut = false
            var rawFrames = 0L
            var savedFrames = 0L
            val expected = source.size.toLong() / 240 * 960
            val packet = ByteArray(240)
            var lastProgress = SystemClock.elapsedRealtime()
            while (!eosOut) {
                check(running() && SystemClock.elapsedRealtime() - lastProgress < 10_000L) { "녹음 디코딩 중단 또는 지연" }
                if (!eosIn) {
                    val index = decoder.dequeueInputBuffer(1_000)
                    if (index >= 0) {
                        val pts = offset.toLong() / 240 * 20_000
                        if (offset == source.size) {
                            decoder.queueInputBuffer(index, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosIn = true
                        } else {
                            source.read(offset, packet)
                            check(opusPacketDurationUs(packet) == 20_000L) { "녹음 Opus 패킷 길이 불일치" }
                            decoder.getInputBuffer(index)!!.apply { clear(); put(packet) }
                            decoder.queueInputBuffer(index, 0, 240, pts, 0)
                            offset += 240
                        }
                        lastProgress = SystemClock.elapsedRealtime()
                    }
                }
                val index = decoder.dequeueOutputBuffer(info, 2_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val out = decoder.outputFormat
                    check(out.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 2 &&
                        out.getInteger(MediaFormat.KEY_SAMPLE_RATE) == 48_000 &&
                        (!out.containsKey(MediaFormat.KEY_PCM_ENCODING) || out.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT))
                } else if (index >= 0) {
                    try {
                        check(info.size % 4 == 0 && rawFrames + info.size / 4 <= expected)
                        if (info.size > 0) {
                            val pcm = decoder.getOutputBuffer(index)!!.order(ByteOrder.LITTLE_ENDIAN)
                            pcm.position(info.offset); pcm.limit(info.offset + info.size)
                            val n = info.size / 4
                            val left = ShortArray(n); val right = ShortArray(n)
                            for (i in 0 until n) { left[i] = pcm.short; right[i] = pcm.short }
                            val l = filters[0].convert(left); val r = filters[1].convert(right)
                            consume(ConversationPCM(listOf(l, r)))
                            rawFrames += n; savedFrames += l.size
                        }
                        eosOut = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        lastProgress = SystemClock.elapsedRealtime()
                    } finally { decoder.releaseOutputBuffer(index, false) }
                }
            }
            check(eosIn && rawFrames == expected && savedFrames == expected / 3)
            return savedFrames
        } finally {
            runCatching { decoder.stop() }
            decoder.release()
        }
    }
}
