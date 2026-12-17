// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionIdleClearTest {
    @Test fun disabledOrNothingShownNeverFires() {
        val c = CaptionIdleClear()
        assertFalse(c.due(100_000, 30))
        c.shown(0)
        assertFalse(c.due(1_000_000, 0))
    }

    @Test fun firesOnlyAfterTheFullQuietPeriod() {
        val c = CaptionIdleClear()
        c.shown(1_000)
        assertFalse(c.due(30_999, 30))
        assertTrue(c.due(31_000, 30))
    }

    @Test fun newSpeechRestartsTheQuietPeriod() {
        val c = CaptionIdleClear()
        c.shown(0)
        c.shown(20_000)
        assertFalse(c.due(31_000, 30))
        assertTrue(c.due(50_000, 30))
    }

    @Test fun firesOncePerQuietPeriodThenAgainAfterNewSpeech() {
        val c = CaptionIdleClear()
        c.shown(0)
        assertTrue(c.due(30_000, 30)); c.fired()
        assertFalse(c.due(90_000, 30))
        c.shown(100_000)
        assertTrue(c.due(130_000, 30))
    }

    @Test fun resetAndClockRegressionNeverFire() {
        val c = CaptionIdleClear()
        c.shown(50_000)
        assertFalse(c.due(10_000, 30))
        c.reset()
        assertFalse(c.due(500_000, 30))
    }

    @Test fun secondsAreBounded() {
        assertEquals(0, CaptionIdleClear.seconds(-5))
        assertEquals(3600, CaptionIdleClear.seconds(99999))
        assertEquals(30, CaptionIdleClear.seconds(30))
    }
}
