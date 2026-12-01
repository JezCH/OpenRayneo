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
