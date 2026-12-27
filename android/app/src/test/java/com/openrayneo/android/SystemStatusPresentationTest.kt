// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Test
import com.openrayneo.android.SystemStatusPolicy.Phase

class SystemStatusPresentationTest {
    @Test fun uncertainPersistenceSurvivesReopeningTheStoreUntilSuccessfulWrite() {
        val gate = ChatContinuity.PersistenceGate()
        var cached = ChatContinuity.State(true)
        var disk = cached
        var fail = true
        fun open() = ChatContinuity({ gate.read { cached } }, { next ->
            gate.write {
                cached = next
                check(!fail) { "commit failed after cache update" }
                disk = next
            }
        })
        val first = open()
        org.junit.Assert.assertTrue(runCatching { first.configure(false) }.isFailure)
        assertEquals(ChatContinuity.State(), cached)
        assertEquals(ChatContinuity.State(true), disk)
        val reopened = open()
        org.junit.Assert.assertTrue(runCatching { reopened.prepareBackendChange() }.isFailure)
        org.junit.Assert.assertTrue(runCatching { reopened.clear() }.isFailure)
        fail = false
        first.configure(false)
        assertEquals(ChatContinuity.State(), disk)
        val settled = open()
        settled.prepareBackendChange()
        assertEquals(disk, settled.state)
    }

    @Test fun backendChangeRequiresReadableEmptyConversationWithoutWriting() {
        val ordinary = checkNotNull(ChatContinuity.turn("phone", "질문", "답변"))
        val wake = checkNotNull(ChatContinuity.turn("glasses", "호출", "응답"))
        for (stored in listOf(
            ChatContinuity.State(true, listOf(ordinary)),
            ChatContinuity.State(true, wakeArchiveEnabled = true, wakeTurns = listOf(wake)),
            ChatContinuity.State(true, listOf(ordinary), true, listOf(wake))
        )) {
            var writes = 0
            val chat = ChatContinuity({ stored }, { writes++ })
            org.junit.Assert.assertTrue(runCatching { chat.prepareBackendChange() }.isFailure)
            assertEquals(stored, chat.state)
            assertEquals(0, writes)
        }
        var failedWrites = 0
        val unreadable = ChatContinuity({ error("read unavailable") }, { failedWrites++ })
        org.junit.Assert.assertTrue(runCatching { unreadable.prepareBackendChange() }.isFailure)
        assertEquals(0, failedWrites)
        val empty = ChatContinuity.State(true, wakeArchiveEnabled = true)
        var writeAvailable = false
        val chat = ChatContinuity({ empty }, { failedWrites++; check(writeAvailable) { "write unavailable" } })
        val old = chat.ticket("질문")
        val oldWake = chat.wakeArchiveTicket()
        chat.prepareBackendChange()
        assertEquals(empty, chat.state)
        assertEquals(null, chat.remember(old, "phone", "늦은 질문", "늦은 답변"))
        assertEquals(null, chat.rememberWake(oldWake, "늦은 호출", "늦은 응답"))
        assertEquals(0, failedWrites)
        // A failed append leaves disk settlement uncertain. Require a
        // successful explicit reset, even if the in-memory list is empty.
        assertEquals(null, chat.remember(chat.ticket("질문"), "phone", "질문", "답변"))
        assertEquals(1, failedWrites)
        org.junit.Assert.assertTrue(runCatching { chat.prepareBackendChange() }.isFailure)
        assertEquals(1, failedWrites)
        writeAvailable = true
        chat.clear()
        assertEquals(2, failedWrites)
        chat.prepareBackendChange()
        assertEquals(empty, chat.state)
        assertEquals(2, failedWrites)
        writeAvailable = false
        org.junit.Assert.assertTrue(runCatching { chat.configure(false) }.isFailure)
        assertEquals(empty, chat.state)
        org.junit.Assert.assertTrue(runCatching { chat.prepareBackendChange() }.isFailure)
        assertEquals(3, failedWrites)
        writeAvailable = true
        chat.configure(false)
        chat.prepareBackendChange()
        assertEquals(ChatContinuity.State(), chat.state)
        assertEquals(4, failedWrites)
    }

    @Test fun unreadableSharedArchiveCannotBeOverwrittenByConsentOrReset() {
        var writes = 0
        val chat = ChatContinuity({ throw IllegalStateException("unreadable") }, { writes++ })
        assertEquals(null, chat.ticket("질문"))
        assertEquals(null, chat.wakeArchiveTicket())
        org.junit.Assert.assertTrue(chat.latestAnswer().contains("원본을 보존"))
        for (operation in listOf<() -> Unit>({ chat.configure(true) }, { chat.configure(false) },
            { chat.clear() }, { chat.configureWakeArchive(true) }, { chat.configureWakeArchive(false) })) {
            org.junit.Assert.assertTrue(runCatching(operation).isFailure)
        }
        assertEquals(0, writes)
        assertEquals(ChatContinuity.State(), chat.state)
    }

    @Test fun dedicatedWakeArchiveIsSeparateConsentedAndNeverReusableContext() {
        var saved = ChatContinuity.State()
        val chat = ChatContinuity({ saved }, { saved = it })
        chat.configure(true)
        assertEquals(null, chat.wakeArchiveTicket())
        chat.configureWakeArchive(true)
        val ticket = chat.wakeArchiveTicket()
        chat.rememberWake(ticket, "비공개 전용 질문", "전용 답변")
        chat.remember(chat.ticket("일반 질문"), "phone", "일반 질문", "일반 답변")
        assertEquals(1, saved.wakeTurns.size)
        assertEquals(1, saved.turns.size)
        assertEquals(listOf("일반 질문"), chat.ticket("비공개 전용 질문")?.turns?.map { it.question })
        assertEquals(saved, ChatContinuity({ saved }, { saved = it }).state)
        val lateTicket = chat.wakeArchiveTicket()
        chat.configureWakeArchive(false)
        assertEquals(emptyList<ChatContinuity.Turn>(), saved.wakeTurns)
        assertEquals(1, saved.turns.size)
        chat.configureWakeArchive(true)
        assertEquals(null, chat.rememberWake(lateTicket, "늦은 질문", "늦은 답변"))
    }

    @Test fun dedicatedWakeArchiveClearsAndBoundsWithoutChangingOrdinaryTurns() {
        var saved = ChatContinuity.State()
        val chat = ChatContinuity({ saved }, { saved = it })
        chat.configure(true)
        chat.configureWakeArchive(true)
        val ticket = chat.wakeArchiveTicket()
        assertEquals(null, chat.rememberWake(ticket, "질문", "[PASS]"))
        assertEquals(null, chat.rememberWake(ticket, "질문", "재사용 답변"))
        repeat(34) { chat.rememberWake(chat.wakeArchiveTicket(), "질문 $it", "답변 $it") }
        assertEquals(30, saved.wakeTurns.size)
        assertEquals("질문 4", saved.wakeTurns.first().question)
        assertEquals(emptyList<ChatContinuity.Turn>(), chat.ticket("질문")?.turns)
        val lateTicket = chat.wakeArchiveTicket()
        chat.clear()
        assertEquals(true, saved.wakeArchiveEnabled)
        assertEquals(emptyList<ChatContinuity.Turn>(), saved.wakeTurns)
        assertEquals(null, chat.rememberWake(lateTicket, "이전 질문", "답"))
        chat.rememberWake(chat.wakeArchiveTicket(), "새 질문", "답")
        chat.configure(false)
        assertEquals(ChatContinuity.State(), saved)
    }

    @Test fun reportPreviewRequestsAreExplicitAndNeverBackfillOrPassive() {
        for (q in listOf("개발용 리포트 만들어 줘", "이디스, 지금 발생한 문제를 조사하고 개발용 리포트를 만들어 줘",
            "대화 포함 개발 리포트 만들어줘")) {
            assertEquals(NativeStatusQuestion.Kind.DEVELOPMENT_REPORT, NativeStatusQuestion.parseExplicit(q))
            for (source in ConversationSource.entries) for (backfill in listOf(false, true)) {
                assertEquals(if (source == ConversationSource.NATIVE && !backfill) NativeStatusQuestion.Kind.DEVELOPMENT_REPORT else null,
                    NativeStatusQuestion.parse(q, source, backfill))
            }
        }
        for (q in listOf("개발용 리포트 만드는 기능을 개발해줘", "모든 대화를 자동 전송해줘", "진단 이력 삭제해줘"))
            org.junit.Assert.assertNotEquals(NativeStatusQuestion.Kind.DEVELOPMENT_REPORT, NativeStatusQuestion.parseExplicit(q))
    }

    @Test fun selfStatusOnlyRoutesExplicitNativeRequests() {
        for (q in listOf("현재 네 상태를 파악해 봐", "시스템 상태 알려줘", "자기진단해줘")) {
            assertEquals(NativeStatusQuestion.Kind.SELF_STATUS, NativeStatusQuestion.parseExplicit(q))
            for (source in ConversationSource.entries) for (backfill in listOf(false, true)) {
                assertEquals(if (source == ConversationSource.NATIVE && !backfill) NativeStatusQuestion.Kind.SELF_STATUS else null,
                    NativeStatusQuestion.parse(q, source, backfill))
            }
        }
        for (q in listOf("시스템 상태를 삭제해줘", "자기진단 기능을 개발해줘", "내 상태 알려줘"))
            org.junit.Assert.assertNotEquals(NativeStatusQuestion.Kind.SELF_STATUS, NativeStatusQuestion.parseExplicit(q))
    }

    @Test fun explicitPhoneBatteryQuestionsAreNotGlassesOrAmbientCommands() {
        val phoneQuestions = listOf("휴대폰 배터리 얼마야?", "핸드폰 충전 중이야?", "내 갤럭시 배터리 잔량 알려주세요", "폰 베터리 몇 % 남았어")
        for (speech in phoneQuestions) {
            assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY, NativeStatusQuestion.parseExplicit(speech))
            assertEquals(null, LocalDeviceQuery.parseExplicit(speech))
            for (source in ConversationSource.values()) for (backfill in listOf(false, true))
                assertEquals(if (source == ConversationSource.NATIVE && !backfill) NativeStatusQuestion.Kind.PHONE_BATTERY else null,
                    NativeStatusQuestion.parse(speech, source, backfill))
        }
        for (speech in listOf("배터리 얼마야", "안경 배터리 얼마야", "휴대폰 배터리 교체해줘", "휴대폰 배터리 얼마야 그리고 메일 보내줘", "휴대폰 충전 중이야라고 말했어"))
            org.junit.Assert.assertNotEquals(NativeStatusQuestion.Kind.PHONE_BATTERY, NativeStatusQuestion.parseExplicit(speech))
    }

    @Test fun sharedAnswerReplayIsExplicitAndNeverPassive() {
        for (text in listOf("마지막 공유 답변 보여줘", "공유 대화 마지막 답변 다시 보여줘!", "최근 공유 답변 알려줘")) {
            assertEquals(NativeStatusQuestion.Kind.SHARED_ANSWER, NativeStatusQuestion.parseExplicit(text))
            for (source in ConversationSource.values()) for (backfill in listOf(false, true))
                assertEquals(if (source == ConversationSource.NATIVE && !backfill) NativeStatusQuestion.Kind.SHARED_ANSWER else null,
                    NativeStatusQuestion.parse(text, source, backfill))
        }
        for (text in listOf("마지막 답변 보여줘", "최근 공유 답변 알려줘 그리고 보내줘", "공유 답변 삭제해줘", "마지막 공유 답변 보여줘라고 말했다"))
            org.junit.Assert.assertNotEquals(NativeStatusQuestion.Kind.SHARED_ANSWER, NativeStatusQuestion.parseExplicit(text))
    }

    @Test fun sharedAnswerReplayReadsOnlyConsentedLatestStoredTurn() {
        var stored = ChatContinuity.State()
        val chat = ChatContinuity({ stored }, { stored = it })
        assertEquals("대화 이어가기를 먼저 켜 주세요.", chat.latestAnswer())
        chat.configure(true)
        assertEquals("저장된 공유 대화 답변이 없습니다.", chat.latestAnswer())
        chat.remember(chat.ticket("첫 질문"), "phone", "첫 질문", "첫 답변")
        chat.remember(chat.ticket("다음 질문"), "glasses", "다음 질문", "한글😀".repeat(150))
        val before = stored
        val full = chat.latestAnswer()
        org.junit.Assert.assertTrue(full.startsWith("안경 공유 답변 · 저장본\n한글😀"))
        org.junit.Assert.assertFalse(full.contains("첫 답변"))
        val preview = chat.latestAnswer(100)
        org.junit.Assert.assertTrue(preview.length <= 100 && preview.endsWith("전체 저장본: 휴대폰 공유 대화"))
        assertEquals(preview, preview.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8))
        assertEquals(before, stored)
        chat.clear()
        assertEquals("저장된 공유 대화 답변이 없습니다.", chat.latestAnswer())
        chat.configure(false)
        assertEquals("대화 이어가기를 먼저 켜 주세요.", chat.latestAnswer())
    }

    @Test fun phoneBatteryReadbackPreservesUnknownAndValidZero() {
        val charge = NativeStatusQuestion.PhoneCharge.CHARGING
        assertEquals("휴대폰 배터리 25% · 충전 중", NativeStatusQuestion.phoneBatteryAnswer(50, 200, charge))
        assertEquals("휴대폰 배터리 0% · 충전 중 아님", NativeStatusQuestion.phoneBatteryAnswer(0, 100, NativeStatusQuestion.PhoneCharge.DISCHARGING))
        assertEquals("휴대폰 배터리 100% · 충전 완료", NativeStatusQuestion.phoneBatteryAnswer(100, 100, NativeStatusQuestion.PhoneCharge.FULL))
        assertEquals("휴대폰 배터리 잔량 미확인 · 충전 상태 미확인", NativeStatusQuestion.phoneBatteryAnswer(101, 100, NativeStatusQuestion.PhoneCharge.UNKNOWN))
        assertEquals("휴대폰 배터리 잔량 미확인 · 충전 중 아님", NativeStatusQuestion.phoneBatteryAnswer(-1, 0, NativeStatusQuestion.PhoneCharge.NOT_CHARGING))
        assertEquals("휴대폰 배터리 100% · 충전 중", NativeStatusQuestion.phoneBatteryAnswer(Int.MAX_VALUE, Int.MAX_VALUE, charge))
    }

    @Test fun nativeNavigationPresentationNeverConfusesEndReceiptWithDisplayRelease() {
        fun presentation(available: Boolean = true, close: Boolean = false, owned: Boolean = false,
                         route: Boolean = false, check: Boolean = false, feed: Boolean = false,
                         permission: Boolean = false, listener: Boolean = false, linked: Boolean = true,
                         instruction: Boolean = false, ready: Boolean = false, written: Boolean = false) =
            SystemStatusPolicy.navigation(available, close, owned, route, check, false, feed,
                permission, listener, linked, instruction, ready, written)
        val waiting = presentation(close = true)
        assertEquals(Phase.WAITING, waiting.status.phase)
        assertEquals("순정 내비 화면 반환 확인 필요", waiting.status.label)
        assertEquals(true, waiting.native)
        assertEquals(true, waiting.needsAction)
        assertEquals(waiting, presentation(close = true, owned = true, feed = true))
        assertEquals(Phase.UNKNOWN, presentation(available = false, close = true).status.phase)
        assertEquals(Phase.BUSY, presentation(owned = true).status.phase)
        assertEquals(Phase.BUSY, presentation(route = true).status.phase)
        assertEquals(Phase.WAITING, presentation(check = true).status.phase)
        assertEquals(Phase.OFF, presentation().status.phase)
        assertEquals(Phase.BLOCKED, presentation(feed = true).status.phase)
        assertEquals(Phase.WAITING, presentation(feed = true, permission = true, listener = true).status.phase)
        assertEquals(Phase.BUSY, presentation(feed = true, permission = true, listener = true,
            instruction = true, ready = true).status.phase)
        assertEquals(Phase.ACTIVE, presentation(feed = true, permission = true, listener = true,
            instruction = true, ready = true, written = true).status.phase)

        val input = NexusCurrentIssues.Input(
            sync = NexusCurrentIssues.Endpoint(false, null), agent = NexusCurrentIssues.Endpoint(false, null),
            exchangeFailed = false, audioTransferFailed = false,
            archive = NexusCurrentIssues.Archive(false, 0, 0, 0),
            outbox = NexusCurrentIssues.Outbox(false, 0, false, false, 0),
            migrationPreviewFailed = false, migrationFailed = 0, linked = true, readback = "READY",
            clockSent = null, audioActive = false, audioDropped = 0, mediaCurrent = false, mediaDropped = 0,
            navigationClosePending = true, mediaInterrupted = false, mediaError = false, hudError = false,
            recordError = false, chatError = false
        )
        val release = NexusCurrentIssues.evaluate(input).single()
        assertEquals("navigation.NATIVE_NAV_CLOSE_UNCONFIRMED", release.id)
        assertEquals(NexusKind.ACTION_REQUIRED, release.kind)
        assertEquals(waiting.status.label, release.label)
        assertEquals(emptyList<NexusIssue>(), NexusCurrentIssues.evaluate(input.copy(navigationClosePending = false)))
    }

    @Test fun unavailableServiceCannotClaimAiReadiness() {
        for (legacy in listOf(false, true))
            for (configured in listOf(false, true))
                for (recent in listOf(false, true))
                    assertEquals(Phase.UNKNOWN, SystemStatusPolicy.selectedAi(false, legacy, configured, recent).phase)
    }

    @Test fun directModelConfigurationIsNotResponseEvidence() {
        for (recent in listOf(false, true)) {
            assertEquals(SystemStatusPolicy.Status(Phase.READY, "설정됨 · 응답 미확인"),
                SystemStatusPolicy.selectedAi(true, false, true, recent))
            assertEquals(Phase.BLOCKED, SystemStatusPolicy.selectedAi(true, false, false, recent).phase)
        }
    }

    @Test fun archiveRowReportsWhatHappenedToTheFiles() {
        assertEquals(SystemStatusPolicy.Status(Phase.READY, "정상"), SystemStatusPolicy.archive(ConversationRecovery()))
        assertEquals(Phase.ERROR, SystemStatusPolicy.archive(ConversationRecovery(keyUnavailable = true)).phase)
        assertEquals(SystemStatusPolicy.Status(Phase.BLOCKED, "손상 2개 격리"),
            SystemStatusPolicy.archive(ConversationRecovery(quarantined = listOf("a", "b"))))
        assertEquals(SystemStatusPolicy.Status(Phase.WAITING, "이전 저장본 1개 복구"),
            SystemStatusPolicy.archive(ConversationRecovery(recovered = listOf("a"))))
        assertEquals(SystemStatusPolicy.Status(Phase.WAITING, "읽기 재시도 3개"),
            SystemStatusPolicy.archive(ConversationRecovery(unreadable = listOf("a", "b", "c"))))
    }

    @Test fun legacyReceiverRetainsObservedReadiness() {
        assertEquals(Phase.OFF, SystemStatusPolicy.selectedAi(true, true, false, true).phase)
        assertEquals(Phase.WAITING, SystemStatusPolicy.selectedAi(true, true, true, false).phase)
        assertEquals(Phase.READY, SystemStatusPolicy.selectedAi(true, true, true, true).phase)
    }

    @Test fun outboxRowReportsWhatHappenedToTheQueueFile() {
        assertEquals(SystemStatusPolicy.Status(Phase.READY, "정상"), SystemStatusPolicy.outbox(RelayOutboxRecovery()))
        assertEquals(Phase.ERROR, SystemStatusPolicy.outbox(RelayOutboxRecovery(keyUnavailable = true)).phase)
        assertEquals(SystemStatusPolicy.Status(Phase.BLOCKED, "손상 1개 격리"),
            SystemStatusPolicy.outbox(RelayOutboxRecovery(quarantined = listOf("agent-outbox.1.damaged"))))
        assertEquals(SystemStatusPolicy.Status(Phase.WAITING, "이전 저장본 복구"),
            SystemStatusPolicy.outbox(RelayOutboxRecovery(recovered = true)))
        assertEquals(SystemStatusPolicy.Status(Phase.WAITING, "읽기 재시도"),
            SystemStatusPolicy.outbox(RelayOutboxRecovery(unreadable = true)))
        assertEquals(SystemStatusPolicy.Status(Phase.WAITING, "읽지 못한 작업 3건 보관"),
            SystemStatusPolicy.outbox(RelayOutboxRecovery(skippedRows = 3)))
    }
    @Test fun sharedAiLiveStatusUsesObservedRequestsNotReadinessOrSpeechPlayback() {
        val unknown = SystemStatusPolicy.aiQuestion(false, true, true, true)
        assertEquals(Phase.UNKNOWN, unknown.phase)
        assertEquals(emptyList<SystemStatusPolicy.Status>(), SystemStatusPolicy.aiActivities(false, unknown, 2, 3, 4, true))
        val idle = SystemStatusPolicy.aiQuestion(true, null, false, false)
        assertEquals(Phase.OFF, idle.phase)
        assertEquals(emptyList<SystemStatusPolicy.Status>(), SystemStatusPolicy.aiActivities(true, idle, 0, 0, 0, false))
        assertEquals("안경 AI 응답 처리 중", SystemStatusPolicy.aiQuestion(true, true, false, false).label)
        assertEquals("안경 AI 응답 처리 중", SystemStatusPolicy.aiQuestion(true, null, false, true).label)
        assertEquals("휴대폰 AI 요청 처리 중", SystemStatusPolicy.aiQuestion(true, false, false, false).label)
        assertEquals("휴대폰 AI 요청 처리 중", SystemStatusPolicy.aiQuestion(true, null, true, false).label)
        val both = SystemStatusPolicy.aiQuestion(true, true, true, false)
        assertEquals("휴대폰·안경 AI 처리 중", both.label)
        val live = SystemStatusPolicy.aiActivities(true, both, 2, 1, 3, true)
        assertEquals(listOf(Phase.WAITING, Phase.ACTIVE, Phase.BUSY, Phase.BUSY), live.map { it.phase })
        assertEquals(listOf("승인 대기 2건", "AI 도구 실행 1건", both.label, "PC 작업 처리 중"), live.map { it.label })
        assertEquals(listOf("AI 업무 대기·재확인 3건"), SystemStatusPolicy.aiActivities(true, idle, 0, 0, 3, false).map { it.label })
        assertEquals(listOf("AI 도구 실행 1건"), SystemStatusPolicy.aiActivities(true, idle, 0, 1, 0, false).map { it.label })
    }

}
