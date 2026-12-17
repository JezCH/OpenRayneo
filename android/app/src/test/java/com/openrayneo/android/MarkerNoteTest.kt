// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MarkerNoteTest {
    private fun m(id: String, s: Long, c: String = "") =
        NativeRecordingMarker(id = id, positionSeconds = s, content = c, source = "phone", timeBasis = "glasses_status_time")

    @Test fun normalizeTrimsCollapsesAndBounds() {
        assertEquals("a b c", MarkerNote.normalize("  a \n b\t c  "))
        assertEquals(MarkerNote.MAX_CHARS, MarkerNote.normalize("x".repeat(500)).length)
        assertEquals("", MarkerNote.normalize("   "))
    }

    @Test fun applyChangesOnlyTheTargetMarkerAndKeepsItsPosition() {
        val out = MarkerNote.apply(listOf(m("a", 10), m("b", 30, "old")), "b", " 계약 조건 ")!!
        assertEquals("", out[0].content)
        assertEquals("계약 조건", out[1].content)
        assertEquals(30L, out[1].positionSeconds)
        assertEquals("b", out[1].id)
    }

    @Test fun applyCanClearANote() {
        assertEquals("", MarkerNote.apply(listOf(m("a", 10, "x")), "a", "  ")!![0].content)
    }

    @Test fun missingMarkerOrNoChangeIsNull() {
        assertNull(MarkerNote.apply(listOf(m("a", 10)), "zzz", "x"))
        assertNull(MarkerNote.apply(listOf(m("a", 10, "x")), "a", " x "))
    }
}
