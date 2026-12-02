// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Test
import com.openrayneo.android.SystemStatusPolicy.Phase

class SystemStatusPresentationTest {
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
