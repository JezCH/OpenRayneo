// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class CompanionRoutePolicyTest {
    @Test fun containsAllExistingDetails() {
        assertEquals(setOf("settings", "feature-controls", "system-status", "app-update",
            "local-clock", "about-you", "model", "computer", "diagnostics", "voice-settings",
            "voice-profiles", "device-settings", "content", "teleprompter", "agent-api", "navigation",
            "connection", "display-controls", "translation", "captions", "media-captions", "korean-wake",
            "korean-glyphs", "phone-notifications", "phone-media", "record-migration"), CompanionRoutePolicy.titles.keys)
        assertTrue(CompanionRoutePolicy.titles.values.all { it.isNotBlank() })
    }

    @Test fun returnsToExistingRouteAndDiscardsOnlyPoppedState() {
        val stack = listOf("settings", "voice-settings", "system-status", "device-settings")
        val next = CompanionRoutePolicy.open(stack, "voice-settings")
        assertEquals(listOf("settings", "voice-settings"), next)
        assertEquals(listOf("system-status", "device-settings"), CompanionRoutePolicy.removed(stack, next))
    }

    @Test fun backAndExitRetainOnlyActiveAncestors() {
        val stack = listOf("settings", "model")
        assertEquals(listOf("settings"), CompanionRoutePolicy.back(stack))
        assertEquals(listOf("model"), CompanionRoutePolicy.removed(stack, CompanionRoutePolicy.back(stack)))
        assertEquals(stack, CompanionRoutePolicy.removed(stack, emptyList()))
        assertEquals(emptyList<String>(), CompanionRoutePolicy.back(emptyList()))
    }

    @Test fun externalTextIsAValidationOnlyAdditionalRoute() {
        val stack = listOf("settings")
        assertNull(CompanionRoutePolicy.title("external-hud"))
        assertEquals(stack, CompanionRoutePolicy.open(stack, "external-hud"))
        assertNotNull(CompanionRoutePolicy.title("external-hud", validation = true))
        assertEquals(stack + "external-hud", CompanionRoutePolicy.open(stack, "external-hud", validation = true))
        assertEquals(26, CompanionRoutePolicy.titles.size)
        assertEquals(stack + "phone-media", CompanionRoutePolicy.open(stack, "phone-media"))
    }

    @Test fun focusedEntriesReuseExistingWorkspaceTitleAndPreserveReturnPath() {
        assertEquals(CompanionRoutePolicy.title("voice-settings"), CompanionRoutePolicy.title("voice-asr"))
        assertEquals(CompanionRoutePolicy.title("content"), CompanionRoutePolicy.title("content-tasks"))
        val stack = listOf("korean-wake")
        val focused = CompanionRoutePolicy.open(stack, "voice-asr")
        assertEquals(stack + "voice-asr", focused)
        assertEquals(stack, CompanionRoutePolicy.back(focused))
        assertEquals(listOf("voice-asr"), CompanionRoutePolicy.removed(focused, stack))
        assertEquals(listOf("content-tasks"), CompanionRoutePolicy.open(emptyList(), "content-tasks"))
        assertEquals(focused, CompanionRoutePolicy.open(focused, "voice-asr"))
        assertNull(CompanionRoutePolicy.title("voice-unknown"))
        listOf("voice-asr", "voice-settings", "voice-alerts", "voice-recording", "voice-memory", "voice-summary").forEachIndexed { index, route ->
            assertEquals(index, CompanionRoutePolicy.voiceCategory(route))
            assertEquals(CompanionRoutePolicy.title("voice-settings"), CompanionRoutePolicy.title(route))
            assertEquals(stack + route, CompanionRoutePolicy.open(stack, route))
        }
        listOf("content", "content-tasks", "content-schedule", "content-weather").forEachIndexed { index, route ->
            assertEquals(index, CompanionRoutePolicy.contentPage(route))
            assertEquals(CompanionRoutePolicy.title("content"), CompanionRoutePolicy.title(route))
            assertEquals(stack + route, CompanionRoutePolicy.open(stack, route))
        }
    }

    @Test fun connectionManagementAndDisplayControlsAreSeparateDestinations() {
        assertEquals("안경 연결 관리", CompanionRoutePolicy.title("connection"))
        assertEquals("안경 화면 및 오디오", CompanionRoutePolicy.title("display-controls"))
        val stack = listOf("display-controls")
        val next = CompanionRoutePolicy.open(stack, "connection")
        assertEquals(listOf("display-controls", "connection"), next)
        assertEquals(stack, CompanionRoutePolicy.back(next))
        assertEquals(stack, CompanionRoutePolicy.open(next, "display-controls"))
    }

    @Test fun searchableCatalogueKeepsVisibleSettingsAndToolAliasesDiscoverable() {
        fun tools(query: String) = CompanionRoutePolicy.tools.filter {
            CompanionRoutePolicy.matchesTool(it, CompanionRoutePolicy.searchTerms(query))
        }.map { it.id }
        fun settings(query: String) = CompanionRoutePolicy.settings.filter {
            CompanionRoutePolicy.matchesSetting(it, CompanionRoutePolicy.searchTerms(query))
        }.map { it.id }
        for (query in listOf("밝기", "화면 위치", "제스처", "다이얼", "절전", "표시등")) {
            assertTrue(query, "device-settings" in settings(query))
            assertTrue(query, CompanionRoutePolicy.settingShortcuts(CompanionRoutePolicy.searchTerms(query), false).any { it.id == "device-settings" })
        }
        assertTrue("connection" in settings("재연결"))
        assertTrue("connection" in settings("공식 앱"))
        assertTrue(CompanionRoutePolicy.settingShortcuts(CompanionRoutePolicy.searchTerms("블루투스"), false).any { it.id == "connection" })
        assertEquals(listOf("phone-media"), tools("LRC"))
        assertEquals(listOf("content-weather"), tools("날씨"))
        assertEquals(setOf("content-tasks", "content-schedule", "content-weather"), tools("할 일 일정 날씨").toSet())
        assertEquals(listOf("phone-media"), CompanionRoutePolicy.toolShortcuts(CompanionRoutePolicy.searchTerms("LRC")).map { it.id })
        assertFalse(CompanionRoutePolicy.toolShortcuts(CompanionRoutePolicy.searchTerms("원고")).any { it.id == "teleprompter" })
    }

    @Test fun invalidDestinationDoesNotAlterStackAndNewRouteAppends() {
        val stack = listOf("settings")
        assertEquals(stack, CompanionRoutePolicy.open(stack, "unknown"))
        assertEquals(listOf("settings", "system-status"), CompanionRoutePolicy.open(stack, "system-status"))
        assertEquals(stack, CompanionRoutePolicy.open(stack, "settings"))
    }
}
