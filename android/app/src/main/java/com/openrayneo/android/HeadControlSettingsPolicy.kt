// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Stock groups are written together. Apply only the user's actual edits to
 * the fresh complete device reply, not unchanged values from the old UI. */
internal object HeadControlSettingsPolicy {
    data class Wakeup(val enabled: Boolean, val angle: Int, val crown: Int) {
        fun valid() = angle in 0..90 && crown >= 0
    }
    data class Gestures(val enabled: Boolean, val mode: Int) {
        fun valid() = mode in 0..1
    }

    private fun <T> merge(old: T, wanted: T, fresh: T): T? = when {
        old == wanted -> fresh
        fresh == old || fresh == wanted -> wanted
        else -> null
    }

    fun wakeup(reviewed: Wakeup, requested: Wakeup, fresh: Wakeup): Wakeup? {
        if (!reviewed.valid() || !requested.valid() || !fresh.valid()) return null
        return Wakeup(
            merge(reviewed.enabled, requested.enabled, fresh.enabled) ?: return null,
            merge(reviewed.angle, requested.angle, fresh.angle) ?: return null,
            merge(reviewed.crown, requested.crown, fresh.crown) ?: return null
        )
    }

    fun gestures(reviewed: Gestures, requested: Gestures, fresh: Gestures): Gestures? {
        if (!reviewed.valid() || !requested.valid() || !fresh.valid()) return null
        return Gestures(
            merge(reviewed.enabled, requested.enabled, fresh.enabled) ?: return null,
            merge(reviewed.mode, requested.mode, fresh.mode) ?: return null
        )
    }
}
