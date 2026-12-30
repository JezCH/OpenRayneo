// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Both display axes share a stock write. Preserve fields the user did not edit
 * from the same fresh complete reply; never replace a conflicting newer edit. */
internal object DisplayPositionPolicy {
    data class Values(val height: Int, val distance: Int) {
        fun valid() = height in 1..6 && distance in 1..3
    }

    fun target(reviewed: Values, requested: Values, fresh: Values): Values? {
        if (!reviewed.valid() || !requested.valid() || !fresh.valid()) return null
        fun choose(old: Int, wanted: Int, now: Int): Int? = when {
            old == wanted -> now
            now == old || now == wanted -> wanted
            else -> null
        }
        return Values(
            choose(reviewed.height, requested.height, fresh.height) ?: return null,
            choose(reviewed.distance, requested.distance, fresh.distance) ?: return null
        )
    }
}
