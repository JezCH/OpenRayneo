// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** One real route request has to cover all sequential phases, not just the
 * routing engine. Still bounded by the original explicit request/connection,
 * and never an authorization to retry, send a fake fix or change providers. */
internal object NativeRoutePreparationTiming {
    // Allow a cold GNSS acquisition after idle/screen-off without weakening fix quality.
    const val GPS_WAIT_MS = 25_000L
    const val BIND_WAIT_MS = 5_000L
    const val BROUTER_SECONDS = 30
    const val HTTP_TIMEOUT_MS = 7_000
    const val SCHEDULING_MARGIN_MS = 8_000L
    const val TOTAL_MS = GPS_WAIT_MS + BIND_WAIT_MS +
        BROUTER_SECONDS * 1000L + SCHEDULING_MARGIN_MS
    fun deadline(now: Long) = now + TOTAL_MS
}
