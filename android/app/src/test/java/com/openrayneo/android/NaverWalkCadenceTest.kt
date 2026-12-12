// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class NaverWalkCadenceTest {
    @Test fun actualCallbackGapsAndStaleStepsAreSeparate() {
        val c = NaverWalkCadence(3000)
        c.post("private-key", 10000, 100, 10010, true)
        c.post("private-key", 14000, 4100, 14010, false)
        c.post("private-key", 14000, 5100, 18000, true)
        val report = c.summary(5100, 18000)
        assertTrue(report.contains("callbacks=3 recognized=2 unrecognized=1"))
        assertTrue(report.contains("duplicatePostTimes=1"))
        assertTrue(report.contains("gapsAtLeastTtl=1 maxGapMs=4000"))
        assertTrue(report.contains("staleOrFutureRecognized=1"))
        assertTrue(report.contains("lastCallbackStepFresh=false"))
        assertFalse(report.contains("private-key"))
    }

    @Test fun freshnessBoundaryAndTerminalDoNotInventUpdates() {
        val c = NaverWalkCadence(3000)
        c.post("x", 10000, 10, 10000, true)
        assertTrue(c.summary(3009, 12999).contains("lastCallbackStepFresh=true"))
        assertTrue(c.summary(3010, 13000).contains("lastCallbackStepFresh=false"))
        c.end("other")
        assertTrue(c.summary(10, 10000).contains("episode=active"))
        c.end("x")
        assertTrue(c.summary(10, 10000).contains("episode=removed-or-terminal"))
        assertTrue(c.summary(10, 10000).contains("lastCallbackStepFresh=false"))
        c.post("x", 20000, 10000, 20000, true)
        assertTrue(c.summary(10000, 20000).contains("callbacks=1 recognized=1"))
        assertTrue(c.summary(10000, 20000).contains("gapsAtLeastTtl=0 maxGapMs=-1"))
        c.disconnect()
        assertTrue(c.summary(10000, 20000).contains("episode=listener-disconnected"))
    }

    @Test fun newKeyAndFutureClockAreNotCountedAsValidContinuation() {
        val c = NaverWalkCadence(3000)
        c.post("a", 10000, 0, 10000, true)
        c.post("b", 20001, 10000, 20000, true)
        val report = c.summary(10000, 20000)
        assertTrue(report.contains("callbacks=1"))
        assertTrue(report.contains("gapsAtLeastTtl=0"))
        assertTrue(report.contains("staleOrFutureRecognized=1"))
        assertTrue(report.contains("lastCallbackStepFresh=false"))
    }
}
