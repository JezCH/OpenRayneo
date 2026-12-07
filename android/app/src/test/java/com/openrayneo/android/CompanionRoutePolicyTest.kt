// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class CompanionRoutePolicyTest {
    @Test fun containsAllExistingDetails() {
        assertEquals(setOf("settings", "feature-controls", "system-status", "app-update",
            "local-clock", "about-you", "model", "computer", "diagnostics", "voice-settings",
            "voice-profiles", "device-settings", "content", "teleprompter", "agent-api", "navigation",
            "display-controls", "translation", "captions", "media-captions", "korean-wake",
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
        assertEquals(25, CompanionRoutePolicy.titles.size)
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
    }

    @Test fun featureCatalogueUsesExistingWorkspacesAndDistinctFocusedEntries() {
        val tools = CompanionRoutePolicy.tools
        val settings = CompanionRoutePolicy.voiceSettings
        val all = tools + settings
        assertEquals(all.size, all.map { it.id }.distinct().size)
        for (entry in all) {
            if (entry.route != null) assertNotNull(entry.id, CompanionRoutePolicy.title(entry.route))
            else assertTrue(entry.tab in listOf(0, 1, 2, 3, 4))
        }
        assertEquals(listOf(1, 2, 3), listOf("content-tasks", "content-schedule", "content-weather").map(CompanionRoutePolicy::contentPage))
        assertEquals(listOf(1, 0, 2, 3, 4, 5), settings.map { CompanionRoutePolicy.voiceCategory(checkNotNull(it.route)) })
        assertTrue(tools.single { it.id == "navigation" }.matches(listOf("지도", "GPX")))
        assertTrue(tools.single { it.id == "captions" }.matches(listOf("영상", "자막")))
        assertEquals(listOf("weather"), tools.filter { it.matches(listOf("날씨")) }.map { it.id })
        assertEquals(setOf("tasks", "schedule", "weather"), tools.filter {
            it.matches(listOf("할", "일", "·", "일정", "·", "날씨"))
        }.map { it.id }.toSet())
        assertEquals(CompanionRoutePolicy.Owner.MEMORY, tools.single { it.id == "records" }.owner)
        assertEquals(CompanionRoutePolicy.Owner.DEVICE, tools.single { it.id == "display" }.owner)
        val stack = listOf("settings", "content-tasks")
        val next = CompanionRoutePolicy.open(stack, "content-weather")
        assertEquals(stack + "content-weather", next)
        assertEquals(stack, CompanionRoutePolicy.back(next))
    }

    @Test fun invalidDestinationDoesNotAlterStackAndNewRouteAppends() {
        val stack = listOf("settings")
        assertEquals(stack, CompanionRoutePolicy.open(stack, "unknown"))
        assertEquals(listOf("settings", "system-status"), CompanionRoutePolicy.open(stack, "system-status"))
        assertEquals(stack, CompanionRoutePolicy.open(stack, "settings"))
    }
}
