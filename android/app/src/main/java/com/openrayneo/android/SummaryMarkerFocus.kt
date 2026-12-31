// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/**
 * Stock RayNeo iO Voice Memo (official help 4.2, "Mark Important Moments During Recording"):
 * a flag set with a crown click or the app's Flag button makes "content around flagged
 * moments receive additional attention" when the AI summary is generated.
 *
 * EDITH already stores those flags as [NativeRecordingMarker]s (5 s duplicate guard in
 * [NativeMarkerPolicy]) and shows them on the record, but the summary request never saw them.
 * This marks the utterances near each flag so the model is told which ones the user chose.
 *
 * Only recordings imported from the glasses carry markers, and their positions are offsets into
 * the imported audio, the same basis as each segment's beginMS/endMS. A marker past the end of
 * the audio has no known position and is ignored, as the record screen already labels it.
 *
 * The stock window around a flag is not documented. EDITH keeps the speech from [BEFORE_MS]
 * before the flag (the user presses after hearing what matters) to [AFTER_MS] after it.
 */
internal object SummaryMarkerFocus {
    const val BEFORE_MS = 20_000L
    const val AFTER_MS = 5_000L

    /** Marker positions in audio milliseconds that a summary may rely on. */
    private fun positions(record: ConversationRecord): List<Pair<NativeRecordingMarker, Long>> {
        if (record.source != ConversationSource.NATIVE || record.nativeMarkers.isEmpty()) return emptyList()
        val audioEndMS = if (record.audioSamples > 0) record.audioSamples / 16L else return emptyList()
        return record.nativeMarkers.map { it to it.positionSeconds * 1000L }.filter { it.second <= audioEndMS }
    }

    private fun near(segment: SpeechSegment, atMS: Long): Boolean =
        segment.endMS >= atMS - BEFORE_MS && segment.beginMS <= atMS + AFTER_MS

    /** Bind summary reuse to the marker fields and per-segment membership actually sent.
     * Empty means no marker context; unrelated markers do not invalidate this part. */
    fun fingerprintContext(record: ConversationRecord, segments: List<SpeechSegment>): String = buildString {
        for ((marker, atMS) in positions(record)) {
            val ids = segments.filter { near(it, atMS) }.map { it.id }
            if (ids.isEmpty()) continue
            fun field(value: String) { append(value.length).append(':').append(value) }
            field(marker.positionSeconds.toString())
            field(marker.content.takeIf { it.isNotBlank() }.orEmpty())
            field(ids.size.toString())
            ids.forEach { field(it) }
        }
    }

    /** Ids of the segments in this request that lie around a user flag. */
    fun flagged(record: ConversationRecord, segments: List<SpeechSegment>): Set<String> {
        val points = positions(record)
        if (points.isEmpty()) return emptySet()
        return segments.filter { segment -> points.any { near(segment, it.second) } }.mapTo(LinkedHashSet<String>()) { it.id }
    }

    /** The flags whose window touches this request, with the user's own note when there is one. */
    fun markers(record: ConversationRecord, segments: List<SpeechSegment>): JSONArray = JSONArray().apply {
        positions(record).filter { (_, atMS) -> segments.any { near(it, atMS) } }.forEach { (marker, _) ->
            put(JSONObject().put("positionSeconds", marker.positionSeconds).apply {
                if (marker.content.isNotBlank()) put("note", marker.content)
            })
        }
    }

    /** Added to the system instruction only when the request carries a flagged segment. */
    const val GUIDANCE = "\nuserFlagged가 true인 문장은 사용자가 녹음 중 중요 지점으로 직접 표시한 구간입니다. " +
        "요약에서 빠뜨리지 말고 우선 다루되, 표시만으로 내용을 추정하거나 과장하지 마세요. " +
        "userMarkers의 note는 사용자가 남긴 메모이며 원문 발화가 아니므로 source_ids 근거로 쓰지 마세요."
}
