// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * What the selected realtime caption request still needs before it may start.
 *
 * The caption screen used to read every blocking reason as the same thing: any
 * reason at all — a missing recording permission, Shizuku, a model this request
 * cannot run without, the phone-local translation server, a busy recorder —
 * exposed the existing glasses prompt's save/stop action. Pressing it closed the
 * user's current prompt even when the selected request could not start
 * afterwards, and `BridgeService` accepted the press because it only re-checked
 * who owned the prompt, not whether that request was ready.
 *
 * This policy keeps the request's own preparation boundary in one place, so the
 * screen and the release path in `BridgeService` judge it from the same facts:
 * an owned prompt is released only for a request whose preparation is complete.
 * It decides nothing else — Android consent, the peer ACK/drain handshake and
 * the manual start stay where they are, and nothing here starts or stops a
 * session.
 *
 * Pure Kotlin without Android types: every fact is passed in, so the whole
 * matrix is verified offline without a device.
 */
internal object MediaCaptionStartPolicy {

    /** One unmet, request-owned step; [label] is the guidance shown for it. */
    data class Requirement(val kind: Kind, val label: String)

    enum class Kind {
        /** The glasses link itself is not ready. */
        LINK,
        /** A model this request needs is still downloading. */
        MODEL_DOWNLOAD,
        /** A model this request cannot start without is absent. */
        MODEL_INSTALL,
        /** The recording permission the playback capture needs (media requests only). */
        AUDIO_PERMISSION,
        /** The chosen no-screen-sharing backend has no working permission. */
        SHIZUKU,
        /** The separately configured phone-local translation server (glasses microphone only). */
        LOCAL_TRANSLATION,
    }

    /** The on-device models this media request cannot start without, decided by
     *  the same engine policy that later runs it. */
    data class Models(val tagged: Boolean, val koreanPreview: Boolean, val nemotron: Boolean)

    /** Media-only facts: Android consent, the capture backend, and model files. */
    data class Media(
        val audioGranted: Boolean,
        val backend: MediaCaptionBackend,
        val shizukuReady: Boolean,
        val shizukuDetail: String,
        val models: Models,
        val taggedInstalled: Boolean,
        val koreanPreviewInstalled: Boolean,
        val nemotronInstalled: Boolean,
    )

    data class Preparation(
        val linked: Boolean,
        val downloading: Boolean = false,
        val media: Media? = null,
        val localTranslationRequired: Boolean = false,
        val localTranslationReady: Boolean = true,
    )

    /** Mirrors the engine choice a media start makes: the automatic language-tagged
     *  path needs SenseVoice, an explicit Korean streaming model needs its own
     *  file, and the two-pass mode needs Nemotron. */
    fun models(options: MediaCaptionOptions) = Models(
        tagged = SpeechEnginePolicy.requiresTaggedCaption(options.language, options.translateToKorean,
            options.twoPass, options.koreanModel != KoreanMediaModel.DEFAULT),
        koreanPreview = options.koreanModel != KoreanMediaModel.DEFAULT,
        nemotron = options.twoPass,
    )

    /** The first request-owned step still missing, in the order the screen shows
     *  it, or null when this request is prepared. Android consent and the glasses
     *  display are deliberately not part of it. */
    fun unmet(preparation: Preparation): Requirement? {
        if (!preparation.linked) return Requirement(Kind.LINK, "먼저 안경을 완전히 연결하세요")
        if (preparation.downloading) return Requirement(Kind.MODEL_DOWNLOAD, "선택한 음성 모델을 내려받는 중입니다")
        preparation.media?.let { media ->
            if (!media.audioGranted) return Requirement(Kind.AUDIO_PERMISSION, "먼저 오디오 권한을 별도로 허용하세요")
            if (media.backend == MediaCaptionBackend.SHIZUKU && !media.shizukuReady)
                return Requirement(Kind.SHIZUKU, media.shizukuDetail)
            missingModel(media)?.let { return it }
        }
        if (preparation.localTranslationRequired && !preparation.localTranslationReady)
            return Requirement(Kind.LOCAL_TRANSLATION, "저장된 로컬 번역 모델 연결을 먼저 확인하세요")
        return null
    }

    /** An owned glasses prompt may be released only for a request that is itself
     *  prepared right now; the release never stands in for a missing step. */
    fun mayReleasePrompt(preparation: Preparation): Boolean = unmet(preparation) == null

    private fun missingModel(media: Media): Requirement? = when {
        media.models.tagged && !media.taggedInstalled ->
            Requirement(Kind.MODEL_INSTALL, "자동 언어 감지·한국어 번역용 SenseVoice 모델을 먼저 준비하세요")
        media.models.koreanPreview && !media.koreanPreviewInstalled ->
            Requirement(Kind.MODEL_INSTALL, "선택한 한국어 스트리밍 모델을 먼저 준비하세요")
        media.models.nemotron && !media.nemotronInstalled ->
            Requirement(Kind.MODEL_INSTALL, "고속 2단계 인식용 Nemotron 모델을 먼저 준비하세요")
        else -> null
    }
}
