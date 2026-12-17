// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Stock Voice Memo 4.2: a text note added in the app is linked to the flagged moment it belongs to. */
internal object MarkerNote {
    const val MAX_CHARS = 200

    /** Collapses whitespace and bounds the note; blank clears it. */
    fun normalize(raw: String): String =
        raw.trim().replace(Regex("\\s+"), " ").take(MAX_CHARS).trim()

    /** The markers with one note replaced, or null when the marker is gone or nothing would change. */
    fun apply(markers: List<NativeRecordingMarker>, markerId: String, raw: String): List<NativeRecordingMarker>? {
        val text = normalize(raw)
        val target = markers.firstOrNull { it.id == markerId } ?: return null
        if (target.content == text) return null
        return markers.map { if (it.id == markerId) it.copy(content = text) else it }
    }
}
