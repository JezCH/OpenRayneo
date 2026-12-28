// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android
import org.junit.Test
import org.junit.Assert.*

/** W-S04: one reconnect wait must say why it did not connect. These tests fix the
 * vocabulary, the counts and the reporting rule, not a device behaviour. */
class PresenceWatchLedgerTest {
    private fun ledger() = PresenceWatchLedger()

    private fun closed(ledger: PresenceWatchLedger): PresenceWatchLedger.Window {
        val window = ledger.close()
        assertNotNull("a closed window must be reported", window)
        return window!!
    }

    @Test fun silentRegisteredWindowSaysNothingAboutThePeer() {
        // The scan was registered and simply saw no matching advertisement. This is the
        // row that used to be missing, so "자동 재연결 대기" could hide a dead scan.
        val ledger = ledger()
        assertNull(ledger.begin())
        ledger.arm(true)
        val window = closed(ledger)
        assertEquals("no-advertisement", window.outcome)
        assertEquals(1, window.windows)
        assertTrue(window.summary, window.summary.contains("registered=true ads=0 connectable=0 non-connectable=0"))
        assertTrue(window.summary, window.summary.contains("code=-1 outcome=no-advertisement"))
    }

    @Test fun registrationThatThrewIsSeparateFromAScanThatFailedLater() {
        // Both leave the glasses unconnected, and only these two fields tell them apart.
        val threw = ledger()
        threw.begin()
        threw.arm(false)
        val refused = closed(threw)
        assertEquals("registration-failed", refused.outcome)
        assertTrue(refused.summary, refused.summary.contains("registered=false"))

        val failedLater = ledger()
        failedLater.begin()
        failedLater.arm(true)
        failedLater.scanFailed(3)
        val code = closed(failedLater)
        assertEquals("scan-failed", code.outcome)
        assertTrue(code.summary, code.summary.contains("registered=true"))
        assertTrue(code.summary, code.summary.contains("scan-failed=1 code=3"))
    }

    @Test fun rejectsAreCountedPerReason() {
        val ledger = ledger()
        ledger.begin()
        ledger.arm(true)
        repeat(3) { ledger.advertisement(false) }
        ledger.advertisement(true); ledger.reject(PresenceWatchLedger.Reject.IDENTITY_MISMATCH)
        ledger.advertisement(true); ledger.reject(PresenceWatchLedger.Reject.IDENTITY_UNCONFIRMED)
        val window = closed(ledger)
        assertEquals("identity-mismatch", window.outcome)
        assertTrue(window.summary, window.summary.contains("ads=5 connectable=2 non-connectable=3"))
        assertTrue(window.summary, window.summary.contains("mismatch=1 unconfirmed=1 bond-missing=0"))
    }

    @Test fun aMissingSystemBondIsItsOwnOutcome() {
        // A connectable, identity-confirmed advertisement whose system bond is gone: the
        // watch must never recreate the bond, and the report must say that is why.
        val ledger = ledger()
        ledger.begin()
        ledger.arm(true)
        ledger.advertisement(true)
        ledger.reject(PresenceWatchLedger.Reject.BOND_NOT_CONFIRMED)
        val window = closed(ledger)
        assertEquals("bond-not-confirmed", window.outcome)
        assertTrue(window.summary, window.summary.contains("bond-missing=1"))
    }

    @Test fun outcomePriorityIsFixed() {
        // Same counts, different decisive fact: an OS scan failure outranks what the
        // advertisements looked like, and a non-connectable-only window says nothing
        // about identity or bonding.
        val nonConnectable = ledger().apply { begin(); arm(true); repeat(4) { advertisement(false) } }
        assertEquals("not-connectable-only", closed(nonConnectable).outcome)

        val mixed = ledger().apply {
            begin(); arm(true)
            repeat(4) { advertisement(false) }
            advertisement(true); reject(PresenceWatchLedger.Reject.IDENTITY_MISMATCH)
            scanFailed(2)
        }
        assertEquals("scan-failed", closed(mixed).outcome)

        val matched = ledger().apply { begin(); arm(true); advertisement(true); match() }
        assertEquals("matched", closed(matched).outcome)
    }

    @Test fun countsAccumulateOverTheWindowsOfOneWatch() {
        // Re-registering continues the same watch, so the row a person reads covers the
        // whole wait so far instead of restarting at zero every minute.
        val ledger = ledger()
        ledger.begin()
        ledger.arm(true)
        ledger.advertisement(false)
        assertEquals(1, closed(ledger).windows)
        ledger.arm(true)
        ledger.advertisement(true)
        ledger.reject(PresenceWatchLedger.Reject.IDENTITY_UNCONFIRMED)
        val second = closed(ledger)
        assertEquals(2, second.windows)
        assertTrue(second.summary, second.summary.contains("ads=2 connectable=1 non-connectable=1"))
        assertTrue(second.summary, second.summary.contains("unconfirmed=1"))
    }

    @Test fun anInterruptedWatchIsReportedOnceInsteadOfVanishing() {
        // A process restart or an explicit disconnect closes nothing, so the next watch
        // has to carry the previous one out rather than let it disappear.
        val ledger = ledger()
        ledger.begin()
        ledger.arm(true)
        ledger.advertisement(false)
        val lost = ledger.begin()
        assertNotNull("an interrupted watch must be reported", lost)
        assertTrue(lost!!.summary, lost.summary.contains("watch=1 windows=1"))
        assertEquals(2, ledger.watch)
        // A finished watch was already reported by its own window row.
        ledger.arm(true); ledger.match()
        assertEquals("matched", closed(ledger).outcome)
        assertNull(ledger.begin())
    }

    @Test fun eachWatchCountsFromZeroAndNeverArmedReportsNothing() {
        val ledger = ledger()
        assertNull(ledger.close())
        ledger.begin()
        assertNull(ledger.close())
        ledger.arm(true)
        ledger.advertisement(true)
        ledger.match()
        closed(ledger)
        ledger.begin()
        assertEquals(2, ledger.watch)
        assertEquals(0, ledger.windows)
        assertNull(ledger.close())
    }

    @Test fun windowLineHasOnlyTheFixedVocabulary() {
        val ledger = ledger()
        ledger.begin()
        ledger.arm(true)
        ledger.advertisement(false)
        val line = closed(ledger).summary
        val keys = Regex("([a-z-]+)=").findAll(line).map { it.groupValues[1] }.toList()
        assertEquals(listOf("watch", "windows", "registered", "ads", "connectable", "non-connectable",
            "mismatch", "unconfirmed", "bond-missing", "matched", "scan-failed", "code", "outcome"), keys)
        // No address, payload or peer text can appear in this row.
        assertFalse(line, line.contains(":"))
        assertTrue(line, line.matches(Regex("[a-z0-9-= ]+")))
    }

    @Test fun repeatedSilentWindowsStayQuietButChangedOnesAreReported() {
        fun row(outcome: String, windows: Int) = PresenceWatchLedger.Window(outcome, windows, "")
        assertTrue(PresenceWatchLedger.reportable(row("no-advertisement", 1), null))
        assertFalse(PresenceWatchLedger.reportable(row("no-advertisement", 2), "no-advertisement"))
        // A liveness pulse keeps proving the watch is still being re-armed.
        assertTrue(PresenceWatchLedger.reportable(row("no-advertisement", PresenceWatchLedger.PULSE_EVERY), "no-advertisement"))
        assertTrue(PresenceWatchLedger.reportable(row("identity-mismatch", 3), "no-advertisement"))
        // Terminal outcomes are events, not repeats.
        for (outcome in listOf("matched", "scan-failed", "registration-failed")) {
            assertTrue(outcome, PresenceWatchLedger.reportable(row(outcome, 1), outcome))
        }
    }

    // RecoveryScanFallback decides when one exhausted passive-connection budget may be
    // reopened. A foreground return is a new opportunity, not a scan callback, so it may
    // reopen only an already-used budget that is backed by fresh silent windows.
    private fun silent(watch: Int, windows: Int = 1) =
        PresenceWatchLedger.Window(outcome = "no-advertisement", windows = windows, summary = "",
            watch = watch, recoveryOutcome = "no-advertisement")

    private fun observed(watch: Int) =
        PresenceWatchLedger.Window(outcome = "no-match", windows = 1, summary = "",
            watch = watch, recoveryOutcome = "observed")

    private fun exhausted(): RecoveryScanFallback {
        val fallback = RecoveryScanFallback()
        fallback.observe(silent(1)); fallback.observe(silent(2))
        assertTrue("two silent windows must admit the single budget", fallback.eligible)
        assertTrue("claim must take the budget", fallback.claim())
        return fallback
    }

    @Test fun budgetNeedsTwoSilentWindowsAndIsGrantedOnce() {
        val fallback = RecoveryScanFallback()
        assertFalse("no evidence is not eligible", fallback.eligible)
        fallback.observe(silent(1))
        assertFalse("one silent window is not enough", fallback.eligible)
        fallback.observe(silent(2))
        assertTrue("two silent windows admit the budget", fallback.eligible)
        assertTrue(fallback.claim())
        assertFalse("the budget is single use", fallback.eligible || fallback.claim())
        // A cumulative repeat of the same window is one missed registration, not two.
        fallback.observe(silent(2, windows = 2))
        fallback.observe(silent(2, windows = 2))
        assertFalse("a repeated cumulative window is not new silence", fallback.eligible)
    }

    @Test fun foregroundReopensOnlyAnExhaustedBudgetWithNewSilence() {
        val neverUsed = RecoveryScanFallback()
        neverUsed.observe(silent(1)); neverUsed.observe(silent(2))
        assertFalse("an unused budget is not a re-arm", neverUsed.rearmOnForeground())

        val fallback = exhausted()
        assertFalse("foreground alone is not new silence", fallback.rearmOnForeground())
        fallback.observe(silent(3))
        assertFalse("one new silent window reopens nothing", fallback.rearmOnForeground())
        fallback.observe(silent(4))
        assertTrue("two new silent windows reopen the budget once", fallback.rearmOnForeground())
        assertFalse("the same evidence cannot reopen it again", fallback.rearmOnForeground())
        assertTrue("the reopened budget admits exactly one attempt", fallback.claim())
        assertFalse("the reopened and spent budget is not eligible", fallback.eligible)
        assertFalse("a spent budget is not reopened by silence alone", fallback.rearmOnForeground())
        fallback.observe(silent(5)); fallback.observe(silent(6))
        assertFalse("silence alone never re-admits a spent budget", fallback.claim())
        // One passive attempt per foreground opportunity: the next one needs its own return.
        assertTrue("only a further foreground return reopens it", fallback.rearmOnForeground())
        assertTrue("the second reopen admits one attempt", fallback.claim())
    }

    @Test fun foregroundDirectUsesOnlyTheReopenedBudget() {
        val unused = RecoveryScanFallback()
        unused.observe(silent(1)); unused.observe(silent(2))
        assertFalse(unused.claimForegroundDirect())
        assertTrue(unused.eligible)

        val spent = exhausted()
        assertFalse(spent.claimForegroundDirect())
        spent.observe(silent(3), completeWindow = true)
        assertFalse(spent.claimForegroundDirect())
        spent.observe(silent(4), completeWindow = true)
        assertTrue(spent.claimForegroundDirect())
        assertFalse(spent.eligible)
        assertFalse(spent.claim())
        assertFalse(spent.claimForegroundDirect())
        assertFalse(spent.blindDirectEligible)
        spent.observe(silent(5), completeWindow = true)
        spent.observedDuringWatch()
        spent.observe(silent(6), completeWindow = true)
        assertFalse(spent.claimForegroundDirect())
        spent.observe(silent(7), completeWindow = true)
        assertTrue(spent.claimForegroundDirect())
        assertFalse(spent.claim())
    }

    @Test fun anObservedAdvertisementBreaksTheSilencePremise() {
        val fallback = exhausted()
        fallback.observe(silent(3))
        fallback.observedDuringWatch()
        fallback.observe(silent(4))
        assertFalse("an observation is not silence", fallback.rearmOnForeground())

        val seen = exhausted()
        seen.observe(observed(3))
        seen.observe(silent(4))
        assertFalse("a window with advertisements is not a silent window", seen.rearmOnForeground())
    }

    @Test fun scanAndRegistrationFailuresCountAsSilence() {
        for (outcome in listOf("scan-failed", "registration-failed")) {
            val fallback = exhausted()
            fallback.observe(PresenceWatchLedger.Window(outcome, 1, "", 3, outcome))
            fallback.observe(PresenceWatchLedger.Window(outcome, 1, "", 4, outcome))
            assertTrue(outcome, fallback.rearmOnForeground())
        }
    }

    @Test fun stableLinkAndOlderWindowsDoNotReopenTheBudget() {
        val fallback = exhausted()
        // A window older than the one already counted cannot replenish the premise.
        fallback.observe(silent(2, windows = 1))
        fallback.observe(silent(1))
        assertFalse("an out-of-order window is not new silence", fallback.rearmOnForeground())
        fallback.reset()
        assertFalse("reset drops the reopening right", fallback.rearmOnForeground())
        fallback.observe(silent(7)); fallback.observe(silent(8))
        assertTrue("a reset budget still admits one silent-backed attempt", fallback.claim())
        // A short-lived link is not a reset; a stable one is.
        val shortLived = exhausted()
        shortLived.lost(5_000L)
        assertFalse("a short connection is not a reset", shortLived.rearmOnForeground())
        val stable = exhausted()
        stable.lost(120_000L)
        assertFalse("a stable link clears the exhausted budget", stable.rearmOnForeground())
    }

    // The blind direct probe is the slow escape from a callback-blind filtered
    // scan: only after the passive budget is spent and ten further complete
    // silent registrations elapsed, and again only after ten more.
    @Test fun blindDirectNeedsTenCompleteSilentWindowsAfterPassiveBudgetSpent() {
        val fallback = exhausted()
        for (watch in 3..11) fallback.observe(silent(watch), completeWindow = true)
        assertFalse("nine complete silent windows are not enough", fallback.blindDirectEligible)
        assertFalse(fallback.claimBlindDirect())
        fallback.observe(silent(12), completeWindow = true)
        assertTrue("ten complete silent windows admit one direct probe", fallback.blindDirectEligible)
        assertTrue(fallback.claimBlindDirect())
        assertFalse("the probe is single use per silent run", fallback.claimBlindDirect())
        for (watch in 13..21) fallback.observe(silent(watch), completeWindow = true)
        assertFalse("the next probe needs its own ten windows", fallback.blindDirectEligible)
        fallback.observe(silent(22), completeWindow = true)
        assertTrue("a further silent run admits the slow cadence again", fallback.blindDirectEligible)

        // An unspent passive budget is spent first; silence alone never
        // promotes it to a direct probe.
        val unused = RecoveryScanFallback()
        for (watch in 1..10) unused.observe(silent(watch), completeWindow = true)
        assertTrue(unused.eligible)
        assertFalse("blind direct requires the passive budget spent", unused.blindDirectEligible)
        assertFalse(unused.claimBlindDirect())
    }

    @Test fun incompleteDuplicateAndNonSilentWindowsDoNotCountTowardBlindDirect() {
        val partial = exhausted()
        for (watch in 3..12) partial.observe(silent(watch))
        assertFalse("incomplete windows are not completed registrations", partial.blindDirectEligible)

        val duplicate = exhausted()
        for (watch in 3..11) duplicate.observe(silent(watch), completeWindow = true)
        repeat(5) { duplicate.observe(silent(11), completeWindow = true) }
        assertFalse("a repeated cumulative window is not new silence", duplicate.blindDirectEligible)
        duplicate.observe(silent(12), completeWindow = true)
        assertTrue(duplicate.blindDirectEligible)

        // Positive evidence and OS scan/registration failure break the
        // callback-blind premise; the count restarts from zero.
        for (outcome in listOf("observed", "scan-failed", "registration-failed")) {
            val fallback = exhausted()
            for (watch in 3..11) fallback.observe(silent(watch), completeWindow = true)
            fallback.observe(PresenceWatchLedger.Window(outcome, 1, "", 12, outcome), completeWindow = true)
            for (watch in 13..21) fallback.observe(silent(watch), completeWindow = true)
            assertFalse(outcome, fallback.blindDirectEligible)
            fallback.observe(silent(22), completeWindow = true)
            assertTrue(outcome, fallback.blindDirectEligible)
        }
    }

    @Test fun attemptObservationConnectAndForegroundClaimClearBlindDirectCount() {
        val attempted = exhausted()
        for (watch in 3..11) attempted.observe(silent(watch), completeWindow = true)
        attempted.connectionAttempt()
        for (watch in 12..20) attempted.observe(silent(watch), completeWindow = true)
        assertFalse("a connection attempt restarts the silent run", attempted.blindDirectEligible)

        val observed = exhausted()
        for (watch in 3..11) observed.observe(silent(watch), completeWindow = true)
        observed.observedDuringWatch()
        for (watch in 12..20) observed.observe(silent(watch), completeWindow = true)
        assertFalse("an observation restarts the silent run", observed.blindDirectEligible)

        val connected = exhausted()
        for (watch in 3..12) connected.observe(silent(watch), completeWindow = true)
        assertTrue(connected.blindDirectEligible)
        connected.connected()
        assertFalse("a live link retires the probe", connected.blindDirectEligible)
        connected.reset()
        assertFalse("reset retires the probe", connected.blindDirectEligible)

        // A foreground re-arm and its claim carry no complete-window count
        // over into the next silent run.
        val rearmed = exhausted()
        for (watch in 3..11) rearmed.observe(silent(watch), completeWindow = true)
        assertTrue(rearmed.rearmOnForeground())
        assertTrue(rearmed.claim())
        for (watch in 12..20) rearmed.observe(silent(watch), completeWindow = true)
        assertFalse("the re-armed claim restarts the count", rearmed.blindDirectEligible)
        rearmed.observe(silent(21), completeWindow = true)
        assertTrue(rearmed.blindDirectEligible)
    }
}
