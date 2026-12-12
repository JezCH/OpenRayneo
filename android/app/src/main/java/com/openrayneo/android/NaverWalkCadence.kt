// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** In-memory evidence only. No identifiers, text, positions or instructions exported.
 * Interarrival intervals use elapsedRealtime; notification freshness uses postTime/wall time
 * just as NavigationFeed does. Never extends the existing guidance TTL. */
internal class NaverWalkCadence(private val ttlMs: Long) {
    init { require(ttlMs > 0) }
    private var activeKey: String? = null
    private var callbacks = 0L
    private var recognized = 0L
    private var duplicatePostTimes = 0L
    private var gapsAtLeastTtl = 0L
    private var maxGapMs: Long? = null
    private var staleOrFutureRecognized = 0L
    private var lastCallbackMono: Long? = null
    private var lastPostWall: Long? = null
    private var lastRecognized = false
    private var endReason = "none"

    @Synchronized fun post(key: String, postedWall: Long, nowMono: Long, nowWall: Long, recognizedStep: Boolean) {
        if (activeKey != key) {
            activeKey = key
            callbacks = 0; recognized = 0; duplicatePostTimes = 0; gapsAtLeastTtl = 0
            maxGapMs = null; staleOrFutureRecognized = 0
            lastCallbackMono = null; lastPostWall = null
            lastRecognized = false; endReason = "active"
        }
        lastCallbackMono?.let { previous ->
            if (nowMono >= previous) {
                val gap = nowMono - previous
                maxGapMs = maxOf(maxGapMs ?: 0L, gap)
                if (gap >= ttlMs) gapsAtLeastTtl++
            }
        }
        if (lastPostWall == postedWall) duplicatePostTimes++
        callbacks++
        if (recognizedStep) {
            recognized++
            if (postedWall <= 0 || nowWall < postedWall || nowWall - postedWall >= ttlMs)
                staleOrFutureRecognized++
        }
        lastCallbackMono = nowMono
        lastPostWall = postedWall
        lastRecognized = recognizedStep
    }

    @Synchronized fun end(key: String) {
        if (activeKey == key) { activeKey = null; endReason = "removed-or-terminal" }
    }

    @Synchronized fun disconnect() {
        if (activeKey != null) { activeKey = null; endReason = "listener-disconnected" }
    }

    @Synchronized fun summary(nowMono: Long, nowWall: Long): String {
        val age = lastCallbackMono?.let { if (nowMono >= it) nowMono - it else null }
        val postAge = lastPostWall?.let { if (it > 0 && nowWall >= it) nowWall - it else null }
        val fresh = activeKey != null && lastRecognized && postAge != null && postAge < ttlMs
        return "episode=$endReason ttlMs=$ttlMs callbacks=$callbacks recognized=$recognized " +
            "unrecognized=${callbacks - recognized} duplicatePostTimes=$duplicatePostTimes " +
            "gapsAtLeastTtl=$gapsAtLeastTtl maxGapMs=${maxGapMs ?: -1} " +
            "staleOrFutureRecognized=$staleOrFutureRecognized lastCallbackAgeMs=${age ?: -1} " +
            "lastPostAgeMs=${postAge ?: -1} lastRecognized=$lastRecognized lastCallbackStepFresh=$fresh"
    }
}
