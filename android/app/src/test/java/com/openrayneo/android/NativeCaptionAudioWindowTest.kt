// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android
import org.junit.Assert.*
import org.junit.Test

/** Pins the bounded 20 s PCM window that speaker clips are cut from. Sample i has value i,
 * so any clip can be checked against the exact 16 kHz sample clock. */
class NativeCaptionAudioWindowTest {
    private fun filled(samples: Int, chunk: Int = 777): NativeCaptionAudioWindow {
        val w = NativeCaptionAudioWindow()
        var next = 0
        while (next < samples) {
            val n = minOf(chunk, samples - next)
            w.append(FloatArray(n) { (next + it).toFloat() })
            next += n
        }
        return w
    }
    private fun assertRamp(clip: FloatArray?, firstSample: Int, length: Int) {
        assertNotNull(clip)
        assertEquals(length, clip!!.size)
        for (i in clip.indices) assertEquals("sample $i", (firstSample + i).toFloat(), clip[i], 0f)
    }

    @Test fun clipIsIndexedByTheSixteenKilohertzSampleClock() {
        val w = filled(5 * 16000)
        assertRamp(w.clip(1000, 2000), 16000, 16000)
        assertRamp(w.clip(0, 800), 0, 12800)
    }

    @Test fun clipLengthIsBoundedToEightHundredMsThroughFifteenSeconds() {
        val w = filled(18 * 16000)
        assertNull(w.clip(0, 799))
        assertNotNull(w.clip(0, 800))
        assertNotNull(w.clip(0, 15000))
        assertNull(w.clip(0, 15001))
    }

    @Test fun clipRejectsInvertedNegativeOrNotYetReceivedRanges() {
        val w = filled(2 * 16000)
        assertNull(w.clip(-1, 1000))
        assertNull(w.clip(1000, 1000))
        assertNull(w.clip(1500, 800))
        assertNull(w.clip(1000, 2001))
        assertNotNull(w.clip(1000, 2000))
    }

    @Test fun audioOlderThanTwentySecondsIsGoneButRecentAudioStaysExact() {
        val w = filled(25 * 16000)
        assertNull(w.clip(0, 1000))
        assertNull(w.clip(4000, 5000))
        assertRamp(w.clip(5000, 6000), 80000, 16000)
        assertRamp(w.clip(24000, 25000), 24000 * 16, 16000)
    }

    @Test fun aClipSpanningTheRingWrapPointIsContiguous() {
        val w = filled(25 * 16000)
        // 20 s ring: sample 312000 maps to index 312000, the clip crosses index 320000.
        assertRamp(w.clip(19500, 20500), 312000, 16000)
    }

    @Test fun appendingInOddChunksMatchesOneBigAppend() {
        val a = filled(22 * 16000, chunk = 1)
        val b = filled(22 * 16000, chunk = 320000)
        val ca = a.clip(8000, 9000)
        val cb = b.clip(8000, 9000)
        assertArrayEquals(cb, ca, 0f)
        assertRamp(ca, 128000, 16000)
    }
}
