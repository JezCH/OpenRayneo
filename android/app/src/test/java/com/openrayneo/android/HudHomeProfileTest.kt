// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class HudHomeProfileTest {
    @Test fun roundTripAndOrder() {
        val profile = HudHomeProfile(HudHomeStyle.INFORMATION, listOf(HudHomeMetric.SCHEDULE, HudHomeMetric.WEATHER, HudHomeMetric.AI, HudHomeMetric.TIMER))
        assertEquals(profile, HudHomeProfile.parse(profile.json()))
        assertEquals(listOf(listOf(HudHomeMetric.SCHEDULE,HudHomeMetric.WEATHER,HudHomeMetric.AI),listOf(HudHomeMetric.TIMER)), profile.pages())
    }
    @Test fun unknownAndDuplicatesFailClosed() {
        assertTrue(runCatching { HudHomeProfile.parse(JSONObject("""{"schema":1,"style":"unknown","metrics":[]}""")) }.isFailure)
        assertTrue(runCatching { HudHomeProfile.parse(JSONObject("""{"schema":1,"style":"optical","metrics":["ai","ai"]}""")) }.isFailure)
    }
    @Test fun unselectedDataNeverLeavesAndUnknownIsNotZero() {
        val profile = HudHomeProfile(metrics = listOf(HudHomeMetric.AI,HudHomeMetric.TASKS))
        val json = HudHomeFrame(profile,HudHomeFacts("연결","기록 세션",mapOf(HudHomeMetric.WEATHER to "19°C",HudHomeMetric.AI to "설정됨"))).json()
        assertFalse(json.toString().contains("19°C"))
        assertEquals("미확인",json.getJSONArray("pages").getJSONArray(0).getJSONObject(1).getString("value"))
        assertEquals("기록 세션",json.getString("priority"))
    }
    @Test fun emptySelectionStillHasOnePage() {
        assertEquals(listOf(emptyList<HudHomeMetric>()),HudHomeProfile(metrics=emptyList()).pages())
    }
}
