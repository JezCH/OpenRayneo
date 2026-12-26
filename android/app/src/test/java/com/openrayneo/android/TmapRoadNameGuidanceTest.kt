// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TmapRoadNameGuidanceTest {
    private val start = NaverWalkingCourse.Point(37.5,127.0)
    private val middle = NaverWalkingCourse.Point(37.5005,127.0)
    private val end = NaverWalkingCourse.Point(37.5005,127.0006)
    private val raw = """{
      "type":"FeatureCollection","features":[
      {"type":"Feature","geometry":{"type":"Point","coordinates":[127.0,37.5]},
        "properties":{"index":0,"pointType":"SP","turnType":200,"totalTime":100}},
      {"type":"Feature","geometry":{"type":"LineString","coordinates":[[127.0,37.5],[127.0,37.5005]]},
        "properties":{"index":1,"name":"청라대로","roadName":"청라대로","time":50}},
      {"type":"Feature","geometry":{"type":"Point","coordinates":[127.0,37.5005]},
        "properties":{"index":2,"pointType":"GP","name":"교차로 상점","turnType":13,"description":"우회전"}},
      {"type":"Feature","geometry":{"type":"LineString","coordinates":[[127.0,37.5005],[127.0006,37.5005]]},
        "properties":{"index":3,"name":"청라한내로","time":50}},
      {"type":"Feature","geometry":{"type":"Point","coordinates":[127.0006,37.5005]},
        "properties":{"index":4,"pointType":"EP","turnType":201}}]}"""
    private fun parse(value: String = raw) = TmapWalkingRoute.parse(value,start,end,10_000L)
    private fun progress(route: OfflineWalkingRoute.Route, point: NaverWalkingCourse.Point,
                         accuracy: Double = 2.0): OfflineRouteProgress.Progress =
        checkNotNull(OfflineRouteProgress.match(route,OfflineRouteProgress.Fix(point,accuracy,1000L),1000L))

    @Test fun realRoadNamesReachTheExistingNativeGuidanceFields() {
        val route = parse()
        assertEquals(listOf("청라대로","청라한내로"),route.segmentRoadNames)
        val p = progress(route,NaverWalkingCourse.Point(37.50025,127.0))
        val s = checkNotNull(OfflineNativeRoute.snapshot(p,checkNotNull(OfflineNativeRoute.verifiedWire())))
        assertEquals("청라대로",s.currentRoadName)
        assertEquals("청라한내로",s.nextRoadName)
        assertEquals("우회전",s.instruction)
        assertEquals(7,s.maneuver)
        val after = progress(route,NaverWalkingCourse.Point(37.5005,127.0003))
        assertEquals("청라한내로",after.currentRoadName)
        assertEquals("",after.nextRoadName)
    }

    @Test fun junctionUncertaintyDoesNotPickOneOfTwoRoads() {
        val p = progress(parse(),middle,3.0)
        assertEquals("",p.currentRoadName)
        assertEquals("청라한내로",p.nextRoadName)
        val same = parse(raw.replace("청라한내로","청라대로"))
        assertEquals("청라대로",progress(same,middle,3.0).currentRoadName)
    }

    @Test fun missingConflictingAndOversizedNamesDoNotBreakRoute() {
        val absent = parse(raw.replace("\"name\":\"청라한내로\",",""))
        assertEquals(listOf("청라대로",""),absent.segmentRoadNames)
        assertEquals("",progress(absent,NaverWalkingCourse.Point(37.50025,127.0)).nextRoadName)
        val conflict = parse(raw.replace("\"roadName\":\"청라대로\"","\"roadName\":\"다른 도로\""))
        assertEquals("",conflict.segmentRoadNames.first())
        val properties = JSONObject().put("name","가".repeat(65))
        assertEquals("",TmapWalkingRoute.segmentRoadName(properties))
        assertEquals("가".repeat(64),TmapWalkingRoute.segmentRoadName(properties.put("name","가".repeat(64))))
        assertEquals("",TmapWalkingRoute.segmentRoadName(properties.put("name","가\n나")))
        assertEquals("",TmapWalkingRoute.segmentRoadName(properties.put("name",123)))
        assertEquals("",TmapWalkingRoute.segmentRoadName(properties.put("name",JSONObject.NULL)))
    }

    @Test fun smallProviderGapDoesNotInheritARoadName() {
        val route = parse(raw.replace("[[127.0,37.5005],[127.0006,37.5005]]",
            "[[127.00002,37.5005],[127.0006,37.5005]]"))
        assertEquals(listOf("청라대로","","청라한내로"),route.segmentRoadNames)
        assertEquals("",progress(route,NaverWalkingCourse.Point(37.50025,127.0)).nextRoadName)
    }

    @Test fun nonTmapGeometryDoesNotAcquireRoadNames() {
        val original = parse()
        val gpx = OfflineWalkingRoute.Route(original.course,emptyList(),null,null,"gpx",end)
        val p = progress(gpx,NaverWalkingCourse.Point(37.50025,127.0))
        assertEquals("",p.currentRoadName)
        assertEquals("",p.nextRoadName)
    }
}
