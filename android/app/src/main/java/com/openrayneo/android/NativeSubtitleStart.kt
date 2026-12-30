// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject

/** Only bounded protocol metadata, never SID values, audio or arbitrary JSON. */
private object NativeStartShape {
    private fun kind(value: Any?, literal: Boolean = true): String = when (value) {
        null -> "absent"
        JSONObject.NULL -> "null"
        is JSONObject -> "object"
        is org.json.JSONArray -> "array"
        is String -> "string(${value.length})"
        is Boolean -> if (literal) value.toString() else "boolean"
        is Number -> if (literal && value.toDouble() in -1000.0..1000.0) value.toString() else "number"
        else -> "other"
    }
    // Syntax alone does not make peer-supplied text safe for reports. Only
    // the fixed protocol vocabulary may be shown; unknown keys and values
    // are represented by shape, not their literal content.
    private val BODY_KEYS = setOf("sid", "code", "trigger", "force", "settings")
    private val SETTINGS_KEYS = setOf("mode", "source_language", "target_language",
        "src_lang", "dst_lang", "direction", "save_audio")
    private val MODES = setOf("classic", "bilingual", "title", "multi_transcript",
        "multi_classic", "multi_bilingual", "conversation")
    private val LANGUAGES = setOf("ko", "ko-KR", "en", "en-US", "en-GB", "zh",
        "zh-CN", "zh-TW", "ja", "ja-JP", "auto")
    private val DIRECTIONS = setOf("ahead", "around")
    private fun token(value: Any?, allowed: Set<String>): String =
        if (value is String && value in allowed) value else kind(value, literal = false)
    private fun keys(body: JSONObject, allowed: Set<String>): String = body.keys().asSequence().take(16)
        .map { if (it in allowed) it else "other" }.joinToString(",")
    fun describe(frame: ProtocolCodec.Frame): String {
        if (frame.payload.size !in 1..4096) return "payload=${frame.payload.size}"
        val msg = runCatching { ProtocolCodec.message(frame.payload) }.getOrNull() ?: return "protobuf invalid"
        val body = runCatching { JSONObject(msg.json ?: return "json absent") }.getOrNull() ?: return "json invalid"
        val settings = body.optJSONObject("settings")
        return "v=${msg.version}, type=${msg.type}, mode=${msg.mode}, binary=${msg.audio?.size ?: 0}; " +
            "keys=${keys(body, BODY_KEYS)}; sid=${kind(body.opt("sid"), literal = false)}, code=${kind(body.opt("code"))}, " +
            "trigger=${kind(body.opt("trigger"))}, force=${kind(body.opt("force"))}; settings=" +
            (settings?.let { "keys=${keys(it, SETTINGS_KEYS)}, mode=${token(it.opt("mode"), MODES)}, " +
                "source=${token(it.opt("source_language"), LANGUAGES)}, target=${token(it.opt("target_language"), LANGUAGES)}, " +
                "src_lang=${token(it.opt("src_lang"), LANGUAGES)}, dst_lang=${token(it.opt("dst_lang"), LANGUAGES)}, " +
                "direction=${token(it.opt("direction"), DIRECTIONS)}, save_audio=${kind(it.opt("save_audio"))}" }
                ?: kind(body.opt("settings")))
    }
}
private class NativeStartRejected(val field: String) : IllegalArgumentException(field)
private fun rejectNative(field: String): Nothing = throw NativeStartRejected(field)
// All rejection sites supply fixed field names, never a peer value.
internal fun nativeStartRejectedField(error: Throwable?): String =
    if (error is NativeStartRejected) error.field else "envelope decode"
internal fun nativeStartRejection(frame: ProtocolCodec.Frame, error: Throwable?): String =
    nativeStartRejectedField(error) + " · " + NativeStartShape.describe(frame)

/** Stock local start waits for type 2. Upstream documents SID/code/final_settings.
 * Exact device-originated behavior on 1.0.7.11 needs hardware verification.
 * No force-start, recording retention, arbitrary language or mode. */
internal data class NativeSubtitleStart(
    val sid: String, val mode: String, val source: String, val target: String, val direction: String,
    val phoneOriginated: Boolean = false,
    // Phone-only choice; never included in the stock wire settings.
    val localDualEngine: String? = null,
    // Experimental phone-only admission. Never advertise unknown firmware capability.
    val segmentedPresentation: Boolean = false,
    // Phone-only choice; preserve dual-language layout unless explicitly selected.
    val segmentedClassicTranslation: Boolean = false,
    // Keep the modern stock START vocabulary separate from the legacy engine mode.
    val stockStartMode: String? = null,
    // Local processing choice only; not a new START mode or wire field.
    val automaticKorean: Boolean = false
) {
    val captions get() = mode == "classic"
    val languageHint get() = language(source)

    /** Classic caption settings are negotiated with the actual phone ASR,
     * not the glass's old default locale. Bilingual requests retain their
     * explicitly selected pair; firmware label rendering needs device proof. */
    fun withPhoneLanguage(config: JSONObject, available: SpeechEnginePolicy.Availability? = null): NativeSubtitleStart {
        if (!captions) return this
        val phone = NativeSpeechLanguage.source(config)
        val classic = copy(source = phone, target = "")
        if (phoneOriginated || stockStartMode != null || !config.optBoolean("nativeDualCaptions") || available == null ||
            language(source) in setOf("zh", "ja") || language(phone) in setOf("zh", "ja")) return classic
        val primary = if (phone == "en-US" || (phone == "auto" && language(source) == "en")) "en-US" else "ko-KR"
        val engine = NativeDualCaptionPolicy.engine(SpeechRounds.engine(config), phone == "ko-KR", available) ?: return classic
        return copy(mode = "bilingual", source = primary, target = if (primary == "ko-KR") "en-US" else "ko-KR", localDualEngine = engine)
    }

    /** Ordinary glasses transcription shares the phone's automatic Korean route.
     * Explicit bilingual/dual-channel sessions retain their existing contract.
     * An absent tagged model must not make a previously usable START fail. */
    fun wantsUnifiedKorean(config: JSONObject): Boolean = !phoneOriginated && captions &&
        localDualEngine == null && !config.optBoolean("nativeSeparateChannels", false)

    fun withUnifiedKoreanOutput(config: JSONObject, taggedInstalled: Boolean): NativeSubtitleStart =
        if (wantsUnifiedKorean(config) && taggedInstalled)
            copy(source = "ko-KR", target = "", automaticKorean = true, segmentedPresentation = false)
        else this

    // Modern starts negotiate the non-segmented layout first. The existing Type 10
    // revision and Type 12 path may switch layouts only after its capability gate.
    private fun wireMode(): String = when (stockStartMode) {
        "title", "multi_transcript" -> if (captions) "title" else "bilingual"
        "multi_classic" -> "classic"
        "multi_bilingual" -> "bilingual"
        else -> mode
    }
    private fun wireSettings() = JSONObject().put("mode", wireMode()).put("source_language", source).put("target_language", target)
        .put("direction", direction).put("save_audio", false)
    fun reply() = JSONObject().put("sid", sid).put("code", 1).put("final_settings", wireSettings())

    /** Stock v1.0.30 Type 5 presentation: text/transcription=3, translation=1
     * (classes4.dex Ljm0/f.r and tmk/online/common/f.a). Do not use the
     * Type 12 segmented/multi-speaker layout without its separate negotiation. */
    fun displayResult(sourceText: String, translatedText: String?, final: Boolean): JSONObject =
        JSONObject().put("sid", sid).put("mode", if (captions) 3 else 1).put("status", if (final) 1 else 0)
            .put("content", JSONObject().put("source_transcript", sourceText).apply {
                if (!captions && !translatedText.isNullOrBlank()) put("target_translation", translatedText)
            })

    fun phoneStart() = JSONObject().put("sid", sid).put("trigger", 1).put("force", false).put("code", 0)
        .put("settings", wireSettings())
    companion object {
        fun phone(source: String, target: String = "") = NativeSubtitleStart(
            java.util.UUID.randomUUID().toString().replace("-", ""),
            if (target.isBlank()) "classic" else "bilingual", source, target, "ahead", phoneOriginated = true)
        fun language(value: String): String? = when (value) {
            "ko", "ko-KR" -> "ko"
            "en", "en-US", "en-GB" -> "en"
            "zh", "zh-CN", "zh-TW" -> "zh"
            "ja", "ja-JP" -> "ja"
            "auto" -> "auto"
            else -> null
        }
        fun parse(frame: ProtocolCodec.Frame): NativeSubtitleStart? = parseResult(frame).getOrNull()
        fun parseResult(frame: ProtocolCodec.Frame): Result<NativeSubtitleStart> = runCatching {
            decode(frame)
        }
        private fun decode(frame: ProtocolCodec.Frame): NativeSubtitleStart {
            if (frame.protocol != 0x13 || frame.acknowledgement || frame.payload.size !in 1..4096) rejectNative("envelope size/protocol")
            val message = ProtocolCodec.message(frame.payload)
            if (message.type != 1 || message.audio?.isNotEmpty() == true) rejectNative("type/binary")
            val body = runCatching { JSONObject(message.json ?: rejectNative("json absent")) }.getOrNull() ?: rejectNative("json")
            val sid = body.opt("sid") as? String ?: rejectNative("sid type")
            if (!sid.matches(Regex("[A-Za-z0-9_-]{1,128}"))) rejectNative("sid syntax")
            // Stock 1.0.6.11 startTranslation passes its successful startup
            // result (1) to sendStartRequest (0x106fd1ce -> 0x10703478).
            // Phone-originated examples use 0; keep both known success/request
            // forms, but never admit a non-success startup error or force.
            if (body.has("code") && body.opt("code") !in setOf(0, 1)) rejectNative("code")
            if (body.optBoolean("force", false)) rejectNative("force")
            val settings = body.optJSONObject("settings") ?: rejectNative("settings object")
            for (key in listOf("mode", "source_language", "target_language", "direction"))
                if (settings.has(key) && settings.opt(key) !is String) rejectNative(key + " type")
            val requestedMode = settings.optString("mode", "classic")
            // Stock 1.1.0(579) Flutter object pool 0x8be18 / 0x8be28:
            // title/multi_transcript are transcription; multi_* translation modes
            // are translation. Keep the older classic/bilingual START behavior.
            val mode = when (requestedMode) {
                "classic", "title", "multi_transcript" -> "classic"
                "bilingual", "multi_bilingual", "multi_classic" -> "bilingual"
                else -> rejectNative("subtitle mode")
            }
            val stockMode = requestedMode.takeIf { it in setOf("title", "multi_transcript", "multi_bilingual", "multi_classic") }
            val source = settings.optString("source_language", "auto")
            val target = settings.optString("target_language", "")
            val direction = settings.optString("direction", "ahead")
            if (direction !in setOf("ahead", "around")) rejectNative("subtitle direction")
            if (language(source) == null) rejectNative("subtitle source language")
            val request = NativeSubtitleStart(sid, mode, source, target, direction, stockStartMode = stockMode)
            if (!request.captions && (language(source) !in setOf("ko", "en") ||
                language(target) !in setOf("ko", "en") || language(source) == language(target))) rejectNative("bilingual language pair")
            if (request.captions && target.isNotEmpty() && language(target) == null) rejectNative("subtitle target language")
            return request
        }
    }
}


/** The 0x17 type-1/2 contract is documented by upstream; the exact stock
 * device-originated packet on 1.0.7.11 remains a hardware acceptance test.
 * Accept only the known conversation mode and directions. */
internal data class NativeHintStart(val sid: String, val source: String, val target: String, val direction: String,
                                    val stockLanguageKeys: Boolean = false, val mode: String = "conversation") {
    /** Realtime hint capture uses the configured phone ASR. Its answer is
     * generated in the phone's answer language, not a stale peer default. */
    fun withPhoneLanguage(config: JSONObject): NativeHintStart =
        copy(source = NativeSpeechLanguage.source(config),
            target = if (mode == "classic" && target.isEmpty()) "" else KoreanLanguage.answerLanguage(config.optString("answerLanguage")))

    fun reply() = JSONObject().put("sid", sid).put("code", 1).put("final_settings",
        JSONObject().put("mode", mode)
            .put(if (stockLanguageKeys) "src_lang" else "source_language", source)
            .put(if (stockLanguageKeys) "dst_lang" else "target_language", target)
            .put("direction", direction).put("save_audio", false))
    companion object {
        private fun languageField(settings: JSONObject, stock: String, legacy: String): String {
            val primary = if (settings.has(stock)) settings.opt(stock) as? String ?: rejectNative("$stock type") else null
            val alternate = if (settings.has(legacy)) settings.opt(legacy) as? String ?: rejectNative("$legacy type") else null
            if (!primary.isNullOrEmpty() && !alternate.isNullOrEmpty() && primary != alternate)
                rejectNative("$stock conflicting alias")
            return primary?.takeIf { it.isNotEmpty() } ?: alternate ?: primary ?: rejectNative("$stock missing")
        }
        fun parse(frame: ProtocolCodec.Frame): NativeHintStart? = parseResult(frame).getOrNull()
        fun parseResult(frame: ProtocolCodec.Frame): Result<NativeHintStart> = runCatching {
            decode(frame)
        }
        private fun decode(frame: ProtocolCodec.Frame): NativeHintStart {
            if (frame.protocol != 0x17 || frame.acknowledgement || frame.payload.size !in 1..4096) rejectNative("envelope size/protocol")
            val message = ProtocolCodec.message(frame.payload)
            if (message.type != 1 || message.audio?.isNotEmpty() == true) rejectNative("type/binary")
            val body = runCatching { JSONObject(message.json ?: rejectNative("json absent")) }.getOrNull() ?: rejectNative("json")
            val sid = body.opt("sid") as? String ?: rejectNative("sid type")
            if (!sid.matches(Regex("[A-Za-z0-9_-]{1,128}"))) rejectNative("sid syntax")
            // Stock request decoder 0x105a1768 defaults code to 1; retain the
            // existing phone-originated 0 form and reject other status values.
            if (body.has("code") && body.opt("code") !in setOf(0, 1)) rejectNative("code")
            if (body.optBoolean("force", false)) rejectNative("force")
            val settings = body.optJSONObject("settings") ?: rejectNative("settings object")
            // Stock local start constructor 0x105a0b7c initializes trigger=2,
            // code=1, mode=classic, src_lang=auto, dst_lang="", direction=ahead.
            // This is ConversationAssist (0x17), not the separate 0x13 caption.
            val mode = settings.opt("mode") as? String ?: rejectNative("hint mode type")
            if (mode !in setOf("classic", "conversation")) rejectNative("hint mode")
            // Stock serializer 0x105a1d14 emits src_lang/dst_lang. The same
            // settings decoder (0x105a1600, used for start and final_settings)
            // reads these first and falls back to source/target_language.
            val stockKeys = settings.has("src_lang") || settings.has("dst_lang")
            val source = languageField(settings, "src_lang", "source_language")
            val target = languageField(settings, "dst_lang", "target_language")
            val direction = settings.opt("direction") as? String ?: rejectNative("hint direction type")
            val locale = Regex("[a-z]{2,3}(-[A-Za-z]{2,4})?")
            if (!source.matches(locale) && source != "auto") rejectNative("hint source language")
            if (!target.matches(locale) && target != "auto" && !(mode == "classic" && target.isEmpty())) rejectNative("hint target language")
            if (direction !in setOf("ahead", "around")) rejectNative("hint direction")
            return NativeHintStart(sid, source, target, direction, stockKeys, mode)
        }
    }
}

/** Local speech/answer preferences, not a write to firmware language settings.
 * Stock 1.0.6.11 parser 0x1070DEEC copies these settings strings; the
 * existing parser accepts the corresponding locale tags. Actual label
 * rendering on 1.0.7.11 must be observed, not assumed. */
internal object NativeSpeechLanguage {
    fun source(config: JSONObject): String {
        if (SpeechEnginePolicy.koreanOnly(SpeechRounds.engine(config))) return "ko-KR"
        val hints = SpeechRounds.languageHints(config).split(',').map { it.trim() }
            .filter { it.isNotEmpty() }.distinct()
        return when (hints.singleOrNull()) {
            "ko", "ko-KR" -> "ko-KR"
            "en", "en-US" -> "en-US"
            "zh", "zh-CN" -> "zh-CN"
            "ja", "ja-JP" -> "ja-JP"
            else -> "auto"
        }
    }
}

/** Stock Strix 1.0.7.15 presentation layout and wire text/translation mode.
 * Only the observed classic fallback and the three implemented segmented
 * layouts are admitted. This is not a peer capability advertisement. */
internal enum class NativeCaptionLayout(val setting: String, val mode: Int, val displayMode: Int, val segmented: Boolean) {
    TRANSCRIPT("title", 3, 0, false),
    TRANSLATION("classic", 1, 0, false),
    MULTI_TRANSCRIPT("multi_transcript", 3, 1, true),
    MULTI_BILINGUAL("multi_bilingual", 1, 3, true),
    MULTI_CLASSIC("multi_classic", 1, 4, true);

    companion object {
        /** Stock 609 CaptionGlassCapability.minimumVersion is 1.0.0.0
         * (initializer 0x1f2d52c); OTA55's distinct runtime minimum is
         * 1.4.0.0 (0x1f0e820). Neither proves Type 12 wire compatibility
         * on untested firmware. Keep the verified 1.0.7.15 route, but
         * honor an explicit current peer snapshot that denies the feature.
         * Null is not an empty peer list: retain the existing pinned
         * firmware fallback only before any valid response/update arrives.
         * A non-OK reply is not proof of peer support; keep classic captions. */
        fun supportsVerifiedSegments(firmwareVersion: String?, peerCapabilities: Map<String, String>?,
                                     peerQueryFailed: Boolean = false): Boolean {
            if (firmwareVersion != "1.0.7.15" || peerQueryFailed) return false
            if (peerCapabilities == null) return true
            val version = peerCapabilities["small.aisubtitle.segment"] ?: return false
            val parts = version.split('.')
            return parts.size == 4 && parts.all { it.length in 1..3 && it.all { ch -> ch in '0'..'9' } } &&
                parts.first().toInt() >= 1
        }

        fun choose(captions: Boolean, segmented: Boolean, classicTranslation: Boolean = false) = if (captions) {
            if (segmented) MULTI_TRANSCRIPT else TRANSCRIPT
        } else {
            if (!segmented) TRANSLATION else if (classicTranslation) MULTI_CLASSIC else MULTI_BILINGUAL
        }
    }

    // Stock Ljm0/f.t: multi-speaker translation cannot become final
    // until both the original and translated text are non-empty.
    fun isFinal(content: PageContent): Boolean =
        content.final && content.text.isNotBlank() && (mode == 3 || !content.answer.isNullOrBlank())
}

/** A successful local socket write orders the settings request before
 * segments, not proof of peer apply. Logical host/guest slots do not
 * establish actual acoustic speaker identity. */
internal class NativeCaptionPresentation {
    private var revision = 0
    private var sentLayout: NativeCaptionLayout? = null
    private var nextWireId = 0
    private data class Entry(val wireId: Int, var final: Boolean = false)
    private val entries = linkedMapOf<NativeCaptionSegment, Entry>()

    fun needsSync(layout: NativeCaptionLayout): Boolean =
        sentLayout?.let { it != layout } ?: (layout.segmented || revision != 0)

    fun syncRequest(sid: String, layout: NativeCaptionLayout): JSONObject {
        check(revision < Int.MAX_VALUE)
        revision++
        sentLayout = null
        entries.clear()
        return JSONObject().put("sid", sid).put("settings", JSONObject()
            .put("mode", layout.setting).put("mode_revision", revision))
    }

    fun syncWritten(layout: NativeCaptionLayout) { sentLayout = layout }

    fun pause() {
        if (revision != 0) { sentLayout = null; entries.clear() }
    }

    fun segmentResult(sid: String, content: PageContent): JSONObject? {
        val layout = checkNotNull(sentLayout)
        check(layout.segmented)
        val segment = requireNotNull(content.captionSegment)
        require(segment.channel in 1..2)
        require(content.text.toByteArray(Charsets.UTF_8).size <= 8192)
        val entry = entries.getOrPut(segment) {
            check(nextWireId < Int.MAX_VALUE)
            Entry(++nextWireId)
        }
        if (entry.final) return null
        // Wire IDs are allocated in actual admission order, not ASR callback
        // order: the peer rejects a never-seen ID below its high watermark.
        while (entries.size > 128) entries.remove(entries.keys.first())
        return JSONObject().put("sid", sid).put("mode", layout.mode)
            .put("display_mode", layout.displayMode).put("mode_revision", revision)
            .put("status", if (layout.isFinal(content)) 1 else 0)
            .put("content", JSONObject().put("segment_id", entry.wireId)
                .put("label", if (segment.channel == 1) 1 else 0)
                .put("source_transcript", content.text)
                .put("target_translation", if (layout.mode == 3) "" else content.answer.orEmpty()))
    }

    fun segmentWritten(content: PageContent) {
        if (sentLayout?.isFinal(content) == true) entries[content.captionSegment]?.final = true
    }
}
