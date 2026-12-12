// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** One capture worker publishes actual PCM read progress to the main owner.
 * A positive count includes silence; empty reads are not progress. The
 * service's existing initial-start deadline covers the pre-first-read phase. */
internal class MediaPcmProgress {
    @Volatile private var lastPositiveAt = -1L

    fun received(count: Int, now: Long) {
        if (count > 0) lastPositiveAt = now
    }

    fun stalledAt(now: Long): Boolean {
        val last = lastPositiveAt
        return last >= 0L && now >= last && now - last >= LIMIT_MS
    }

    companion object {
        const val LIMIT_MS = 15_000L
        const val CHECK_MS = 1_000L
    }
}
