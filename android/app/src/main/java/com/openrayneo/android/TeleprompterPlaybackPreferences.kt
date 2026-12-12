// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Per-document settings, adapting the existing macOS library to supported Android controls. */
internal data class TeleprompterPlaybackPreferences(val speed: Int = 2, val smartFollow: Boolean = false) {
    init { require(speed in 1..10) { "스크롤 속도는 1~10으로 지정하세요" } }
    companion object {
        fun fromStored(speed: Any?, smartFollow: Any?): TeleprompterPlaybackPreferences =
            TeleprompterPlaybackPreferences((speed as? Int)?.takeIf { it in 1..10 } ?: 2, smartFollow as? Boolean ?: false)
    }
}
