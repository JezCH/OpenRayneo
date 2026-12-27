// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class NativeRouteTurnMarkerTest {
    private fun p(x: Float, y: Float) = NativeRouteTurnMarker.Pixel(x, y)
    private fun index(i: Int? = 2, maneuver: Int = 7, distance: Int = 80,
                      fixAt: Long = 1000, guidanceAt: Long = 1000) =
        NativeRouteTurnMarker.acceptedIndex(i, 5, maneuver, distance, fixAt, guidanceAt)

    @Test fun onlyVerifiedInteriorManeuverOfSameMeasurementIsMarked() {
        assertEquals(2, index())
        assertEquals(2, index(distance = 0))
        for (i in listOf(null, -1, 0, 5, 6)) assertNull(index(i = i))
        for (m in listOf(0, 2, 11, 20, 23, 24)) assertNull(index(maneuver = m))
        assertNull(index(distance = -1))
        assertNull(index(fixAt = 1000, guidanceAt = 1001))
        assertNull(index(fixAt = -1, guidanceAt = -1))
    }

    @Test fun rotationMatchesCanvasAroundTheForwardBiasedAnchor() {
        val anchor = p(92f,60f)
        val east = NativeRouteTurnMarker.rotated(p(112f,60f),anchor,-90f)
        assertEquals(92f,east.x,0.001f)
        assertEquals(40f,east.y,0.001f)
        val north = NativeRouteTurnMarker.rotated(p(92f,40f),anchor,-180f)
        assertEquals(92f,north.x,0.001f)
        assertEquals(80f,north.y,0.001f)
    }

    @Test fun markerNeverClampsOrOverlapsHigherPriorityHudMarks() {
        fun visible(x: Float,y: Float,compass: Boolean = true,label: Float = 55f,
                    occupied: List<NativeRouteTurnMarker.Occupied> = emptyList()) =
            NativeRouteTurnMarker.visible(p(x,y),7f,184,90,occupied,compass,label)
        assertTrue(visible(100f,35f))
        assertFalse(visible(3f,40f))
        assertFalse(visible(182f,40f))
        assertFalse(visible(165f,20f))
        assertTrue(visible(165f,20f,compass = false))
        assertFalse(visible(50f,78f))
        assertTrue(visible(50f,78f,label = 0f))
        assertFalse(visible(100f,35f,occupied=listOf(NativeRouteTurnMarker.Occupied(p(105f,40f),8f))))
        assertFalse(visible(Float.NaN,35f))
    }

    @Test fun supersededMapEpochIsNotCurrent() {
        assertTrue(NativeRouteTurnMarker.writeEpochCurrent(4,4))
        assertFalse(NativeRouteTurnMarker.writeEpochCurrent(4,5))
    }

    @Test fun matcherUsesTheActualProviderPointAndDoesNotInventAnAction() {
        val points = listOf(NaverWalkingCourse.Point(37.5,127.0),
            NaverWalkingCourse.Point(37.5005,127.0), NaverWalkingCourse.Point(37.5005,127.0006))
        val turn = OfflineWalkingRoute.Turn(1,0,0,0.0,0,"우회전",7)
        val course = NaverWalkingCourse.Course(points)
        val route = OfflineWalkingRoute.Route(course,listOf(turn),null,null,"tmap",points.last())
        val fix = OfflineRouteProgress.Fix(NaverWalkingCourse.Point(37.50025,127.0),2.0,1000)
        val result = OfflineRouteProgress.assess(route,fix,1000)
        assertEquals(1,result.rasterTurnIndex)
        assertEquals(7,checkNotNull(OfflineNativeRoute.snapshot(checkNotNull(result.progress),
            checkNotNull(OfflineNativeRoute.verifiedWire()))).maneuver)
        assertNull(OfflineRouteProgress.assess(route,fix,4000).rasterTurnIndex)
        val imported = OfflineWalkingRoute.Route(course,emptyList(),null,null,"gpx",points.last())
        assertNull(OfflineRouteProgress.assess(imported,fix,1000).rasterTurnIndex)
        val gapPoints = points + NaverWalkingCourse.Point(37.52,127.0)
        val gap = OfflineWalkingRoute.Route(NaverWalkingCourse.Course(gapPoints),
            listOf(turn),null,null,"gpx",gapPoints.last())
        assertNull(OfflineRouteProgress.assess(gap,fix,1000).rasterTurnIndex)
    }
}
