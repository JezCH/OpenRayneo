// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** ASR sentence endpoints are not authorization to execute a native turn.
 * Use monotonic times and keep waiting while actual speech or interim text is unresolved. */
internal object NativeSpeechEndpoint {
    /**
     * Native questions use the exact ASR wording, not whitespace manufactured
     * by the archive's word-level speaker attribution. drainSentences assigns
     * each attributed word group originalSentenceId:firstWordIndex and keeps
     * the original word texts. Rejoin only consecutive groups of that exact
     * sentence/wake/channel; distinct sentences keep their existing separator.
     * Speaker evidence and authorization still use the unmodified segments.
     */
    fun questionText(segments: List<SpeechSegment>, recordId: String?): String {
        data class Fragment(val parent: String, val index: Int, val count: Int)
        fun fragment(segment: SpeechSegment): Fragment? {
            if (recordId == null || segment.words.isEmpty() ||
                segment.words.joinToString("") { it.text } != segment.text) return null
            val prefix = "$recordId:c${segment.sourceChannel}:"
            if (!segment.id.startsWith(prefix)) return null
            val suffix = segment.id.removePrefix(prefix).split(':')
            if (suffix.size != 3 || suffix[0].toLongOrNull() == null ||
                suffix[1].toLongOrNull() == null) return null
            val index = suffix[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            return Fragment(segment.id.substringBeforeLast(':'), index, segment.words.size)
        }
        return buildString {
            var previous: SpeechSegment? = null
            var prior: Fragment? = null
            segments.forEach { segment ->
                val current = fragment(segment)
                val before = previous
                val p = prior
                val contiguous = before != null && p != null && current != null &&
                    before.roundId != null && before.roundId == segment.roundId &&
                    before.sourceChannel == segment.sourceChannel && p.parent == current.parent &&
                    p.index.toLong() + p.count == current.index.toLong()
                if (before != null && !contiguous) append(' ')
                append(segment.text)
                previous = segment
                prior = current
            }
        }
    }

    /** The native streaming models already have a 15-second rule3 endpoint.
     * Preserve that bound even if VAD remains active. Otherwise corroborate a
     * model blank-run endpoint with the existing speech detector before reset.
     * This is a sentence boundary only, never permission to execute a turn. */
    fun streamBoundary(modelEndpoint: Boolean, speaking: Boolean, segmentFrames: Long): Boolean =
        modelEndpoint && (!speaking || segmentFrames >= 15L * 16_000L)

    /** A narrow, local continuation cue, not a semantic completion classifier.
     * Never rewrite the transcript or delay every ordinary question. ASR may
     * supply a period at a sentence boundary even when the speaker hesitates. */
    fun hasContinuationCue(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.endsWith('?') || trimmed.endsWith('？') ||
            trimmed.endsWith('!') || trimmed.endsWith('！')) return false
        val tail = trimmed.trimEnd('.', '。', ',', '，', '…', ' ')
            .substringAfterLast(' ')
        return tail in setOf("그리고", "그런데", "그래서", "그러니까", "그러면", "일단", "음", "어", "저기")
    }

    /** The completed VAD speech end and observed silence share the real 16 kHz
     * round PCM clock. Callback delivery/decoder work is not acoustic silence.
     * A null snapshot means speech or unconfirmed timing; never credit padding. */
    data class QuietEvidence(val lastVoiceEndFrame: Long, val observedThroughFrame: Long) {
        fun confirmedMillis(processedFrames: Long, finalBeginFrame: Long?, finalEndFrame: Long?): Long {
            val through = minOf(observedThroughFrame, processedFrames)
            if (lastVoiceEndFrame < 0L || through < lastVoiceEndFrame) return 0L
            if (finalBeginFrame == null || finalEndFrame == null) {
                // A lane with no final may only supply silence if no speech
                // was observed on it. Do not borrow a later untranscribed turn.
                if (finalBeginFrame != null || finalEndFrame != null || lastVoiceEndFrame != 0L) return 0L
            } else {
                // baseFrame and the ASR end are each truncated to whole ms
                // before being recombined; at most 15 + 15 source frames
                // can be lost. A later VAD segment is not this final's silence.
                if (finalBeginFrame < 0L || finalEndFrame < finalBeginFrame ||
                    lastVoiceEndFrame == 0L || lastVoiceEndFrame < finalBeginFrame ||
                    lastVoiceEndFrame - finalEndFrame > 30L || through < finalEndFrame) return 0L
            }
            return ((through - lastVoiceEndFrame) / 16L).coerceAtMost(1_100L)
        }
    }

    data class Decision(val readyAt: Long, val expired: Boolean)
    fun decide(now: Long, start: Long, change: Long, partial: Boolean, partialAt: Long,
               speaking: Boolean, speechAt: Long, finalHold: Long,
               attributionPending: Boolean = false, continuationCue: Boolean = false,
               verifiedQuietMs: Long = 0L): Decision {
        // A recognized final is still unresolved for execution until its
        // speaker attribution and durable transcript commit are ready.
        val unresolved = speaking || partial || attributionPending
        val deadline = if (speaking || attributionPending) start + 60_000L
            else minOf(maxOf(partialAt, speechAt) + 8_000L, start + 60_000L)
        return if (unresolved) Decision(deadline, now >= deadline)
        else {
            // Convert only a proved PCM duration into this monotonic deadline;
            // do not add callback age to that duration or shorten the cue hold.
            val ordinary = if (continuationCue) change + 1_100L else
                minOf(change + 1_100L, now + (1_100L - verifiedQuietMs.coerceIn(0L, 1_100L)))
            val grace = if (continuationCue) minOf(change + 3_500L, start + 60_000L) else ordinary
            Decision(maxOf(ordinary, grace, finalHold), false)
        }
    }
}
