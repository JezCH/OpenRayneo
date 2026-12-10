// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

/**
 * A07: the native navigation feature must report what actually happened — a write we made
 * (attempted), a reply the peer sent on this connection (verified), or the real chain through a
 * route-registering guidance frame and the peer's first HUD frame (feature ready). No level may be
 * reached by another level's evidence, and an attempt must not erase verification.
 */
class NativeNavigationEvidenceTest {
    private val empty = NavigationEvidence()

    private fun verifiedOnly() = NavigationEvidence(peerCapabilitiesReported = true,
        startReplyAccepted = true, glassReady = true)

    @Test fun failedRequeryNeverReauthorizesHistoricalRaster() {
        val limits = NativeNavigationCapabilities.RasterLimits(4096,
            NativeNavigationCapabilities.ViewLimits(184, 90, 65536, 16),
            NativeNavigationCapabilities.ViewLimits(540, 220, 262144, 64))
        val supported = NativeNavigationCapabilities(true, false, true, true, limits)
        val receipt = NativeNavigationCapabilityReceipt()
        receipt.accept(supported)
        assertEquals(limits, receipt.verified?.raster)
        receipt.beginQuery()
        assertNull(receipt.verified)
        assertEquals(limits, receipt.reported?.raster)
        // Timeout leaves only historical evidence, never authorization.
        assertNull(receipt.verified)
        receipt.accept(null) // correlated rejection or incompatible schema
        assertNull(receipt.verified)
        assertEquals(limits, receipt.reported?.raster)
        receipt.beginQuery()
        receipt.accept(supported.copy(raster = null))
        assertNull(receipt.verified?.raster)
        assertNull(receipt.reported?.raster)
        receipt.beginQuery()
        receipt.accept(supported)
        assertEquals(limits, receipt.verified?.raster)
        receipt.reset()
        assertNull(receipt.verified)
        assertNull(receipt.reported)
    }
    @Test fun expiredQueryTicketCannotSubmitBehindReplacement() {
        val fence = DisplayWriteFence()
        val timedOut = fence.ticket(false)
        assertTrue(timedOut())
        fence.invalidateSession()
        val replacement = fence.ticket(false)
        assertFalse(timedOut())
        assertTrue(replacement())
        fence.invalidateSession()
        assertFalse(replacement())
    }
    @Test fun nothingWrittenIsNotAnAttempt() {
        assertEquals(NavigationEvidenceLevel.NONE, empty.level)
        assertEquals("공급자 경로·휴대폰 등록·START 시도", empty.nextMissing)
    }

    @Test fun aPreparedProviderRouteIsOnlyAnAttempt() {
        // A route we prepared ourselves proves the provider responded, not that the glasses
        // admitted anything.
        assertEquals(NavigationEvidenceLevel.ATTEMPTED,
            empty.copy(providerRoutePrepared = true).level)
    }

    @Test fun aRegistryWriteIsOnlyAnAttempt() {
        // 0x06 app.navigation.main: a completed socket write, never a peer ACK (A07 defect line).
        assertEquals(NavigationEvidenceLevel.ATTEMPTED,
            empty.copy(hostRegistryWriteCompleted = true).level)
    }

    @Test fun aStartWriteIsOnlyAnAttempt() {
        assertEquals(NavigationEvidenceLevel.ATTEMPTED, empty.copy(startWriteCompleted = true).level)
    }

    @Test fun aStartReplyWithoutGlassReadyStaysAnAttempt() {
        val evidence = empty.copy(startWriteCompleted = true, peerCapabilitiesReported = true,
            startReplyAccepted = true)
        assertEquals(NavigationEvidenceLevel.ATTEMPTED, evidence.level)
        assertEquals("GLASS_READY(0x20 type 4)", evidence.nextMissing)
    }

    @Test fun aGlassReadyWithoutStartReplyStaysAnAttempt() {
        val evidence = empty.copy(startWriteCompleted = true, peerCapabilitiesReported = true,
            glassReady = true)
        assertEquals(NavigationEvidenceLevel.ATTEMPTED, evidence.level)
        assertEquals("START_REPLY(0x20 type 2 code 0)", evidence.nextMissing)
    }

    @Test fun thePeerReplyTripleIsVerifiedWithoutARoute() {
        assertEquals(NavigationEvidenceLevel.VERIFIED, verifiedOnly().level)
        // The bounded diagnostic start sends no route; it can still be verified, and it must say
        // that the real route is what feature readiness still needs.
        assertEquals("실제 공급자 경로 준비", verifiedOnly().nextMissing)
    }

    @Test fun aCapabilityReplyAloneIsNotVerified() {
        // The 0x31 reply says the peer *supports* phone guidance; it is not admission of a start.
        assertEquals(NavigationEvidenceLevel.NONE,
            empty.copy(peerCapabilitiesReported = true).level)
    }

    @Test fun aHudFrameWithoutAGuidanceWriteIsNotFeatureReady() {
        val evidence = verifiedOnly().copy(providerRoutePrepared = true, hudFirstFrameReported = true)
        assertEquals(NavigationEvidenceLevel.VERIFIED, evidence.level)
        assertEquals("경로 등록 길 안내 전송", evidence.nextMissing)
    }

    @Test fun aGuidanceWriteWithoutAHudFrameIsNotFeatureReady() {
        // "전송 완료" is still this phone's write; the peer's first frame is the display evidence.
        val evidence = verifiedOnly().copy(providerRoutePrepared = true, guidanceWriteCompleted = true)
        assertEquals(NavigationEvidenceLevel.VERIFIED, evidence.level)
        assertEquals("안경 HUD 첫 프레임 회신(0x32 HUD_FIRST_FRAME)", evidence.nextMissing)
    }

    @Test fun theWholeChainIsFeatureReadyAndStillSaysTheScreenIsUnverified() {
        val evidence = verifiedOnly().copy(providerRoutePrepared = true, guidanceWriteCompleted = true,
            hudFirstFrameReported = true, mapCommitReported = true)
        assertEquals(NavigationEvidenceLevel.FEATURE_READY, evidence.level)
        assertTrue(evidence.summary.contains("실물 화면 미확인"))
        assertTrue(evidence.summary.contains("지도 저장 회신 확인"))
        assertEquals("실물 화면 확인(앱이 관찰 불가)", evidence.nextMissing)
    }

    @Test fun aMapCommitAloneNeverPromotes() {
        val evidence = empty.copy(mapCommitReported = true).copy(hudFirstFrameReported = true)
        assertEquals(NavigationEvidenceLevel.NONE, evidence.level)
    }

    @Test fun eachLevelNamesTheFirstMissingEvidenceInChainOrder() {
        assertEquals("안경 0x31 기능 회신",
            empty.copy(providerRoutePrepared = true).nextMissing)
        assertEquals("START_REPLY(0x20 type 2 code 0)",
            empty.copy(providerRoutePrepared = true, peerCapabilitiesReported = true).nextMissing)
    }

    @Test fun theSummaryNeverClaimsAHigherLevel() {
        val attempt = empty.copy(hostRegistryWriteCompleted = true)
        assertTrue(attempt.summary.startsWith(NavigationEvidenceLevel.ATTEMPTED.claim))
        assertFalse(attempt.summary.contains("안경 회신 확인"))
        assertFalse(attempt.summary.contains("HUD 첫 프레임 확인"))
    }

    @Test fun anEmptyLatchReportsNothing() {
        val latch = NavigationEvidenceLatch()
        assertEquals(NavigationEvidenceLevel.NONE, latch.reported().level)
    }

    @Test fun anAttemptDoesNotErasePeerVerificationOnTheSameConnection() {
        // The recorded defect shape: a re-query or a failed/closed attempt replaced the verified
        // state with "미확인" even though the peer had already answered on this link.
        val latch = NavigationEvidenceLatch()
        latch.record(verifiedOnly())
        latch.record(NavigationEvidence(hostRegistryWriteCompleted = true))
        assertEquals(NavigationEvidenceLevel.VERIFIED, latch.reported().level)
        // The live snapshot still describes the current attempt.
        assertEquals(NavigationEvidenceLevel.ATTEMPTED, latch.current.level)
    }

    @Test fun aHigherLevelBecomesTheReportedOne() {
        val latch = NavigationEvidenceLatch()
        latch.record(NavigationEvidence(providerRoutePrepared = true))
        assertEquals(NavigationEvidenceLevel.ATTEMPTED, latch.reported().level)
        latch.record(verifiedOnly())
        assertEquals(NavigationEvidenceLevel.VERIFIED, latch.reported().level)
    }

    @Test fun aSameLevelRecordRefreshesTheEvidence() {
        val latch = NavigationEvidenceLatch()
        latch.record(verifiedOnly())
        latch.record(verifiedOnly().copy(mapCommitReported = true))
        assertTrue(latch.reported().mapCommitReported)
    }

    @Test fun aNewConnectionForgetsEverything() {
        // Facts belong to one authenticated link (same rule as InitializationLedger): the next
        // connection starts at NONE so an old verified session is never reported as this one's.
        val latch = NavigationEvidenceLatch()
        latch.record(verifiedOnly().copy(providerRoutePrepared = true, guidanceWriteCompleted = true,
            hudFirstFrameReported = true))
        latch.reset()
        assertEquals(NavigationEvidenceLevel.NONE, latch.reported().level)
        assertEquals(NavigationEvidenceLevel.NONE, latch.current.level)
    }
}
