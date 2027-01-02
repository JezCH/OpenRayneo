// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

/**
 * The local reading of a Korean navigation request (2026-12-04 nav utterance slice, Notion §6.2/§10).
 *
 * The field evidence is v1886: "버거킹청라점까지 도보로 길안해줘" was answered as ordinary chat and
 * `native_navigation_start` never ran. The cause was not one missing word but four gates - group
 * recall, the tool catalog, the direct start policy and the selected-model approval - each holding its
 * own list. These tests hold the one list they now share, and hold the guards that keep an ordinary
 * sentence out of it.
 */
class NavigationIntentPolicyTest {
    private fun start(utterance: String) = NavigationIntentPolicy.parse(utterance).startRequest

    private fun destination(utterance: String) = NavigationIntentPolicy.parse(utterance).destination

    @Test fun observedAsrSpellingsAreAStartToThePlaceTheUserSaid() {
        // The exact recorded utterance from v1886, then the spellings Korean ASR produces for the
        // same request. A human reads all of them as "walk me there"; the app must too.
        val cases = mapOf(
            "버거킹청라점까지도보로길안해줘." to "버거킹청라점",
            "버거킹 청라점까지 도보로 길안해줘" to "버거킹 청라점",
            "도보로 길안해줘" to null,                              // no place: ask, never guess
            "강남역으로 걸어서 안내해줘" to "강남역",
            "강남역 걸어서 안내해줘" to "강남역",
            "강남역 데려다줘" to "강남역",
            "강남역까지 데려다줘" to "강남역",
            "집까지 가는 길 찾아줘" to "집",
            "집으로 가는 길 찾아줘" to "집",
            "회사까지 걸어서 길안내해줘" to "회사",
            "강남역까지 가는 길 알려줘" to "강남역",
            "버거킹을길안네해봐." to "버거킹",
            "청라 국제도시역까지 길 안내 해봐" to "청라 국제도시역",
            "가까운 버거킹으로 길안내 해봐" to "가까운 버거킹",
            "버거킹 청라점으로 길안내 해봐" to "버거킹 청라점"
        )
        for ((utterance, expected) in cases) {
            assertEquals(utterance, expected, destination(utterance))
            assertEquals(utterance, expected != null, start(utterance))
        }
        // The place is the user's own span: spacing and particles are not rewritten.
        assertEquals("버거킹 청라점", destination("버거킹 청라점까지 도보로 길안해줘"))
        assertEquals(NaverVoiceCommand.Mode.WALK, NaverVoiceCommand.Mode.WALK)
        assertEquals("강남역", NativeDirectNavigationPolicy.explicitRequest("강남역으로 걸어서 안내해줘")?.destination)
        assertEquals(NaverVoiceCommand.Mode.WALK,
            NativeDirectNavigationPolicy.explicitRequest("버거킹청라점까지도보로길안해줘")?.mode)
    }

    @Test fun politePlainAskStartParses() {
        // PLAIN_ASK already accepted 시작해줘 for the bare-안내 start patterns, but its exact
        // polite counterpart 시작해주세요 was missing (ASK, used by the HEAD pattern, had it).
        assertEquals("집", destination("집으로 안내 시작해주세요"))
        assertTrue(start("집으로 안내 시작해주세요"))
        assertEquals("강남역", destination("강남역으로 걸어서 안내 시작해주세요"))
        assertTrue(start("강남역으로 걸어서 안내 시작해주세요"))
        assertEquals("집", destination("집으로 안내 시작해줘"))
        assertEquals("집", destination("집으로 안내 해주세요"))
        // No destination, an ordinary topic, or a compound request still never starts.
        assertFalse(start("안내 시작해주세요"))
        assertFalse(start("사용법 안내 시작해주세요"))
        assertFalse(start("도보로 안내 시작해주세요"))
        assertNull(destination("집으로 안내 시작해주세요 그리고 날씨 알려줘"))
        assertFalse(start("집으로 안내 하지 마"))
    }

    @Test fun politeFindAndTurnOnStartParses() {
        // ASK already accepts the informal 찾아봐/켜봐 endings (and the first start pattern
        // accepts 찾아봐 after 가는 길), but their exact polite counterparts returned no
        // destination. Only 찾아보세요/켜보세요 are added, each where its informal stem already
        // stands; 알려보세요 stays out because this grammar has no 알려봐 stem.
        assertEquals("집", destination("집으로 가는 길 찾아봐"))
        assertEquals("집", destination("집으로 가는 길 찾아보세요"))
        assertTrue(start("집으로 가는 길 찾아보세요"))
        assertEquals("집", destination("집까지 가는 길 찾아보세요"))
        assertEquals("집", destination("집으로 길안내 켜봐"))
        assertEquals("집", destination("집으로 길안내 켜보세요"))
        assertTrue(start("집으로 길안내 켜보세요"))
        // No destination, a compound request, a negation or a stem-less polite form never starts.
        assertFalse(start("가는 길 찾아보세요"))
        assertFalse(start("길안내 켜보세요"))
        assertNull(destination("집으로 가는 길 찾아보세요 그리고 날씨 알려줘"))
        assertFalse(start("집으로 가는 길 찾아보세요 그리고 날씨 알려줘"))
        assertFalse(start("집으로 가는 길 찾아보세요 하지 마"))
        assertFalse(start("네비 켜보세요"))
        assertNull(destination("집으로 가는 길 알려보세요"))
    }

    @Test fun failedSearchCorrectionRequiresANewSpokenWalkingDestination() {
        val failed = "어거킹총아점"
        assertEquals("버거킹 청라점", NavigationIntentPolicy.correctedWalkingRequest("아니, 버거킹 청라점으로", failed)?.destination)
        assertEquals("강남역", NavigationIntentPolicy.correctedWalkingRequest("강남역으로 다시", failed)?.destination)
        assertEquals("버거킹청라점", NavigationIntentPolicy.correctedWalkingRequest("아니버거킹청라점으로", failed)?.destination)
        assertEquals("버거킹 청라점", NavigationIntentPolicy.correctedWalkingRequest("버거킹 청라점으로", failed)?.destination)
        for (text in listOf("그래", "응", "거기로", "아니 거기로", "아니 어거킹총아점으로",
            "아니 버거킹 청라점으로?", "아니 버거킹 청라점으로 가지 마", "아니 차로 강남역으로",
            "아니 네이버로 강남역으로", "아니 여기로", "아니 버거킹 청라점으로 그리고 강남역으로")) {
            assertNull(text, NavigationIntentPolicy.correctedWalkingRequest(text, failed))
        }
        assertNull(NativeDirectNavigationPolicy.explicitRequest("아니, 버거킹 청라점으로"))
    }

    @Test fun aMisheardPlaceIsNotSilentlyCorrected() {
        // Observed ASR may hear 홍라 for 청라. Only the command word is repaired; the place stays the
        // user's span, and this one is not a well-formed start at all, so it must ask.
        val intent = NavigationIntentPolicy.parse("홍라버거킹으로길을안내줘?")
        assertNull(intent.destination)
        assertFalse(intent.startRequest)
        assertNull(NativeDirectNavigationPolicy.explicitRequest("홍라버거킹으로길을안내줘?"))
        // "서울역에서 강남역 가는 길" states an origin and a destination: ask, do not choose one.
        assertNull(destination("서울역에서 강남역 가는 길 알려줘"))
    }

    @Test fun questionsStatusNegationQuotesAndOtherModesAreNotStarts() {
        val notStarts = listOf(
            "버거킹 청라점으로 길안내 하지 마",
            "버거킹을길안내하지마",
            "버거킹을길안네해봐라고 말했어",
            "버거킹 길 안내 방법 설명해줘",
            "버거킹 길 안내 가능해?",
            "버거킹 길 안내 해줘라고 말했어",
            "만약 길 안내해줘라고 하면",
            "길 안내 명령 예시",
            "여기를 길 안내 해줘",
            "버거킹을 차로 길 안내 해줘",
            "대중교통으로 강남역까지 안내해줘",
            "지하철 안내해줘",
            "휴대폰에서 버거킹 경로 검색해줘",
            "네이버로 버거킹을 길 안내 해줘",
            "카카오로 길안내해줘",
            "네비 상태 알려줘",
            "네비상태는 왜 조회가 안돼?",
            "길 안내 시작해줘",
            "내비 켜줘",
            "도보 안내 해줘",
            "걸어서 안내해줘",
            "사용법 안내해줘",
            "번역 안내해줘"
        )
        for (utterance in notStarts) {
            val intent = NavigationIntentPolicy.parse(utterance)
            assertFalse(utterance, intent.startRequest)
            assertNull(utterance, NativeDirectNavigationPolicy.explicitRequest(utterance))
        }
        // A proposal from the model is refused for the same utterances, except that the previous
        // contract keeps allowing an explicit NAVER request to be decoded (never a native start).
        for (utterance in notStarts - setOf("네이버로 버거킹을 길 안내 해줘")) {
            assertNull(utterance, NativeDirectNavigationPolicy.decode(
                """{"route":"native_navigation","destination":"버거킹"}""", utterance))
        }
        // The model can propose a route, but only an unambiguous, complete object can select it.
        val route = NativeExplicitVoicePolicy
        assertEquals(NativeExplicitVoicePolicy.Decision.Agent, route.decode("""{"route":"agent"}""", true))
        assertEquals(NativeExplicitVoicePolicy.Decision.Answer("답변"), route.decode("""{"route":"answer","answer":"답변"}""", true))
        assertEquals(NativeExplicitVoicePolicy.Decision.Answer("일반 답변"), route.decode("일반 답변", true))
        assertEquals(NativeExplicitVoicePolicy.Decision.Answer("""{"route":"agent"}"""), route.decode("""{"route":"agent"}""", false))
        for (raw in listOf(
            """{"route":"answer","route":"agent"}""",
            """{"route":"agent","route":"answer","answer":"답변"}""",
            """{"route":"agent"} {"route":"answer","answer":"답변"}""",
            """{"route":"agent",}""",
            """{'route':'agent'}""",
            """{route:'agent'}""",
            """{"route":"agent","extra":null}""",
            """{"route":"answer","answer":"하나","answer":"둘"}"""
        )) assertNull(raw, route.decode(raw, true))
        val command = "버거킹까지 길 안내 해줘"
        assertEquals("버거킹", NativeDirectNavigationPolicy.decode(
            """{"route":"native_navigation","destination":"버거킹"}""", command)?.destination)
        for (raw in listOf(
            """{"route":"native_navigation","destination":"다른 곳","destination":"버거킹"}""",
            """{"route":"answer","route":"native_navigation","destination":"버거킹"}""",
            """{"route":"native_navigation","destination":"버거킹"} {}""",
            """{'route':'native_navigation','destination':'버거킹'}"""
        )) assertNull(raw, NativeDirectNavigationPolicy.decode(raw, command))
        // The reasons are kept apart, so a later slice can tell "asked for state" from "denied".
        assertTrue(NavigationIntentPolicy.parse("버거킹을 차로 길 안내 해줘").mode == NavigationIntentPolicy.Mode.CAR)
        assertTrue(NavigationIntentPolicy.parse("대중교통으로 강남역까지 안내해줘").mode == NavigationIntentPolicy.Mode.PUBLIC)
        assertTrue(NavigationIntentPolicy.parse("네비 상태 알려줘").status)
        assertTrue(NavigationIntentPolicy.parse("휴대폰에서 버거킹 경로 검색해줘").phone)
        assertTrue(NavigationIntentPolicy.parse("버거킹 길 안내 방법 설명해줘").explanatory)
        assertTrue(NavigationIntentPolicy.parse("버거킹 청라점으로 길안내 하지 마").denied)
        // A bare place is not a command, and neither is a bare navigation word.
        assertFalse(NavigationIntentPolicy.parse("버거킹 청라점").namesNavigation)
        assertFalse(NavigationIntentPolicy.parse("길 찾아줘").startRequest)
        assertTrue(NavigationIntentPolicy.parse("길 찾아줘").namesNavigation)
    }

    @Test fun oneWordingListDrivesRecallTheCatalogAndTheStartPolicy() {
        // Anti-drift: every command form the catalog indexes must be read as navigation here, and
        // every recall cue must recall the device group. Adding a word in one place only would fail.
        for (form in NavigationIntentPolicy.commandForms()) {
            assertTrue(form, NavigationIntentPolicy.parse(form).namesNavigation)
            assertTrue(form, ToolCatalogIndex.search(form).any { it.name == "native_navigation_start" })
            assertEquals(form, form, ToolCatalogIndex.normalize(form))
        }
        for (cue in NavigationIntentPolicy.recallCues()) {
            assertEquals(cue, cue.lowercase())
            assertTrue(cue, ToolSchemaScope.scopeFor(cue).contains(ToolSchemaScope.Group.DEVICE))
        }
        // The same utterance gets the same answer from every gate that used to decide alone.
        val variants = listOf(
            "버거킹청라점까지도보로길안해줘",
            "강남역으로 걸어서 안내해줘",
            "강남역 데려다줘",
            "집까지 가는 길 찾아줘",
            "길 찾아줘"
        )
        for (utterance in variants) {
            assertTrue(utterance, NavigationIntentPolicy.parse(utterance).navigational)
            assertTrue(utterance, NativeDirectNavigationPolicy.eligible(utterance))
            assertTrue(utterance, ToolSchemaScope.scopeFor(utterance).contains(ToolSchemaScope.Group.DEVICE))
            assertTrue(utterance, ToolCatalogIndex.plan(utterance).admitted.contains("native_navigation_start"))
        }
    }

    @Test fun ordinaryConversationDoesNotRecallOrAdmitNavigation() {
        val ordinary = listOf(
            "오늘 날씨 알려줘", "할 일 추가해줘", "이거 안경에 띄워줘", "대본 스크롤 시작해줘",
            "엄마한테 전화해줘", "안 되는 이유가 뭐야", "버거킹까지 5분 거리야?", "운전 중이야",
            "사용법 안내해줘", "번역 안내해줘"
        )
        for (utterance in ordinary) {
            assertFalse(utterance, ToolSchemaScope.scopeFor(utterance).contains(ToolSchemaScope.Group.DEVICE))
            assertFalse(utterance, ToolCatalogIndex.plan(utterance).admitted.contains("native_navigation_start"))
        }
    }

    @Test fun normalizationFoldsWidthSpacingAndSentencePunctuation() {
        assertEquals("버거킹 청라점까지 도보로 길안해줘",
            NavigationIntentPolicy.normalize("  버거킹  청라점까지   도보로 길안해줘。  "))
        assertEquals("버거킹청라점", NavigationIntentPolicy.compact("버거킹 청라점"))
        assertEquals("burger", NavigationIntentPolicy.normalize("ｂｕｒｇｅｒ"))
        assertEquals("집", destination("집까지 가는 길 찾아줘"))
        // A navigation word inside reference data or a report is not an instruction; only the
        // current utterance is read, and this policy is given only that.
        assertTrue(NavigationIntentPolicy.isVaguePlace("여기"))
        assertFalse(NavigationIntentPolicy.isVaguePlace("강남역"))
    }

    @Test fun sharedTaskDoesNotTransferCandidateConsentBetweenChannels() {
        val p = PhoneNavigationTurn
        assertEquals(1, p.nativeSingletonConfirmation(PhoneNavigationTurn.Command.Confirm, 1, true))
        assertNull(p.nativeSingletonConfirmation(PhoneNavigationTurn.Command.Confirm, 1, false))
        assertNull(p.nativeSingletonConfirmation(PhoneNavigationTurn.Command.Confirm, 0, true))
        assertNull(p.nativeSingletonConfirmation(PhoneNavigationTurn.Command.Confirm, 2, true))
        assertNull(p.nativeSingletonConfirmation(PhoneNavigationTurn.Command.Status, 1, true))
        assertNull(p.nativeSingletonConfirmation(PhoneNavigationTurn.Command.Retry, 1, true))
        assertNull(p.nativeSingletonConfirmation(null, 1, true))
    }

    @Test fun retryAuthorityIsBoundToRecentExplicitScopeAndNeverReplaysReadyOrBusyRoute() {
        val scope = PhoneNavigationTurn.RetryScope("epoch", 300_000L)
        assertTrue(scope.permits(299_999L, "epoch", true, false, false))
        assertFalse(scope.permits(300_000L, "epoch", true, false, false))
        assertFalse(scope.permits(1L, "new-link", true, false, false))
        assertFalse(scope.permits(1L, "epoch", false, false, false))
        assertFalse(scope.permits(1L, "epoch", true, true, false))
        assertFalse(scope.permits(1L, "epoch", true, false, true))
        assertFalse(scope.permits(1L, "epoch", true, false, false, channelAdmitted = false))
        assertTrue(scope.permits(1L, "epoch", true, false, false, channelAdmitted = true))
    }

    @Test fun phoneNavigationFollowupsAreContextBoundAndDoNotCreateAStart() {
        fun parse(text: String, hasContext: Boolean = true, tools: Boolean = true) =
            PhoneNavigationTurn.parse(text, tools, true, false, true, hasContext)
        assertTrue(parse("노브랜드버거 청라점으로 길안내해줘") is PhoneNavigationTurn.Command.Start)
        assertEquals(PhoneNavigationTurn.Command.Status, parse("왜 안되는거야"))
        assertEquals(PhoneNavigationTurn.Command.Confirm, parse("어 그래"))
        assertNotEquals(PhoneNavigationTurn.Command.Confirm, parse("어 그래?"))
        assertEquals(PhoneNavigationTurn.Command.Retry, parse("다시 해줘"))
        assertEquals(PhoneNavigationTurn.Command.Retry, parse("다시 시도해줘"))
        // Polite counterparts of the same bounded followups must reach the same
        // context-bound Confirm/Retry gates; recognition alone still creates no start.
        assertTrue(NavigationIntentPolicy.isFollowup("그래 안내해주세요"))
        assertEquals(PhoneNavigationTurn.Command.Confirm, parse("그래 안내해주세요"))
        assertEquals(PhoneNavigationTurn.Command.Confirm, parse("응 길안내해주세요"))
        assertEquals(PhoneNavigationTurn.Command.Confirm, parse("그러면 안내해주세요"))
        assertEquals(PhoneNavigationTurn.Command.Retry, parse("다시 길안내해주세요"))
        assertEquals(PhoneNavigationTurn.Command.Retry, parse("다시해주세요"))
        assertEquals(PhoneNavigationTurn.Command.Retry, parse("다시 시도해주세요"))
        assertEquals(PhoneNavigationTurn.Command.Retry, parse("재시도해주세요"))
        assertEquals(PhoneNavigationTurn.Command.Retry, parse("다시 실행해주세요"))
        assertEquals(PhoneNavigationTurn.Command.Followup, parse("그래 안내해주세요", hasContext = false))
        assertNull(parse("다시해주세요", hasContext = false))
        assertNotEquals(PhoneNavigationTurn.Command.Confirm, parse("그래 안내해주세요?"))
        assertNotEquals(PhoneNavigationTurn.Command.Retry, parse("다시해주세요?"))
        assertNull(parse("다시 하지 마세요"))
        assertFalse(NavigationIntentPolicy.parse("그래 안내해주세요").startRequest)
        assertNull(parse("다시 해줘", hasContext = false))
        assertNull(parse("다시 해줘", tools = false))
        assertNotEquals(PhoneNavigationTurn.Command.Retry, parse("다시 해줘?"))
        assertNotEquals(PhoneNavigationTurn.Command.Retry, parse("다시 하지 마"))
        assertNull(parse("왜 안되는거야", hasContext = false))
        assertNull(parse("어 그래", hasContext = false))
        assertNull(parse("어 그래", tools = false))
        assertNull(parse("아니", hasContext = true))
        assertNull(parse("네이버 지도 사용법 알려줘", hasContext = true))
        assertNull(PhoneNavigationTurn.parse("어 그래", true, true, true, true, true))
    }
    @Test fun politeStartAndStatusFormsParseTheSameBoundedCommands() {
        // Polite counterparts of the bounded start grammar: the same explicit
        // walking request with 해주세요 must reach the same destination, and
        // recognition alone still creates no start without a stated place.
        assertEquals("집", destination("집까지 가는 길 찾아주세요"))
        assertEquals("집", destination("집으로 가는 길 찾아주세요"))
        assertEquals("강남역", destination("강남역까지 가는 길 알려주세요"))
        assertEquals("강남역", destination("강남역까지 가는 길 안내해주세요"))
        assertEquals("버거킹", destination("버거킹까지 길안내 시작해주세요"))
        assertEquals("버거킹", destination("버거킹까지 길안내 켜주세요"))
        assertEquals("버거킹", destination("버거킹까지 길안내를 시작해주세요"))
        assertEquals("강남역", destination("강남역까지 데려다주세요"))
        assertEquals("강남역", destination("강남역 데려다주세요"))
        assertTrue(NavigationIntentPolicy.parse("집까지 가는 길 찾아주세요").startRequest)
        assertEquals("강남역", NativeDirectNavigationPolicy.explicitRequest("강남역까지 데려다주세요")?.destination)
        // The existing 해줘 forms are unchanged.
        assertEquals("집", destination("집까지 가는 길 찾아줘"))
        assertEquals("버거킹", destination("버거킹까지 길안내 시작해줘"))
        // Guards still block polite spellings of denied, explanatory,
        // origin-and-destination and bare-place utterances.
        for (utterance in listOf(
            "버거킹까지 가는 길 찾아주지 마",
            "버거킹 길 안내 방법 설명해주세요",
            "서울역에서 강남역 가는 길 알려주세요",
            "사용법 안내해주세요"
        )) {
            assertNull(utterance, destination(utterance))
            assertFalse(utterance, NavigationIntentPolicy.parse(utterance).startRequest)
        }
        // Phone context-bound status replies: polite connection/status checks
        // reach Status only with navigation context, never as a start.
        fun parse(text: String, hasContext: Boolean = true) =
            PhoneNavigationTurn.parse(text, true, true, false, true, hasContext)
        assertEquals(PhoneNavigationTurn.Command.Status, parse("네비연결점검해주세요"))
        assertEquals(PhoneNavigationTurn.Command.Status, parse("내비연결점검해주세요"))
        assertEquals(PhoneNavigationTurn.Command.Status, parse("처리현황 알려주세요"))
        assertEquals(PhoneNavigationTurn.Command.Status, parse("요청처리중인현황을설명해주세요"))
        assertEquals(PhoneNavigationTurn.Command.Status, parse("왜안되는지알려주세요"))
        assertNull(parse("처리현황 알려주세요", hasContext = false))
        // The connection check, like the existing 해줘 form, is not context-bound.
        assertEquals(PhoneNavigationTurn.Command.Status, parse("네비연결점검해주세요", hasContext = false))
    }

    @Test fun politePhoneNavigationStatusQuestionsParse() {
        // Exact polite counterparts of the informal context-bound status
        // questions (진행됐어/왜안되는거야/왜안돼/어떻게된거야): the same
        // settings-help phrases already accept 해주세요 forms, so the -어요
        // question endings must not fail only for politeness. The navigation
        // context bound stays: without it these remain null, exactly like
        // the informal forms pinned in phoneNavigationFollowupsAreContextBound.
        fun parse(text: String, hasContext: Boolean = true) =
            PhoneNavigationTurn.parse(text, true, true, false, true, hasContext)
        assertEquals(PhoneNavigationTurn.Command.Status, parse("지금 어디까지 진행됐어요"))
        assertEquals(PhoneNavigationTurn.Command.Status, parse("왜 안되는거예요"))
        assertEquals(PhoneNavigationTurn.Command.Status, parse("왜 안돼요"))
        assertEquals(PhoneNavigationTurn.Command.Status, parse("어떻게된거예요"))
        assertEquals(PhoneNavigationTurn.Command.Status, parse("왜 안되는데요"))
        assertEquals(PhoneNavigationTurn.Command.Status, parse("왜안되는데요"))
        // The informal forms are unchanged.
        assertEquals(PhoneNavigationTurn.Command.Status, parse("지금 어디까지 진행됐어"))
        assertEquals(PhoneNavigationTurn.Command.Status, parse("왜 안되는거야"))
        assertEquals(PhoneNavigationTurn.Command.Status, parse("왜 안돼"))
        assertEquals(PhoneNavigationTurn.Command.Status, parse("어떻게된거야"))
        assertEquals(PhoneNavigationTurn.Command.Status, parse("왜 안되는데"))
        assertNull(parse("왜 안되는데요", hasContext = false))
        assertNull(parse("지금 어디까지 진행됐어요", hasContext = false))
        assertNull(parse("왜 안돼요", hasContext = false))
        assertNull(parse("어떻게된거예요", hasContext = false))
        assertNull(parse("왜안돼요그리고다시해줘"))
        assertNull(parse("왜안되는데요그리고다시해줘"))
        assertNull(parse("왜안되는데요그리고길안내해줘"))
        assertNull(parse("지금어디까지진행됐어요그리고길안내해줘"))
    }

    @Test fun politeHaeboseyoPhoneNavigationStatusParses() {
        // Exact polite counterparts of the informal 해봐 endings the
        // context-bound status question and the connection check already
        // accept alongside 해줘/해주세요 pairs, but the 해보세요 forms
        // returned null. The 중단 question keeps its navigation-context
        // bound; the connection check, like its 해줘 form, is not
        // context-bound. Subject-less and compound forms stay null.
        fun parse(text: String, hasContext: Boolean = true) =
            PhoneNavigationTurn.parse(text, true, true, false, true, hasContext)
        assertEquals(PhoneNavigationTurn.Command.Status, parse("어디부분에서중단된건지확인해보세요"))
        assertEquals(PhoneNavigationTurn.Command.Status, parse("네비연결점검해보세요"))
        assertEquals(PhoneNavigationTurn.Command.Status, parse("내비연결점검해보세요"))
        assertEquals(PhoneNavigationTurn.Command.Status, parse("네비연결점검해보세요", hasContext = false))
        // The informal/해줘 forms are unchanged.
        assertEquals(PhoneNavigationTurn.Command.Status, parse("어디부분에서중단된건지확인해봐"))
        assertEquals(PhoneNavigationTurn.Command.Status, parse("네비연결점검해봐", hasContext = false))
        assertNull(parse("어디부분에서중단된건지확인해보세요", hasContext = false))
        assertNull(parse("어디부분에서중단된건지확인해보세요그리고다시해줘"))
        assertNull(parse("네비연결점검해보세요그리고다시해줘"))
        assertNull(parse("점검해보세요"))
    }
}
