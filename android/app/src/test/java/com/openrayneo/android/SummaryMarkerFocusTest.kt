// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stock Voice Memo: content around a flagged moment gets more attention in the AI summary. */
class SummaryMarkerFocusTest {
    private fun segment(beginSeconds: Long, endSeconds: Long) = SpeechSegment(
        id = "r:c1:${beginSeconds * 1000}:${endSeconds * 1000}",
        beginMS = beginSeconds * 1000L, endMS = endSeconds * 1000L, text = "발화 $beginSeconds")

    private fun marker(seconds: Long, note: String = "") =
        NativeRecordingMarker(positionSeconds = seconds, content = note, source = "glasses", timeBasis = "glasses_status_time")

    private fun record(vararg markers: NativeRecordingMarker, audioSeconds: Long = 600L,
                       source: ConversationSource = ConversationSource.NATIVE) =
        ConversationRecord(mode = ConversationMode.MEETING, source = source,
            audioSamples = audioSeconds * 16_000L, nativeMarkers = markers.toList())

    private val speech = listOf(segment(0, 10), segment(70, 80), segment(90, 98), segment(99, 104), segment(106, 115), segment(200, 210))

    @Test fun theSpeechJustBeforeAndAtTheFlagIsFlaggedAndNothingElse() {
        val flagged = SummaryMarkerFocus.flagged(record(marker(100)), speech)
        // 80 s ends exactly 20 s before; 106 s starts more than 5 s after.
        assertEquals(setOf("r:c1:70000:80000", "r:c1:90000:98000", "r:c1:99000:104000"), flagged)
    }

    @Test fun onlyRecordingsImportedFromTheGlassesUseMarkerPositions() {
        assertTrue(SummaryMarkerFocus.flagged(record(marker(100), source = ConversationSource.REALTIME), speech).isEmpty())
        assertTrue(SummaryMarkerFocus.flagged(record(marker(100), source = ConversationSource.ALWAYS_ON), speech).isEmpty())
        assertTrue(SummaryMarkerFocus.flagged(record(), speech).isEmpty())
    }

    @Test fun aMarkerPastTheAudioOrWithoutAudioHasNoPosition() {
        assertTrue(SummaryMarkerFocus.flagged(record(marker(100), audioSeconds = 90L), speech).isEmpty())
        assertTrue(SummaryMarkerFocus.flagged(record(marker(100), audioSeconds = 0L), speech).isEmpty())
    }

    @Test fun markersOutsideThisPartAreNotSentWithIt() {
        val record = record(marker(5, "결정 사항"), marker(205))
        val firstPart = listOf(segment(0, 10), segment(70, 80))
        val markers = SummaryMarkerFocus.markers(record, firstPart)
        assertEquals(1, markers.length())
        assertEquals(5L, markers.getJSONObject(0).getLong("positionSeconds"))
        assertEquals("결정 사항", markers.getJSONObject(0).getString("note"))
        assertFalse(SummaryMarkerFocus.markers(record, listOf(segment(200, 210))).getJSONObject(0).has("note"))
    }

    @Test fun thePayloadMarksOnlyFlaggedSegmentsAndKeepsUnflaggedOnesUnchanged() {
        val flagged = SummaryMarkerFocus.flagged(record(marker(100)), speech)
        val payload = SummaryTranscript.payload(speech, flagged)
        assertFalse(payload.getJSONObject(0).has("userFlagged"))
        assertTrue(payload.getJSONObject(2).getBoolean("userFlagged"))
        assertEquals(SummaryTranscript.payload(speech).toString(), SummaryTranscript.payload(speech, emptySet()).toString())
    }
}
