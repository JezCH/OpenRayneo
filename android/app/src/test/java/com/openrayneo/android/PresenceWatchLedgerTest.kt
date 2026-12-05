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
}
