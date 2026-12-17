// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * Stock Live Captions / Translation "Auto-clear": the glasses screen is cleared after a set time
 * without new speech. Pure timing policy; the owner supplies a monotonic clock and a seconds setting (0 = keep).
 */
internal class CaptionIdleClear {
    private var lastShownAt = -1L
    private var cleared = false

    /** Any caption text (partial or final) just went to the glasses. */
    fun shown(now: Long) { lastShownAt = now; cleared = false }

    fun reset() { lastShownAt = -1L; cleared = false }

    /** True once per quiet period; call [fired] after the screen was actually cleared. */
    fun due(now: Long, seconds: Int): Boolean =
        seconds > 0 && lastShownAt >= 0 && !cleared && now >= lastShownAt && now - lastShownAt >= seconds * 1000L

    fun fired() { cleared = true }

    companion object {
        const val KEY = "captionClearSeconds"
        const val MAX_SECONDS = 3600
        fun seconds(raw: Int): Int = raw.coerceIn(0, MAX_SECONDS)
    }
}
