// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalDeviceQueryTest {
    @Test fun attachedEndingsStillParse() {
        assertEquals(LocalDeviceQuery.Kind.BATTERY,
            LocalDeviceQuery.parseExplicit("안경 배터리 잔량 알려주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 밝기 알려줘")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_UP,
            LocalDeviceQuery.parseExplicit("밝기를 올려줘")?.kind)
        assertEquals(LocalDeviceQuery.Command(LocalDeviceQuery.Kind.BRIGHTNESS_SET, 5),
            LocalDeviceQuery.parseExplicit("안경 밝기 5단계로 설정해줘"))
    }

    @Test fun politeReadEndingsParse() {
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 밝기 알려주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 밝기 확인해주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("화면 밝기 알려주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("밝기 알려주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.AUTO_BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 자동밝기 알려주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.AUTO_BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 자동밝기 확인해주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.LED_AUTO_BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 표시등 자동밝기 알려주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.DISPLAY_HEIGHT_READ,
            LocalDeviceQuery.parseExplicit("안경 화면높이 알려주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.DISPLAY_HEIGHT_READ,
            LocalDeviceQuery.parseExplicit("안경 화면높이 확인해주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.DISPLAY_DISTANCE_READ,
            LocalDeviceQuery.parseExplicit("안경 화면거리 알려주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.AUTO_LOCK_READ,
            LocalDeviceQuery.parseExplicit("안경 자동잠금시간 알려주세요")?.kind)
    }

    @Test fun politeMutationEndingsParse() {
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_UP,
            LocalDeviceQuery.parseExplicit("안경 밝기 올려주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_UP,
            LocalDeviceQuery.parseExplicit("안경 밝기 높여주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_UP,
            LocalDeviceQuery.parseExplicit("안경 밝기 한단계 올려주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_UP,
            LocalDeviceQuery.parseExplicit("안경 밝기 한단계 높여주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_DOWN,
            LocalDeviceQuery.parseExplicit("안경 밝기 내려주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_DOWN,
            LocalDeviceQuery.parseExplicit("안경 밝기 낮춰주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_DOWN,
            LocalDeviceQuery.parseExplicit("안경 밝기 한단계 내려주세요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_DOWN,
            LocalDeviceQuery.parseExplicit("안경 밝기 한단계 낮춰주세요")?.kind)
        assertEquals(LocalDeviceQuery.Command(LocalDeviceQuery.Kind.BRIGHTNESS_SET, 5),
            LocalDeviceQuery.parseExplicit("안경 밝기 5단계로 설정해주세요"))
        assertEquals(LocalDeviceQuery.Command(LocalDeviceQuery.Kind.BRIGHTNESS_SET, 5),
            LocalDeviceQuery.parseExplicit("안경 밝기 5단계로 맞춰주세요"))
        assertEquals(LocalDeviceQuery.Command(LocalDeviceQuery.Kind.BRIGHTNESS_SET, 5),
            LocalDeviceQuery.parseExplicit("안경 밝기 5단계로 바꿔주세요"))
        assertEquals(LocalDeviceQuery.Command(LocalDeviceQuery.Kind.DISPLAY_HEIGHT_SET, 3),
            LocalDeviceQuery.parseExplicit("안경 화면높이 3단계로 설정해주세요"))
        assertEquals(LocalDeviceQuery.Command(LocalDeviceQuery.Kind.DISPLAY_DISTANCE_SET, 2),
            LocalDeviceQuery.parseExplicit("안경 화면거리 2단계로 바꿔주세요"))
        assertEquals(LocalDeviceQuery.Command(LocalDeviceQuery.Kind.AUTO_LOCK_SET, 10),
            LocalDeviceQuery.parseExplicit("안경 자동잠금 10초로 설정해주세요"))
    }

    @Test fun politeQuestionReadEndingsParse() {
        // Exact polite counterparts of the existing informal question endings
        // (얼마야/몇단계야/몇초야/켜져있어). The battery read already accepts
        // 얼마예요, so the same polite question must not fail only by ending
        // on the brightness, display and lock read paths.
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 밝기 몇 단계예요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 밝기 얼마예요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("밝기 몇 단계예요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.DISPLAY_HEIGHT_READ,
            LocalDeviceQuery.parseExplicit("안경 화면높이 몇 단계예요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.DISPLAY_DISTANCE_READ,
            LocalDeviceQuery.parseExplicit("안경 화면거리 몇 단계예요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.AUTO_LOCK_READ,
            LocalDeviceQuery.parseExplicit("안경 자동잠금시간 몇 초예요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.AUTO_BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 자동밝기 켜져있어요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.LED_AUTO_BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 표시등 자동밝기 켜져있어요?")?.kind)
        // Guards stay: display height/distance still require the device
        // subject, a mutation question still cannot change a setting, and
        // a compound request is not a read.
        assertNull(LocalDeviceQuery.parseExplicit("화면높이 몇 단계예요?"))
        assertNull(LocalDeviceQuery.parseExplicit("안경 밝기 5단계로 설정해주세요?"))
        assertNull(LocalDeviceQuery.parseExplicit("안경 밝기 몇 단계예요 그리고 메일 보내줘"))
    }

    @Test fun politeEchoBrightnessQuestionParses() {
        // Exact polite counterparts of the existing informal 얼마야 ending
        // on the brightness read path: the battery read in the same file
        // already accepts 얼마에요 and 얼마인가요, but the brightness read
        // accepted only 얼마야/얼마예요, so these polite questions returned
        // null. Controls stay, and a compound request is not a read.
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 밝기 얼마야?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 밝기 얼마예요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 밝기 얼마에요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 밝기 얼마인가요?")?.kind)
        assertNull(LocalDeviceQuery.parseExplicit("안경 밝기 얼마에요 그리고 메일 보내줘"))
    }

    @Test fun politeEchoStepQuestionParses() {
        // Exact polite counterparts of the existing informal 몇단계야/몇초야
        // endings on the brightness, display and lock read paths: the battery
        // read in the same file already accepts the 에요 variant
        // (몇퍼센트에요), but these reads accepted only 몇단계야/몇단계예요 and
        // 몇초야/몇초예요, so the 에요 questions returned null. Controls stay,
        // and subject-less display and compound forms are not reads.
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 밝기 몇단계야?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 밝기 몇단계예요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 밝기 몇단계에요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BATTERY,
            LocalDeviceQuery.parseExplicit("안경 배터리 몇퍼센트에요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.DISPLAY_HEIGHT_READ,
            LocalDeviceQuery.parseExplicit("안경 화면높이 몇단계에요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.DISPLAY_DISTANCE_READ,
            LocalDeviceQuery.parseExplicit("안경 화면거리 몇단계에요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.AUTO_LOCK_READ,
            LocalDeviceQuery.parseExplicit("안경 자동잠금시간 몇초야?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.AUTO_LOCK_READ,
            LocalDeviceQuery.parseExplicit("안경 자동잠금시간 몇초예요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.AUTO_LOCK_READ,
            LocalDeviceQuery.parseExplicit("안경 자동잠금시간 몇초에요?")?.kind)
        assertNull(LocalDeviceQuery.parseExplicit("화면높이 몇단계에요?"))
        assertNull(LocalDeviceQuery.parseExplicit("안경 밝기 몇단계에요 그리고 메일 보내줘"))
        assertNull(LocalDeviceQuery.parseExplicit("안경 자동잠금시간 몇초에요 그리고 메일 보내줘"))
    }

    @Test fun politeIngayoEchoQuestionParses() {
        // Exact polite counterparts of the existing informal 몇단계야/몇초야
        // endings and the battery 몇%: the brightness and battery reads in
        // the same file already accept 얼마인가요, and the dedicated wake
        // set merged via #1012 accepts 지금몇시인가요 beside 지금몇시예요,
        // but these reads accepted only the 야/예요/에요 endings, so the
        // 인가요 questions returned null. Controls stay, and subject-less,
        // compound and mutation forms are not reads.
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 밝기 몇단계야?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 밝기 몇단계인가요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.DISPLAY_HEIGHT_READ,
            LocalDeviceQuery.parseExplicit("안경 화면높이 몇단계인가요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.DISPLAY_DISTANCE_READ,
            LocalDeviceQuery.parseExplicit("안경 화면거리 몇단계인가요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.AUTO_LOCK_READ,
            LocalDeviceQuery.parseExplicit("안경 자동잠금시간 몇초야?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.AUTO_LOCK_READ,
            LocalDeviceQuery.parseExplicit("안경 자동잠금시간 몇초인가요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BATTERY,
            LocalDeviceQuery.parseExplicit("안경 배터리 몇퍼센트인가요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BATTERY,
            LocalDeviceQuery.parseExplicit("배터리 몇프로인가요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BATTERY,
            LocalDeviceQuery.parseExplicit("배터리 몇%인가요?")?.kind)
        assertNull(LocalDeviceQuery.parseExplicit("화면높이 몇단계인가요?"))
        assertNull(LocalDeviceQuery.parseExplicit("안경 밝기 몇단계인가요 그리고 메일 보내줘"))
        assertNull(LocalDeviceQuery.parseExplicit("안경 자동잠금시간 몇초인가요 그리고 메일 보내줘"))
        assertNull(LocalDeviceQuery.parseExplicit("안경 밝기 5단계로 설정해주세요?"))
    }

    @Test fun politeAutoBrightnessNayoParses() {
        // Exact polite counterpart of the existing 켜져있어요 ending beside
        // 켜져있어/켜져있니 on the auto-brightness reads: the battery read
        // in the same file already accepts 남았나요 beside 남았어요, and
        // NativeStatusQuestion merged via #1024 accepts 되고있나요 beside
        // 되고있어요, but these reads returned null for 켜져있나요. The
        // device subject stays required; subject-less, compound and
        // setting-change forms stay null.
        assertEquals(LocalDeviceQuery.Kind.AUTO_BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 자동밝기 켜져있어?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.AUTO_BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 자동밝기 켜져있어요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.AUTO_BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 자동밝기 켜져있나요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.LED_AUTO_BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 표시등 자동밝기 켜져있나요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.AUTO_BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("레이네오 자동밝기 켜져있나요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.AUTO_BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 화면 자동밝기 켜져있나요?")?.kind)
        assertNull(LocalDeviceQuery.parseExplicit("자동밝기 켜져있나요?"))
        assertNull(LocalDeviceQuery.parseExplicit("안경 자동밝기 켜져있나요 그리고 메일 보내줘"))
        assertNull(LocalDeviceQuery.parseExplicit("안경 자동밝기 켜져있나요로 설정해줘"))
        assertNull(LocalDeviceQuery.parseExplicit("안경 밝기 켜져있나요?"))
    }

    @Test fun politeRemainingBatteryQuestionParses() {
        // Exact polite counterparts of the existing informal remaining
        // endings (얼마남았어/얼마나남았어/몇퍼센트 남았어): the battery read
        // already accepts 얼마예요 and 얼마남았나요, so the same remaining
        // question must not fail only for the -어요 polite ending.
        assertEquals(LocalDeviceQuery.Kind.BATTERY,
            LocalDeviceQuery.parseExplicit("안경 배터리 얼마남았어")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BATTERY,
            LocalDeviceQuery.parseExplicit("안경 배터리 얼마남았어요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BATTERY,
            LocalDeviceQuery.parseExplicit("안경 배터리 얼마나 남았어")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BATTERY,
            LocalDeviceQuery.parseExplicit("안경 배터리 얼마나 남았어요?")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BATTERY,
            LocalDeviceQuery.parseExplicit("안경 배터리 몇퍼센트 남았어")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BATTERY,
            LocalDeviceQuery.parseExplicit("안경 배터리 몇퍼센트 남았어요")?.kind)
        assertEquals(LocalDeviceQuery.Kind.BATTERY,
            LocalDeviceQuery.parseExplicit("배터리 몇프로 남았어요")?.kind)
        // Guards stay: another device's battery and compound requests are
        // not a battery read.
        assertNull(LocalDeviceQuery.parseExplicit("휴대폰 배터리 얼마남았어요"))
        assertNull(LocalDeviceQuery.parseExplicit("안경 배터리 얼마남았어요 그리고 메일 보내줘"))
    }

    @Test fun questionAndScopeGuardsUnchanged() {
        assertEquals(LocalDeviceQuery.Kind.BRIGHTNESS_READ,
            LocalDeviceQuery.parseExplicit("안경 밝기 알려주세요?")?.kind)
        assertNull(LocalDeviceQuery.parseExplicit("안경 밝기 올려주세요?"))
        assertNull(LocalDeviceQuery.parseExplicit("휴대폰 밝기 알려주세요"))
        assertNull(LocalDeviceQuery.parseExplicit("안경 밝기 올려주세요 그리고 메일 보내줘"))
        assertNull(LocalDeviceQuery.parseExplicit("배터리"))
        assertNull(LocalDeviceQuery.parseExplicit("배터리가"))
    }
}
