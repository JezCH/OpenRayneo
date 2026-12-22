// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.sqrt

/** Public Android routing is an anticipated route, not proof of another app's output. */
internal enum class CaptionOutputHint { PRIVATE, AUDIBLE, UNKNOWN }

/** Main-thread capture lifecycle. A retry budget belongs to one playback episode;
 * silent PCM and a successful bind alone never refill it. */
internal class AutomaticPlaybackRecovery {
    private var ready = false
    private var idleSince: Long? = null
    private var quietSince: Long? = null
    private var unavailableSince: Long? = null
    private var failures = 0
    private var retryAt = 0L
    val exhausted get() = failures >= 4
    fun reset() { ready = false; idleSince = null; quietSince = null; unavailableSince = null; failures = 0; retryAt = 0L }
    fun observe(now: Long, playing: Boolean?, providerReady: Boolean) {
        if (!providerReady && unavailableSince == null) unavailableSince = now
        if (providerReady && !ready && unavailableSince?.let { now - it >= 3_000 } == true) { failures = 0; retryAt = 0L }
        if (providerReady) unavailableSince = null
        ready = providerReady
        if (playing == true) {
            quietSince = null
            if (idleSince?.let { now - it >= 5_000 } == true) { failures = 0; retryAt = 0L }
            idleSince = null
        } else {
            if (quietSince == null) quietSince = now
            if (playing == false && idleSince == null) idleSince = now
            if (playing == null) idleSince = null // unknown is not a new playback episode
        }
    }
    fun shouldStart(now: Long, playing: Boolean?) = ready && playing == true && !exhausted && now >= retryAt
    fun idleExpired(now: Long) = quietSince?.let { now - it >= 3_000 } == true
    fun failed(now: Long) {
        failures = (failures + 1).coerceAtMost(4)
        retryAt = now + when (failures) { 1 -> 2_000; 2 -> 8_000; else -> 30_000 }
    }
}

/** One admission lane, not a second recognizer. All samples are mono 16 kHz.
 * The caller serializes access with the ASR input monitor. Energy and route hints
 * are provisional; a matched short waveform is not full echo cancellation. */
internal class AutomaticCaptionInput {
    private val pending = ArrayDeque<FloatArray>()
    private val ambientTail = ArrayDeque<FloatArray>()
    private var pendingSamples = 0
    private var tailSamples = 0
    private var lastCandidate: Long? = null
    private var lastSpeech: Long? = null
    private var lastTailAt = 0L
    private var lastAmbientAt = 0L
    private var lastAmbient = FloatArray(0)
    private var playback = false
    private var playingHint = false
    private var output = CaptionOutputHint.UNKNOWN

    fun hint(playing: Boolean, route: CaptionOutputHint) { playingHint = playing; output = route }
    fun reset() {
        clearPending(); clearTail(); lastSpeech = null; playback = false
        lastAmbient = FloatArray(0); lastAmbientAt = 0L
    }
    private fun clearPending() { pending.clear(); pendingSamples = 0; lastCandidate = null }
    private fun clearTail() { ambientTail.clear(); tailSamples = 0; lastTailAt = 0L }
    private fun energetic(samples: FloatArray, threshold: Double): Boolean {
        if (samples.isEmpty()) return false
        var sum = 0.0
        for (v in samples) sum += v.toDouble() * v
        return sum >= samples.size * threshold * threshold
    }
    private fun expire(now: Long, ambientSpeech: Boolean = false) {
        val last = lastSpeech
        val hold = when {
            output == CaptionOutputHint.PRIVATE && (!playingHint || ambientSpeech) -> 300L
            !playingHint && ambientSpeech -> 450L
            output == CaptionOutputHint.PRIVATE -> 500L
            ambientSpeech -> 650L
            !playingHint -> 650L
            else -> 900L
        }
        if (playback && (last == null || now - last >= hold)) {
            playback = false; lastSpeech = null; clearPending()
        }
    }
    private fun rememberAmbient(samples: FloatArray, now: Long) {
        if (!energetic(samples, 0.008)) return
        lastAmbient = samples.copyOfRange((samples.size - 480).coerceAtLeast(0), samples.size)
        lastAmbientAt = now
    }
    /** During media silence, retain only a short recent ambient prefix. An audible
     * route waits for the echo tail to decay; never replay both full streams. */
    fun admitAmbient(samples: FloatArray, now: Long): List<FloatArray> {
        expire(now, energetic(samples, 0.008))
        if (playback) {
            val guard = if (output == CaptionOutputHint.PRIVATE) 40L else 180L
            if (lastSpeech?.let { now - it >= guard } == true && samples.isNotEmpty()) {
                val tail = samples.copyOfRange((samples.size - 2560).coerceAtLeast(0), samples.size)
                ambientTail.addLast(tail); tailSamples += tail.size; lastTailAt = now
                while (tailSamples > 2560 && ambientTail.size > 1) tailSamples -= ambientTail.removeFirst().size
            } else clearTail()
            return emptyList()
        }
        val result = if (now - lastTailAt <= 300) ambientTail.toMutableList() else mutableListOf()
        clearTail()
        if (samples.isNotEmpty()) result.add(samples)
        rememberAmbient(samples, now)
        return result
    }
    /** Only a strong match against recently admitted mic samples can trim media
     * onset; cap the trim and retain at least 80 ms. Unknown or private routes never trim. */
    private fun trimMatchedOnset(frames: List<FloatArray>, now: Long): List<FloatArray> {
        val mic = lastAmbient
        if (output != CaptionOutputHint.AUDIBLE || mic.size < 160 || now - lastAmbientAt > 220) return frames
        val joined = FloatArray(frames.sumOf { it.size })
        var at = 0
        for (frame in frames) { frame.copyInto(joined, at); at += frame.size }
        val maxTrim = minOf(1280, joined.size - 1280)
        if (maxTrim < mic.size) return frames
        var best = 0.0; var end = 0
        for (offset in 0..(maxTrim - mic.size) step 8) {
            var xy = 0.0; var xx = 0.0; var yy = 0.0; var sx = 0.0; var sy = 0.0; var n = 0
            for (i in mic.indices step 4) {
                val x = mic[i].toDouble(); val y = joined[offset + i].toDouble()
                xy += x * y; xx += x * x; yy += y * y; sx += x; sy += y; n++
            }
            xy -= sx * sy / n; xx -= sx * sx / n; yy -= sy * sy / n
            if (xx <= 0.00001 || yy <= 0.00001) continue
            val score = abs(xy) / sqrt(xx * yy)
            if (score > best) { best = score; end = offset + mic.size }
        }
        return if (best >= 0.90 && end > 0) listOf(joined.copyOfRange(end, joined.size)) else frames
    }
    /** Positive reads (including silence) are not evidence of speech. An onset
     * is submitted at most once; buffered audio is bounded and never persisted. */
    fun admitPlayback(samples: FloatArray, now: Long): List<FloatArray> {
        expire(now)
        if (samples.isEmpty()) return emptyList()
        val speech = energetic(samples, if (playingHint) 0.003 else 0.005)
        if (speech) { lastSpeech = now; clearTail() }
        if (playback) return listOf(samples)
        if (!speech) { clearPending(); return emptyList() }
        if (lastCandidate?.let { now - it > 200L } == true) clearPending()
        lastCandidate = now
        val tail = if (samples.size > 3200) samples.copyOfRange(samples.size - 3200, samples.size) else samples
        pending.addLast(tail); pendingSamples += tail.size
        while (pendingSamples > 3200 && pending.size > 1) pendingSamples -= pending.removeFirst().size
        val onset = if (playingHint && output == CaptionOutputHint.PRIVATE) 800 else if (playingHint) 1600 else 2400
        if (pendingSamples < onset) return emptyList()
        playback = true
        val result = trimMatchedOnset(pending.toList(), now)
        clearPending(); clearTail()
        return result
    }
}
