// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class SelectedTurnWorkTest {
    private fun origin(channel: SelectedTurnWork.Channel) = SelectedTurnWork.Origin(UUID.randomUUID().toString(), channel)

    @Test fun metadataIsRemovedBeforeArgsReachApprovalAndExecution() {
        val source = origin(SelectedTurnWork.Channel.PHONE)
        val args = JSONObject().put("request_id", "stable").put("title", "private")
        val attached = source.attach(args)
        assertEquals(source, SelectedTurnWork.Origin.takeFrom(attached))
        assertEquals(ToolTaskReceipts.canonical(args), ToolTaskReceipts.canonical(attached))
        assertNull(SelectedTurnWork.Origin.takeFrom(attached))
    }

    @Test fun onlyExactTurnOperationsAreReadAndDuplicateIdsAreNotAdded() {
        val index = SelectedTurnWork.Index()
        val phone = origin(SelectedTurnWork.Channel.PHONE)
        val glasses = origin(SelectedTurnWork.Channel.GLASSES)
        index.admit(phone, "one", "todo_add")
        index.admit(phone, "one", "todo_add")
        index.admit(glasses, "two", "schedule_add")
        val lookedUp = mutableListOf<String>()
        val summary = SelectedTurnWork.summary(checkNotNull(index.find(phone.id))) {
            lookedUp.add(it); null
        }
        assertEquals(listOf("one"), lookedUp)
        assertTrue(summary.contains("현재 결과 기록 조회 불가"))
        assertFalse(summary.contains("일정 추가"))
        assertEquals(glasses, index.latest()?.origin)
        assertNull(index.find("other"))
    }

    @Test fun correlationIsBoundedAndDoesNotReplayAnything() {
        val index = SelectedTurnWork.Index()
        val first = origin(SelectedTurnWork.Channel.PHONE)
        index.admit(first, "old", "todo_add")
        repeat(16) { index.admit(origin(SelectedTurnWork.Channel.GLASSES), "id-$it", "todo_read") }
        assertNull(index.find(first.id))
        assertEquals("id-15", index.latest()?.operations?.single()?.id)
        assertEquals(NativeStatusQuestion.Kind.WORK_RESULT,
            NativeStatusQuestion.parseExplicit("최근 AI 작업 결과 알려줘"))
        assertNull(NativeStatusQuestion.parseExplicit("최근 AI 작업 다시 해줘"))
    }
}
