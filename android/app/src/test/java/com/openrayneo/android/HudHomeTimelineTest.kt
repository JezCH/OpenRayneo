// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
class HudHomeTimelineTest {
    private val day = LocalDate.of(2027,1,3)
    private val zone = ZoneId.of("Asia/Seoul")
    private val start = day.atStartOfDay(zone).toEpochSecond()
    @Test fun binsClipToLocalDayAndDoNotIncludeExactEnd() {
        val timeline = hudHomeTimeline(day,zone,listOf(
            start-3600 to start+1,
            start+9*3600 to start+10*3600,
            start+23*3600 to start+90000
        ))!!
        assertEquals((1 shl 0) or (1 shl 9) or (1 shl 23),timeline.mask)
        assertEquals("2027-01-03",timeline.date)
    }
    @Test fun unknownAndNonstandardDayNotShownAsEmpty() {
        assertNull(hudHomeTimeline(day,zone,emptyList()))
        assertNull(hudHomeTimeline(day,zone,listOf(start to start)))
        assertNull(hudHomeTimeline(LocalDate.of(2027,3,14),ZoneId.of("America/New_York"),listOf(start to start+3600)))
        assertEquals(0,hudHomeTimeline(day,zone,listOf(start-7200 to start-3600))!!.mask)
    }
    @Test fun selectedScheduleOnlyExportsDateAndMask() {
        val timeline=HudHomeTimeline(day.toString(),512)
        val facts=HudHomeFacts.unavailable().copy(timeline=timeline)
        assertFalse(HudHomeFrame(HudHomeProfile(metrics=listOf(HudHomeMetric.AI)),facts).json().has("timeline"))
        val json=HudHomeFrame(HudHomeProfile(metrics=listOf(HudHomeMetric.SCHEDULE)),facts).json().getJSONObject("timeline")
        assertEquals(2,json.length());assertEquals(512,json.getInt("mask"))
    }
}
