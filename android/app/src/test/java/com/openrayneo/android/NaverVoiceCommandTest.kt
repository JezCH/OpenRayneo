// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NaverVoiceCommandTest {
    @Test fun existingControlGrammarUnchanged() {
        val c = NaverVoiceCommand
        assertEquals(NaverVoiceCommand.Control.STOP_NATIVE, c.control("안경 길 안내 종료해 줘"))
        assertEquals(NaverVoiceCommand.Control.STOP_NATIVE, c.control("안경 내비게이션 종료!"))
        assertEquals(NaverVoiceCommand.Control.START_NATIVE, c.control("안경 길 안내 시작해 줘"))
        assertEquals(NaverVoiceCommand.Control.START_NATIVE, c.control("안경 내비 켜줘"))
        assertEquals(NaverVoiceCommand.Control.START_HUD, c.control("안경 알림 안내 재개해 줘"))
        assertEquals(NaverVoiceCommand.Control.STOP_HUD, c.control("안경 알림 안내 종료해 줘"))
        assertEquals(NaverVoiceCommand.Control.CANCEL_REQUEST, c.control("길찾기 취소해 줘"))
        assertEquals(NaverVoiceCommand.Control.STATUS, c.control("길 안내 상태 알려 줘?"))
        assertEquals(NaverVoiceCommand.Control.STOP_MAP_UNSUPPORTED, c.control("길 안내 종료해줘"))
    }

    @Test fun politeControlGrammar() {
        val c = NaverVoiceCommand
        val expected = mapOf(
            "안경 길 안내 종료해주세요" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 길 안내 종료해 주세요" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 길 안내 중지해주세요" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 내비게이션 종료해주세요" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 안내 꺼주세요" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 내비 꺼주세요" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 네비 꺼주세요" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 내비게이션 꺼주세요" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 네비게이션 꺼주세요" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 길 안내 시작해주세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 길 안내 재개해주세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 내비게이션 재개해주세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 내비 시작해주세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 네비 시작해주세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 내비를 켜주세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 네비를 켜주세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 내비 켜주세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 네비 켜주세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 내비게이션 켜주세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 네비게이션 켜주세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 내비게이션 시작해주세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 네비게이션 시작해주세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 알림 hud 종료해주세요" to NaverVoiceCommand.Control.STOP_HUD,
            "안경 알림 안내 종료해주세요" to NaverVoiceCommand.Control.STOP_HUD,
            "안경 알림 hud 시작해주세요" to NaverVoiceCommand.Control.START_HUD,
            "안경 알림 안내 재개해주세요" to NaverVoiceCommand.Control.START_HUD,
            "길찾기 취소해주세요" to NaverVoiceCommand.Control.CANCEL_REQUEST,
            "길 안내 요청 취소해주세요" to NaverVoiceCommand.Control.CANCEL_REQUEST,
            "길 안내 상태 알려주세요" to NaverVoiceCommand.Control.STATUS,
            "내비게이션 상태 알려주세요" to NaverVoiceCommand.Control.STATUS,
            "내비게이션 연결 상태를 점검해주세요" to NaverVoiceCommand.Control.STATUS,
            "네비게이션 연결 상태를 점검해주세요" to NaverVoiceCommand.Control.STATUS,
            "순정 내비 연결 상태 확인해주세요" to NaverVoiceCommand.Control.STATUS,
            "순정 네비 연결 상태 확인해주세요" to NaverVoiceCommand.Control.STATUS,
            "순정 내비 상태 확인해주세요" to NaverVoiceCommand.Control.STATUS,
            "순정 네비 상태 확인해주세요" to NaverVoiceCommand.Control.STATUS,
            "내비 연결 확인해주세요" to NaverVoiceCommand.Control.STATUS,
            "네비 연결 확인해주세요" to NaverVoiceCommand.Control.STATUS,
            "길 안내 상태 확인해주세요" to NaverVoiceCommand.Control.STATUS,
            "길 안내 종료해주세요" to NaverVoiceCommand.Control.STOP_MAP_UNSUPPORTED,
            "길 안내 중지해주세요" to NaverVoiceCommand.Control.STOP_MAP_UNSUPPORTED,
            "내비게이션 종료해주세요" to NaverVoiceCommand.Control.STOP_MAP_UNSUPPORTED,
            "네이버지도 길 안내 종료해주세요" to NaverVoiceCommand.Control.STOP_MAP_UNSUPPORTED
        )
        expected.forEach { (question, control) ->
            assertEquals(question, control, c.control(question))
            assertNull(question, c.parse(question))
        }
    }

    @Test fun shortNaviStopMirrorsShortNaviStart() {
        val c = NaverVoiceCommand
        // START_NATIVE already accepts the short 내비/네비 시작 forms; the stop
        // side must accept the same spellings with 종료/중지.
        val expected = mapOf(
            "안경 내비 종료" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 내비 종료해줘" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 내비 종료해주세요" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 네비 종료" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 네비 종료해줘" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 네비 종료해주세요" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 내비 중지" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 내비 중지해줘" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 내비 중지해주세요" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 네비 중지" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 네비 중지해줘" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 네비 중지해주세요" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 네비게이션 종료" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 네비게이션 종료해줘" to NaverVoiceCommand.Control.STOP_NATIVE,
            "안경 네비게이션 종료해주세요" to NaverVoiceCommand.Control.STOP_NATIVE
        )
        expected.forEach { (question, control) ->
            assertEquals(question, control, c.control(question))
            assertNull(question, c.parse(question))
        }
    }

    @Test fun politeHaeboseyoControlGrammar() {
        val c = NaverVoiceCommand
        // Exact polite counterparts of the existing informal 해봐 endings:
        // every 해줘 form in these branches already has its 해주세요 pair,
        // but 켜봐/확인해봐 had no 켜보세요/확인해보세요 counterpart, so the
        // polite forms returned null. Controls stay, and guards stay null:
        // the 안경 subject is still required for the 켜보세요 forms and a
        // compound request is not a control.
        val expected = mapOf(
            "안경 내비를 켜봐" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 내비를 켜보세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 네비를 켜보세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 내비 켜보세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 네비 켜보세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 내비게이션을 켜보세요" to NaverVoiceCommand.Control.START_NATIVE,
            "안경 네비게이션을 켜보세요" to NaverVoiceCommand.Control.START_NATIVE,
            "내비 연결 확인해봐" to NaverVoiceCommand.Control.STATUS,
            "내비 연결 확인해보세요" to NaverVoiceCommand.Control.STATUS,
            "네비 연결 확인해보세요" to NaverVoiceCommand.Control.STATUS,
            "길 안내 상태 확인해봐" to NaverVoiceCommand.Control.STATUS,
            "길 안내 상태 확인해보세요" to NaverVoiceCommand.Control.STATUS
        )
        expected.forEach { (question, control) ->
            assertEquals(question, control, c.control(question))
            assertNull(question, c.parse(question))
        }
        assertNull(c.control("내비를 켜보세요"))
        assertNull(c.control("안경 내비를 켜보세요 그리고 기록 삭제"))
        assertNull(c.control("내비 연결 확인해보세요 그리고 기록 삭제"))
    }

    @Test fun nonControlGuardsStayNull() {
        val c = NaverVoiceCommand
        listOf(
            "안경 길 안내 종료하지 마",
            "안경 길 안내 종료해주세요라고 말했어",
            "길 안내 종료하는 법 알려주세요",
            "안경 내비 종료하지 마",
            "안경 밝기 올려주세요",
            "안경 길 안내 종료해주세요 그리고 기록 삭제",
            ""
        ).forEach { assertNull(it, c.control(it)) }
    }
    @Test fun politeTakeMeThereRouteParses() {
        val c = NaverVoiceCommand
        assertEquals("강남역", c.parse("강남역까지 데려다주세요")?.destination)
        assertEquals("강남역", c.parse("강남역까지 데려다줘")?.destination)
        assertEquals("집", c.parse("집까지 데려다주세요")?.destination)
        assertNull(c.parse("강남역까지 데려다주지 마세요"))
    }
}
