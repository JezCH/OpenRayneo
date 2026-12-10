// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import java.util.UUID

/** Native assistant and LifeLog wire ownership. No account login or official cloud relay. */
internal class GlassesVoiceTransport(
    private val write: (ByteArray, () -> Boolean, (Result<Unit>) -> Unit) -> Unit,
    private val wake: () -> Unit, private val beginRound: () -> Unit,
    private val endRound: (Boolean) -> Unit, private val audio: (ByteArray) -> Unit,
    /** Always-on packet with its own optional VPU/VAD activity evidence. */
    private val taggedAudio: (ByteArray, Boolean?) -> Unit,
    private val failure: (String) -> Unit,
    /** App log for assistant control messages we send (live partials excluded). */
    private val trace: (String) -> Unit = {},
    private val diagnostic: (String) -> Unit = {},
    // A4 is cached audio, not A3 live PCM. Without verified framing/order
    // we cannot splice it into the live recording or claim recovery.
    private val unverifiedLifeContinuity: () -> Unit = {},
    /** A real peer exit before local capture is admitted must still close
     * the wake ledger; it must not stop an unrelated always-on recording. */
    private val uncapturedPeerExit: () -> Unit = {},
    private val lifeClock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val beginReconnectRound: () -> Unit = beginRound,
) {
    var source: ConversationSource? = null; private set
    var wakeId: String? = null; private set
    var nativeActive = false; private set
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
    // Physical capture belongs to the wake that started it, not a later
    // peer type-1 that arrived while the previous recording is being saved.
    private var captureWakeId: String? = null
    private var nativeCode = 0
    private var sequence = 0x7100
    private var lifeTask: String? = null
    // This object belongs to exactly one local A2. A late I/O claim can
    // mutate only its own retired object, not authorize a newer round.
    private class LifeRoundAdmission {
        @Volatile var a2Admitted = false
    }
    private var lifeAdmission: LifeRoundAdmission? = null
    // AP1.0.7.15 can bind disconnected buffered frames to the new A2 ID.
    // Conservatively label the first nonempty round of a consented reconnect
    // record; an expired/empty round does not consume the uncertainty.
    private var firstReconnectAudioPending = false
    // A5 ends a speech round, not the consented all-day record. A4 may
    // arrive after that round. Retain only bounded local task identities
    // for this capture/link, never cached audio, paths or capture timestamps.
    private val retiredLifeTasks = linkedSetOf<String>()
    // Stock km0/v.l folds A4 packet observations until a finish summary;
    // km0/f.c separately checks the actual cached file. We have no verified
    // A4 framing, so retain only counts and terminal evidence, not payloads.
    private class CacheObservation {
        var chunks = 0L
        var bytes = 0L
        var finishSeen = false
        var afterFinishSeen = false
        var invalidFinishSeen = false
    }
    private val lifeCacheObservations = mutableMapOf<String, CacheObservation>()
    private val unownedCacheLogged = mutableSetOf<String>()
    // Only fixed reason codes; repeated late packets must not flood the
    // bounded diagnostic timeline. Record uncertainty is latched separately.
    private val lifeBoundaryReasons = mutableSetOf<String>()
    private fun clearLifeEvidence() {
        retiredLifeTasks.clear()
        lifeCacheObservations.clear()
        unownedCacheLogged.clear()
        lifeBoundaryReasons.clear()
        firstReconnectAudioPending = false
        lifeAdmission = null
    }
    private fun noteLifeBoundary(reason: String) {
        unverifiedLifeContinuity()
        if (lifeBoundaryReasons.add(reason)) diagnostic("rx life_log_continuity reason=$reason")
    }
    private fun exactLifeCode(code: Any?): Int? = when (code) {
        is Int -> code
        is Long -> code.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()
        else -> null
    }
    // AP1.0.7.15 sendAbort (0x1078414c) sends rc without taskId.
    // Stock APK handles nonzero A5 separately; zero is not a receipt
    // of every audio frame. Missing rc remains compatible with legacy peers.
    private fun noteLifeExit(body: JSONObject, retired: Boolean) {
        if (!body.has("rc")) return
        val code = exactLifeCode(body.opt("rc"))
        if (code == null || code != 0) {
            diagnostic("rx life_log_exit owner=${if (retired) "retired-current-record" else "active"} rc=${code ?: "invalid"}")
            noteLifeBoundary(if (code == null) "invalid_exit_code" else "peer_abnormal_exit")
        }
    }
    private fun retireLifeTask() {
        lifeTask?.let {
            retiredLifeTasks.add(it)
            if (retiredLifeTasks.size > 64) {
                val expired = retiredLifeTasks.first()
                retiredLifeTasks.remove(expired)
                lifeCacheObservations.remove(expired)
            }
        }
        lifeTask = null
        lifeAdmission = null
    }
    private var lastReply: String? = null
    private var advancedReply: String? = null
    private var replyCompletion: NativeReplyCompletion? = null
    /** Wake whose final transcript was already sent; later partials would arrive out of order. */
    private var finalSent: String? = null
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
        wakeId == id && finalSent == id && lastReply == id.replace("-", "").lowercase() &&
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
    // Only navigation exit timers need Android's main scheduler. Ordinary
    // native voice frames can be replayed with the real transport in JVM tests.
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    // Restore upstream's actual peer-driven turn boundary. Raw mic level
    // cannot distinguish wearer speech from the glasses' own answer playback.
    // Do not reopen capture until a real wake or correlated completion.
    fun ownsCurrentNativeCapture() = source == ConversationSource.NATIVE &&
        NativeAnswerTurnPolicy.sameWake(captureWakeId, wakeId)

    fun hasActiveLifeRound() = source == ConversationSource.ALWAYS_ON && lifeTask != null

    fun start(next: ConversationSource, reconnectRecord: Boolean = false) {
        check(source == null || source == next) { "먼저 기존 오디오 기능을 종료하세요" }
        if (next == ConversationSource.NATIVE) check(nativeActive && nativeCode in 1..6) { "먼저 깨우기 명령어(Hey RayNeo 등)로 안경을 깨우고 자동 응답을 켜세요" }
        if (source != next) {
            lifeWrites.captureChanged()
            clearLifeEvidence()
            firstReconnectAudioPending = next == ConversationSource.ALWAYS_ON && reconnectRecord
        }
        source = next
        when (next) {
            ConversationSource.NATIVE -> {
                captureWakeId = wakeId
                send(0x0d, 2, JSONObject().put("rc", 1))
                send(0x0d, 9, JSONObject().put("rc", 1))
            }
            ConversationSource.ALWAYS_ON -> send(0x0f, 20, JSONObject().put("cmd", "life_log_switch")
                .put("payload", JSONObject().put("value", 1).put("mode", 0).put("data", "{\"delay\":2}")))
            ConversationSource.REALTIME -> Unit
        }
    }
    fun stop() {
        val previous = source; source = null; lifeTask = null
        clearLifeEvidence()
        lifeWrites.captureChanged()
        if (previous == ConversationSource.NATIVE) {
            val capturedWake = captureWakeId
            captureWakeId = null
            if (NativeAnswerTurnPolicy.sameWake(capturedWake, wakeId)) {
                replyCompletion = null
                nativeWrites.invalidateSession()
                // A real type8 already ended the peer page. Do not enqueue a
                // capture-stop command after that terminal event.
                if (nativeActive) send(0x0d, 2, JSONObject().put("rc", 2))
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
        nativeActive = false; wakeId = null; nativeCode = 0; finalSent = null; replyCompletion = null
        return true
    }
    fun disconnected() { clearLifeEvidence(); lifeWrites.captureChanged(); nativeWrites.invalidateSession(); resetNavigationExit(); source = null; captureWakeId = null; nativeActive = false; peerVoiceOpen = false; nativeWakeObserved = false; wakeId = null; lifeTask = null; finalSent = null; lastReply = null; advancedReply = null; replyCompletion = null }
    fun receive(frame: ProtocolCodec.Frame) = receive(frame, null)

    /** A real A1 retained during reconnect has a finite reply window.
     * Do not extend that window when the record or the SPP queue becomes ready. */
    fun receiveReconnectWake(frame: ProtocolCodec.Frame, writeDeadline: Long) {
        if (frame.acknowledgement || frame.protocol != 0x0d ||
            ProtocolCodec.message(frame.payload).type != 161 || lifeClock() >= writeDeadline) return
        receive(frame, writeDeadline)
    }

    private fun receive(frame: ProtocolCodec.Frame, resumeWriteDeadline: Long?) {
        if (frame.acknowledgement) return
        if (frame.protocol == 0x0f) {
            val message = ProtocolCodec.message(frame.payload); val body = message.json?.let(::JSONObject) ?: return
            if (message.type == 21 && source == ConversationSource.ALWAYS_ON && body.optString("cmd") == "life_log_switch_result") {
                // AP 1.0.7.15 DeviceStatusManager 0x105dffc8 returns the
                // public result, not its separate internal telemetry reason.
                // No numeric-string coercion or missing value may imply success.
                val exact = exactLifeCode(body.optJSONObject("payload")?.opt("value"))
                diagnostic("rx life_log_switch_result code=${exact ?: "invalid"}")
                if (exact != 0) failure("안경이 종일 기록을 거부함: " + when (exact) {
                    1 -> "마이크 권한 꺼짐"
                    2 -> "안경 접힘"
                    3 -> "기기 코드 3 · 배터리 상태 등 확인 필요"
                    4 -> "기기 내부 조건 또는 설정 적용 실패 (코드 4)"
                    null -> "응답 형식 미확인"
                    else -> "기기 코드 $exact"
                })
            }
            return
        }
        if (frame.protocol != 0x0d) return
        val message = ProtocolCodec.message(frame.payload)
        val body = message.json?.let(::JSONObject) ?: JSONObject()
        if (message.type in setOf(1, 8, 11, 161)) diagnostic("rx 0x0d type=${message.type} rc=${body.optInt("rc", -1)}")
        if (message.type == 165) diagnostic("rx 0x0d type=165 rc=${if (!body.has("rc")) "absent" else exactLifeCode(body.opt("rc")) ?: "invalid"}")
        when (message.type) {
            1 -> {
                val code = body.optInt("rc")
                if (code !in 1..6) { trace("지원되지 않는 안경 깨우기 이벤트 rc=$code"); return }
                nativeWrites.invalidateSession()
                resetNavigationExit()
                nativeWakeObserved = true
                peerVoiceOpen = true
                nativeActive = true; nativeCode = code; wakeId = UUID.randomUUID().toString()
                lastReply = null; advancedReply = null; finalSent = null; replyCompletion = null
                wake()
            }
            3 -> if (ownsCurrentNativeCapture() && !navigationExit.owns(wakeId) &&
                NativeAnswerTurnPolicy.acceptAudio(nativeActive, wakeId, finalSent, lastReply, advancedReply))
                message.audio?.let(audio)
            8 -> {
                val hadPeerPage = peerVoiceOpen
                if (navigationExit.owns(wakeId)) diagnostic("navigation handoff: peer exit observed")
                replyCompletion = null
                nativeWrites.invalidateSession(); resetNavigationExit(); nativeActive = false
                peerVoiceOpen = false
                if (hadPeerPage) {
                    if (source == ConversationSource.NATIVE) endRound(true)
                    else uncapturedPeerExit()
                }
            }
            11 -> {
                val completion = replyCompletion ?: return
                if (!nativeActive || !peerVoiceOpen || wakeId != completion.wake) return
                // Only an absent or empty string SID is the legacy completion form.
                // Non-string values must not become permission to reopen capture.
                val sid = if (!body.has("sid")) "" else body.opt("sid") as? String
                if (sid == null) {
                    diagnostic("native next turn: invalid completion sid type")
                    return
                }
                if (completion.peerCompleted(sid)) completeReply(completion)
                else diagnostic("native next turn: completion not yet admitted")
            }
            161 -> if (source == ConversationSource.ALWAYS_ON && lifeTask == null) {
                lifeWrites.roundChanged()
                val id = UUID.randomUUID().toString().lowercase(); lifeTask = id
                val admission = LifeRoundAdmission().also { lifeAdmission = it }
                val round = lifeWrites.round()
                if (firstReconnectAudioPending) beginReconnectRound() else beginRound()
                if (!round.current()) return
                val a2 = JSONObject().put("taskId", id).put("idleTimeoutSec", 300)
                val a8 = JSONObject().put("inRealtimePage", false)
                if (resumeWriteDeadline == null) {
                    send(0x0d, 162, a2, onWriteClaim = { admission.a2Admitted = true })
                    if (round.current()) send(0x0d, 168, a8)
                } else {
                    // The firmware waits 30s for cache resume A2. The original
                    // shorter host deadline must hold at SPP write admission,
                    // not only at the earlier main-thread delivery.
                    send(0x0d, 162, a2,
                        onWriteClaim = { admission.a2Admitted = true },
                        writeAllowed = { lifeClock() < resumeWriteDeadline },
                        notSubmitted = {
                            if (round.current() && lifeTask == id) {
                                noteLifeBoundary("resume_a2_not_submitted")
                                lifeWrites.roundChanged()
                                retireLifeTask()
                                endRound(false)
                            }
                        }) { success ->
                        // No A8 for an A2 that never entered the socket.
                        if (success && round.current()) send(0x0d, 168, a8)
                    }
                }
            }
            163 -> if (source == ConversationSource.ALWAYS_ON) {
                val bytes = message.audio ?: byteArrayOf()
                val task = body.opt("taskId")
                // A3 and A4 share locally issued round ownership, not framing.
                // A delayed A3 is not new-round PCM, even in buffered mode.
                if (task is String && task in retiredLifeTasks) {
                    if (bytes.isNotEmpty()) noteLifeBoundary("late_live_round")
                    return
                }
                if (lifeTask == null) return
                // AP 1.0.7.15 sendAudioBatch (0x1078557c) always emits
                // taskId with mode. Both mode 0 and buffered/replay mode 1
                // can carry useful speech. Neither authorizes a foreign task.
                // Mode-less legacy audio keeps its existing absent-ID path.
                if (task != lifeTask) {
                    val absent = !body.has("taskId") || (task is String && task.isBlank())
                    if (body.has("mode") || !absent) {
                        if ((absent || task !is String) && bytes.isNotEmpty()) unverifiedLifeContinuity()
                        return
                    }
                }
                // The peer can respond before the local write callback
                // returns, but not legitimately use a fresh task before A2
                // enters the transport. Accept at the actual claim, not at
                // enqueue or completion. This is not a peer receipt.
                if (lifeAdmission?.a2Admitted != true) {
                    if (bytes.isNotEmpty()) noteLifeBoundary("audio_before_a2_admission")
                    return
                }
                // Stock sends an integral frameCount. Retain only the
                // genuinely absent legacy count inference, never coercion
                // of a supplied malformed value or missing binary payload.
                val count = if (body.has("frameCount")) exactLifeCode(body.opt("frameCount"))
                    else bytes.size / 240
                if (count == null || count !in 1..31 || bytes.size != count * 240) {
                    // Stock A6 separates abnormal termination from normal A5.
                    // Until the peer's A6 contract is verified, use the existing
                    // owned stop path and never declare malformed audio complete.
                    unverifiedLifeContinuity()
                    diagnostic("rx life_log_invalid_audio_frame")
                    failure("종일 기록 오디오 프레임 길이 이상으로 이번 라운드를 중지함")
                    return
                }
                val packets = List(count) { index -> bytes.copyOfRange(index * 240, (index + 1) * 240) }
                val durations = packets.map { runCatching { VoicePacketActivity.durationUs(it) }.getOrDefault(0L) }
                // Stock classes4.dex z1.h: frameCount, either mask or mode
                // selects the batch shape. Only two present masks establish
                // mask evidence. Preserve strict frame length and task gates.
                val batchShape = body.has("frameCount") || body.has("vpuMask") ||
                    body.has("vadMask") || body.has("mode")
                val flags = if (batchShape) {
                    val vpu = VoicePacketActivity.mask(body.opt("vpuMask"), body.has("vpuMask"), count)
                    val vad = VoicePacketActivity.mask(body.opt("vadMask"), body.has("vadMask"), count)
                    VoicePacketActivity.batch(durations, vpu, vad, body.has("vpuMask") && body.has("vadMask"))
                } else {
                    VoicePacketActivity.legacy(body.opt("vpu"), body.opt("vad"), durations)
                }
                if (firstReconnectAudioPending) {
                    firstReconnectAudioPending = false
                    noteLifeBoundary("reconnect_audio_time_unverified")
                }
                packets.forEachIndexed { index, packet -> taggedAudio(packet, flags[index]) }
            }
            // Stock A4 completion is a distinct file callback (taskId,
            // filePath, sizeBytes), not PCM or a capture-time mapping.
            // Unlike its recent/placeholder-ID fallback, require a locally
            // issued identity. A retired round in this same consented record
            // can establish uncertainty, never authorize replay or a splice.
            164 -> if (source == ConversationSource.ALWAYS_ON) {
                val task = body.opt("taskId")
                val size = message.audio?.size ?: 0
                val rawFinish = body.opt("isFinish")
                val finish = rawFinish == true
                val invalidFinish = body.has("isFinish") && rawFinish !is Boolean
                val owner = when {
                    task !is String || task.isBlank() -> "unidentified"
                    task == lifeTask -> "active"
                    task in retiredLifeTasks -> "retired-current-record"
                    else -> "foreign-or-expired"
                }
                if (size == 0 && !finish && !invalidFinish) return
                if (task !is String || owner !in setOf("active", "retired-current-record")) {
                    if (unownedCacheLogged.add(owner))
                        diagnostic("rx life_log_cache owner=$owner phase=unowned bytesPresent=${size > 0} finish=$finish recovery=unverified")
                    return
                }
                val observed = lifeCacheObservations.getOrPut(task) { CacheObservation() }
                fun report(phase: String) {
                    diagnostic("rx life_log_cache owner=$owner phase=$phase bytesPresent=${size > 0} finish=$finish " +
                        "observedChunks=${observed.chunks} observedBytes=${observed.bytes} recovery=unverified")
                }
                if (size > 0) {
                    val first = observed.chunks == 0L
                    observed.chunks++
                    observed.bytes += size.toLong()
                    unverifiedLifeContinuity()
                    // A terminal marker cannot prove completeness or reject
                    // useful late evidence. These counts are not unique bytes.
                    if (observed.finishSeen && !observed.afterFinishSeen) {
                        observed.afterFinishSeen = true
                        report("bytes_after_finish")
                    } else if (first && !finish) report("first_bytes")
                }
                if (invalidFinish && !observed.invalidFinishSeen) {
                    observed.invalidFinishSeen = true
                    report("invalid_finish")
                }
                if (finish && !observed.finishSeen) {
                    observed.finishSeen = true
                    report(if (observed.chunks > 0L) "finish_with_observed_bytes" else "finish_without_observed_bytes")
                }
            }
            165 -> if (source == ConversationSource.ALWAYS_ON) {
                val task = body.opt("taskId")
                // Exact retired identity may still establish uncertainty for
                // this record, but must never terminate a subsequent round.
                if (task is String && task in retiredLifeTasks) {
                    noteLifeExit(body, retired = true)
                    return
                }
                val current = lifeTask ?: return
                // Do not let JSON coercion or an explicitly invalid identity
                // end the current round. Preserve the legacy absent/blank-ID
                // contract, but do not substitute a supplied malformed value.
                if (task != current && body.has("taskId") && !(task is String && task.isBlank())) {
                    if (task !is String) noteLifeBoundary("invalid_exit_identity")
                    return
                }
                noteLifeExit(body, retired = false)
                lifeWrites.roundChanged()
                retireLifeTask(); endRound(false)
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
        if (!NativeAnswerTurnPolicy.advance(nativeActive, lastReply, advancedReply, completion.sid)) return
        replyCompletion = null
        nativeWrites.invalidateSession()
        advancedReply = lastReply
        peerVoiceOpen = true
        wakeId = UUID.randomUUID().toString()
        finalSent = null
        diagnostic("native next turn: peer completion and local answer writes observed")
        wake()
    }

    fun asr(text: String, expectedWake: String) {
        if (text.isBlank() || !nativeActive || wakeId != expectedWake || navigationExit.owns(expectedWake) || finalSent == expectedWake) return
        if (!NativeAnswerTurnPolicy.acceptAudio(nativeActive, wakeId, finalSent, lastReply, advancedReply)) return
        nativeWrites.invalidateContent()
        finalSent = expectedWake
        send(0x0d, 4, JSONObject().put("rc", 1))
        send(0x0d, 5, JSONObject().put("text", text).put("final", true))
        send(0x0d, 4, JSONObject().put("rc", 2)); send(0x0d, 9, JSONObject().put("rc", 3))
    }
    /** Live, still-changing transcript on the native assistant page, as the official app streams it. */
    fun partial(text: String, expectedWake: String) {
        if (text.isBlank() || !nativeActive || wakeId != expectedWake || navigationExit.owns(expectedWake) || finalSent == expectedWake) return
        if (!NativeAnswerTurnPolicy.acceptAudio(nativeActive, wakeId, finalSent, lastReply, advancedReply)) return
        send(0x0d, 5, JSONObject().put("text", text).put("final", false))
    }
    fun reply(text: String, query: String, expectedWake: String,
              navigationHandoff: (() -> Boolean)? = null): Boolean {
        if (!nativeActive || wakeId != expectedWake || navigationExit.sent(expectedWake) ||
            (navigationExit.owns(expectedWake) && navigationHandoff == null) ||
            lastReply == expectedWake.replace("-", "").lowercase()) return false
        if (navigationHandoff != null && !armNavigationExit(expectedWake, navigationHandoff)) return false
        // Preserve the normal reading window after answer writes; the independent
        // route fallback covers optional answer delivery that never completes.
        val exitAttempt = if (navigationHandoff != null) navigationExit.ticket(expectedWake) else null
        val answerWrites = if (exitAttempt != null) NativeNavigationAnswerWrites() else null
        val completion = NativeReplyCompletion(expectedWake)
        replyCompletion = completion
        lastReply = completion.sid
        fun sendReply(type: Int, body: JSONObject) {
            // A synchronous transport failure must not enqueue the tail of a
            // reply after its own session was retired.
            if (replyCompletion !== completion || completion.failed) return
            send(0x0d, type, body, onWriteClaim = if (type == 32) completion::answerWriteClaimed else null) { success ->
                if (replyCompletion !== completion || wakeId != expectedWake) return@send
                val advance = completion.written(type, success)
                if (!success && completion.failed) {
                    // Retire unsent native frames immediately. Already-written
                    // bytes cannot be revoked; navigation exit has its own gate.
                    nativeWrites.invalidateSession()
                    diagnostic("native reply: write failed; next turn blocked")
                }
                if (answerWrites?.completed(type, success) == true &&
                    nativeActive && navigationExit.current(exitAttempt) &&
                    !navigationExit.sent(expectedWake)) {
                    diagnostic("navigation handoff: answer writes completed; exit fallback armed")
                    main.postDelayed({ if (navigationExit.current(exitAttempt)) exitForNavigation(expectedWake) }, 4_000L)
                }
                if (advance) completeReply(completion)
            }
        }
        // A queued live hypothesis must not follow a final answer.
        nativeWrites.invalidateContent()
        // Exactly as upstream: close capture before presenting the answer.
        sendReply(2, JSONObject().put("rc", 2))
        val body = JSONObject().put("sub", "workflow").put("vendor", "OpenRayneo").put("uuid", client)
            .put("sid", expectedWake.replace("-", "").lowercase()).put("round", -1).put("timestamp", System.currentTimeMillis() / 1000)
            .put("query", query).put("domain", "chat").put("intent", "chat").put("offline", false)
            .put("answer", JSONObject().put("text", text).put("isFinal", true))
        sendReply(9, JSONObject().put("rc", 3)); sendReply(32, body); sendReply(12, JSONObject())
        return !completion.failed
    }
    private fun send(protocol: Int, type: Int, body: JSONObject,
                     onWriteClaim: (() -> Unit)? = null,
                     writeAllowed: () -> Boolean = { true }, notSubmitted: (() -> Unit)? = null,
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
        val claim: () -> Boolean = {
            if (writeAllowed() && beforeWrite()) { onWriteClaim?.invoke(); true } else false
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
                if (it is RayneoConnection.WriteNotSubmitted && notSubmitted != null) notSubmitted()
                else if (!routeExit || it !is RayneoConnection.WriteNotSubmitted)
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

    fun acceptAudio(active: Boolean, wake: String?, final: String?, answer: String?, advanced: String?) =
        active && wake != null && final != wake && (answer == null || advanced == answer)

    fun advance(active: Boolean, answer: String?, advanced: String?, receivedSid: String) =
        active && answer != null && advanced != answer && (receivedSid.isEmpty() || receivedSid == answer)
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
 * Correlated and legacy SID-less completions may race the write callbacks.
 * Latch either only after the writer admitted this answer payload, then
 * wait for every write to succeed. A SID-less event cannot identify physical
 * playback. Never advance on a failed write. */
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
