// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeStatusQuestionTest {
    @Test fun politePendingCountDecisionBriefParses() {
        // Exact polite counterpart of the existing informal 승인대기몇건이야:
        // sibling decision-inbox entries already pair 알려줘/알려주세요 and
        // 확인해줘/확인해주세요, and the firmware question above pairs
        // 몇이야/몇이에요, but the pending-count question had no polite form
        // (ko-KR decisionBrief returned false on main). Mutation forms and
        // 결정대기 몇건이에요 (which has no informal base entry) stay rejected.
        assertTrue(NativeStatusQuestion.decisionBrief("승인대기 몇건이에요"))
        assertEquals(NativeStatusQuestion.Kind.WORK,
            NativeStatusQuestion.parseExplicit("승인대기 몇건이에요"))
        assertEquals(NativeStatusQuestion.Kind.WORK,
            NativeStatusQuestion.parseExplicit("승인대기몇건이야"))
        assertFalse(NativeStatusQuestion.decisionBrief("승인해줘"))
        assertFalse(NativeStatusQuestion.decisionBrief("승인대기 몇건으로 설정해줘"))
        assertFalse(NativeStatusQuestion.decisionBrief("결정대기 몇건이에요"))
    }

    @Test fun politePendingCountIngayoParses() {
        // Exact polite counterpart of the existing 승인대기몇건이에요 ending:
        // the firmware pattern in the same file already accepts 몇인가요
        // beside 몇이에요 (merged #1025), and the phone-battery pattern
        // accepts 얼마인가요/몇퍼센트인가요, but the decision-inbox
        // pending-count question returned null for 몇건인가요. Controls
        // stay, and 결정대기 몇건인가요 (no informal base entry), compound
        // and mutation forms stay rejected.
        assertTrue(NativeStatusQuestion.decisionBrief("승인대기 몇건이야"))
        assertTrue(NativeStatusQuestion.decisionBrief("승인대기 몇건이에요"))
        assertTrue(NativeStatusQuestion.decisionBrief("승인대기 몇건인가요"))
        assertEquals(NativeStatusQuestion.Kind.WORK,
            NativeStatusQuestion.parseExplicit("승인대기 몇건인가요"))
        assertEquals(NativeStatusQuestion.Kind.WORK,
            NativeStatusQuestion.parseExplicit("승인대기몇건인가요?"))
        assertEquals(NativeStatusQuestion.Kind.WORK,
            NativeStatusQuestion.parseExplicit("이디스 승인대기 몇건인가요"))
        assertFalse(NativeStatusQuestion.decisionBrief("결정대기 몇건인가요"))
        assertFalse(NativeStatusQuestion.decisionBrief("승인대기 몇건인가요 그리고 알려줘"))
        assertFalse(NativeStatusQuestion.decisionBrief("승인대기 몇건인가요로 설정해줘"))
        assertNull(NativeStatusQuestion.parseExplicit("결정대기 몇건인가요"))
        assertNull(NativeStatusQuestion.parseExplicit("승인대기 몇건인가요로 설정해줘"))
    }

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

    @Test fun politeRemainingPhoneBatteryAndChargeParse() {
        // Exact polite counterparts of the existing informal remaining and
        // charging endings (얼마남았어/얼마나남았어/몇퍼센트 남았어/충전
        // 중이야/충전되고있어): the phone-battery pattern already accepts
        // 얼마예요 polite amount questions, so the same remaining-charge and
        // charging questions must not fail only for the -어요 polite ending.
        // The explicit phone subject stays required; unqualified battery
        // questions remain glasses queries in LocalDeviceQuery.
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 배터리 얼마남았어"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 배터리 얼마남았어요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 배터리 얼마나 남았어요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 배터리 몇퍼센트 남았어요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 배터리 얼마남았어요?"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 충전 중이야"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 충전 중이에요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 충전되고있어요"))
        // No phone subject, mutation and compound forms stay rejected.
        assertNull(NativeStatusQuestion.parseExplicit("배터리 얼마남았어요"))
        assertNull(NativeStatusQuestion.parseExplicit("휴대폰 충전해줘"))
        assertNull(NativeStatusQuestion.parseExplicit("휴대폰 충전해주세요"))
        assertNull(NativeStatusQuestion.parseExplicit("휴대폰 배터리 얼마남았어요 그리고 충전해줘"))
    }

    @Test fun politePhoneBatteryEchoParses() {
        // Exact polite counterparts already accepted for the glasses battery
        // in LocalDeviceQuery.batteryRead: 얼마에요/얼마인가요 alongside
        // 얼마야/얼마예요, and 에요 in the 몇(퍼센트|프로|%) group. The phone
        // pattern accepted only 얼마예요 and no 에요 there, so the same polite
        // phone-battery questions returned null. The explicit phone subject
        // stays required; subject-less forms remain glasses queries.
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 배터리 얼마에요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 배터리 얼마인가요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 배터리 몇퍼센트에요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("핸드폰 배터리 몇프로에요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("스마트폰 배터리 몇%에요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 배터리 얼마에요?"))
        assertNull(NativeStatusQuestion.parseExplicit("배터리 얼마에요"))
        assertNull(NativeStatusQuestion.parseExplicit("배터리 얼마인가요"))
        assertNull(NativeStatusQuestion.parseExplicit("배터리 몇퍼센트에요"))
        assertNull(NativeStatusQuestion.parseExplicit("휴대폰 배터리 얼마에요 설정해줘"))
    }

    @Test fun politePhoneBatteryIngayoParses() {
        // Exact polite counterpart of the existing informal 몇퍼센트야 ending:
        // the same phone-battery pattern already accepts 얼마인가요 beside
        // 얼마야/얼마예요/얼마에요 and 충전 중인가요 beside 중이야/중이에요, and
        // the 몇(퍼센트|프로|%) group already accepts 야/예요/에요, but the
        // 인가요 echo returned null. The explicit phone subject stays
        // required; subject-less forms remain glasses queries.
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 배터리 몇퍼센트인가요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("핸드폰 배터리 몇프로인가요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("스마트폰 배터리 몇%인가요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 배터리 몇퍼센트인가요?"))
        assertNull(NativeStatusQuestion.parseExplicit("배터리 몇퍼센트인가요"))
        assertNull(NativeStatusQuestion.parseExplicit("휴대폰 배터리 몇퍼센트인가요 설정해줘"))
        assertNull(NativeStatusQuestion.parseExplicit("휴대폰 배터리 몇퍼센트인가요 그리고 충전해줘"))
    }

    @Test fun politePhoneBatteryRemainingNayoParses() {
        // Exact polite counterpart of the existing informal/polite remaining
        // endings: the same phone-battery pattern already accepts
        // 얼마남았어/얼마남았어요 and 얼마나남았어/얼마나남았어요, and the
        // 몇(퍼센트|프로|%) group in the same regex already accepts
        // 남았나요, but the 얼마/얼마나 stems returned null for 남았나요.
        // The explicit phone subject stays required; subject-less forms
        // remain glasses queries.
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 배터리 얼마남았나요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 배터리 얼마나남았나요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("핸드폰 배터리 얼마나 남았나요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 배터리 얼마남았나요?"))
        assertNull(NativeStatusQuestion.parseExplicit("배터리 얼마남았나요"))
        assertNull(NativeStatusQuestion.parseExplicit("휴대폰 배터리 얼마남았나요 설정해줘"))
        assertNull(NativeStatusQuestion.parseExplicit("휴대폰 배터리 얼마나남았나요 그리고 충전해줘"))
    }

    @Test fun politePhoneChargingNayoParses() {
        // Exact polite counterpart of the existing charging endings: the
        // same phone-battery pattern already accepts 되고있어/되고있어요
        // and, in the same regex, the 남았어/남았어요/남았나요 and
        // 중이야/중이에요/중인가요 triples, but 되고있나요 returned null.
        // The explicit phone subject stays required; subject-less forms
        // and the glasses subject remain null.
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 충전되고있나요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("핸드폰 충전 되고있나요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_BATTERY,
            NativeStatusQuestion.parseExplicit("휴대폰 충전되고있나요?"))
        assertNull(NativeStatusQuestion.parseExplicit("충전되고있나요"))
        assertNull(NativeStatusQuestion.parseExplicit("안경 충전되고있나요"))
        assertNull(NativeStatusQuestion.parseExplicit("휴대폰 충전되고있나요 그리고 충전해줘"))
        assertNull(NativeStatusQuestion.parseExplicit("휴대폰 배터리 충전되고있나요"))
    }

    @Test fun politeQuestionEndingsParse() {
        // Exact polite counterparts of the informal question endings the firmware,
        // navigation and phone-status patterns already accept (몇버전이야/뭐야/어때/돼/됐어).
        // The phone-battery pattern in the same file already accepts 얼마예요 forms.
        assertEquals(NativeStatusQuestion.Kind.FIRMWARE,
            NativeStatusQuestion.parseExplicit("안경 펌웨어 몇버전이에요"))
        assertEquals(NativeStatusQuestion.Kind.FIRMWARE,
            NativeStatusQuestion.parseExplicit("펌웨어 몇이에요"))
        assertEquals(NativeStatusQuestion.Kind.FIRMWARE,
            NativeStatusQuestion.parseExplicit("펌웨어 뭐예요"))
        assertEquals(NativeStatusQuestion.Kind.FIRMWARE,
            NativeStatusQuestion.parseExplicit("펌웨어 무엇이에요"))
        assertEquals(NativeStatusQuestion.Kind.FIRMWARE,
            NativeStatusQuestion.parseExplicit("지금 펌웨어 버전 어떻게돼요"))
        assertEquals(NativeStatusQuestion.Kind.FIRMWARE,
            NativeStatusQuestion.parseExplicit("펌웨어 어떤버전인데요"))
        assertEquals(NativeStatusQuestion.Kind.NAVIGATION,
            NativeStatusQuestion.parseExplicit("순정 내비게이션 연동 상태 어때요"))
        assertEquals(NativeStatusQuestion.Kind.NAVIGATION,
            NativeStatusQuestion.parseExplicit("내비게이션 연동 상태 돼요"))
        assertEquals(NativeStatusQuestion.Kind.NAVIGATION,
            NativeStatusQuestion.parseExplicit("내비게이션 연결 상태 됐어요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_STATUS,
            NativeStatusQuestion.parseExplicit("휴대폰 상태 어때요"))
        assertEquals(NativeStatusQuestion.Kind.PHONE_STATUS,
            NativeStatusQuestion.parseExplicit("휴대폰 상태 어떻게돼요"))
        // Mutation and compound forms stay rejected; these are read-only questions.
        assertNull(NativeStatusQuestion.parseExplicit("펌웨어 업데이트해주세요"))
        assertNull(NativeStatusQuestion.parseExplicit("내비게이션 연동 상태 삭제해주세요"))
        assertNull(NativeStatusQuestion.parseExplicit("휴대폰 상태 어때요 그리고 충전해줘"))
    }

    @Test fun politeFirmwareIngayoParses() {
        // Exact polite counterparts of the existing 몇버전이에요/몇이에요
        // endings: the phone-battery pattern in the same file already
        // accepts 얼마인가요/몇퍼센트인가요/중인가요, but the firmware
        // pattern returned null for 몇버전인가요/몇인가요. The firmware
        // stem stays required; 뭐인가요/무엇인가요 have no such precedent
        // in this pattern and deliberately stay null.
        assertEquals(NativeStatusQuestion.Kind.FIRMWARE,
            NativeStatusQuestion.parseExplicit("펌웨어 몇버전인가요"))
        assertEquals(NativeStatusQuestion.Kind.FIRMWARE,
            NativeStatusQuestion.parseExplicit("안경 펌웨어 몇버전인가요"))
        assertEquals(NativeStatusQuestion.Kind.FIRMWARE,
            NativeStatusQuestion.parseExplicit("펌웨어 몇인가요"))
        assertEquals(NativeStatusQuestion.Kind.FIRMWARE,
            NativeStatusQuestion.parseExplicit("안경 펌웨어 몇인가요?"))
        assertNull(NativeStatusQuestion.parseExplicit("몇버전인가요"))
        assertNull(NativeStatusQuestion.parseExplicit("펌웨어 뭐인가요"))
        assertNull(NativeStatusQuestion.parseExplicit("펌웨어 무엇인가요"))
        assertNull(NativeStatusQuestion.parseExplicit("펌웨어 몇버전인가요 알려줘"))
        assertNull(NativeStatusQuestion.parseExplicit("펌웨어 몇버전인가요로 설정해줘"))
    }

    @Test fun politeNavigationFailureParses() {
        // Exact polite counterpart of the existing informal 왜안돼 ending:
        // the navigation pattern in the same file already pairs 돼/돼요, but
        // the failure pattern accepted only 왜안돼, so the polite question
        // returned null. The navigation subject stays required, and the
        // context-bound 왜안되는거예요 form belongs to PhoneNavigationTurn,
        // not to this explicit read-only pattern.
        assertEquals(NativeStatusQuestion.Kind.NAVIGATION,
            NativeStatusQuestion.parseExplicit("내비게이션 왜안돼"))
        assertEquals(NativeStatusQuestion.Kind.NAVIGATION,
            NativeStatusQuestion.parseExplicit("내비게이션 왜안돼요"))
        assertEquals(NativeStatusQuestion.Kind.NAVIGATION,
            NativeStatusQuestion.parseExplicit("네비 왜안돼요"))
        assertEquals(NativeStatusQuestion.Kind.NAVIGATION,
            NativeStatusQuestion.parseExplicit("길안내 왜안돼요"))
        assertEquals(NativeStatusQuestion.Kind.NAVIGATION,
            NativeStatusQuestion.parseExplicit("안경 내비게이션 왜 안돼요?"))
        assertNull(NativeStatusQuestion.parseExplicit("왜안돼요"))
        assertNull(NativeStatusQuestion.parseExplicit("내비게이션 왜안돼요 그리고 다시해줘"))
        assertNull(NativeStatusQuestion.parseExplicit("내비게이션 왜안되는거예요"))
    }

    @Test fun existingHaeJwoFormsStillParse() {
        assertEquals(NativeStatusQuestion.Kind.SELF_STATUS,
            NativeStatusQuestion.parseExplicit("이디스 상태 알려줘"))
        assertEquals(NativeStatusQuestion.Kind.WORK,
            NativeStatusQuestion.parseExplicit("현재 AI 작업 상태 알려줘"))
        assertEquals(NativeStatusQuestion.Kind.FIRMWARE,
            NativeStatusQuestion.parseExplicit("지금 우리 펌웨어 버전 알려줘"))
    }

    @Test fun politeHaeboseyoStatusParses() {
        // Exact polite counterparts of the informal 해봐 endings the firmware,
        // navigation and navigation-failure patterns already accept alongside
        // 해줘/해주세요 pairs, but the 해보세요 forms returned null.
        assertEquals(NativeStatusQuestion.Kind.FIRMWARE,
            NativeStatusQuestion.parseExplicit("안경 펌웨어 확인해보세요"))
        assertEquals(NativeStatusQuestion.Kind.NAVIGATION,
            NativeStatusQuestion.parseExplicit("내비게이션 연동 상태 파악해보세요"))
        assertEquals(NativeStatusQuestion.Kind.NAVIGATION,
            NativeStatusQuestion.parseExplicit("내비게이션 연동 상태 확인해보세요"))
        assertEquals(NativeStatusQuestion.Kind.NAVIGATION,
            NativeStatusQuestion.parseExplicit("내비게이션 왜안되는지 확인해보세요"))
        assertEquals(NativeStatusQuestion.Kind.NAVIGATION,
            NativeStatusQuestion.parseExplicit("내비게이션 실패이유 확인해보세요"))
        // The navigation subject stays required, and compound forms stay rejected.
        assertNull(NativeStatusQuestion.parseExplicit("왜안되는지 확인해보세요"))
        assertNull(NativeStatusQuestion.parseExplicit("실패이유 확인해보세요"))
        assertNull(NativeStatusQuestion.parseExplicit("내비게이션 왜안되는지 확인해보세요 그리고 다시해줘"))
        assertNull(NativeStatusQuestion.parseExplicit("안경 펌웨어 확인해보세요 그리고 업데이트해줘"))
    }

    @Test fun politeSelfStatusPaakHaeboseyoParses() {
        // Exact polite counterparts of the informal 파악해봐 endings in the
        // SELF_STATUS set: sibling entries already pair 알려줘/알려주세요 and
        // 확인해줘/확인해주세요 (this set has no 파악해줘 stem), so only the
        // 해보세요 counterparts of the existing 파악해봐 forms are added.
        assertEquals(NativeStatusQuestion.Kind.SELF_STATUS,
            NativeStatusQuestion.parseExplicit("현재네상태를파악해봐"))
        assertEquals(NativeStatusQuestion.Kind.SELF_STATUS,
            NativeStatusQuestion.parseExplicit("네상태를파악해봐"))
        assertEquals(NativeStatusQuestion.Kind.SELF_STATUS,
            NativeStatusQuestion.parseExplicit("현재네상태를파악해보세요"))
        assertEquals(NativeStatusQuestion.Kind.SELF_STATUS,
            NativeStatusQuestion.parseExplicit("네상태를파악해보세요"))
        // Subject-less and compound forms stay rejected.
        assertNull(NativeStatusQuestion.parseExplicit("상태를파악해보세요"))
        assertNull(NativeStatusQuestion.parseExplicit("파악해보세요"))
        assertNull(NativeStatusQuestion.parseExplicit("네상태를파악해보세요그리고삭제해줘"))
        assertNull(NativeStatusQuestion.parseExplicit("현재네상태를파악해보세요그리고업데이트해줘"))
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
