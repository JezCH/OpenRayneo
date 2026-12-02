// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject

/**
 * Which speech engine runs, decided without Android and without a model file.
 *
 * The default path is on-device and non-Chinese (blueprint §6.4 rule 4):
 *  - Korean streaming zipformer is the everyday engine and the only default,
 *  - NVIDIA Nemotron is the multilingual on-device engine for Korean/English,
 *  - Gemini 3.5 transcribe-live is the cloud lane when the user has entered a free API key.
 *
 * SenseVoice (Alibaba/FunASR weights) and Bailian/DashScope (Alibaba ASR service) are **blocked**,
 * not merely "not automatic". The user's standing constraint of 2026-12-02 (04 개발 로드맵,
 * "중국계 AI는 로컬/수동/보조 모델까지 금지") forbids a Chinese speech supply chain at every layer,
 * and the #196 review left these two reachable through an explicitly saved setting. Nothing that
 * reaches a model file or a network endpoint may depend on the stored value alone, so:
 *  - no engine id outside [KNOWN] is ever returned, which makes a saved `local`/`cloud` resolve to
 *    the Korean on-device default instead of running,
 *  - the settings screen no longer offers them ([options]),
 *  - [replaced] names the blocked value that was discarded so the screen and diagnostics can say
 *    why the saved engine is not the engine that runs.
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

    /** Legacy ids that addressed a Chinese engine. Kept as names only; [KNOWN] excludes them. */
    const val SENSEVOICE_LEGACY = "local"
    const val BAILIAN_LEGACY = "cloud"

    /** Engines whose weights, model or service come from a Chinese supplier. Never selectable. */
    private val BLOCKED = setOf(SENSEVOICE_LEGACY, BAILIAN_LEGACY)

    /** Engines this app can actually run. Anything else resolves to the Korean default. */
    private val KNOWN = setOf(KOREAN_STREAM, KOREAN_STREAM_72, KOREAN_STREAM_174, NEMOTRON, GEMINI)

    /** On-device engines the user can pick, mapped to the registry speech ids. */
    private val DEVICE_ENGINES = mapOf(
        KOREAN_STREAM to "zipformer-ko",
        KOREAN_STREAM_72 to "zipformer-ko-72m",
        KOREAN_STREAM_174 to "zipformer-ko-174m",
        NEMOTRON to "nemotron-multilingual"
    )

    data class Availability(val installed: Set<String>, val geminiKey: Boolean = false) {
        fun installed(engine: String) = DEVICE_ENGINES[engine]?.let { it in installed } == true
    }

    /** True for an engine id that addresses a Chinese model or service. */
    fun blocked(engine: String): Boolean = engine.trim() in BLOCKED

    /**
     * The engine that actually runs. A blank setting is Korean streaming, a known engine is kept,
     * and a blocked or unknown value resolves to the Korean on-device default — a stored setting
     * alone can never start a blocked engine.
     */
    fun engine(saved: String): String {
        val trimmed = saved.trim()
        return if (trimmed in KNOWN) trimmed else KOREAN_STREAM
    }

    /** The stored value when it names a blocked engine and was therefore not used. */
    fun replaced(saved: String): String? = saved.trim().takeIf { it in BLOCKED }

    /** What the settings screen says about a discarded stored value, or null when it is usable. */
    fun replacedNotice(saved: String): String? = when (replaced(saved)) {
        SENSEVOICE_LEGACY, BAILIAN_LEGACY ->
            "저장된 음성 엔진은 중국계 공급망(SenseVoice·Bailian)이라 실행하지 않습니다. " +
                "기기 내장 한국어 Zipformer로 실행합니다."
        else -> null
    }

    fun deviceEngineId(engine: String): String? = DEVICE_ENGINES[engine.trim()]

    /** True when the engine needs no download and no key. */
    fun onDevice(engine: String, available: Availability) = available.installed(engine)

    /**
     * Korean + English interpretation needs a bilingual engine: Nemotron on device, then the
     * Gemini cloud lane, then a Nemotron download request.
     */
    fun bilingualEngine(saved: String, available: Availability): String {
        val engine = engine(saved)
        if (engine != KOREAN_STREAM) return engine
        return when {
            available.installed(NEMOTRON) -> NEMOTRON
            available.geminiKey -> GEMINI
            else -> NEMOTRON
        }
    }

    /**
     * Captions for one language. [koreanModel] is the user's explicit Korean-only choice, and it is
     * itself an engine id, so it passes through [engine] like any other stored value.
     * Everything automatic goes non-Chinese.
     */
    fun captionEngine(language: String, available: Availability, koreanModel: String? = null): String {
        if (language == "ko") return koreanModel?.let { engine(it) } ?: when {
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
    fun requirement(engine: String, available: Availability): String? = when (engine.trim()) {
        GEMINI -> if (available.geminiKey) null else "먼저 음성 설정에서 Gemini API Key를 입력하세요"
        SENSEVOICE_LEGACY, BAILIAN_LEGACY ->
            "중국계 공급망 음성 엔진은 사용할 수 없습니다. 기기 내장 한국어 Zipformer 또는 Nemotron을 선택하세요"
        else -> null
    }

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
        KOREAN_STREAM to "기기 내장 · 실시간 한국어 (zipformer)",
        NEMOTRON to "기기 내장 · 실시간 다국어 (Nemotron)",
        GEMINI to "클라우드 · Gemini 실시간 (무료 API 키)"
    )
}
