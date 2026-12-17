// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class CaptionDisplayTimeoutTest {
    @Test fun disabledDefaultSendsNothing() {
        val t = CaptionDisplayTimeout()
        assertNull(t.pending())
        t.desired = 0
        assertNull(t.pending())
    }

    @Test fun enabledValueIsOwedOnceUntilWritten() {
        val t = CaptionDisplayTimeout()
        t.desired = 30
        assertEquals(30, t.pending())
        assertEquals(30, t.pending())
        t.written(30)
        assertNull(t.pending())
    }

    @Test fun changedValueIsOwedAgain() {
        val t = CaptionDisplayTimeout()
        t.desired = 30; t.written(30)
        t.desired = 10
        assertEquals(10, t.pending())
    }

    @Test fun turningOffMidSessionSendsNothing() {
        val t = CaptionDisplayTimeout()
        t.desired = 30; t.written(30)
        t.desired = 0
        assertNull(t.pending())
    }

    @Test fun resetReOwesTheValueAfterPauseOrNewSession() {
        val t = CaptionDisplayTimeout()
        t.desired = 30; t.written(30)
        t.reset()
        assertEquals(30, t.pending())
    }

    @Test fun requestIsTimeoutOnlyWithoutLayoutFields() {
        val j = CaptionDisplayTimeout.request("abc", 45)
        assertEquals("abc", j.getString("sid"))
        val s = j.getJSONObject("settings")
        assertEquals(45, s.getInt("display_timeout_sec"))
        assertFalse(s.has("mode")); assertFalse(s.has("mode_revision"))
        assertEquals(setOf("sid", "settings"), j.keys().asSequence().toSet())
        assertEquals(30, CaptionDisplayTimeout.seconds(30))
        assertEquals(0, CaptionDisplayTimeout.seconds(-5))
        assertEquals(3600, CaptionDisplayTimeout.seconds(99999))
    }
}
