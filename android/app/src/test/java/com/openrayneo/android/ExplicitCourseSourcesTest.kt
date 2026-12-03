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
