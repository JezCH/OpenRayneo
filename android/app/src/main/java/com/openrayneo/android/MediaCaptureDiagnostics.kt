// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** One phone-internal playback capture attempt, as the capture worker counted it.
 * Content-free: no audio, text, app name, session id or raw reason text leaves the
 * phone. [firstPcmMs] is measured from the worker's first read, so `null` means the
 * attempt ended before any positive PCM arrived. */
internal data class MediaCaptureAttempt(
    val epochMs: Long,
    val samples: Long = 0,
    val dropped: Long = 0,
    val firstPcmMs: Long? = null,
    val heard: Boolean = false
) {
    /** Samples acknowledged by the capture consumer; shared automatic playback may buffer or suppress these before ASR. */
    val accepted get() = (samples - dropped).coerceAtLeast(0)
    companion object {
        fun of(state: MediaCaptionState, epochMs: Long) =
            MediaCaptureAttempt(epochMs, state.samples, state.dropped, state.firstPcmMs, state.heardNonzero)
    }
}

/** Fixed-vocabulary evidence for playback capture attempts.
 *
 * A diagnosis report can hold several attempts. Each closed attempt leaves exactly
 * one `caption-session` row carrying its own start, and every `caption` snapshot
 * describes only the attempt that is open at that moment: a value left over from an
 * earlier attempt can never read as this attempt's receipt. That is what separates
 * "capture was revoked before the first PCM", "PCM arrived but the ASR stream took
 * none of it" and "the previous attempt succeeded" in a single report.
 *
 * The `caption-session` vocabulary is `epoch` (attempt start, wall clock ms), `end`,
 * `samples`, `dropped`, `accepted`, `firstPcmMs` (-1 = no positive PCM), `heard`
 * (any non-silent PCM) and `final` (ASR finals attributed to this attempt; -1 = unknown for shared automatic playback). */
internal object MediaCaptureDiagnostics {
    /** End categories are a closed vocabulary so the report stays comparable across
     * builds. An unrecognised reason is `error`, never a success category; a new stop
     * reason must be added here to stay distinguishable. */
    private val EXPECTED_AUTOMATIC_ENDS = mapOf(
        "미디어 재생 대기" to "automatic-idle",
        "안경 자막 일시정지" to "automatic-paused",
        "안경 자막 종료" to "automatic-end",
        "자동 재생음 설정 미지원" to "automatic-unsupported"
    )
    private val ENDS = listOf(
        "재생음 PCM 대기 시간 초과 · 주변 자막 유지" to "start-timeout",
        "재생음 권한 또는 연결 종료" to "automatic-source-unavailable",
        "시스템에서 미디어 캡처를 종료했습니다" to "system-revoke",
        "15초 동안 내부 재생음 PCM을 받지 못했습니다" to "start-timeout",
        "15초 동안 내부 재생음 PCM 공급 중단" to "supply-stalled",
        "미디어 서비스 종료 확인 시간 초과" to "teardown-timeout",
        "미디어 캡처 서비스 종료" to "service-end",
        "안경 표시 또는 연결 변경으로 미디어 자막 종료" to "link-changed",
        "안경 연결 서비스 종료" to "link-service-end",
        "안경 연결 서비스가 종료되었습니다" to "link-service-end",
        "캡처 시작 요청이 취소되었거나 안경 상태가 변경되었습니다" to "start-cancelled"
    )

    /** `null` is the user's own stop; anything unknown stays `error`. */
    fun end(reason: String?, expectedAutomaticStop: Boolean = false): String {
        if (reason == null) return "user-stop"
        if (expectedAutomaticStop) EXPECTED_AUTOMATIC_ENDS[reason]?.let { return it }
        return ENDS.firstOrNull { reason.startsWith(it.first) }?.second ?: "error"
    }

    fun summary(attempt: MediaCaptureAttempt, final: Long, reason: String?, peerClosed: Boolean = false,
                peerInterrupted: Int? = null, automatic: Boolean = false, expectedAutomaticStop: Boolean = false): String =
        "epoch=${attempt.epochMs} end=${when {
            reason == null && peerInterrupted != null -> "peer-interrupted"
            peerClosed && reason == null -> "peer-closed"
            else -> end(reason, automatic && expectedAutomaticStop)
        }}" + (peerInterrupted?.let { " peerReason=$it" } ?: "") + " samples=${attempt.samples}" +
            " dropped=${attempt.dropped} accepted=${attempt.accepted}" +
            " firstPcmMs=${attempt.firstPcmMs ?: -1} heard=${attempt.heard} final=${if (automatic) -1 else final}" + if (automatic) " asrAttribution=shared" else ""

    /** Closes an attempt: its own summary row plus the state with every counter and
     * the session id cleared, so the next attempt starts from zero rather than from
     * whatever the previous one left behind. */
    fun close(state: MediaCaptionState, epochMs: Long, final: Long, reason: String?, automatic: Boolean = false, expectedAutomaticStop: Boolean = false): Pair<String, MediaCaptionState> =
        summary(MediaCaptureAttempt.of(state, epochMs), final, reason, state.peerCloseRequested, state.peerInterruptedReason, automatic, expectedAutomaticStop) to
            MediaCaptionState(phase = if (reason == null) MediaCapturePhase.IDLE else MediaCapturePhase.ERROR,
                id = null, options = state.options,
                detail = reason ?: state.peerInterruptedReason?.let { "안경에서 자막 종료 (사유 $it · 원인 미확인)" }
                    ?: if (state.peerCloseRequested) "안경 자막 종료" else "미디어 자막 종료",
                peerInterruptedReason = state.peerInterruptedReason.takeIf { reason == null })

    /** The `caption` snapshot's media fields. Without an open attempt every counter is
     * reported as zero and `mediaFinal=-1`: a closed attempt's totals live only in its
     * `caption-session` row, so a later snapshot cannot claim its receipt. */
    fun caption(state: MediaCaptionState, final: Long, automatic: Boolean = false): String {
        val open = state.id != null
        val attempt = if (open) MediaCaptureAttempt.of(state, 0L) else MediaCaptureAttempt(0L)
        return "media=${state.phase} mediaSamples=${attempt.samples} mediaDropped=${attempt.dropped}" +
            " mediaAccepted=${attempt.accepted} mediaFirstPcmMs=${attempt.firstPcmMs ?: -1}" +
            " mediaHeard=${attempt.heard} mediaFinal=${if (open && !automatic) final else -1}" + if (open && automatic) " mediaAsrAttribution=shared" else ""
    }
}
