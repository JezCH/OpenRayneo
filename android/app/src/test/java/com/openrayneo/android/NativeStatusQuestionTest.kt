// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NativeStatusQuestionTest {
    @Test fun politeSelfStatusAndWorkParse() {
        assertEquals(NativeStatusQuestion.Kind.SELF_STATUS,
            NativeStatusQuestion.parseExplicit("이디스 상태 알려주세요"))
        assertEquals(NativeStatusQuestion.Kind.SELF_STATUS,
            NativeStatusQuestion.parseExplicit("시스템 상태 확인해주세요"))
        assertEquals(NativeStatusQuestion.Kind.SELF_STATUS,
            NativeStatusQuestion.parseExplicit("자기진단해주세요"))
        assertEquals(NativeStatusQuestion.Kind.WORK,
            NativeStatusQuestion.parseExplicit("현재 AI 작업 상태 알려주세요"))
        assertEquals(NativeStatusQuestion.Kind.WORK,
            NativeStatusQuestion.parseExplicit("작업 현황 알려주세요"))
    }

    @Test fun politeWorkResultPcAndSharedParse() {
        assertEquals(NativeStatusQuestion.Kind.WORK_RESULT,
            NativeStatusQuestion.parseExplicit("최근 AI 작업 결과 알려주세요"))
        assertEquals(NativeStatusQuestion.Kind.PC_WORK,
            NativeStatusQuestion.parseExplicit("PC 작업 상태 확인해주세요"))
        assertEquals(NativeStatusQuestion.Kind.PC_DELEGATION_ANSWER,
            NativeStatusQuestion.parseExplicit("PC 위임 답변 읽어주세요"))
        assertEquals(NativeStatusQuestion.Kind.SHARED_ANSWER,
            NativeStatusQuestion.parseExplicit("마지막 공유 답변 보여주세요"))
        assertEquals(NativeStatusQuestion.Kind.SHARED_ANSWER,
            NativeStatusQuestion.parseExplicit("최근 공유 답변 알려주세요"))
    }

    @Test fun politeDevelopmentReportParses() {
        assertEquals(NativeStatusQuestion.Kind.DEVELOPMENT_REPORT,
            NativeStatusQuestion.parseExplicit("개발용 리포트 만들어주세요"))
        assertEquals(NativeStatusQuestion.Kind.DEVELOPMENT_REPORT,
            NativeStatusQuestion.parseExplicit("진단 보고서 만들어주세요"))
        assertEquals(NativeStatusQuestion.Kind.DEVELOPMENT_REPORT,
            NativeStatusQuestion.parseExplicit("개발 리포트 만들어주세요"))
        assertEquals(NativeStatusQuestion.Kind.DEVELOPMENT_REPORT,
            NativeStatusQuestion.parseExplicit("대화 포함 개발 리포트 만들어주세요"))
    }

    @Test fun politeFirmwareNavigationAndPhoneChargeParse() {
        assertEquals(NativeStatusQuestion.Kind.FIRMWARE,
            NativeStatusQuestion.parseExplicit("지금 우리 펌웨어 버전 알려주세요"))
        assertEquals(NativeStatusQuestion.Kind.NAVIGATION,
            NativeStatusQuestion.parseExplicit("순정 내비게이션 연동 상태 알려주세요"))
        assertEquals(NativeStatusQuestion.Kind.NAVIGATION,
            NativeStatusQuestion.parseExplicit("내비게이션 왜 안되는지 확인해주세요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 충전 상태 알려주세요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_STATUS,
            NativeStatusQuestion.parseExplicit("휴대폰 상태 보여주세요"))
    }

    @Test fun existingHaeJwoFormsStillParse() {
        assertEquals(NativeStatusQuestion.Kind.SELF_STATUS,
            NativeStatusQuestion.parseExplicit("이디스 상태 알려줘"))
        assertEquals(NativeStatusQuestion.Kind.WORK,
            NativeStatusQuestion.parseExplicit("현재 AI 작업 상태 알려줘"))
        assertEquals(NativeStatusQuestion.Kind.FIRMWARE,
            NativeStatusQuestion.parseExplicit("지금 우리 펌웨어 버전 알려줘"))
    }

    @Test fun mutationAndPassiveGuardsUnchanged() {
        assertNull(NativeStatusQuestion.parseExplicit("시스템 상태 삭제해주세요"))
        assertNull(NativeStatusQuestion.parseExplicit("펌웨어 업데이트해줘"))
        assertNull(NativeStatusQuestion.parseExplicit("작업 다시 실행해주세요"))
        assertNull(NativeStatusQuestion.parse("이디스 상태 알려주세요", ConversationSource.REALTIME, false))
        assertNull(NativeStatusQuestion.parse("이디스 상태 알려주세요", ConversationSource.NATIVE, true))
        assertEquals(NativeStatusQuestion.Kind.SELF_STATUS,
            NativeStatusQuestion.parse("이디스 상태 알려주세요", ConversationSource.NATIVE, false))
    }
}
