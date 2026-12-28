// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class CompanionRoutePolicyTest {
    @Test fun opticalTabWidthsKeepFullLabelsAndMinimumTargets() {
        val normal = opticalTabWidths(385f, listOf(48f, 56f, 48f, 48f, 56f))
        assertEquals(List(5) { 77f }, normal)
        val large = listOf(48f, 72f, 48f, 48f, 72f)
        val narrow = opticalTabWidths(312f, large)
        assertEquals(312f, narrow.sum(), .001f)
        assertTrue(narrow.zip(large).all { (width, minimum) -> width >= minimum })
        assertTrue(narrow[1] > narrow[0])
        val extreme = opticalTabWidths(240f, large)
        assertEquals(large, extreme)
        assertTrue(extreme.sum() > 240f)
        assertEquals(listOf(48f), opticalTabWidths(20f, listOf(12f)))
        assertTrue(opticalTabWidths(312f, emptyList()).isEmpty())
    }

    @Test fun containsAllExistingDetails() {
        assertEquals(setOf("settings", "work", "feature-controls", "system-status", "nexus", "device-overview", "follow-up-inbox", "app-update",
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
        assertEquals(30, CompanionRoutePolicy.titles.size)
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

    @Test fun diagnosticCatalogueAndReceiptLinksResolveExistingWorkspaces() {
        val catalogue = CompanionRoutePolicy.features
        assertEquals(catalogue.size, catalogue.map { it.id }.distinct().size)
        assertEquals(catalogue.filter { it.setting != null }.map { it.id }.toSet(),
            CompanionRoutePolicy.settings.map { it.id }.toSet())
        for (feature in catalogue) {
            feature.route?.let { route ->
                assertNotNull(CompanionRoutePolicy.title(route))
                assertEquals(listOf(route), CompanionRoutePolicy.open(emptyList(), route))
            }
            feature.tab?.let { assertTrue(CompanionRoutePolicy.workspaces.any { workspace -> workspace.first == it }) }
        }
        for ((query, route) in mapOf("자기진단" to "system-status", "한글 깨짐" to "korean-glyphs",
            "재연결" to "connection")) {
            val terms = CompanionRoutePolicy.searchTerms(query)
            assertTrue(query, CompanionRoutePolicy.settingShortcuts(terms, false).any { it.route == route })
        }
        val expected = mapOf("todo_read" to "content-tasks", "todo_add" to "content-tasks",
            "todo_update" to "content-tasks", "todo_delete" to "content-tasks",
            "schedule_read" to "content-schedule", "schedule_add" to "content-schedule",
            "schedule_update" to "content-schedule", "schedule_delete" to "content-schedule",
            "device_read" to "device-settings", "device_brightness" to "device-settings",
            "device_display" to "device-settings", "dashboard_read" to "content",
            "dashboard_update" to "content", "navigation_status" to "navigation",
            "native_navigation_start" to "navigation", "stop_navigation_mirroring" to "navigation",
            "weather_push" to "content-weather", "teleprompter_start" to "teleprompter",
            "teleprompter_control" to "teleprompter", "display_clear" to "display-controls",
            "show_notification" to "display-controls")
        for ((tool, route) in expected) {
            val destination = requireNotNull(CompanionRoutePolicy.receiptDestination(tool))
            assertEquals(route, destination.route)
            assertTrue(destination.label.isNotBlank())
            assertEquals(listOf(route), CompanionRoutePolicy.open(emptyList(), route))
        }
        for (tool in listOf("", "unknown", "external-hud", "connection", "todo_add "))
            assertNull(CompanionRoutePolicy.receiptDestination(tool))
    }

    @Test fun settingsMemoryShortcutRetainsOriginAndSharesTheExistingTabState() {
        val target = requireNotNull(CompanionRoutePolicy.searchTabRoute(2))
        val origin = listOf("settings")
        val next = CompanionRoutePolicy.open(origin, target)
        assertEquals(listOf("settings", "memory-library"), next)
        assertEquals("기록", CompanionRoutePolicy.title(target))
        assertEquals(origin, CompanionRoutePolicy.back(next))
        assertEquals(2, CompanionRoutePolicy.detailStateKey(target))
        assertEquals("route:settings", CompanionRoutePolicy.detailStateKey("settings"))
        assertTrue(CompanionRoutePolicy.retainDetailState(target))
        assertFalse(CompanionRoutePolicy.retainDetailState("settings"))
        assertEquals(listOf("memory-library"), CompanionRoutePolicy.removed(next, origin))
        assertEquals(listOf("records"), CompanionRoutePolicy.toolShortcuts(CompanionRoutePolicy.searchTerms("records")).map { it.id })
        for (tab in listOf(-1, 0, 1, 3, 4, 5)) assertNull(CompanionRoutePolicy.searchTabRoute(tab))
        val nested = CompanionRoutePolicy.open(next, "voice-profiles")
        assertEquals(next, CompanionRoutePolicy.back(nested))
        assertEquals(origin, CompanionRoutePolicy.open(nested, "settings"))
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

    @Test fun masterWorkspaceOrderAndCanonicalOwnership() {
        assertEquals(listOf("메인", "EDITH", "기능", "기록", "Nexus"), CompanionRoutePolicy.workspaces.map { it.second })
        assertFalse(CompanionRoutePolicy.workspaces.any { it.first == CompanionRoutePolicy.SYSTEM || it.first == CompanionRoutePolicy.WORK })
        assertEquals("work", CompanionRoutePolicy.features.single { it.id == "work" }.route)
        assertEquals(CompanionRoutePolicy.WORK, CompanionRoutePolicy.detailStateKey("work"))
        assertTrue(CompanionRoutePolicy.retainDetailState("work"))
        assertEquals(listOf("work"), CompanionRoutePolicy.open(emptyList(), "work"))
        assertEquals(CompanionRoutePolicy.NEXUS, CompanionRoutePolicy.workspaces.last().first)
        assertEquals(CompanionRoutePolicy.Owner.NEXUS, CompanionRoutePolicy.features.single { it.id == "nexus" }.owner)
        assertEquals(CompanionRoutePolicy.Owner.SYSTEM, CompanionRoutePolicy.features.single { it.id == "system-management" }.owner)
        assertEquals(setOf("content-tasks", "content-schedule"), CompanionRoutePolicy.workTools.map { it.id }.toSet())
        assertEquals(setOf("captions", "teleprompter", "navigation", "content-weather", "local-clock", "phone-media", "records"),
            CompanionRoutePolicy.primaryTools.map { it.id }.toSet())
        assertTrue(CompanionRoutePolicy.primarySettings.none { it.id in setOf("about-you", "voice-profiles", "teleprompter") })
        assertEquals(listOf("nexus"), CompanionRoutePolicy.open(emptyList(), "nexus"))
        assertEquals(listOf("device-overview"), CompanionRoutePolicy.open(emptyList(), "device-overview"))
        assertEquals(listOf("follow-up-inbox"), CompanionRoutePolicy.open(emptyList(), "follow-up-inbox"))
    }

    @Test fun splitWorkspaceRestoresLegacyHomeChatAndDetailKeys() {
        val p = CompanionRoutePolicy
        assertEquals(p.HOME, p.restoredWorkspace(p.ASSISTANT, false, false))
        assertEquals(p.ASSISTANT, p.restoredWorkspace(p.ASSISTANT, true, false))
        assertEquals(p.ASSISTANT, p.restoredWorkspace(p.ASSISTANT, false, true))
        assertEquals(p.HOME, p.restoredWorkspace(p.WORK, false, false))
        assertEquals(p.HOME, p.restoredWorkspace(p.SYSTEM, false, false))
        assertEquals(p.HOME, p.restoredWorkspace(-1, false, true))
        assertEquals(p.HOME, p.restoredWorkspace(p.HOME, false, true))
        assertEquals(0, p.workspaceStateKey(p.HOME))
        assertEquals("assistant-chat", p.workspaceStateKey(p.ASSISTANT))
        assertEquals(2, p.workspaceStateKey(p.KNOWLEDGE))
        assertEquals(5, p.workspaces.map { p.workspaceStateKey(it.first) }.distinct().size)
    }

    @Test fun invalidDestinationDoesNotAlterStackAndNewRouteAppends() {
        val stack = listOf("settings")
        assertEquals(stack, CompanionRoutePolicy.open(stack, "unknown"))
        assertEquals(listOf("settings", "system-status"), CompanionRoutePolicy.open(stack, "system-status"))
        assertEquals(stack, CompanionRoutePolicy.open(stack, "settings"))
    }
}
