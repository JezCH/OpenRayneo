// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The caption screen may release an existing glasses prompt only for a request
 * that is itself prepared. These tests pin every step of that boundary, and the
 * order in which an unmet one is reported, without Android or a device.
 */
class MediaCaptionStartPolicyTest {

    private val shizukuOffline = "Shizuku 서비스가 실행되지 않았습니다."

    private fun media(
        audioGranted: Boolean = true,
        backend: MediaCaptionBackend = MediaCaptionBackend.PROJECTION,
        shizukuReady: Boolean = true,
        models: MediaCaptionStartPolicy.Models = MediaCaptionStartPolicy.Models(false, false, false),
        taggedInstalled: Boolean = true,
        koreanPreviewInstalled: Boolean = true,
        nemotronInstalled: Boolean = true,
    ) = MediaCaptionStartPolicy.Media(audioGranted, backend, shizukuReady, shizukuOffline,
        models, taggedInstalled, koreanPreviewInstalled, nemotronInstalled)

    private fun linkedPreparation() = MediaCaptionStartPolicy.Preparation(linked = true)

    private fun mediaPreparation(
        downloading: Boolean = false,
        media: MediaCaptionStartPolicy.Media = media(),
    ) = MediaCaptionStartPolicy.Preparation(linked = true, downloading = downloading, media = media)

    @Test
    fun preparedMediaRequestHasNothingMissing() {
        val preparation = mediaPreparation()
        assertNull(MediaCaptionStartPolicy.unmet(preparation))
        assertTrue(MediaCaptionStartPolicy.mayReleasePrompt(preparation))
    }

    @Test
    fun unlinkedRequestIsReportedFirst() {
        val preparation = mediaPreparation(media = media(audioGranted = false, backend = MediaCaptionBackend.SHIZUKU,
            shizukuReady = false, models = MediaCaptionStartPolicy.Models(true, true, true),
            taggedInstalled = false, koreanPreviewInstalled = false, nemotronInstalled = false))
            .copy(linked = false)
        val unmet = MediaCaptionStartPolicy.unmet(preparation)
        assertEquals(MediaCaptionStartPolicy.Kind.LINK, unmet?.kind)
        assertEquals("먼저 안경을 완전히 연결하세요", unmet?.label)
        assertFalse(MediaCaptionStartPolicy.mayReleasePrompt(preparation))
    }

    @Test
    fun recordingPermissionIsRequestPreparationAndNeverReleasesThePrompt() {
        val preparation = mediaPreparation(media = media(audioGranted = false))
        val unmet = MediaCaptionStartPolicy.unmet(preparation)
        assertEquals(MediaCaptionStartPolicy.Kind.AUDIO_PERMISSION, unmet?.kind)
        assertEquals("먼저 오디오 권한을 별도로 허용하세요", unmet?.label)
        assertFalse(MediaCaptionStartPolicy.mayReleasePrompt(preparation))
    }

    @Test
    fun shizukuUsesItsOwnDetailAndBlocksTheRelease() {
        val preparation = mediaPreparation(media = media(backend = MediaCaptionBackend.SHIZUKU, shizukuReady = false))
        val unmet = MediaCaptionStartPolicy.unmet(preparation)
        assertEquals(MediaCaptionStartPolicy.Kind.SHIZUKU, unmet?.kind)
        assertEquals(shizukuOffline, unmet?.label)
        assertFalse(MediaCaptionStartPolicy.mayReleasePrompt(preparation))
    }

    @Test
    fun androidConsentBackendIgnoresShizukuState() {
        val preparation = mediaPreparation(media = media(backend = MediaCaptionBackend.PROJECTION, shizukuReady = false))
        assertNull(MediaCaptionStartPolicy.unmet(preparation))
        assertTrue(MediaCaptionStartPolicy.mayReleasePrompt(preparation))
    }

    @Test
    fun downloadInProgressBlocksBeforeEveryOtherMediaStep() {
        val preparation = mediaPreparation(downloading = true,
            media = media(audioGranted = false, backend = MediaCaptionBackend.SHIZUKU, shizukuReady = false))
        val unmet = MediaCaptionStartPolicy.unmet(preparation)
        assertEquals(MediaCaptionStartPolicy.Kind.MODEL_DOWNLOAD, unmet?.kind)
        assertEquals("선택한 음성 모델을 내려받는 중입니다", unmet?.label)
        assertFalse(MediaCaptionStartPolicy.mayReleasePrompt(preparation))
    }

    @Test
    fun automaticLanguageDetectionWithoutSenseVoiceIsPreparation() {
        // The request that starts a media session in auto language with Korean
        // translation cannot run without the language-tagged model.
        val options = MediaCaptionOptions(language = "auto", translateToKorean = true)
        val preparation = mediaPreparation(media = media(
            models = MediaCaptionStartPolicy.models(options), taggedInstalled = false))
        val unmet = MediaCaptionStartPolicy.unmet(preparation)
        assertEquals(MediaCaptionStartPolicy.Kind.MODEL_INSTALL, unmet?.kind)
        assertEquals("자동 언어 감지·한국어 번역용 SenseVoice 모델을 먼저 준비하세요", unmet?.label)
        assertFalse(MediaCaptionStartPolicy.mayReleasePrompt(preparation))
    }

    @Test
    fun installedLanguageDetectionModelClearsTheStep() {
        val options = MediaCaptionOptions(language = "auto", translateToKorean = true)
        val preparation = mediaPreparation(media = media(models = MediaCaptionStartPolicy.models(options)))
        assertNull(MediaCaptionStartPolicy.unmet(preparation))
    }

    @Test
    fun selectedKoreanStreamingModelIsRequiredForItsLanguage() {
        val options = MediaCaptionOptions(language = "ko", translateToKorean = false,
            koreanModel = KoreanMediaModel.FAST)
        val models = MediaCaptionStartPolicy.models(options)
        assertTrue(models.koreanPreview)
        assertFalse(models.tagged)
        val unmet = MediaCaptionStartPolicy.unmet(mediaPreparation(media = media(
            models = models, koreanPreviewInstalled = false)))
        assertEquals(MediaCaptionStartPolicy.Kind.MODEL_INSTALL, unmet?.kind)
        assertEquals("선택한 한국어 스트리밍 모델을 먼저 준비하세요", unmet?.label)
    }

    @Test
    fun twoPassNeedsNemotron() {
        val options = MediaCaptionOptions(language = "auto", translateToKorean = true, twoPass = true)
        val models = MediaCaptionStartPolicy.models(options)
        assertTrue(models.nemotron)
        val unmet = MediaCaptionStartPolicy.unmet(mediaPreparation(media = media(
            models = models, taggedInstalled = true, nemotronInstalled = false)))
        assertEquals(MediaCaptionStartPolicy.Kind.MODEL_INSTALL, unmet?.kind)
        assertEquals("고속 2단계 인식용 Nemotron 모델을 먼저 준비하세요", unmet?.label)
    }

    @Test
    fun fixedLanguagesAndKoreanOriginalNeedNoTaggedModel() {
        listOf(
            MediaCaptionOptions(language = "en", translateToKorean = true),
            MediaCaptionOptions(language = "ja", translateToKorean = true),
            MediaCaptionOptions(language = "zh", translateToKorean = true),
            MediaCaptionOptions(language = "ko", translateToKorean = false),
        ).forEach { options ->
            val models = MediaCaptionStartPolicy.models(options)
            assertFalse(options.language, models.tagged)
            assertFalse(options.language, models.koreanPreview)
            assertFalse(options.language, models.nemotron)
            assertNull(options.language, MediaCaptionStartPolicy.unmet(mediaPreparation(
                media = media(models = models, taggedInstalled = false,
                    koreanPreviewInstalled = false, nemotronInstalled = false))))
        }
    }

    @Test
    fun phoneLocalTranslationServerIsRequiredOnlyForTheGlassesMicrophone() {
        val missing = MediaCaptionStartPolicy.Preparation(linked = true,
            localTranslationRequired = true, localTranslationReady = false)
        val unmet = MediaCaptionStartPolicy.unmet(missing)
        assertEquals(MediaCaptionStartPolicy.Kind.LOCAL_TRANSLATION, unmet?.kind)
        assertEquals("저장된 로컬 번역 모델 연결을 먼저 확인하세요", unmet?.label)
        assertFalse(MediaCaptionStartPolicy.mayReleasePrompt(missing))

        assertNull(MediaCaptionStartPolicy.unmet(missing.copy(localTranslationReady = true)))
        // The bundled translation route prepares on start, so readiness is not a
        // preparation step there, and media requests never consult this flag.
        assertNull(MediaCaptionStartPolicy.unmet(linkedPreparation().copy(
            localTranslationRequired = false, localTranslationReady = false)))
        assertNull(MediaCaptionStartPolicy.unmet(mediaPreparation().copy(
            localTranslationRequired = false, localTranslationReady = false)))
    }

    @Test
    fun audioPermissionDecidesTheStepBeforeShizukuAndModels() {
        val audioAndShizuku = mediaPreparation(media = media(audioGranted = false,
            backend = MediaCaptionBackend.SHIZUKU, shizukuReady = false,
            models = MediaCaptionStartPolicy.Models(true, false, false), taggedInstalled = false))
        assertEquals(MediaCaptionStartPolicy.Kind.AUDIO_PERMISSION,
            MediaCaptionStartPolicy.unmet(audioAndShizuku)?.kind)

        val shizukuAndModel = mediaPreparation(media = media(backend = MediaCaptionBackend.SHIZUKU,
            shizukuReady = false, models = MediaCaptionStartPolicy.Models(true, false, false),
            taggedInstalled = false))
        assertEquals(MediaCaptionStartPolicy.Kind.SHIZUKU, MediaCaptionStartPolicy.unmet(shizukuAndModel)?.kind)
    }

    @Test
    fun everyMissingStepDeniesThePromptReleaseAndOnlyAPreparedRequestAllowsIt() {
        val variants = listOf(
            mediaPreparation().copy(linked = false),
            mediaPreparation(downloading = true),
            mediaPreparation(media = media(audioGranted = false)),
            mediaPreparation(media = media(backend = MediaCaptionBackend.SHIZUKU, shizukuReady = false)),
            mediaPreparation(media = media(models = MediaCaptionStartPolicy.Models(true, false, false), taggedInstalled = false)),
            mediaPreparation(media = media(models = MediaCaptionStartPolicy.Models(false, true, false), koreanPreviewInstalled = false)),
            mediaPreparation(media = media(models = MediaCaptionStartPolicy.Models(false, false, true), nemotronInstalled = false)),
            MediaCaptionStartPolicy.Preparation(linked = true, localTranslationRequired = true, localTranslationReady = false),
        )
        variants.forEach { preparation ->
            assertFalse(preparation.toString(), MediaCaptionStartPolicy.mayReleasePrompt(preparation))
            assertEquals(preparation.toString(), MediaCaptionStartPolicy.unmet(preparation) == null,
                MediaCaptionStartPolicy.mayReleasePrompt(preparation))
        }
        assertTrue(MediaCaptionStartPolicy.mayReleasePrompt(mediaPreparation()))
    }

    @Test
    fun missingKoreanPreviewIsNotReportedWhenTheDefaultModelIsSelected() {
        val options = MediaCaptionOptions(language = "auto", translateToKorean = true)
        val models = MediaCaptionStartPolicy.models(options)
        assertFalse(options.koreanModel.name, models.koreanPreview)
        assertNull(MediaCaptionStartPolicy.unmet(mediaPreparation(media = media(
            models = models, koreanPreviewInstalled = false))))
    }

    @Test
    fun everyKindIsReachableAndDistinct() {
        val requirements = listOf(
            mediaPreparation().copy(linked = false),
            mediaPreparation(downloading = true),
            mediaPreparation(media = media(audioGranted = false)),
            mediaPreparation(media = media(backend = MediaCaptionBackend.SHIZUKU, shizukuReady = false)),
            mediaPreparation(media = media(models = MediaCaptionStartPolicy.Models(true, false, false), taggedInstalled = false)),
            MediaCaptionStartPolicy.Preparation(linked = true, localTranslationRequired = true, localTranslationReady = false),
        ).map { MediaCaptionStartPolicy.unmet(it) }
        assertEquals(MediaCaptionStartPolicy.Kind.entries.toSet(), requirements.mapNotNull { it?.kind }.toSet())
        assertTrue(requirements.all { it != null })
    }
}
