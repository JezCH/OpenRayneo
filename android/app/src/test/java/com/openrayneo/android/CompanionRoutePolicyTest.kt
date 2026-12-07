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
        assertEquals("음성 인식 모델", CompanionRoutePolicy.title("voice-asr"))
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

    @Test fun settingsShortcutsOpenTheExistingEditorAtTheRequestedSection() {
        val targets = mapOf("voice-settings" to 1, "voice-asr" to 0, "voice-call" to 2,
            "voice-recording" to 3, "voice-memory" to 4, "voice-summary" to 5, "voice-automation" to 6)
        assertEquals(targets.size, targets.values.toSet().size)
        for ((route, category) in targets) {
            assertEquals(category, CompanionRoutePolicy.voiceCategory(route))
            assertNotNull(CompanionRoutePolicy.title(route))
            val stack = listOf("settings", route)
            assertEquals(stack, CompanionRoutePolicy.open(listOf("settings"), route))
            assertEquals(listOf("settings"), CompanionRoutePolicy.back(stack))
        }
        assertNull(CompanionRoutePolicy.voiceCategory("unknown"))
    }

    @Test fun invalidDestinationDoesNotAlterStackAndNewRouteAppends() {
        val stack = listOf("settings")
        assertEquals(stack, CompanionRoutePolicy.open(stack, "unknown"))
        assertEquals(listOf("settings", "system-status"), CompanionRoutePolicy.open(stack, "system-status"))
        assertEquals(stack, CompanionRoutePolicy.open(stack, "settings"))
    }
}
