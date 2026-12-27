// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class NaverNavigationRegressionTest {
    private fun navigationCapabilities(supported: Boolean) =
        if (supported) mapOf(NativeNavigationStartup.HOST_CAPABILITY_NAME to NativeNavigationStartup.HOST_CAPABILITY_VERSION)
        else emptyMap()

    @Test fun realtimeNavigationTicketNeverSurvivesReplacementOrLinkChange() {
        val ticket = RealtimeNavigationTicket("actual-link", 40_000L)
        assertTrue(ticket.valid(ticket, "actual-link", 39_999L))
        assertFalse(ticket.valid(ticket, "actual-link", 40_000L))
        assertFalse(ticket.valid(null, "actual-link", 1L))
        assertFalse(ticket.valid(RealtimeNavigationTicket("actual-link", 40_000L), "actual-link", 1L))
        assertFalse(ticket.valid(ticket, "other-link", 1L))
    }

    @Test fun onlyPassiveOwnedPromptMayBeReleasedForNavigation() {
        val page = PageSession(7L, PageMode.PROMPT, PagePhase.READY, PageContent("answer", "text"))
        val state = GlassesState(link = LinkState(LinkPhase.FULL), session = page,
            intent = DisplayIntent.Answer(AnswerRef(AnswerSource.MOBILE_AGENT, 1L), ReturnTarget.IDLE))
        assertTrue(NavigationEntryPolicy.canReleasePassivePrompt(state, false))
        assertTrue(NavigationEntryPolicy.canReleasePassivePrompt(state.copy(intent = DisplayIntent.PromptStandby), false))
        assertTrue(NavigationEntryPolicy.canReleasePassivePrompt(state.copy(intent = DisplayIntent.BlankPrompt), false))
        assertFalse(NavigationEntryPolicy.canReleasePassivePrompt(state, true))
        assertFalse(NavigationEntryPolicy.canReleasePassivePrompt(state.copy(ownership = DisplayOwnership.YIELDED), false))
        assertFalse(NavigationEntryPolicy.canReleasePassivePrompt(state.copy(session = null), false))
        assertFalse(NavigationEntryPolicy.canReleasePassivePrompt(state.copy(session = page.copy(phase = PagePhase.CLOSING)), false))
        assertFalse(NavigationEntryPolicy.canReleasePassivePrompt(state.copy(intent = DisplayIntent.Translation), false))
        assertFalse(NavigationEntryPolicy.canReleasePassivePrompt(state.copy(nativeNavigationClosePending = true), false))
        assertFalse(NavigationEntryPolicy.canReleasePassivePrompt(state.copy(intent =
            DisplayIntent.Answer(AnswerRef(AnswerSource.MOBILE_AGENT, 1L), ReturnTarget.NAVIGATION)), false))
    }

    @Test fun explicitCaptionPromptCloseRequiresCurrentPageAndDoesNotAdmitUnconfirmedClose() {
        val page = PageSession(7L, PageMode.PROMPT, PagePhase.READY, PageContent("standby", "OpenRayneo", "실시간 힌트 준비됨"))
        val ready = GlassesState(link = LinkState(LinkPhase.FULL), session = page,
            intent = DisplayIntent.PromptStandby)
        val stale = GlassesCoordinator.reduce(ready, GlassesEvent.ClosePromptForCaption(6L))
        assertEquals(ready, stale.state)
        assertFalse(stale.effects.any { it is GlassesEffect.ClosePage })
        val close = GlassesCoordinator.reduce(ready, GlassesEvent.ClosePromptForCaption(7L))
        assertEquals(PagePhase.CLOSING, close.state.session?.phase)
        assertTrue(close.state.session?.captionCloseRequiresPeer == true)
        assertTrue(close.effects.any { it is GlassesEffect.ClosePage })
        assertFalse(close.state.canSelectPhoneCaption(false))
        val unrelated = GlassesCoordinator.reduce(close.state, GlassesEvent.SessionSignal(6L, PageSignal.Closed()))
        assertEquals(close.state, unrelated.state)
        val confirmed = GlassesCoordinator.reduce(close.state, GlassesEvent.SessionSignal(7L, PageSignal.Closed(peerConfirmed = true)))
        assertTrue(confirmed.state.canSelectPhoneCaption(false))
        assertFalse(confirmed.state.canSelectPhoneCaption(true))
        val failed = GlassesCoordinator.reduce(close.state, GlassesEvent.SessionSignal(7L, PageSignal.Closed("write failed")))
        val timedOut = GlassesCoordinator.reduce(close.state, GlassesEvent.CloseTimedOut(7L))
        val writeOnly = GlassesCoordinator.reduce(close.state, GlassesEvent.SessionSignal(7L, PageSignal.Closed()))
        for (result in listOf(failed, timedOut, writeOnly)) {
            assertEquals(DisplayOwnership.YIELDED, result.state.ownership)
            assertFalse(result.state.canSelectPhoneCaption(false))
            assertFalse(result.effects.any { it is GlassesEffect.StartPage })
        }
    }

    @Test fun ownedHintCanBeClosedForCaptionButUnrelatedRecordCannotBeStopped() {
        val page = PageSession(9L, PageMode.PROMPT, PagePhase.READY,
            PageContent("standby", "", ""), nativeHint = NativeHintStart("hint", "ko-KR", "", "ahead"))
        val active = GlassesState(link = LinkState(LinkPhase.FULL), session = page,
            intent = DisplayIntent.PromptStandby)
        val identity = Any()
        val snapshot = NavigationEntryPolicy.Snapshot(identity, "current-link", 3, true, false)
        val release = NavigationEntryPolicy.captionPromptRelease(active, snapshot, true)
        assertEquals(9L, release?.pageId)
        assertNull(NavigationEntryPolicy.captionPromptRelease(active, snapshot, false))
        assertNull(NavigationEntryPolicy.captionPromptRelease(active, snapshot.copy(reconnectPending = true), true))
        assertNull(NavigationEntryPolicy.captionPromptRelease(active.copy(ownership = DisplayOwnership.YIELDED), snapshot, true))
        assertNotEquals(release, NavigationEntryPolicy.captionPromptRelease(active, snapshot.copy(recordGeneration = 4), true))
        assertNotEquals(release, NavigationEntryPolicy.captionPromptRelease(active, snapshot.copy(linkScope = "later"), true))
        assertNotEquals(release, NavigationEntryPolicy.captionPromptRelease(active, snapshot.copy(serviceIdentity = Any()), true))
        val closing = GlassesCoordinator.reduce(active, GlassesEvent.ClosePromptForCaption(9L))
        assertEquals(PagePhase.CLOSING, closing.state.session?.phase)
        assertTrue(closing.state.session?.captionCloseRequiresPeer == true)
        assertFalse(closing.state.canSelectPhoneCaption(false))
        val closed = GlassesCoordinator.reduce(closing.state, GlassesEvent.SessionSignal(9L, PageSignal.Closed(peerConfirmed = true)))
        assertTrue(closed.state.canSelectPhoneCaption(false))
        // The separate BridgeService capture gate still blocks until record drain.
        assertFalse(closed.effects.any { it is GlassesEffect.StartPage })

        // The failed-display path must not turn a socket write into a confirmed
        // terminal, nor leave the old error after a matching peer terminal.
        val fault = GlassesCoordinator.reduce(active, GlassesEvent.SessionSignal(9L, PageSignal.Failed("display failed")))
        assertEquals(DisplayIntent.Idle, fault.state.intent)
        assertEquals(PagePhase.CLOSING, fault.state.session?.phase)
        assertTrue(fault.state.session?.failureCloseRequiresPeer == true)
        assertNotNull(fault.state.error)
        val cleanup = GlassesCoordinator.reduce(fault.state, GlassesEvent.PauseDisplay)
        assertNotNull(cleanup.state.error)
        val stale = GlassesCoordinator.reduce(cleanup.state, GlassesEvent.SessionSignal(8L, PageSignal.Closed(peerConfirmed = true)))
        assertEquals(cleanup.state, stale.state)
        val recovered = GlassesCoordinator.reduce(cleanup.state, GlassesEvent.SessionSignal(9L, PageSignal.Closed(peerConfirmed = true)))
        assertNull(recovered.state.error)
        assertNull(recovered.state.session)
        assertEquals(DisplayIntent.Idle, recovered.state.intent)
        assertEquals(DisplayOwnership.APP, recovered.state.ownership)
        assertFalse(recovered.effects.any { it is GlassesEffect.StartPage })
        val reserve = GlassesCoordinator.reduce(recovered.state, GlassesEvent.ReserveNativeNavigation)
        assertEquals(DisplayIntent.NativeNavigation, reserve.state.intent)
        val uncertain = GlassesCoordinator.reduce(cleanup.state, GlassesEvent.SessionSignal(9L, PageSignal.Closed()))
        assertEquals(DisplayOwnership.YIELDED, uncertain.state.ownership)
        assertNotNull(uncertain.state.error)
        assertTrue(uncertain.effects.contains(GlassesEffect.ResetPage))
        assertFalse(uncertain.effects.any { it is GlassesEffect.StartPage })
        val external = GlassesCoordinator.reduce(cleanup.state, GlassesEvent.ExternalPage("external"))
        val late = GlassesCoordinator.reduce(external.state, GlassesEvent.SessionSignal(9L, PageSignal.Closed(peerConfirmed = true)))
        assertEquals(external.state, late.state)
    }

    @Test fun failedYieldedDisplayBlocksNativeReservationUntilFreshConnection() {
        // A stock 0x20 lease whose close reply never arrived keeps the display
        // yielded with an error. No new reservation may take the HUD meanwhile.
        val idle = GlassesState(link = LinkState(LinkPhase.FULL))
        val reserved = GlassesCoordinator.reduce(idle, GlassesEvent.ReserveNativeNavigation)
        assertEquals(DisplayIntent.NativeNavigation, reserved.state.intent)
        val unconfirmed = GlassesCoordinator.reduce(reserved.state, GlassesEvent.NativeNavigationCloseUnconfirmed)
        assertEquals(DisplayOwnership.YIELDED, unconfirmed.state.ownership)
        assertTrue(unconfirmed.state.nativeNavigationClosePending)
        assertNotNull(unconfirmed.state.error)
        assertEquals(DisplayIntent.Idle, unconfirmed.state.intent)
        assertNull(unconfirmed.state.session)
        val blocked = GlassesCoordinator.reduce(unconfirmed.state, GlassesEvent.ReserveNativeNavigation)
        assertEquals(unconfirmed.state, blocked.state)
        assertEquals(DisplayOwnership.YIELDED, blocked.state.ownership)
        assertEquals(DisplayIntent.Idle, blocked.state.intent)
        assertTrue(blocked.effects.isEmpty())
        // The yielded ownership alone keeps the HUD closed even without the text.
        val textless = unconfirmed.state.copy(error = null)
        val stillBlocked = GlassesCoordinator.reduce(textless, GlassesEvent.ReserveNativeNavigation)
        assertEquals(textless, stillBlocked.state)
        assertEquals(DisplayIntent.Idle, stillBlocked.state.intent)
        assertTrue(stillBlocked.effects.isEmpty())
        // A page that ended with an attributed failure leaves the same lease.
        val page = PageSession(9L, PageMode.PROMPT, PagePhase.READY, PageContent("standby", "", ""))
        val active = GlassesState(link = LinkState(LinkPhase.FULL), session = page, intent = DisplayIntent.PromptStandby)
        val ended = GlassesCoordinator.reduce(active, GlassesEvent.SessionSignal(9L,
            PageSignal.Ended("안경 화면 응답 없음")))
        assertEquals(DisplayOwnership.YIELDED, ended.state.ownership)
        assertNull(ended.state.session)
        assertNotNull(ended.state.error)
        val endedBlocked = GlassesCoordinator.reduce(ended.state, GlassesEvent.ReserveNativeNavigation)
        assertEquals(ended.state, endedBlocked.state)
        assertTrue(endedBlocked.effects.isEmpty())
        // A fresh connection retires the old lease: no session, no error text,
        // ownership back to APP. Only the full link, not the CONNECTING step,
        // admits the next reservation, and it starts no legacy page.
        for (failed in listOf(unconfirmed.state, ended.state)) {
            val reconnect = GlassesCoordinator.reduce(failed, GlassesEvent.BeginConnection)
            assertNull(reconnect.state.session)
            assertNull(reconnect.state.error)
            assertFalse(reconnect.state.nativeNavigationClosePending)
            assertNull(reconnect.state.blockedRevision)
            assertEquals(DisplayOwnership.APP, reconnect.state.ownership)
            assertEquals(DisplayIntent.Idle, reconnect.state.intent)
            assertEquals(LinkPhase.CONNECTING, reconnect.state.link.phase)
            assertTrue(reconnect.effects.contains(GlassesEffect.ResetPage))
            val connecting = GlassesCoordinator.reduce(reconnect.state, GlassesEvent.ReserveNativeNavigation)
            assertEquals(reconnect.state, connecting.state)
            assertEquals(DisplayIntent.Idle, connecting.state.intent)
            val full = GlassesCoordinator.reduce(reconnect.state, GlassesEvent.LinkChanged(LinkState(LinkPhase.FULL)))
            val allowed = GlassesCoordinator.reduce(full.state, GlassesEvent.ReserveNativeNavigation)
            assertEquals(DisplayIntent.NativeNavigation, allowed.state.intent)
            assertEquals(DisplayOwnership.APP, allowed.state.ownership)
            assertNull(allowed.state.error)
            assertNull(allowed.state.session)
            assertFalse(allowed.effects.any { it is GlassesEffect.StartPage })
        }
    }

    @Test fun duplicateTerminalFramesAfterRetirementAreIgnored() {
        val page = PageSession(9L, PageMode.PROMPT, PagePhase.READY, PageContent("standby", "", ""))
        val active = GlassesState(link = LinkState(LinkPhase.FULL), session = page, intent = DisplayIntent.PromptStandby)
        // A terminal frame for another session never touches the live page.
        for (signal in listOf(PageSignal.Ended(null, nativeHintClosed = true), PageSignal.Closed(peerConfirmed = true),
                PageSignal.Closed(), PageSignal.PeerSubtitleClosed)) {
            val stale = GlassesCoordinator.reduce(active, GlassesEvent.SessionSignal(8L, signal))
            assertEquals(active, stale.state)
            assertEquals(DisplayOwnership.APP, stale.state.ownership)
            assertEquals(9L, stale.state.session?.id)
            assertTrue(stale.effects.isEmpty())
        }
        // The matching terminal retires the page once and yields the display.
        val ended = GlassesCoordinator.reduce(active, GlassesEvent.SessionSignal(9L, PageSignal.Ended(null)))
        assertNull(ended.state.session)
        assertEquals(DisplayOwnership.YIELDED, ended.state.ownership)
        assertNull(ended.state.error)
        assertEquals(DisplayIntent.Idle, ended.state.intent)
        // Retried terminals and close callbacks for the retired id, and for the
        // next unused id, change neither state nor ownership nor the error text.
        for (signal in listOf(PageSignal.Ended(null), PageSignal.Ended("retry"), PageSignal.Closed(peerConfirmed = true),
                PageSignal.Closed("write failed"), PageSignal.PeerSubtitleClosed)) {
            for (id in listOf(9L, 10L)) {
                val duplicate = GlassesCoordinator.reduce(ended.state, GlassesEvent.SessionSignal(id, signal))
                assertEquals(ended.state, duplicate.state)
                assertEquals(DisplayOwnership.YIELDED, duplicate.state.ownership)
                assertNull(duplicate.state.error)
                assertNull(duplicate.state.session)
                assertTrue(duplicate.effects.isEmpty())
            }
        }
        // The failed-close path behaves the same: one correlated peer close
        // retires the lease, and a repeated close cannot re-yield or re-open it.
        val fault = GlassesCoordinator.reduce(active, GlassesEvent.SessionSignal(9L, PageSignal.Failed("display failed")))
        assertNotNull(fault.state.error)
        assertEquals(PagePhase.CLOSING, fault.state.session?.phase)
        val recovered = GlassesCoordinator.reduce(fault.state, GlassesEvent.SessionSignal(9L, PageSignal.Closed(peerConfirmed = true)))
        assertNull(recovered.state.session)
        assertNull(recovered.state.error)
        assertEquals(DisplayOwnership.APP, recovered.state.ownership)
        for (signal in listOf(PageSignal.Closed(peerConfirmed = true), PageSignal.Ended(null))) {
            val duplicate = GlassesCoordinator.reduce(recovered.state, GlassesEvent.SessionSignal(9L, signal))
            assertEquals(recovered.state, duplicate.state)
            assertEquals(DisplayOwnership.APP, duplicate.state.ownership)
            assertNull(duplicate.state.error)
            assertTrue(duplicate.effects.isEmpty())
            val reserve = GlassesCoordinator.reduce(duplicate.state, GlassesEvent.ReserveNativeNavigation)
            assertEquals(DisplayIntent.NativeNavigation, reserve.state.intent)
        }
    }

    @Test fun captionMayConsumeOnlyConfirmedEndedHintEvidence() {
        val ended = GlassesState(link = LinkState(LinkPhase.FULL),
            ownership = DisplayOwnership.YIELDED, nativeHintEnded = true)
        assertTrue(ended.canSelectPhoneCaption(false))
        assertFalse(ended.canSelectPhoneCaption(true))
        assertFalse(ended.copy(nativeHintEnded = false).canSelectPhoneCaption(false))
        assertFalse(ended.copy(error = "unconfirmed").canSelectPhoneCaption(false))
        assertFalse(ended.copy(nativeNavigationClosePending = true).canSelectPhoneCaption(false))
        assertFalse(ended.copy(disconnecting = true).canSelectPhoneCaption(false))
        val external = GlassesCoordinator.reduce(ended, GlassesEvent.ExternalPage("new external page")).state
        assertFalse(external.canSelectPhoneCaption(false))
        val selected = GlassesCoordinator.reduce(ended,
            GlassesEvent.StartNativeSubtitle(NativeSubtitleStart.phone("ko-KR"), media = true))
        assertEquals(DisplayOwnership.APP, selected.state.ownership)
        assertFalse(selected.state.nativeHintEnded)
        assertTrue(selected.state.mediaCaptionMode)
        assertTrue(selected.effects.any { it is GlassesEffect.StartPage })
    }

    @Test fun nativeReplyHandoffNeedsOwnedCompletedTurnAndNoCompetingPage() {
        val idle = GlassesState(link = LinkState(LinkPhase.FULL))
        val p = NavigationEntryPolicy
        assertTrue(p.canReleaseNativeReply(idle, true, true))
        assertFalse(p.canReleaseNativeReply(idle, false, true))
        assertFalse(p.canReleaseNativeReply(idle, true, false))
        assertFalse(p.canReleaseNativeReply(idle.copy(ownership = DisplayOwnership.YIELDED), true, true))
        assertFalse(p.canReleaseNativeReply(idle.copy(nativeNavigationClosePending = true), true, true))
        assertFalse(p.canReleaseNativeReply(idle.copy(disconnecting = true), true, true))
        assertFalse(p.canReleaseNativeReply(idle.copy(intent = DisplayIntent.PromptStandby), true, true))
        assertFalse(p.canReleaseNativeReply(idle.copy(link = LinkState(LinkPhase.DISCONNECTED)), true, true))
    }

    @Test fun routePreparationDeadlineCoversSequentialProviderStages() {
        val timing = NativeRoutePreparationTiming
        val brouter = timing.GPS_WAIT_MS + timing.BIND_WAIT_MS + timing.BROUTER_SECONDS * 1000L
        val kakao = timing.GPS_WAIT_MS + 4L * timing.HTTP_TIMEOUT_MS
        assertTrue(timing.TOTAL_MS > brouter)
        assertTrue(timing.TOTAL_MS > kakao)
        // The explicit initial GNSS wait was increased by 13 seconds.
        // Keep the existing sequential-provider and scheduler budget checks.
        assertEquals(25_000L, timing.GPS_WAIT_MS)
        assertEquals(68_000L, timing.TOTAL_MS)
        assertEquals(68_100L, timing.deadline(100L))
    }

    @Test fun nativeStartWaitsForRealCurrentHostRegistry() {
        val startup = NativeNavigationStartup
        assertTrue(startup.hostRegistered(true, true, false, false))
        assertFalse(startup.hostRegistered(false, true, false, false))
        assertFalse(startup.hostRegistered(true, false, false, false))
        assertFalse(startup.hostRegistered(true, true, true, false))
        assertFalse(startup.hostRegistered(true, true, false, true))
    }

    @Test fun oneOffRegistrationSurvivesTransientReadinessWithoutOpeningStart() {
        val startup = NativeNavigationStartup
        val supported = startup.oneOffHostSupported(true, true, true, false, false)
        assertTrue(supported)
        // No current fix or rendered maps: keep the truthful registration, but
        // never allow the one-off START until its real observations are ready.
        assertFalse(startup.oneOffStartReady(false, false, false, false))
        assertFalse(startup.oneOffStartReady(true, false, true, false))
        assertFalse(startup.oneOffStartReady(true, true, true, true))
        assertTrue(startup.oneOffStartReady(true, false, true, true))
        assertFalse(startup.oneOffHostSupported(false, true, true, false, false))
        assertFalse(startup.oneOffHostSupported(true, false, true, false, false))
        assertFalse(startup.oneOffHostSupported(true, true, false, false, false))
        assertFalse(startup.oneOffHostSupported(true, true, true, true, false))
        assertFalse(startup.oneOffHostSupported(true, true, true, false, true))
        val frame = ProtocolCodec.StreamDecoder().append(
            ProtocolCodec.hostCapabilities(1, true, navigationCapabilities(supported))).single()
        val items = org.json.JSONObject(frame.payload.toString(Charsets.UTF_8)).getJSONArray("capabilities")
        assertEquals("1.0.0.0", items.getJSONObject(0).getString("app.navigation.main"))
    }

    @Test fun nativeStartupMismatchNamesNeverExposePeerValues() {
        val p = NativeNavigationStartup.Parameters(NativeNavigationStartup.Profile.RASTER_FRAME,
            2, "ko-KR", "KR", 1, 1, "overseas", "test")
        val body = p.json().put("travel_mode", 1).put("locale", "untrusted-value")
        body.remove("region")
        assertEquals(listOf("travel_mode:mismatch", "locale:mismatch", "region:missing"),
            p.mismatchFields(body, reply = true))
        assertFalse(p.matchesReply(body))
        assertTrue(p.matchesProfile(body))
    }

    @Test fun nativeStartReplyDeadlineBeginsAfterSocketWrite() {
        val deadline = NativeNavigationStartup.WriteDeadline()
        deadline.submitted(100L)
        assertNull(deadline.expired(5_100L))
        deadline.written(12_100L)
        assertNull(deadline.expired(15_100L))
        assertNull(deadline.expired(17_099L))
        assertEquals(NativeNavigationStartup.WriteDeadline.Expiry.REPLY, deadline.expired(17_100L))
        val stalled = NativeNavigationStartup.WriteDeadline()
        stalled.submitted(100L)
        assertNull(stalled.expired(15_099L))
        assertEquals(NativeNavigationStartup.WriteDeadline.Expiry.WRITE, stalled.expired(15_100L))
    }

    @Test fun reciprocalNavigationCapabilityUsesExactHostIdAndWithdrawsWhenUnavailable() {
        fun decode(reply: Boolean, supported: Boolean): org.json.JSONObject {
            val frame = ProtocolCodec.StreamDecoder().append(
                ProtocolCodec.hostCapabilities(0x6901, reply, navigationCapabilities(supported))).single()
            assertEquals(0x06, frame.protocol)
            return org.json.JSONObject(frame.payload.toString(Charsets.UTF_8))
        }
        val available = decode(true, true)
        assertEquals(2, available.getInt("type"))
        assertEquals("OK", available.getString("ret"))
        val item = available.getJSONArray("capabilities").getJSONObject(0)
        assertEquals(1, item.length())
        assertEquals("1.0.0.0", item.getString("app.navigation.main"))
        val unavailable = decode(true, false)
        assertEquals(0, unavailable.getJSONArray("capabilities").length())
        val change = decode(false, true)
        assertEquals(3, change.getInt("type"))
        assertFalse(change.has("ret"))
        assertEquals(1, change.getJSONArray("capabilities").length())
        val withdrawn = decode(false, false)
        assertEquals(3, withdrawn.getInt("type"))
        assertEquals(0, withdrawn.getJSONArray("capabilities").length())
    }

    @Test fun explicitCommandsAndNonCommands() {
        val c = NaverVoiceCommand
        val expected = mapOf(
            "안경 길 안내 종료해 줘" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 내비게이션 종료!" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 안내 꺼 줘" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 길 안내 시작해 줘" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 길 안내 재개해 줘" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 네비를 켜봐" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 내비 켜줘" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 알림 안내 재개해 줘" to NaverVoiceCommand.Control.START_HUD,
            "안경 알림 안내 종료해 줘" to NaverVoiceCommand.Control.STOP_HUD,
            "길찾기 취소해 줘" to NaverVoiceCommand.Control.CANCEL_REQUEST,
            "길 안내 요청 취소" to NaverVoiceCommand.Control.CANCEL_REQUEST,
            "길 안내 상태 알려 줘?" to NaverVoiceCommand.Control.STATUS,
            "내비게이션 상태 알려줘" to NaverVoiceCommand.Control.STATUS,
            "네이버지도 길 안내 종료해 줘" to NaverVoiceCommand.Control.STOP_MAP_UNSUPPORTED,
            "길 안내 종료해줘" to NaverVoiceCommand.Control.STOP_MAP_UNSUPPORTED
        )
        expected.forEach { (question, control) ->
            assertEquals(question, control, c.control(question))
            assertNull(question, c.parse(question))
        }
        listOf("안경 길 안내 종료하지 마", "안경 밝기 올려줘", "길 안내 종료하는 법 알려줘",
            "네이버지도 길 안내 종료해 줘라고 말했어", "길 안내를 종료했다", "인천시청으로 안내해 줘",
            "안경 길 안내 종료해 줘 그리고 기록 삭제", "", "타이머 취소").forEach { assertNull(it, c.control(it)) }
        assertEquals(NaverVoiceCommand.Mode.WALK, c.parse("인천시청까지 걸어서 안내해 줘")?.mode)
        assertEquals("인천시청", c.parse("인천시청까지 걸어서 안내해 줘")?.destination)
        assertEquals(false, c.parse("인천시청까지 걸어서 안내해 줘")?.phoneApp)
        assertEquals(false, c.parse("네이버지도에서 인천시청까지 걸어서 안내해 줘")?.phoneApp)
        assertEquals(true, c.parse("네이버지도에서 인천시청까지 걸어서 안내해 줘")?.naverRequested)
        assertEquals(false, c.parse("집까지 길찾기 해 줘")?.naverRequested)
        assertEquals(true, c.parse("휴대폰에서 네이버지도 인천시청까지 걸어서 안내해 줘")?.phoneApp)
        assertEquals(true, c.parse("네이버지도에서 강남역 검색해 줘")?.phoneApp)
        assertEquals(false, c.parse("네이버지도에서 강남역 검색해 줘")?.routeRequested)
        assertNull(c.parse("서울역으로 안내하지 마"))
        assertEquals("집", c.parse("집까지 길찾기 해 줘")?.destination)
        assertEquals("회사", c.parse("회사로 차로 안내해 줘")?.destination)
        assertNull(c.parse("네이버지도에서 집 검색해 줘"))
        val frame = ProtocolCodec.StreamDecoder().append(ProtocolCodec.navigationPresetSync(
            0x6a01, 7, "preset-request", 2, "1234567890abcdef", "fedcba0987654321")).single()
        assertEquals(0x20, frame.protocol)
        val message = ProtocolCodec.message(frame.payload)
        assertEquals(1, message.version)
        assertEquals(0x10, message.type)
        assertEquals(7L, message.sequence)
        assertEquals(1L, message.mode)
        assertNull(message.audio)
        assertEquals("""{"request_id":"preset-request","revision":2,"home":{"available":true,"preset_id":"1234567890abcdef"},"company":{"available":true,"preset_id":"fedcba0987654321"}}""", message.json)
    }

    @Test fun navigationExitFallbackRequiresEveryActualAnswerWrite() {
        val writes = NativeNavigationAnswerWrites()
        assertFalse(writes.completed(2, true))
        assertFalse(writes.completed(9, true))
        assertFalse(writes.completed(9, true))
        assertFalse(writes.completed(12, true))
        assertTrue(writes.completed(32, true))
        assertFalse(writes.completed(12, true))
        for (failed in listOf(2, 9, 32, 12)) {
            val attempt = NativeNavigationAnswerWrites()
            for (type in listOf(2, 9, 32, 12))
                assertFalse(attempt.completed(type, type != failed))
        }
    }

    @Test fun nativeNavigationTerminalExitIsSingleUseAndWakeScoped() {
        val gate = NativeNavigationExitGate()
        assertFalse(gate.take("old"))
        gate.arm("first")
        assertFalse(gate.take("other"))
        assertTrue(gate.owns("first"))
        assertTrue(gate.take("first"))
        assertTrue(gate.sent("first"))
        assertFalse(gate.sent("other"))
        assertFalse(gate.take("first"))
        gate.reset()
        assertFalse(gate.take("first"))
        gate.arm("second")
        assertFalse(gate.take("first"))
        assertTrue(gate.take("second"))
    }

    @Test fun directNativeNavigationUsesOnlyCurrentExplicitPlace() {
        val p = NativeDirectNavigationPolicy
        val command = "그래? 그러면 니가 직접 한번 버거킹 검색을 해봐. 경로를."
        val answer = """{"route":"native_navigation","destination":"버거킹"}"""
        assertTrue(p.eligible(command))
        assertEquals("버거킹", p.explicitRequest("버거킹을길안네해봐.")?.destination)
        assertEquals("버거킹", p.explicitRequest("버거킹을 길 안내 해줘")?.destination)
        assertEquals("청라 국제도시역", p.explicitRequest("청라 국제도시역까지 길 안내 해봐")?.destination)
        assertEquals("가까운 버거킹", p.explicitRequest("가까운 버거킹으로 길안내 해봐")?.destination)
        assertEquals("버거킹 청라점", p.explicitRequest("버거킹 청라점으로 길안내 해봐")?.destination)
        assertNull(p.explicitRequest("버거킹 청라점으로 길안내 하지 마"))
        assertTrue(p.eligible("버거킹을길안네해봐."))
        assertNull(p.explicitRequest("버거킹을길안네해봐라고 말했어"))
        assertNull(p.explicitRequest("버거킹을길안내하지마"))
        assertNull(p.explicitRequest("네이버로 버거킹을 길 안내 해줘"))
        assertNull(p.explicitRequest("여기를 길 안내 해줘"))
        assertNull(p.explicitRequest("버거킹을 차로 길 안내 해줘"))
        assertEquals("버거킹", p.decode(answer, command)?.destination)
        assertEquals(false, p.decode(answer, command)?.phoneApp)
        assertEquals(NaverVoiceCommand.Mode.WALK, p.decode(answer, command)?.mode)
        assertEquals(true, p.decode(answer, "네이버로 버거킹 길안내 해줘")?.naverRequested)
        assertNull(p.decode(answer, "길 안내 해줘"))
        assertNull(p.decode(answer, "스타벅스까지 길 안내 해줘"))
        listOf("버거킹 검색해줘", "버거킹 길 안내 가능해?", "버거킹 길 안내 하지 마",
            "버거킹 길 안내 방법 설명해줘", "버거킹까지 차로 안내해줘",
            "휴대폰에서 버거킹 경로 검색해줘", "버거킹 길 안내 해줘라고 말했어").forEach {
            assertNull(it, p.decode(answer, it))
        }
        assertNull(p.decode("""{"route":"native_navigation","destination":"버거킹","extra":1}""", command))
        assertNull(p.decode("""{"route":"native_navigation","destination":"여기"}""", "여기까지 길 안내 해줘"))
        assertEquals(NativeExplicitVoicePolicy.Decision.Answer("평소 답변"), NativeExplicitVoicePolicy.decode("평소 답변", false))
    }

    @Test fun liveSessionUsesPeerSidAndNeverRefreshesStaleGuidance() {
        val sid = "0123456789abcdef0123456789abcdef"
        val params = NativeNavigationStartup.Parameters(NativeNavigationStartup.Profile.RASTER_FRAME,
            1, "ko-KR", "KR", 1, 1, "overseas", "JVM fixture")
        val limits = NativeNavigationCapabilities.RasterLimits(4096,
            NativeNavigationCapabilities.ViewLimits(184, 90, 65536, 16),
            NativeNavigationCapabilities.ViewLimits(540, 220, 262144, 64))
        val session = NativeNavigationStartup.Session(params, sid)
        session.configureRaster(NativeNavigationCapabilities(true, false, true, true, limits))
        val reply = ProtocolCodec.message(ProtocolCodec.StreamDecoder()
            .append(session.acceptInitialPresetFrame(1)).single().payload)
        assertEquals(2, reply.type)
        assertEquals(sid, org.json.JSONObject(reply.json!!).getString("sid"))
        assertFalse(session.startAccepted)
        var snapshot = NativePhoneGuidance.Snapshot(1000L, 1, 0, 0, 0, -1,
            100, 300, -1, "", "", "fixture", false, false)
        var unmatched = false
        var epoch = 0L
        var closed = false
        val route = object : NativeLiveNavigation.Route {
            override val parameters = params
            override val generation = 1L
            override val token = "fixture-route"
            override val observationEpoch get() = epoch
            override fun observation() = if (unmatched) null else NativeLiveNavigation.Observation(snapshot, null, null)
            override fun weakLocationStatus(now: Long) = if (unmatched)
                NativePhoneGuidance.locationUnavailable(now, routeMatchUncertain = true) else null
            override fun close() { closed = true }
        }
        val live = NativeLiveNavigation(session, route)
        assertNull(live.next(2, 1100))
        session.receive(ProtocolCodec.Message(4, params.profileJson().put("sid", "other")
            .put("runtime_version", "fixture").toString(), null, 1, 0, 2))
        assertNull(live.next(3, 1200))
        session.receive(ProtocolCodec.Message(4, params.profileJson().put("sid", sid)
            .put("runtime_version", "fixture").toString(), null, 1, 0, 2))
        val write = checkNotNull(live.next(4, 1300))
        val message = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(write.packet).single().payload)
        assertEquals(0x34, message.type)
        assertEquals("fixture-route", org.json.JSONObject(message.json!!).getString("route_token"))
        // Peer UI evidence must be correlated to the current emitted route.
        val hud = params.profileJson().put("sid", sid).put("route_revision", 1)
            .put("route_generation", 1).put("route_token", "fixture-route")
            .put("reason", "HUD_FIRST_FRAME").put("last_guidance_seq", 1)
            .put("hud_first_frame_ms", 420)
        val report = ProtocolCodec.Message(0x32, hud.toString(), null, 1, 0, 1)
        session.receive(report.copy(mode = 2))
        session.receive(report.copy(json = org.json.JSONObject(report.json!!).put("route_token", "other").toString()))
        session.receive(report.copy(json = org.json.JSONObject(report.json!!).put("last_guidance_seq", 2).toString()))
        assertNull(session.hudFirstFrameMs)
        assertFalse(session.mapCommitObserved)
        session.receive(report)
        assertEquals(420L, session.hudFirstFrameMs ?: -1L)
        session.receive(report.copy(json = org.json.JSONObject(report.json!!).put("hud_first_frame_ms", 999).toString()))
        assertEquals(420L, session.hudFirstFrameMs ?: -1L)
        assertFalse(session.mapCommitObserved)
        assertNull(live.next(5, 1400))
        live.written(write, true, 1500)
        assertNull(live.next(6, 1600))
        // A real PNG in a JVM-only fixture, not a device transmission.
        val request = NativeRouteScene.Identity(sid, 1, 1, route.token).json()
            .put("view_generation", 1).put("view_mode", "MINI")
            .put("width", 184).put("height", 90).put("codec", "PNG")
        session.receive(ProtocolCodec.Message(0x39, request.toString(), null, 1, 0, 2))
        val png = fixturePng(false)
        assertTrue(png.size in 1..4096)
        assertTrue(session.submitRaster(checkNotNull(session.rasterView), png))
        val rasterWrite = checkNotNull(session.nextRasterWrite(100, 1700))
        val header = org.json.JSONObject(ProtocolCodec.message(
            ProtocolCodec.StreamDecoder().append(rasterWrite.packet).single().payload).json!!)
        session.rasterWritten(rasterWrite, true, 1710)
        assertFalse(session.mapCommitObserved)
        val ack = NativeRouteScene.Identity(sid, 1, 1, route.token).json()
            .put("view_generation", 1).put("frame_seq", header.getLong("frame_seq"))
            .put("crc32", header.getLong("crc32")).put("code", 0)
        val ackMsg = ProtocolCodec.Message(0x36, ack.toString(), null, 1, 0, 1)
        session.receive(ackMsg.copy(json = org.json.JSONObject(ackMsg.json!!).put("crc32", header.getLong("crc32") xor 1L).toString()))
        assertFalse(session.mapCommitObserved)
        session.receive(ackMsg)
        assertTrue(session.mapCommitObserved)
        unmatched = true
        epoch++
        val uncertain = checkNotNull(live.next(7, 5000))
        assertTrue(uncertain.weakLocation)
        val uncertainBody = org.json.JSONObject(ProtocolCodec.message(
            ProtocolCodec.StreamDecoder().append(uncertain.packet).single().payload).json!!)
        assertEquals(-1, uncertainBody.getInt("route_remain_distance_m"))
        assertFalse(uncertainBody.getBoolean("arrival"))
        live.written(uncertain, true, 5010)
        val stillUncertain = checkNotNull(live.next(8, 12000))
        assertTrue(stillUncertain.weakLocation)
        assertNull(live.failure)
        live.written(stillUncertain, true, 12010)
        unmatched = false
        epoch++
        snapshot = NativePhoneGuidance.Snapshot(13000L, 1, 0, 0, 0, -1,
            90, 290, -1, "", "", "fresh", false, false)
        val recovered = checkNotNull(live.next(9, 13100))
        assertFalse(recovered.weakLocation)
        assertFalse(live.locationRecoveryPending)
        live.written(recovered, true, 13110)
        val stale = checkNotNull(live.next(10, 17000))
        assertTrue(stale.weakLocation)
        assertEquals(-1, org.json.JSONObject(ProtocolCodec.message(
            ProtocolCodec.StreamDecoder().append(stale.packet).single().payload).json!!).getInt("route_remain_distance_m"))
        live.written(stale, true, 17010)
        val prolonged = checkNotNull(live.next(11, 24000))
        assertTrue(prolonged.weakLocation)
        live.written(prolonged, true, 24010)
        assertNull(live.failure)
        live.close()
        assertTrue(closed)
    }

    @Test fun initialLocationLossWaitsForRealRouteRegistrationWithoutWeakOrRasterWrites() {
        val sid = "0123456789abcdef0123456789abcdef"
        val params = NativeNavigationStartup.Parameters(NativeNavigationStartup.Profile.RASTER_FRAME,
            2, "ko-KR", "KR", 1, 1, "overseas", "fixture")
        val limits = NativeNavigationCapabilities.RasterLimits(4096,
            NativeNavigationCapabilities.ViewLimits(184, 90, 65536, 16),
            NativeNavigationCapabilities.ViewLimits(540, 220, 262144, 64))
        for (recover in listOf(true, false)) {
            val session = NativeNavigationStartup.Session(params, sid)
            session.configureRaster(NativeNavigationCapabilities(true, false, true, true, limits))
            session.acceptInitialPresetFrame(1)
            session.receive(ProtocolCodec.Message(4, params.profileJson().put("sid", sid)
                .put("runtime_version", "fixture").toString(), null, 1, 0, 2))
            var stamp: Long? = null
            var epoch = 0L
            val png = fixturePng(false)
            val route = object : NativeLiveNavigation.Route {
                override val parameters = params
                override val generation = 1L
                override val token = "fixture-route"
                override val observationEpoch get() = epoch
                override fun observation() = stamp?.let {
                    NativeLiveNavigation.Observation(NativePhoneGuidance.Snapshot(it,
                        1, 0, 0, 0, -1, 100, 300, -1, "", "", "fixture", false, false), png, null)
                }
                override fun weakLocationStatus(now: Long) =
                    if (stamp == null) NativePhoneGuidance.locationUnavailable(now) else null
                override fun close() {}
            }
            val live = NativeLiveNavigation(session, route)
            fun message(w: NativeLiveNavigation.Write) =
                ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(w.packet).single().payload)
            assertNull(live.next(2, 1100L))
            assertTrue(live.locationRecoveryPending)
            assertNull(live.next(3, 12100L))
            assertNull(live.failure)
            assertFalse(live.guidanceWriteCompleted)
            if (!recover) {
                assertNull(live.next(4, 61100L))
                assertNull(live.failure)
                assertTrue(live.locationRecoveryPending)
                assertFalse(live.guidanceWriteCompleted)
                stamp = 120_000L
                val recovered = checkNotNull(live.next(5, 120_100L))
                assertFalse(recovered.weakLocation)
                assertTrue(live.canWrite(recovered, 120_100L))
                // A queued frame is not a new registration. Retain the
                // ticket while the transport owner settles the old write.
                assertNull(live.next(6, 125_100L))
                assertTrue(live.transportWaiting)
                assertFalse(live.canWrite(recovered, 125_100L))
                live.written(recovered, false, 125_100L, notSubmitted = true)
                assertNull(live.failure)
                assertFalse(live.transportWaiting)
                assertFalse(live.guidanceWriteCompleted)
                stamp = 126_000L
                val fresh = checkNotNull(live.next(7, 126_100L))
                assertFalse(fresh.weakLocation)
                live.written(fresh, true, 126_110L)
                assertTrue(live.guidanceWriteCompleted)
                live.close()
                continue
            }
            stamp = 13000L
            val queued = checkNotNull(live.next(4, 13100L))
            assertEquals(0x34, message(queued).type)
            assertFalse(live.guidanceWriteCompleted)
            // First measured frame expires before actual socket submission.
            stamp = null
            epoch++
            assertNull(live.next(5, 16000L))
            assertFalse(live.canWrite(queued, 16000L))
            live.written(queued, false, 16000L, notSubmitted = true)
            assertNull(live.next(6, 16010L))
            assertNull(live.failure)
            assertFalse(live.guidanceWriteCompleted)
            // Even if a locally correlated view request exists, no raster
            // may precede the successful registration of real guidance.
            val view = NativeRouteScene.Identity(sid, 1, 1, route.token).json()
                .put("view_generation", 1).put("view_mode", "MINI")
                .put("width", 184).put("height", 90).put("codec", "PNG")
            session.receive(ProtocolCodec.Message(0x39, view.toString(), null, 1, 0, 2))
            stamp = 17000L
            epoch++
            val first = checkNotNull(live.next(7, 17100L))
            assertEquals(0x34, message(first).type)
            assertFalse(first.weakLocation)
            assertTrue(live.canWrite(first, 17100L))
            live.written(first, true, 17110L)
            assertTrue(live.guidanceWriteCompleted)
            assertFalse(live.locationRecoveryPending)
            val raster = checkNotNull(live.next(8, 17120L))
            assertEquals(0x35, message(raster).type)
            live.written(raster, true, 17130L)
            stamp = null
            epoch++
            val weak = checkNotNull(live.next(9, 20100L))
            assertTrue(weak.weakLocation)
            assertEquals(0x34, message(weak).type)
            live.close()
        }
    }

    @Test fun freshGuidanceCannotStarveRequestedRasterFragments() {
        verifyRasterInterleaveAndExpiry(false)
        verifyRasterInterleaveAndExpiry(true)
    }

    @Test fun unconfirmedMapCommitDoesNotStopFreshGuidance() {
        val sid = "0123456789abcdef0123456789abcdef"
        val params = NativeNavigationStartup.Parameters(NativeNavigationStartup.Profile.RASTER_FRAME,
            2, "ko-KR", "KR", 1, 1, "overseas", "fixture")
        val limits = NativeNavigationCapabilities.RasterLimits(4096,
            NativeNavigationCapabilities.ViewLimits(184, 90, 65536, 16),
            NativeNavigationCapabilities.ViewLimits(540, 220, 262144, 64))
        for (scenario in listOf("silent", "pending", "unsent", "commit-before-unsent")) {
            val pendingReply = scenario == "pending"
            val session = NativeNavigationStartup.Session(params, sid)
            session.configureRaster(NativeNavigationCapabilities(true, false, true, true, limits))
            session.acceptInitialPresetFrame(1)
            session.receive(ProtocolCodec.Message(4, params.profileJson().put("sid", sid)
                .put("runtime_version", "fixture").toString(), null, 1, 0, 2))
            var stamp = 1000L
            val png = fixturePng(false)
            val route = object : NativeLiveNavigation.Route {
                override val parameters = params
                override val generation = 1L
                override val token = "fixture-route"
                override fun observation() = NativeLiveNavigation.Observation(
                    NativePhoneGuidance.Snapshot(stamp, 1, 0, 0, 0, -1,
                        100, 300, -1, "", "", "fixture", false, false), png, null)
                override fun close() {}
            }
            val live = NativeLiveNavigation(session, route)
            fun message(w: NativeLiveNavigation.Write) =
                ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(w.packet).single().payload)
            fun send(seq: Int, now: Long, type: Int): ProtocolCodec.Message {
                val w = checkNotNull(live.next(seq, now))
                val m = message(w)
                assertEquals(type, m.type)
                assertTrue(live.canWrite(w, now))
                live.written(w, true, now)
                return m
            }
            send(1, 1100, 0x34)
            val request = NativeRouteScene.Identity(sid, 1, 1, route.token).json()
                .put("view_generation", 1).put("view_mode", "MINI")
                .put("width", 184).put("height", 90).put("codec", "PNG")
            session.receive(ProtocolCodec.Message(0x39, request.toString(), null, 1, 0, 2))
            val header = org.json.JSONObject(send(2, 1200, 0x35).json!!)
            assertEquals(NativeRasterTransfer.State.AWAITING_COMMIT, session.rasterState)
            val pending = NativeRouteScene.Identity(sid, 1, 1, route.token).json()
                .put("view_generation", 1).put("frame_seq", header.getLong("frame_seq"))
                .put("crc32", header.getLong("crc32")).put("code", 43)
            stamp = 6200L
            send(3, 6200, 0x34)
            if (scenario == "unsent" || scenario == "commit-before-unsent") {
                val queued = checkNotNull(live.next(4, 6201))
                assertEquals(0x3a, message(queued).type)
                assertTrue(live.canWrite(queued, 6201))
                val committed = scenario == "commit-before-unsent"
                if (committed) session.receive(ProtocolCodec.Message(0x36,
                    org.json.JSONObject(pending.toString()).put("code", 0).toString(), null, 1, 0, 1))
                // The GPS stamp used to admit this read-only query expired
                // before OutputStream.write. Explicit no-submission, not I/O failure.
                assertFalse(live.canWrite(queued, 9200))
                live.written(queued, false, 9200, notSubmitted = true)
                assertNull(live.failure)
                stamp = 9300L
                send(5, 9300, 0x34)
                if (committed) {
                    assertEquals(NativeRasterTransfer.State.COMMITTED, session.rasterState)
                    assertTrue(session.mapCommitObserved)
                    live.close()
                    continue
                }
            } else {
                send(4, 6201, 0x3a)
                if (pendingReply) session.receive(ProtocolCodec.Message(0x37, pending.toString(), null, 1, 0, 1))
                stamp = 11201L
                // Query timeout advances QUERYING to AWAITING_COMMIT before
                // the second bounded query; a Pending reply already did so.
                send(5, 11201, 0x34)
                if (!pendingReply) assertNull(live.next(6, 11202))
                send(7, 11203, 0x3a)
                if (pendingReply) session.receive(ProtocolCodec.Message(0x37, pending.toString(), null, 1, 0, 1))
                stamp = 16203L
                send(8, 16203, 0x34)
                assertNull(live.next(9, 16204))
            }
            assertEquals(NativeRasterTransfer.State.WAITING_VIEW, session.rasterState)
            assertFalse(session.mapCommitObserved)
            assertTrue(session.displayEvidence.contains("지도 저장 회신 미확인"))
            assertNull(live.failure)
            session.receive(ProtocolCodec.Message(0x36, pending.put("code", 0).toString(), null, 1, 0, 1))
            assertFalse(session.mapCommitObserved) // retired frame, not current proof
            stamp = 17200L
            send(10, 17200, 0x34)
            session.receive(ProtocolCodec.Message(0x39, request.toString(), null, 1, 0, 2))
            assertNull(live.next(11, 17201)) // duplicate request does not replay
            session.receive(ProtocolCodec.Message(0x39, request.put("view_generation", 2).toString(), null, 1, 0, 2))
            val fresh = org.json.JSONObject(send(12, 17202, 0x35).json!!)
            assertEquals(2L, fresh.getLong("view_generation"))
            assertEquals(1L, fresh.getLong("frame_seq"))
            assertFalse(session.displayEvidence.contains("지도 저장 회신 미확인"))
            live.close()
        }
    }

    @Test fun oversizedLocalMapKeepsGuidanceAndAllowsFreshBoundedReplacement() {
        val sid = "0123456789abcdef0123456789abcdef"
        val params = NativeNavigationStartup.Parameters(NativeNavigationStartup.Profile.RASTER_FRAME,
            2, "ko-KR", "KR", 1, 1, "overseas", "fixture")
        val small = fixturePng(false)
        val large = fixturePng(true)
        assertTrue(small.size <= 4096 && large.size > 4096)
        for (exhaustBudget in listOf(false, true)) {
            val session = NativeNavigationStartup.Session(params, sid)
            session.configureRaster(NativeNavigationCapabilities(true, false, true, true,
                NativeNavigationCapabilities.RasterLimits(4096,
                    NativeNavigationCapabilities.ViewLimits(184, 90, 4096, 1),
                    NativeNavigationCapabilities.ViewLimits(540, 220, 262144, 64))))
            session.acceptInitialPresetFrame(1)
            session.receive(ProtocolCodec.Message(4, params.profileJson().put("sid", sid)
                .put("runtime_version", "fixture").toString(), null, 1, 0, 2))
            var stamp = 1000L
            var png = large
            val route = object : NativeLiveNavigation.Route {
                override val parameters = params
                override val generation = 1L
                override val token = "fixture-route"
                override fun observation() = NativeLiveNavigation.Observation(
                    NativePhoneGuidance.Snapshot(stamp, 1, 0, 0, 0, -1,
                        100, 300, -1, "", "", "fixture", false, false), png, null)
                override fun close() {}
            }
            val live = NativeLiveNavigation(session, route)
            fun send(seq: Int, now: Long, type: Int): ProtocolCodec.Message {
                val w = checkNotNull(live.next(seq, now))
                val m = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(w.packet).single().payload)
                assertEquals(type, m.type)
                assertTrue(live.canWrite(w, now))
                live.written(w, true, now)
                return m
            }
            send(1, 1100L, 0x34)
            val view = NativeRouteScene.Identity(sid, 1, 1, route.token).json()
                .put("view_generation", 1).put("view_mode", "MINI")
                .put("width", 184).put("height", 90).put("codec", "PNG")
            session.receive(ProtocolCodec.Message(0x39, view.toString(), null, 1, 0, 2))
            repeat(4) { assertNull(live.next(2 + it, 1200L + it)) }
            assertEquals(NativeRasterTransfer.State.WAITING_IMAGE, session.rasterState)
            assertTrue(session.displayEvidence.contains("지도 PNG 크기 제한"))
            assertFalse(session.mapCommitObserved)
            assertNull(live.failure)
            if (exhaustBudget) {
                for (i in 2..3) {
                    stamp = i * 1000L
                    send(10+i, stamp, 0x34)
                    assertNull(live.next(20+i, stamp+1))
                }
                assertEquals(NativeRasterTransfer.State.WAITING_VIEW, session.rasterState)
                stamp = 4000L
                png = small
                send(30, stamp, 0x34)
                assertNull(live.next(31, stamp+1))
                session.receive(ProtocolCodec.Message(0x39, view.put("view_generation", 2).toString(), null, 1, 0, 2))
            } else {
                stamp = 2000L
                png = small
            }
            // Interleaving gives a newly admissible raster its turn before
            // the next measured guidance if the last successful write was guidance.
            val header = org.json.JSONObject(send(32, stamp+2, 0x35).json!!)
            assertEquals(1L, header.getLong("frame_seq")) // no sequence consumed by local rejects
            assertEquals(if (exhaustBudget) 2L else 1L, header.getLong("view_generation"))
            if (!exhaustBudget) send(33, stamp+3, 0x34)
            assertFalse(session.displayEvidence.contains("지도 PNG 크기 제한"))
            assertNull(live.failure)
            live.close()
        }
    }

    @Test fun changedTurnRetiresOnlyMapBytesAndPreservesMeasuredGuidance() {
        for (firstFragmentSent in listOf(false, true)) {
            val sid = "0123456789abcdef0123456789abcdef"
            val params = NativeNavigationStartup.Parameters(NativeNavigationStartup.Profile.RASTER_FRAME,
                2, "ko-KR", "KR", 1, 1, "overseas", "fixture")
            val limits = NativeNavigationCapabilities.RasterLimits(4096,
                NativeNavigationCapabilities.ViewLimits(184, 90, 65536, 16),
                NativeNavigationCapabilities.ViewLimits(540, 220, 262144, 64))
            val session = NativeNavigationStartup.Session(params, sid)
            session.configureRaster(NativeNavigationCapabilities(true, false, true, true, limits))
            session.acceptInitialPresetFrame(1)
            session.receive(ProtocolCodec.Message(4, params.profileJson().put("sid", sid)
                .put("runtime_version", "fixture").toString(), null, 1, 0, 2))
            val png = fixturePng(true)
            assertTrue(png.size in 8193..65536)
            var stamp = 1000L
            var mapEpoch = 1L
            var hasMap = true
            val route = object : NativeLiveNavigation.Route {
                override val parameters = params
                override val generation = 1L
                override val token = "fixture-route"
                override val rasterContentEpoch get() = mapEpoch
                override fun observation() = NativeLiveNavigation.Observation(
                    NativePhoneGuidance.Snapshot(stamp, 1, 7, 0, 0, -1, 100, 300,
                        -1, "", "", "fixture", false, false), png.takeIf { hasMap }, null)
                override fun close() {}
            }
            val live = NativeLiveNavigation(session, route)
            val guidance = checkNotNull(live.next(1, 1100))
            assertNull(guidance.raster)
            // A map-only change must not reject already queued guidance.
            ++mapEpoch
            assertTrue(live.canWrite(guidance, 1101))
            live.written(guidance, true, 1101)
            val view = NativeRouteScene.Identity(sid, 1, 1, route.token).json()
                .put("view_generation", 1).put("view_mode", "MINI")
                .put("width", 184).put("height", 90).put("codec", "PNG")
            session.receive(ProtocolCodec.Message(0x39, view.toString(), null, 1, 0, 2))
            val old = checkNotNull(live.next(2, 1200))
            assertNotNull(old.raster)
            assertTrue(live.canWrite(old, 1200))
            val oldEpoch = old.rasterContentEpoch
            if (firstFragmentSent) live.written(old, true, 1200)
            ++mapEpoch
            hasMap = false // the old image is retired by the route owner
            stamp = 2000L
            assertEquals(0L, route.observationEpoch)
            if (!firstFragmentSent) {
                assertFalse(live.canWrite(old, 2000))
                live.written(old, false, 2000, notSubmitted = true)
            }
            val next = checkNotNull(live.next(3, 2001))
            assertNull(next.raster) // no fragment of the superseded turn
            assertTrue(live.canWrite(next, 2001))
            live.written(next, true, 2001)
            assertNull(live.failure)
            hasMap = true
            val replacement = checkNotNull(live.next(4, 2002))
            assertNotNull(replacement.raster)
            assertNotEquals(oldEpoch, replacement.rasterContentEpoch)
            assertEquals(mapEpoch, replacement.rasterContentEpoch)
            assertTrue(live.canWrite(replacement, 2002))
            live.written(replacement, true, 2002)
            assertNull(live.failure)
            live.close()
        }
    }

    // Standard RGB PNG using only classes on Android's unit-test compile
    // classpath. A constant image fits one fragment; seeded noise spans many.
    private fun fixturePng(noise: Boolean, width: Int = 184, height: Int = 90): ByteArray {
        val result = java.io.ByteArrayOutputStream()
        val output = java.io.DataOutputStream(result)
        output.write(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))
        fun chunk(name: String, data: ByteArray) {
            val type = name.toByteArray(Charsets.US_ASCII)
            val crc = java.util.zip.CRC32().apply { update(type); update(data) }
            output.writeInt(data.size)
            output.write(type)
            output.write(data)
            output.writeInt(crc.value.toInt())
        }
        val ihdr = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(ihdr).use {
            it.writeInt(width)
            it.writeInt(height)
            it.write(byteArrayOf(8, 2, 0, 0, 0))
        }
        chunk("IHDR", ihdr.toByteArray())
        val compressed = java.io.ByteArrayOutputStream()
        val random = java.util.Random(7)
        java.util.zip.DeflaterOutputStream(compressed).use { z ->
            repeat(height) {
                z.write(0) // PNG scanline filter None
                val row = ByteArray(width * 3)
                if (noise) random.nextBytes(row)
                z.write(row)
            }
        }
        chunk("IDAT", compressed.toByteArray())
        chunk("IEND", byteArrayOf())
        return result.toByteArray()
    }

    private fun verifyRasterInterleaveAndExpiry(arrive: Boolean) {
        // JVM-only synthetic fixture. The generated PNG is real, but the
        // coordinates/route and peer replies are not device observations.
        val sid = "0123456789abcdef0123456789abcdef"
        val params = NativeNavigationStartup.Parameters(NativeNavigationStartup.Profile.RASTER_FRAME,
            1, "ko-KR", "KR", 1, 1, "overseas", "JVM fixture")
        val limits = NativeNavigationCapabilities.RasterLimits(4096,
            NativeNavigationCapabilities.ViewLimits(184, 90, 65536, 16),
            NativeNavigationCapabilities.ViewLimits(540, 220, 262144, 64))
        val session = NativeNavigationStartup.Session(params, sid)
        session.configureRaster(NativeNavigationCapabilities(true, false, true, true, limits))
        session.acceptInitialPresetFrame(1)
        session.receive(ProtocolCodec.Message(4, params.profileJson().put("sid", sid)
            .put("runtime_version", "fixture").toString(), null, 1, 0, 2))
        val png = fixturePng(true)
        var currentPng = png
        assertTrue(png.size in 8193..65536)
        var observedAt = 1000L
        var arrival = false
        val route = object : NativeLiveNavigation.Route {
            override val parameters = params
            override val generation = 1L
            override val token = "fixture-route"
            override fun observation() = NativeLiveNavigation.Observation(
                NativePhoneGuidance.Snapshot(observedAt, if (arrival) 4 else 1, 0, 0, 0, -1,
                    100, 300, -1, "", "", "fixture", false, arrival), currentPng, null)
            override fun close() {}
        }
        val live = NativeLiveNavigation(session, route)
        fun message(write: NativeLiveNavigation.Write) =
            ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(write.packet).single().payload)
        val first = checkNotNull(live.next(2, 1100))
        assertEquals(0x34, message(first).type)
        live.written(first, true, 1110)
        val request = NativeRouteScene.Identity(sid, 1, 1, route.token).json()
            .put("view_generation", 1).put("view_mode", "MINI")
            .put("width", 184).put("height", 90).put("codec", "PNG")
        session.receive(ProtocolCodec.Message(0x39, request.toString(), null, 1, 0, 2))
        observedAt = 1200
        val fragment0 = checkNotNull(live.next(3, 1250))
        assertEquals(0x35, message(fragment0).type)
        assertEquals(0, org.json.JSONObject(message(fragment0).json!!).getInt("fragment_index"))
        assertNull(live.next(4, 1260))
        live.written(fragment0, true, 1270)
        observedAt = 1300
        val guidance = checkNotNull(live.next(5, 1350))
        assertEquals(0x34, message(guidance).type)
        live.written(guidance, true, 1360)
        observedAt = 1400
        val fragment1 = checkNotNull(live.next(6, 1450))
        assertEquals(0x35, message(fragment1).type)
        assertEquals(1, org.json.JSONObject(message(fragment1).json!!).getInt("fragment_index"))
        live.written(fragment1, true, 1460)
        observedAt = 1500
        val resumedGuidance = checkNotNull(live.next(7, 1550))
        assertEquals(0x34, message(resumedGuidance).type)
        live.written(resumedGuidance, true, 1560)
        if (arrive) {
            // A fresh arrival may finish even though the partial image has expired.
            observedAt = 4900
            arrival = true
            val end = checkNotNull(live.next(8, 5000))
            assertEquals(0x34, message(end).type)
            assertTrue(org.json.JSONObject(message(end).json!!).getBoolean("arrival"))
            assertFalse(live.arrived)
            live.written(end, true, 5010)
            assertTrue(live.arrived)
        } else {
            // Retire the expired image, never continue its old fragment index.
            // A replacement must come from a fresh observation with a new frame identity.
            observedAt = 4900
            val replacement = checkNotNull(live.next(8, 5000))
            assertEquals(0x35, message(replacement).type)
            val originalHeader = org.json.JSONObject(message(fragment0).json!!)
            val replacementHeader = org.json.JSONObject(message(replacement).json!!)
            assertEquals(originalHeader.getLong("frame_seq") + 1, replacementHeader.getLong("frame_seq"))
            assertEquals(0, replacementHeader.getInt("fragment_index"))
            assertEquals(4900L, replacement.observedAtMs)
            assertNull(live.failure)
            assertFalse(live.arrived)
            live.written(replacement, true, 5010)
            observedAt = 5100
            val current = checkNotNull(live.next(9, 5150))
            assertEquals(0x34, message(current).type)
            live.written(current, true, 5160)

            observedAt = 7900
            val lastReplacement = checkNotNull(live.next(10, 8000))
            assertEquals(0x35, message(lastReplacement).type)
            val lastHeader = org.json.JSONObject(message(lastReplacement).json!!)
            assertEquals(replacementHeader.getLong("frame_seq") + 1, lastHeader.getLong("frame_seq"))
            assertEquals(0, lastHeader.getInt("fragment_index"))
            // The socket guard explicitly rejects this queued packet before write.
            // Budget is now spent; do not loop on stale or uncertain data.
            assertFalse(live.canWrite(lastReplacement, 10900))
            live.written(lastReplacement, false, 10900, notSubmitted = true)
            assertNull(live.failure)
            assertEquals(NativeRasterTransfer.State.WAITING_VIEW, session.rasterState)
            observedAt = 10950
            val after = checkNotNull(live.next(11, 11000))
            assertEquals(0x34, message(after).type)
            live.written(after, true, 11010)
            assertNull(live.next(12, 11020))

            // An authenticated new view request permits a fresh frame, not a replay.
            session.receive(ProtocolCodec.Message(0x39, request.put("view_generation", 2).toString(), null, 1, 0, 2))
            val newView = checkNotNull(live.next(13, 11030))
            assertEquals(0x35, message(newView).type)
            val newHeader = org.json.JSONObject(message(newView).json!!)
            assertEquals(2L, newHeader.getLong("view_generation"))
            assertEquals(1L, newHeader.getLong("frame_seq"))
            assertEquals(0, newHeader.getInt("fragment_index"))
            assertNull(live.failure)
            // A correlated peer rejection is a map-only fault, unlike
            // an ambiguous socket failure. Finish the current frame, reject
            // it, and keep measured guidance flowing without replay.
            live.written(newView, true, 11040)
            var sequence = 14
            var tick = 11050L
            var lastHeaderForView = newHeader
            while (session.rasterState == NativeRasterTransfer.State.SENDING) {
                val fragment = checkNotNull(live.next(sequence++, tick))
                assertEquals(0x35, message(fragment).type)
                lastHeaderForView = org.json.JSONObject(message(fragment).json!!)
                live.written(fragment, true, tick++)
            }
            assertEquals(NativeRasterTransfer.State.AWAITING_COMMIT, session.rasterState)
            val rejected = NativeRouteScene.Identity(sid, 1, 1, route.token).json()
                .put("view_generation", 2).put("frame_seq", lastHeaderForView.getLong("frame_seq"))
                .put("crc32", lastHeaderForView.getLong("crc32")).put("code", 44)
            session.receive(ProtocolCodec.Message(0x37, rejected.toString(), null, 1, 0, 1))
            assertEquals(NativeRasterTransfer.State.FAILED, session.rasterState)
            observedAt = 11100L
            val guidanceAfterRejection = checkNotNull(live.next(sequence++, 11110L))
            assertEquals(0x34, message(guidanceAfterRejection).type)
            live.written(guidanceAfterRejection, true, 11120L)
            assertNull(live.failure)
            assertNull(live.next(sequence++, 11130L))
            // Invalid local PNG bytes must not abort the journey either.
            currentPng = byteArrayOf(1, 2, 3)
            session.receive(ProtocolCodec.Message(0x39, request.put("view_generation", 3).toString(), null, 1, 0, 2))
            assertNull(live.next(sequence++, 11140L))
            assertTrue(live.mapRecoveryPending)
            assertNull(live.failure)
            observedAt = 11200L
            val afterInvalid = checkNotNull(live.next(sequence++, 11210L))
            assertEquals(0x34, message(afterInvalid).type)
            live.written(afterInvalid, true, 11220L)
            currentPng = png
            session.receive(ProtocolCodec.Message(0x39, request.put("view_generation", 4).toString(), null, 1, 0, 2))
            val freshView = checkNotNull(live.next(sequence, 11230L))
            assertEquals(0x35, message(freshView).type)
            assertEquals(4L, org.json.JSONObject(message(freshView).json!!).getLong("view_generation"))
            // A real/ambiguous socket failure remains terminal for this
            // device session. The connection owner handles route recovery.
            live.written(freshView, false, 11240L)
            assertNotNull(live.failure)
        }
        live.close()
    }

    @Test fun gpsRecoveryRearmsOnlyOnActualEligibilityOrMeasurement() {
        val gps = RouteLocationPolicy.Recovery()
        val fused = RouteLocationPolicy.Recovery()
        assertFalse(gps.claim(1_000L, true, true, 1_000L))
        assertFalse(fused.claim(1_000L, true, true, 1_000L))
        assertTrue(gps.claim(16_000L, true, true, 1_000L))
        assertFalse(gps.claim(30_999L, true, true, 16_000L))
        assertTrue(gps.claim(31_000L, true, true, 16_000L))
        assertTrue(gps.claim(61_000L, true, true, 31_000L))
        assertFalse(gps.claim(200_000L, true, true, 61_000L))
        assertEquals(3, gps.attempts)
        assertEquals(0, fused.attempts)
        // Actual restriction, then permission/provider/power restoration:
        // re-register even with a recent callback and an old success flag.
        assertFalse(gps.claim(201_000L, false, true, 200_999L))
        assertTrue(gps.claim(202_000L, true, true, 201_999L))
        assertEquals(1, gps.attempts)
        assertFalse(gps.claim(203_000L, true, false, 202_000L))
        assertTrue(gps.claim(217_000L, true, false, 202_000L))
        gps.validMeasurement()
        assertEquals(0, gps.attempts)
        assertFalse(gps.claim(218_000L, true, true, 218_000L))
        // Independent provider failure does not share GPS's retry budget.
        assertTrue(fused.claim(218_000L, true, false, 217_999L))
        assertEquals(1, fused.attempts)
    }

    @Test fun rapidProviderToggleRearmsRecoveryWhenHealthTickMissesDisabledInterval() {
        val gps = RouteLocationPolicy.Recovery()
        assertFalse(gps.claim(1_000L, true, true, 1_000L))
        // Exhaust the per-provider budget through genuine silence.
        assertTrue(gps.claim(16_000L, true, true, 1_000L))
        assertTrue(gps.claim(31_000L, true, true, 16_000L))
        assertTrue(gps.claim(61_000L, true, true, 31_000L))
        assertFalse(gps.claim(200_000L, true, true, 61_000L))
        assertEquals(3, gps.attempts)
        // Disabled -> enabled queued before healthTick: the enabled callback
        // removes the queued tick, so claim(false) never runs. The disabled
        // callback itself must record the ineligible interval.
        gps.providerDisabled()
        assertTrue(gps.claim(200_100L, true, true, 200_050L))
        assertEquals(1, gps.attempts)
        // One toggle rearms once; a later healthy tick does not claim again.
        assertFalse(gps.claim(200_200L, true, true, 200_200L))

        val fused = RouteLocationPolicy.Recovery()
        assertFalse(fused.claim(1_000L, true, true, 1_000L))
        fused.providerDisabled()
        assertTrue(fused.claim(2_000L, true, true, 1_999L))
        assertEquals(1, fused.attempts)
        // Recording ineligibility while still disabled does not claim early.
        fused.providerDisabled()
        assertFalse(fused.claim(3_000L, false, true, 2_999L))
        assertTrue(fused.claim(4_000L, true, true, 3_999L))
        assertEquals(1, fused.attempts)
    }

    @Test fun exactTurnOnlyNeverGuessFromEtaOrConflict() {
        val p = KoreanNavigationText
        assertEquals(KoreanNavigationText.Instruction("우회전", 300), p.parse(listOf("300m 앞에서 우회전")))
        assertEquals(KoreanNavigationText.Instruction("좌회전", 200), p.parse(listOf("전방 200m 좌회전")))
        assertEquals(KoreanNavigationText.Instruction("직진", 1500), p.parse(listOf("직진 1.5km")))
        assertEquals(KoreanNavigationText.Instruction("좌회전", 300), p.parse(listOf("In 300 m turn left")))
        assertNull(p.parse(listOf("300m 앞 우회전", "300m 앞 좌회전")))
        assertNull(p.parse(listOf("도착 예정 5분", "3km")))
        assertNull(p.parse(listOf("목적지에 도착했습니다")))
        assertNull(p.parse(listOf("경로를 다시 탐색합니다")))
        assertNull(p.parse(listOf("직진 20km")))
    }

    @Test fun onlyMatchingFreshSelectedDisplayMayResume() {
        val s = GlassesState(link = LinkState(LinkPhase.FULL), navigation = NavigationState(true, "naver-current", "frame"))
        val resume = GlassesEvent.ResumeNavigation("naver-current")
        val resumed = GlassesCoordinator.reduce(s, resume)
        assertEquals(DisplayIntent.Navigation, resumed.state.intent)
        assertEquals(PageMode.NAVIGATION, resumed.state.session?.mode)
        assertTrue(resumed.effects.any { it is GlassesEffect.StartPage })
        assertFalse(resumed.effects.any { it is GlassesEffect.FollowNavigation })
        val rejected = listOf(
            s.copy(navigation = s.navigation.copy(key = "different")),
            s.copy(navigation = s.navigation.copy(enabled = false)),
            s.copy(navigation = s.navigation.copy(frame = null)),
            s.copy(link = LinkState(LinkPhase.RETRY_WAIT)),
            s.copy(ownership = DisplayOwnership.YIELDED),
            s.copy(error = "page close failed"),
            s.copy(disconnecting = true),
            s.copy(intent = DisplayIntent.Translation),
            s.copy(session = PageSession(2, PageMode.NAVIGATION, PagePhase.CLOSING, PageContent("naver-current", "frame")))
        )
        for (other in rejected) {
            val result = GlassesCoordinator.reduce(other, resume)
            assertFalse("must not reopen after ${other.displayDescription}", result.effects.any { it is GlassesEffect.StartPage && it.session.mode == PageMode.NAVIGATION })
            assertNotEquals(DisplayIntent.Navigation, result.state.intent)
        }
        val stopped = GlassesCoordinator.reduce(s, GlassesEvent.StopNavigation)
        assertFalse(stopped.state.navigation.enabled)
        assertTrue(stopped.effects.any { it is GlassesEffect.StopFollowing })
        assertEquals(DisplayIntent.Idle, GlassesCoordinator.reduce(stopped.state, resume).state.intent)
    }

    @Test fun automaticAttachmentAndRestorationPolicy() {
        val p = NavigationVoicePolicy
        val D = NavigationVoicePolicy.Decision.FOLLOW
        assertEquals(D, p.decide(10, 20, true, 1, 1, true))
        assertEquals(NavigationVoicePolicy.Decision.WAIT, p.decide(10, 20, true, 1, 1, false))
        assertEquals(NavigationVoicePolicy.Decision.BUSY, p.decide(20, 20, true, 1, 1, false))
        assertEquals(NavigationVoicePolicy.Decision.EXPIRED, p.decide(20, 20, true, 0, 0, true))
        assertEquals(NavigationVoicePolicy.Decision.AMBIGUOUS, p.decide(10, 20, true, 2, 1, true))
        assertEquals(NavigationVoicePolicy.Decision.UNAVAILABLE, p.decide(10, 20, false, 1, 1, true))
        assertTrue(p.canRestore(true, true, true, true, true, true, true, false))
        for (i in 0..7) {
            val args = MutableList(8) { it != 7 }
            args[i] = !args[i]
            assertFalse(p.canRestore(args[0],args[1],args[2],args[3],args[4],args[5],args[6],args[7]))
        }
    }

    @Test fun verifiedUniqueCoordinatesOnly() {
        val p = NaverPlacePolicy
        assertNotNull(p.unique(1, "인천시청", "인천시청", "주소", "", "126.7052", "37.4563"))
        assertNotNull(p.unique(1, "인천시청", "인천시청", "주소", "", "1267052000", "374563000"))
        assertNull(p.unique(2, "인천시청", "인천시청", "주소", "", "126.7052", "37.4563"))
        assertNull(p.unique(1, "인천시청", "인천시청역", "주소", "", "126.7052", "37.4563"))
        assertNull(p.unique(1, "인천시청", "인천시청", "주소", "", "NaN", "37.4563"))
        assertNull(p.unique(1, "인천시청", "인천시청", "주소", "", "37.4563", "126.7052"))
        assertEquals("navigation", p.path(NaverVoiceCommand.Mode.CAR))
        assertEquals("route/walk", p.path(NaverVoiceCommand.Mode.WALK))
        assertEquals("route/public", p.path(NaverVoiceCommand.Mode.PUBLIC))
        assertNull(p.path(NaverVoiceCommand.Mode.UNSPECIFIED))
        // Synthetic JVM fixtures only; never sent to a device or used as guidance.
        val points = (0..1200).map { i -> NaverWalkingCourse.Point(37.0 + i * 0.0001, 126.0 + i * 0.0001) }
        val geometry = checkNotNull(NativeRouteScene.geometry(points))
        val local = checkNotNull(NativeRouteScene.geometry(points.take(20)))
        assertEquals(120000, geometry.bounds.north - geometry.bounds.south)
        assertEquals(0xcbf43926L, NativeRouteScene.crc32("123456789".toByteArray()))
        assertNull(NativeRouteScene.geometry(List(4097) { points[it % points.size] }))
        assertNull(NativeRouteScene.geometry(listOf(points[0], points[0])))
        val identity = NativeRouteScene.Identity("0123456789abcdef0123456789abcdef", 1, 2, "jvm-only")
        val scene = NativeRouteScene.encode(identity, "fixture", 1, geometry, local)
        assertTrue(scene.fragments.size > 1)
        val body = scene.fragments.flatMap { it.binary.toList() }.toByteArray()
        val decoded = org.json.JSONObject(body.toString(Charsets.UTF_8))
        assertEquals("ROUTE_SCENE_V1", decoded.getString("profile"))
        assertEquals(geometry.polyline6, decoded.getString("overview_polyline6"))
        assertEquals(local.polyline6, decoded.getString("local_polyline6"))
        assertEquals(geometry.bounds.north, decoded.getJSONObject("overview_bounds").getInt("north_e6"))
        var offset = 0
        scene.fragments.forEachIndexed { index, fragment ->
            val frame = ProtocolCodec.StreamDecoder().append(fragment.frame(index)).single()
            val message = ProtocolCodec.message(frame.payload)
            assertEquals(0x20, frame.protocol)
            assertEquals(0x3c, message.type)
            assertEquals(0L, message.mode)
            assertEquals(0L, message.sequence)
            assertArrayEquals(fragment.binary, message.audio)
            val header = org.json.JSONObject(message.json!!)
            assertEquals(index, header.getInt("fragment_index"))
            assertEquals(scene.fragments.size, header.getInt("fragment_count"))
            assertEquals(offset, header.getInt("fragment_offset"))
            assertEquals(fragment.binary.size, header.getInt("fragment_len"))
            assertEquals(body.size, header.getInt("total_len"))
            assertEquals(NativeRouteScene.crc32(body), header.getLong("crc32"))
            offset += fragment.binary.size
        }
        val first = org.json.JSONObject(scene.fragments.first().header)
        val response = identity.json().put("scene_id", "fixture")
            .put("route_hash", first.getString("route_hash")).put("total_len", body.size)
            .put("crc32", NativeRouteScene.crc32(body)).put("code", 0)
        val ack = ProtocolCodec.Message(0x3d, response.toString(), null, 1, 0, 1)
        assertTrue(scene.committed(ack))
        assertFalse(scene.committed(ack.copy(type = 0x3e)))
        assertFalse(scene.committed(ack.copy(json = response.put("route_generation", 3).toString())))
        val sid = "0123456789abcdef0123456789abcdef"
        val parameters = NativeNavigationStartup.Parameters(NativeNavigationStartup.Profile.VECTOR_TILE, 1,
            "ko-KR", "KR", 1, 1, "overseas", "JVM fixture only")
        val session = NativeNavigationStartup.Session(parameters, sid)
        val start = ProtocolCodec.StreamDecoder().append(session.startFrame(42)).single()
        val startMsg = ProtocolCodec.message(start.payload)
        assertEquals(0x20, start.protocol)
        assertEquals(1, startMsg.type)
        assertEquals(0L, startMsg.mode)
        assertEquals(0L, startMsg.sequence)
        val startJson = org.json.JSONObject(startMsg.json!!)
        assertEquals(sid, startJson.getString("sid"))
        assertEquals(1, startJson.getInt("trigger"))
        assertEquals(0, startJson.getInt("code"))
        val ready = ProtocolCodec.Message(4, parameters.profileJson().put("sid", sid)
            .put("runtime_version", "phone-hosted-v1").toString(), null, 1, 0, 2)
        val accepted = ProtocolCodec.Message(2, parameters.json().put("sid", sid).put("code", 0).toString(), null, 1, 0, 2)
        session.receive(ready.copy(json = parameters.profileJson().put("sid", "other").toString()))
        session.receive(ready)
        assertTrue(session.glassReady)
        assertFalse(session.startAccepted)
        assertEquals(NativeNavigationStartup.Session.Phase.STARTING, session.phase)
        session.receive(accepted.copy(json = parameters.json().put("sid", sid)
            .put("code", 0).put("locale", "en-US").toString()))
        assertTrue(session.incompatibleStartReply)
        assertFalse(session.startAccepted)
        session.receive(accepted)
        assertTrue(session.startAccepted)
        assertEquals(NativeNavigationStartup.Session.Phase.READY, session.phase)
        val parts = session.initialScene(1, "fixture-route", "fixture-scene", geometry, local)
        assertEquals(1L, org.json.JSONObject(parts.first().header).getLong("route_revision"))
        assertEquals(NativeNavigationStartup.Session.Phase.SCENE_PENDING, session.phase)
        val stop = ProtocolCodec.message(ProtocolCodec.StreamDecoder().append(session.closeFrame(43)!!).single().payload)
        assertEquals(3, stop.type)
        assertEquals(2, org.json.JSONObject(stop.json!!).getInt("reason_code"))
        assertNull(session.closeFrame(44))
        val peerEnd = ProtocolCodec.Message(3, org.json.JSONObject().put("sid", sid)
            .put("reason_code", 1).toString(), null, 1, 0, 2)
        assertEquals(1, session.peerEndReason(peerEnd))
        assertNull(session.peerEndReason(peerEnd.copy(mode = 0)))
        assertNull(session.peerEndReason(peerEnd.copy(json = org.json.JSONObject()
            .put("sid", "other").put("reason_code", 1).toString())))
        session.receive(ready)
        assertEquals(NativeNavigationStartup.Session.Phase.ENDED, session.phase)
        val rejected = NativeNavigationStartup.Session(parameters, sid)
        rejected.startFrame(45)
        rejected.receive(accepted.copy(json = parameters.json().put("sid", sid).put("code", 6).toString()))
        rejected.receive(ready)
        assertEquals(NativeNavigationStartup.Session.Phase.REJECTED, rejected.phase)
        assertEquals(6, rejected.rejectionCode)
        val presetConfig = NativeNavigationPresets.Config(1,
            NativeNavigationPresets.Slot("1234567890abcdef", "테스트 목적지"),
            NativeNavigationPresets.Slot("fedcba0987654321", "다른 목적지"))
        val presetBody = org.json.JSONObject().put("sid", sid).put("trigger", 2).put("code", 0)
            .put("preset", "HOME").put("preset_id", "1234567890abcdef")
            .put("engine_profile", "AUTO").put("map_profile", "AUTO").put("route_scene_profile", "AUTO")
        val request = ProtocolCodec.Message(1, presetBody.toString(), null, 1, 0, 2)
        assertEquals("집", NativeNavigationPresets.initialRequest(request, presetConfig)?.alias)
        assertEquals(sid, NativeNavigationPresets.initialRequest(request, presetConfig)?.sid)
        assertNull(NativeNavigationPresets.initialRequest(request.copy(mode = 0), presetConfig))
        assertNull(NativeNavigationPresets.initialRequest(request.copy(json = presetBody.put("preset_id", "other").toString()), presetConfig))
        val close = ProtocolCodec.StreamDecoder().append(NativeNavigationStartup.phoneCloseFrame(46, sid)).single()
        assertEquals(0x20, close.protocol)
        val closeMessage = ProtocolCodec.message(close.payload)
        assertEquals(3, closeMessage.type)
        assertEquals(0L, closeMessage.mode)
        assertEquals(sid, org.json.JSONObject(closeMessage.json!!).getString("sid"))
    }

    @Test fun hostFeatureAdvertisesConfiguredProviderBeforeRouteExists() {
        val ready = List(6) { true }
        fun available(v: List<Boolean>) = OfflineNativeRouteSettings.canAdvertise(v[0], v[1], v[2], v[3], v[4], v[5])
        assertTrue(available(ready))
        for (i in ready.indices) assertFalse("missing prerequisite $i", available(ready.mapIndexed { j, value -> j != i && value }))
        // Neither a route, fresh GPS fix, peer PNG profile nor session is an input.
        val idle = ProtocolCodec.StreamDecoder().append(ProtocolCodec.hostCapabilities(1, true, navigationCapabilities(available(ready)))).single()
        val body = org.json.JSONObject(idle.payload.toString(Charsets.UTF_8))
        assertEquals("1.0.0.0", body.getJSONArray("capabilities").getJSONObject(0).getString("app.navigation.main"))
        val revoked = ProtocolCodec.StreamDecoder().append(ProtocolCodec.hostCapabilities(2, false, navigationCapabilities(available(ready.mapIndexed { i, b -> i != 0 && b })))).single()
        val update = org.json.JSONObject(revoked.payload.toString(Charsets.UTF_8))
        assertEquals(3, update.getInt("type"))
        assertEquals(0, update.getJSONArray("capabilities").length())
    }

    @Test fun offlineRouteProgressUsesFreshFixAndRejectsAmbiguousCrossing() {
        fun pt(lat: Double, lon: Double) = NaverWalkingCourse.Point(lat,lon)
        val points = listOf(pt(37.0,127.0),pt(37.001,127.0),pt(37.001,127.001))
        val route = OfflineWalkingRoute.Route(NaverWalkingCourse.Course(points),
            listOf(OfflineWalkingRoute.Turn(1,5,0,89.0,90)), listOf(0.0,100.0,180.0),180.0)
        val fix = OfflineRouteProgress.Fix(pt(37.0005,127.0),5.0,1000L)
        val progress = requireNotNull(OfflineRouteProgress.match(route,fix,1200L))
        assertTrue(progress.remainingMeters in 140..150)
        assertTrue(requireNotNull(progress.nextTurnMeters) in 54..57)
        assertEquals(5, progress.nextTurn?.sourceCode)
        assertEquals(130, progress.remainingEstimateSeconds)
        // Real production mapping, not fixture-only values.
        val wire=checkNotNull(OfflineNativeRoute.verifiedWire())
        assertEquals(2,wire.travelMode)
        assertEquals(1,wire.guidingState)
        assertEquals(1,wire.unitSystem)
        assertEquals(1,wire.drivingSide)
        assertEquals(0,wire.noManeuver)
        val profile=NativeNavigationStartup.Parameters(NativeNavigationStartup.Profile.RASTER_FRAME,
            wire.travelMode,"ko-KR","KR",wire.unitSystem,wire.drivingSide,"overseas","선택한 경로")
        val startJson=profile.json()
        assertEquals(2,startJson.getInt("travel_mode"))
        assertEquals(1,startJson.getInt("unit_system"))
        assertEquals(1,startJson.getInt("driving_side"))
        assertEquals(2,wire.maneuver(1))
        assertEquals(4,wire.maneuver(2))
        assertEquals(7,wire.maneuver(5))
        assertEquals(19,wire.maneuver(14))
        assertNull(wire.maneuver(15))
        assertNull(wire.maneuver(17))
        assertNull(wire.maneuver(18))
        val guidance=checkNotNull(OfflineNativeRoute.snapshot(progress,wire,123))
        assertEquals(7,guidance.maneuver)
        assertEquals(123,guidance.speedMpsX100)
        assertEquals("우회전",guidance.instruction)
        for ((code, label) in listOf(15 to "유턴", 17 to "왼쪽 출구", 18 to "오른쪽 출구")) {
            val textOnly = checkNotNull(OfflineNativeRoute.snapshot(
                progress.copy(nextTurn=progress.nextTurn?.copy(sourceCode=code)),wire))
            assertEquals(0,textOnly.maneuver)
            assertEquals(label,textOnly.instruction)
            assertEquals(progress.nextTurnMeters,textOnly.nextActionDistanceM)
            assertEquals(progress.remainingMeters,textOnly.routeRemainDistanceM)
            assertFalse(textOnly.arrival)
        }
        assertNull(OfflineNativeRoute.snapshot(progress.copy(nextTurn=progress.nextTurn?.copy(sourceCode=99)),wire))
        assertNull(OfflineNativeRoute.snapshot(progress.copy(nextTurn=progress.nextTurn?.copy(sourceCode=15,exit=2)),wire))
        val circle=progress.copy(nextTurn=OfflineWalkingRoute.Turn(1,13,2,89.0,90))
        assertEquals(2,checkNotNull(OfflineNativeRoute.snapshot(circle,wire)).roundaboutExit)
        assertNull(OfflineNativeRoute.snapshot(circle.copy(nextTurn=circle.nextTurn?.copy(exit=0)),wire))
        val finalLeg=checkNotNull(OfflineNativeRoute.snapshot(progress.copy(nextTurn=null,nextTurnMeters=null),wire))
        assertEquals(0,finalLeg.maneuver)
        assertEquals(-1,finalLeg.nextActionDistanceM)
        assertFalse(finalLeg.arrival)
        assertNull(OfflineRouteProgress.match(route,fix,4000L))
        assertNull(OfflineRouteProgress.match(route,fix.copy(accuracyMeters=40.0),1200L))
        assertNull(OfflineRouteProgress.match(route,fix.copy(point=pt(37.0005,127.01)),1200L))
        // Out and back over the same geometry: proximity alone cannot
        // distinguish two different progress positions.
        val crossing = OfflineWalkingRoute.Route(
            NaverWalkingCourse.Course(listOf(points[0],points[1],points[0])),
            emptyList(),null,null)
        assertNull(OfflineRouteProgress.match(crossing,fix,1200L))
        val ambiguous = OfflineRouteProgress.assess(crossing,fix,1200L)
        assertEquals(OfflineRouteProgress.MatchIssue.AMBIGUOUS, ambiguous.matchIssue)
        assertTrue(ambiguous.matchIssue!!.recoverable)
        assertEquals(OfflineRouteProgress.MatchIssue.INVALID_INPUT,
            OfflineRouteProgress.assess(route,fix,4000L).matchIssue)
        assertFalse(OfflineRouteProgress.MatchIssue.INVALID_INPUT.recoverable)
        val unavailable = NativePhoneGuidance.locationUnavailable(1200L, routeMatchUncertain = true)
        assertEquals("경로상 위치 확인 중", unavailable.instruction)
        assertTrue(unavailable.gpsSignalWeak)
        assertFalse(unavailable.arrival)
        assertEquals(-1, unavailable.nextActionDistanceM)
        assertEquals(-1, unavailable.routeRemainDistanceM)
        assertEquals(-1, unavailable.etaSeconds)
        // A route crossing with a unique approach: preserve only a physically
        // reachable branch from the previous actual fix. A stale/wrong-route
        // anchor must not break the original ambiguity rule.
        val crossingPoint=pt(37.001,127.001)
        val loopRoute=OfflineWalkingRoute.Route(NaverWalkingCourse.Course(listOf(
            pt(37.0,127.001),crossingPoint,pt(37.002,127.001),
            pt(37.002,127.002),pt(37.001,127.002),crossingPoint,pt(37.001,127.0))),
            emptyList(),null,null)
        val approach=OfflineRouteProgress.Fix(pt(37.0009,127.001),3.0,5000L)
        val atCrossing=approach.copy(point=crossingPoint,observedAtMs=7000L)
        val anchor=checkNotNull(OfflineRouteProgress.assess(loopRoute,approach,5100L).anchor)
        assertNull(OfflineRouteProgress.assess(loopRoute,atCrossing,7100L).progress)
        assertNotNull(OfflineRouteProgress.assess(loopRoute,atCrossing,7100L,anchor).progress)
        assertNull(OfflineRouteProgress.assess(loopRoute,atCrossing.copy(observedAtMs=11000L),11100L,anchor).progress)
        // Three nearby traversals: the middle projection is nearest, each
        // outer candidate is about 19m along the course from it, but the
        // two outer candidates differ by about 38m. The full span is ambiguous.
        fun local(east: Double, north: Double) = pt(37.0 + north / 111195.0,
            127.0 + east / 88804.0)
        val folded = OfflineWalkingRoute.Route(NaverWalkingCourse.Course(listOf(
            local(-8.0,-3.0), local(8.0,-3.0), local(8.0,0.0),
            local(-8.0,0.0), local(-8.0,3.0), local(8.0,3.0))),
            emptyList(), null, null, requestedEnd = local(8.0,3.0))
        val center = OfflineRouteProgress.Fix(local(0.0,0.0),5.0,15000L)
        val unresolved = OfflineRouteProgress.assess(folded,center,15100L)
        assertNull(unresolved.progress)
        assertEquals(OfflineRouteProgress.MatchIssue.AMBIGUOUS, unresolved.matchIssue)
        assertFalse(unresolved.arrivalCandidate)
        assertFalse(unresolved.confidentlyOffRoute)
        // A recent actual fix can still constrain the same three traversals.
        // Use a high-accuracy observation on the first traverse, away from
        // the other two. The existing reach bound excludes the other legs.
        val firstLeg = center.copy(point=local(0.0,-3.0),accuracyMeters=1.0,observedAtMs=14500L)
        val firstAnchor = checkNotNull(OfflineRouteProgress.assess(folded,firstLeg,14600L).anchor)
        val constrained = OfflineRouteProgress.assess(folded,center,15100L,firstAnchor)
        assertNotNull(constrained.progress)
        assertFalse(constrained.arrivalCandidate)
        // A single ordinary junction with closely spaced projections remains usable.
        val junction = OfflineWalkingRoute.Route(NaverWalkingCourse.Course(listOf(
            local(-8.0,0.0),local(0.0,0.0),local(0.0,8.0))),emptyList(),null,null)
        assertNotNull(OfflineRouteProgress.assess(junction,center,15100L).progress)
        val noEstimate = OfflineWalkingRoute.Route(route.course,emptyList(),null,null)
        assertNull(requireNotNull(OfflineRouteProgress.match(noEstimate,fix,1200L)).remainingEstimateSeconds)
    }

    @Test fun offlineArrivalAndDeviationRequireRepeatedFreshUnambiguousMeasurements() {
        fun pt(lat: Double, lon: Double) = NaverWalkingCourse.Point(lat, lon)
        val end = pt(37.001,127.0)
        val points = listOf(pt(37.0,127.0), end)
        val route = OfflineWalkingRoute.Route(NaverWalkingCourse.Course(points),
            emptyList(), null, null, requestedEnd = end)
        fun assess(point: NaverWalkingCourse.Point, stamp: Long, accuracy: Double = 5.0,
                   source: OfflineWalkingRoute.Route = route, now: Long = stamp + 100) =
            OfflineRouteProgress.assess(source, OfflineRouteProgress.Fix(point, accuracy, stamp), now)
        val tracker = OfflineRouteProgress.TerminalTracker()
        val near = assess(end,1000L)
        assertTrue(near.arrivalCandidate)
        assertNull(tracker.observe(near,1000L,1100L))
        assertNull(tracker.observe(near,1000L,1200L))
        assertNull(tracker.observe(assess(end,2000L),2000L,2100L))
        assertEquals(OfflineRouteProgress.Terminal.ARRIVED,
            tracker.observe(assess(end,3000L),3000L,3100L))
        val wire = checkNotNull(OfflineNativeRoute.verifiedWire())
        val arrived = OfflineNativeRoute.arrivalSnapshot(checkNotNull(near.progress),wire,null)
        assertTrue(arrived.arrival)
        assertEquals(4,arrived.navState)
        assertEquals(23,arrived.maneuver)
        assertEquals(1000L,arrived.observedAtMs)
        val snappedWrong = OfflineWalkingRoute.Route(route.course,emptyList(),null,null,requestedEnd = pt(37.0017,127.0))
        assertFalse(assess(end,4000L,source=snappedWrong).arrivalCandidate)
        assertFalse(assess(end,4000L,accuracy=20.0).arrivalCandidate)
        assertFalse(assess(end,4000L,now=7000L).arrivalCandidate)
        val loop = OfflineWalkingRoute.Route(NaverWalkingCourse.Course(listOf(end,points.first(),end)),emptyList(),null,null,requestedEnd = end)
        assertFalse(assess(end,4000L,source=loop).arrivalCandidate)
        val far=pt(37.0005,127.002)
        val off=assess(far,4000L)
        assertTrue(off.confidentlyOffRoute)
        assertFalse(assess(far,4000L,accuracy=20.0).confidentlyOffRoute)
        tracker.reset()
        assertNull(tracker.observe(off,4000L,4100L))
        assertNull(tracker.observe(assess(far,5000L,accuracy=25.0),5000L,5100L))
        assertNull(tracker.observe(assess(far,6000L),6000L,6100L))
        assertNull(tracker.observe(assess(far,7000L),7000L,7100L))
        assertEquals(OfflineRouteProgress.Terminal.OFF_ROUTE,
            tracker.observe(assess(far,8000L),8000L,8100L))
    }

    @Test fun nativeRerouteRequiresMobileCloseInSameConnectedEpoch() {
        assertTrue(OfflineNativeRoute.mayRestartAfterEnd(2,true,true))
        for (reason in 0..8) if (reason != 2)
            assertFalse(OfflineNativeRoute.mayRestartAfterEnd(reason,true,true))
        assertFalse(OfflineNativeRoute.mayRestartAfterEnd(2,false,true))
        assertFalse(OfflineNativeRoute.mayRestartAfterEnd(2,true,false))
        val sid = "0123456789abcdef0123456789abcdef"
        val params = NativeNavigationStartup.Parameters(NativeNavigationStartup.Profile.RASTER_FRAME,
            2,"ko-KR","KR",1,1,"overseas","fixture")
        val session = NativeNavigationStartup.Session(params,sid)
        fun end(id: String, reason: Int) = ProtocolCodec.Message(3,
            org.json.JSONObject().put("sid",id).put("reason_code",reason).toString(),null,1,0,2)
        assertEquals(2,session.peerEndReason(end(sid,2)))
        assertNull(session.peerEndReason(end("other",2)))
        assertNull(session.peerEndReason(end(sid,2).copy(mode=1)))
        assertNull(session.peerEndReason(end(sid,8)))
    }

    @Test fun observedSquareMiniProfilePreservesLegacyAndExactPngDimensions() {
        val id = "current-query"
        val body = org.json.JSONObject().put("request_id", id).put("code", 0).put("protocol_version", 1)
            .put("supported_engine_profiles", org.json.JSONArray().put("PHONE_GUIDANCE_V1").put("AMAP_PB_V1"))
            .put("supported_map_profiles", org.json.JSONArray().put("REMOTE_RASTER_FRAME_V1").put("REMOTE_VECTOR_TILE_V1").put("NONE"))
            .put("guidance_supported", true).put("map_supported", true)
            .put("map_frame_codec", "PNG").put("single_frame_in_flight", true)
            .put("map_frame_fragment_size", 4096)
            .put("mini_max_png_bytes", 65536).put("mini_max_fragment_count", 16)
            .put("overview_map_width", 540).put("overview_map_height", 220)
            .put("overview_max_png_bytes", 262144).put("overview_max_fragment_count", 64)
        fun parse(w: Int, h: Int) = NativeNavigationCapabilities.parse(
            ProtocolCodec.Message(0x31, body.put("mini_map_width", w).put("mini_map_height", h).toString(), null, 1, 0, 2), id)
        for ((w, h) in listOf(184 to 90, 154 to 154)) {
            val caps = checkNotNull(parse(w, h))
            val limits = checkNotNull(caps.raster)
            assertEquals(w, limits.mini.width)
            assertEquals(h, limits.mini.height)
            assertFalse(caps.shouldRetryIncompleteRaster(1))
            val key = NativeRasterFrame.Key(NativeRouteScene.Identity("0123456789abcdef0123456789abcdef", 1, 1, "fixture-route"), 1, 1)
            val encoded = NativeRasterFrame.encode(limits, key, NativeRasterFrame.View.MINI, fixturePng(false, w, h))
            val header = org.json.JSONObject(encoded.fragments.first().header)
            assertEquals(w, header.getInt("width"))
            assertEquals(h, header.getInt("height"))
            assertTrue(runCatching {
                NativeRasterFrame.encode(limits, key, NativeRasterFrame.View.MINI, fixturePng(false, h, w + 1))
            }.isFailure)
        }
        assertNull(parse(154, 90)?.raster)
        assertNull(parse(185, 90)?.raster)
        body.put("map_frame_fragment_size", 2048)
        assertNull(parse(154, 154)?.raster)
    }

    @Test fun observedModeTwoCapabilityReplyRequiresExactRequestId() {
        val id = "current-query"
        val json = org.json.JSONObject().put("request_id",id).put("code",0).put("protocol_version",1)
            .put("supported_engine_profiles",org.json.JSONArray().put("PHONE_GUIDANCE_V1"))
            .put("guidance_supported",true).put("map_supported",false)
        val reply = ProtocolCodec.Message(0x31,json.toString(),null,1,0,2)
        assertTrue(NativeNavigationCapabilities.matchesPending(reply,id,19))
        assertNotNull(NativeNavigationCapabilities.parse(reply,id))
        assertFalse(NativeNavigationCapabilities.matchesPending(reply,"old-query",19))
        assertFalse(NativeNavigationCapabilities.matchesPending(reply.copy(mode=1),id,19))
        assertNull(NativeNavigationCapabilities.parse(reply.copy(mode=0),id))
        assertNull(NativeNavigationCapabilities.parse(reply.copy(audio=byteArrayOf(1)),id))
        assertNull(NativeNavigationCapabilities.parse(reply.copy(json=json.put("code",17).toString()),id))
    }

    @Test fun observedExplicitStatusQuestionsStayLocalAndReadOnly() {
        assertEquals(NativeStatusQuestion.Kind.NAVIGATION, NativeStatusQuestion.parse("아니네비연동상태를파악해봐",ConversationSource.NATIVE,false))
        assertEquals(NativeStatusQuestion.Kind.NAVIGATION, NativeStatusQuestion.parse("네비게이션연동상태로확인해봐",ConversationSource.NATIVE,false))
        assertNull(NativeStatusQuestion.parse("네비게이션연동상태로확인해봐",ConversationSource.REALTIME,false))
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_UP, LocalDeviceQuery.parse("밝기를 올려줘",ConversationSource.NATIVE,false)?.kind)
        assertNull(LocalDeviceQuery.parse("밝기를 올려줘",ConversationSource.REALTIME,false))
        assertEquals(NativeStatusQuestion.Kind.FIRMWARE, NativeStatusQuestion.parse("지금우리펌웨어는어떤버전인데",ConversationSource.NATIVE,false))
        assertNull(NativeStatusQuestion.parse("지금우리펌웨어는어떤버전인데",ConversationSource.REALTIME,false))
        assertNull(NativeStatusQuestion.parse("지금우리펌웨어는어떤버전인데",ConversationSource.NATIVE,true))
        assertNull(NativeStatusQuestion.parse("펌웨어 업데이트해줘",ConversationSource.NATIVE,false))
    }
    @Test fun registrySupportIsNotTransientGpsReadiness() {
        assertTrue(OfflineNativeRouteSettings.supportsConfiguredProvider(true,true,true))
        assertFalse(OfflineNativeRouteSettings.supportsConfiguredProvider(false,true,true))
        assertFalse(OfflineNativeRouteSettings.supportsConfiguredProvider(true,false,true))
        assertFalse(OfflineNativeRouteSettings.supportsConfiguredProvider(true,true,false))
        // A missing location permission/service/GPS still blocks actual routing.
        assertFalse(OfflineNativeRouteSettings.canAdvertise(true,true,true,false,true,true))
        assertFalse(OfflineNativeRouteSettings.canAdvertise(true,true,true,true,false,true))
        assertFalse(OfflineNativeRouteSettings.canAdvertise(true,true,true,true,true,false))
    }
}
