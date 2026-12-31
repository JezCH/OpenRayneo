// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalTodoPolicyTest {
    @Test fun attachedSuffixesStillParse() {
        assertEquals(LocalTodoPolicy.Command(LocalTodoPolicy.Kind.COMPLETE, "공부"),
            LocalTodoPolicy.parseExplicit("안경 할일 공부 완료해줘"))
        assertEquals(LocalTodoPolicy.Command(LocalTodoPolicy.Kind.ADD, "공부"),
            LocalTodoPolicy.parseExplicit("안경 할일 공부 추가해줘"))
        assertEquals(LocalTodoPolicy.Command(LocalTodoPolicy.Kind.RESTORE, "공부"),
            LocalTodoPolicy.parseExplicit("안경 할일 공부 완료취소해줘"))
        assertEquals(LocalTodoPolicy.Command(LocalTodoPolicy.Kind.COMPLETE, "공부"),
            LocalTodoPolicy.parseExplicit("안경 할일 공부 완료해 줘"))
    }

    @Test fun spacedSuffixesParse() {
        assertEquals(LocalTodoPolicy.Command(LocalTodoPolicy.Kind.COMPLETE, "공부"),
            LocalTodoPolicy.parseExplicit("안경 할일 공부 완료 해줘"))
        assertEquals(LocalTodoPolicy.Command(LocalTodoPolicy.Kind.ADD, "공부"),
            LocalTodoPolicy.parseExplicit("안경 할일 공부 추가 해줘"))
        assertEquals(LocalTodoPolicy.Command(LocalTodoPolicy.Kind.RESTORE, "공부"),
            LocalTodoPolicy.parseExplicit("안경 할일 공부 완료 취소 해줘"))
        assertEquals(LocalTodoPolicy.Command(LocalTodoPolicy.Kind.COMPLETE, "공부"),
            LocalTodoPolicy.parseExplicit("안경 할일 공부 완료 해주세요"))
        assertEquals(LocalTodoPolicy.Command(LocalTodoPolicy.Kind.COMPLETE, "공부"),
            LocalTodoPolicy.parseExplicit("안경 할 일 공부 완료 해줘"))
        assertEquals(LocalTodoPolicy.Command(LocalTodoPolicy.Kind.ADD, "공부"),
            LocalTodoPolicy.parseExplicit("레이네오 할일 공부 추가 해줘"))
    }

    @Test fun spacedSuffixPreservesSpacedTitle() {
        assertEquals(LocalTodoPolicy.Command(LocalTodoPolicy.Kind.ADD, "자료 정리"),
            LocalTodoPolicy.parseExplicit("안경 할일 자료 정리 추가 해줘"))
        assertEquals(LocalTodoPolicy.Command(LocalTodoPolicy.Kind.COMPLETE, "자료 정리"),
            LocalTodoPolicy.parseExplicit("안경 할일 자료 정리 완료 해줘"))
    }

    @Test fun politeReadAndRereadFormsParse() {
        // Exact polite counterparts of existing informal forms: 안경할일뭐있어
        // is in the read set and 다시읽어줘 resolves to RESET, but their
        // 뭐있어요 / 다시읽어주세요 counterparts returned null. The read-key
        // replacements only fold 보여주세요/알려주세요, so these endings need
        // explicit entries. 레이네오할일뭐있어 has no informal read entry, so
        // its polite form deliberately stays null, as does 다음페이지알려주세요
        // (no informal 알려줘 counterpart in the navigation forms).
        assertEquals(LocalTodoPolicy.Command(LocalTodoPolicy.Kind.READ),
            LocalTodoPolicy.parseExplicit("안경할일뭐있어요"))
        assertEquals(
            LocalTodoPolicy.Command(LocalTodoPolicy.Kind.READ, pageAction = LocalTodoPolicy.PageAction.RESET),
            LocalTodoPolicy.parseExplicit("안경 할일 다시읽어주세요"))
        assertEquals(
            LocalTodoPolicy.Command(LocalTodoPolicy.Kind.READ, pageAction = LocalTodoPolicy.PageAction.RESET),
            LocalTodoPolicy.parseExplicit("안경 할일 목록다시읽어주세요"))
        assertEquals(
            LocalTodoPolicy.Command(LocalTodoPolicy.Kind.READ, pageAction = LocalTodoPolicy.PageAction.RESET),
            LocalTodoPolicy.parseExplicit("레이네오 할일 다시읽어주세요"))
        assertNull(LocalTodoPolicy.parseExplicit("레이네오할일뭐있어요"))
        assertNull(LocalTodoPolicy.parseExplicit("안경 할일 다음페이지알려주세요"))
    }

    @Test fun strictGuardsUnchanged() {
        assertNull(LocalTodoPolicy.parseExplicit("안경 할일 공부 완료 해줘?"))
        assertNull(LocalTodoPolicy.parseExplicit("안경 할일 3번 추가 해줘"))
        assertNull(LocalTodoPolicy.parseExplicit("안경 할일 공부 말고 추가해줘"))
        assertEquals(LocalTodoPolicy.Command(LocalTodoPolicy.Kind.RESTORE, "공부"),
            LocalTodoPolicy.parseExplicit("안경 할일 공부 완료 취소해줘"))
    }
}
