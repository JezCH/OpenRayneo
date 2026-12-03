// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class RouteLocationPolicyTest {
    private val ttl = 3_000L
    private fun rejected(mock: Boolean = false, hasAccuracy: Boolean = true,
                         accuracy: Double = 10.0, lat: Double = 37.0,
                         lon: Double = 127.0, stamp: Long = 10_000L, now: Long = 10_100L) =
        RouteLocationPolicy.rejection(mock, hasAccuracy, accuracy, lat, lon, stamp, now, ttl)

    @Test fun validMeasuredFixAndBoundary() {
        assertNull(rejected())
        assertNull(rejected(accuracy = 25.0, now = 12_999L))
        assertEquals("accuracy", rejected(accuracy = 25.01))
        assertEquals("stale", rejected(now = 13_000L))
    }

    @Test fun rejectMockCoarseInvalidAndFuture() {
        assertEquals("mock", rejected(mock = true))
        assertEquals("accuracy", rejected(hasAccuracy = false))
        assertEquals("accuracy", rejected(accuracy = Double.NaN))
        assertEquals("accuracy", rejected(accuracy = -1.0))
        assertEquals("coordinate", rejected(lat = 91.0))
        assertEquals("coordinate", rejected(lon = Double.POSITIVE_INFINITY))
        assertEquals("stale", rejected(stamp = 0L))
        assertEquals("stale", rejected(stamp = 10_200L))
    }

    @Test fun healthySourceDoesNotAlternateOrReplay() {
        val stream = RouteLocationPolicy.Stream(ttl)
        val d = RouteLocationPolicy.Stream.Decision.ACCEPT
        val ignore = RouteLocationPolicy.Stream.Decision.IGNORE
        assertEquals(d, stream.accept("fused", 10_000, 10_000))
        assertEquals(ignore, stream.accept("gps", 10_100, 10_100))
        assertEquals(ignore, stream.accept("fused", 10_000, 10_200))
        assertEquals(d, stream.accept("fused", 11_000, 11_000))
        assertEquals(ignore, stream.accept("gps", 12_000, 12_000))
    }

    @Test fun staleActiveSourceSwitchesWithoutRenewingOldEvidence() {
        val stream = RouteLocationPolicy.Stream(ttl)
        assertEquals(RouteLocationPolicy.Stream.Decision.ACCEPT, stream.accept("gps", 10_000, 10_000))
        assertEquals(RouteLocationPolicy.Stream.Decision.IGNORE, stream.accept("fused", 10_001, 13_001))
        assertEquals(RouteLocationPolicy.Stream.Decision.SWITCH, stream.accept("fused", 13_001, 13_001))
        assertEquals(RouteLocationPolicy.Stream.Decision.IGNORE, stream.accept("gps", 12_999, 13_001))
    }

    @Test fun invalidUnselectedSourceDoesNotCancelHealthySource() {
        val stream = RouteLocationPolicy.Stream(ttl)
        stream.accept("fused", 10_000, 10_000)
        assertFalse(stream.invalidate("gps"))
        assertFalse(stream.invalidate("fused", 9_999))
        assertEquals(RouteLocationPolicy.Stream.Decision.IGNORE, stream.accept("gps", 10_100, 10_100))
        assertTrue(stream.invalidate("fused", 10_100))
        assertEquals(RouteLocationPolicy.Stream.Decision.ACCEPT, stream.accept("gps", 10_200, 10_200))
        assertEquals(RouteLocationPolicy.Stream.Decision.IGNORE, stream.accept("fused", 10_150, 10_250))
    }
}
