// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A transcript is cut into the parts one free request can carry, never into a sentence, and never
 * with a part missing: what the summary says must still be about the whole record.
 */
class SummaryPackingTest {
    private fun segments(count: Int, length: Int = 60) = (0 until count).map { index ->
        SpeechSegment("seg-$index", index * 8000L, index * 8000L + 7900L, "가".repeat(length), speaker = "화자")
    }

    /** A monotone stand-in for the charged body size: one token per character, plus envelope. */
    private fun measure(list: List<SpeechSegment>): Int = 10 + list.sumOf { it.text.length + 30 }

    @Test fun aTranscriptThatFitsStaysOnePart() {
        val list = segments(3, 10)
        var measured = 0
        val plan = SummaryPacking.plan(list, 10_000) { measured++; measure(it) }
        assertTrue(plan is SummaryPacking.Plan.Ready)
        assertEquals(listOf(list), (plan as SummaryPacking.Plan.Ready).chunks)
        assertEquals("a fitting transcript is measured once", 1, measured)
    }

    @Test fun anUnmanagedEndpointKeepsItsSingleRequest() {
        val list = segments(50)
        val plan = SummaryPacking.plan(list, null) { error("nothing to measure when the request is not cut") }
        assertEquals(listOf(list), (plan as SummaryPacking.Plan.Ready).chunks)
    }

    @Test fun everyUtteranceBelongsToExactlyOnePartInOrder() {
        val list = segments(40)
        for (budget in listOf(150, 300, 600, 1_200, 3_000)) {
            val chunks = (SummaryPacking.plan(list, budget, ::measure) as SummaryPacking.Plan.Ready).chunks
            assertEquals("budget=$budget", list.map { it.id }, chunks.flatten().map { it.id })
            for (chunk in chunks) assertTrue("budget=$budget chunk=${measure(chunk)}", measure(chunk) <= budget)
            assertTrue("budget=$budget splits a 40-sentence transcript", chunks.size > 1)
        }
    }

    @Test fun oneSentenceLargerThanTheCeilingIsReportedInsteadOfCut() {
        val long = SpeechSegment("seg-long", 0, 1000, "가".repeat(400), speaker = "화자")
        val plan = SummaryPacking.plan(listOf(segments(1, 10).first(), long), 200, ::measure)
        assertTrue(plan is SummaryPacking.Plan.TooLarge)
        val tooLarge = plan as SummaryPacking.Plan.TooLarge
        assertEquals("seg-long", tooLarge.segment.id)
        assertEquals(200, tooLarge.budget)
        assertTrue(tooLarge.tokens > 200)
    }

    @Test fun anEmptyTranscriptKeepsTheShapeOfOneRequest() {
        val plan = SummaryPacking.plan(emptyList(), 5_000, ::measure)
        assertEquals(listOf(emptyList<SpeechSegment>()), (plan as SummaryPacking.Plan.Ready).chunks)
    }
}
