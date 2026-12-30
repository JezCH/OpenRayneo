// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import java.util.UUID

/** Stock WakeBean dispatch distinguishes shared audio from ordinary Assistant
 * calls. Retain the established rc1..6 admission policy; classifying rc7/8
 * does not implement their capture/response contracts. */
internal data class StockAssistantWake(val code: Int, val mode: Int) {
    val admitsExistingAssistant get() = code in 1..6
    // A caption-mode shared-audio event is not a new Assistant request.
    // Preserve only the corresponding held subtitle start; other pages and
    // unrecognized shared modes retain the existing conservative cancellation.
    fun preservesHeldMenu(protocol: Int?) = code == 7 && mode == 2 && protocol == 0x13

    companion object {
        /** Native type3 carries PCM/Opus data, never a new wake or terminal control. */
        fun isAudio(message: ProtocolCodec.Message): Boolean = message.type == 3

        // Preserve the stock primitive default for missing/null fields and
        // exact integral numeric/string forms; never truncate a fractional
        // or out-of-range control into a valid Assistant wake.
        private fun field(body: JSONObject, key: String): Int {
            if (body.isNull(key)) return 0
            val raw = when (val value = body.opt(key)) {
                is Number -> value.toString()
                is String -> value.trim()
                else -> error("invalid Assistant wake field")
            }
            return checkNotNull(raw.toBigDecimalOrNull()).intValueExact()
        }
        fun from(body: JSONObject) = StockAssistantWake(field(body, "rc"), field(body, "mode"))
        fun decode(message: ProtocolCodec.Message): StockAssistantWake? =
            if (message.type != 1) null
            else runCatching { from(JSONObject(message.json ?: "")) }.getOrNull()
    }
}

/** Stock 1.1.0 classes6.dex z1.c parses an ExitBean before dispatching
 * type8. Absent/invalid JSON is not terminal evidence. A parsed object with
 * no rc retains the primitive default (0); unknown integral codes remain
 * terminal events, not an invented reason-specific recovery policy. */
internal object StockAssistantExit {
    fun decode(message: ProtocolCodec.Message): Int? {
        if (message.type != 8) return null
        val raw = message.json ?: return null
        val body = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (body.isNull("rc")) return 0
        val value = when (val code = body.opt("rc")) {
            is Number -> code.toDouble()
            is String -> code.toDoubleOrNull() ?: return null
            else -> return null
        }
        val integer = value.toInt()
        return integer.takeIf { value == it.toDouble() }
    }
}

internal fun lifeLogBatchFrameCount(bytes: ByteArray?, declaredCount: Any?): Int? {
    if (bytes == null || bytes.size !in 240..31 * 240 || bytes.size % 240 != 0) return null
    val count = bytes.size / 240
    if (declaredCount == null) return count
    val value = when (declaredCount) {
        is Number -> declaredCount.toDouble()
        is String -> declaredCount.toDoubleOrNull() ?: return null
        else -> return null
    }
    return count.takeIf { value == it.toDouble() }
}

internal fun lifeLogUsesBatch(hasFrameCount: Boolean, hasVpuMask: Boolean,
                              hasVadMask: Boolean, hasMode: Boolean): Boolean =
    hasFrameCount || hasVpuMask || hasVadMask || hasMode

/** JSONObject numeric coercion must not turn a malformed mask into silence. */
internal fun lifeLogMaskValue(value: Any?): Long? = when (value) {
    is Int -> value.toLong()
    is Long -> value
    is String -> value.toLongOrNull()
    else -> null
}

/** Optional A3 masks describe frames, not identities. Both are required
 * to establish silence; an incomplete pair is not evidence of silence. */
internal fun lifeLogFrameActivity(count: Int, vpu: Long?, vad: Long?): List<Boolean?> {
    val mask = if (vpu == null || vad == null) null else vpu or vad
    return List(count) { index -> mask?.let { ((it shr index) and 1L) != 0L } }
}

internal fun lifeLogLegacyActivity(vpu: Long?, vad: Long?): List<Boolean?> =
    listOf(if (vpu in 0L..1L && vad in 0L..1L) vpu == 1L || vad == 1L else null)

/** Empty activity is an explicit round bypass, not an empty audio packet.
 * Preserve valid Opus of other durations without shifting 20ms masks. */
internal fun lifeLogTimedActivity(bytes: ByteArray, flags: List<Boolean?>, frameBytes: Int): List<Boolean?> =
    if (flags.indices.all { index ->
            runCatching { opusPacketDurationUs(bytes, index * frameBytes, frameBytes) == 20_000L }.getOrDefault(false)
        }) flags else emptyList()

/** Native assistant and LifeLog wire ownership. No account login or official cloud relay. */
internal class GlassesVoiceTransport(
    private val write: (ByteArray, () -> Boolean, (Result<Unit>) -> Unit) -> Unit,
    private val wake: () -> Unit, private val beginRound: () -> Unit,
    private val endRound: (Boolean) -> Unit, private val audio: (ByteArray) -> Unit,
    /** Per-20ms speech flags before audio; empty list bypasses filtering for this round. */
    private val activity: (List<Boolean?>) -> Unit,
    private val failure: (String) -> Unit,
    /** App log for assistant control messages we send (live partials excluded). */
    private val trace: (String) -> Unit = {},
    private val diagnostic: (String) -> Unit = {},
    /** A real peer exit before local capture is admitted must still close
     * the wake ledger; it must not stop an unrelated always-on recording. */
    private val uncapturedPeerExit: () -> Unit = {},
    /** A malformed batch of the owned LifeLog task is lost input, not just a control error. */
    private val inputLoss: (String) -> Unit = failure,
) {
    var source: ConversationSource? = null; private set
    var wakeId: String? = null; private set
    val nativeActive: Boolean get() = peerVoiceOpen && wakeId != null
    // Peer page evidence is distinct from local capture admission. A refused
    // wake can clear nativeActive without an observed peer type-8 exit.
    // This fact is scoped to this link and never proves physical HUD pixels.
    @Volatile var peerVoiceOpen = false; private set
    // Real type-1 frames only. Follow-up turns and local software wake do not
    // masquerade as a firmware wake. This is evidence for the current link.
    var nativeWakeObserved = false; private set
    // Native assistant controls have no wake identity on several wire types.
    // Retire the local ticket at a real turn boundary before queued bytes leave SPP.
    private val nativeWrites = DisplayWriteFence()
    private val lifeWrites = LifeLogWriteFence()
    // An explicit recovery exit belongs to one observed ordinary peer
    // page, even after its local wake has been declined. Never let an old
    // queued SID-less ABORT cross a fresh wake, shared page or link boundary.
    private val recoveryExitWrites = DisplayWriteFence()
    private val ownedNormalExitWrites = DisplayWriteFence()
    private var recoveryPeerWake: String? = null
    private var recoveryExitRequested = false
    private var ownedNormalExitRequested = false
    val unclaimedPeerExitOffer: String? get() =
        recoveryPeerWake.takeIf {
            peerVoiceOpen && !nativeActive && wakeId == null && source == null &&
                !recoveryExitRequested && !ownedNormalExitRequested
        }
    val canRequestUnclaimedPeerExit get() = unclaimedPeerExitOffer != null
    val unclaimedPeerExitRequested get() = recoveryExitRequested

    fun invalidateUnclaimedPeerExit() {
        recoveryExitWrites.invalidateSession()
        recoveryPeerWake = null
        recoveryExitRequested = false
    }

    private fun invalidateOwnedNormalExit() {
        ownedNormalExitWrites.invalidateSession()
        ownedNormalExitRequested = false
    }

    /** Explicit peer-page replacement or link teardown retires both an
     * unclaimed recovery write and any un-drained owned normal exit. */
    fun invalidatePeerPageExit() {
        invalidateUnclaimedPeerExit()
        invalidateOwnedNormalExit()
    }

    /** Explicit user recovery only. Stock 1.1.0 classes6.dex z1.n
     * sends phone_exit type7; tm0/d.v uses rc1 for normal stop.
     * The write does not prove peer exit. Do not retry an uncertain write. */
    fun requestUnclaimedPeerExit(expectedWake: String? = unclaimedPeerExitOffer,
                                 completed: (Boolean) -> Unit): Boolean {
        if (expectedWake == null || expectedWake != unclaimedPeerExitOffer) return false
        recoveryExitRequested = true
        return enqueuePeerNormalExit(recoveryExitWrites, "explicit recovery", completed)
    }

    /** An owned normal stop uses its own one-shot fence so starting another
     * audio source before SPP drains never drops the queued peer exit, while
     * link loss, a new peer wake, or an actual peer exit still retires it. */
    private fun queueOwnedNormalExit(expectedWake: String, reason: String): Boolean {
        if (!peerVoiceOpen || recoveryPeerWake != expectedWake || ownedNormalExitRequested) return false
        ownedNormalExitRequested = true
        return enqueuePeerNormalExit(ownedNormalExitWrites, reason)
    }

    private fun enqueuePeerNormalExit(fence: DisplayWriteFence, reason: String,
                                      completed: (Boolean) -> Unit = {}): Boolean {
        val current = fence.ticket(content = false)
        val deadline = System.nanoTime() + 5_000_000_000L
        val frame = ProtocolCodec.display(0x0d, sequence++ and 65535, 7,
            JSONObject().put("rc", 1).toString())
        diagnostic("native normal exit: $reason type7 rc=1 queued")
        try {
            write(frame, { current() && System.nanoTime() - deadline < 0L }) { result ->
                if (current()) {
                    diagnostic("native normal exit: write success=${result.isSuccess}; peer type8 still required")
                    completed(result.isSuccess)
                }
            }
        } catch (_: Exception) {
            if (current()) completed(false)
        }
        return true
    }
    // Physical capture belongs to the wake that started it, not a later
    // peer type-1 that arrived while the previous recording is being saved.
    private var captureWakeId: String? = null
    private var sequence = 0x7100
    private var lifeTask: String? = null
    private var replyCompletion: NativeReplyCompletion? = null
    /** Wake whose final transcript was already sent; later partials would arrive out of order. */
    private var finalSent: String? = null
    private class FinalAsrDelivery(val wake: String) {
        var nextIndex = 0
        var failed = false
        var afterWritten: (() -> Unit)? = null
        val allWritten get() = !failed && nextIndex == 4
    }
    private var finalAsrDelivery: FinalAsrDelivery? = null
    private val navigationExit = NativeNavigationExitGate()
    // The route gate, not the local capture write fence, owns the exit attempt.
    private var navigationExitAllowed: (() -> Boolean)? = null
    private var navigationExitDeadline = 0L
    private fun resetNavigationExit() {
        navigationExit.reset(); navigationExitAllowed = null; navigationExitDeadline = 0L
    }
    fun cancelNavigationExit() {
        if (!navigationExit.owns(wakeId)) return
        diagnostic("navigation handoff: cancelled")
        if (navigationExit.ticket(wakeId)?.cancelBeforeWrite() == true) resetNavigationExit()
        else {
            // The worker already claimed the bytes. Never synthesize an ACK or resend.
            navigationExitAllowed = null
        }
    }
    // Successful local writes are not physical HUD or playback proof. A
    // phone-originated transition must not claim a merely queued/failed reply.
    fun hasSubmittedReply(id: String): Boolean = nativeActive && peerVoiceOpen &&
        wakeId == id && finalSent == id && ownsCurrentNativeCapture() &&
        replyCompletion?.let { it.wake == id && it.allWritten } == true

    fun armNavigationExit(id: String, allowed: () -> Boolean): Boolean {
        if (!nativeActive || wakeId != id || !allowed()) return false
        if (navigationExit.owns(id)) return navigationExitAllowed != null
        resetNavigationExit()
        val attempt = navigationExit.arm(id)
        navigationExitAllowed = allowed
        navigationExitDeadline = android.os.SystemClock.elapsedRealtime() + 12_000L
        diagnostic("navigation handoff: armed")
        // Optional answer delivery cannot own the route transition. The same
        // serial SPP writer orders the fallback behind earlier queued frames.
        main.postDelayed({ if (navigationExit.current(attempt)) exitForNavigation(id) }, 6_000L)
        return true
    }
    private fun exitForNavigation(id: String) {
        if (!nativeActive || wakeId != id || !navigationExit.owns(id) || navigationExit.sent(id)) return
        if (navigationExitAllowed?.invoke() != true ||
            android.os.SystemClock.elapsedRealtime() >= navigationExitDeadline) {
            diagnostic("navigation handoff: expired or invalid")
            cancelNavigationExit()
            return
        }
        if (!navigationExit.take(id)) return
        diagnostic("navigation handoff: exit queued")
        // Documented ABORT_RECV. Only a real peer type8 clears nativeActive.
        send(0x0d, 7, JSONObject().put("rc", 1)) { success ->
            diagnostic("navigation handoff: exit write success=$success")
        }
    }
    private val client = UUID.randomUUID().toString().replace("-", "")
    // Navigation's existing exit scheduler is independent of ordinary replies.
    // Ordinary writes use RayneoConnection's SPP deadline and real callbacks.
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    // Restore upstream's actual peer-driven turn boundary. Raw mic level
    // cannot distinguish wearer speech from the glasses' own answer playback.
    // Do not reopen capture until a real wake or correlated completion.
    fun ownsCurrentNativeCapture() = source == ConversationSource.NATIVE &&
        NativeAnswerTurnPolicy.sameWake(captureWakeId, wakeId)

    fun start(next: ConversationSource) {
        check(source == null || source == next) { "먼저 기존 오디오 기능을 종료하세요" }
        if (next == ConversationSource.NATIVE) check(nativeActive) { "먼저 깨우기 명령어(Hey RayNeo 등)로 안경을 깨우고 자동 응답을 켜세요" }
        if (source != next) lifeWrites.captureChanged()
        // A new audio owner supersedes an unclaimed recovery request.
        if (next != ConversationSource.NATIVE || recoveryExitRequested) invalidateUnclaimedPeerExit()
        source = next
        when (next) {
            ConversationSource.NATIVE -> {
                val startingWake = checkNotNull(wakeId)
                captureWakeId = startingWake
                // A failed recorder START must not leave a queued recognition START
                // on the SPP worker. Local write success is not a peer ACK.
                send(0x0d, 2, JSONObject().put("rc", 1)) { success ->
                    if (success && wakeId == startingWake && ownsCurrentNativeCapture() &&
                        !navigationExit.owns(startingWake) &&
                        NativeAnswerTurnPolicy.acceptAudio(nativeActive, wakeId, finalSent, replyCompletion != null)) {
                        send(0x0d, 9, JSONObject().put("rc", 1))
                    }
                }
            }
            ConversationSource.ALWAYS_ON -> send(0x0f, 20, JSONObject().put("cmd", "life_log_switch")
                .put("payload", JSONObject().put("value", 1).put("mode", 0).put("data", "{\"delay\":2}")))
            ConversationSource.REALTIME -> Unit
        }
    }
    fun stop() {
        val previous = source; source = null; lifeTask = null
        lifeWrites.captureChanged()
        if (previous == ConversationSource.NATIVE) {
            val capturedWake = captureWakeId
            captureWakeId = null
            if (NativeAnswerTurnPolicy.sameWake(capturedWake, wakeId)) {
                val replyAlreadyStoppedInput = replyCompletion?.allWritten == true
                replyCompletion = null
                finalAsrDelivery = null
                nativeWrites.invalidateSession()
                // A real type8 already ended the peer page. Navigation has its
                // own fenced type7 attempt and must not receive a second exit.
                if (nativeActive && navigationExit.owns(capturedWake)) {
                    send(0x0d, 2, JSONObject().put("rc", 2))
                } else if (nativeActive && capturedWake != null) {
                    // The app is ending this owned capture, not merely ending
                    // a question. Stock tm0/d.v sends phone_exit rc1. Keep the
                    // recorder stop for compatibility, but only on the same
                    // observed ordinary peer page (never after a shared wake).
                    if (!replyAlreadyStoppedInput && peerVoiceOpen && recoveryPeerWake == capturedWake)
                        send(0x0d, 2, JSONObject().put("rc", 2))
                    // Release the local claim so a fresh wake can be admitted.
                    // Do not synthesize type8 or clear peerVoiceOpen.
                    wakeId = null; finalSent = null
                    queueOwnedNormalExit(capturedWake, "owned capture stopped")
                }
            } else diagnostic("native capture stop: retired wake; newer wake preserved")
        }
        if (previous == ConversationSource.ALWAYS_ON) send(0x0f, 20, JSONObject().put("cmd", "life_log_switch")
            .put("payload", JSONObject().put("value", 0).put("mode", 0).put("data", "")))
    }
    /** Drop only an unclaimed local wake, preserving the actual observed event.
     * A declined wake is not an owned recording or a confirmed firmware exit.
     * Do not send an unsolicited stop or alter the physical connection. */
    fun declineUnownedWake() {
        if (source != null) return
        releaseUnclaimedWake()
    }
    /** The same release for a wake this app refused while another audio source
     * (captions, always-on) still uses the transport: only the wake claim goes,
     * the other source's session is untouched. No wire bytes are sent. */
    fun releaseUnclaimedWake(expectedWake: String? = wakeId): Boolean {
        // A native source may still belong to a *different*, retiring wake.
        // Never let that source keep an unadmitted new wake claimed, or let a
        // delayed refusal revoke the currently admitted turn.
        if (expectedWake == null || wakeId != expectedWake || ownsCurrentNativeCapture()) return false
        nativeWrites.invalidateSession()
        resetNavigationExit()
        wakeId = null; finalSent = null; replyCompletion = null; finalAsrDelivery = null
        return true
    }
    fun disconnected() { invalidateUnclaimedPeerExit(); invalidateOwnedNormalExit(); lifeWrites.captureChanged(); nativeWrites.invalidateSession(); resetNavigationExit(); source = null; captureWakeId = null; peerVoiceOpen = false; nativeWakeObserved = false; wakeId = null; lifeTask = null; finalSent = null; replyCompletion = null; finalAsrDelivery = null }
    fun receive(frame: ProtocolCodec.Frame) {
        if (frame.acknowledgement) return
        if (frame.protocol == 0x0f) {
            val message = frame.decodedMessage; val body = message.json?.let(::JSONObject) ?: return
            if (message.type == 21 && source == ConversationSource.ALWAYS_ON && body.optString("cmd") == "life_log_switch_result") {
                val code = body.optJSONObject("payload")?.optInt("value", -1) ?: -1
                diagnostic("rx life_log_switch_result code=$code")
                if (code != 0) failure("안경이 종일 기록을 거부함: " + when (code) { 1 -> "마이크 권한 꺼짐"; 2 -> "안경 접힘"; 3 -> "배터리 부족"; else -> "기기 코드 $code" })
            }
            return
        }
        if (frame.protocol != 0x0d) return
        val message = frame.decodedMessage
        // Stock z1.c type3 consumes AssistantMsg.data directly. Its message
        // string is optional/non-semantic here, unlike wake and LifeLog controls.
        // Keep the exact existing local capture/wake/final/route gates.
        if (StockAssistantWake.isAudio(message)) {
            if (ownsCurrentNativeCapture() && !navigationExit.owns(wakeId) &&
                NativeAnswerTurnPolicy.acceptAudio(nativeActive, wakeId, finalSent, replyCompletion != null))
                message.audio?.takeIf { it.isNotEmpty() }?.let(audio)
            return
        }
        // Stock type11 calls the next-round listener without a payload argument.
        // A missing or zero-length message is the legacy no-SID form. A
        // malformed nonempty message must not acquire that same permission.
        if (message.type == 11) {
            val completion = replyCompletion ?: return
            if (!nativeActive || !peerVoiceOpen || wakeId != completion.wake) return
            val raw = message.json
            val sid = if (raw.isNullOrEmpty()) "" else {
                val body = runCatching { JSONObject(raw) }.getOrNull()
                if (body == null) {
                    diagnostic("native next turn: invalid completion message")
                    return
                }
                if (!body.has("sid")) "" else body.opt("sid") as? String
            }
            if (sid == null) {
                diagnostic("native next turn: invalid completion sid type")
                return
            }
            diagnostic("rx 0x0d type=11")
            if (completion.peerCompleted(sid)) completeReply(completion)
            else diagnostic("native next turn: completion not yet admitted")
            return
        }
        if (message.type == 8 && StockAssistantExit.decode(message) == null) {
            diagnostic("native exit: invalid terminal body")
            return
        }
        var parsedWake: StockAssistantWake? = null
        val body = if (message.type == 1) {
            // Only a parsed WakeBean can replace an observed peer page.
            // Missing or malformed JSON is not a new wake and must not
            // retire an already-authorized normal exit before it is sent.
            val parsed = runCatching { JSONObject(message.json ?: "") }.getOrNull()
            parsedWake = parsed?.let { runCatching { StockAssistantWake.from(it) }.getOrNull() }
            if (parsed == null || parsedWake == null) {
                diagnostic("native wake: invalid control body")
                return
            }
            invalidateUnclaimedPeerExit()
            invalidateOwnedNormalExit()
            parsed
        } else if (message.type == 163) {
            // The LifeLog round owns this audio ingress. A malformed metadata
            // object cannot establish task attribution or frame timing. Do not
            // silently lose the packet in BridgeService's generic parser catch.
            if (source != ConversationSource.ALWAYS_ON || lifeTask == null) return
            val metadata = runCatching { message.json?.let(::JSONObject) ?: JSONObject() }.getOrNull()
            if (metadata == null) {
                inputLoss("종일 기록 오디오 배치 메타데이터 해석 실패")
                return
            }
            metadata
        } else message.json?.let(::JSONObject) ?: JSONObject()
        if (message.type in setOf(1, 8, 161, 165)) diagnostic("rx 0x0d type=${message.type} rc=${body.optInt("rc", -1)}")
        when (message.type) {
            1 -> {
                val request = checkNotNull(parsedWake)
                val code = request.code
                if (!request.admitsExistingAssistant) {
                    trace("일반 Assistant 호출 미지원 rc=$code mode=${request.mode}")
                    return
                }
                nativeWrites.invalidateSession()
                resetNavigationExit()
                nativeWakeObserved = true
                peerVoiceOpen = true
                wakeId = UUID.randomUUID().toString()
                recoveryPeerWake = wakeId
                finalSent = null; replyCompletion = null; finalAsrDelivery = null
                wake()
            }
            8 -> {
                invalidateUnclaimedPeerExit()
                invalidateOwnedNormalExit()
                val hadPeerPage = peerVoiceOpen
                if (navigationExit.owns(wakeId)) diagnostic("navigation handoff: peer exit observed")
                replyCompletion = null
                finalAsrDelivery = null
                nativeWrites.invalidateSession(); resetNavigationExit()
                peerVoiceOpen = false
                if (hadPeerPage) {
                    if (source == ConversationSource.NATIVE) endRound(true)
                    else uncapturedPeerExit()
                }
            }
            161 -> if (source == ConversationSource.ALWAYS_ON && lifeTask == null) {
                lifeWrites.roundChanged()
                val id = UUID.randomUUID().toString().lowercase(); lifeTask = id
                val round = lifeWrites.round()
                beginRound()
                if (!round.current()) return
                send(0x0d, 162, JSONObject().put("taskId", id).put("idleTimeoutSec", 300))
                if (round.current()) send(0x0d, 168, JSONObject().put("inRealtimePage", false))
            }
            163 -> if (source == ConversationSource.ALWAYS_ON && lifeTask != null) {
                val task = body.optString("taskId")
                if (task.isNotBlank() && task != lifeTask) return
                val bytes = message.audio
                if (bytes == null || bytes.isEmpty()) {
                    inputLoss("종일 기록 오디오 배치 누락 또는 프레임 길이 오류")
                    return
                }
                // Stock 1.1.0 z1.h: without any batch keys the whole payload
                // is one legacy packet, with optional scalar vpu/vad flags.
                if (!lifeLogUsesBatch(body.has("frameCount"), body.has("vpuMask"),
                        body.has("vadMask"), body.has("mode"))) {
                    val flags = lifeLogLegacyActivity(lifeLogMaskValue(body.opt("vpu")), lifeLogMaskValue(body.opt("vad")))
                    activity(lifeLogTimedActivity(bytes, flags, bytes.size))
                    audio(bytes)
                    return
                }
                val count = lifeLogBatchFrameCount(bytes, if (body.isNull("frameCount")) null else body.opt("frameCount"))
                if (count == null) {
                    inputLoss("종일 기록 오디오 배치 누락 또는 프레임 길이 오류")
                    return
                }
                val flags = lifeLogFrameActivity(count, lifeLogMaskValue(body.opt("vpuMask")),
                    lifeLogMaskValue(body.opt("vadMask")))
                activity(lifeLogTimedActivity(bytes, flags, 240))
                repeat(count) { index -> audio(bytes.copyOfRange(index * 240, (index + 1) * 240)) }
            }
            165 -> if (source == ConversationSource.ALWAYS_ON && lifeTask != null && (body.optString("taskId").isBlank() || body.optString("taskId") == lifeTask)) {
                lifeWrites.roundChanged()
                lifeTask = null; endRound(false)
            }
        }
    }
    private fun completeReply(completion: NativeReplyCompletion) {
        if (replyCompletion !== completion || !nativeActive || !peerVoiceOpen ||
            wakeId != completion.wake || navigationExit.sent(wakeId)) return
        if (navigationExit.owns(wakeId) && navigationExitAllowed?.invoke() == true) {
            exitForNavigation(completion.wake)
            return
        }
        if (navigationExit.owns(wakeId)) resetNavigationExit()
        // NativeReplyCompletion already consumed the real peer event exactly
        // once. No second last/advanced SID ledger or synthetic peer-open state.
        replyCompletion = null
        finalAsrDelivery = null
        nativeWrites.invalidateSession()
        val ordinaryPeer = recoveryPeerWake == wakeId
        wakeId = UUID.randomUUID().toString()
        recoveryPeerWake = wakeId.takeIf { ordinaryPeer }
        finalSent = null
        diagnostic("native next turn: peer completion and local answer writes observed")
        wake()
    }

    fun asr(text: String, expectedWake: String) {
        if (text.isBlank() || !nativeActive || wakeId != expectedWake || navigationExit.owns(expectedWake) || finalSent == expectedWake) return
        if (!NativeAnswerTurnPolicy.acceptAudio(nativeActive, wakeId, finalSent, replyCompletion != null)) return
        nativeWrites.invalidateContent()
        finalSent = expectedWake
        val delivery = FinalAsrDelivery(expectedWake)
        finalAsrDelivery = delivery
        // The stock-compatible sequence is unchanged. Do not queue a later
        // stage (or the answer) until the preceding write actually completed.
        val frames = listOf(
            4 to JSONObject().put("rc", 1),
            5 to JSONObject().put("text", text).put("final", true),
            4 to JSONObject().put("rc", 2),
            9 to JSONObject().put("rc", 3)
        )
        fun sendStage(index: Int) {
            if (finalAsrDelivery !== delivery || delivery.failed || index != delivery.nextIndex ||
                index !in frames.indices || !nativeActive || wakeId != expectedWake ||
                navigationExit.sent(expectedWake)) return
            val (type, body) = frames[index]
            send(0x0d, type, body) { success ->
                if (finalAsrDelivery !== delivery || delivery.failed || wakeId != expectedWake ||
                    index != delivery.nextIndex) return@send
                if (!success) {
                    delivery.failed = true
                    delivery.afterWritten = null
                    nativeWrites.invalidateSession()
                    diagnostic("native final ASR: write failed; transcript tail and answer blocked")
                    return@send
                }
                delivery.nextIndex++
                if (delivery.allWritten) {
                    val next = delivery.afterWritten
                    delivery.afterWritten = null
                    next?.invoke()
                } else sendStage(index + 1)
            }
        }
        sendStage(0)
    }
    /** Live, still-changing transcript on the native assistant page, as the official app streams it. */
    fun partial(text: String, expectedWake: String) {
        if (text.isBlank() || !nativeActive || wakeId != expectedWake || navigationExit.owns(expectedWake) || finalSent == expectedWake) return
        if (!NativeAnswerTurnPolicy.acceptAudio(nativeActive, wakeId, finalSent, replyCompletion != null)) return
        send(0x0d, 5, JSONObject().put("text", text).put("final", false))
    }
    fun reply(text: String, query: String, expectedWake: String,
              navigationHandoff: (() -> Boolean)? = null, responseAllowed: (() -> Boolean)? = null): Boolean {
        if (responseAllowed?.let { runCatching(it).getOrDefault(false) } == false) return false
        if (!nativeActive || wakeId != expectedWake || navigationExit.sent(expectedWake) ||
            (navigationExit.owns(expectedWake) &&
                (navigationHandoff == null || !ownsCurrentNativeCapture())) ||
            replyCompletion != null) return false
        val finalAsr = finalAsrDelivery?.takeIf { it.wake == expectedWake }
        if (finalAsr?.failed == true) return false
        if (navigationHandoff != null && !armNavigationExit(expectedWake, navigationHandoff)) return false
        // Preserve the normal reading window after answer writes; the independent
        // route fallback covers optional answer delivery that never completes.
        val exitAttempt = if (navigationHandoff != null) navigationExit.ticket(expectedWake) else null
        val answerWrites = if (exitAttempt != null) NativeNavigationAnswerWrites() else null
        val completion = NativeReplyCompletion(expectedWake)
        replyCompletion = completion
        val body = JSONObject().put("sub", "workflow").put("vendor", "OpenRayneo").put("uuid", client)
            .put("sid", expectedWake.replace("-", "").lowercase()).put("round", -1).put("timestamp", System.currentTimeMillis() / 1000)
            .put("query", query).put("domain", "chat").put("intent", "chat").put("offline", false)
            .put("answer", JSONObject().put("text", text).put("isFinal", true))
        // Keep the existing compatibility sequence, but its next stage must
        // be admitted by the preceding successful local write callback.
        // The socket worker can otherwise drain queued tail frames before
        // the main thread observes a preceding write failure.
        val frames = listOf(
            2 to JSONObject().put("rc", 2),
            9 to JSONObject().put("rc", 3),
            32 to body,
            12 to JSONObject()
        )
        var nextIndex = 0
        fun sendReply(index: Int) {
            if (index != nextIndex || index !in frames.indices ||
                replyCompletion !== completion || completion.failed ||
                !nativeActive || !peerVoiceOpen || wakeId != expectedWake ||
                navigationExit.sent(expectedWake)) return
            val (type, payload) = frames[index]
            send(0x0d, type, payload, onWriteClaim = if (type == 32) completion::answerWriteClaimed else null,
                payloadAllowed = if (type == 32) responseAllowed else null) { success ->
                if (replyCompletion !== completion || wakeId != expectedWake || index != nextIndex) return@send
                nextIndex++
                val advance = completion.written(type, success)
                if (!success) {
                    nativeWrites.invalidateSession()
                    diagnostic("native reply: write failed; next turn blocked")
                    return@send
                }
                if (answerWrites?.completed(type, true) == true &&
                    nativeActive && navigationExit.current(exitAttempt) &&
                    !navigationExit.sent(expectedWake)) {
                    diagnostic("navigation handoff: answer writes completed; exit fallback armed")
                    main.postDelayed({ if (navigationExit.current(exitAttempt)) exitForNavigation(expectedWake) }, 4_000L)
                }
                if (advance) completeReply(completion)
                else if (!completion.allWritten) sendReply(index + 1)
            }
        }
        // A queued live hypothesis must not follow the final answer.
        nativeWrites.invalidateContent()
        // A fast local answer can arrive while the final ASR frame is still
        // queued. Reserve the same one-shot reply, but start it only after the
        // entire earlier sequence is written. Navigation's fallback remains
        // independent and all deferred sends still check the current wake.
        if (finalAsr != null && !finalAsr.allWritten) finalAsr.afterWritten = { sendReply(0) }
        else sendReply(0)
        return !completion.failed
    }
    private fun send(protocol: Int, type: Int, body: JSONObject,
                     onWriteClaim: (() -> Unit)? = null, payloadAllowed: (() -> Boolean)? = null,
                     completed: ((Boolean) -> Unit)? = null) {
        val control = !(protocol == 0x0d && type == 5 && !body.optBoolean("final"))
        val life = when {
            protocol == 0x0f && type == 20 && body.optString("cmd") == "life_log_switch" ->
                lifeWrites.switch(start = body.optJSONObject("payload")?.optInt("value") == 1)
            protocol == 0x0d && type in setOf(162, 168) -> lifeWrites.round()
            else -> null
        }
        val routeExit = protocol == 0x0d && type == 7
        val exitAttempt = if (routeExit) checkNotNull(navigationExit.ticket(wakeId)) else null
        val current = life?.current ?: if (exitAttempt != null) ({ navigationExit.current(exitAttempt) })
            else if (protocol == 0x0d && type in setOf(2, 4, 5, 9, 12, 32))
                nativeWrites.ticket(content = !control) else { { true } }
        val exitDeadline = navigationExitDeadline
        val beforeWrite = life?.beforeWrite ?: if (exitAttempt != null) {
            { exitAttempt.claimWrite(android.os.SystemClock.elapsedRealtime() < exitDeadline) }
        } else current
        val meta = "0x${protocol.toString(16)} type=$type rc=${body.optInt("rc", -1)}"
        if (control) { trace("음성 이벤트 송신 $meta"); diagnostic("tx $meta") }
        val claim: () -> Boolean = if (onWriteClaim == null && payloadAllowed == null) beforeWrite else {
            { if (beforeWrite() && payloadAllowed?.let { runCatching(it).getOrDefault(false) } != false) {
                onWriteClaim?.invoke(); true
            } else false }
        }
        try { write(ProtocolCodec.display(protocol, sequence++ and 65535, type, body.toString()), claim) { result ->
            if (!current()) {
                if (control) diagnostic("write $meta superseded")
                return@write
            }
            if (control) diagnostic("write $meta success=${result.isSuccess}")
            completed?.invoke(result.isSuccess)
            result.onFailure {
                if (exitAttempt?.cancelBeforeWrite() == true) resetNavigationExit()
                if (!routeExit || it !is RayneoConnection.WriteNotSubmitted)
                    failure("안경 음성 제어 전송 실패: ${it.message}")
            }
        } } catch (error: Exception) {
            if (!current()) return
            diagnostic("write $meta failed")
            completed?.invoke(false)
            if (exitAttempt?.cancelBeforeWrite() == true) resetNavigationExit()
            failure("안경 음성 제어 전송 실패: ${error.message}")
        }
    }
}


/** No fabricated new wake after a final transcript or answer; accept the
 * established upstream completion contract (optional SID) only once. */
internal object NativeAnswerTurnPolicy {
    fun sameWake(captureWake: String?, currentWake: String?) =
        captureWake != null && captureWake == currentWake

    fun acceptAudio(active: Boolean, wake: String?, final: String?, replyPending: Boolean) =
        active && wake != null && final != wake && !replyPending
}

/** Single-use barrier for one correlated reply. A successful local write is
 * not proof of display completion; the fallback still requires real type8. */
internal class NativeNavigationAnswerWrites {
    private val pending = mutableSetOf(2, 9, 32, 12)
    private var failed = false
    fun completed(type: Int, success: Boolean): Boolean {
        if (failed || !pending.remove(type)) return false
        if (!success) { failed = true; return false }
        return pending.isEmpty()
    }
}

/** One local reply's ordered write evidence plus a real peer completion.
 * A legacy SID-less completion may race the main-thread write callbacks:
 * latch it only after the serial writer admitted the answer payload, then
 * wait for every write to succeed. Never advance on a failed write. */
internal class NativeReplyCompletion(val wake: String) {
    val sid = wake.replace("-", "").lowercase()
    private val pending = mutableSetOf(2, 9, 32, 12)
    // Set on the SPP writer immediately before writing type32; read on main.
    @Volatile private var answerClaimed = false
    fun answerWriteClaimed() { answerClaimed = true }
    private var peer = false
    private var consumed = false
    var failed = false; private set
    val allWritten: Boolean get() = !failed && pending.isEmpty()
    fun written(type: Int, success: Boolean): Boolean {
        if (failed || consumed || !pending.remove(type)) return false
        if (!success) { failed = true; return false }
        if (type == 32) answerClaimed = true
        return settle()
    }
    fun peerCompleted(receivedSid: String): Boolean {
        if (failed || consumed || !answerClaimed ||
            (receivedSid.isNotEmpty() && receivedSid != sid)) return false
        peer = true
        return settle()
    }
    private fun settle(): Boolean {
        if (!failed && !consumed && peer && pending.isEmpty()) {
            consumed = true
            return true
        }
        return false
    }
}
