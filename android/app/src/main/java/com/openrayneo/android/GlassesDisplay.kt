// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Keep at most the newest unsent final and the newest live hypothesis.
 * Only native subtitle sessions opt in; other pages still use latest-wins.
 * No dwell timer or growing backlog: a newer final supersedes the old one. */
internal class PendingDisplayContent(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private var latest: PageContent? = null
    private var deferredFinal: PageContent? = null
    private var latestAt = 0L
    private var deferredAt = 0L
    private val segments = linkedMapOf<NativeCaptionSegment, PageContent>()

    /** Separate bounded queue for the verified-layout experiment. Coalesce
     * partials of the same utterance, not finals belonging to other lanes.
     * A slow transport sheds partials before finals and reports overflow. */
    fun offerSegment(content: PageContent): Boolean {
        val segment = requireNotNull(content.captionSegment)
        latest = null; deferredFinal = null
        if (segments[segment]?.final == true && !content.final) return false
        var dropped = false
        if (segment !in segments && segments.size >= 8) {
            val disposable = segments.entries.firstOrNull { !it.value.final }?.key
            if (disposable == null && !content.final) return true
            segments.remove(disposable ?: segments.keys.first())
            dropped = true
        }
        segments[segment] = content
        return dropped
    }

    /** Returns true when a live hypothesis would otherwise erase an unsent final. */
    fun offer(content: PageContent, retainFinal: Boolean): Boolean {
        segments.clear() // returning to a legacy/mono layout must not replay segmented content
        val retained = if (retainFinal && !content.final && content.text.isNotBlank())
            latest?.takeIf { it.final && it.text.isNotBlank() } else null
        if (!retainFinal || content.final || content.text.isBlank()) deferredFinal = null
        else if (retained != null) { deferredFinal = retained; deferredAt = latestAt }
        latest = content
        latestAt = nowMs()
        return retained != null
    }

    fun take(maxDeferredAgeMs: Long? = null): PageContent? {
        segments.keys.firstOrNull()?.let { return segments.remove(it) }
        deferredFinal?.let {
            deferredFinal = null
            if (maxDeferredAgeMs == null || nowMs() - deferredAt <= maxDeferredAgeMs) return it
        }
        return latest.also { latest = null }
    }

    fun discardDeferredFinal() { deferredFinal = null }
    fun clear() { latest = null; deferredFinal = null; segments.clear() }
}

/** Protocol executor. It reports facts; only GlassesCoordinator chooses pages. */
internal class GlassesDisplay(
    private val write: (ByteArray, () -> Boolean, (Result<Unit>) -> Unit) -> Unit,
    private val schedule: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val report: (String) -> Unit,
    private val signal: (Long, PageSignal) -> Unit,
    private val onAudio: (Long, ByteArray) -> Unit,
    private val externalPage: (String) -> Unit,
) {
    var diagnostic: (String) -> Unit = {}
    private var session: PageSession? = null
    private var sid: String? = null
    private val writeFence = DisplayWriteFence()
    private val generation get() = writeFence.generation
    private var audioAccepted = false
    // Native requests already authorize this exact SID, but socket write
    // completion and reader callbacks run on different threads. Retain only
    // a small bounded prefix until the start reply has actually been sent.
    private var awaitingNativeReply = false
    private var nativePaused = false
    private var nativePauseEpoch = 0
    // Called only on the same owned SID after a real peer resume event.
    var mayResumeNativeAudio: (Long) -> Boolean = { false }
    // Phone-owned prompt metadata follows the actual active speech settings.
    // Keep the separately tested legacy navigation layout unchanged.
    var phonePromptLanguages: () -> Pair<String, String> = { "ko-KR" to "ko-KR" }
    private data class EarlyAudio(val packet: ByteArray, val sequence: Long, val source: String)
    private val earlyAudio = ArrayDeque<EarlyAudio>()
    private var earlyAudioBytes = 0
    private var accepted = false
    private var settled = false
    private var writing = false
    private var failed = false
    // Keep the exact subtitle SID alive during a locally requested close. A
    // successful socket write is not a peer terminal event.
    private var closingNativePage = false
    private var navigationFrameSent = false
    private var sequence = 0x4000
    private val pending = PendingDisplayContent()
    private var nativePresentation = NativeCaptionPresentation()
    /** Stock Auto-clear: device-owned display timer, see [CaptionDisplayTimeout]. */
    val captionTimeout = CaptionDisplayTimeout()
    // SPP sees only this volatile revision, not the main-thread pending queue.
    @Volatile private var liveContentRevision = 0L
    // Main-owner flag: after dropping one obsolete partial, the next selected
    // frame must get a write opportunity even during continuous speech.
    private var playbackReplacementUsed = false
    private var lastWritten: PageContent? = null
    private var lastOffered: PageContent? = null
    private val recentAudioSequences = ArrayDeque<Long>()
    private var audioReported = false
    private var unmatchedAudioReported = false
    private val timeout = Runnable { fail("안경이 시작 또는 레이아웃을 확인하지 않았습니다. 다시 시도하세요") }
    private val settle = Runnable { settled = true; flush() }

    fun start(next: PageSession) {
        check(session == null) { "이전 표시 세션이 아직 닫히지 않음" }
        reset()
        validate(next.mode, next.content)
        session = next
        val id = next.nativeSubtitle?.sid ?: next.nativeHint?.sid ?: UUID.randomUUID().toString().replace("-", "")
        sid = id; lastOffered = next.content
        pending.offer(next.content, retainFinal = next.nativeSubtitle != null && next.receivesGlassesAudio)
        val incoming = next.nativeSubtitle?.takeUnless { it.phoneOriginated }?.reply() ?: next.nativeHint?.reply()
        if (incoming != null) {
            val ownerGeneration = generation
            awaitingNativeReply = true
            schedule(timeout, 8_000)
            send(protocol(next), 2, incoming) { result ->
                if (generation != ownerGeneration || sid != id || failed) return@send
                cancel(timeout)
                awaitingNativeReply = false
                if (result.isFailure) { fail("안경 시작 응답 전송 실패"); return@send }
                audioAccepted = true; accepted = true
                report("안경 시작 응답 전송 · 실제 음성/표시 확인 대기")
                // A matching pause may overtake the write completion. Do not
                // start the decoder or display while that pause remains active.
                if (nativePaused) {
                    signal(next.id, PageSignal.NativePaused)
                    return@send
                }
                signal(next.id, PageSignal.AudioAwaitingPeer(2))
                if (generation != ownerGeneration || nativePaused) return@send
                // StartAudio has initialized the current decoder on the
                // coordinator before delivering any early, matching packets.
                while (generation == ownerGeneration && !nativePaused && earlyAudio.isNotEmpty()) {
                    val audio = earlyAudio.removeFirst()
                    earlyAudioBytes -= audio.packet.size
                    deliverAudio(next.id, audio.packet, audio.sequence, audio.source)
                }
                if (generation != ownerGeneration || nativePaused) return@send
                signal(next.id, PageSignal.Settling)
                if (generation == ownerGeneration && !nativePaused) schedule(settle, 500)
            }
            return
        }
        if (next.nativeSubtitle?.phoneOriginated == true) {
            schedule(timeout, 8_000)
            send(0x13, 1, next.nativeSubtitle.phoneStart()) { if (sid == id && it.isFailure) fail("실시간 자막 시작 전송 실패") }
            return
        }
        val (source, target) = if (next.mode == PageMode.NAVIGATION) "zh-CN" to "zh-CN" else phonePromptLanguages()
        val body = JSONObject().put("sid", id).put("trigger", 1).put("force", false).put("code", 0)
            .put("settings", JSONObject().put("mode", if (next.mode == PageMode.NAVIGATION) "translation" else "conversation")
                .put("source_language", source).put("target_language", target)
                .put("save_audio", false).put("direction", "ahead"))
        schedule(timeout, 8_000)
        send(protocol(next), 1, body) { if (sid == id && it.isFailure) fail("표시 시작 전송 실패") }
    }

    fun update(id: Long, content: PageContent) {
        val active = session ?: return
        if (active.id != id || failed || closingNativePage ||
            (nativePaused && active.nativeSubtitle != null && active.receivesGlassesAudio)) return
        validate(active.mode, content)
        // Repeated state publication must not invalidate an identical pending write.
        if (active.nativeSubtitle != null && content == lastOffered) return
        lastOffered = content
        liveContentRevision++
        // Preserve a fresh correction if possible, but never build a playback
        // backlog of old finals. Ambient subtitles keep their original policy.
        if (active.nativeSubtitle?.segmentedPresentation == true && active.receivesGlassesAudio &&
            content.captionSegment != null) {
            if (pending.offerSegment(content)) {
                diagnostic("caption-segment-display-overflow")
                report("다화자 화면 전송 지연 · 일부 대기 표시 생략")
            }
        } else if (pending.offer(content, retainFinal = active.nativeSubtitle != null && !nativePaused))
            diagnostic("subtitle-final-retained")
        flush()
    }

    fun receive(frame: ProtocolCodec.Frame, source: String) {
        if (frame.protocol == 0x14) {
            if (frame.acknowledgement) return
            val message = frame.decodedMessage
            // Audio activity is independent of optional document metadata.
            // BridgeService filters already owned audio before reaching here.
            val activity = if (message.type == 9) TeleprompterAudioIngress.hasAudio(frame)
                else {
                    val json = message.json?.let(::JSONObject)
                    message.type in setOf(2, 3, 5, 8) && !json?.optString("did").isNullOrBlank() &&
                        json?.optInt("code", 1) == 1
                }
            if (activity) externalPage("안경 프롬프터 활동이 감지되어 표시를 양보함")
            return
        }
        val active = session ?: return
        val receivingGeneration = generation
        if (frame.protocol != protocol(active) || sid == null || (failed && !closingNativePage)) return
        val message = frame.decodedMessage
        val json = message.json?.let(::JSONObject) ?: return
        if (json.optString("sid") != sid) {
            if (message.type == 3) diagnostic("peer-control ignored: session mismatch source=$source")
            if (message.type == 4 && !unmatchedAudioReported) {
                unmatchedAudioReported = true
                report("수신: $source 오디오 패킷이지만 세션이 일치하지 않아 디코더로 보내지 않음")
                diagnostic("audio discarded: session mismatch source=$source")
            }
            return
        }
        if (closingNativePage) {
            // Only a matching, terminal peer control confirms this close.
            // Pause/resume, weak network, audio and text cannot complete it.
            if (message.type == 3) {
                val reason = json.optInt("reason_code", -1)
                if (reason in 1..7 || reason in setOf(10, 11, 14)) {
                    diagnostic("subtitle-close peer-terminal reason=$reason source=$source")
                    reset()
                    signal(active.id, PageSignal.Closed(peerConfirmed = true))
                }
            }
            return
        }
        if (message.type == 4 && (!active.receivesGlassesAudio || nativePaused)) return
        if (message.type == 4) {
            message.audio?.takeIf { it.isNotEmpty() }?.let { packet ->
                val number = json.optLong("seq", -1)
                if (audioAccepted) deliverAudio(active.id, packet, number, source)
                else if (awaitingNativeReply) {
                    if (number >= 0 && earlyAudio.any { it.sequence == number }) return
                    // Do not silently compress a lost prefix into later PCM.
                    // Keep the existing memory bounds and fail this exact page
                    // before START_REPLY completion can admit truncated audio.
                    if (earlyAudio.size >= 16 || packet.size > 32_768 - earlyAudioBytes) {
                        fail("안경 시작 응답 대기 중 음성 수신 한도 초과 · 음성 누락 방지로 세션 종료")
                        return
                    }
                    earlyAudio.addLast(EarlyAudio(packet, number, source))
                    earlyAudioBytes += packet.size
                }
            }
            return
        }
        if (message.type == 3) {
            val reason = json.optInt("reason_code", -1)
            // Upstream DisplayController treats reason 17 as a weak-network
            // notification, not a page close. Do not destroy the valid SID.
            if (reason == 17) {
                report("안경 네트워크 약함 보고 · 현재 세션 유지")
                return
            }
            // The upstream controller distinguishes pause, active, and closed.
            // Limit the new behavior to already accepted device-originated
            // caption/hint pages; the phone-originated display path is unchanged.
            if (active.nativeSubtitle != null || active.nativeHint != null) {
                // While our reply is outstanding, the exact SID can already
                // report pause/resume. Latch it locally without admitting
                // audio or publishing an accepted page before write success.
                if (awaitingNativeReply && reason in setOf(8, 9, 12, 13)) {
                    val paused = reason == 8 || reason == 12
                    if (paused && !nativePaused) {
                        earlyAudio.clear()
                        earlyAudioBytes = 0
                    }
                    nativePaused = paused
                    return
                }
                when (reason) {
                    8, 12 -> if (accepted) {
                        if (!nativePaused) {
                            nativePaused = true
                            nativePauseEpoch++
                            // Invalidate unsent content and its eventual callback, without
                            // ending the accepted peer SID. Resume may send fresh content.
                            writeFence.invalidateContent()
                            writing = false
                            playbackReplacementUsed = false
                            lastOffered = null // An invalidated queued write is not a delivered duplicate.
                            // Do not replay a saved final backlog after the peer resumes.
                            if (active.nativeSubtitle != null && active.receivesGlassesAudio) {
                                pending.clear()
                                lastWritten = null
                                nativePresentation.pause()
                                captionTimeout.reset()
                            } else pending.discardDeferredFinal()
                            discardEarlyAudio()
                            cancel(settle)
                            settled = false
                            signal(active.id, PageSignal.NativePaused)
                        }
                        return
                    }
                    9, 13 -> {
                        if (accepted && nativePaused) {
                            if (!mayResumeNativeAudio(active.id)) {
                                fail("안경 세션 재개 조건 불충족 · 음성 수신 중지")
                                return
                            }
                            nativePaused = false
                            audioReported = false
                            // Keep the same SID and dedup history; no new start
                            // request, no automatic reconnect or new consent.
                            signal(active.id, PageSignal.NativeResumed(2))
                            if (generation != receivingGeneration || failed) return
                            schedule(settle, 500)
                        }
                        return
                    }
                    in 1..7, 10, 11, 14 -> Unit
                    else -> return
                }
            }
            // The matching SID and protocol were checked above. A peer reason-1
            // terminal for this exact SID is authoritative even when it races our
            // START_REPLY write completion: reset() below fences that outstanding
            // write by generation, so its late callback cannot resurrect the page.
            // Requiring local acceptance here made the lease release depend on
            // callback timing and left explicit rerun blocked after a normal end.
            // Only the observed subtitle reason-1 close gets local lease release;
            // other terminal reasons and non-subtitle pages keep conservative yield.
            val peerSubtitleClosed = active.nativeSubtitle != null && reason == 1
            // A matching terminal close of a native hint is normal.
            // Keep conservative YIELDED ownership and the existing reselect gate;
            // do not treat the close as a failed display write or reopen a page.
            val peerHintClosed = active.nativeHint != null && reason == 1
            // Phone-originated standby uses the same 0x17 protocol but has no
            // NativeHintStart. Only a matched, accepted, actually written
            // standby may use normal-close evidence; no external page reclaim.
            val peerPhoneStandbyClosed = reason == 1 && accepted &&
                active.mode == PageMode.PROMPT && active.nativeSubtitle == null &&
                active.nativeHint == null && lastWritten?.key == "standby" &&
                lastOffered?.key == "standby"
            // Upstream DisplayController: reason 3 is terminal, not pause.
            // Its cause is unknown. For an accepted phone playback subtitle,
            // report the actual peer interruption separately from capture error;
            // retain yielded HUD ownership and never infer a successful display.
            val mediaPeerInterruption = reason.takeIf { it == 3 && accepted &&
                active.nativeSubtitle?.phoneOriginated == true && !active.receivesGlassesAudio }
            reset()
            if (peerSubtitleClosed) signal(active.id, PageSignal.PeerSubtitleClosed)
            else signal(active.id, PageSignal.Ended(
                if (peerHintClosed || peerPhoneStandbyClosed || mediaPeerInterruption != null) null else "안경이 현재 페이지 종료 또는 일시정지를 요청함 (사유 $reason), 표시를 양보함",
                nativeHintClosed = active.nativeHint != null && reason == 1,
                mediaPeerEndReason = mediaPeerInterruption, phoneStandbyClosed = peerPhoneStandbyClosed))
            return
        }
        // A device-originated page is admitted by our own START_REPLY write,
        // not by a second inbound type 2. Keep its bounded early audio and
        // timeout intact until that write completes. Terminal controls above
        // still retire the exact SID, even while the reply is outstanding.
        if (awaitingNativeReply || accepted) return
        if (!audioAccepted) {
            if (message.type != 2) return
            cancel(timeout)
            if (json.optInt("code") != 1) { fail("안경이 세션 시작을 거부함: ${json.optInt("code")}"); return }
            audioAccepted = true
            signal(active.id, PageSignal.AudioAccepted(if (active.mode == PageMode.NAVIGATION) 1 else 2))
            if (generation != receivingGeneration) return
            if (active.mode == PageMode.NAVIGATION) {
                signal(active.id, PageSignal.LayoutPending)
                if (generation != receivingGeneration) return
                val id = sid
                val config = JSONObject().put("font_size", 2).put("content_width", 100).put("max_lines", 5)
                    .put("position", "center").put("is_display", true).put("straight_view", "original")
                schedule(timeout, 8_000)
                send(0x13, 7, JSONObject().put("sid", id).put("force", false)
                    .put("scope", "temporary").put("config", config)) {
                    if (sid == id && it.isFailure) fail("내비게이션 레이아웃 설정 전송 실패")
                }
                return
            }
        } else {
            if (active.mode != PageMode.NAVIGATION || message.type != 8) return
            cancel(timeout)
            val config = json.optJSONObject("effective_config")
            if (json.optInt("code") != 1 || config?.optInt("font_size") != 2 || config.optInt("content_width") != 100 || config.optInt("max_lines") != 5) {
                fail("안경이 반환한 레이아웃이 글꼴 2／너비 100／5줄이 아니어서 내비게이션 그리드 전송을 중지함")
                return
            }
        }
        accepted = true
        signal(active.id, PageSignal.Settling)
        if (generation != receivingGeneration) return
        schedule(settle, 500)
    }

    private fun deliverAudio(id: Long, packet: ByteArray, number: Long, source: String) {
        if (number >= 0) {
            if (number in recentAudioSequences) return
            recentAudioSequences.addLast(number)
            if (recentAudioSequences.size > 64) recentAudioSequences.removeFirst()
        }
        if (!audioReported) {
            audioReported = true
            report("첫 안경 오디오 패킷 수신: $source, ${packet.size} 바이트")
            diagnostic("first matching audio packet source=$source bytes=${packet.size}")
        }
        onAudio(id, packet)
    }

    private fun discardEarlyAudio() {
        awaitingNativeReply = false
        earlyAudio.clear()
        earlyAudioBytes = 0
    }

    private fun flush() {
        if (!accepted || !settled || writing || failed || nativePaused || closingNativePage) return
        val id = sid ?: return
        val active = session ?: return
        // Playback gives a displaced correction one short opportunity to be
        // sent. If already stale, prefer the current words. This is not a dwell.
        val maxDeferredAgeMs = if (active.nativeSubtitle != null && !active.receivesGlassesAudio) 250L else null
        // A retained duplicate or blank must not strand a newer queued update.
        var content = pending.take(maxDeferredAgeMs) ?: return
        while (content == lastWritten || (active.nativeSubtitle != null && content.text.isBlank()) ||
            (active.nativeHint != null && content.text.isBlank() && content.answer.isNullOrBlank())) {
            content = pending.take(maxDeferredAgeMs) ?: return
        }
        writing = true
        val ownerGeneration = generation
        val experimental = active.nativeSubtitle?.segmentedPresentation == true && active.receivesGlassesAudio
        val segmented = experimental && content.captionSegment != null
        val layout = NativeCaptionLayout.choose(active.nativeSubtitle?.captions == true, segmented,
            active.nativeSubtitle?.segmentedClassicTranslation == true)
        val timeoutSeconds = if (experimental) captionTimeout.pending() else null
        if (timeoutSeconds != null) {
            // Timeout-only settings go out once per (session, value), before any content write.
            val pauseEpoch = nativePauseEpoch
            send(0x13, 10, CaptionDisplayTimeout.request(id, timeoutSeconds)) { result ->
                if (!shouldCommitNativeSync(ownerGeneration, generation, id, sid,
                        nativePaused, pauseEpoch, nativePauseEpoch, closingNativePage)) return@send
                if (result.isSuccess) captionTimeout.written(timeoutSeconds)
                diagnostic("caption display-timeout written=${result.isSuccess}; device apply unconfirmed")
                writeLayoutThenContent(active, id, content, segmented, layout, experimental, ownerGeneration)
            }
            return
        }
        writeLayoutThenContent(active, id, content, segmented, layout, experimental, ownerGeneration)
    }

    private fun writeLayoutThenContent(active: PageSession, id: String, content: PageContent, segmented: Boolean,
                                       layout: NativeCaptionLayout, experimental: Boolean, ownerGeneration: Int) {
        if (experimental && nativePresentation.needsSync(layout)) {
            val sync = nativePresentation.syncRequest(id, layout)
            val pauseEpoch = nativePauseEpoch
            send(0x13, 10, sync) { result ->
                if (!shouldCommitNativeSync(ownerGeneration, generation, id, sid,
                        nativePaused, pauseEpoch, nativePauseEpoch, closingNativePage)) return@send
                if (result.isFailure) {
                    writing = false
                    fail("다화자 표시 모드 전송 실패 · 자막 다시 시작 필요")
                    return@send
                }
                nativePresentation.syncWritten(layout)
                diagnostic("caption-presentation settings written; peer apply unconfirmed segmented=$segmented")
                writeContent(active, id, content, segmented, ownerGeneration)
            }
            return
        }
        writeContent(active, id, content, segmented, ownerGeneration)
    }

    private fun writeContent(active: PageSession, id: String, content: PageContent, segmented: Boolean, ownerGeneration: Int) {
        val text = (if (active.mode == PageMode.NAVIGATION && navigationFrameSent) "\u3000" else "") + content.text
        val payload = if (segmented) nativePresentation.segmentResult(id, content) ?: run {
                writing = false; flush(); return
            }
            else if (active.mode == PageMode.NAVIGATION) NavigationFrame.result(id, text)
            else if (active.nativeSubtitle != null) {
                // Legacy Type 5 cannot carry the stock Type 12 segment fields.
                // Preserve the channel indication without contaminating raw ASR/MT text.
                val label = content.speakerLabel?.let { "추정 $it · " }
                    ?: content.captionSegment?.let { "채널 ${it.channel} · " }.orEmpty()
                val limit = if (active.nativeSubtitle.captions) 120 else 80
                active.nativeSubtitle.displayResult(if (label.isEmpty()) text else label +
                    LiveTranslator.clip(text, limit - label.length), content.answer, content.final)
            }
            else JSONObject().put("sid", id).put("mode", 4)
                .put("status", if (active.nativeHint != null && !content.final) 0 else 1).put("content", JSONObject()
                .put("source_transcript", text).put("target_translation", content.answer.orEmpty()).put("keyword_info", JSONObject.NULL).put("label", 0))
        val revision = liveContentRevision
        // Latest-wins mailbox is already bounded. Permit one pre-write replacement,
        // then give the next selected frame a real write opportunity. Otherwise
        // continuous new hypotheses can starve playback exactly as in ambient.
        val replaceable = active.nativeSubtitle != null && !active.receivesGlassesAudio &&
            !content.final && !playbackReplacementUsed
        val superseded = AtomicBoolean(false)
        send(protocol(active), if (segmented) 12 else 5, payload, beforeWrite = {
            // A partial may have been admitted to the serial transport queue but not written.
            // Only replace it before socket I/O begins; preserve finals and actual failures.
            val stale = replaceable && revision != liveContentRevision
            if (stale) superseded.set(true)
            !stale
        }) { result ->
            if (generation != ownerGeneration || sid != id) return@send
            writing = false
            if (superseded.get()) {
                playbackReplacementUsed = true
                flush()
                return@send
            }
            if (result.isSuccess) {
                playbackReplacementUsed = false
                if (segmented) nativePresentation.segmentWritten(content)
                lastWritten = content
                if (active.mode == PageMode.NAVIGATION) navigationFrameSent = true
                signal(active.id, PageSignal.Written(content))
                if (generation == ownerGeneration && sid == id) flush()
            } else fail("표시 업데이트 실패: ${result.exceptionOrNull()?.message}")
        }
    }

    fun stop(token: Long, awaitNavigationClose: Boolean = false, requirePeerClose: Boolean = false) {
        val active = session; val id = sid
        if (active == null || active.id != token || id == null ||
            (awaitNavigationClose && (active.mode != PageMode.PROMPT || active.nativeSubtitle != null))) {
            signal(token, PageSignal.Closed(if (awaitNavigationClose || requirePeerClose)
                "기존 안경 화면 SID 종료 미확인" else null)); return
        }
        if (closingNativePage) return
        if (active.nativeSubtitle != null || awaitNavigationClose || requirePeerClose) {
            // Invalidate old asynchronous writes immediately, but keep the SID
            // for receive(). The coordinator already owns a bounded close timer.
            // Its timeout resets this executor and blocks automatic continuation.
            writeFence.invalidateSession()
            closingNativePage = true
            cancel(timeout); cancel(settle)
            discardEarlyAudio()
            pending.clear()
            audioAccepted = false; accepted = false; settled = false; writing = false
            val closingGeneration = generation
            diagnostic("native-page-close awaiting-peer")
            send(protocol(active), 3, JSONObject().put("sid", id)
                .put("reason_code", if (protocol(active) == 0x13) 10 else 2).put("text", "")) { result ->
                if (generation != closingGeneration || sid != id || !closingNativePage) return@send
                if (result.isFailure) {
                    reset()
                    signal(token, PageSignal.Closed("닫기 명령 전송 실패: ${result.exceptionOrNull()?.message}"))
                } else {
                    diagnostic("subtitle-close write-only; peer-terminal pending")
                }
            }
            return
        }
        reset()
        val closingGeneration = generation
        send(protocol(active), 3, JSONObject().put("sid", id)
            .put("reason_code", if (protocol(active) == 0x13) 10 else 2).put("text", "")) { result ->
            if (generation == closingGeneration) signal(token, PageSignal.Closed(result.exceptionOrNull()?.let { "닫기 명령 전송 실패: ${it.message}" }))
        }
    }
    private fun fail(message: String) {
        val active = session ?: return
        if (failed) return
        // The queued start/layout/content may not have reached the socket yet.
        writeFence.invalidateSession()
        failed = true; cancel(timeout); cancel(settle)
        discardEarlyAudio()
        signal(active.id, PageSignal.Failed(message))
    }
    fun reset() {
        writeFence.invalidateSession()
        cancel(timeout); cancel(settle)
        session = null; sid = null; audioAccepted = false; accepted = false; settled = false; writing = false; failed = false
        navigationFrameSent = false; pending.clear(); lastWritten = null; lastOffered = null
        playbackReplacementUsed = false
        nativePresentation = NativeCaptionPresentation()
        captionTimeout.reset()
        nativePaused = false; nativePauseEpoch = 0; closingNativePage = false
        discardEarlyAudio()
        recentAudioSequences.clear(); audioReported = false; unmatchedAudioReported = false
    }
    private fun protocol(session: PageSession) = if (session.nativeSubtitle != null || session.mode == PageMode.NAVIGATION) 0x13 else 0x17
    private fun validate(mode: PageMode, content: PageContent) {
        if (mode == PageMode.NAVIGATION) require(NavigationFrame.isGrid(content.text)) { "내비게이션 화면은 20열 × 5행을 유지해야 함" }
    }
    private fun send(protocol: Int, type: Int, json: JSONObject,
                     beforeWrite: () -> Boolean = { true }, completion: (Result<Unit>) -> Unit) {
        // Never expose content, session identity or binary payload. Successful
        // write is not physical display confirmation. Avoid logging each partial.
        val meta = "0x${protocol.toString(16)} type=$type"
        if (type != 5 && type != 12) diagnostic("tx $meta")
        val current = writeFence.ticket(content = type == 5 || (protocol == 0x13 && type in setOf(10, 12)))
        // The SPP worker evaluates this ticket immediately before its socket write.
        // A late result from an invalidated page must not change the current page.
        try { write(ProtocolCodec.display(protocol, sequence++ and 65535, type, json.toString()), { current() && beforeWrite() }) { result ->
            if (!current()) {
                if (type != 5) diagnostic("write $meta superseded")
            } else {
                diagnostic("write $meta success=${result.isSuccess}")
                completion(result)
            }
        } } catch (error: Exception) {
            if (current()) { diagnostic("write $meta failed"); completion(Result.failure(error)) }
        }
    }
}

internal object NavigationFrame {
    // A maneuver is always a complete frame. Partial ASR results must not share this path.
    fun result(sid: String, text: String) = JSONObject().put("sid", sid).put("mode", 3).put("status", 1)
        .put("content", JSONObject().put("source_transcript", text))
    fun isGrid(text: String): Boolean = text.split('\n').let { it.size == 5 && it.all { row -> row.length == 20 } }
    private fun grid(): Array<CharArray> = Array(5) { CharArray(20) { '　' } }
    private fun put(rows: Array<CharArray>, text: String, x: Int, y: Int) {
        text.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').take(20 - x).forEachIndexed { i, c ->
            rows[y][x + i] = when (c) { ' ' -> '　'; in '!'..'~' -> (c.code + 0xfee0).toChar(); else -> c }
        }
    }
    private fun text(rows: Array<CharArray>) = rows.joinToString("\n") { String(it) }
    fun status(title: String, detail: String = ""): String = grid().let {
        put(it, title, 2, 1); put(it, detail, 2, 3); text(it)
    }
    fun render(direction: String, meters: Int, roadLabel: String = ""): String {
        val left = listOf("  █    ", " █     ", "██████ ", " █   █ ", "  █  █ ")
        val arrow = when (direction) {
            "좌회전", "좌전방", "좌후방" -> left
            "우회전", "우전방", "우후방" -> left.map { it.reversed() }
            "유턴" -> listOf("  ████ ", " █   █ ", " █   █ ", "███  █ ", " █   █ ")
            "직진" -> listOf("   █   ", "  ███  ", " █████ ", "   █   ", "   █   ")
            else -> List(5) { "       " }
        }
        val rows = grid()
        arrow.forEachIndexed { i, row -> put(rows, row, 2, i) }
        put(rows, if (meters <= 0) "지금" else "${meters.coerceAtMost(9999)}m", 12, 1)
        put(rows, direction, 12, 3)
        put(rows, roadLabel.trim(), 12, 4)
        return text(rows)
    }
}

internal fun shouldCommitNativeSync(
    ownerGeneration: Int,
    currentGeneration: Int,
    requestSid: String,
    currentSid: String?,
    nativePaused: Boolean,
    requestPauseEpoch: Int,
    currentPauseEpoch: Int,
    closingNativePage: Boolean
): Boolean =
    currentGeneration == ownerGeneration &&
        currentSid == requestSid &&
        !nativePaused &&
        currentPauseEpoch == requestPauseEpoch &&
        !closingNativePage
