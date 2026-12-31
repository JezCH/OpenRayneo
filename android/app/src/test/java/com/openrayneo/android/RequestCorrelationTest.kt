// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

/**
 * A05: a reply to a request that already timed out must never be returned as the next attempt's
 * answer. The stock JSON commands carry no request id, so an unattributable reply is held until the
 * same value repeats, and two different values leave the read unconfirmed instead of guessed.
 */
class RequestCorrelationTest {
    private val key = RequestCorrelation.Key(0x0f, 4)
    private val other = RequestCorrelation.Key(0x0e, 5)
    private fun ledger() = RequestCorrelation(leaseMs = 6_000L)

    @Test fun aReplyWithNoEarlierAttemptBelongsToTheWaitingAttempt() {
        val correlation = ledger()
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.CURRENT, correlation.onReply(key, 1_000L, "settings-a"))
    }

    @Test fun aReplyAfterATimedOutDispatchIsNotUsedImmediately() {
        val correlation = ledger()
        correlation.begin(key)
        correlation.unanswered(key, 1_000L)
        correlation.begin(key) // the retry
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 1_100L, "stale"))
        // Nothing was accepted, so the retry is still waiting for its own evidence.
        assertEquals(1, correlation.unansweredCount(key, 1_100L))
    }

    @Test fun aHeldValueThatRepeatsIsUsed() {
        val correlation = ledger()
        correlation.begin(key)
        correlation.unanswered(key, 0L)
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 100L, "same"))
        assertEquals(RequestCorrelation.Decision.CONFIRMED, correlation.onReply(key, 200L, "same"))
        assertEquals(0, correlation.unansweredCount(key, 200L))
    }

    @Test fun twoDifferentValuesCannotBeAttributed() {
        val correlation = ledger()
        correlation.begin(key)
        correlation.unanswered(key, 0L)
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 100L, "stale"))
        assertEquals(RequestCorrelation.Decision.CONFLICTED, correlation.onReply(key, 200L, "current"))
        // The earliest unanswered attempt is accounted for, so a plain retry is unambiguous.
        assertEquals(0, correlation.unansweredCount(key, 200L))
        assertEquals(RequestCorrelation.Decision.CURRENT, correlation.onReply(key, 300L, "current"))
    }

    @Test fun oneRepeatOnlyAccountsForOneUnansweredAttempt() {
        val correlation = ledger()
        correlation.begin(key)
        correlation.unanswered(key, 0L)
        correlation.unanswered(key, 0L)
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 100L, "v"))
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 200L, "v"))
        assertEquals(1, correlation.unansweredCount(key, 200L))
        assertEquals(RequestCorrelation.Decision.CONFIRMED, correlation.onReply(key, 300L, "v"))
        assertEquals(0, correlation.unansweredCount(key, 300L))
    }

    @Test fun twoOldEqualRepliesCannotConfirmADifferentCurrentValue() {
        val correlation = ledger()
        correlation.unanswered(key, 0L)
        correlation.unanswered(key, 0L)
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 100L, "old"))
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 200L, "old"))
        assertEquals(RequestCorrelation.Decision.CONFLICTED, correlation.onReply(key, 300L, "new"))
    }

    @Test fun partialTimeoutRenewsPossibleCurrentDebt() {
        val correlation = ledger()
        correlation.unanswered(key, 0L)
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 5_900L, "old"))
        correlation.unanswered(key, 6_100L, sawReply = true)
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 6_200L, "late"))
        assertEquals(RequestCorrelation.Decision.CONFLICTED, correlation.onReply(key, 6_300L, "new"))
    }

    @Test fun expiryOfOnlyOneOlderLeaseCannotPromoteTwoOldReplies() {
        val correlation = ledger()
        correlation.unanswered(key, 0L)
        correlation.unanswered(key, 1_000L)
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 5_900L, "old"))
        assertEquals(2, correlation.unansweredCount(key, 6_100L))
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 6_100L, "old"))
        assertEquals(RequestCorrelation.Decision.CONFLICTED, correlation.onReply(key, 6_200L, "new"))
    }

    @Test fun partialTimeoutPreservesUnexpiredOlderAndPossibleCurrentReply() {
        val correlation = ledger()
        correlation.unanswered(key, 0L)
        correlation.unanswered(key, 1_000L)
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 5_900L, "old"))
        correlation.unanswered(key, 6_100L, sawReply = true)
        correlation.begin(key)
        assertEquals(2, correlation.unansweredCount(key, 6_200L))
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 6_200L, "older"))
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 6_300L, "previous"))
        assertEquals(RequestCorrelation.Decision.CONFLICTED, correlation.onReply(key, 6_400L, "current"))
    }

    @Test fun aLostReplyStopsBlockingAfterTheLease() {
        val correlation = ledger()
        correlation.begin(key)
        correlation.unanswered(key, 0L)
        correlation.begin(key)
        // The documented request window has passed twice: no reply is expected any more.
        assertEquals(RequestCorrelation.Decision.CURRENT, correlation.onReply(key, 6_000L, "fresh"))
        assertEquals(0, correlation.unansweredCount(key, 6_000L))
    }

    @Test fun theLeaseIsMeasuredFromTheTimeoutNotTheSend() {
        val correlation = ledger()
        correlation.begin(key)
        correlation.unanswered(key, 5_000L) // timeout at 5s after a 6s window
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 10_500L, "late"))
        assertEquals(RequestCorrelation.Decision.CONFIRMED, correlation.onReply(key, 10_999L, "late"))
    }

    @Test fun aNewAttemptDoesNotInheritAHeldValue() {
        val correlation = ledger()
        correlation.begin(key)
        correlation.unanswered(key, 0L)
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 100L, "stale"))
        // The attempt ended without an answer; the next attempt starts clean.
        correlation.unanswered(key, 200L)
        correlation.begin(key)
        assertEquals(2, correlation.unansweredCount(key, 300L))
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 300L, "other"))
    }

    @Test fun anAcceptedAnswerLeavesNothingHeld() {
        val correlation = ledger()
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.CURRENT, correlation.onReply(key, 100L, "v"))
        correlation.accepted(key)
        assertEquals(RequestCorrelation.Decision.CURRENT, correlation.onReply(key, 200L, "v"))
    }

    @Test fun differentRequestsAreCorrelatedSeparately() {
        val correlation = ledger()
        correlation.begin(other)
        correlation.unanswered(other, 0L)
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.CURRENT, correlation.onReply(key, 100L, "settings"))
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(other, 100L, "recorder"))
    }

    @Test fun aDuplicateReportWithNoUnansweredAttemptIsJustTheNextAnswer() {
        val correlation = ledger()
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.CURRENT, correlation.onReply(key, 100L, "v"))
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.CURRENT, correlation.onReply(key, 200L, "v"))
    }

    @Test fun aNewConnectionClearsEveryAttempt() {
        val correlation = ledger()
        correlation.begin(key)
        correlation.unanswered(key, 0L)
        correlation.begin(key)
        correlation.clear()
        assertEquals(0, correlation.unansweredCount(key, 0L))
        assertEquals(RequestCorrelation.Decision.CURRENT, correlation.onReply(key, 100L, "v"))
    }

    @Test fun initialProbeUnsentAtFullCannotBecomeANewRequest() {
        val probe = InitialLauncherProbe()
        probe.start(100L)
        assertNull(probe.handoff(200L))
        assertFalse(probe.claim(300L))
        assertFalse(probe.observeBeforeHandoff(400L))
    }

    @Test fun initialProbeCannotSubmitAfterItsOriginalWindow() {
        val probe = InitialLauncherProbe()
        probe.start(100L)
        assertFalse(probe.claim(1_600L))
        assertNull(probe.handoff(1_700L))
    }

    @Test fun initialProbeRequiresAnActualAttemptBeforeAcceptingAReport() {
        val probe = InitialLauncherProbe()
        probe.start(100L)
        assertFalse(probe.observeBeforeHandoff(200L))
        assertTrue(probe.claim(300L))
        assertTrue(probe.observeBeforeHandoff(400L))
        assertNull(probe.handoff(500L))
    }

    @Test fun explicitBusyCannotProduceProbeDebtOrClaimAReport() {
        val probe = InitialLauncherProbe()
        probe.start(100L)
        assertTrue(probe.claim(200L))
        probe.onBusyNotSubmitted()
        assertFalse(probe.observeBeforeHandoff(250L))
        assertTrue(probe.claim(300L))
        probe.onBusyNotSubmitted()
        assertNull(probe.handoff(400L))
        assertFalse(probe.claim(500L))
    }

    @Test fun probeAcceptedAfterBusyRetainsOriginalDeadlineAndDebt() {
        val probe = InitialLauncherProbe()
        probe.start(100L)
        assertTrue(probe.claim(200L))
        probe.onBusyNotSubmitted()
        assertTrue(probe.claim(400L))
        assertEquals(7_600L, probe.handoff(500L))
        assertNull(probe.handoff(600L))
    }

    @Test fun initialProbeDebtSurvivesSppRepairWithoutRenewal() {
        val probe = InitialLauncherProbe()
        probe.start(100L)
        assertTrue(probe.claim(300L))
        assertEquals(7_600L, probe.handoff(500L))
        assertFalse(probe.claim(600L))
        assertFalse(probe.observeBeforeHandoff(700L))
        assertNull(probe.handoff(1_800L))
        assertNull(probe.handoff(7_600L))
        probe.clear()
        assertNull(probe.handoff(2_000L))
    }

    @Test fun earlyStatusDebtIsCorrelatedWithOrdinaryStatusButNotSettings() {
        val probe = InitialLauncherProbe()
        val status = RequestCorrelation.Key(0x0f, 1)
        val correlation = ledger()
        probe.start(100L)
        assertTrue(probe.claim(200L))
        correlation.importPrior(status, 500L, checkNotNull(probe.handoff(500L)))
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.CURRENT, correlation.onReply(key, 600L, "settings"))
        correlation.begin(status)
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(status, 700L, "old"))
        assertEquals(RequestCorrelation.Decision.CONFLICTED, correlation.onReply(status, 800L, "new"))
    }

    @Test fun sameAuthenticatedBleScopePreservesDebtAcrossRepeatedSppLoss() {
        val correlation = ledger()
        assertFalse(correlation.enterScope(7))
        correlation.unanswered(key, 100L)
        assertTrue(correlation.enterScope(7))
        assertTrue(correlation.enterScope(7))
        assertEquals(1, correlation.unansweredCount(key, 200L))
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 300L, "old"))
        assertEquals(RequestCorrelation.Decision.CONFLICTED, correlation.onReply(key, 400L, "new"))
    }

    @Test fun fullBleLossAndDifferentGenerationDiscardDebt() {
        val correlation = ledger()
        correlation.enterScope(7)
        correlation.unanswered(key, 100L)
        assertFalse(correlation.enterScope(null))
        assertFalse(correlation.enterScope(7))
        assertEquals(0, correlation.unansweredCount(key, 200L))
        correlation.unanswered(key, 300L)
        assertFalse(correlation.enterScope(8))
        assertEquals(0, correlation.unansweredCount(key, 400L))
    }

    @Test fun importedProbeDoesNotExtendAnExistingExpiry() {
        val status = RequestCorrelation.Key(0x0f, 1)
        val correlation = ledger()
        correlation.importPrior(status, 1_000L, 1_100L)
        correlation.begin(status)
        assertEquals(RequestCorrelation.Decision.CURRENT, correlation.onReply(status, 1_100L, "fresh"))
        correlation.importPrior(status, 1_200L, 1_100L)
        assertEquals(0, correlation.unansweredCount(status, 1_200L))
    }

    @Test fun aHeldValueDoesNotSurviveTheLease() {
        val correlation = ledger()
        correlation.begin(key)
        correlation.unanswered(key, 0L)
        correlation.begin(key)
        assertEquals(RequestCorrelation.Decision.HELD, correlation.onReply(key, 100L, "stale"))
        // After the lease the next reply is the waiting attempt's own, even if it differs.
        assertEquals(RequestCorrelation.Decision.CURRENT, correlation.onReply(key, 6_000L, "current"))
    }
}
