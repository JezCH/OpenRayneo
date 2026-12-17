// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.util.Locale

/** Call-state hints for metadata-only rendering, not a permission or ongoing-event exemption. */
internal object CallNotificationSignal {
    private fun normalized(value: String?) = value.orEmpty().trim().lowercase(Locale.ROOT)

    fun matches(category: String?, packageName: String?, channelId: String?): Boolean =
        normalized(category) == "call" ||
            "incallui" in normalized(packageName) ||
            normalized(channelId) == "ongoing_call"
}
