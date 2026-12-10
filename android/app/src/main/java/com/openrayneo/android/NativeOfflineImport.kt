// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.BitSet
import java.util.UUID
import java.util.concurrent.Executors

/** One explicitly requested offline recording. No source deletion or automatic replay.
 * The bounded in-memory staging buffer deliberately does not survive process death.
 * Only authenticated, selected UUID ranges may contribute to the completed record. */
internal class NativeOfflineImport(
    context: Context, private val main: Handler, private val requests: GlassesRequests,
    private val repository: ConversationRepository, private val changed: (Boolean, String) -> Unit,
    private val refresh: () -> Unit
) {
    companion object {
        const val MAX_BYTES = 8 * 1024 * 1024
        fun supports(item: NativeOfflineRecording) =
            item.uuid.matches(Regex("[A-Za-z0-9-]{1,80}")) &&
                item.reportedBytes?.let { it in 240L..MAX_BYTES.toLong() && it % 240L == 0L } == true
    }
    private val audio = MeetingAudioStore(context.applicationContext)
    private val worker = Executors.newSingleThreadExecutor()
    private class Transfer(val item: NativeOfflineRecording, val id: String, val allowed: () -> Boolean) {
        val bytes = ByteArray(checkNotNull(item.reportedBytes).toInt())
        val covered = BitSet(bytes.size)
        var count = 0
        var completed = false
        @Volatile var dispatched = false
        var writeConfirmed = false
        @Volatile var decoding = false
        @Volatile var cancelled = false
        var lastProgress = SystemClock.elapsedRealtime()
        // Only the main thread writes staging bytes; the decoder reads after handoff.
        fun add(offset: Int, incoming: ByteArray): Boolean {
            require(incoming.isNotEmpty() && offset >= 0 && offset <= bytes.size - incoming.size)
            val end = offset + incoming.size
            var at = covered.nextSetBit(offset)
            while (at >= 0 && at < end) {
                val stop = minOf(covered.nextClearBit(at), end)
                for (i in at until stop) require(bytes[i] == incoming[i - offset]) { "중복 음성 데이터 충돌" }
                at = covered.nextSetBit(stop)
            }
            var fresh = 0
            at = covered.nextClearBit(offset)
            while (at < end) {
                val next = covered.nextSetBit(at)
                val stop = if (next < 0) end else minOf(next, end)
                fresh += stop - at
                at = covered.nextClearBit(stop)
            }
            incoming.copyInto(bytes, offset)
            covered.set(offset, end)
            count += fresh
            return fresh > 0
        }
        fun ready() = writeConfirmed && completed && count == bytes.size
    }
    @Volatile private var active: Transfer? = null
    @Volatile private var closed = false
    val busy get() = active != null
    fun start(item: NativeOfflineRecording, device: String, allowed: () -> Boolean) {
        check(!closed && !busy && allowed() && supports(item)) { "새 녹음 목록과 연결 상태를 확인하세요" }
        val id = UUID.nameUUIDFromBytes(("rayneo-offline:" + device + ":" + item.uuid).toByteArray(Charsets.UTF_8)).toString()
        check(!repository.hasRecord(id)) { "이미 저장된 안경 녹음입니다" }
        val job = Transfer(item, id, allowed)
        active = job
        changed(true, "안경 녹음 상태와 선택한 항목 재확인 중")
        val permitted = { !closed && active === job && !job.cancelled && allowed() }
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
            requests.request(0x0e, 12, body, wait = false, onDispatched = { job.dispatched = true })
        }) { result ->
            if (active === job && !job.cancelled) {
                if (result.isFailure || !permitted()) fail(job, "녹음 전송 요청 실패 · 원본 유지")
                else {
                    job.writeConfirmed = true
                    job.lastProgress = SystemClock.elapsedRealtime()
                    changed(true, "안경 녹음 수신 중")
                    finishIfReady(job)
                }
            }
        } }
    }
    fun receive(frame: ProtocolCodec.Frame) {
        val job = active ?: return
        if (job.cancelled || job.decoding || !job.dispatched || frame.protocol != 0x0e || frame.acknowledgement) return
        if (!job.allowed()) { fail(job, "녹음 상태 또는 연결 변경 · 원본 유지"); return }
        val message = frame.decodedMessage
        if (message.version != 1 || message.type !in setOf(3, 6)) return
        val body = runCatching { JSONObject(message.json ?: "") }.getOrNull() ?: return
        if (body.opt("uuid") != job.item.uuid) return
        try {
            val progress = if (message.type == 3) {
                val offset = when (val n = body.opt("offset")) {
                    is Int -> n
                    is Long -> n.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()
                    else -> null
                }
                job.add(checkNotNull(offset), checkNotNull(message.audio))
            } else if (body.opt("completed") == true && !job.completed) {
                job.completed = true; true
            } else false
            if (progress) job.lastProgress = SystemClock.elapsedRealtime()
            finishIfReady(job)
        } catch (_: Exception) { fail(job, "녹음 데이터 범위 또는 중복 내용 불일치 · 원본 유지") }
    }
    fun poll() {
        val job = active ?: return
        if (job.decoding) return
        if (!job.allowed()) fail(job, "녹음 상태 또는 연결 변경 · 원본 유지")
        else if (SystemClock.elapsedRealtime() - job.lastProgress >= 120_000L)
            fail(job, "120초간 새 녹음 데이터 없음 · 원본 유지, 다시 조회 후 시도")
    }
    fun cancel() { active?.let { fail(it, "가져오기 중지 · 안경 원본 유지") } }
    private fun fail(job: Transfer, notice: String) {
        if (active !== job) return
        job.cancelled = true
        if (job.decoding) changed(true, "가져오기 정리 중 · 안경 원본 유지")
        else { active = null; changed(false, notice) }
    }
    private fun finishIfReady(job: Transfer) {
        if (active !== job || job.cancelled || job.decoding || !job.ready()) return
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
                audio.start(audioId, 2); started = true
                val frames = decode(job.bytes, ::running) { pcm -> audio.appendChannels(pcm) }
                check(running())
                check(audio.finish() == frames)
                val now = System.currentTimeMillis()
                // Stock list does not prove the capture time or microphone roles.
                // Use import time and expose that in the title; do not invent speech.
                val record = ConversationRecord(id = job.id, mode = ConversationMode.DAILY,
                    title = "안경 오프라인 녹음 · 가져온 시각", createdAt = now, endedAt = now,
                    source = ConversationSource.NATIVE, audioId = audioId, audioSamples = frames,
                    audioChannels = 2, channelPolicy = SpeakerChannelPolicy.FULL_SPEAKER,
                    transcriptIncomplete = true)
                check(running())
                committed = repository.importCompleted(record)
                notice = if (committed) "기억 보관함에 저장됨 · 전사 미실행 · 안경 원본 유지" else "이미 저장된 녹음 · 원본 유지"
            } catch (_: Exception) {
                if (job.cancelled || closed) notice = "가져오기 중지 · 안경 원본 유지"
            } finally {
                if (!committed && started) {
                    runCatching { audio.abandonWrite() }
                    audio.discardUncommittedImport(audioId)
                }
                main.post {
                    if (active === job) { active = null; if (!closed) { changed(false, notice); refresh() } }
                }
            }
        }
    }
    fun close() {
        closed = true; active?.cancelled = true
        worker.shutdown()
    }

    /** Offline MediaCodec drain with EOS. The live decoder's dropping queue is
     * deliberately not used for an archive. Preserve independent channel filters. */
    private fun decode(bytes: ByteArray, running: () -> Boolean, consume: (ConversationPCM) -> Unit): Long {
        val header = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
            .put("OpusHead".toByteArray(Charsets.US_ASCII)).put(1).put(2).putShort(0)
            .putInt(48_000).putShort(0).put(0).array()
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48_000, 2).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(header))
            setByteBuffer("csd-1", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0).apply { flip() })
            setByteBuffer("csd-2", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(80_000_000).apply { flip() })
            setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        }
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
            val expected = bytes.size.toLong() / 240 * 960
            var lastProgress = SystemClock.elapsedRealtime()
            while (!eosOut) {
                check(running() && SystemClock.elapsedRealtime() - lastProgress < 10_000L) { "녹음 디코딩 중단 또는 지연" }
                if (!eosIn) {
                    val index = decoder.dequeueInputBuffer(1_000)
                    if (index >= 0) {
                        val pts = offset.toLong() / 240 * 20_000
                        if (offset == bytes.size) {
                            decoder.queueInputBuffer(index, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosIn = true
                        } else {
                            decoder.getInputBuffer(index)!!.apply { clear(); put(bytes, offset, 240) }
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
