// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class NativeLocationRecoveryTest {
    private val sid = "0123456789abcdef0123456789abcdef"
    private val params = NativeNavigationStartup.Parameters(
        NativeNavigationStartup.Profile.RASTER_FRAME, 2, "ko-KR", "KR", 1, 1, "overseas", "test")
    private class Route(override val parameters: NativeNavigationStartup.Parameters) : NativeLiveNavigation.Route {
        override val generation = 1L
        override val token = "test-route"
        var observationValue: NativeLiveNavigation.Observation? = null
        var missing = false
        override var failureReason: String? = null
        override fun observation() = observationValue
        override fun weakLocationStatus(now: Long) = if (missing) NativePhoneGuidance.locationUnavailable(now) else null
        override fun close() {}
        fun valid(at: Long) {
            missing = false
            observationValue = NativeLiveNavigation.Observation(
                NativePhoneGuidance.Snapshot(at, 1, 3, 0, 0, 100, 40, 400, 240, "", "", "turn", false, false),
                null, null)
        }
        fun lose() { missing = true; observationValue = null }
    }
    private fun live(route: Route): NativeLiveNavigation {
        val session = NativeNavigationStartup.Session(params, sid)
        session.configureRaster(NativeNavigationCapabilities(true, true, true, true,
            NativeNavigationCapabilities.RasterLimits(4096,
                NativeNavigationCapabilities.ViewLimits(184, 90, 65536, 16),
                NativeNavigationCapabilities.ViewLimits(540, 220, 262144, 64))))
        session.startFrame(1)
        session.receive(ProtocolCodec.Message(2, params.json().put("sid", sid).put("code", 0).toString(), null, 1, 0, 2))
        session.receive(ProtocolCodec.Message(4, params.profileJson().put("sid", sid).put("runtime_version", "1.0.6.11").toString(), null, 1, 0, 2))
        assertEquals(NativeNavigationStartup.Session.Phase.READY, session.phase)
        return NativeLiveNavigation(session, route)
    }
    private fun started(route: Route): NativeLiveNavigation {
        val live = live(route)
        route.valid(1000)
        val first = checkNotNull(live.next(2, 1000))
        assertFalse(first.weakLocation)
        assertTrue(live.canWrite(first, 1000))
        live.written(first, true, 1000)
        return live
    }

    @Test fun measuredLossContainsNoInventedNavigationValues() {
        val weak = NativePhoneGuidance.locationUnavailable(4000)
        assertTrue(weak.gpsSignalWeak)
        assertFalse(weak.arrival)
        assertEquals(0, weak.maneuver)
        assertEquals(0, weak.nextManeuver)
        assertEquals(-1, weak.speedMpsX100)
        assertEquals(-1, weak.nextActionDistanceM)
        assertEquals(-1, weak.routeRemainDistanceM)
        assertEquals(-1, weak.etaSeconds)
        assertFalse(weak.freshAt(7000))
    }

    @Test fun realLossSurvivesOldTenSecondWatchdogAndRecoversOnNewFix() {
        val route = Route(params)
        val live = started(route)
        route.lose()
        val weak = checkNotNull(live.next(3, 4000))
        assertTrue(weak.weakLocation)
        assertTrue(live.locationRecoveryPending)
        live.written(weak, true, 4000)
        val nextWeak = checkNotNull(live.next(4, 12000))
        assertTrue(nextWeak.weakLocation)
        assertNull(live.failure)
        live.written(nextWeak, true, 12000)
        route.valid(13000)
        val restored = checkNotNull(live.next(5, 13000))
        assertFalse(restored.weakLocation)
        assertFalse(live.locationRecoveryPending)
        assertNull(live.failure)
        assertEquals(NativeNavigationStartup.Session.Phase.READY, live.session.phase)
    }

    @Test fun lossStatusDoesNotRenewRealObservationDeadline() {
        val route = Route(params)
        val live = started(route)
        route.lose()
        for (time in listOf(4000L, 12000L, 30000L, 60000L)) {
            val weak = checkNotNull(live.next(3, time))
            live.written(weak, true, time)
        }
        assertNull(live.next(4, 61000))
        assertEquals("GPS 위치 복구 시간 초과", live.failure)
    }

    @Test fun noWeakStatusBeforeFirstRealGuidanceAndRealFailureStillStops() {
        val route = Route(params)
        val notStarted = live(route)
        route.lose()
        assertNull(notStarted.next(1, 1000))
        assertFalse(notStarted.locationRecoveryPending)
        assertNull(notStarted.next(2, 11000))
        assertNotNull(notStarted.failure)
        val active = started(route)
        route.lose()
        route.failureReason = "real provider failure"
        assertNull(active.next(3, 4000))
        assertEquals("real provider failure", active.failure)
    }

    @Test fun queuedWeakStatusIsRetiredWhenFreshGuidanceReturns() {
        val route = Route(params)
        val live = started(route)
        route.lose()
        val weak = checkNotNull(live.next(3, 4000))
        route.valid(4500)
        assertNull(live.next(4, 4500))
        assertFalse(live.canWrite(weak, 4500))
        live.written(weak, false, 4500, notSubmitted = true)
        assertNull(live.failure)
        val restored = checkNotNull(live.next(5, 4500))
        assertFalse(restored.weakLocation)
    }
}
