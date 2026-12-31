// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Preview text is uncommitted and never treated as a completed answer. */
internal object HintStreamPolicy {
    const val MAX_CHARS = 240
    fun preview(text: String): String? {
        val value = text.trim()
        if (value.length !in 2..MAX_CHARS || value.equals("PASS", ignoreCase = true) ||
            value.firstOrNull() in setOf('[', '{', '`')) return null
        if (value.last().isHighSurrogate()) return null
        return value
    }
    /** Only a bounded prefix, never the response accumulator used for terminal decoding.
     * Reject a control/JSON/PASS prefix permanently; do not expose raw token fragments. */
    class Prefix {
        private val text = StringBuilder()
        private var sealed = false
        private var last = ""
        private data class Part(val id: String, val output: Int, val content: Int)
        private var part: Part? = null
        private var lastSequence = -1
        fun stop() { sealed = true }
        fun append(delta: String, itemId: String?, outputIndex: Int?, contentIndex: Int?, sequence: Int?): String? {
            if (sealed) return null
            if (itemId.isNullOrBlank() || itemId.length > 256 || outputIndex == null || outputIndex < 0 ||
                contentIndex == null || contentIndex < 0 || sequence == null || sequence <= lastSequence) {
                stop(); return null
            }
            val current = Part(itemId, outputIndex, contentIndex)
            if (part != null && part != current) { stop(); return null }
            part = current
            lastSequence = sequence
            if (delta.isEmpty()) return null
            text.append(delta.take(MAX_CHARS - text.length))
            val value = text.toString().trimStart()
            if (value.firstOrNull() in setOf('[', '{', '`') || value.startsWith("PASS", ignoreCase = true) ||
                value.any { it.isISOControl() && it != '\n' && it != '\t' }) {
                sealed = true
                return null
            }
            if (text.length >= MAX_CHARS) sealed = true
            // A delta may split a supplementary Unicode character. A trailing high
            // surrogate waits for the next delta; a malformed interior seals the preview.
            var index = 0
            while (index < text.length) {
                val ch = text[index++]
                if (ch.isHighSurrogate()) {
                    if (index == text.length) return null
                    if (!text[index++].isLowSurrogate()) { sealed = true; return null }
                } else if (ch.isLowSurrogate()) { sealed = true; return null }
            }
            if ("PASS".startsWith(value, ignoreCase = true)) return null
            val candidate = preview(text.toString()) ?: return null
            if (candidate == last) return null
            last = candidate
            return candidate
        }
    }
    class Gate {
        private var last = ""
        private var lastAt = Long.MIN_VALUE
        fun accept(text: String, now: Long): String? {
            val value = preview(text) ?: return null
            if (value == last || (lastAt != Long.MIN_VALUE && now - lastAt < 200L)) return null
            last = value; lastAt = now
            return value
        }
    }
}
