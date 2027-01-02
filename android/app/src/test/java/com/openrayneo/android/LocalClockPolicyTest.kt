// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalClockPolicyTest {
    private fun parse(text: String) = LocalClockPolicy.parseExplicit(text)

    @Test fun attachedFormsStillParse() {
        assertEquals(LocalClockPolicy.Command(LocalClockPolicy.Kind.TIMER_START, 300_000L, null),
            parse("안경 타이머 5분 시작해줘"))
        assertEquals(LocalClockPolicy.Command(LocalClockPolicy.Kind.TIMER_START, 300_000L, null),
            parse("안경 5분 타이머를 설정해줘"))
        assertEquals(LocalClockPolicy.Command(LocalClockPolicy.Kind.TIMER_START, 300_000L, null),
            parse("안경 타이머를 5분으로 맞춰줘"))
        assertEquals(LocalClockPolicy.Kind.TIMER_CANCEL,
            parse("안경 타이머를 취소해줘")?.kind)
        assertEquals(LocalClockPolicy.Kind.TIMER_READ,
            parse("안경 타이머 남은시간 알려줘?")?.kind)
        assertEquals(LocalClockPolicy.Kind.WATCH_START,
            parse("안경 스톱워치 시작해줘")?.kind)
        assertEquals(LocalClockPolicy.Kind.WATCH_STOP,
            parse("안경 스톱워치를 정지해줘")?.kind)
    }

    @Test fun politeTimerStartParses() {
        assertEquals(LocalClockPolicy.Command(LocalClockPolicy.Kind.TIMER_START, 300_000L, null),
            parse("안경 타이머 5분 시작해주세요"))
        assertEquals(LocalClockPolicy.Command(LocalClockPolicy.Kind.TIMER_START, 300_000L, null),
            parse("안경 타이머 5분 시작해 주세요"))
        assertEquals(LocalClockPolicy.Command(LocalClockPolicy.Kind.TIMER_START, 300_000L, null),
            parse("안경 5분 타이머를 설정해주세요"))
        assertEquals(LocalClockPolicy.Command(LocalClockPolicy.Kind.TIMER_START, 300_000L, null),
            parse("안경 타이머를 5분으로 맞춰주세요"))
        assertEquals(LocalClockPolicy.Command(LocalClockPolicy.Kind.TIMER_START, 300_000L, null),
            parse("안경 타이머 5분 시작해줘"))
        assertEquals(LocalClockPolicy.Command(LocalClockPolicy.Kind.TIMER_START, 3_600_000L, null),
            parse("안경 타이머 1시간 시작해주세요"))
        assertEquals(LocalClockPolicy.Command(LocalClockPolicy.Kind.TIMER_START, 60_000L, null),
            parse("안경 타이머 60초 시작해주세요"))
    }

    @Test fun politeCommandsParse() {
        assertEquals(LocalClockPolicy.Kind.TIMER_READ,
            parse("안경 타이머 남은시간 알려주세요")?.kind)
        assertEquals(LocalClockPolicy.Kind.TIMER_READ,
            parse("안경 타이머 남은시간 알려주세요?")?.kind)
        assertEquals(LocalClockPolicy.Kind.TIMER_CANCEL,
            parse("안경 타이머 취소해주세요")?.kind)
        assertEquals(LocalClockPolicy.Kind.TIMER_CANCEL,
            parse("안경 타이머를 중지해주세요")?.kind)
        assertEquals(LocalClockPolicy.Kind.TIMER_CANCEL,
            parse("안경 타이머 삭제해주세요")?.kind)
        assertEquals(LocalClockPolicy.Kind.TIMER_PAUSE,
            parse("안경 타이머 일시정지해주세요")?.kind)
        assertEquals(LocalClockPolicy.Kind.TIMER_RESUME,
            parse("안경 타이머 재개해주세요")?.kind)
        assertEquals(LocalClockPolicy.Kind.TIMER_RESUME,
            parse("안경 타이머 계속해주세요")?.kind)
        assertEquals(LocalClockPolicy.Kind.WATCH_START,
            parse("안경 스톱워치 시작해주세요")?.kind)
        assertEquals(LocalClockPolicy.Kind.WATCH_READ,
            parse("안경 스톱워치 시간 알려주세요")?.kind)
        assertEquals(LocalClockPolicy.Kind.WATCH_STOP,
            parse("안경 스톱워치 중지해주세요")?.kind)
        assertEquals(LocalClockPolicy.Kind.WATCH_STOP,
            parse("안경 스톱워치를 정지해주세요")?.kind)
        assertEquals(LocalClockPolicy.Kind.WATCH_RESET,
            parse("안경 스톱워치 초기화해주세요")?.kind)
    }

    @Test fun politeFocusTimerAndNameParse() {
        assertEquals(LocalClockPolicy.Command(LocalClockPolicy.Kind.TIMER_START,
            LocalClockPolicy.FOCUS_TIMER_MS, "집중"),
            parse("안경 집중 타이머 시작해주세요"))
        assertEquals(LocalClockPolicy.Command(LocalClockPolicy.Kind.TIMER_START,
            LocalClockPolicy.FOCUS_TIMER_MS, "집중"),
            parse("안경 포모도로 시작해주세요"))
        assertEquals(LocalClockPolicy.Command(LocalClockPolicy.Kind.TIMER_START, 300_000L, "공부"),
            parse("안경 타이머 5분 시작해주세요 이름은 공부"))
    }

    @Test fun politeTimerReadQuestionParses() {
        assertEquals(LocalClockPolicy.Kind.TIMER_READ,
            parse("안경 타이머 남은시간 얼마예요?")?.kind)
        assertEquals(LocalClockPolicy.Kind.TIMER_READ,
            parse("안경 타이머 남은시간 얼마예요")?.kind)
        assertEquals(LocalClockPolicy.Kind.TIMER_READ,
            parse("안경 타이머 남은시간 얼마야?")?.kind)
        // No informal question counterpart exists for the stopwatch read, so none is invented.
        assertNull(parse("안경 스톱워치 시간 얼마예요?"))
        assertNull(parse("타이머 남은시간 얼마예요?"))
        assertNull(parse("안경 타이머 남은시간 얼마예요? 그리고 스톱워치 시작해주세요"))
    }

    @Test fun politeTimerEchoParses() {
        // Exact polite counterparts already accepted in the same TIMER_READ
        // set family: 얼마예요 was added for politeTimerReadQuestionParses,
        // and LocalDeviceQuery battery/brightness reads accept the full
        // 얼마야|얼마예요|얼마에요|얼마인가요 quartet. Only the last two were
        // missing here, so these polite timer questions returned null.
        assertEquals(LocalClockPolicy.Kind.TIMER_READ,
            parse("안경 타이머 남은시간 얼마에요?")?.kind)
        assertEquals(LocalClockPolicy.Kind.TIMER_READ,
            parse("안경 타이머 남은시간 얼마인가요")?.kind)
        assertEquals(LocalClockPolicy.Kind.TIMER_READ,
            parse("레이네오 타이머 남은시간 얼마에요")?.kind)
        // The device subject stays required, and no stopwatch-read question
        // form is invented because its informal counterpart does not exist.
        assertNull(parse("타이머 남은시간 얼마에요?"))
        assertNull(parse("안경 스톱워치 시간 얼마에요?"))
        assertNull(parse("안경 스톱워치 시간 얼마인가요?"))
        assertNull(parse("안경 타이머 남은시간 얼마에요? 그리고 스톱워치 시작해주세요"))
    }

    @Test fun guardsStayStrict() {
        // Questions can read, never mutate.
        assertNull(parse("안경 타이머 취소해주세요?"))
        assertNull(parse("안경 타이머 5분 시작해주세요?"))
        assertNull(parse("안경 스톱워치 초기화해주세요?"))
        // Ambient/backfilled native sessions never admit clock commands.
        assertNull(LocalClockPolicy.parse("안경 타이머 5분 시작해주세요",
            ConversationSource.REALTIME, false))
        assertNull(LocalClockPolicy.parse("안경 타이머 5분 시작해주세요",
            ConversationSource.ALWAYS_ON, false))
        assertNull(LocalClockPolicy.parse("안경 타이머 5분 시작해주세요",
            ConversationSource.NATIVE, true))
        // No device subject, no local clock command.
        assertNull(parse("타이머 5분 시작해주세요"))
        // Compound text is not a single clock command.
        assertNull(parse("안경 타이머 취소해주세요 그리고 스톱워치 시작해주세요"))
    }
}
