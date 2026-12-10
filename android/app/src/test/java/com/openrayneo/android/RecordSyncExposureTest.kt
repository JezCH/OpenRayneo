// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

/**
 * A08: the record sync listener carries conversations and original audio over plain HTTP. The
 * default exposure must be loopback (USB forwarding reaches it), a saved setting must never reopen
 * the LAN listener, and the LAN grant must expire on its own and retire the credential it used.
 */
class RecordSyncExposureTest {
    @Test fun loopbackIsTheBindAddressForTheDefaultExposure() {
        assertEquals("127.0.0.1", RecordSyncExposurePolicy.bindHost(RecordSyncExposure.LOOPBACK))
    }

    @Test fun lanUsesTheWildcardAddressOnlyWhenExplicitlyOpened() {
        assertEquals("0.0.0.0", RecordSyncExposurePolicy.bindHost(RecordSyncExposure.LAN))
    }

    @Test fun aSavedEnabledSettingOnlyRestoresLoopback() {
        assertEquals(RecordSyncExposure.LOOPBACK, RecordSyncExposurePolicy.restoredExposure())
    }

    @Test fun closedTransferCanReportOnlyWhileItsListenerStillOwnsTheLease() {
        var owned = true
        val socket = java.net.Socket()
        try {
            val lease = RecordSyncConnections.Lease(socket, { owned }, 30_000, 60_000)
            assertTrue(lease.isCurrent())
            socket.close()
            assertFalse(lease.isCurrent())
            assertTrue(lease.listenerCurrent())
            owned = false
            assertFalse(lease.listenerCurrent())
            assertFalse(lease.isCurrent())
        } finally { socket.close() }
    }

    @Test fun aGrantStartsClosed() {
        val grant = RecordSyncLanGrant()
        assertFalse(grant.active(1_000L))
        assertEquals(0L, grant.remainingMs(1_000L))
        assertNull(grant.expiresAt(1_000L))
    }

    @Test fun aGrantIsActiveForItsLeaseOnly() {
        val grant = RecordSyncLanGrant(leaseMs = 30_000L)
        grant.grant(1_000L)
        assertTrue(grant.active(1_000L))
        assertTrue(grant.active(30_999L))
        assertEquals(1L, grant.remainingMs(30_999L))
    }

    @Test fun aGrantEndsExactlyAtTheLease() {
        val grant = RecordSyncLanGrant(leaseMs = 30_000L)
        grant.grant(1_000L)
        assertFalse(grant.active(31_000L))
        assertEquals(0L, grant.remainingMs(31_000L))
    }

    @Test fun revokingEndsTheGrantImmediately() {
        val grant = RecordSyncLanGrant(leaseMs = 30_000L)
        grant.grant(1_000L)
        grant.revoke()
        assertFalse(grant.active(1_001L))
        assertFalse(grant.active(1_000L))
    }

    @Test fun renewingRestartsTheLeaseFromTheNewGrant() {
        val grant = RecordSyncLanGrant(leaseMs = 30_000L)
        grant.grant(1_000L)
        grant.grant(29_000L)
        assertTrue(grant.active(58_000L))
        assertFalse(grant.active(59_000L))
    }

    @Test fun theCredentialIsReplacedWheneverTheExposureChanges() {
        assertTrue(RecordSyncExposurePolicy.rotatesCredential(RecordSyncExposure.LOOPBACK, RecordSyncExposure.LAN))
        assertTrue(RecordSyncExposurePolicy.rotatesCredential(RecordSyncExposure.LAN, RecordSyncExposure.LOOPBACK))
        assertFalse(RecordSyncExposurePolicy.rotatesCredential(RecordSyncExposure.LOOPBACK, RecordSyncExposure.LOOPBACK))
        assertFalse(RecordSyncExposurePolicy.rotatesCredential(null, RecordSyncExposure.LOOPBACK))
    }

    @Test fun anOpenWindowKeepsItsOwnDeadlineWhenTheCredentialIsReset() {
        val grant = RecordSyncLanGrant(leaseMs = 30_000L)
        grant.grant(1_000L)
        // The credential is reset twenty seconds into the window; only the rest of it carries over.
        grant.grantRemaining(now = 21_000L, remainingMs = grant.remainingMs(21_000L))
        assertEquals(10_000L, grant.remainingMs(21_000L))
        assertTrue(grant.active(30_999L))
        assertFalse("토큰 재발급이 평문 창을 30분 넘게 늘리면 안 된다", grant.active(31_000L))
        assertFalse(grant.active(51_000L))
    }

    @Test fun aResetNeverAddsTimeToTheWindow() {
        val grant = RecordSyncLanGrant(leaseMs = 30_000L)
        grant.grant(1_000L)
        // A remaining value above the lease cannot come from a real window; it must not stretch it.
        grant.grantRemaining(now = 1_000L, remainingMs = 90_000L)
        assertEquals(31_000L, grant.expiresAt(1_000L))
        assertFalse(grant.active(31_000L))
    }

    @Test fun resettingAfterTheWindowRanOutStaysOnLoopback() {
        val grant = RecordSyncLanGrant(leaseMs = 30_000L)
        grant.grant(1_000L)
        assertEquals(RecordSyncExposure.LAN, RecordSyncExposurePolicy.exposureAfterRotation(RecordSyncExposure.LAN, 11_000L))
        assertEquals(
            "끝난 LAN 창은 토큰을 새로 발급한다고 다시 열리지 않는다",
            RecordSyncExposure.LOOPBACK,
            RecordSyncExposurePolicy.exposureAfterRotation(RecordSyncExposure.LAN, 0L),
        )
        assertEquals(RecordSyncExposure.LOOPBACK, RecordSyncExposurePolicy.exposureAfterRotation(RecordSyncExposure.LOOPBACK, 0L))
    }

    @Test fun theLoopbackNoticeSaysTheListenerIsNotOnTheLan() {
        val notice = RecordSyncExposurePolicy.notice(RecordSyncExposure.LOOPBACK, 8767)
        assertTrue(notice.contains("127.0.0.1:8767"))
        assertTrue(notice.contains("LAN에 열려 있지 않음"))
    }

    @Test fun theLanNoticeShowsWhenTheWindowCloses() {
        val notice = RecordSyncExposurePolicy.notice(RecordSyncExposure.LAN, 8767, "06:40")
        assertTrue(notice.contains("LAN 평문 노출"))
        assertTrue(notice.contains("06:40"))
    }

    @Test fun theTwoExposuresNeverShareANoticeThatHidesTheLanState() {
        assertNotEquals(
            RecordSyncExposurePolicy.notice(RecordSyncExposure.LOOPBACK, 8767),
            RecordSyncExposurePolicy.notice(RecordSyncExposure.LAN, 8767, "06:40"),
        )
    }
}
