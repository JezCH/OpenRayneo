// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.SystemClock
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Stock 1.0.7.15 RecallProtocol (AP 0x1078c730, 0x10789e66,
 * 0x1078b624, 0x1078cc04) and SDK Lsm0/a.a (Opus, 16 kHz, guest=0).
 * Finite historical audio, NOT a new microphone/recording/agent session.
 * No retained audio, conversation history, cloud fallback or capability claim.
 * The service owns this controller on its main thread; the finite decoder and
 * existing local ASR have their own workers.
 */
internal class NativeLiveRewind(
    private val context: Context,
    private val main: Handler,
    private val admitted: () -> Boolean,
    private val config: () -> JSONObject?,
    private val write: (ByteArray, () -> Boolean, (Result<Unit>) -> Unit) -> Unit,
    private val trace: (String) -> Unit
) {
    companion object {
        const val BUSINESS = 0x1d
        const val CONSENT_KEY = "nativeLiveRewind"
        private const val FRAME_BYTES = 240
        // Host safety limits, not claims about the physical firmware time window.
        private const val MAX_FRAMES = 1000
        private const val MAX_AUDIO_US = 20_000_000L
        private const val MAX_TEXT_BYTES = 12_000
        private const val MAX_ROUNDS = 64
        private const val SESSION_MS = 25_000L
        private val idPattern = Regex("[A-Za-z0-9_-]{1,64}")

        fun localConfig(context: Context, config: JSONObject): JSONObject? {
            val selected = JSONObject().put("asrEngine", SpeechRounds.engine(config))
                .put("asrLanguage", SpeechRounds.languageHints(config))
            return selected.takeIf { SpeechRounds.model(it)?.installed(context) == true }
        }
        private fun id(body: JSONObject): String? = (body.opt("id") as? String)?.takeIf(idPattern::matches)

        fun cancelId(message: ProtocolCodec.Message): String? {
            if (message.type != 4 || message.version != 1 || message.audio != null) return null
            return runCatching { id(JSONObject(message.json ?: "")) }.getOrNull()
        }

        // Stock LiveRewindController invalidates queued callbacks by epoch on
        // destroy/release. The socket worker must also reject an expired result
        // even if the main-thread watchdog has not yet observed the deadline.
        fun resultCurrent(cancelled: Boolean, now: Long, deadline: Long): Boolean =
            !cancelled && now < deadline
        // The transport worker cannot safely inspect main-owned service state itself.
        // Bound the owner-thread check; a stalled owner or expired ticket fails closed.
        fun confirmWrite(stillCurrent: () -> Boolean, post: (() -> Unit) -> Boolean,
                         ownerAllows: () -> Boolean, timeoutMs: Long = 250L): Boolean {
            if (!stillCurrent()) return false
            val done = CountDownLatch(1)
            val permitted = AtomicBoolean(false)
            if (!post {
                try { permitted.set(stillCurrent() && runCatching(ownerAllows).getOrDefault(false)) }
                finally { done.countDown() }
            }) return false
            val checked = try { done.await(timeoutMs, TimeUnit.MILLISECONDS) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
            return checked && permitted.get() && stillCurrent()
        }
        private fun integer(value: Any?, range: IntRange): Int? {
            val n = (value as? Number)?.toDouble() ?: return null
            return n.toInt().takeIf { n == it.toDouble() && it in range }
        }
        fun parse(message: ProtocolCodec.Message): Packet? {
            if (message.version != 1 || message.type != 1 || message.mode != 0L ||
                message.sequence != 0L) return null
            val body = runCatching { JSONObject(message.json ?: "") }.getOrNull() ?: return null
            val id = id(body) ?: return null
            val number = integer(body.opt("number"), 0..65535) ?: return null
            val count = integer(body.opt("frameCount"), 1..(if (number == 0) 16 else 31)) ?: return null
            val finished = body.opt("isFinish") as? Boolean ?: return null
            val audio = message.audio?.takeIf { it.size == count * FRAME_BYTES } ?: return null
            return Packet(id, number, count, finished, audio)
        }
    }

    data class Packet(val id: String, val number: Int, val frameCount: Int,
                      val finished: Boolean, val audio: ByteArray)
    enum class Admission { WAITING, DUPLICATE, COMPLETE, INVALID }
    /** Stock sender starts number=0 and sends serial, contiguous batches.
     * Never silently insert silence, replay a conflicting duplicate, or skip a gap. */
    class Batch(private val id: String) {
        private val packets = ArrayList<Packet>()
        private var frames = 0
        private var duration = 0L
        private var finished = false
        fun accept(packet: Packet): Admission {
            if (packet.id != id || packet.number < 0 ||
                packet.frameCount !in 1..(if (packet.number == 0) 16 else 31) ||
                packet.audio.size != packet.frameCount * FRAME_BYTES) return Admission.INVALID
            if (packet.number < packets.size) {
                val before = packets[packet.number]
                return if (before.finished == packet.finished && before.frameCount == packet.frameCount &&
                    before.audio.contentEquals(packet.audio)) Admission.DUPLICATE else Admission.INVALID
            }
            if (finished || packet.number != packets.size || frames + packet.frameCount > MAX_FRAMES) return Admission.INVALID
            val added = runCatching {
                (0 until packet.frameCount).sumOf { i ->
                    opusPacketDurationUs(packet.audio, i * FRAME_BYTES, FRAME_BYTES).also { require(it in 2500L..120000L) }
                }
            }.getOrNull() ?: return Admission.INVALID
            if (duration + added > MAX_AUDIO_US) return Admission.INVALID
            packets.add(packet); frames += packet.frameCount; duration += added; finished = packet.finished
            return if (finished) Admission.COMPLETE else Admission.WAITING
        }
        fun frames(): List<ByteArray> {
            check(finished)
            return packets.flatMap { packet ->
                (0 until packet.frameCount).map { i -> packet.audio.copyOfRange(i * FRAME_BYTES, (i + 1) * FRAME_BYTES) }
            }
        }
        fun clear() { packets.clear(); frames = 0; duration = 0; finished = false }
    }
    private class Session(val id: String, val config: JSONObject) {
        val batch = Batch(id)
        val deadline = SystemClock.elapsedRealtime() + SESSION_MS
        @Volatile var cancelled = false
        @Volatile var stopReplay = false
        var processing = false
        var replying = false
        var round: SpeechRound? = null
        var watch: Runnable? = null
        val text = ArrayList<String>()
    }
    /** Terminal IDs are scoped to the current link, including a cancel that
     * arrives before the first audio packet. The next distinct ID stays usable. */
    class RetiredIds {
        private val ids = linkedSetOf<String>()
        operator fun contains(id: String): Boolean = id in ids
        fun remember(id: String) {
            ids.add(id)
            while (ids.size > 32) ids.remove(ids.first())
        }
        fun clear() = ids.clear()
    }
    private var session: Session? = null
    private val decoderActive = AtomicBoolean(false)
    private val retired = RetiredIds()
    private var sequence = 0x7400

    fun cancel(resetLink: Boolean = false) {
        session?.let(::retire)
        if (resetLink) retired.clear()
    }
    private fun retire(s: Session) {
        if (session !== s) return
        s.cancelled = true
        s.stopReplay = true
        s.watch?.let(main::removeCallbacks)
        s.round?.cancel(); s.round = null
        s.batch.clear(); s.text.clear()
        retired.remember(s.id)
        session = null
    }
    private fun current(s: Session): Boolean =
        session === s && resultCurrent(s.cancelled, SystemClock.elapsedRealtime(), s.deadline) && admitted()

    fun receive(frame: ProtocolCodec.Frame, source: String) {
        if (frame.acknowledgement || frame.protocol != BUSINESS || source != "SPP") return
        val message = runCatching { ProtocolCodec.message(frame.payload) }.getOrNull() ?: return
        if (message.type == 4 && message.version == 1 && message.audio == null) {
            val id = cancelId(message) ?: return
            // A terminal control can be dispatched before a delayed first
            // batch. Do not revive that ID or cancel an unrelated active ID.
            retired.remember(id)
            session?.takeIf { it.id == id }?.let(::retire)
            return
        }
        if (!admitted()) { cancel(); return }
        val packet = parse(message) ?: return
        if (packet.id in retired) return
        var s = session
        if (s?.id != packet.id) {
            if (packet.number != 0 || decoderActive.get() || (s != null && current(s))) return
            val local = config() ?: return
            s?.let(::retire)
            val next = Session(packet.id, local)
            session = next; s = next
            trace("finite audio request admitted")
            watch(next)
        }
        val active = checkNotNull(s)
        if (!current(active)) { retire(active); return }
        if (active.processing || active.replying) return
        when (active.batch.accept(packet)) {
            Admission.COMPLETE -> startReplay(active)
            Admission.INVALID -> fail(active)
            Admission.WAITING, Admission.DUPLICATE -> Unit
        }
    }
    private fun watch(s: Session) {
        val tick = Runnable {
            if (!current(s)) { retire(s); return@Runnable }
            watch(s)
        }
        s.watch = tick
        main.postDelayed(tick, 250L)
    }
    private fun startReplay(s: Session) {
        if (!decoderActive.compareAndSet(false, true)) { fail(s); return }
        s.processing = true
        val frames = s.batch.frames()
        s.batch.clear()
        // No model download, cloud fallback or persistent transcript. These
        // callbacks own only this ID and are rechecked on the main thread.
        val round = try {
            SpeechRounds.create(context, s.config,
                { text, _, _, _, _ -> main.post {
                    if (!current(s) || s.replying) return@post
                    if (text.isNotBlank()) {
                        val bytes = s.text.sumOf { it.toByteArray(Charsets.UTF_8).size + 1 } +
                            text.toByteArray(Charsets.UTF_8).size
                        if (s.text.size >= MAX_ROUNDS || bytes > MAX_TEXT_BYTES) fail(s)
                        else s.text.add(text)
                    }
                } },
                { _ -> main.post { if (current(s)) fail(s) } },
                { main.post { if (current(s)) sendText(s) } })
        } catch (_: Exception) {
            frames.forEach { it.fill(0) }; decoderActive.set(false); fail(s); return
        }
        s.round = round
        try {
            round.start()
            Thread({
                try {
                    replay(s, round, frames)
                    if (!s.cancelled && !s.stopReplay) round.finish()
                } catch (_: Exception) {
                    main.post { if (current(s)) fail(s) }
                } finally { frames.forEach { it.fill(0) }; decoderActive.set(false) }
            }, "glasses-rewind-finite").start()
        } catch (_: Exception) { frames.forEach { it.fill(0) }; decoderActive.set(false); fail(s) }
    }

    /** Decode the finite batch with EOS and bounded backpressure. A live
     * PromptAudio stop drops queued packets; it is not a finite drain API.
     * Reuse the same local 48 kHz -> 16 kHz filter and SpeechRound instead.
     * Codec lifetime and all native calls stay on this one worker. */
    private fun replay(s: Session, round: SpeechRound, frames: List<ByteArray>) {
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        var started = false
        try {
            val header = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
                .put("OpusHead".toByteArray(Charsets.US_ASCII)).put(1).put(1).putShort(0)
                .putInt(16_000).putShort(0).put(0).array()
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48_000, 1).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(header))
                setByteBuffer("csd-1", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0).apply { flip() })
                setByteBuffer("csd-2", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(80_000_000).apply { flip() })
                setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            }
            codec.configure(format, null, null, 0); codec.start(); started = true
            val info = MediaCodec.BufferInfo()
            val filter = ConversationAudio()
            var next = 0; var pts = 0L; var inputEnded = false; var outputEnded = false
            var pcmCount = 0
            while (!outputEnded) {
                check(!s.cancelled && !s.stopReplay && SystemClock.elapsedRealtime() < s.deadline)
                if (!round.canAcceptAudio()) { Thread.sleep(10L); continue }
                if (!inputEnded) {
                    val i = codec.dequeueInputBuffer(2_000L)
                    if (i >= 0) {
                        if (next == frames.size) {
                            codec.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEnded = true
                        } else {
                            val frame = frames[next++]
                            checkNotNull(codec.getInputBuffer(i)).apply { clear(); put(frame) }
                            codec.queueInputBuffer(i, 0, frame.size, pts, 0)
                            pts += opusPacketDurationUs(frame).also { require(it in 2500L..120000L) }
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 2_000L)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val actual = codec.outputFormat
                        check(actual.getInteger(MediaFormat.KEY_SAMPLE_RATE) == 48_000 &&
                            actual.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1 &&
                            (!actual.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                                actual.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT))
                    }
                    o >= 0 -> {
                        try {
                            outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            if (info.size > 0) {
                                check(info.size % 2 == 0)
                                val pcm = checkNotNull(codec.getOutputBuffer(o)).order(ByteOrder.LITTLE_ENDIAN)
                                pcm.position(info.offset); pcm.limit(info.offset + info.size)
                                val samples = ShortArray(info.size / 2) { pcm.short }
                                pcmCount += samples.size
                                check(pcmCount <= 48_000 * 21)
                                val converted = filter.convert(samples)
                                if (converted.isNotEmpty()) round.append(converted)
                            }
                        } finally { codec.releaseOutputBuffer(o, false) }
                    }
                }
            }
            check(inputEnded && next == frames.size && pcmCount > 0)
        } finally {
            if (started) runCatching { codec.stop() }
            codec.release()
        }
    }

    private fun sendText(s: Session) {
        val text = s.text.joinToString("\n")
        send(s, 2, JSONObject().put("id", s.id).put("number", 0)
            .put("roundId", if (text.isEmpty()) "" else "0").put("status", 1)
            .put("isFinish", true).put("text", text))
    }
    private fun fail(s: Session) {
        if (!current(s) || s.replying) return
        s.stopReplay = true
        s.round?.cancel(); s.round = null
        // The exact AP parser maps a decimal string not matching the named
        // success/special cases (e.g. 1001) to the generic failure state.
        send(s, 3, JSONObject().put("id", s.id).put("code", "1001").put("message", "local rewind failed"))
    }
    private fun send(s: Session, type: Int, body: JSONObject) {
        if (!current(s) || s.replying) return
        s.replying = true
        val packet = ProtocolCodec.display(BUSINESS, sequence++ and 65535, type, body.toString())
        try {
            write(packet, {
                confirmWrite(
                    { resultCurrent(s.cancelled, SystemClock.elapsedRealtime(), s.deadline) },
                    { task -> main.post { task() } },
                    { current(s) && config()?.toString() == s.config.toString() })
            }) { result -> main.post {
                if (session === s) {
                    trace(if (result.isSuccess) "result write submitted; physical HUD unconfirmed" else "result write failed")
                    retire(s)
                }
            } }
        } catch (_: Exception) { retire(s) }
    }
}
