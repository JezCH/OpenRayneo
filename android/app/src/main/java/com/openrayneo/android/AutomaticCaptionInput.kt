// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android
import java.util.ArrayDeque

/**
 * One admission lane, not a second recognizer. All samples are mono 16 kHz.
 * Positive PCM reads (including silence) are not evidence of speech.
 * Energy and a playback hint are deliberately provisional: neither is a
 * speaker classifier. Never infer an active output route from connected devices.
 * The caller serializes access with the ASR input monitor.
 */
internal class AutomaticCaptionInput {
    private val pending = ArrayDeque<FloatArray>()
    private var pendingSamples = 0
    private var lastCandidate: Long? = null
    private var lastSpeech: Long? = null
    private var playback = false
    private var playingHint = false

    fun hint(playing: Boolean) { playingHint = playing }

    fun reset() {
        pending.clear()
        pendingSamples = 0
        lastCandidate = null
        lastSpeech = null
        playback = false
    }

    private fun energetic(samples: FloatArray, threshold: Double): Boolean {
        if (samples.isEmpty()) return false
        var sum = 0.0
        for (v in samples) sum += v.toDouble() * v
        return sum >= samples.size * threshold * threshold
    }

    private fun expire(now: Long, ambientSpeech: Boolean = false) {
        val last = lastSpeech
        val hold = when {
            !playingHint && ambientSpeech -> 400L
            ambientSpeech -> 650L
            !playingHint -> 600L
            else -> 900L
        }
        if (playback && (last == null || now - last >= hold)) reset()
    }

    /** No media callback is required to return to ambient after a stall. */
    fun admitAmbient(samples: FloatArray, now: Long): Boolean {
        expire(now, energetic(samples, 0.008))
        return !playback
    }

    /** Empty means intentional suppression, not capture failure. Buffered
     * onset is admitted at most once, and only after actual energetic PCM. */
    fun admitPlayback(samples: FloatArray, now: Long): List<FloatArray> {
        expire(now)
        if (samples.isEmpty()) return emptyList()
        val speech = energetic(samples, if (playingHint) 0.003 else 0.005)
        if (speech) lastSpeech = now
        if (playback) return listOf(samples)
        if (!speech) {
            pending.clear(); pendingSamples = 0; lastCandidate = null
            return emptyList()
        }
        if (lastCandidate?.let { now - it > 200L } == true) {
            pending.clear(); pendingSamples = 0
        }
        lastCandidate = now
        // Hard bound even if a capture provider returns an unusually large frame.
        val tail = if (samples.size > 3200) samples.copyOfRange(samples.size - 3200, samples.size) else samples
        pending.addLast(tail); pendingSamples += tail.size
        while (pendingSamples > 3200 && pending.size > 1) pendingSamples -= pending.removeFirst().size
        if (pendingSamples < (if (playingHint) 1600 else 2400)) return emptyList()
        playback = true
        val result = pending.toList()
        pending.clear(); pendingSamples = 0
        return result
    }
}
