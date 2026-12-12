// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject

/**
 * Which speech engine runs, decided without Android and without a model file.
 *
 * The default path is on-device and non-Chinese (blueprint §6.4 rule 4):
 *  - Korean streaming zipformer is the everyday engine and the only default,
 *  - NVIDIA Nemotron is the multilingual on-device engine for Korean/English,
 *  - Gemini 3.5 transcribe-live is the cloud lane when the user has entered a free API key,
 *  - SenseVoice (Alibaba) is **never chosen automatically**, only kept when the user saved it,
 *  - the old Bailian/DashScope cloud lane is gone: its id no longer reaches any endpoint and a
 *    stored `cloud` resolves to the Korean on-device engine.
 *
 * A language that no non-Chinese engine covers (Japanese, Chinese captions without Nemotron or
 * Gemini) fails closed with the requirement instead of silently using a Chinese model.
 */
internal object SpeechEnginePolicy {
    const val KOREAN_STREAM = "stream"
    const val KOREAN_STREAM_72 = "stream72"
    const val KOREAN_STREAM_174 = "stream174"
    const val NEMOTRON = "nemotron"
    const val GEMINI = "gemini"
    const val SENSEVOICE_LEGACY = "local"

    /** Engines this app can run. Anything else (including the removed `cloud`) resolves to Korean. */
    private val KNOWN = setOf(KOREAN_STREAM, KOREAN_STREAM_72, KOREAN_STREAM_174, NEMOTRON, GEMINI, SENSEVOICE_LEGACY)

    /** On-device engines the user can pick, mapped to the registry speech ids. */
    private val DEVICE_ENGINES = mapOf(
        KOREAN_STREAM to "zipformer-ko",
        KOREAN_STREAM_72 to "zipformer-ko-72m",
        KOREAN_STREAM_174 to "zipformer-ko-174m",
        NEMOTRON to "nemotron-multilingual",
        SENSEVOICE_LEGACY to "sensevoice"
    )

    data class Availability(val installed: Set<String>, val geminiKey: Boolean = false) {
        fun installed(engine: String) = DEVICE_ENGINES[engine]?.let { it in installed } == true
    }

    /** An explicit native-question override is local Korean only. Blank inherits the common
     * setting; it never silently selects a cloud engine or changes caption/record settings. */
    const val NATIVE_ENGINE_KEY = "nativeAsrEngine"
    const val NATIVE_VOCABULARY_KEY = "nativeAsrVocabulary"
    val nativeOverrides = listOf(KOREAN_STREAM, KOREAN_STREAM_72, KOREAN_STREAM_174)

    /** Explicit opt-in only; the Korean trial models already use modified beam search. */
    fun nativeVocabulary(config: JSONObject): List<String> {
        val selected = nativeOverride(config.optString(NATIVE_ENGINE_KEY)) ?: return emptyList()
        if (!experimentalKorean(selected) || engine(config.optString("asrEngine")) != selected) return emptyList()
        return runCatching { parseNativeVocabulary(config.optString(NATIVE_VOCABULARY_KEY)) }.getOrDefault(emptyList())
    }

    fun parseNativeVocabulary(raw: String): List<String> {
        require(raw.length <= 1500) { "인식 강화 용어는 최대 24개입니다" }
        val terms = raw.lineSequence().map {
            java.text.Normalizer.normalize(it.trim(), java.text.Normalizer.Form.NFC)
                .replace(Regex("[ \\t]+"), " ")
        }.filter { it.isNotEmpty() }.distinct().toList()
        require(terms.size <= 24 && terms.all { term ->
            term.matches(Regex("[가-힣]+(?: [가-힣]+)*")) && term.count { it != ' ' } in 2..24
        }) { "한 줄에 한 용어씩, 한글 2~24음절로 최대 24개를 입력하세요" }
        return terms
    }

    /** v2.0.1 cjkchar splits UTF-8 characters and ignores ordinary whitespace.
     * Encode the actual SentencePiece word boundary as ▁, and send only whole
     * phrases whose every token was present when the recognizer was loaded.
     * No user-supplied slash, score syntax or special token reaches native code. */
    fun nativeHotwords(terms: List<String>, vocabulary: Set<String>): String {
        if ("▁" !in vocabulary) return ""
        return terms.mapNotNull { term ->
            val encoded = "▁" + term.replace(' ', '▁')
            encoded.takeIf { candidate -> candidate.all { it.toString() in vocabulary } }
        }.joinToString("/") { "$it :0.5" }
    }
    fun nativeOverride(saved: String): String? = saved.trim().takeIf { it in nativeOverrides }
    fun nativeConfig(config: JSONObject): JSONObject {
        val selected = nativeOverride(config.optString(NATIVE_ENGINE_KEY)) ?: return config
        return JSONObject(config.toString()).put("asrEngine", selected).put("asrLanguage", "ko")
    }

    /** Only a new native capture is subject to readiness; an existing native session
     * continues on its own captured model. This must run before a recording handoff. */
    fun blocksNativeStart(saved: String, existingNative: Boolean, ready: (String) -> Boolean): Boolean {
        val selected = nativeOverride(saved) ?: return false
        return !existingNative && !ready(selected)
    }

    /** A blank setting is Korean streaming, a runnable saved engine is kept, anything else is Korean. */
    fun engine(saved: String): String {
        val trimmed = saved.trim()
        return if (trimmed in KNOWN) trimmed else KOREAN_STREAM
    }

    /** A stored value that is not an engine this app runs (the removed `cloud` id), or null. */
    fun replaced(saved: String): String? = saved.trim().takeIf { it.isNotEmpty() && it !in KNOWN }

    fun deviceEngineId(engine: String): String? = DEVICE_ENGINES[engine.trim()]

    fun experimentalKorean(engine: String) = engine in setOf(KOREAN_STREAM_72, KOREAN_STREAM_174)
    fun koreanOnly(engine: String) = engine == KOREAN_STREAM || experimentalKorean(engine)

    /** True when the engine needs no download and no key. */
    fun onDevice(engine: String, available: Availability) = available.installed(engine)

    /**
     * Korean + English interpretation needs a bilingual engine: Nemotron on device, then the
     * Gemini cloud lane, then a Nemotron download request. SenseVoice is never auto-selected.
     */
    fun bilingualEngine(saved: String, available: Availability): String {
        val engine = engine(saved)
        // The new explicit local comparison choices never opt into cloud ASR.
        // A bilingual operation requires a multilingual local model instead.
        if (experimentalKorean(engine)) return NEMOTRON
        if (engine != KOREAN_STREAM) return engine
        return when {
            available.installed(NEMOTRON) -> NEMOTRON
            available.geminiKey -> GEMINI
            else -> NEMOTRON
        }
    }

    /**
     * Captions for one language. [koreanModel] is the user's explicit Korean-only choice; an
     * explicitly saved legacy engine is respected. Everything automatic goes non-Chinese.
     */
    // Only the existing SenseVoice callback path supplies authoritative language
    // tags for automatic Korean translation and automatic two-pass/preview correction.
    fun requiresTaggedCaption(language: String, translateToKorean: Boolean,
                              twoPass: Boolean, explicitPreview: Boolean): Boolean =
        language == "auto" && (translateToKorean || twoPass || explicitPreview)

    fun captionEngine(language: String, available: Availability, koreanModel: String? = null): String {
        if (language == "ko") return koreanModel ?: when {
            available.installed(KOREAN_STREAM) -> KOREAN_STREAM
            available.installed(NEMOTRON) -> NEMOTRON
            available.geminiKey -> GEMINI
            else -> KOREAN_STREAM
        }
        return when (language) {
            // English: Nemotron already covers en-US; the cloud lane is the fallback.
            "en" -> when {
                available.installed(NEMOTRON) -> NEMOTRON
                available.geminiKey -> GEMINI
                else -> NEMOTRON
            }
            // Japanese/Chinese and automatic detection need a multilingual engine. Only the
            // Gemini transcription lane and Nemotron qualify without a Chinese model.
            else -> when {
                available.geminiKey -> GEMINI
                available.installed(NEMOTRON) -> NEMOTRON
                else -> GEMINI
            }
        }
    }

    /** Why [engine] cannot run yet, or null when it can. Kept next to the decision it explains. */
    fun requirement(engine: String, available: Availability): String? =
        if (engine == GEMINI && !available.geminiKey) "먼저 음성 설정에서 Gemini API Key를 입력하세요" else null

    /** The stored hints, unchanged: `"ko,en"`. A missing setting means Korean. */
    fun languageHints(config: JSONObject): String =
        if (config.has("asrLanguage")) config.optString("asrLanguage") else "ko"

    fun hints(config: JSONObject): List<String> =
        languageHints(config).split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /** App hint (`ko`) to the BCP-47 code a remote engine expects (`ko-KR`). */
    fun bcp47(hint: String): String = when (hint) {
        "ko" -> "ko-KR"
        "en" -> "en-US"
        "ja" -> "ja-JP"
        "zh" -> "zh-CN"
        else -> hint
    }

    /** Engines the settings screen may offer, with the registry label and the default marker. */
    fun options(): List<Pair<String, String>> = listOf(
        KOREAN_STREAM to "기기 내장 · 실시간 한국어 (기본 Zipformer)",
        KOREAN_STREAM_72 to "기기 내장 · 한국어 Zipformer 72M (실험)",
        KOREAN_STREAM_174 to "기기 내장 · 한국어 Zipformer 174M (실험)",
        NEMOTRON to "기기 내장 · 실시간 다국어 (Nemotron)",
        GEMINI to "클라우드 · Gemini 실시간 (무료 API 키)",
        SENSEVOICE_LEGACY to "기기 내장 · 문장 단위 (SenseVoice · 중국계 레거시)"
    )
}
