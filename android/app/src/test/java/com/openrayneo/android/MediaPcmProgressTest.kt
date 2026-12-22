// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android
import org.junit.Assert.*
import org.junit.Test

class MediaPcmProgressTest {
    @Test fun neverStalledBeforeFirstPositiveRead() {
        val p = MediaPcmProgress()
        assertFalse(p.stalledAt(0)); assertFalse(p.stalledAt(10 * MediaPcmProgress.LIMIT_MS))
    }
    @Test fun emptyOrNegativeReadsAreNotProgress() {
        val p = MediaPcmProgress()
        p.received(0, 1_000); p.received(-1, 2_000)
        assertFalse(p.stalledAt(100_000))
    }
    @Test fun stallsExactlyAtLimitAfterLastPositiveRead() {
        val p = MediaPcmProgress()
        p.received(320, 1_000)
        assertFalse(p.stalledAt(1_000 + MediaPcmProgress.LIMIT_MS - 1))
        assertTrue(p.stalledAt(1_000 + MediaPcmProgress.LIMIT_MS))
    }
    @Test fun positiveReadResetsStallWindowAndEmptyReadDoesNot() {
        val p = MediaPcmProgress()
        p.received(320, 1_000)
        p.received(320, 10_000)
        p.received(0, 20_000)
        assertFalse(p.stalledAt(10_000 + MediaPcmProgress.LIMIT_MS - 1))
        assertTrue(p.stalledAt(10_000 + MediaPcmProgress.LIMIT_MS))
    }
    @Test fun clockGoingBackwardsIsNotAStall() {
        val p = MediaPcmProgress()
        p.received(320, 50_000)
        assertFalse(p.stalledAt(10_000))
    }
}
