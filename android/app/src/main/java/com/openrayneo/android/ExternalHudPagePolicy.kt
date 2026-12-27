// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Amount of reviewed text per external HUD page, not a firmware font size.
 * These are UTF-16 budgets within the existing 100-unit transport limit. */
internal enum class ExternalHudDensity(val limit: Int, val label: String) {
    SHORT(50, "짧게"), MEDIUM(75, "중간"), STANDARD(100, "기존");
    fun pages(draft: String): List<String> = ExternalHudText.pages(draft, limit)
}

/** Bind an explicit send to the actual reviewed draft, density and page.
 * A delayed key/button event must not select a different page after reflow. */
internal data class ExternalHudPageReview(val draft: String, val density: ExternalHudDensity,
                                          val index: Int, val text: String) {
    fun verified(currentDraft: String, currentDensity: ExternalHudDensity): String? {
        if (draft != currentDraft || density != currentDensity) return null
        val actual = runCatching { density.pages(currentDraft).getOrNull(index) }.getOrNull()
        return actual?.takeIf { it == text && it.length <= density.limit && ExternalHudText.validPage(it) &&
            it.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == it }
    }
}
