// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/**
 * What a summary request may know about one recorded utterance.
 *
 * A stored [SpeechSegment] is a recognition record, not a transcript: besides the sentence it
 * keeps per-word timings, speaker candidates with scores, the matcher's reason, revisions, round
 * ids and two timelines. The summary request used to send the whole record (`it.json()`), which
 * cost about 850 tokens per utterance — a five-minute conversation needed ~32,000 tokens, far
 * above the 5,952 input tokens one free request has — while the sentence itself and who said it
 * cost about 120. The answer never used the timings or the candidate scores, so the size was
 * spent on nothing and made any real recording unsummarizable on a free tier.
 *
 * This projection keeps exactly what a summary cites: the source id the answer must reference,
 * who spoke and how sure that identity is, when it was said, and the text itself.
 */
internal object SummaryTranscript {
    /** The transcript one request carries, in record order. */
    fun payload(segments: List<SpeechSegment>, flagged: Set<String> = emptySet()): JSONArray = JSONArray().apply {
        segments.forEach { segment ->
            put(JSONObject()
                .put("id", segment.id)
                .put("beginMS", segment.beginMS)
                .put("endMS", segment.endMS)
                .put("text", segment.text)
                .put("speaker", segment.speaker)
                .put("personId", segment.personId)
                // How the speaker was decided (`voiceprint`, `manual`, `mixed`, `unknown`): the
                // answer must not upgrade a guessed identity to a fact, and this is the only
                // recognition detail that changes what it may say.
                .put("identityBasis", segment.identityBasis)
                // Said around a moment the user flagged while recording ([SummaryMarkerFocus]).
                .apply { if (segment.id in flagged) put("userFlagged", true) })
        }
    }
}
