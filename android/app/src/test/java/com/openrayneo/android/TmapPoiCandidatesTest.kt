// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class TmapPoiCandidatesTest {
    @Test fun pedestrianEntranceAndExplicitCandidates() {
        val raw = """{"searchPoiInfo":{"totalCount":"2","pois":{"poi":[{"id":"1","name":"역","pnsLat":"37.51","pnsLon":"127.01","frontLat":"37.50","frontLon":"127.00"},{"id":"2","name":"역 2","frontLat":"37.52","frontLon":"127.02"}]}}}"""
        val rows = TmapWalkingRoute.candidates(raw)
        assertEquals(2,rows.size)
        assertEquals(37.51,rows[0].point.latitude,0.000001)
        assertEquals(127.02,rows[1].point.longitude,0.000001)
    }
    @Test fun invalidCoordinatesAreNotCandidates() {
        val raw = """{"searchPoiInfo":{"pois":{"poi":[{"id":"1","name":"invalid","frontLat":"0","frontLon":"0"}]}}}"""
        assertTrue(TmapWalkingRoute.candidates(raw).isEmpty())
    }
}
