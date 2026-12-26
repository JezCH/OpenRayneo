// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class ExplicitCourseSourcesTest {
    private val start = NaverWalkingCourse.Point(37.5,127.0)
    private val middle = NaverWalkingCourse.Point(37.5002,127.0)
    private val end = NaverWalkingCourse.Point(37.5002,127.0003)
    private val payload = """{
        "type":"FeatureCollection","features":[
        {"type":"Feature","geometry":{"type":"Point","coordinates":[127.0,37.5]},
          "properties":{"index":0,"pointType":"SP","turnType":200,"totalTime":40}},
        {"type":"Feature","geometry":{"type":"LineString","coordinates":[[127.0,37.5],[127.0,37.5002]]},
          "properties":{"index":1,"time":20,"distance":22}},
        {"type":"Feature","geometry":{"type":"Point","coordinates":[127.0,37.5002]},
          "properties":{"index":2,"pointType":"GP","turnType":13,"description":"우회전"}},
        {"type":"Feature","geometry":{"type":"LineString","coordinates":[[127.0,37.5002],[127.0003,37.5002]]},
          "properties":{"index":3,"time":20,"distance":26}},
        {"type":"Feature","geometry":{"type":"Point","coordinates":[127.0003,37.5002]},
          "properties":{"index":4,"pointType":"EP","turnType":201}}]}"""

    @Test fun tmapUsesOrderedGeometryAndProviderTime() {
        val r=TmapWalkingRoute.parse(payload,start,end,10000L)
        assertEquals("tmap",r.provider)
        assertEquals(listOf(start,middle,end),r.course.points)
        assertEquals(listOf(0.0,20.0,40.0),r.pointTimesSeconds)
        assertEquals(1,r.turns.single().pointIndex)
        assertEquals(7,r.turns.single().nativeManeuver)
        assertEquals(end,r.requestedEnd)
        assertTrue(r.usableAt(9999L))
        assertFalse(r.usableAt(10000L))
        assertNull(OfflineRouteProgress.match(r,OfflineRouteProgress.Fix(middle,3.0,10000L),10000L))
    }

    @Test fun officialStyleStartSnapDoesNotInventGeometry() {
        val features = org.json.JSONObject(payload).getJSONArray("features")
        val rows = org.json.JSONArray()
        rows.put(features.getJSONObject(0))
        rows.put(org.json.JSONObject("""{"type":"Feature","geometry":{"type":"Point","coordinates":[127.0,37.50002]},"properties":{"index":1,"pointType":"GP","turnType":200}}"""))
        for(i in 1 until features.length()) {
            val feature = features.getJSONObject(i)
            feature.getJSONObject("properties").put("index",i+1)
            if(i==1) feature.getJSONObject("geometry").getJSONArray("coordinates").put(0,org.json.JSONArray("[127.0,37.50002]"))
            rows.put(feature)
        }
        val r = TmapWalkingRoute.parse(org.json.JSONObject().put("type","FeatureCollection").put("features",rows).toString(),start,end,10000L)
        assertEquals(NaverWalkingCourse.Point(37.50002,127.0),r.course.points.first())
        assertEquals(3,r.course.points.size)
        assertEquals(1,r.turns.size)
    }

    @Test fun unknownPedestrianActionDoesNotBecomeTurnArrow() {
        val r=TmapWalkingRoute.parse(payload.replace("\"turnType\":13","\"turnType\":212"),start,end,10000L)
        assertEquals(0,r.turns.single().nativeManeuver)
        assertEquals(0,TmapWalkingRoute.maneuver(125))
        assertEquals(0,TmapWalkingRoute.maneuver(14))
    }

    @Test fun rejectsDiscontinuousOrIncompleteResponse() {
        assertTrue(runCatching { TmapWalkingRoute.parse(
            payload.replace("[[127.0,37.5002],[127.0003,37.5002]]","[[127.001,37.5002],[127.0003,37.5002]]"),
            start,end,10000L) }.isFailure)
        assertTrue(runCatching { TmapWalkingRoute.parse(payload.replace("\"pointType\":\"EP\"","\"pointType\":\"GP\""),
            start,end,10000L) }.isFailure)
    }

    @Test fun providerSessionAndRerouteRequireOriginalAcceptedSettings() {
        var originalSettingsCurrent = true
        val original = { originalSettingsCurrent }
        assertTrue(OfflineNativeRoute.settingsPermitNewSession(true, original))
        originalSettingsCurrent = false
        assertFalse(OfflineNativeRoute.settingsPermitNewSession(true, original))
        assertFalse(OfflineNativeRoute.settingsPermitNewSession(true, null))
        assertFalse(OfflineNativeRoute.settingsPermitNewSession(true) { error("unreadable") })
        assertTrue(OfflineNativeRoute.settingsPermitNewSession(false, null))
    }

    @Test fun freshMoreAccurateLocationCanReplaceAnOtherwiseHealthySource() {
        val stream = RouteLocationPolicy.Stream(NativePhoneGuidance.VALID_FOR_MS)
        val accept = RouteLocationPolicy.Stream.Decision.ACCEPT
        val ignore = RouteLocationPolicy.Stream.Decision.IGNORE
        val switch = RouteLocationPolicy.Stream.Decision.SWITCH
        assertEquals(accept, stream.accept("fused", 1000L, 1100L, 24.0))
        assertEquals(ignore, stream.accept("gps", 1100L, 1200L, 20.0))
        assertEquals(switch, stream.accept("gps", 1200L, 1300L, 6.0))
        assertEquals(ignore, stream.accept("fused", 1300L, 1400L, 5.0))
        assertEquals(ignore, stream.accept("fused", 1200L, 1400L, 1.0))
        assertEquals(ignore, stream.accept("fused", 1500L, 4500L, 1.0))
        assertEquals(ignore, stream.accept("gps", 1500L, 1600L, Double.NaN))
        assertEquals(ignore, stream.accept("gps", 1500L, 1600L, 26.0))
        assertEquals(accept, stream.accept("gps", 1600L, 1700L, 18.0))
        assertEquals(switch, stream.accept("fused", 1700L, 1800L, 8.0))
        assertEquals(switch, stream.accept("gps", 4800L, 4900L, 20.0))
        assertTrue(stream.invalidate("gps", 4800L))
        assertEquals(ignore, stream.accept("fused", 4800L, 4900L, 3.0))
        assertEquals(accept, stream.accept("fused", 4900L, 5000L, 3.0))
    }

    @Test fun nativeMapRenderingUsesNegotiatedLimitsAndBoundedQualityFallback() {
        val mini = NativeRasterFrame.View.MINI
        val overview = NativeRasterFrame.View.OVERVIEW
        val limits = NativeNavigationCapabilities.RasterLimits(4096,
            NativeNavigationCapabilities.ViewLimits(184, 90, 10000, 2),
            NativeNavigationCapabilities.ViewLimits(540, 220, 20000, 64))
        assertEquals(8192, NativeCourseRaster.negotiatedBytes(limits, mini))
        assertEquals(20000, NativeCourseRaster.negotiatedBytes(limits, overview))
        val calls = mutableListOf<Boolean>()
        val smooth = ByteArray(6000)
        val plain = ByteArray(3000)
        fun draw(aa: Boolean): ByteArray {
            calls.add(aa)
            return if (aa) smooth else plain
        }
        assertSame(smooth, NativeCourseRaster.fitPng(8192, ::draw))
        assertEquals(listOf(true), calls)
        calls.clear()
        assertSame(plain, NativeCourseRaster.fitPng(4096, ::draw))
        assertEquals(listOf(true, false), calls)
        calls.clear()
        val failure = runCatching { NativeCourseRaster.fitPng(2048, ::draw) }.exceptionOrNull()
        assertTrue(failure is NativeCourseRaster.PngLimitExceeded)
        assertEquals(listOf(true, false), calls)
    }

    @Test fun measuredHeadingMiniMapShowsMoreAheadAndKeepsLookupRotationSafe() {
        for (bearing in listOf(0f, 90f, 180f, 270f, 359f)) {
            val v = NativeCourseRaster.viewport(184, 90, true, bearing)
            assertEquals(92f, v.anchorX, 0f)
            assertEquals(60f, v.anchorY, 0f)
            assertEquals(-bearing, v.rotation, 0f)
            assertTrue(v.anchorY > 90 - v.anchorY)
            for (x in listOf(0.0, 184.0)) for (y in listOf(0.0, 90.0)) {
                assertTrue(v.radiusPixels(184, 90) + 1e-9 >=
                    kotlin.math.hypot(x - v.anchorX, y - v.anchorY))
            }
        }
        for (bearing in listOf(null, Float.NaN, Float.POSITIVE_INFINITY, -1f, 360f)) {
            val v = NativeCourseRaster.viewport(184, 90, true, bearing)
            assertEquals(45f, v.anchorY, 0f)
            assertEquals(0f, v.rotation, 0f)
        }
        val overview = NativeCourseRaster.viewport(540, 220, false, 90f)
        assertEquals(270f, overview.anchorX, 0f)
        assertEquals(110f, overview.anchorY, 0f)
        assertEquals(0f, overview.rotation, 0f)
    }

    @Test fun importedCourseFollowsGeometryWithoutInventedGuidance() {
        val course=NaverWalkingCourse.Course(listOf(start,middle,end))
        val r=checkNotNull(GpxCourseRoute.from(course))
        assertEquals("gpx",r.provider)
        assertSame(course,r.course)
        assertEquals(end,r.requestedEnd)
        assertTrue(r.turns.isEmpty())
        assertNull(r.estimatedSeconds)
        val progress=checkNotNull(OfflineRouteProgress.match(r,OfflineRouteProgress.Fix(start,2.0,100L),100L))
        val snapshot=checkNotNull(OfflineNativeRoute.snapshot(progress,checkNotNull(OfflineNativeRoute.verifiedWire())))
        assertEquals(0,snapshot.maneuver)
        assertEquals(-1,snapshot.nextActionDistanceM)
        assertEquals(-1,snapshot.etaSeconds)
        assertTrue(snapshot.routeRemainDistanceM>0)
        assertNull(GpxCourseRoute.from(NaverWalkingCourse.Course(listOf(start,NaverWalkingCourse.Point(37.51,127.0)))))
    }
}
