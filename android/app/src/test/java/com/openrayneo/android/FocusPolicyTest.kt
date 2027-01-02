// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FocusPolicyTest {
    @Test fun attachedEndingsStillParse() {
        assertEquals(FocusPolicy.Command.FOCUS_ON,
            FocusPolicy.parseExplicit("안경 집중모드 켜줘"))
        assertEquals(FocusPolicy.Command.FOCUS_ON,
            FocusPolicy.parseExplicit("안경 방해금지모드 시작해줘"))
        assertEquals(FocusPolicy.Command.FOCUS_OFF,
            FocusPolicy.parseExplicit("안경 집중모드 꺼줘"))
        assertEquals(FocusPolicy.Command.FOCUS_OFF,
            FocusPolicy.parseExplicit("안경 방해금지모드 종료해줘"))
        assertEquals(FocusPolicy.Command.NOTIFICATIONS_ON,
            FocusPolicy.parseExplicit("안경 알림전송 켜줘"))
        assertEquals(FocusPolicy.Command.NOTIFICATIONS_ON,
            FocusPolicy.parseExplicit("안경 알림전송 활성화해줘"))
        assertEquals(FocusPolicy.Command.NOTIFICATIONS_OFF,
            FocusPolicy.parseExplicit("안경 알림 꺼줘"))
        assertEquals(FocusPolicy.Command.NOTIFICATIONS_OFF,
            FocusPolicy.parseExplicit("안경 알림전송 비활성화해줘"))
        assertEquals(FocusPolicy.Command.NOTIFICATIONS_OFF,
            FocusPolicy.parseExplicit("안경 알림전송 중지해줘"))
        assertEquals(FocusPolicy.Command.FOCUS_READ,
            FocusPolicy.parseExplicit("안경 집중모드 상태 알려줘"))
        assertEquals(FocusPolicy.Command.NOTIFICATIONS_READ,
            FocusPolicy.parseExplicit("안경 알림전송 상태 알려줘"))
    }

    @Test fun politeEndingsParse() {
        assertEquals(FocusPolicy.Command.FOCUS_ON,
            FocusPolicy.parseExplicit("안경 집중모드 켜주세요"))
        assertEquals(FocusPolicy.Command.FOCUS_ON,
            FocusPolicy.parseExplicit("안경 집중모드 시작해주세요"))
        assertEquals(FocusPolicy.Command.FOCUS_ON,
            FocusPolicy.parseExplicit("안경 방해금지모드 켜주세요"))
        assertEquals(FocusPolicy.Command.FOCUS_ON,
            FocusPolicy.parseExplicit("레이네오 방해금지모드 시작해주세요"))
        assertEquals(FocusPolicy.Command.FOCUS_OFF,
            FocusPolicy.parseExplicit("안경 집중모드 꺼주세요"))
        assertEquals(FocusPolicy.Command.FOCUS_OFF,
            FocusPolicy.parseExplicit("안경 방해금지모드 종료해주세요"))
        assertEquals(FocusPolicy.Command.NOTIFICATIONS_ON,
            FocusPolicy.parseExplicit("안경 알림 켜주세요"))
        assertEquals(FocusPolicy.Command.NOTIFICATIONS_ON,
            FocusPolicy.parseExplicit("안경 알림전송 활성화해주세요"))
        assertEquals(FocusPolicy.Command.NOTIFICATIONS_ON,
            FocusPolicy.parseExplicit("안경 알림전송 시작해주세요"))
        assertEquals(FocusPolicy.Command.NOTIFICATIONS_OFF,
            FocusPolicy.parseExplicit("안경 알림전송 꺼주세요"))
        assertEquals(FocusPolicy.Command.NOTIFICATIONS_OFF,
            FocusPolicy.parseExplicit("안경 알림전송 비활성화해주세요"))
        assertEquals(FocusPolicy.Command.NOTIFICATIONS_OFF,
            FocusPolicy.parseExplicit("안경 알림전송 중지해주세요"))
        assertEquals(FocusPolicy.Command.FOCUS_READ,
            FocusPolicy.parseExplicit("안경 집중모드 상태 알려주세요"))
        assertEquals(FocusPolicy.Command.FOCUS_READ,
            FocusPolicy.parseExplicit("안경 방해금지모드 상태 알려주세요"))
        assertEquals(FocusPolicy.Command.NOTIFICATIONS_READ,
            FocusPolicy.parseExplicit("안경 알림 상태 알려주세요"))
        assertEquals(FocusPolicy.Command.NOTIFICATIONS_READ,
            FocusPolicy.parseExplicit("안경 알림전송 상태 알려주세요"))
    }

    @Test fun spacedPoliteEndingsParse() {
        assertEquals(FocusPolicy.Command.FOCUS_ON,
            FocusPolicy.parseExplicit("안경 집중모드 켜 주세요"))
        assertEquals(FocusPolicy.Command.FOCUS_ON,
            FocusPolicy.parseExplicit("안경 집중모드 시작 해 주세요"))
        assertEquals(FocusPolicy.Command.FOCUS_READ,
            FocusPolicy.parseExplicit("안경 집중모드 상태 알려 주세요"))
    }

    @Test fun questionAndScopeGuardsUnchanged() {
        // Ambiguous questions may read state but must not change it.
        assertNull(FocusPolicy.parseExplicit("안경 집중모드 켜줘?"))
        assertNull(FocusPolicy.parseExplicit("안경 집중모드 켜주세요?"))
        assertEquals(FocusPolicy.Command.FOCUS_READ,
            FocusPolicy.parseExplicit("안경 집중모드 상태 알려주세요?"))
        // The glasses prefix is part of the explicit-command boundary.
        assertNull(FocusPolicy.parseExplicit("집중모드 켜줘"))
        assertNull(FocusPolicy.parseExplicit("집중모드 켜주세요"))
        assertNull(FocusPolicy.parseExplicit("안경 밝기 알려주세요"))
        assertNull(FocusPolicy.parseExplicit("안경 집중모드 켜주세요 그리고 메일 보내줘"))
        // Native, non-backfill only for the ambient parse path.
        assertNull(FocusPolicy.parse("안경 집중모드 켜주세요", ConversationSource.ALWAYS_ON, false))
        assertNull(FocusPolicy.parse("안경 집중모드 켜주세요", ConversationSource.NATIVE, true))
        assertEquals(FocusPolicy.Command.FOCUS_ON,
            FocusPolicy.parse("안경 집중모드 켜주세요", ConversationSource.NATIVE, false))
    }

    @Test fun vocativeFormsParse() {
        // Vocative after the device name addresses the same explicit
        // command (board handoff 2027-01-03 03:41 KST from Inti, whose
        // AlwaysOnVoicePolicy patch uses this device-prefix shape):
        // 안경아/레이네오야 and separator forms parse, while the explicit
        // device-prefix boundary, question-mutation, compound and
        // unrelated-subject guards stay rejected.
        assertEquals(FocusPolicy.Command.FOCUS_ON,
            FocusPolicy.parseExplicit("안경아 집중모드 켜줘"))
        assertEquals(FocusPolicy.Command.FOCUS_ON,
            FocusPolicy.parseExplicit("레이네오야 집중모드 켜줘"))
        assertEquals(FocusPolicy.Command.FOCUS_ON,
            FocusPolicy.parseExplicit("안경, 집중모드 켜줘"))
        assertEquals(FocusPolicy.Command.FOCUS_ON,
            FocusPolicy.parseExplicit("레이네오야, 집중모드 켜주세요"))
        assertEquals(FocusPolicy.Command.FOCUS_READ,
            FocusPolicy.parseExplicit("안경아 집중모드 상태 알려주세요"))
        assertNull(FocusPolicy.parseExplicit("집중모드 켜줘"))
        assertNull(FocusPolicy.parseExplicit("안경아"))
        assertNull(FocusPolicy.parseExplicit("안경아 집중모드 켜줘?"))
        assertNull(FocusPolicy.parseExplicit("안경아 밝기 알려주세요"))
        assertNull(FocusPolicy.parseExplicit("안경아 집중모드 켜줘 그리고 메일 보내줘"))
    }
}
