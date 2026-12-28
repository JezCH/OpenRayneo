// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Counts what one bounded BLE presence watch actually observed, one window at a time.
 *
 * A reconnect watch registers a filtered scan and then waits for an advertisement. The
 * scan can produce nothing for several different reasons that used to look identical in a
 * report ("자동 재연결 대기"): the registration never started, the OS reported a scan
 * failure code, no matching advertisement arrived in the window, advertisements arrived but
 * were not connectable, the advertised identity did not match the remembered glasses, or the
 * system bond was gone. This ledger keeps those apart with a closed vocabulary and counts,
 * so one diagnostic export can say which one happened without storing an address, an
 * advertisement payload or any peer text.
 *
 * Nothing here is Android aware: the owner arms the ledger when a scan registration returns,
 * feeds it each callback, and closes a window when the bounded wait ends. A window that never
 * reached a decision (process restart, explicit disconnect, new watch) is still closed by
 * [begin] so its counts are not lost silently. */
internal class PresenceWatchLedger {
    /** Why a connectable advertisement was still refused, before any connection attempt.
     * A non-connectable advertisement is not a reject: [advertisement] already counts it. */
    enum class Reject { IDENTITY_MISMATCH, IDENTITY_UNCONFIRMED, BOND_NOT_CONFIRMED }

    /** One closed window: a fixed-vocabulary [summary] line plus its [outcome] so the
     * owner can decide whether it is worth a new evidence row. */
    data class Window(val outcome: String, val windows: Int, val summary: String,
                      val watch: Int = 0, val recoveryOutcome: String = outcome)

    var watch = 0
        private set
    var windows = 0
        private set
    private var armed = false
    private var armFailed = false
    private var scanFailures = 0
    private var lastScanCode = -1
    private var advertisements = 0
    private var connectable = 0
    private var nonConnectable = 0
    private var mismatch = 0
    private var unconfirmed = 0
    private var bondMissing = 0
    private var matched = 0
    private var terminated = true
    private var adsAtArm = 0
    private var scanFailuresAtArm = 0

    /** Starts a new watch streak. Returns the previous streak's window when it never
     * reached a terminal decision, so an interrupted watch is reported as such instead of
     * disappearing between export rows. */
    fun begin(): Window? {
        // Only a watch that never reached a decision is reported; a finished one was already
        // closed by its own window row and must not appear twice.
        val lost = if (terminated) null else close()
        watch++
        windows = 0
        armed = false; armFailed = false
        scanFailures = 0; lastScanCode = -1
        advertisements = 0; connectable = 0; nonConnectable = 0
        mismatch = 0; unconfirmed = 0; bondMissing = 0; matched = 0
        terminated = false
        return lost
    }

    /** One scan registration attempt. `false` means the registration threw, which is a
     * different condition from a registration that started and then failed asynchronously.
     * A thrown registration ends this wait: the owner retries as a new watch. */
    fun arm(registered: Boolean) {
        windows++
        adsAtArm = advertisements
        scanFailuresAtArm = scanFailures
        armed = registered
        armFailed = !registered
        terminated = !registered
    }

    fun advertisement(isConnectable: Boolean) {
        advertisements++
        if (isConnectable) connectable++ else nonConnectable++
    }

    fun reject(reason: Reject) {
        when (reason) {
            Reject.IDENTITY_MISMATCH -> mismatch++
            Reject.IDENTITY_UNCONFIRMED -> unconfirmed++
            // A missing system bond ends the wait: the watch never recreates one.
            Reject.BOND_NOT_CONFIRMED -> { bondMissing++; terminated = true }
        }
    }

    /** A connectable, identity-confirmed, still-bonded advertisement: the watch is done. */
    fun match() { matched++; terminated = true }

    /** The OS refused the scan. Its code is preserved verbatim; the code is the only
     * reliable way to tell "too many scans" from an adapter or service problem. */
    fun scanFailed(code: Int) {
        scanFailures++
        lastScanCode = code
        terminated = true
    }

    /** Closes the window that is open now, or `null` when this streak never armed. */
    fun close(): Window? {
        if (windows == 0) return null
        // Diagnostic counters remain cumulative; recovery must use only this registration.
        val recoveryOutcome = when {
            scanFailures > scanFailuresAtArm -> "scan-failed"
            armFailed -> "registration-failed"
            advertisements == adsAtArm -> "no-advertisement"
            else -> "observed"
        }
        return Window(outcome(), windows, line(), watch, recoveryOutcome)
    }

    /** Priority is fixed so the same window always reads the same way. A match ends the
     * streak; an OS scan failure outranks a fact about the advertisements themselves; a
     * window with no advertisement at all is not evidence about identity or bonding. */
    private fun outcome(): String = when {
        matched > 0 -> "matched"
        scanFailures > 0 -> "scan-failed"
        armFailed -> "registration-failed"
        advertisements == 0 -> "no-advertisement"
        connectable == 0 -> "not-connectable-only"
        mismatch > 0 -> "identity-mismatch"
        unconfirmed > 0 -> "identity-unconfirmed"
        bondMissing > 0 -> "bond-not-confirmed"
        else -> "no-match"
    }

    private fun line() = "watch=$watch windows=$windows registered=${armed && !armFailed}" +
        " ads=$advertisements connectable=$connectable non-connectable=$nonConnectable" +
        " mismatch=$mismatch unconfirmed=$unconfirmed bond-missing=$bondMissing" +
        " matched=$matched scan-failed=$scanFailures code=$lastScanCode outcome=${outcome()}"

    companion object {
        /** Outcomes that must be reported even when they repeat: they are terminal for the
         * streak, so a second one is a separate event rather than noise. */
        private val ALWAYS = setOf("matched", "scan-failed", "registration-failed")

        /** The same silent outcome repeats every window while the glasses stay away. One
         * row per this many windows keeps proof that the watch is still being re-armed
         * without filling the bounded diagnostic timeline. */
        const val PULSE_EVERY = 20

        fun reportable(window: Window, lastReportedOutcome: String?): Boolean =
            window.outcome in ALWAYS || window.outcome != lastReportedOutcome || window.windows % PULSE_EVERY == 0
    }
}

/** A silent filtered scan does not establish absence. Give the Android stack one
 * bounded passive connection opportunity after two unobserved windows. A short
 * reconnect cannot replenish this budget; only a stable link or explicit reset can.
 * Identity/non-connectable rejections are not scan silence. A long run of
 * completed silent registrations may admit a slower bounded direct probe,
 * without replenishing the passive budget or adding another timer. */
internal class RecoveryScanFallback {
    private var silent = 0
    private var used = false
    private var completeSilent = 0
    private var lastWatch = -1
    private var lastWindow = -1
    val eligible: Boolean get() = !used && silent >= 2
    val blindDirectEligible: Boolean get() = used && completeSilent >= BLIND_DIRECT_WINDOWS
    fun observe(window: PresenceWatchLedger.Window?, completeWindow: Boolean = false) {
        // A later connection failure can report the same cumulative window again.
        // Do not count it as a second independent missed scan registration.
        if (window == null || window.watch < lastWatch || (window.watch == lastWatch && window.windows <= lastWindow)) return
        lastWatch = window.watch
        lastWindow = window.windows
        silent = if (window.recoveryOutcome in setOf("no-advertisement", "scan-failed", "registration-failed")) (silent + 1).coerceAtMost(2) else 0
        // Only completed registered windows count toward the slow probe.
        // A positive callback or OS scan failure breaks that premise.
        if (window.recoveryOutcome != "no-advertisement") completeSilent = 0
        else if (completeWindow) completeSilent = (completeSilent + 1).coerceAtMost(BLIND_DIRECT_WINDOWS)
    }
    fun claim(): Boolean {
        if (!eligible) return false
        used = true
        silent = 0
        completeSilent = 0
        return true
    }
    fun claimBlindDirect(): Boolean {
        if (!blindDirectEligible) return false
        completeSilent = 0
        silent = 0
        return true
    }
    fun connectionAttempt() { completeSilent = 0 }
    /** A real foreground return is a new recovery opportunity, not a scan
     * callback. Reopen only an exhausted budget backed by new silent windows. */
    fun rearmOnForeground(): Boolean {
        if (!used || silent < 2) return false
        used = false
        return true
    }
    /** Spend the existing foreground re-open budget once, on the direct
     * path. A failed attempt must not leave a second passive probe eligible. */
    fun claimForegroundDirect(): Boolean = rearmOnForeground() && claim()

    /** Positive evidence in an open scan is not a completed recovery window.
     * Clear the silence premise without consuming its watch/window identity. */
    fun observedDuringWatch() { silent = 0; completeSilent = 0 }
    fun connected() { silent = 0; completeSilent = 0 }
    fun lost(stableMs: Long) { if (stableMs >= 120_000L) reset() else connected() }
    fun reset() { silent = 0; used = false; completeSilent = 0 }
    companion object {
        // Existing registration duration is 60s: at most one extra direct
        // attempt per ten completed silent minutes, not a tight retry loop.
        const val BLIND_DIRECT_WINDOWS = 10
    }
}
