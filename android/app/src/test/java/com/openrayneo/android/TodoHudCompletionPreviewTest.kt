// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TodoHudCompletionPreviewTest {
    private val display = TodoHudPages.Display(rows = 2)
    private val items = (1L..6L).map { TodoHudItem(it, "항목 $it", 1, 1, false) }
    private fun cursor(rows: List<TodoHudItem> = items, revision: Long = 7,
                       mode: TodoHudPages.Display = display, index: Int = 0) =
        TodoHudPages.Cursor(revision, rows, mode, index)
    private fun resume(id: Long = 3, before: TodoHudPages.Cursor = cursor(index = 1)) =
        checkNotNull(TodoHudPages.verifiedCompletion(before, id, id, true))
    private fun removed(id: Long) = items.filterNot { it.id == id }
    private fun result(fresh: TodoHudPages.Cursor, unknown: Boolean = false,
                       resume: TodoHudPages.CompletedReview = resume()) =
        TodoHudPages.nextPreviewAfterCompletion(resume, fresh, unknown)

    @Test fun firstSurvivorAfterCompletedItemUsesFreshPageLayout() {
        val old = cursor(index = 1)
        assertEquals(1, result(cursor(removed(3))))
        val movesUp = TodoHudPages.verifiedCompletion(old, 2, 2, true)!!
        assertEquals(0, result(cursor(removed(2)), resume = movesUp))
    }
    @Test fun lastRemovedFallsBackToPreviousSurvivor() {
        assertEquals(2, result(cursor(removed(6)), resume = resume(6)))
    }
    @Test fun unverifiedDisappearanceDoesNotCreateAHint() {
        assertNull(TodoHudPages.verifiedCompletion(cursor(), 3, 3, false))
    }
    @Test fun wrongOrMissingIdDoesNotCreateAHint() {
        assertNull(TodoHudPages.verifiedCompletion(cursor(), 3, 4, true))
        assertNull(TodoHudPages.verifiedCompletion(cursor(), 8, 8, true))
        assertNull(TodoHudPages.verifiedCompletion(null, 3, 3, true))
    }
    @Test fun duplicateIdDoesNotCreateAHint() {
        assertNull(TodoHudPages.verifiedCompletion(cursor(items + items[2]), 3, 3, true))
    }
    @Test fun disconnectedOrNewDeviceGenerationInvalidatesHint() {
        assertNull(result(cursor(removed(3), revision = 8)))
    }
    @Test fun changedDisplayInvalidatesHint() {
        assertNull(result(cursor(removed(3), mode = display.copy(rows = 3))))
    }
    @Test fun aCursorAlreadyMovedIsNotOverwritten() {
        assertNull(result(cursor(removed(3), index = 2)))
    }
    @Test fun pendingUncertainChangeRejectsNarrowResume() {
        assertNull(result(cursor(removed(3)), unknown = true))
    }
    @Test fun reorderIsNotMisinterpretedAsOurCompletion() {
        assertNull(result(cursor(removed(3).reversed())))
    }
    @Test fun concurrentItemEditIsNotMisinterpretedAsOurCompletion() {
        assertNull(result(cursor(removed(3).map { if (it.id == 1L) it.copy(modified = 2) else it })))
    }
    @Test fun extraRowAddedOrRemovedInvalidatesHint() {
        assertNull(result(cursor(removed(3) + items[2].copy(id = 7))))
        assertNull(result(cursor(removed(3).dropLast(1))))
    }
    @Test fun emptyListOrItemStillPresentUsesDefault() {
        assertNull(result(cursor(emptyList()), resume = resume(3, cursor(listOf(items[2])))))
        assertNull(result(cursor()))
    }
    @Test fun aLongSurvivorSelectsItsFirstActualWirePage() {
        val longRows = items.map { if (it.id == 4L) it.copy(title = "아주긴항목 ".repeat(36)) else it }
        val newRows = longRows.filterNot { it.id == 3L }
        val locations = TodoHudPages.build(newRows, display).indices.filter { i ->
            TodoHudPages.build(newRows, display)[i].items.any { it.id == 4L }
        }
        check(locations.size > 1)
        assertEquals(locations.first(), result(cursor(newRows), resume = resume(3, cursor(longRows))))
    }
}
