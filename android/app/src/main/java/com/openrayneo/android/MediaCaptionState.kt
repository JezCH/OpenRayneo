// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

internal enum class MediaCaptionScope { YOUTUBE, ALL_MEDIA }
internal enum class MediaCaptionBackend { PROJECTION, SHIZUKU }
internal enum class KoreanMediaModel(val engine: String?, val label: String) {
    DEFAULT(null, "기존 모델"), FAST("stream72", "Zipformer 72M · 실험"), ACCURATE("stream174", "Zipformer 174M · 실험")
}
internal data class MediaCaptionOptions(val scope: MediaCaptionScope = MediaCaptionScope.ALL_MEDIA, val language: String = "auto",
                                        val translateToKorean: Boolean = true,
                                        val backend: MediaCaptionBackend = MediaCaptionBackend.PROJECTION,
                                        val koreanModel: KoreanMediaModel = KoreanMediaModel.DEFAULT,
                                        val twoPass: Boolean = false,
                                        val enhancePlayback: Boolean = true) {
    init {
        require(language in setOf("auto", "en", "ja", "zh", "ko"))
        require(koreanModel == KoreanMediaModel.DEFAULT || (language == "ko" && !translateToKorean) || (language == "auto" && !twoPass))
        require(!twoPass || (language == "auto" && translateToKorean))
    }
}
internal enum class MediaCapturePhase { IDLE, STARTING, CAPTURING, STOPPING, ERROR }
internal data class MediaCaptionState(
    val phase: MediaCapturePhase = MediaCapturePhase.IDLE,
    val id: String? = null,
    val options: MediaCaptionOptions = MediaCaptionOptions(),
    val detail: String = "미디어 자막 꺼짐",
    val samples: Long = 0,
    val dropped: Long = 0,
    val rms: Double = 0.0,
    val firstPcmMs: Long? = null,
    val heardNonzero: Boolean = false,
    // A matching subtitle peer ended this attempt; backend failures still win.
    val peerCloseRequested: Boolean = false,
    // Accepted phone playback page ended at peer with unknown cause; this
    // remains distinct from user stop, reason-1 close and backend error.
    val peerInterruptedReason: Int? = null,
) {
    val busy get() = phase in setOf(MediaCapturePhase.STARTING, MediaCapturePhase.CAPTURING, MediaCapturePhase.STOPPING)
}
