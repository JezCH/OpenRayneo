// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalScheduleReadTest {
    @Test fun existingScheduleGrammar() {
        assertEquals(LocalScheduleRead.Day.TODAY, LocalScheduleRead.parse("오늘 일정 알려줘"))
        assertEquals(LocalScheduleRead.Day.TOMORROW, LocalScheduleRead.parse("내일 일정 보여줘"))
        assertEquals(LocalScheduleRead.Day.TODAY, LocalScheduleRead.parse("오늘 일정 확인해줘"))
        assertEquals(LocalScheduleRead.Day.TODAY, LocalScheduleRead.parse("오늘 일정 있어"))
        assertEquals(LocalScheduleRead.Day.TODAY, LocalScheduleRead.parse("오늘 일정목록"))
        assertEquals(LocalScheduleRead.Day.TODAY, LocalScheduleRead.parse("오늘 일정목록 알려줘"))
        assertEquals(LocalScheduleRead.Day.TOMORROW, LocalScheduleRead.parse("내일 일정목록 보여줘"))
        assertEquals(LocalScheduleRead.Day.TODAY, LocalScheduleRead.parse("안경 오늘 일정 알려줘"))
    }

    @Test fun politeScheduleGrammar() {
        assertEquals(LocalScheduleRead.Day.TODAY, LocalScheduleRead.parse("오늘 일정 알려주세요"))
        assertEquals(LocalScheduleRead.Day.TOMORROW, LocalScheduleRead.parse("내일 일정 보여주세요"))
        assertEquals(LocalScheduleRead.Day.TODAY, LocalScheduleRead.parse("오늘 일정 확인해주세요"))
        assertEquals(LocalScheduleRead.Day.TODAY, LocalScheduleRead.parse("오늘 일정목록 알려주세요"))
        assertEquals(LocalScheduleRead.Day.TOMORROW, LocalScheduleRead.parse("내일 일정목록 보여주세요"))
    }

    @Test fun spacedPoliteScheduleGrammar() {
        // parse strips all whitespace before matching the endings set.
        assertEquals(LocalScheduleRead.Day.TODAY, LocalScheduleRead.parse("오늘 일정 목록 알려 주세요"))
        assertEquals(LocalScheduleRead.Day.TOMORROW, LocalScheduleRead.parse("내일 일정 목록 보여 주세요"))
        assertEquals(LocalScheduleRead.Day.TODAY, LocalScheduleRead.parse("안경 오늘 일정목록 알려 주세요"))
    }

    @Test fun politeQuestionScheduleGrammar() {
        // Exact polite counterparts of the existing informal question endings:
        // 일정뭐있어 parses and 일정 있어 is asserted above, but their
        // 뭐있어요 / 있어요 counterparts returned null. The 알려주세요 /
        // 보여주세요 / 확인해주세요 counterparts already exist, so these
        // two endings need explicit entries. Day-prefix and no-목록-확인
        // guards stay unchanged (see unsupportedScheduleFormsStayNull).
        assertEquals(LocalScheduleRead.Day.TODAY, LocalScheduleRead.parse("오늘 일정뭐있어요"))
        assertEquals(LocalScheduleRead.Day.TODAY, LocalScheduleRead.parse("오늘 일정 있어요"))
        assertEquals(LocalScheduleRead.Day.TOMORROW, LocalScheduleRead.parse("내일 일정뭐있어요"))
        assertEquals(LocalScheduleRead.Day.TOMORROW, LocalScheduleRead.parse("내일 일정 있어요"))
    }

    @Test fun unsupportedScheduleFormsStayNull() {
        assertNull(LocalScheduleRead.parse("모레 일정목록 알려주세요"))
        assertNull(LocalScheduleRead.parse("오늘 일정목록 삭제해주세요"))
        assertNull(LocalScheduleRead.parse("오늘 일정목록 알려주세요 그리고 내일 일정 알려주세요"))
        // No 일정목록 확인 stem exists in either ending; this fix adds only the
        // 해주세요 counterparts of the existing 목록 알려줘/보여줘 entries.
        assertNull(LocalScheduleRead.parse("오늘 일정목록 확인해줘"))
        assertNull(LocalScheduleRead.parse("오늘 일정목록 확인해주세요"))
        assertNull(LocalScheduleRead.parse("모레 일정뭐있어요"))
        assertNull(LocalScheduleRead.parse("일정뭐있어요"))
    }

    @Test fun briefingPoliteGrammarUnchanged() {
        assertTrue(LocalScheduleRead.briefing("오늘 브리핑 해주세요"))
        assertTrue(LocalScheduleRead.briefing("오늘 브리핑 알려주세요"))
        assertTrue(LocalScheduleRead.briefing("아침 브리핑해주세요"))
    }
}
