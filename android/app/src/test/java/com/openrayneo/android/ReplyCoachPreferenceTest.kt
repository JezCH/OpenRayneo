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
