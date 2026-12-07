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

    @Test fun separatedVoiceSectionsPreserveExistingRoutesAndTitles() {
        val targets = listOf("voice-asr", "voice-settings", "voice-alerts", "voice-recording", "voice-memory", "voice-summary", "voice-focus", "voice-output")
        val labels = listOf("음성 인식 모델", "언어 및 음성 재생", "기본 AI 호출", "녹음·화자 설정", "기억·개인화 설정", "기록 요약 모델", "자동화·집중 모드", "안경 답변 표시")
        targets.forEachIndexed { i, target ->
            assertTrue(CompanionRoutePolicy.isVoiceEntry(target))
            assertEquals(i, CompanionRoutePolicy.voiceCategory(target))
            assertEquals(labels[i], CompanionRoutePolicy.voiceCategoryTitle(i))
            assertEquals(listOf("settings", target), CompanionRoutePolicy.open(listOf("settings"), target))
        }
        assertFalse(CompanionRoutePolicy.isVoiceEntry("content-weather"))
        assertFalse(CompanionRoutePolicy.isVoiceEntry("voice-unknown"))
        assertNull(CompanionRoutePolicy.voiceCategoryTitle(8))
    }

    @Test fun invalidDestinationDoesNotAlterStackAndNewRouteAppends() {
        val stack = listOf("settings")
        assertEquals(stack, CompanionRoutePolicy.open(stack, "unknown"))
        assertEquals(listOf("settings", "system-status"), CompanionRoutePolicy.open(stack, "system-status"))
        assertEquals(stack, CompanionRoutePolicy.open(stack, "settings"))
    }
}
