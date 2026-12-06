// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a glasses link change may stop, and what it must leave alone (EDITH single-AI structure,
 * "phone-only vs device work"; `04. 개발 로드맵` 2026-12-06).
 *
 * The old behaviour ended every live tool task on a link change or a manual disconnect, so a phone
 * question's weather lookup, a record query and an external Agent's memory search were reported as
 * "결과 미확인 · 재조회하세요" although the glasses had nothing to do with them. These tests pin the
 * table that replaced it: every advertised tool has exactly one side, the phone-local set is an
 * explicit list rather than "everything not obviously device-bound", an unknown tool fails closed
 * to the device side, and only the endpoint itself closing ends phone-only work.
 */
class AgentTaskScopeTest {
    private val cause = AgentTaskScope.Cause.LINK_LOSS
    private val endpoint = AgentTaskScope.Cause.ENDPOINT_CLOSED

    @Test fun everyAdvertisedToolHasExactlyOneSide() {
        val definitions = CompanionTools.definitions()
        val advertised = (0 until definitions.length()).map {
            definitions.getJSONObject(it).getJSONObject("function").getString("name")
        }.toSet()
        // The advertised catalog and the fixed scope agree; neither can grow alone.
        assertEquals(advertised, ToolSchemaScope.ALL)
        assertTrue("phone-only tools must be advertised tools: ${AgentTaskScope.phoneOnly - advertised}",
            advertised.containsAll(AgentTaskScope.phoneOnly))
        for (name in advertised) {
            assertEquals(name, name in AgentTaskScope.phoneOnly, !AgentTaskScope.cancels(cause, name))
            assertTrue(name, AgentTaskScope.label(name) in setOf("휴대폰 도구", "기기 도구"))
        }
    }

    @Test fun thePhoneLocalSetIsTheExplicitList() {
        // Grows only with a deliberate decision: each name must read/write the phone itself.
        assertEquals(setOf(
            "location_current",
            "weather_current", "weather_search_cities", "weather_get",
            "record_query", "record_annotate", "about_you_read", "memory_search", "memory_reference",
        ), AgentTaskScope.phoneOnly)
    }

    @Test fun workThatReachesTheGlassesEndsWithTheLink() {
        // A representative row from every device group, including the ones a stale list would miss.
        for (name in listOf("navigation_status", "native_navigation_start", "show_notification",
            "display_clear", "device_read", "device_brightness", "device_display", "todo_read",
            "todo_add", "schedule_read", "schedule_add", "dashboard_read", "dashboard_update",
            "weather_push", "teleprompter_start", "teleprompter_control")) {
            assertTrue(name, ToolSchemaScope.ALL.contains(name))
            assertTrue(name, AgentTaskScope.cancels(cause, name))
            assertEquals(name, "기기 도구", AgentTaskScope.label(name))
        }
    }

    @Test fun phoneOnlyWorkSurvivesALinkChange() {
        for (name in AgentTaskScope.phoneOnly) {
            assertFalse(name, AgentTaskScope.cancels(cause, name))
            assertEquals(name, "휴대폰 도구", AgentTaskScope.label(name))
        }
    }

    @Test fun closingTheEndpointEndsEverything() {
        // A token change or a stopped endpoint is not a link event: no task may keep running.
        for (name in ToolSchemaScope.ALL) assertTrue(name, AgentTaskScope.cancels(endpoint, name))
        for (name in listOf("", "future_tool", "memory_reference_v2")) assertTrue(name, AgentTaskScope.cancels(endpoint, name))
    }

    @Test fun anUnknownToolFailsClosedToTheDeviceSide() {
        // An unclassified future tool is stopped by the link event that would break it.
        for (name in listOf("", "future_tool", "memory_reference_v2", "record_query_plus")) {
            assertTrue(name, AgentTaskScope.cancels(cause, name))
            assertEquals(name, "기기 도구", AgentTaskScope.label(name))
        }
    }

    @Test fun everyWriteStaysBoundToTheDevice() {
        // A write that changed the glasses is never left running after the link it wrote through.
        for (name in ToolSchemaScope.ALL.filter { CompanionTools.mutates(it) }) {
            assertTrue(name, AgentTaskScope.cancels(cause, name))
        }
    }
}
