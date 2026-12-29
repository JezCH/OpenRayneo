// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AlwaysOnVoicePolicyTest {
    private fun parse(text: String) =
        AlwaysOnVoicePolicy.parse(text, ConversationSource.NATIVE, false)

    @Test fun attachedEndingsStillParse() {
        assertEquals(AlwaysOnVoicePolicy.Command.START, parse("안경 종일기록 시작해줘"))
        assertEquals(AlwaysOnVoicePolicy.Command.START, parse("안경 종일기록 켜줘"))
        assertEquals(AlwaysOnVoicePolicy.Command.START, parse("안경 하루기록 시작해줘"))
        assertEquals(AlwaysOnVoicePolicy.Command.START, parse("안경 일상기록 시작해줘"))
        assertEquals(AlwaysOnVoicePolicy.Command.STOP, parse("안경 종일기록 중지해줘"))
        assertEquals(AlwaysOnVoicePolicy.Command.STOP, parse("안경 종일기록 꺼줘"))
        assertEquals(AlwaysOnVoicePolicy.Command.STOP, parse("안경 종일기록 종료해줘"))
        assertEquals(AlwaysOnVoicePolicy.Command.STOP, parse("안경 일상기록 중지해줘"))
    }

    @Test fun politeEndingsParse() {
        assertEquals(AlwaysOnVoicePolicy.Command.START, parse("안경 종일기록 시작해주세요"))
        assertEquals(AlwaysOnVoicePolicy.Command.START, parse("안경 종일기록 켜주세요"))
        assertEquals(AlwaysOnVoicePolicy.Command.START, parse("안경 하루기록 시작해주세요"))
        assertEquals(AlwaysOnVoicePolicy.Command.START, parse("안경 일상기록 시작해주세요"))
        assertEquals(AlwaysOnVoicePolicy.Command.START, parse("레이네오 종일기록 시작해주세요"))
        assertEquals(AlwaysOnVoicePolicy.Command.STOP, parse("안경 종일기록 중지해주세요"))
        assertEquals(AlwaysOnVoicePolicy.Command.STOP, parse("안경 종일기록 꺼주세요"))
        assertEquals(AlwaysOnVoicePolicy.Command.STOP, parse("안경 종일기록 종료해주세요"))
        assertEquals(AlwaysOnVoicePolicy.Command.STOP, parse("안경 일상기록 중지해주세요"))
    }

    @Test fun spacedPoliteEndingsParse() {
        assertEquals(AlwaysOnVoicePolicy.Command.START, parse("안경 종일기록 시작 해 주세요"))
        assertEquals(AlwaysOnVoicePolicy.Command.START, parse("안경 종일기록 켜 주세요"))
        assertEquals(AlwaysOnVoicePolicy.Command.STOP, parse("안경 종일기록 중지 해 주세요"))
    }

    @Test fun scopeAndSourceGuardsUnchanged() {
        assertNull(parse("종일기록 시작해줘"))
        assertNull(parse("종일기록 시작해주세요"))
        assertNull(parse("안경 집중모드 시작해주세요"))
        assertNull(parse("안경 종일기록 시작해주세요 그리고 메일 보내줘"))
        assertNull(AlwaysOnVoicePolicy.parse("안경 종일기록 시작해주세요", ConversationSource.ALWAYS_ON, false))
        assertNull(AlwaysOnVoicePolicy.parse("안경 종일기록 시작해주세요", ConversationSource.REALTIME, false))
        assertNull(AlwaysOnVoicePolicy.parse("안경 종일기록 시작해주세요", ConversationSource.NATIVE, true))
    }
}
