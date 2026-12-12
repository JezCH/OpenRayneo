// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Promotion is opt-in and uses only an installed local recognizer. */
internal object NativeDualCaptionPolicy {
    private val korean = setOf(SpeechEnginePolicy.KOREAN_STREAM, SpeechEnginePolicy.KOREAN_STREAM_72, SpeechEnginePolicy.KOREAN_STREAM_174)
    fun engine(saved: String, koreanOnly: Boolean, available: SpeechEnginePolicy.Availability): String? {
        if (koreanOnly && saved in korean && available.installed(saved)) return saved
        if (saved == SpeechEnginePolicy.SENSEVOICE_LEGACY && available.installed(saved)) return saved
        if (available.installed(SpeechEnginePolicy.NEMOTRON)) return SpeechEnginePolicy.NEMOTRON
        if (koreanOnly && available.installed(SpeechEnginePolicy.KOREAN_STREAM)) return SpeechEnginePolicy.KOREAN_STREAM
        return null
    }
}
