// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/**
 * The one place that says which provider, model, limit and speech engine this app may use.
 *
 * An upstream change — a retired model name, a new free tier, a moved ASR revision — must be an
 * edit to [BUNDLED_JSON] (or, later, to a signed copy of it) and never a change to the core.
 * The core asks this registry through [RegistryPort]; adapters are selected from its entries.
 *
 * Rules (EDITH blueprint §8.3):
 *  - an absent capability is treated as absent (fail-closed): `caps.tools` that is not written
 *    is false, a limit that is not written is 0 (unbounded only where the old code was),
 *  - `RETIRED` and `DEPRECATED` are refused before any network call,
 *  - a routing candidate needs `sourceUrl` and `verifiedAt`; a document-only entry stays
 *    `UNVERIFIED` and cannot be routed to,
 *  - a free budget is described per quota scope: which models spend one pool (`quotaScope`),
 *    each listed model's own limits, and where its day resets (`reset`),
 *  - a `BLOCKED` supply chain (Chinese vendor/host) is never routable,
 *  - the sheet is data: no code branches on a model name.
 *
 * Parsing is strict and happens once; a malformed sheet is a programming error, caught by the
 * unit test that parses exactly [BUNDLED_JSON], so a broken sheet cannot reach `main`.
 */
internal class CapabilityRegistry private constructor(private val doc: Document) : RegistryPort {

    enum class Status { ACTIVE, DEGRADED, DEPRECATED, RETIRED, UNVERIFIED }
    enum class SupplyChain { VERIFIED, UNKNOWN, BLOCKED }
    enum class Lane { REALTIME, BATCH }
    enum class SpeechKind { ON_DEVICE, WEBSOCKET, BATCH_HTTP }

    data class Limits(
        val requestsPerMinute: Int = 0,
        val tokensPerMinute: Int = 0,
        val requestsPerDay: Int = 0,
        val tokensPerDay: Int = 0,
        val audioSecondsPerDay: Long = 0
    ) {
        fun overlaid(other: Limits?) = if (other == null) this else Limits(
            other.requestsPerMinute.takeIf { it > 0 } ?: requestsPerMinute,
            other.tokensPerMinute.takeIf { it > 0 } ?: tokensPerMinute,
            other.requestsPerDay.takeIf { it > 0 } ?: requestsPerDay,
            other.tokensPerDay.takeIf { it > 0 } ?: tokensPerDay,
            other.audioSecondsPerDay.takeIf { it > 0 } ?: audioSecondsPerDay
        )
    }

    data class Caps(
        val tools: Boolean = false,
        val stream: Boolean = false,
        val json: Boolean = false,
        val korean: Boolean = false,
        val zeroDataRetention: Boolean = false
    )

    data class Model(
        val id: String,
        val aliases: List<String>,
        val tier: String,
        val status: Status,
        val limits: Limits?,
        val caps: Caps,
        val verifiedAt: String?,
        val sourceUrl: String?,
        /** Several listed models that spend one pool instead of a bucket each. */
        val quotaGroup: String? = null,
        /** Where this model's own free day begins; null keeps the provider's declaration. */
        val dayWindow: DayWindow? = null,
        val reasoning: Reasoning? = null
    ) {
        /** Free and usable right now: the only kind that may be sent a request. */
        val routable: Boolean
            get() = tier == "free" && (status == Status.ACTIVE || status == Status.DEGRADED) &&
                sourceUrl != null && verifiedAt != null
    }

    /**
     * The chat-completions parameter that bounds an answer, when the provider publishes one.
     * [maxAnswerTokens] is the largest answer the app will ever reserve and ask for on this
     * provider; a caller that wants more is clamped, because an answer larger than its
     * reservation would spend a free bucket it was never checked against.
     */
    /** Verified exact Chat endpoint and supported explicit effort values. */
    data class Reasoning(val endpoint: String, val efforts: List<String>, val sourceUrl: String, val verifiedAt: String)

    data class OutputCap(
        val param: String,
        val maxAnswerTokens: Int,
        val sourceUrl: String,
        val verifiedAt: String
    ) {
        companion object {
            /** The only parameter names this app may write. Nothing else is guessed at. */
            val PARAMS = setOf("max_completion_tokens", "max_tokens")
        }
    }

    data class Provider(
        val id: String,
        val hosts: List<String>,
        val supplyChain: SupplyChain,
        /** `any`, `suffix:free` or `listed` — which of the provider's own models count as free here. */
        val freeModelRule: String,
        val note: String,
        val limits: Limits,
        val models: List<Model>,
        val outputCap: OutputCap? = null,
        /**
         * `model` (the default) gives each listed model its own free bucket; `provider` says the
         * provider charges every model to one pool (OpenRouter's `:free` models share 50 RPD).
         * Never guessed: a provider that shares a pool without saying so here is over-counted per
         * model, and one that does not share but is declared shared would be under-counted.
         */
        val quotaScope: String = "model",
        /** Where this provider's free day begins, for models that do not state their own. */
        val dayWindow: DayWindow = DayWindow.Rolling24h
    ) {
        val routable: Boolean get() = supplyChain == SupplyChain.VERIFIED
        /**
         * Whether [model] is a free model of this provider. `any` alone is not proof that every
         * id the provider makes up is free (it once admitted a paid Gemini model), so `listed`
         * only accepts a model row the sheet verified, and a listed provider's other ids are
         * refused rather than run at a guessed price.
         */
        fun accepts(model: String): Boolean = when (freeModelRule) {
            "any" -> true
            "suffix:free" -> model.lowercase().endsWith(":free")
            "listed" -> model(model)?.let { it.tier == "free" && it.routable } == true
            else -> false
        }
        fun model(idOrAlias: String): Model? {
            val wanted = idOrAlias.trim().lowercase().removePrefix("~")
            return models.firstOrNull { it.id.lowercase() == wanted || it.aliases.any { alias -> alias.lowercase() == wanted } }
        }
    }

    /** An on-device model file set: repository, immutable revision and the folder names to reuse. */
    data class DeviceModel(
        val repository: String,
        val revision: String,
        val folder: String,
        val sharedName: String,
        val size: String
    ) {
        /** Hugging Face download root. The only place this URL is written. */
        val baseUrl: String get() = "https://huggingface.co/$repository/resolve/$revision/"
    }

    /** A remote speech endpoint: the URL and model id live here, never in the core. */
    data class RemoteModel(
        val endpoint: String,
        val model: String,
        val keyConfig: String,
        val sampleRateHz: Int,
        val chunkMillis: Int
    )

    data class Speech(
        val id: String,
        val label: String,
        val kind: SpeechKind,
        val lane: Lane,
        val supplyChain: SupplyChain,
        val status: Status,
        val languages: List<String>,
        val device: DeviceModel?,
        val remote: RemoteModel?,
        val limits: Limits,
        val verifiedAt: String?,
        val sourceUrl: String?
    ) {
        val routable: Boolean
            get() = supplyChain == SupplyChain.VERIFIED &&
                (status == Status.ACTIVE || status == Status.DEGRADED) &&
                sourceUrl != null && verifiedAt != null
        val realtime: Boolean get() = lane == Lane.REALTIME
        fun covers(language: String) = languages.isEmpty() || language.lowercase() in languages
    }

    data class Document(
        val schema: Int,
        val updatedAt: String,
        val providers: List<Provider>,
        val speech: List<Speech>,
        val routing: ProviderPlan = ProviderPlan.EMPTY
    )

    val schema: Int get() = doc.schema
    val updatedAt: String get() = doc.updatedAt

    /** The versioned task-class order the L1 router reads (blueprint §5.1). Empty is fail-closed. */
    val routing: ProviderPlan get() = doc.routing

    // ---- RegistryPort ------------------------------------------------------

    override fun admissionProviders(): Map<String, FreeModelAdmission.Provider> {
        val out = LinkedHashMap<String, FreeModelAdmission.Provider>()
        for (provider in doc.providers) {
            if (!provider.routable) continue
            val row = FreeModelAdmission.Provider(
                provider.id,
                admissionLimit(provider.limits),
                provider.note,
                provider::accepts,
                provider.outputCap?.maxAnswerTokens ?: 0,
                provider.outputCap?.param,
                sharedScope = provider.quotaScope == "provider",
                dayWindow = provider.dayWindow,
                models = provider.models.filter { it.tier == "free" }.map { model ->
                    FreeModelAdmission.ModelQuota(
                        model.id,
                        model.aliases,
                        admissionLimit(provider.limits.overlaid(model.limits)),
                        model.dayWindow ?: provider.dayWindow,
                        model.quotaGroup)
                })
            for (host in provider.hosts) out[host] = row
        }
        return out
    }

    private fun admissionLimit(limits: Limits) = FreeModelAdmission.Limit(
        limits.requestsPerMinute, limits.tokensPerMinute,
        limits.requestsPerDay, limits.tokensPerDay)

    override fun provider(idOrHost: String): Provider? {
        val key = idOrHost.trim().lowercase()
        return doc.providers.firstOrNull { it.id == key || it.hosts.any { host -> host == key } }
    }

    override fun model(providerIdOrHost: String, modelIdOrAlias: String): Model? =
        provider(providerIdOrHost)?.model(modelIdOrAlias)

    override fun speech(id: String): Speech? = doc.speech.firstOrNull { it.id == id }

    override fun speech(lane: Lane): List<Speech> =
        doc.speech.filter { it.lane == lane && it.routable }.sortedBy { it.status.ordinal }

    /**
     * The engine that may serve [language] without user configuration: an on-device verified
     * engine first (no quota, no audio leaving the phone), then a verified remote one.
     * A `BLOCKED` or `RETIRED` engine is never returned.
     */
    override fun defaultSpeech(language: String, installed: Set<String>): Speech? {
        val candidates = doc.speech.filter { it.routable && it.covers(language) }
        return candidates.firstOrNull { it.kind == SpeechKind.ON_DEVICE && it.id in installed }
            ?: candidates.firstOrNull { it.kind == SpeechKind.ON_DEVICE }
            ?: candidates.firstOrNull { it.kind == SpeechKind.WEBSOCKET }
    }

    /** Limits for one provider/model pair, the model's own row overriding the provider default. */
    fun limits(providerIdOrHost: String, modelIdOrAlias: String): Limits? {
        val provider = provider(providerIdOrHost) ?: return null
        return provider.limits.overlaid(provider.model(modelIdOrAlias)?.limits)
    }

    companion object {
        const val SCHEMA = 3
        /** The routing plan is additive data; a newer plan version is refused, not guessed at. */
        const val ROUTING_SCHEMA = 1

        /**
         * The bundled sheet. It is the single source of truth for free-tier budgets
         * (`FreeModelAdmission`), Hugging Face repositories/revisions (`LocalModels`) and speech
         * endpoints (`GeminiLiveAsr`, batch adapters).
         */
        const val BUNDLED_JSON = """
{
  "schema": 3,
  "updatedAt": "2026-12-12",
  "providers": [
    {
      "id": "groq",
      "hosts": ["api.groq.com"],
      "supplyChain": "verified",
      "freeModelRule": "listed",
      "quotaScope": "model",
      "note": "Groq 등록된 무료 모델만 허용 · GPT-OSS 공식 표 30 RPM·8,000 TPM·1,000 RPD·200,000 TPD · 계정 Free 등급과 실제 한도 별도 확인",
      "limits": {"rpm": 30, "tpm": 8000, "rpd": 1000, "tpd": 200000},
      "outputCap": {"param": "max_completion_tokens", "maxAnswerTokens": 2048,
                    "sourceUrl": "https://console.groq.com/docs/api-reference", "verifiedAt": "2026-12-02"},
      "models": [
        {"id": "openai/gpt-oss-120b", "aliases": ["gpt-oss-120b"], "tier": "free", "status": "ACTIVE",
         "caps": {"tools": true, "stream": true, "json": true},
         "reasoning": {"endpoint": "https://api.groq.com/openai/v1/chat/completions", "efforts": ["low", "medium", "high"],
                       "sourceUrl": "https://console.groq.com/docs/api-reference", "verifiedAt": "2026-12-11"},
         "sourceUrl": "https://console.groq.com/docs/rate-limits", "verifiedAt": "2026-12-02"},
        {"id": "openai/gpt-oss-20b", "aliases": ["gpt-oss-20b"], "tier": "free", "status": "ACTIVE",
         "caps": {"tools": true, "stream": true, "json": true},
         "reasoning": {"endpoint": "https://api.groq.com/openai/v1/chat/completions", "efforts": ["low", "medium", "high"],
                       "sourceUrl": "https://console.groq.com/docs/api-reference", "verifiedAt": "2026-12-11"},
         "sourceUrl": "https://console.groq.com/docs/rate-limits", "verifiedAt": "2026-12-02"},
        {"id": "whisper-large-v3", "aliases": [], "tier": "free", "status": "ACTIVE",
         "limits": {"audioSecondsPerDay": 28800}, "caps": {"korean": true},
         "sourceUrl": "https://console.groq.com/docs/speech-to-text", "verifiedAt": "2026-12-02"},
        {"id": "whisper-large-v3-turbo", "aliases": [], "tier": "free", "status": "ACTIVE",
         "limits": {"audioSecondsPerDay": 28800}, "caps": {"korean": true},
         "sourceUrl": "https://console.groq.com/docs/speech-to-text", "verifiedAt": "2026-12-02"}
      ]
    },
    {
      "id": "gemini",
      "hosts": ["generativelanguage.googleapis.com"],
      "supplyChain": "verified",
      "freeModelRule": "listed",
      "quotaScope": "model",
      "reset": "calendar-day:America/Los_Angeles",
      "note": "Gemini 무료 등급은 프로젝트·모델별 할당량이고 태평양 자정에 초기화 · 모델별 한도는 2026-12-02 AI Studio 프로젝트 화면 관측 · TPD 250,000은 공식 근거 없는 보수 상한 · 무료 등급 아닌 모델은 실행하지 않음",
      "limits": {"rpm": 5, "tpm": 60000, "rpd": 100, "tpd": 250000},
      "models": [
        {"id": "gemini-3.5-flash-lite", "aliases": [], "tier": "free", "status": "ACTIVE",
         "limits": {"rpm": 15, "tpm": 250000, "rpd": 500},
         "sourceUrl": "https://ai.google.dev/gemini-api/docs/rate-limits", "verifiedAt": "2026-12-02"},
        {"id": "gemini-3.1-flash-lite", "aliases": [], "tier": "free", "status": "ACTIVE",
         "limits": {"rpm": 15, "tpm": 250000, "rpd": 500},
         "sourceUrl": "https://ai.google.dev/gemini-api/docs/rate-limits", "verifiedAt": "2026-12-02"},
        {"id": "gemini-4-hydrogen", "aliases": [], "tier": "free", "status": "ACTIVE",
         "limits": {"rpm": 5, "tpm": 250000, "rpd": 20},
         "sourceUrl": "https://ai.google.dev/gemini-api/docs/rate-limits", "verifiedAt": "2026-12-02"},
        {"id": "gemini-3.8-flash", "aliases": [], "tier": "free", "status": "ACTIVE",
         "limits": {"rpm": 5, "tpm": 250000, "rpd": 20},
         "sourceUrl": "https://ai.google.dev/gemini-api/docs/rate-limits", "verifiedAt": "2026-12-02"},
        {"id": "gemini-3.6-flash", "aliases": [], "tier": "free", "status": "ACTIVE",
         "limits": {"rpm": 5, "tpm": 250000, "rpd": 20},
         "sourceUrl": "https://ai.google.dev/gemini-api/docs/rate-limits", "verifiedAt": "2026-12-02"},
        {"id": "gemini-3-flash", "aliases": [], "tier": "free", "status": "ACTIVE",
         "limits": {"rpm": 5, "tpm": 250000, "rpd": 20},
         "sourceUrl": "https://ai.google.dev/gemini-api/docs/rate-limits", "verifiedAt": "2026-12-02"},
        {"id": "gemini-2.5-flash", "aliases": [], "tier": "free", "status": "ACTIVE",
         "limits": {"rpm": 5, "tpm": 250000, "rpd": 20},
         "sourceUrl": "https://ai.google.dev/gemini-api/docs/rate-limits", "verifiedAt": "2026-12-02"},
        {"id": "gemini-2.5-flash-lite", "aliases": [], "tier": "free", "status": "ACTIVE",
         "limits": {"rpm": 10, "tpm": 250000, "rpd": 20},
         "sourceUrl": "https://ai.google.dev/gemini-api/docs/rate-limits", "verifiedAt": "2026-12-02"}
      ]
    },
    {
      "id": "openrouter",
      "hosts": ["openrouter.ai"],
      "supplyChain": "verified",
      "freeModelRule": "suffix:free",
      "quotaScope": "provider",
      "reset": "calendar-day:UTC",
      "note": "OpenRouter 무료 모델 20 RPM·50 RPD(무충전)를 모든 :free 모델이 함께 사용 · UTC 자정(한국 09시) 리셋 · 실제 계정 한도 별도 확인",
      "limits": {"rpm": 20, "tpm": 0, "rpd": 50, "tpd": 0},
      "models": []
    }
  ],
  "routing": {
    "version": 1,
    "cascade": false,
    "quotaFailover": true,
    "plans": {
      "REALTIME_HINT": ["groq:openai/gpt-oss-20b", "groq:openai/gpt-oss-120b"],
      "CONVERSATION": ["groq:openai/gpt-oss-120b", "groq:openai/gpt-oss-20b"],
      "TOOL_TASK": ["groq:openai/gpt-oss-120b"],
      "SUMMARY_MEMORY": ["groq:openai/gpt-oss-120b"],
      "LONG_TEXT": ["groq:openai/gpt-oss-120b"]
    }
  },
  "speech": [
    {"id": "zipformer-ko", "label": "한국어 스트리밍", "kind": "ON_DEVICE", "lane": "REALTIME",
     "supplyChain": "verified", "status": "ACTIVE", "languages": ["ko"],
     "device": {"repository": "k2-fsa/sherpa-onnx-streaming-zipformer-korean-2024-06-16", "revision": "main",
                "folder": "asr/zipformer-ko-2024-06-16", "sharedName": "sherpa-onnx-streaming-zipformer-korean-2024-06-16",
                "size": "약 130MB"},
     "sourceUrl": "https://github.com/k2-fsa/sherpa-onnx", "verifiedAt": "2026-12-02"},
    {"id": "zipformer-ko-72m", "label": "한국어 Zipformer 72M · 실험", "kind": "ON_DEVICE", "lane": "REALTIME",
     "supplyChain": "verified", "status": "ACTIVE", "languages": ["ko"],
     "device": {"repository": "kangkyu/icefall-asr-ko-streaming-zipformer-72m",
                "revision": "db24b58d22736349eaeb34cc181ad0f3debf9903",
                "folder": "asr/icefall-asr-ko-streaming-zipformer-72m-320ms",
                "sharedName": "icefall-asr-ko-streaming-zipformer-72m-320ms", "size": "약 73MB"},
     "sourceUrl": "https://huggingface.co/kangkyu/icefall-asr-ko-streaming-zipformer-72m", "verifiedAt": "2026-12-02"},
    {"id": "zipformer-ko-174m", "label": "한국어 Zipformer 174M · 실험", "kind": "ON_DEVICE", "lane": "REALTIME",
     "supplyChain": "verified", "status": "ACTIVE", "languages": ["ko"],
     "device": {"repository": "kangkyu/icefall-asr-ko-streaming-zipformer-174m",
                "revision": "f0e73b1653c3ea75898c6d949dd71c690c9121da",
                "folder": "asr/icefall-asr-ko-streaming-zipformer-174m-320ms",
                "sharedName": "icefall-asr-ko-streaming-zipformer-174m-320ms", "size": "약 160MB"},
     "sourceUrl": "https://huggingface.co/kangkyu/icefall-asr-ko-streaming-zipformer-174m", "verifiedAt": "2026-12-02"},
    {"id": "nemotron-multilingual", "label": "Nemotron 다국어 스트리밍", "kind": "ON_DEVICE", "lane": "REALTIME",
     "supplyChain": "verified", "status": "ACTIVE", "languages": ["ko", "en"],
     "device": {"repository": "apbaxel/sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-int8", "revision": "main",
                "folder": "asr/nemotron-3.5-streaming-560ms-int8",
                "sharedName": "sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-560ms-int8-2026-06-11", "size": "약 680MB"},
     "sourceUrl": "https://huggingface.co/nvidia/nemotron-3.5-asr-streaming-0.6b", "verifiedAt": "2026-12-02"},
    {"id": "gemini-transcribe-live", "label": "Gemini 실시간 전사", "kind": "WEBSOCKET", "lane": "REALTIME",
     "supplyChain": "verified", "status": "ACTIVE", "languages": [],
     "remote": {"endpoint": "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent",
                "model": "models/gemini-3.5-transcribe-live", "keyConfig": "geminiKey",
                "sampleRateHz": 16000, "chunkMillis": 100},
     "limits": {"audioSecondsPerDay": 0},
     "sourceUrl": "https://ai.google.dev/gemini-api/docs/live-transcribe", "verifiedAt": "2026-12-02"},
    {"id": "groq-whisper", "label": "Groq Whisper (배치)", "kind": "BATCH_HTTP", "lane": "BATCH",
     "supplyChain": "verified", "status": "ACTIVE", "languages": [],
     "remote": {"endpoint": "https://api.groq.com/openai/v1/audio/transcriptions",
                "model": "whisper-large-v3", "keyConfig": "groqKey", "sampleRateHz": 16000, "chunkMillis": 0},
     "limits": {"audioSecondsPerDay": 28800},
     "sourceUrl": "https://console.groq.com/docs/speech-to-text", "verifiedAt": "2026-12-02"},
    {"id": "cloudflare-whisper", "label": "Cloudflare Whisper (배치)", "kind": "BATCH_HTTP", "lane": "BATCH",
     "supplyChain": "verified", "status": "ACTIVE", "languages": [],
     "remote": {"endpoint": "https://api.cloudflare.com/client/v4/accounts/{account_id}/ai/run/@cf/openai/whisper-large-v3-turbo",
                "model": "@cf/openai/whisper-large-v3-turbo", "keyConfig": "cloudflareToken",
                "sampleRateHz": 16000, "chunkMillis": 0},
     "limits": {"audioSecondsPerDay": 14400},
     "sourceUrl": "https://developers.cloudflare.com/workers-ai/models/whisper-large-v3-turbo/", "verifiedAt": "2026-12-02"},
    {"id": "sensevoice", "label": "SenseVoice", "kind": "ON_DEVICE", "lane": "REALTIME",
     "supplyChain": "blocked", "status": "DEPRECATED", "languages": ["ko", "en", "ja", "zh"],
     "device": {"repository": "csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17", "revision": "main",
                "folder": "asr/sense-voice-2024-07-17",
                "sharedName": "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17", "size": "약 240MB"},
     "sourceUrl": "https://github.com/FunAudioLLM/SenseVoice", "verifiedAt": "2026-12-02"}
  ]
}
"""

        /** Parsed once. A malformed sheet is a programming error: the unit test parses this exact text. */
        val bundled: CapabilityRegistry by lazy { parse(BUNDLED_JSON) }

        fun parse(text: String): CapabilityRegistry {
            val root = JSONObject(text)
            val schema = root.getInt("schema")
            require(schema in 1..SCHEMA) { "알 수 없는 능력 레지스트리 스키마: $schema" }
            val updatedAt = root.getString("updatedAt")
            require(updatedAt.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))) { "레지스트리 기준일 형식 오류" }

            val providers = root.optJSONArray("providers") ?: JSONArray()
            val providerRows = (0 until providers.length()).map { index ->
                val row = providers.getJSONObject(index)
                val id = row.getString("id").trim()
                require(id.matches(Regex("[a-z0-9][a-z0-9-]{0,31}"))) { "공급자 id 형식 오류: $id" }
                val hosts = row.getJSONArray("hosts").let { array ->
                    (0 until array.length()).map { array.getString(it).trim().lowercase() }
                }
                require(hosts.isNotEmpty() && hosts.all { it.matches(Regex("[a-z0-9.-]+\\.[a-z]{2,}")) }) {
                    "공급자 호스트 형식 오류: $id"
                }
                val rule = row.getString("freeModelRule")
                require(rule == "any" || rule == "listed" || rule.startsWith("suffix:")) {
                    "무료 모델 규칙 오류: $rule"
                }
                val scope = row.optString("quotaScope", "model").trim()
                require(scope == "model" || scope == "provider") { "할당량 범위 값 오류: $scope" }
                val models = row.optJSONArray("models") ?: JSONArray()
                Provider(
                    id,
                    hosts,
                    supplyChain(row.optString("supplyChain", "unknown")),
                    rule,
                    row.optString("note"),
                    limits(row.optJSONObject("limits")),
                    (0 until models.length()).map { models.getJSONObject(it) }.map { model ->
                        val modelId = model.getString("id").trim()
                        require(modelId.isNotBlank() && modelId.length <= 128) { "모델 id 형식 오류" }
                        val status = status(model.getString("status"))
                        val sourceUrl = model.optString("sourceUrl").takeIf { it.isNotBlank() }
                        val verifiedAt = model.optString("verifiedAt").takeIf { it.isNotBlank() }
                        if (status == Status.ACTIVE || status == Status.DEGRADED) {
                            require(sourceUrl != null && sourceUrl.startsWith("https://") && verifiedAt != null) {
                                "검증된 모델에는 sourceUrl과 verifiedAt이 필요합니다: $modelId"
                            }
                        }
                        Model(
                            modelId,
                            (model.optJSONArray("aliases") ?: JSONArray()).let { array ->
                                (0 until array.length()).map { array.getString(it).trim() }
                            },
                            model.optString("tier", "free"),
                            status,
                            model.optJSONObject("limits")?.let { limits(it) },
                            caps(model.optJSONObject("caps")),
                            verifiedAt,
                            sourceUrl,
                            quotaGroup(model.optString("quotaGroup")),
                            model.optString("reset").takeIf { it.isNotBlank() }?.let { DayWindow.parse(it) },
                            reasoning(model.optJSONObject("reasoning"), hosts))
                    },
                    outputCap(row.optJSONObject("outputCap")),
                    scope,
                    row.optString("reset").takeIf { it.isNotBlank() }?.let { DayWindow.parse(it) }
                        ?: DayWindow.Rolling24h)
            }
            require(providerRows.map { it.id }.toSet().size == providerRows.size) { "공급자 id 중복" }

            val speech = root.optJSONArray("speech") ?: JSONArray()
            val speechRows = (0 until speech.length()).map { index ->
                val row = speech.getJSONObject(index)
                val id = row.getString("id")
                require(id.matches(Regex("[a-z0-9][a-z0-9-]{0,47}"))) { "음성 엔진 id 형식 오류: $id" }
                val kind = when (val value = row.getString("kind")) {
                    "ON_DEVICE" -> SpeechKind.ON_DEVICE
                    "WEBSOCKET" -> SpeechKind.WEBSOCKET
                    "BATCH_HTTP" -> SpeechKind.BATCH_HTTP
                    else -> throw IllegalArgumentException("알 수 없는 음성 엔진 종류: $value")
                }
                val lane = when (val value = row.getString("lane")) {
                    "REALTIME" -> Lane.REALTIME
                    "BATCH" -> Lane.BATCH
                    else -> throw IllegalArgumentException("알 수 없는 레인: $value")
                }
                val status = status(row.getString("status"))
                val sourceUrl = row.optString("sourceUrl").takeIf { it.isNotBlank() }
                val verifiedAt = row.optString("verifiedAt").takeIf { it.isNotBlank() }
                if (status == Status.ACTIVE || status == Status.DEGRADED) {
                    require(sourceUrl != null && sourceUrl.startsWith("https://") && verifiedAt != null) {
                        "검증된 음성 엔진에는 sourceUrl과 verifiedAt이 필요합니다: $id"
                    }
                }
                val device = row.optJSONObject("device")?.let { value ->
                    val repository = value.getString("repository")
                    require(repository.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) { "저장소 형식 오류: $repository" }
                    val revision = value.getString("revision")
                    require(revision.matches(Regex("[A-Za-z0-9_.-]+"))) { "리비전 형식 오류: $revision" }
                    require(kind == SpeechKind.ON_DEVICE) { "기기 모델은 ON_DEVICE에만 둘 수 있습니다: $id" }
                    DeviceModel(repository, revision, value.getString("folder"), value.getString("sharedName"),
                        value.optString("size"))
                }
                val remote = row.optJSONObject("remote")?.let { value ->
                    val endpoint = value.getString("endpoint")
                    val scheme = if (kind == SpeechKind.WEBSOCKET) "wss://" else "https://"
                    require(endpoint.startsWith(scheme)) { "원격 엔진 주소 형식 오류: $endpoint" }
                    require(kind != SpeechKind.ON_DEVICE) { "원격 모델은 기기 엔진에 둘 수 없습니다: $id" }
                    RemoteModel(endpoint, value.getString("model"), value.getString("keyConfig"),
                        value.optInt("sampleRateHz", 16000), value.optInt("chunkMillis", 0))
                }
                require((device == null) != (remote == null)) { "음성 엔진은 기기 모델 또는 원격 모델 중 하나여야 합니다: $id" }
                Speech(
                    id,
                    row.getString("label"),
                    kind,
                    lane,
                    supplyChain(row.optString("supplyChain", "unknown")),
                    status,
                    (row.optJSONArray("languages") ?: JSONArray()).let { array ->
                        (0 until array.length()).map { array.getString(it).trim().lowercase() }
                    },
                    device, remote, limits(row.optJSONObject("limits")), verifiedAt, sourceUrl)
            }
            require(speechRows.map { it.id }.toSet().size == speechRows.size) { "음성 엔진 id 중복" }
            return CapabilityRegistry(Document(schema, updatedAt, providerRows, speechRows,
                routing(root.optJSONObject("routing"), providerRows)))
        }

        /**
         * The task-class order, parsed strictly. Every entry names a provider and model that the
         * sheet already declares, so a plan cannot introduce a model the registry never checked;
         * an absent section means "no failover" rather than an optimistic default.
         */
        private fun routing(row: JSONObject?, providerRows: List<Provider>): ProviderPlan {
            if (row == null) return ProviderPlan.EMPTY
            val version = row.optInt("version", 0)
            require(version in 1..ROUTING_SCHEMA) { "알 수 없는 라우팅 계획 버전: $version" }
            val plans = row.optJSONObject("plans") ?: JSONObject()
            val out = LinkedHashMap<TaskClass, List<PlannedCandidate>>()
            for (taskClass in TaskClass.values()) {
                val list = plans.optJSONArray(taskClass.name) ?: continue
                out[taskClass] = (0 until list.length()).map { index ->
                    val entry = list.getString(index).trim()
                    val separator = entry.indexOf(':')
                    require(separator > 0 && separator < entry.length - 1) { "라우팅 후보 형식 오류: $entry" }
                    val providerId = entry.substring(0, separator)
                    val modelId = entry.substring(separator + 1)
                    val provider = providerRows.firstOrNull { it.id == providerId }
                        ?: throw IllegalArgumentException("라우팅 계획에 없는 공급자: $providerId")
                    val model = provider.model(modelId)
                        ?: throw IllegalArgumentException("라우팅 계획에 없는 모델: $providerId:$modelId")
                    PlannedCandidate(
                        provider.id, model.id, model.aliases, model.routable,
                        provider.supplyChain == SupplyChain.BLOCKED, model.status, model.caps.tools, model.caps.json)
                }
            }
            plans.keys().forEach { key ->
                require(TaskClass.of(key) != null) { "알 수 없는 작업 유형: $key" }
            }
            return ProviderPlan(version, row.optBoolean("cascade", false),
                row.optBoolean("quotaFailover", false), out)
        }

        private fun status(value: String) = when (value) {
            "ACTIVE" -> Status.ACTIVE
            "DEGRADED" -> Status.DEGRADED
            "DEPRECATED" -> Status.DEPRECATED
            "RETIRED" -> Status.RETIRED
            "UNVERIFIED" -> Status.UNVERIFIED
            else -> throw IllegalArgumentException("알 수 없는 상태: $value")
        }

        private fun supplyChain(value: String) = when (value.lowercase()) {
            "verified" -> SupplyChain.VERIFIED
            "blocked" -> SupplyChain.BLOCKED
            "unknown" -> SupplyChain.UNKNOWN
            else -> throw IllegalArgumentException("알 수 없는 공급망 표시: $value")
        }

        private fun limits(row: JSONObject?): Limits = if (row == null) Limits() else Limits(
            row.optInt("rpm", 0).coerceAtLeast(0),
            row.optInt("tpm", 0).coerceAtLeast(0),
            row.optInt("rpd", 0).coerceAtLeast(0),
            row.optInt("tpd", 0).coerceAtLeast(0),
            row.optLong("audioSecondsPerDay", 0L).coerceAtLeast(0L))

        /**
         * An output cap is only accepted with the same evidence a routable model needs: the
         * published parameter name, its ceiling, a source and the day it was checked. An entry
         * without them is a programming error, not a default.
         */
        private fun outputCap(row: JSONObject?): OutputCap? {
            if (row == null) return null
            val param = row.optString("param").trim()
            require(param in OutputCap.PARAMS) { "출력 상한 파라미터 이름 오류: $param" }
            val maxAnswerTokens = row.optInt("maxAnswerTokens", 0)
            require(maxAnswerTokens in 64..8_192) { "출력 상한 토큰 수 오류: $maxAnswerTokens" }
            val sourceUrl = row.optString("sourceUrl").trim()
            require(sourceUrl.startsWith("https://")) { "출력 상한 근거 주소 형식 오류: $sourceUrl" }
            val verifiedAt = row.optString("verifiedAt").trim()
            require(verifiedAt.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))) { "출력 상한 기준일 형식 오류: $verifiedAt" }
            return OutputCap(param, maxAnswerTokens, sourceUrl, verifiedAt)
        }

        private fun reasoning(row: JSONObject?, hosts: List<String>): Reasoning? {
            if (row == null) return null
            val endpoint = row.getString("endpoint")
            val uri = java.net.URI(endpoint)
            require(uri.scheme == "https" && uri.host in hosts && uri.port == -1 &&
                uri.userInfo == null && uri.query == null && uri.fragment == null &&
                uri.path.endsWith("/chat/completions")) { "추론 제어 주소 오류" }
            val values = row.getJSONArray("efforts")
            val efforts = (0 until values.length()).map { values.getString(it) }
            require(efforts.isNotEmpty() && efforts.distinct().size == efforts.size &&
                efforts.all { it in setOf("low", "medium", "high") }) { "추론 단계 오류" }
            val source = row.getString("sourceUrl")
            val verified = row.getString("verifiedAt")
            require(source.startsWith("https://") && verified.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")))
            return Reasoning(endpoint, efforts, source, verified)
        }

        private fun caps(row: JSONObject?): Caps = if (row == null) Caps() else Caps(
            row.optBoolean("tools", false),
            row.optBoolean("stream", false),
            row.optBoolean("json", false),
            row.optBoolean("korean", false),
            row.optBoolean("zdr", false))

        /** A pool id, or nothing: an empty or malformed group must not silently become one pool. */
        private fun quotaGroup(raw: String): String? {
            val value = raw.trim()
            if (value.isEmpty()) return null
            require(value.matches(Regex("[a-z0-9][a-z0-9-]{0,31}"))) { "할당량 그룹 id 형식 오류: $value" }
            return value
        }
    }
}
