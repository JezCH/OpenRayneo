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

    @Test fun politeQuestionStopGrammar() {
        // Exact polite counterparts of the informal question endings already
        // in the stop set (뭐야, 뭐였지, 했어/했지, 있어, 있었어, 기억나):
        // without them the polite token leaked into the topic keywords.
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 뭐예요"))
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 그때 뭐였어요"))
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 그때 했어요"))
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 그때 있었어요"))
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 있어요"))
        assertEquals(topic, AutomaticMemoryPolicy.keywords("서울역 주차장 위치 기억나요"))
        // Longer content tokens that merely end in the same polite forms stay.
        assertEquals(listOf("서울역", "주차장", "위치", "없어요"),
            AutomaticMemoryPolicy.keywords("서울역 주차장 위치 없어요"))
        assertEquals(listOf("서울역", "주차장", "위치", "못했어요"),
            AutomaticMemoryPolicy.keywords("서울역 주차장 위치 못했어요"))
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

    private fun record(id: String, text: String) = MemoryReferencePolicy.Source(
        id, 1, "$id-segment", 10, 20, text, null, true, false, "unknown", "received", false)

    @Test fun explicitRelatedSearchRecoversShortKoreanCompoundSpacing() {
        val source = record("joined", "공사계약은 확정")
        for (question in listOf("공사 계약 알려줘", "공사 계약을 알려줘", "공사\t계약 알려줘")) {
            val hit = AutomaticMemoryPolicy.related(question, 3, sequenceOf(source)).hits.single()
            assertEquals(source, hit.source)
            assertEquals(source.text, hit.excerpt)
        }
        val longSource = record("long", "무관한 설명 ".repeat(60) + "공사계약 확정")
        val longHit = AutomaticMemoryPolicy.related("공사 계약 알려줘", 3, sequenceOf(longSource)).hits.single()
        assertEquals(true, longHit.excerpt.contains("공사계약"))
        assertEquals(true, longSource.text.contains(longHit.excerpt))
        assertEquals(true, longHit.clipped)
    }

    @Test fun compoundSearchPreservesBoundariesAndAutomaticAdmission() {
        val source = record("joined", "공사계약 확정")
        for (question in listOf("공사, 계약 알려줘", "공사\n계약 알려줘", "공사는 계약 알려줘")) {
            assertEquals(emptyList<MemoryReferencePolicy.Hit>(),
                AutomaticMemoryPolicy.related(question, 3, sequenceOf(source)).hits)
        }
        assertEquals(emptyList<MemoryReferencePolicy.Hit>(),
            AutomaticMemoryPolicy.related("공사 계약 알려줘", 3,
                sequenceOf(record("substring", "신공사계약서 확정"))).hits)
        assertEquals(emptyList<MemoryReferencePolicy.Hit>(),
            AutomaticMemoryPolicy.related("공사 계약 알려줘", 3, sequenceOf(source), automatic = true).hits)
        val exact = MemoryReferencePolicy.Scope(query = "공사 계약 알려줘")
        assertEquals(emptyList<MemoryReferencePolicy.Hit>(), MemoryReferencePolicy.search(exact, sequenceOf(source)).hits)
        val spaced = record("spaced", "공사 계약 확정")
        assertEquals(spaced, AutomaticMemoryPolicy.related("공사 계약 알려줘", 3, sequenceOf(spaced)).hits.single().source)
        val unrelated = record("other", "회의 참석")
        val linked = AutomaticMemoryPolicy.related("공사 계약 알려줘", 3, sequenceOf(unrelated, source), linkedRecords = true)
        assertEquals(listOf("joined", "other"), linked.hits.map { it.source.recordId })
        assertEquals(0, linked.hits.last().score)
    }
}
