// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** The audited upstream share activity only; this is not a cloud API or an execution receipt. */
internal object MuseManualHandoffPolicy {
    const val PACKAGE = "ai.muse.gadgeteverywhere"
    const val ACTIVITY = "$PACKAGE.ShareActivity"
    const val MAX_CHARS = 4000

    fun valid(text: String): Boolean {
        if (text.length > MAX_CHARS || text.isBlank()) return false
        var i = 0
        while (i < text.length) {
            val c = text[i++]
            if (c.isHighSurrogate()) {
                if (i == text.length || !text[i++].isLowSurrogate()) return false
            } else if (c.isLowSurrogate() || (c.isISOControl() && c !in "\n\r\t")) return false
        }
        return true
    }

    fun reviewed(snapshot: String, current: String): String? =
        snapshot.takeIf { it == current && valid(it) }
}
