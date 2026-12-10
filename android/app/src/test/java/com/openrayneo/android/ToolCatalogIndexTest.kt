// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

/**
 * The tool catalog: what it indexes, what an utterance selects, and what deferring saves
 * (EDITH #11 slice, "deferred tool loading").
 *
 * The catalog is data plus a pure matcher. These tests pin the data (every allowlisted tool is
 * indexed exactly once with specific normalized Korean/English wording), the selection rule
 * (specific wording narrows a group, silence keeps the whole group, nothing else is admitted) and
 * the measurement that justifies the change.
 */
class ToolCatalogIndexTest {
    private val estimator = FreeModelAdmission()

    private fun plan(question: String) = ToolCatalogIndex.plan(question)

    private fun prompt(names: Collection<String>) = SelectedModelToolTransport.instruction(names)

    @Test fun everyAllowlistedToolIsIndexedOnceWithSpecificNormalizedWording() {
        val names = ToolCatalogIndex.entries.map { it.name }
        assertEquals(names.size, names.toSet().size)
        assertEquals(ToolSchemaScope.ALL, names.toSet())
        for (entry in ToolCatalogIndex.entries) {
            assertTrue(entry.name, entry.aliases.isNotEmpty())
            for (alias in entry.aliases) {
                // A normalized alias is what the matcher compares against, so a spaced or
                // capitalized one would silently never match.
                assertEquals(alias, ToolCatalogIndex.normalize(alias))
                assertTrue("${entry.name}:$alias", alias.length >= 2)
            }
            assertEquals(entry.aliases.size, entry.aliases.toSet().size)
            assertEquals(entry.subjects.size, entry.subjects.toSet().size)
            assertEquals(entry.verbs.size, entry.verbs.toSet().size)
            // A subject or verb is only ever used together with the other, so a bare noun cannot
            // select a write; both still have to be in the matcher's normalized form.
            assertTrue(entry.name, entry.subjects.isEmpty() == entry.verbs.isEmpty())
            for (word in entry.subjects + entry.verbs) {
                assertEquals(word, ToolCatalogIndex.normalize(word))
                // A subject is a noun and needs at least two letters; a verb may be a single
                // syllable stem (켜, 꺼, 잡) and is only ever used together with a subject.
                assertTrue("${entry.name}:$word", word.length >= 2 || word in entry.verbs)
            }
            for (companion in entry.companions) {
                assertNotEquals(entry.name, companion)
                assertTrue("${entry.name} -> $companion", companion in ToolSchemaScope.ALL)
                assertNotNull(ToolCatalogIndex.entry(companion))
            }
        }
        // The always-on set is exactly the five read-only state tools, and nothing else claims to be.
        assertEquals(
            listOf("device_read", "todo_read", "schedule_read", "weather_current", "location_current"),
            ToolCatalogIndex.entries.filter { it.alwaysOn }.map { it.name }
        )
        assertEquals(ToolSchemaScope.CORE, ToolCatalogIndex.entries.filter { it.alwaysOn }.map { it.name })
        // Every catalogued group must hold tools; CORE is the flag above, not a group of entries.
        for (group in ToolSchemaScope.Group.entries.filter { it != ToolSchemaScope.Group.CORE }) {
            assertTrue(group.name, ToolCatalogIndex.entries.any { it.group == group })
        }
    }

    @Test fun koreanUtterancesAdmitTheToolTheyNameAndDeferItsSiblings() {
        // question -> tools that must be admitted, tools that must stay deferred.
        val cases = listOf(
            Triple("지금 날씨 어때?", listOf("weather_current"), listOf("memory_reference", "about_you_read", "weather_push")),
            Triple("오늘 비 와?", listOf("weather_current"), listOf("weather_search_cities")),
            Triple("서울 날씨 알려줘", listOf("weather_current", "weather_search_cities", "weather_get"), listOf("weather_push", "memory_reference")),
            Triple("부산 내일 날씨", listOf("weather_search_cities", "weather_get"), listOf("weather_push")),
            Triple("날씨 동기화해줘", listOf("weather_push"), listOf("weather_search_cities", "memory_reference")),
            Triple("할 일 추가해줘", listOf("todo_add"), listOf("todo_update", "todo_delete", "schedule_add", "show_notification")),
            Triple("할 일에 우유 사기 추가해줘", listOf("todo_add"), listOf("schedule_add", "todo_delete")),
            Triple("할 일 완료 처리해줘", listOf("todo_update"), listOf("todo_add", "schedule_add")),
            Triple("할 일 지워줘", listOf("todo_delete"), listOf("schedule_delete")),
            Triple("일정 잡아줘", listOf("schedule_add"), listOf("todo_add", "schedule_update")),
            Triple("내일 3시에 미팅 잡아줘", listOf("schedule_add"), listOf("todo_add", "schedule_delete")),
            Triple("일정 삭제해줘", listOf("schedule_delete"), listOf("schedule_update", "schedule_add")),
            Triple("그 일정 없애줘", listOf("schedule_delete"), listOf("schedule_add")),
            Triple("오늘 오후 2시 치과 예약 추가해줘", listOf("schedule_add"), listOf("todo_add")),
            Triple("안경 밝기 올려줘", listOf("device_brightness"), listOf("device_display", "dashboard_update", "native_navigation_start")),
            Triple("화면 높여줘", listOf("device_display"), listOf("device_brightness", "dashboard_update")),            Triple("위젯 순서 바꿔줘", listOf("dashboard_update", "dashboard_read"), listOf("device_brightness")),
            Triple("내비 시작해줘", listOf("native_navigation_start"), listOf("stop_navigation_mirroring", "navigation_status")),
            Triple("시스템 상태 알려줘", listOf("system_status_read"), listOf("native_navigation_start", "device_brightness")),
            Triple("내비 상태 알려줘", listOf("navigation_status"), listOf("native_navigation_start")),
            Triple("추종 중지해", listOf("stop_navigation_mirroring"), listOf("native_navigation_start")),
            Triple("대본 띄워줘", listOf("teleprompter_start", "teleprompter_control"), listOf("show_notification", "display_clear")),
            Triple("화면 지워줘", listOf("display_clear"), listOf("teleprompter_start", "show_notification")),
            Triple("알림 보내줘", listOf("show_notification"), listOf("display_clear", "teleprompter_start")),
            Triple("타이머 5분 시작해줘", listOf("timer_start"), listOf("todo_add", "timer_control")),
            Triple("타이머 남은 시간 알려줘", listOf("timer_status"), listOf("timer_start", "timer_control")),
            Triple("타이머 취소해줘", listOf("timer_control", "timer_status"), listOf("timer_start")),
            Triple("지난번 대화 기억나?", listOf("memory_reference"), listOf("about_you_read", "weather_push")),
            Triple("내 프로필 알려줘", listOf("about_you_read"), listOf("memory_reference")),
            Triple("녹음에 메모 남겨줘", listOf("record_annotate"), listOf("show_notification"))
        )
        for ((question, must, mustNot) in cases) {
            val names = plan(question).names
            for (name in must) assertTrue("$question must admit $name", name in names)
            for (name in mustNot) assertFalse("$question must defer $name", name in names)
            // The core reads are never deferred: the policy depends on them.
            for (name in ToolSchemaScope.CORE) assertTrue("$question lost $name", name in names)
        }
    }

    @Test fun englishUtterancesAdmitTheSameTools() {
        assertEquals("core+context", plan("what is the weather today").signature.substringBefore(" "))
        assertTrue("weather_current" in plan("what is the weather today").admitted)
        assertTrue("todo_add" in plan("add a todo").admitted)
        assertTrue("device_brightness" in plan("set the glasses brightness to 10").admitted)
        assertTrue("native_navigation_start" in plan("start navigation to the station").admitted)
        assertTrue("memory_reference" in plan("what did we talk about last time").admitted ||
            "memory_reference" in plan("remember when we talked").admitted)
    }

    @Test fun aCityNameSelectsTheSearchAndItsFollowUpWithoutARepairRound() {
        // A city name is the argument of the search tool, so the plan has to carry the whole pair:
        // the inference loop allows one repair, and the second step must already be present.
        val plan = plan("도쿄 날씨 어때")
        assertTrue("weather_search_cities" in plan.admitted)
        assertTrue("weather_get" in plan.admitted)
        assertEquals(listOf("weather_search_cities", "weather_get"), plan.names.filter { it.startsWith("weather_") && it != "weather_current" })
        // Selecting the second step must also carry the prerequisite: weather_get requires
        // a city object returned by search, not coordinates guessed by the model.
        for (question in listOf("도시 날씨", "그 도시 날씨 알려줘", "weather for city")) {
            val direct = plan(question)
            assertEquals(question, listOf("weather_search_cities", "weather_get"),
                direct.names.filter { it.startsWith("weather_") && it != "weather_current" })
        }
    }

    @Test fun phoneStatusIsExplicitLocalReadAndReviewedBoundedTool() {
        for (q in listOf("휴대폰 상태 알려줘", "현재 내 스마트폰 전체 상태 확인해줘", "check my phone status")) {
            assertEquals(q, NativeStatusQuestion.Kind.PHONE_STATUS, NativeStatusQuestion.parseExplicit(q))
            assertTrue(q, "get_phone_status" in plan(q).admitted)
            assertNull(NativeStatusQuestion.parse(q, ConversationSource.REALTIME, false))
            assertNull(NativeStatusQuestion.parse(q, ConversationSource.NATIVE, true))
        }
        for (q in listOf("휴대폰 상태 알려주지 마", "휴대폰 상태 알려줘라고 말했어", "휴대폰 상태 초기화해줘", "안경 상태 알려줘"))
            assertNotEquals(q, NativeStatusQuestion.Kind.PHONE_STATUS, NativeStatusQuestion.parseExplicit(q))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY, NativeStatusQuestion.parseExplicit("휴대폰 배터리 알려줘"))
        assertFalse("get_phone_status" in ToolSchemaScope.CORE)
        assertFalse(CompanionTools.mutates("get_phone_status"))
        assertTrue(SelectedToolApproval.requiresReview("get_phone_status", true, true))
        assertTrue(SelectedToolApproval.requiresReview("get_phone_status", false, false))
        assertFalse(CompanionTools.allowsReadRecovery("get_phone_status"))
        val schema = requireNotNull(ToolSchemaScope.schema("get_phone_status"))
        assertEquals(0, schema.getJSONObject("parameters").getJSONObject("properties").length())
        val b = NativeStatusQuestion.PhoneBattery(51, 100, NativeStatusQuestion.PhoneCharge.UNKNOWN)
        val status = NativeStatusQuestion.PhoneStatus(123L, b, true, "선택 세션 연결", "재생 중", "비공개 곡명",
            "앱 가사 동기화 활성", "FULL", "기록 중", true)
        val json = status.toolResult()
        assertEquals(51, json.getInt("phoneBatteryPercent"))
        assertTrue(json.isNull("phoneCharging"))
        assertFalse(json.getBoolean("physicalHudObserved"))
        assertFalse(json.toString().contains("비공개 곡명"))
        assertTrue(status.answer().contains("비공개 곡명"))
        assertFalse(status.answer(false).contains("비공개 곡명"))
        assertNull(NativeStatusQuestion.PhoneBattery(-1, 100, NativeStatusQuestion.PhoneCharge.UNKNOWN).percent)
        assertNull(NativeStatusQuestion.PhoneBattery(101, 100, NativeStatusQuestion.PhoneCharge.FULL).percent)
        assertNull(NativeStatusQuestion.PhoneBattery(100, 100, NativeStatusQuestion.PhoneCharge.FULL).charging)
    }

    @Test fun annotationProcedureAdmitsItsReadPrerequisiteWithoutAdmittingWritesForReadOnlyRequests() {
        for (question in listOf("녹음에 메모 남겨줘", "기록에 태그 달아줘", "annotate recording")) {
            val selected = plan(question)
            assertTrue(question, "memory_reference" in selected.admitted)
            assertTrue(question, "record_annotate" in selected.admitted)
            assertFalse(question, "record_query" in selected.admitted)
            assertTrue(question, selected.names.indexOf("memory_reference") < selected.names.indexOf("record_annotate"))
        }
        val unknown = plan("음 그거 있잖아")
        val repaired = requireNotNull(ToolCatalogIndex.repair(unknown, "record_annotate"))
        assertEquals(setOf("memory_reference", "record_annotate"), repaired.admitted - unknown.admitted)
        assertFalse("record_annotate" in plan("지난번 대화 기억나?").admitted)
        assertFalse("record_annotate" in requireNotNull(ToolCatalogIndex.repair(unknown, "memory_reference")).admitted)
        val description = requireNotNull(ToolSchemaScope.schema("record_annotate")).getString("description")
        assertTrue(description.contains("recordRevision"))
        assertTrue(description.contains("persisted=true"))
        assertTrue(SelectedToolApproval.requiresReview("memory_reference", true, false))
        assertTrue(SelectedToolApproval.requiresReview("record_annotate", true, false))
    }

    @Test fun anUnplaceableButRecalledUtteranceKeepsTheWholeGroup() {
        // "회의" recalls the organizer group, but no tool's own wording matches. Silence must not
        // be read as a decision, so the group keeps the previous contract.
        val meeting = plan("회의 알려줘")
        assertEquals(ToolSchemaScope.names(listOf(ToolSchemaScope.Group.ORGANIZER)).toSet(), meeting.admitted)
        // Display wording that names no tool keeps the display tools available as before.
        val show = plan("이거 안경에 띄워줘")
        assertTrue("show_notification" in show.admitted)
        assertTrue("teleprompter_start" in show.admitted)
        assertTrue(show.admitted.size > ToolSchemaScope.CORE.size)
    }

    @Test fun unknownWordingAdmitsOnlyTheAlwaysOnCore() {
        assertEquals(ToolSchemaScope.CORE, plan("음 그거 있잖아").names)
        assertEquals(ToolSchemaScope.CORE, plan("").names)
        assertEquals(ToolSchemaScope.CORE, plan("그거 삭제해").names)
        assertEquals("core 5/33", plan("그거 삭제해").signature)
        // A phrase that names no registered alias still sees the capability index.
        val indirect = plan("너무 눈부셔")
        assertEquals(ToolSchemaScope.CORE, indirect.names)
        val discovery = ToolSchemaScope.discovery().substringAfter(": ").trim().split(",")
        assertEquals(ToolSchemaScope.ALL - ToolSchemaScope.CORE.toSet(), discovery.toSet())
        assertEquals(discovery.size, discovery.toSet().size)
        assertTrue(prompt(indirect.names).contains(ToolSchemaScope.discovery()))
        assertFalse(prompt(indirect.names).contains("\"name\":\"device_brightness\""))
        val proposal = """{"tool":"device_brightness","arguments":{}}"""
        val miss = runCatching {
            SelectedModelToolTransport.decode(proposal, "너무 눈부셔", indirect.admitted)
        }.exceptionOrNull()
        assertTrue(miss is ToolSchemaScope.OutOfScope)
        val widened = requireNotNull(ToolCatalogIndex.repair(indirect, (miss as ToolSchemaScope.OutOfScope).name))
        // Discovery is not a call: the real schema must reject missing required arguments.
        assertTrue(runCatching { SelectedModelToolTransport.decode(proposal, "너무 눈부셔", widened.admitted) }.isFailure)
        assertNotNull(SelectedModelToolTransport.decode(
            """{"tool":"device_brightness","arguments":{"value":5}}""", "너무 눈부셔", widened.admitted).call)

    }

    @Test fun theSameUtteranceAlwaysYieldsTheSameNamesInTheSameOrder() {
        for (question in listOf("서울 날씨 알려줘", "할 일 추가해줘", "위젯 순서 바꿔줘", "음 그거 있잖아")) {
            assertEquals(question, plan(question).names, plan(question).names)
            assertEquals(question, plan(question).admitted, plan(question).admitted)
            assertEquals(question, prompt(plan(question).names), prompt(plan(question).names))
        }
    }

    @Test fun searchRanksTheExactAliasFirstAndCapsWhatOneUtteranceInlines() {
        val city = ToolCatalogIndex.search("도시 날씨")
        assertEquals("weather_get", city.first().name)
        assertEquals(100, city.first().score)
        assertEquals("도시날씨", city.first().term)
        // The always-on weather read is still a hit, just a weaker one.
        assertTrue(city.any { it.name == "weather_current" })
        assertTrue(ToolCatalogIndex.search("").isEmpty())
        // A sentence that mentions half the catalog cannot inline more than the cap.
        val everything = ToolCatalogIndex.search(
            "날씨 할일 일정 밝기 화면 높 위젯 내비 대시보드 대본 알림 지워 프로필 기억나 도시 위치 " +
                "내비 시작 대본 멈 화면 거리 할일 추가 일정 삭제 메모 남 녹음 메모 태그"
        )
        assertEquals(12, everything.size)
        // Ranking is stable: equal scores keep declaration order.
        assertEquals(everything.map { it.name }, ToolCatalogIndex.search(
            "날씨 할일 일정 밝기 화면 높 위젯 내비 대시보드 대본 알림 지워 프로필 기억나 도시 위치 " +
                "내비 시작 대본 멈 화면 거리 할일 추가 일정 삭제 메모 남 녹음 메모 태그"
        ).map { it.name })
    }

    @Test fun repairAddsOnlyTheNamedToolAndItsCompanions() {
        val todo = plan("할 일 추가해줘")
        val notification = requireNotNull(ToolCatalogIndex.repair(todo, "show_notification"))
        assertEquals(todo.admitted + "show_notification", notification.admitted)
        assertEquals(todo.names + "show_notification", notification.names)
        // A two-step tool brings its second step, so one widening completes the request.
        val cities = requireNotNull(ToolCatalogIndex.repair(plan("음 그거 있잖아"), "weather_search_cities"))
        assertEquals(setOf("weather_search_cities", "weather_get"), cities.admitted - ToolSchemaScope.CORE.toSet())
        // The single repair is sufficient whichever half of the procedure the model requests.
        val forecast = requireNotNull(ToolCatalogIndex.repair(plan("음 그거 있잖아"), "weather_get"))
        assertEquals(cities.admitted, forecast.admitted)
        assertEquals(cities.names, forecast.names)
        assertNull(ToolCatalogIndex.repair(forecast, "weather_search_cities"))
        // Nothing outside the allowlist, nothing already admitted, nothing invented.
        assertNull(ToolCatalogIndex.repair(todo, "todo_add"))
        assertNull(ToolCatalogIndex.repair(todo, "record_query"))
        assertNull(ToolCatalogIndex.repair(todo, "made_up_tool"))
    }

    @Test fun deferredPlansKeepMostOfTheFreeMinute() {
        val full = estimator.estimateTokens(prompt(ToolSchemaScope.ALL))
        val answer = 512
        fun roundTrip(prefix: Int) = 2 * (prefix + answer)
        assertTrue("full=$full", roundTrip(full) > 8_000)
        for (question in listOf(
            "지금 날씨 어때?", "서울 날씨 알려줘", "할 일 추가해줘", "일정 잡아줘",
            "안경 밝기 올려줘", "위젯 순서 바꿔줘", "내비 시작해줘", "대본 띄워줘", "알림 보내줘"
        )) {
            val planned = estimator.estimateTokens(prompt(plan(question).names))
            assertTrue("$question planned=$planned", planned * 100 < full * 35)
            assertTrue("$question planned=$planned", roundTrip(planned) < 8_000)
        }
        // Even the safe fallback (a recalled group with no specific wording) is far below the full set.
        val fallback = estimator.estimateTokens(prompt(plan("이거 안경에 띄워줘").names))
        assertTrue("fallback=$fallback", fallback * 100 < full * 50)
    }
}
