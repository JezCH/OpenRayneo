// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.text.BreakIterator
import java.util.Locale

/** Port the macOS page/highlight contract, rejecting invalid or ambiguous UTF-8 offsets. */
internal data class TeleprompterReadingPosition(val page: Int, val highlight: Int) {
    companion object {
        val beginning = TeleprompterReadingPosition(0, 0)

        fun validated(text: String, page: Any?, highlight: Any?): TeleprompterReadingPosition? {
            val p = page as? Int ?: return null
            val h = highlight as? Int ?: return null
            val total = text.toByteArray(Charsets.UTF_8).size
            if (p < 0 || h < p || h > total) return null
            val clusters = BreakIterator.getCharacterInstance(Locale.KOREAN).apply { setText(text) }
            var start = clusters.first()
            var end = clusters.next()
            var bytes = 0
            var pageFound = p == 0
            var highlightFound = h == 0
            while (end != BreakIterator.DONE && bytes < h) {
                bytes += text.substring(start, end).toByteArray(Charsets.UTF_8).size
                if (bytes == p) pageFound = true
                if (bytes == h) highlightFound = true
                start = end; end = clusters.next()
            }
            return if (pageFound && highlightFound) TeleprompterReadingPosition(p, h) else null
        }
    }
    fun resumable(text: String): Boolean = highlight > 0 && highlight < text.toByteArray(Charsets.UTF_8).size
}
