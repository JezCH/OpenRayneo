// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Test
import com.openrayneo.android.SystemStatusPolicy.Phase

class SystemStatusPresentationTest {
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

    @Test fun phoneBatteryReadbackPreservesUnknownAndValidZero() {
        val charge = NativeStatusQuestion.PhoneCharge.CHARGING
        assertEquals("휴대폰 배터리 25% · 충전 중", NativeStatusQuestion.phoneBatteryAnswer(50, 200, charge))
        assertEquals("휴대폰 배터리 0% · 충전 중 아님", NativeStatusQuestion.phoneBatteryAnswer(0, 100, NativeStatusQuestion.PhoneCharge.DISCHARGING))
        assertEquals("휴대폰 배터리 100% · 충전 완료", NativeStatusQuestion.phoneBatteryAnswer(100, 100, NativeStatusQuestion.PhoneCharge.FULL))
        assertEquals("휴대폰 배터리 잔량 미확인 · 충전 상태 미확인", NativeStatusQuestion.phoneBatteryAnswer(101, 100, NativeStatusQuestion.PhoneCharge.UNKNOWN))
        assertEquals("휴대폰 배터리 잔량 미확인 · 충전 중 아님", NativeStatusQuestion.phoneBatteryAnswer(-1, 0, NativeStatusQuestion.PhoneCharge.NOT_CHARGING))
        assertEquals("휴대폰 배터리 100% · 충전 중", NativeStatusQuestion.phoneBatteryAnswer(Int.MAX_VALUE, Int.MAX_VALUE, charge))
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
}
