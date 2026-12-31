// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Test

class BriefingSchedulePreviewTest {
    @Test fun pastMorningDoesNotHideNextTwoEvents() {
        val intervals = listOf(1L to 2L, 3L to 4L, 5L to 6L, 7L to 8L)
        assertEquals(listOf(2, 3), briefingSchedulePreviewIndices(intervals, 4L))
        assertEquals(listOf(2, 3), briefingSchedulePreviewIndices(intervals, 5L))
    }

    @Test fun ongoingRangeAndNextRangeComeBeforeElapsed() {
        val intervals = listOf(1L to 4L, 2L to 3L, 5L to 6L)
        assertEquals(listOf(0, 2), briefingSchedulePreviewIndices(intervals, 3L))
        assertEquals(listOf(2, 0), briefingSchedulePreviewIndices(intervals, 4L))
    }

    @Test fun fillsUnusedSlotsWithMostRecentlyElapsedNotOldest() {
        val intervals = listOf(2L to 8L, 3L to 4L, 5L to 6L, 9L to 10L)
        assertEquals(listOf(3, 0), briefingSchedulePreviewIndices(intervals, 8L))
        assertEquals(listOf(3, 0), briefingSchedulePreviewIndices(intervals, 10L))
        assertEquals(listOf(0, 2), briefingSchedulePreviewIndices(intervals.take(3), 8L))
    }

    @Test fun sortingIsStableAtEqualBoundariesAndHandlesEmptyOrSingle() {
        val intervals = listOf(3L to 6L, 1L to 6L, 1L to 6L)
        assertEquals(listOf(1, 2), briefingSchedulePreviewIndices(intervals, 2L))
        assertEquals(listOf(0, 1), briefingSchedulePreviewIndices(intervals, 6L))
        assertEquals(emptyList<Int>(), briefingSchedulePreviewIndices(emptyList(), 0L))
        assertEquals(listOf(0), briefingSchedulePreviewIndices(listOf(1L to 2L), 2L))
    }

    @Test fun neverTreatsEndBoundaryAsRemainingAndNeverDropsUpcomingBehindElapsed() {
        val intervals = listOf(10L to 20L, 20L to 30L, 30L to 40L)
        assertEquals(listOf(1, 2), briefingSchedulePreviewIndices(intervals, 20L))
        assertEquals(listOf(2, 1), briefingSchedulePreviewIndices(intervals, 30L))
        assertEquals(listOf(2, 1), briefingSchedulePreviewIndices(intervals, 40L))
    }
}
