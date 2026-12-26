// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class RouteRasterProgressTest {
    private fun point(lat: Double, lon: Double = 127.0) = NaverWalkingCourse.Point(lat, lon)
    private fun route(points: List<NaverWalkingCourse.Point>) =
        OfflineWalkingRoute.Route(NaverWalkingCourse.Course(points), emptyList(), null, null, "gpx", points.last())
    private val course = route(listOf(point(37.5), point(37.5005), point(37.501)))
    private fun fix(lat: Double, accuracy: Double = 2.0, stamp: Long = 1_000L) =
        OfflineRouteProgress.Fix(point(lat), accuracy, stamp)
    private fun assess(fix: OfflineRouteProgress.Fix, route: OfflineWalkingRoute.Route = course,
                       now: Long = fix.observedAtMs) = OfflineRouteProgress.assess(route, fix, now)

    @Test fun splitUsesAcceptedGeometryAndKeepsUncertaintyBright() {
        val measured = fix(37.50075)
        val part = checkNotNull(assess(measured).rasterProgress)
        assertEquals(1, part.segment)
        assertTrue(part.fraction in 0.45..0.48)
        assertTrue(part.matches(course, measured))
        assertTrue(part.matchesCourse(course.course, measured.point))
        assertFalse(part.matches(course, measured.copy()))
        assertFalse(part.matchesCourse(course.course, null))
        assertFalse(part.matchesCourse(course.course, point(37.5007)))
        val other = route(course.course.points)
        assertFalse(part.matches(other, measured))
        assertFalse(part.matchesCourse(other.course, measured.point))
    }

    @Test fun backtrackingDoesNotKeepAnOldMaximumProgress() {
        val forward = checkNotNull(assess(fix(37.5008)).rasterProgress)
        val back = checkNotNull(assess(fix(37.5003,stamp = 2_000L)).rasterProgress)
        assertEquals(1,forward.segment)
        assertEquals(0,back.segment)
    }

    @Test fun noEvidenceMeansNoDimming() {
        assertNull(assess(fix(37.5)).rasterProgress)
        assertNull(assess(fix(37.50075, accuracy=26.0)).rasterProgress)
        assertNull(assess(fix(37.50075),now=4_000L).rasterProgress)
        val off = OfflineRouteProgress.Fix(point(37.50075,127.01),2.0,1_000L)
        assertNull(assess(off).rasterProgress)
        val gap = route(listOf(point(37.5),point(37.5005),point(37.52)))
        assertNull(assess(fix(37.50025),gap).rasterProgress)
        val loop = route(listOf(point(37.5),point(37.5005),point(37.5)))
        assertNull(assess(fix(37.50025),loop).rasterProgress)
    }

    @Test fun junctionDoesNotDimTheUncertainIncomingPart() {
        val part = checkNotNull(assess(fix(37.5005, accuracy=5.0)).rasterProgress)
        assertEquals(0,part.segment)
        assertTrue(part.fraction in 0.90..0.92)
    }
}
