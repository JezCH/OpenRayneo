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

    @Test fun strictGuardsUnchanged() {
        assertNull(LocalTodoPolicy.parseExplicit("안경 할일 공부 완료 해줘?"))
        assertNull(LocalTodoPolicy.parseExplicit("안경 할일 3번 추가 해줘"))
        assertNull(LocalTodoPolicy.parseExplicit("안경 할일 공부 말고 추가해줘"))
        assertEquals(LocalTodoPolicy.Command(LocalTodoPolicy.Kind.RESTORE, "공부"),
            LocalTodoPolicy.parseExplicit("안경 할일 공부 완료 취소해줘"))
    }
}
