// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * A stock menu start (0x13 subtitle / 0x17 AI hint, type 1) can arrive before the phone holds
 * the two facts it must have before a session may start: the authenticated link is FULL, and
 * the glasses reported their microphone privacy flag (`privacyConfig.mic_switch`) for *this*
 * connection.
 *
 * The previous implementation held such a request for a fixed 1.5 s and then dropped it. That
 * window is shorter than the app's own documented read path for the microphone flag: one
 * settings snapshot waits up to 6 s on SPP and, when a partial snapshot omits the flag, up to
 * another 6 s over BLE (`GlassesDeviceSettings.readLauncherSnapshot`). On a cold connection the
 * hold therefore expired before the flag could arrive, the request was discarded without any
 * answer to the glasses, and the start only worked when the user asked again later. A reported
 * "off" microphone and an unread one were also reported to the user with the same wording.
 *
 * This queue holds the exact request (protocol, SID, source, link epoch) until both facts exist,
 * admits it exactly once, and otherwise ends in a refusal that names the fact that never came.
 * It never fabricates readiness: an unreported microphone is neither "off" nor "on", an explicit
 * off is never admitted, and no request survives its connection epoch. The hold is bounded so a
 * request can never hang indefinitely; the bound is the two-transport settings read above, not
 * an arbitrary UI delay.
 */
internal data class EarlyMenuRequest(
    val protocol: Int,
    val sid: String,
    val source: String,
    val epoch: Long,
    val receivedAt: Long,
)

/** Why a held stock menu start will not be admitted. Each reason has its own user-facing text. */
internal enum class EarlyMenuRefusal {
    /** The glasses reported the microphone privacy switch as off. */
    MIC_DISABLED,
    /** The connection ended without ever reporting the microphone flag. */
    MIC_UNREPORTED,
    /** The link never reached FULL inside the hold window. */
    LINK_NOT_READY,
    /** Another page, capture or device recording owns the glasses when the request became actionable. */
    SESSION_ACTIVE,
    /** Both facts were finally available, but the bounded start window already ended. */
    WINDOW_EXPIRED,
    /** A newer held menu start replaced this request on the same connection. */
    SUPERSEDED,
    /** A held request was explicitly cleared before admission. */
    CANCELLED,
    /** The request belongs to an earlier connection epoch. */
    STALE_EPOCH,
}

/** The facts the decision depends on. Pure values only, so the machine is testable off-device. */
internal data class EarlyMenuFacts(
    val epoch: Long,
    /** False while the service is stopping, the app left the foreground, or the link is gone. */
    val live: Boolean,
    val linkFull: Boolean,
    /** `null` means this connection has not reported the microphone flag yet. */
    val mic: Boolean?,
    /**
     * True once this connection's settings read — the one that carries the microphone flag —
     * has finished, successfully or not (A01: the surface waits for its own fact, not for the
     * whole initialization readback). After that, a missing microphone flag is a settled fact,
     * not something still in flight.
     */
    val initializationSettled: Boolean,
    /** Another feature currently owns the display/capture the new session would need. */
    val busy: Boolean,
    val now: Long,
)

internal sealed class EarlyMenuStep {
    object Idle : EarlyMenuStep()
    data class Hold(val request: EarlyMenuRequest) : EarlyMenuStep()
    data class Admit(val request: EarlyMenuRequest) : EarlyMenuStep()
    data class Refuse(val request: EarlyMenuRequest, val reason: EarlyMenuRefusal) : EarlyMenuStep()
}

internal class EarlyNativeMenuQueue(private val windowMs: Long = HOLD_WINDOW_MS) {
    companion object {
        /**
         * Longer than the settings read that carries the microphone flag: 6 s over SPP plus,
         * for a partial snapshot without the flag, 6 s over BLE, plus scheduling slack.
         */
        const val HOLD_WINDOW_MS = 15_000L
    }

    val holdWindowMs: Long get() = windowMs

    private var held: EarlyMenuRequest? = null
    private var epoch = 0L
    /** SIDs this connection already ended with a refusal, and why, so a retransmission is answered at once. */
    private val refusals = LinkedHashMap<String, EarlyMenuRefusal>()

    private fun key(request: EarlyMenuRequest) = request.epoch.toString() + "|" + request.protocol + "|" + request.sid

    private fun rememberRefusal(request: EarlyMenuRequest, reason: EarlyMenuRefusal) {
        refusals[key(request)] = reason
        while (refusals.size > 32) refusals.remove(refusals.keys.first())
    }

    private fun refuse(request: EarlyMenuRequest, reason: EarlyMenuRefusal): EarlyMenuStep {
        held = null
        rememberRefusal(request, reason)
        return EarlyMenuStep.Refuse(request, reason)
    }

    /** A new authenticated link invalidates every request held for the previous one. */
    @Synchronized fun linkChanged(epoch: Long): EarlyMenuRequest? {
        if (epoch == this.epoch) return null
        val dropped = held
        held = null
        refusals.clear()
        this.epoch = epoch
        return dropped
    }

    @Synchronized fun current(): EarlyMenuRequest? = held

    /** Check terminal history before the direct ready path bypasses the hold queue. */
    @Synchronized fun refusalFor(request: EarlyMenuRequest): EarlyMenuRefusal? = refusals[key(request)]

    /**
     * Hold this request. A retransmission of the request already held keeps the original receive
     * time, so a retry cannot extend the window; a different SID replaces the held one.
     * Remember the displaced request as terminal: a late duplicate must not reclaim the queue
     * or bypass it through the direct ready path (which checks refusalFor).
     */
    @Synchronized fun offer(request: EarlyMenuRequest): EarlyMenuStep {
        refusals[key(request)]?.let { return EarlyMenuStep.Refuse(request, it) }
        val previous = held
        if (previous != null && previous.epoch == request.epoch && previous.protocol == request.protocol &&
            previous.sid == request.sid) return EarlyMenuStep.Hold(previous)
        if (previous != null && previous.epoch == request.epoch) {
            rememberRefusal(previous, EarlyMenuRefusal.SUPERSEDED)
        }
        held = request
        return EarlyMenuStep.Hold(request)
    }

    /** Retire the held request, e.g. the peer ended its SID or another page took the glasses.
     * A delayed duplicate must not restart the cleared session through the direct ready path. */
    @Synchronized fun cancel(): EarlyMenuRequest? {
        val dropped = held
        held = null
        if (dropped != null && dropped.epoch == epoch) {
            rememberRefusal(dropped, EarlyMenuRefusal.CANCELLED)
        }
        return dropped
    }

    /**
     * Decide what the held request should become. Every terminal decision clears the queue, so a
     * second call cannot deliver the same request twice.
     */
    @Synchronized fun step(facts: EarlyMenuFacts): EarlyMenuStep {
        val request = held ?: return EarlyMenuStep.Idle
        if (request.epoch != facts.epoch) return refuse(request, EarlyMenuRefusal.STALE_EPOCH)
        if (!facts.live) return refuse(request, EarlyMenuRefusal.LINK_NOT_READY)
        if (facts.mic == false) return refuse(request, EarlyMenuRefusal.MIC_DISABLED)
        val elapsed = (facts.now - request.receivedAt).coerceAtLeast(0L)
        if (!facts.linkFull) {
            return if (elapsed < windowMs) EarlyMenuStep.Hold(request) else refuse(request, EarlyMenuRefusal.LINK_NOT_READY)
        }
        if (facts.mic == null) {
            return if (elapsed < windowMs && !facts.initializationSettled) EarlyMenuStep.Hold(request)
            else refuse(request, EarlyMenuRefusal.MIC_UNREPORTED)
        }
        if (elapsed >= windowMs) return refuse(request, EarlyMenuRefusal.WINDOW_EXPIRED)
        // Both facts are known. Another feature taking the glasses while we waited must not turn
        // into a start that fights it, and the stock flow already reports that state.
        if (facts.busy) return refuse(request, EarlyMenuRefusal.SESSION_ACTIVE)
        held = null
        return EarlyMenuStep.Admit(request)
    }

}

internal fun earlyMenuRefusalLabel(reason: EarlyMenuRefusal): String = when (reason) {
    EarlyMenuRefusal.MIC_DISABLED -> "시작 보류 · 안경 마이크가 꺼져 있음"
    EarlyMenuRefusal.MIC_UNREPORTED -> "시작 보류 · 안경 마이크 상태를 확인하지 못함"
    EarlyMenuRefusal.LINK_NOT_READY -> "시작 보류 · 안경 연결이 준비되지 않음"
    EarlyMenuRefusal.SESSION_ACTIVE -> "시작 보류 · 다른 화면·기록·AI 작업 진행 중"
    EarlyMenuRefusal.WINDOW_EXPIRED -> "시작 보류 · 요청 대기 시간 초과, 다시 시작하세요"
    EarlyMenuRefusal.SUPERSEDED -> "시작 보류 · 더 최근 시작 요청으로 대체됨"
    EarlyMenuRefusal.CANCELLED -> "시작 보류 · 이전에 종료된 시작 요청"
    EarlyMenuRefusal.STALE_EPOCH -> "시작 보류 · 이전 연결의 요청"
}

/**
 * The microphone admission message. A reported off switch and an unreported flag are different
 * device states and must not share wording, which is what made the earlier behaviour look like a
 * refusal of an unknown state rather than a boundary the user can act on.
 */
internal fun nativeMenuMicLabel(mic: Boolean?): String = when (mic) {
    true -> ""
    false -> "안경 마이크가 꺼져 있음 · 안경 개인정보 설정에서 켜세요"
    null -> "안경 마이크 허용 상태 미확인 · 설정을 읽지 못했습니다"
}
