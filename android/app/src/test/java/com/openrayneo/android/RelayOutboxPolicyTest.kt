// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The outbox words for a task that outlived the process. A claim is not an outcome: the Agent had
 * the task and the phone never heard the answer, so nothing may be reported as done or failed.
 */
class RelayOutboxPolicyTest {
    @Test fun aClaimedTaskIsUnknownAfterARestartAndEverythingElseKeepsItsWord() {
        assertEquals(RelayOutboxPolicy.UNKNOWN, RelayOutboxPolicy.afterRestart(RelayOutboxPolicy.RUNNING))
        assertEquals(RelayOutboxPolicy.QUEUED, RelayOutboxPolicy.afterRestart(RelayOutboxPolicy.QUEUED))
        assertEquals(RelayOutboxPolicy.COMPLETED, RelayOutboxPolicy.afterRestart(RelayOutboxPolicy.COMPLETED))
        assertEquals(RelayOutboxPolicy.FAILED, RelayOutboxPolicy.afterRestart(RelayOutboxPolicy.FAILED))
        assertEquals(RelayOutboxPolicy.UNKNOWN, RelayOutboxPolicy.afterRestart(RelayOutboxPolicy.UNKNOWN))
        assertEquals(RelayOutboxPolicy.CANCELLED, RelayOutboxPolicy.afterRestart(RelayOutboxPolicy.CANCELLED))
    }

    @Test fun aRestartNeverTurnsATaskBackIntoOfferableWork() {
        assertEquals(RelayOutboxPolicy.QUEUED, RelayOutboxPolicy.afterRestart(RelayOutboxPolicy.QUEUED))
        assertFalse(RelayOutboxPolicy.offerable(RelayOutboxPolicy.afterRestart(RelayOutboxPolicy.RUNNING)))
        assertFalse(RelayOutboxPolicy.offerable(RelayOutboxPolicy.UNKNOWN))
    }

    @Test fun onlyAQueuedTaskIsOfferedToAnAgent() {
        assertTrue(RelayOutboxPolicy.offerable(RelayOutboxPolicy.QUEUED))
        for (state in listOf(RelayOutboxPolicy.RUNNING, RelayOutboxPolicy.UNKNOWN,
            RelayOutboxPolicy.COMPLETED, RelayOutboxPolicy.FAILED, RelayOutboxPolicy.CANCELLED)) {
            assertFalse(state, RelayOutboxPolicy.offerable(state))
        }
    }

    @Test fun theAgentCanReportTheEndOfAClaimItTookBeforeTheRestart() {
        assertTrue(RelayOutboxPolicy.acceptsUpdate(RelayOutboxPolicy.RUNNING, RelayOutboxPolicy.COMPLETED))
        assertTrue(RelayOutboxPolicy.acceptsUpdate(RelayOutboxPolicy.RUNNING, RelayOutboxPolicy.FAILED))
        assertTrue(RelayOutboxPolicy.acceptsUpdate(RelayOutboxPolicy.UNKNOWN, RelayOutboxPolicy.COMPLETED))
        assertTrue(RelayOutboxPolicy.acceptsUpdate(RelayOutboxPolicy.UNKNOWN, RelayOutboxPolicy.FAILED))
    }

    @Test fun aStoppedTaskAcceptsNoReport() {
        for (state in listOf(RelayOutboxPolicy.CANCELLED, RelayOutboxPolicy.COMPLETED, RelayOutboxPolicy.FAILED)) {
            assertFalse(state, RelayOutboxPolicy.acceptsUpdate(state, RelayOutboxPolicy.COMPLETED))
            assertFalse(state, RelayOutboxPolicy.acceptsUpdate(state, RelayOutboxPolicy.FAILED))
        }
    }

    @Test fun aHeartbeatIsAcceptedButDoesNotEndTheTask() {
        assertTrue(RelayOutboxPolicy.acceptsUpdate(RelayOutboxPolicy.RUNNING, "partial"))
        assertTrue(RelayOutboxPolicy.acceptsUpdate(RelayOutboxPolicy.UNKNOWN, "partial"))
        assertTrue(RelayOutboxPolicy.acceptsUpdate(RelayOutboxPolicy.UNKNOWN, RelayOutboxPolicy.RUNNING))
        assertFalse(RelayOutboxPolicy.acceptsUpdate(RelayOutboxPolicy.QUEUED, RelayOutboxPolicy.RUNNING))
        assertFalse(RelayOutboxPolicy.acceptsUpdate(RelayOutboxPolicy.CANCELLED, "partial"))
    }

    @Test fun stoppingAClaimedTaskIsUnknownAndStoppingAQueuedOneIsCancelled() {
        assertEquals(RelayOutboxPolicy.UNKNOWN, RelayOutboxPolicy.stoppedState(claimed = true))
        assertEquals(RelayOutboxPolicy.CANCELLED, RelayOutboxPolicy.stoppedState(claimed = false))
    }

    @Test fun anUnknownOutcomeIsNotOutstandingWork() {
        assertTrue(RelayOutboxPolicy.outstanding(RelayOutboxPolicy.QUEUED))
        assertTrue(RelayOutboxPolicy.outstanding(RelayOutboxPolicy.RUNNING))
        assertFalse(RelayOutboxPolicy.outstanding(RelayOutboxPolicy.UNKNOWN))
        assertFalse(RelayOutboxPolicy.outstanding(RelayOutboxPolicy.CANCELLED))
    }

    @Test fun theFinishedTrimNeverForgetsAnUnresolvedClaim() {
        // The trim keeps the newest 64 finished rows. A claim the Agent took has no answer yet and
        // must not be among what it may drop: that is how a real completion used to be lost.
        assertFalse("미확정(unknown)은 정리 대상이 아니다",
            RelayOutboxPolicy.forgettable(RelayOutboxPolicy.UNKNOWN, delivered = false))
        assertFalse(RelayOutboxPolicy.forgettable(RelayOutboxPolicy.QUEUED, delivered = false))
        assertFalse(RelayOutboxPolicy.forgettable(RelayOutboxPolicy.RUNNING, delivered = false))
    }

    @Test fun aRowThatStillHoldsAnOutcomeOrAnAnswerIsNotTrimmedWithTheSettledOnes() {
        assertTrue(RelayOutboxPolicy.unresolved(RelayOutboxPolicy.UNKNOWN, delivered = false))
        assertTrue("아직 전달되지 않은 답은 남는 쪽에 속한다",
            RelayOutboxPolicy.unresolved(RelayOutboxPolicy.COMPLETED, delivered = false))
        assertFalse(RelayOutboxPolicy.unresolved(RelayOutboxPolicy.COMPLETED, delivered = true))
        assertFalse(RelayOutboxPolicy.unresolved(RelayOutboxPolicy.FAILED, delivered = false))
        assertFalse(RelayOutboxPolicy.unresolved(RelayOutboxPolicy.CANCELLED, delivered = false))
        assertFalse(RelayOutboxPolicy.unresolved(RelayOutboxPolicy.QUEUED, delivered = false))
        assertFalse(RelayOutboxPolicy.unresolved(RelayOutboxPolicy.RUNNING, delivered = false))
    }

    @Test fun theUnresolvedWindowIsLargerThanTheSettledOne() {
        // A lost claim can still come back with an answer, so its row outlives a finished one.
        assertTrue(RelayOutboxPolicy.KEEP_UNRESOLVED > RelayOutboxPolicy.KEEP_SETTLED)
        assertTrue(RelayOutboxPolicy.KEEP_SETTLED > 0)
        assertTrue(RelayOutboxPolicy.KEEP_HINT > 0)
    }

    @Test fun aCompletedRowIsForgottenOnlyAfterItsAnswerWasHandedOver() {
        assertFalse("아직 전달되지 않은 답은 유일한 사본이다",
            RelayOutboxPolicy.forgettable(RelayOutboxPolicy.COMPLETED, delivered = false))
        assertTrue(RelayOutboxPolicy.forgettable(RelayOutboxPolicy.COMPLETED, delivered = true))
        assertTrue(RelayOutboxPolicy.forgettable(RelayOutboxPolicy.FAILED, delivered = false))
        assertTrue(RelayOutboxPolicy.forgettable(RelayOutboxPolicy.CANCELLED, delivered = false))
    }
}
