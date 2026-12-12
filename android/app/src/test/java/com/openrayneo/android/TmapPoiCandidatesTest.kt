// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class TmapPoiCandidatesTest {
    @Test fun documentedEntranceAndExplicitCandidates() {
        val raw = """{"searchPoiInfo":{"totalCount":"2","pois":{"poi":[{"id":"1","name":"역","pnsLat":"37.51","pnsLon":"127.01","frontLat":"37.50","frontLon":"127.00"},{"id":"2","name":"역 2","frontLat":"37.52","frontLon":"127.02"}]}}}"""
        val rows = TmapWalkingRoute.candidates(raw)
        assertEquals(2,rows.size)
        assertEquals(37.50,rows[0].point.latitude,0.000001)
        assertEquals(127.02,rows[1].point.longitude,0.000001)
    }
    @Test fun differentEntrancesWithSamePoiIdRemainDistinct() {
        val raw = """{"searchPoiInfo":{"pois":{"poi":[{"id":"7","pkey":"70","name":"역 1번 출구","frontLat":"37.51","frontLon":"127.01","upperAddrName":"서울","middleAddrName":"중구","lowerAddrName":"을지로","firstNo":"10","secondNo":"2"},{"id":"7","pkey":"71","name":"역 2번 출구","frontLat":"37.52","frontLon":"127.02"}]}}}"""
        val rows = TmapWalkingRoute.candidates(raw)
        assertEquals(2,rows.size)
        assertEquals("서울 중구 을지로 10-2",rows[0].address)
    }
    @Test fun fixedErrorsDistinguishNoRouteAuthenticationAndQuota() {
        assertTrue(TmapWalkingRoute.failureMessage(204,"도보 경로").contains("경로 미지원"))
        assertTrue(TmapWalkingRoute.failureMessage(401,"도보 경로").contains("App Key"))
        assertTrue(TmapWalkingRoute.failureMessage(429,"도보 경로").contains("호출 한도"))
    }
    @Test fun invalidCoordinatesAreNotCandidates() {
        val raw = """{"searchPoiInfo":{"pois":{"poi":[{"id":"1","name":"invalid","frontLat":"0","frontLon":"0"}]}}}"""
        assertTrue(TmapWalkingRoute.candidates(raw).isEmpty())
    }
}
