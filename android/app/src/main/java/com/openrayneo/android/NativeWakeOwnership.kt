// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * What this app decided about one glasses wake, and whether it still owns it.
 *
 * The peer owns the physical audio session. Until now the only local state was
 * `nativeActive` + `wakeId` on [GlassesVoiceTransport], so a gate that refused a wake
 * (its own recorder busy, captions, prompter, an occupied page, an incomplete link, a
 * record still flushing) returned without changing anything: the local claim stayed set,
 * and every later feature that requires `!nativeActive` stayed blocked until the firmware
 * sent a type-8 exit that it may never send (05 · 2026-12-05 v2014 device log (C)).
 *
 * Every wake now gets a generation and ends in exactly one closed outcome from a fixed
 * vocabulary, so the app can (a) drop only the claim it never used, without sending a
 * byte, and (b) refuse to start a capture or hand a stale wake to the conversation
 * pipeline ([capture] is checked at the moment capture starts).
 *
 *  - [Outcome.ACCEPTED]  capture started while this wake was still current
 *  - [Outcome.REJECTED]  a gate refused it; no capture will start for it
 *  - [Outcome.EXPIRED]   it waited behind a blocker past its own deadline
 *  - [Outcome.PEER_EXIT] the device ended the turn (type 8) or the link changed
 *  - [Outcome.SUPERSEDED] a newer wake arrived before this one started capture
 *
 * A wake that is still capturing is never closed by a late gate or by time: only the
 * device's exit, a link change, or the capture's own end settles it. This class holds no
 * text, address, or protocol bytes; [line] is content-free evidence for the diagnostic
 * timeline.
 */
internal class NativeWakeOwnership(
    private val startLimitMs: Long = DEFAULT_START_LIMIT_MS,
    private val deferLimitMs: Long = DEFAULT_DEFER_LIMIT_MS,
) {
    enum class Phase { NONE, WAITING, DEFERRED, CAPTURING, CLOSED }
    enum class Outcome { ACCEPTED, REJECTED, EXPIRED, PEER_EXIT, SUPERSEDED }

    private var generation = 0L
    private var id: String? = null
    private var phase = Phase.NONE
    private var outcome: Outcome? = null
    private var reason: String? = null
    private var openedAt = 0L
    private var deadline = 0L

    /** A real wake (type 1) or a correlated next turn (type 11). A newer wake supersedes
     * one that never started capture; it never interrupts a running capture. */
    @Synchronized fun arrive(wake: String, now: Long): Long {
        if (wake == id && phase != Phase.CLOSED) return generation
        if (phase == Phase.WAITING || phase == Phase.DEFERRED) close(Outcome.SUPERSEDED, "newer-wake")
        generation++
        id = wake
        phase = Phase.WAITING
        outcome = null
        reason = null
        openedAt = now
        deadline = now + startLimitMs
        return generation
    }

    /** Wait behind a blocker this app controls (a record flush, a page handoff) for a bounded time. *
     * Returns false when there is no open wake of that id to defer. */
    @Synchronized fun defer(wake: String?, reason: String, now: Long, until: Long = now + deferLimitMs): Boolean {
        if (wake == null || wake != id) return false
        if (phase != Phase.WAITING && phase != Phase.DEFERRED) return false
        if (now >= deadline || until <= now) return false
        phase = Phase.DEFERRED
        this.reason = reason
        deadline = until
        return true
    }

    /** Start the asynchronous local record preparation, without extending a
     * handoff deadline or turning a late callback into a fresh wake. */
    @Synchronized fun beginOpening(wake: String?, now: Long): Boolean {
        if (!open(wake, now)) return false
        if (phase == Phase.WAITING) {
            phase = Phase.DEFERRED
            deadline = now + deferLimitMs
        }
        reason = "capture-opening"
        return true
    }

    /** A gate refused this wake: nothing will capture it. Returns true when the caller
     * should drop the local claim now instead of holding the session. */
    @Synchronized fun reject(wake: String?, reason: String, now: Long): Boolean {
        if (wake == null || wake != id) return false
        if (phase != Phase.WAITING && phase != Phase.DEFERRED) return false
        close(Outcome.REJECTED, reason)
        deadline = now
        return true
    }

    /** The device ended the turn, or the link changed. Returns true when this wake never
     * started capture, so the caller has a local claim left to drop. */
    @Synchronized fun peerExit(reason: String = "peer-type-8"): Boolean {
        if (phase == Phase.NONE || phase == Phase.CLOSED) return false
        val unowned = phase != Phase.CAPTURING
        close(if (unowned) Outcome.PEER_EXIT else Outcome.ACCEPTED, reason)
        return unowned
    }

    /** A new link cannot inherit an old wake's claim. */
    @Synchronized fun linkChanged(): Boolean {
        if (phase == Phase.NONE || phase == Phase.CLOSED) return false
        val unowned = phase != Phase.CAPTURING
        close(if (unowned) Outcome.PEER_EXIT else Outcome.ACCEPTED, "link-changed")
        return unowned
    }

    /** A wake that waited past its own deadline is released. Capturing wakes are never
     * expired here: the recognition and page deadlines own that decision. */
    @Synchronized fun expire(now: Long): String? {
        if (phase != Phase.WAITING && phase != Phase.DEFERRED) return null
        if (now < deadline) return null
        val released = id
        close(Outcome.EXPIRED, if (phase == Phase.DEFERRED) "waited-too-long" else "never-started")
        return released
    }

    /** Capture is starting now. Returns false when this wake is already closed or a
     * different wake holds the current generation, so a delayed start cannot capture
     * another turn's request. The caller has already verified the transport still holds
     * `wake`; an id this ledger has not seen yet (first wake after a service restart) is
     * adopted instead of blocked. */
    @Synchronized fun capture(wake: String?, now: Long): Boolean {
        val wanted = wake ?: return false
        if (wanted != id) {
            if (phase == Phase.WAITING || phase == Phase.DEFERRED || phase == Phase.CAPTURING) return false
            arrive(wanted, now)
        }
        return when (phase) {
            Phase.CLOSED -> false
            Phase.CAPTURING -> true
            Phase.WAITING, Phase.DEFERRED -> {
                if (now >= deadline) return false
                phase = Phase.CAPTURING
                outcome = Outcome.ACCEPTED
                reason = null
                deadline = now + startLimitMs
                true
            }
            Phase.NONE -> false
        }
    }

    /** The wake waiting behind an app-controlled blocker, while it is still within its deadline. */
    @Synchronized fun deferred(now: Long): String? {
        if (phase != Phase.DEFERRED || now >= deadline) return null
        return id
    }

    /** Only a local page close or record drain may use the generic resume
     * path. In-flight record opening and dedicated handoff continuations
     * own their own completion; a stopped callback must not replay them. */
    @Synchronized fun deferredForLocalDrain(now: Long): String? {
        if (reason != "page-in-use" && reason != "record-saving") return null
        return deferred(now)
    }

    /** Why that wake is waiting, so the flow that owns the blocker can be the one to resume it. */
    @Synchronized fun deferredReason(now: Long): String? {
        if (phase != Phase.DEFERRED || now >= deadline) return null
        return reason
    }

    /** Still a wake this app may start capture for. */
    @Synchronized fun open(wake: String?, now: Long): Boolean {
        if (wake == null || wake != id) return false
        if (phase != Phase.WAITING && phase != Phase.DEFERRED) return false
        return now < deadline
    }

    @Synchronized fun owns(wake: String?): Boolean = wake != null && wake == id && phase == Phase.CAPTURING

    @Synchronized fun current(): String? = if (phase == Phase.NONE || phase == Phase.CLOSED) null else id

    @Synchronized fun generationValue(): Long = generation

    /** One fixed-vocabulary line for the diagnostic timeline. */
    @Synchronized fun line(now: Long): String {
        val state = when (phase) {
            Phase.NONE -> "none"
            Phase.WAITING -> "waiting"
            Phase.DEFERRED -> "deferred"
            Phase.CAPTURING -> "capturing"
            Phase.CLOSED -> "closed"
        }
        val age = if (phase == Phase.NONE) 0L else (now - openedAt).coerceAtLeast(0L)
        val left = if (phase == Phase.WAITING || phase == Phase.DEFERRED) (deadline - now).coerceAtLeast(0L) else 0L
        return "wake=$generation state=$state outcome=${outcome?.name?.lowercase()?.replace('_', '-') ?: "none"}" +
            " reason=${reason ?: "none"} age=${age}ms" +
            if (phase == Phase.WAITING || phase == Phase.DEFERRED) " left=${left}ms" else ""
    }

    private fun close(result: Outcome, why: String) {
        phase = Phase.CLOSED
        outcome = result
        reason = why
    }

    companion object {
        const val DEFAULT_START_LIMIT_MS = 2_000L
        const val DEFAULT_DEFER_LIMIT_MS = 8_000L
    }
}
