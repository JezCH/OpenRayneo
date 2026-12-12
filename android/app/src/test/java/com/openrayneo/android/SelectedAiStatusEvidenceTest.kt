package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class SelectedAiStatusEvidenceTest {
    @Test fun recentAnswerIsNotTheSameAsConfiguredOnly() {
        assertEquals("최근 AI 응답 수신", SystemStatusPolicy.selectedAi(true, false, true, false, true).label)
        assertEquals("설정됨 · 응답 미확인", SystemStatusPolicy.selectedAi(true, false, true, false).label)
        assertEquals("설정 필요", SystemStatusPolicy.selectedAi(true, false, false, false, true).label)
    }
}
