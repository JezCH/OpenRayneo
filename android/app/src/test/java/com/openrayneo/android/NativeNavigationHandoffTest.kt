// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class NativeNavigationHandoffTest {
    @Test fun detachedDisplayCannotWriteAndNewSidUsesCurrentRouteObservation() {
        val params = NativeNavigationStartup.Parameters(NativeNavigationStartup.Profile.RASTER_FRAME,
            2, "ko-KR", "KR", 1, 1, "overseas", "fixture")
        val limits = NativeNavigationCapabilities.RasterLimits(4096,
            NativeNavigationCapabilities.ViewLimits(184, 90, 65536, 16),
            NativeNavigationCapabilities.ViewLimits(540, 220, 262144, 64))
        val caps = NativeNavigationCapabilities(true, false, true, true, limits)
        val firstSid = "0123456789abcdef0123456789abcdef"
        val nextSid = "abcdef0123456789abcdef0123456789"
        fun session(sid: String, code: Int = 0) =
            NativeNavigationStartup.Session(params, sid).apply {
                configureRaster(caps)
                startFrame(1)
                receive(ProtocolCodec.Message(2, params.json().put("sid", sid)
                    .put("code", code).toString(), null, 1, 0, 2))
                receive(ProtocolCodec.Message(4, params.profileJson().put("sid", sid)
                    .put("runtime_version", "fixture").toString(), null, 1, 0, 2))
            }
        var measuredAt = 1000L
        var remaining = 300
        var epoch = 0L
        var closed = false
        val route = object : NativeLiveNavigation.Route {
            override val parameters = params
            override val generation = 1L
            override val token = "retained-course"
            override val observationEpoch get() = epoch
            override fun observation() = if (closed) null else NativeLiveNavigation.Observation(
                NativePhoneGuidance.Snapshot(measuredAt, 1, 0, 0, 0, -1, 100, remaining,
                    -1, "", "", "fixture", false, false), null, null)
            override fun close() { closed = true }
        }
        val old = session(firstSid)
        val first = NativeLiveNavigation(old, route)
        val queued = checkNotNull(first.next(2, 1100))
        first.close(closeRoute = false)
        assertFalse(closed)
        assertFalse(first.canWrite(queued, 1150))
        assertNull(first.next(3, 1150))
        old.closeFrame(4)
        // A rejected replacement must not send guidance or destroy the tracker.
        val rejected = NativeLiveNavigation(session(nextSid, 6), route)
        assertNull(rejected.next(5, 1200))
        rejected.close(closeRoute = false)
        assertFalse(closed)
        // During the detached interval the real route owner can publish newer progress.
        measuredAt = 5000
        remaining = 200
        val restoredSid = "11112222333344445555666677778888"
        val restoredSession = session(restoredSid)
        val restored = NativeLiveNavigation(restoredSession, route)
        val fresh = checkNotNull(restored.next(6, 5100))
        assertEquals(5000L, fresh.observedAtMs)
        val body = org.json.JSONObject(ProtocolCodec.message(ProtocolCodec.StreamDecoder()
            .append(fresh.packet).single().payload).json!!)
        assertEquals(restoredSid, body.getString("sid"))
        assertEquals(route.token, body.getString("route_token"))
        val report = params.profileJson().put("sid", restoredSid).put("route_revision", 1)
            .put("route_generation", 1).put("route_token", route.token)
            .put("reason", "HUD_FIRST_FRAME").put("last_guidance_seq", 1)
            .put("hud_first_frame_ms", 200)
        fun hud(sid: String) = ProtocolCodec.Message(0x32, org.json.JSONObject(report.toString())
            .put("sid", sid).toString(), null, 1, 0, 1)
        restoredSession.receive(hud(firstSid))
        assertFalse(restored.freshHudEvidence(5150))
        restoredSession.receive(hud(restoredSid))
        assertFalse(restored.freshHudEvidence(5150)) // peer report alone
        restored.written(fresh, true, 5200)
        assertTrue(restored.freshHudEvidence(5200))
        assertFalse(restored.freshHudEvidence(8000))
        epoch++
        assertFalse(restored.freshHudEvidence(5250))
        restored.close()
        assertTrue(closed)
    }
}
