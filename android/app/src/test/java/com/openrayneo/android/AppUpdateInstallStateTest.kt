// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateInstallStateTest {
    private fun copying() = UpdateInstallPolicy.copied(
        UpdateInstallPolicy.staging(UpdateInstallPolicy.verifying(7)), 0f)

    private fun near(expected: Double, actual: Float?) {
        requireNotNull(actual)
        assertEquals(expected, actual.toDouble(), 0.0001)
    }

    @Test fun copiedFractionComesFromBytesActuallyWritten() {
        near(0.5, UpdateInstallPolicy.fraction(512, 1024))
        near(1.0, UpdateInstallPolicy.fraction(1024, 1024))
        near(0.0, UpdateInstallPolicy.fraction(0, 1024))
        assertNull(UpdateInstallPolicy.fraction(10, 0))
        assertNull(UpdateInstallPolicy.fraction(-1, 1024))
        val state = UpdateInstallPolicy.copied(copying(), 0.25f)
        assertEquals(UpdateInstallStage.STAGING, state.stage)
        near(0.25, state.copied)
        assertNull(state.installing)
    }

    @Test fun progressNeverRunsBackwardsAndIsClampedToTheTransfer() {
        near(0.7, UpdateInstallPolicy.newer(0.4f, 0.7f))
        near(0.7, UpdateInstallPolicy.newer(0.2f, UpdateInstallPolicy.newer(0.4f, 0.7f)))
        near(1.0, UpdateInstallPolicy.newer(1.6f, null))
        near(0.5, UpdateInstallPolicy.newer(null, 0.5f))
        near(0.5, UpdateInstallPolicy.newer(Float.NaN, 0.5f))
        assertNull(UpdateInstallPolicy.newer(null, null))
    }

    @Test fun sessionCallbackOnlyMovesTheTrackedSession() {
        val state = copying()
        assertSame(state, UpdateInstallPolicy.sessionProgress(state, 8, 0.9f))
        val moved = UpdateInstallPolicy.sessionProgress(state, 7, 0.9f)
        near(0.9, moved.copied)
        // Commit progress is reported separately from the copy percentage.
        val committing = UpdateInstallPolicy.sessionProgress(UpdateInstallPolicy.beginCommit(moved), 7, 0.3f)
        assertEquals(UpdateInstallStage.COMMITTING, committing.stage)
        near(1.0, committing.copied)
        near(0.3, committing.installing)
    }

    @Test fun commitKeepsTheCopyCompleteAndNeverInventsInstallProgress() {
        val committing = UpdateInstallPolicy.beginCommit(copying())
        assertEquals(UpdateInstallStage.COMMITTING, committing.stage)
        near(1.0, committing.copied)
        assertNull(committing.installing)
        assertSame(committing, UpdateInstallPolicy.beginCommit(committing))
        val view = UpdateInstallPolicy.view(committing)
        assertEquals(3, view.step)
        assertEquals("설치 중", view.headline)
        assertNull(view.fraction)
        assertTrue(view.indeterminate)
        assertFalse(view.finished)
    }

    @Test fun androidResultDecidesTheTerminalState() {
        val committing = UpdateInstallPolicy.beginCommit(copying())
        val installed = UpdateInstallPolicy.sessionFinished(committing, 7, true)
        assertEquals(UpdateInstallStage.INSTALLED, installed.stage)
        assertNull(installed.installing)
        val failed = UpdateInstallPolicy.sessionFinished(committing, 7, false)
        assertEquals(UpdateInstallStage.FAILED, failed.stage)
        assertTrue(failed.status.contains("기존 앱 유지"))
        // A callback for a session this app already left must not touch the screen.
        assertSame(committing, UpdateInstallPolicy.sessionFinished(committing, 8, false))
    }

    @Test fun terminalStateIsNotOverwrittenByLateCallbacks() {
        val installed = UpdateInstallPolicy.installed(UpdateInstallPolicy.beginCommit(copying()), 1713)
        assertSame(installed, UpdateInstallPolicy.sessionFinished(installed, 7, false))
    }

    @Test fun platformConfirmationKeepsTheManualApprovalPath() {
        val verifying = UpdateInstallPolicy.verifying(7)
        val asking = UpdateInstallPolicy.pendingConfirmation(verifying, true)
        assertEquals(UpdateInstallStage.CONFIRMING, asking.stage)
        assertEquals("설치 확인 대기", UpdateInstallPolicy.view(asking).headline)
        val opened = UpdateInstallPolicy.awaitingApproval(asking)
        assertEquals(UpdateInstallStage.COMMITTING, opened.stage)
        assertTrue(opened.status.contains("설치 확인"))
        val missing = UpdateInstallPolicy.pendingConfirmation(verifying, false)
        assertEquals(UpdateInstallStage.FAILED, missing.stage)
    }

    @Test fun installedStateClearsTheSessionAndNamesTheRunningVersion() {
        val installed = UpdateInstallPolicy.installed(UpdateInstallPolicy.beginCommit(copying()), 1713)
        assertNull(installed.sessionId)
        assertTrue(installed.status.contains("1713"))
        val view = UpdateInstallPolicy.view(installed)
        assertEquals(4, view.step)
        assertTrue(view.finished)
        assertNull(view.fraction)
        assertFalse(view.indeterminate)
    }

    @Test fun interruptedSessionIsReportedWithoutClaimingAnInstall() {
        val staged = UpdateInstallPolicy.interrupted(UpdateInstallState(), 7, 0.4f, 1649)
        assertEquals(UpdateInstallStage.INTERRUPTED, staged.stage)
        assertEquals(7, staged.sessionId)
        assertTrue(staged.status.contains("1649"))
        assertFalse(staged.busy)
        val resuming = UpdateInstallPolicy.resuming(UpdateInstallState(), 7, null, 1649)
        assertEquals(UpdateInstallStage.COMMITTING, resuming.stage)
        assertTrue(resuming.status.contains("1649"))
    }

    @Test fun cancelWinsOverTheFailureCallbackItCauses() {
        val committing = UpdateInstallPolicy.beginCommit(copying())
        val cancelled = UpdateInstallPolicy.cancelled(committing)
        assertEquals(UpdateInstallStage.CANCELLED, cancelled.stage)
        assertNull(cancelled.sessionId)
        assertSame(cancelled, UpdateInstallPolicy.failure(cancelled, "INSTALL_FAILED_ABORTED"))
        assertEquals("설치 취소", UpdateInstallPolicy.view(cancelled).headline)
    }

    @Test fun downloadStageIsOnlyShownWithItsOwnBytes() {
        val started = UpdateInstallPolicy.download(null)
        assertEquals(1, started.step)
        assertTrue(started.indeterminate)
        val half = UpdateInstallPolicy.download(UpdateInstallPolicy.fraction(5, 10))
        assertFalse(half.indeterminate)
        near(0.5, half.fraction)
    }

    @Test fun emptyStateShowsNothing() {
        val view = UpdateInstallPolicy.view(UpdateInstallState())
        assertEquals("", view.headline)
        assertEquals(0, view.step)
        assertNull(view.fraction)
    }
}
