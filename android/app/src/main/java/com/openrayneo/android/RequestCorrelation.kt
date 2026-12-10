// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * A05 (05. 결함 및 기술적 한계): reply attribution for requests that carry no wire identifier.
 *
 * The JSON device commands (0x0f, 0x0e, 0x09) travel in a four-field TransportMessage
 * (`version`, `type`, `json`, `binary`) with no request id, and the stock 16-bit frame
 * sequence of an inbound business reply is not documented to repeat the request's. So a
 * waiter can only tell replies apart by protocol and body, and [GlassesRequests] used to
 * accept any matching reply for whichever request was pending at that moment.
 *
 * Two attempts of the same request are therefore indistinguishable after the first one
 * timed out: its reply can still arrive while the second attempt waits, and the older
 * value would be returned as the newer attempt's answer. In this app that is not
 * cosmetic — A04's bounded recorder re-reads and A01's settings fact are exactly the
 * reads that follow a timeout, and a stale snapshot can confirm a setting write or open
 * the recorder gate with a value the glasses no longer report.
 *
 * This class keeps that bookkeeping for one authenticated connection. It invents no wire
 * correlation and sends nothing; it only refuses to attribute a reply it cannot prove:
 *  - one dispatched request expects at most one reply, so an attempt that timed out after
 *    its frame was dispatched stays "unanswered" for a bounded lease,
 *  - while an unanswered attempt of the same request exists, a single matching reply may
 *    belong to either attempt: it is held, not used,
 *  - with N live earlier debts, N + 1 agreeing replies are required for confirmation;
 *    differing values leave the attempt unconfirmed,
 *  - after the lease a reply is not exceeded by the documented request window any more,
 *    so the entry expires and a genuinely lost reply cannot block later reads forever.
 *
 * Residual: the bounded lease and one reply per request are host assumptions, not
 * firmware guarantees; duplicates and replies beyond the lease remain ambiguous.
 */
internal class RequestCorrelation(private val leaseMs: Long = LEASE_MS) {

    /** Launcher type 18 multiplexes different commands; their type 19
     * replies echo cmd. Only attempts with the same matcher can be ambiguous. */
    data class Key(val protocol: Int, val type: Int, val command: String? = null)

    enum class Decision {
        /** No unanswered attempt of this request: the reply belongs to the waiting attempt. */
        CURRENT,

        /** An earlier attempt is still unanswered: hold this value and keep waiting. */
        HELD,

        /** All potentially earlier attempts are accounted for and every held value agrees. */
        CONFIRMED,

        /** All expected replies arrived, but their values differ: no reply can be attributed. */
        CONFLICTED
    }

    private class RequestClass {
        /** Expiry deadline of each dispatched attempt that has not been answered yet. */
        val unanswered = ArrayDeque<Long>()
        /** Value of the first reply that could not be attributed to the waiting attempt. */
        var held: String? = null
        var conflicting = false
        fun resetHeld() { held = null; conflicting = false }
    }

    private val classes = HashMap<Key, RequestClass>()

    /** A new attempt of [key] starts waiting; it does not inherit a previous attempt's held value. */
    fun begin(key: Key) {
        classes.getOrPut(key) { RequestClass() }.resetHeld()
    }

    /**
     * The attempt of [key] was dispatched but its window closed without an attributable reply. Its reply may
     * still arrive, so the request stays unanswered until [now] + lease.
     */
    fun unanswered(key: Key, now: Long, sawReply: Boolean = false) {
        val state = classes.getOrPut(key) { RequestClass() }
        val expired = state.unanswered.removeAll { it <= now }
        // A partial reply may be old or current. If an old lease elapsed,
        // that reply might have belonged to the expired attempt instead.
        // Retain every still possible debt in that case; otherwise account
        // for one response by replacing the earliest deadline with the current one.
        if (sawReply && !expired && state.unanswered.isNotEmpty()) state.unanswered.removeFirst()
        state.resetHeld()
        state.unanswered.addLast(now + leaseMs)
    }

    /** The waiting attempt of [key] got its answer; nothing of this class is held afterwards. */
    fun accepted(key: Key) {
        classes[key]?.resetHeld()
    }

    /** A reply of [key] with the given comparable value arrived at [now]. */
    fun onReply(key: Key, now: Long, value: String): Decision {
        val state = classes.getOrPut(key) { RequestClass() }
        // Do not shrink an in-progress ambiguous reply group merely because
        // one earlier lease expired. The already-held value could be from
        // that very attempt. Only when ALL older deadlines have expired may
        // a newly arriving reply be attributed directly under the lease policy.
        if (state.held == null || state.unanswered.all { it <= now })
            state.unanswered.removeAll { it <= now }
        if (state.unanswered.isNotEmpty()) {
            val held = state.held
            if (held == null) {
                state.held = value
                return Decision.HELD
            }
            // N older attempts can account for N old replies. Only the
            // additional reply after every live debt is accounted for can confirm.
            if (held != value) state.conflicting = true
            state.unanswered.removeFirst()
            if (state.unanswered.isNotEmpty()) return Decision.HELD
            val decision = if (state.conflicting) Decision.CONFLICTED else Decision.CONFIRMED
            state.resetHeld()
            return decision
        }
        state.resetHeld()
        return Decision.CURRENT
    }

    /** Number of dispatched attempts whose reply has not been attributed yet. Test and diagnostic only. */
    fun unansweredCount(key: Key, now: Long): Int {
        val state = classes[key] ?: return 0
        // Test/diagnostic reads must not mutate an active attribution group.
        return if (state.held == null || state.unanswered.all { it <= now })
            state.unanswered.count { it > now } else state.unanswered.size
    }

    /** A new connection has no unanswered attempt of the previous one. */
    fun clear() { classes.clear() }

    companion object {
        /** One more request window: the reply window waiters already allow, so no later reply is expected. */
        const val LEASE_MS = 6_000L
    }
}
