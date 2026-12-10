// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The AI tab's receipt list: what may be trimmed and what may not.
 *
 * The window is the receipt book's own promise (`TaskReceiptBook.RETENTION_MS`,
 * `TaskReceiptCodec.MAX_RECEIPTS`), so these tests pin three things at once: nothing that still
 * needs the user is ever trimmed, a history row is shown exactly while its own receipt exists, and
 * the list can never hold more than one full book. A list that disagreed with the book would either
 * hide a receipt the user can still re-query or keep promising one the book already dropped.
 */
class AiWorkQueuePolicyTest {
    private val now = 1_700_000_000_000L
    private val day = 24L * 60 * 60 * 1_000

    private data class Line(val id: String, val kind: AiWorkQueuePolicy.Kind, val createdAt: Long,
                            val expiresAt: Long = Long.MAX_VALUE)

    private fun visible(rows: List<Line>, at: Long = now) =
        AiWorkQueuePolicy.visible(rows, { it.kind }, { it.createdAt }, { it.expiresAt }, at)

    private fun line(id: String, kind: AiWorkQueuePolicy.Kind, createdAt: Long,
                     expiresAt: Long = Long.MAX_VALUE) = Line(id, kind, createdAt, expiresAt)

    @Test fun activeRowsAreNeverTrimmedEvenWhenTheyExpired() {
        val rows = (0 until 600).map { line("active-$it", AiWorkQueuePolicy.Kind.ACTIVE, now - it, now - 1) }
        val shown = visible(rows)
        assertEquals(600, shown.size)
        assertEquals("active-0", shown.first().id)
    }

    @Test fun attentionRowsAreNeverTrimmedEvenWhenTheyExpired() {
        val rows = (0 until 600).map { line("attention-$it", AiWorkQueuePolicy.Kind.ATTENTION, now - it, now - 1) }
        val shown = visible(rows)
        assertEquals(600, shown.size)
        assertEquals((0 until 600).map { "attention-$it" }, shown.map { it.id })
    }

    @Test fun historyIsShownExactlyWhileTheReceiptExists() {
        val rows = listOf(
            line("still-kept", AiWorkQueuePolicy.Kind.HISTORY, now - 29 * day, now + 1),
            line("gone-today", AiWorkQueuePolicy.Kind.HISTORY, now - 29 * day, now - 1),
        )
        assertEquals(listOf("still-kept"), visible(rows).map { it.id })
    }

    @Test fun historyStopsAtOneFullReceiptBook() {
        // One more than the book can hold: the oldest is the one that goes, newest stays.
        val rows = (0 until AiWorkQueuePolicy.HISTORY_LIMIT + 1).map {
            line("history-$it", AiWorkQueuePolicy.Kind.HISTORY, now - it)
        }
        val shown = visible(rows)
        assertEquals(AiWorkQueuePolicy.HISTORY_LIMIT, shown.size)
        assertEquals("history-0", shown.first().id)
        assertEquals("history-${AiWorkQueuePolicy.HISTORY_LIMIT - 1}", shown.last().id)
        assertTrue(shown.none { it.id == "history-${AiWorkQueuePolicy.HISTORY_LIMIT}" })
    }

    @Test fun everyGroupKeepsTheNewestFirst() {
        val rows = listOf(
            line("h-old", AiWorkQueuePolicy.Kind.HISTORY, now - 3000),
            line("h-new", AiWorkQueuePolicy.Kind.HISTORY, now - 1000),
            line("a-old", AiWorkQueuePolicy.Kind.ATTENTION, now - 4000),
            line("a-new", AiWorkQueuePolicy.Kind.ATTENTION, now - 2000),
            line("x-old", AiWorkQueuePolicy.Kind.ACTIVE, now - 5000),
            line("x-new", AiWorkQueuePolicy.Kind.ACTIVE, now - 300),
        )
        assertEquals(listOf("x-new", "x-old", "a-new", "a-old", "h-new", "h-old"), visible(rows).map { it.id })
    }

    @Test fun aLiveRowWithNoStatedEndIsNeverTrimmed() {
        val rows = listOf(line("live", AiWorkQueuePolicy.Kind.HISTORY, now - 400 * day,
            expiresAt = Long.MAX_VALUE))
        assertEquals(listOf("live"), visible(rows).map { it.id })
    }

    @Test fun aTaskCreatedLongAgoButFinishedTodayIsStillListed() {
        // This is why the row's own end is used instead of "created within 30 days": the book keeps
        // the receipt from the moment it finished, so a list that counted from creation would hide a
        // receipt the user can still see and re-query.
        val rows = listOf(line("long-task", AiWorkQueuePolicy.Kind.HISTORY, now - 40 * day, now + 29 * day))
        assertEquals(listOf("long-task"), visible(rows).map { it.id })
    }

    @Test fun historyWindowIsTheReceiptBookContract() {
        assertEquals(TaskReceiptCodec.MAX_RECEIPTS, AiWorkQueuePolicy.HISTORY_LIMIT)
        assertEquals(30, TaskReceiptBook.retentionDays)
        assertEquals(30L * day, TaskReceiptBook.RETENTION_MS)
    }

    @Test fun emptyInputGivesEmptyList() {
        assertTrue(visible(emptyList()).isEmpty())
    }

    @Test fun liveExecutionIsActiveEvenWithoutSeparateReviewOrCancel() {
        assertEquals(AiWorkQueuePolicy.Kind.ACTIVE, AiWorkQueuePolicy.liveKind(true, false))
        assertEquals(AiWorkQueuePolicy.Kind.ACTIVE, AiWorkQueuePolicy.liveKind(true, true))
        assertEquals(AiWorkQueuePolicy.Kind.ATTENTION, AiWorkQueuePolicy.liveKind(false, true))
        assertEquals(AiWorkQueuePolicy.Kind.HISTORY, AiWorkQueuePolicy.liveKind(false, false))
    }

    @Test fun statusSeparatesCurrentWorkFromHistoryAndNeverPromisesReplay() {
        val busy = AiWorkQueuePolicy.statusText(1, 2, 1, listOf("할 일 추가 · 실행 중"), "과거 작업")
        assertTrue(busy.contains("실행 중 2건"))
        assertTrue(busy.contains("자동 재실행하지 않습니다"))
        assertTrue(!busy.contains("과거 작업"))
        val idle = AiWorkQueuePolicy.statusText(0, 0, 0, emptyList(), "할 일 추가 · 기기 재조회 확인")
        assertTrue(idle.contains("최근 기록(현재 실행 아님)"))
        assertTrue(idle.contains("현재 대기하거나 실행 중인 도구가 없습니다"))
    }

    @Test fun workStatusReadRequiresAnExplicitStatusQuestion() {
        assertEquals(NativeStatusQuestion.Kind.WORK, NativeStatusQuestion.parseExplicit("현재 AI 작업 상태 알려줘"))
        assertEquals(NativeStatusQuestion.Kind.WORK, NativeStatusQuestion.parseExplicit("작업 현황 알려줘"))
        assertEquals(null, NativeStatusQuestion.parseExplicit("작업 다시 실행해줘"))
        assertEquals(null, NativeStatusQuestion.parseExplicit("작업 상태 알려주지 마"))
        assertEquals(null, NativeStatusQuestion.parse("작업 상태 알려줘", ConversationSource.NATIVE, true))
    }

    @Test fun canCancelStillNeedsAnApprovedRunningExecution() {
        assertTrue(AiWorkQueuePolicy.canCancel(approved = true, running = true, executing = true))
        assertTrue(!AiWorkQueuePolicy.canCancel(approved = false, running = true, executing = true))
        assertTrue(!AiWorkQueuePolicy.canCancel(approved = true, running = false, executing = true))
        assertTrue(!AiWorkQueuePolicy.canCancel(approved = true, running = true, executing = false))
    }
}
