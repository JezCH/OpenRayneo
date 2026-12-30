// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Test

class AutomaticMemoryPolicyTest {
    private val topic = listOf("서울역", "주차장", "위치")

    @Test fun existingStopGrammar() {
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 정리해줘"))
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 확인해줘"))
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 말해줘"))
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 알려줘"))
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 알려주세요"))
    }

    @Test fun politeStopGrammar() {
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 정리해주세요"))
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 확인해주세요"))
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 말해주세요"))
    }

    @Test fun spacedPoliteStopGrammar() {
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 정리해 주세요"))
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 확인해 주세요"))
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 말해 주세요"))
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 알려 주세요"))
    }

    @Test fun stopWordsAloneAndGuards() {
        assertEquals(emptyList<String>(), AutomaticMemoryPolicy.keywords("정리해주세요"))
        assertEquals(emptyList<String>(), AutomaticMemoryPolicy.keywords("확인해 주세요"))
        assertEquals(listOf("서울역", "주차장"), AutomaticMemoryPolicy.keywords("서울역 정리해주세요 주차장"))
        assertEquals(listOf("해커톤", "장소"), AutomaticMemoryPolicy.keywords("해커톤 장소 알려줘"))
        assertEquals(listOf("서울역", "주차장을"), AutomaticMemoryPolicy.keywords("서울역 주차장을 알려주세요"))
    }
}
