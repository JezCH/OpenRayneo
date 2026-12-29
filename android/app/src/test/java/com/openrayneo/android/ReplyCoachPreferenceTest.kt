// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReplyCoachPreferenceTest {
    @Test fun explicitSceneAndCountGrammar() {
        val scenes = mapOf("일반" to "auto", "업무" to "work", "일상" to "personal",
            "관계" to "personal", "모임" to "social", "교류" to "social")
        for ((word, value) in scenes) for (suffix in listOf("", "로 바꿔줘", " 변경해줘", "로 설정해줘!")) {
            val command = ReplyCoachPolicy.preferenceCommand("응답 제안 $word 모드$suffix")
            assertEquals(ReplyCoachPolicy.SCENE_KEY, command?.key)
            assertEquals(value, command?.value)
        }
        for ((word, value) in mapOf("2" to "2", "두" to "2", "이" to "2", "3" to "3", "세" to "3", "삼" to "3")) {
            for (label in listOf("", "후보", "초안")) {
                val command = ReplyCoachPolicy.preferenceCommand("응답 제안 $label $word 개로 설정해줘")
                assertEquals(ReplyCoachPolicy.COUNT_KEY, command?.key)
                assertEquals(value, command?.value)
            }
        }
    }

    @Test fun politeSceneAndCountGrammar() {
        val sceneCases = listOf(
            "응답 제안 업무 모드로 바꿔주세요" to "work",
            "응답 제안 업무 모드 변경해주세요" to "work",
            "응답 제안 일반 모드로 설정해 주세요" to "auto",
            "응답 제안 일상 모드로 설정해주세요!" to "personal",
            "응답 제안 교류 모드로 바꿔주세요" to "social"
        )
        for ((text, value) in sceneCases) {
            val command = ReplyCoachPolicy.preferenceCommand(text)
            assertEquals(text, ReplyCoachPolicy.SCENE_KEY, command?.key)
            assertEquals(text, value, command?.value)
        }
        val countCases = listOf(
            "응답 제안 2개로 설정해주세요" to "2",
            "응답 제안 후보 두 개로 바꿔주세요" to "2",
            "응답 제안 초안 삼 개로 변경해주세요" to "3",
            "응답 제안 세 개로 설정해 주세요" to "3"
        )
        for ((text, value) in countCases) {
            val command = ReplyCoachPolicy.preferenceCommand(text)
            assertEquals(text, ReplyCoachPolicy.COUNT_KEY, command?.key)
            assertEquals(text, value, command?.value)
        }
    }

    @Test fun politeFormsKeepExistingGuards() {
        for (text in listOf(
            "응답 제안 업무 모드로 바꿔주세요?",
            "응답 제안 업무 모드로 바꾸지 마세요",
            "응답 제안 업무 모드로 바꿔주세요 그리고 이메일 보내",
            "응답 제안 켜주세요",
            "응답 제안 4개로 설정해주세요"
        )) {
            assertNull(text, ReplyCoachPolicy.preferenceCommand(text))
        }
    }

    @Test fun unrelatedOrUncertainSpeechIsNotPreferenceAuthority() {
        for (text in listOf("", "응답 제안 켜줘", "응답 제안 업무 모드로 바꾸지 마",
            "응답 제안 업무 모드?", "응답 제안 업무 모드로 바꿔줘 그리고 이메일 보내",
            "응답 제안 4개", "응답 제안 업무 모드라고 말했다", "응답 제안\u0000업무 모드",
            "응답 제안\u200B업무 모드", "응답 제안\n업무 모드", "응답 제안 업무 모드😀",
            "응답 제안 업무 모드" + " ".repeat(81))) {
            assertNull(text, ReplyCoachPolicy.preferenceCommand(text))
        }
    }
}
