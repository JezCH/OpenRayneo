// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Pins AsrWorkMeter/AsrWorkTiming (content-free local ASR measurements). JVM-only; no device proof. */
class AsrWorkMeterTest {
    @Test fun freshMeterIsEmptyAndUninitialized() {
        val s = AsrWorkMeter(AtomicInteger()).snapshot()
        assertEquals(0, s.queuedSamples)
        assertEquals(0, s.peakQueuedSamples)
        assertEquals(0L, s.processedSamples)
        assertFalse(s.initialized)
        assertNull(s.rtfPermille)
    }

    @Test fun preparedMarksInitialized() {
        val meter = AsrWorkMeter(AtomicInteger())
        meter.prepared()
        assertTrue(meter.snapshot().initialized)
    }

    @Test fun enqueueTracksPeakWhileQueueDrains() {
        val queued = AtomicInteger()
        val meter = AsrWorkMeter(queued)
        meter.enqueued(1_000)
        meter.enqueued(500)
        assertEquals(1_500, meter.snapshot().queuedSamples)
        queued.addAndGet(-1_000)
        meter.enqueued(200)
        val s = meter.snapshot()
        assertEquals(700, s.queuedSamples)
        assertEquals(1_500, s.peakQueuedSamples)
    }

    @Test fun processedAccumulatesSamples() {
        val meter = AsrWorkMeter(AtomicInteger())
        meter.processed(1_600, System.nanoTime())
        meter.processed(3_200, System.nanoTime())
        assertEquals(4_800L, meter.snapshot().processedSamples)
        assertTrue(meter.snapshot().workNanos >= 0L)
    }

    @Test fun futureStartNanosNeverGoesNegative() {
        val meter = AsrWorkMeter(AtomicInteger())
        meter.processed(160, System.nanoTime() + 10_000_000_000L)
        assertEquals(0L, meter.snapshot().workNanos)
    }

    @Test fun rtfPermilleIsWorkOverAudioDuration() {
        // 1 s of 16 kHz audio processed in 1 s of work = real time = 1000 permille.
        assertEquals(1_000L, AsrWorkTiming(0, 0, 16_000L, 1_000_000_000L).rtfPermille)
        assertEquals(500L, AsrWorkTiming(0, 0, 16_000L, 500_000_000L).rtfPermille)
        assertNull(AsrWorkTiming(0, 0, 0L, 5L).rtfPermille)
    }
}
