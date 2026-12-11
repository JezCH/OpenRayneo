// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/** One selected provider for app-owned text inference. No implicit cross-provider fallback. */
internal object AiModelSelection {
    const val KEY = "aiModelSelection"
    const val PROFILES = "aiModelProfiles"
    const val LEGACY = "legacy"
    const val GPT = "gpt"
    const val CHATGPT_PLAN = "chatgpt-plan"
    const val RAYNEO = "rayneo"
    const val GPT_URL = "https://api.openai.com/v1"
    const val GPT_DEFAULT = "gpt-6.1-terra"
    enum class ApiProtocol(val wire: String, val label: String) {
        CHAT("chat", "Chat Completions"), RESPONSES("responses", "Responses API · JSON"),
        RESPONSES_SSE("responses-sse", "Responses API · SSE");
        companion object {
            fun parse(value: Any?): ApiProtocol = entries.singleOrNull { it.wire == value }
                ?: error("지원하지 않는 API 형식")
        }
    }
    enum class ReasoningEffort(val wire: String, val label: String) {
        DEFAULT("", "공급자 기본값"), LOW("low", "낮음"), MEDIUM("medium", "중간"), HIGH("high", "높음");
        companion object {
            fun parse(value: Any?): ReasoningEffort = entries.singleOrNull { it.wire == value }
                ?: error("지원하지 않는 추론 단계")
        }
    }
    data class Profile(val id: String, val label: String, val url: String, val model: String, val key: String,
                       val apiProtocol: ApiProtocol = ApiProtocol.CHAT,
                       val reasoningEffort: ReasoningEffort = ReasoningEffort.DEFAULT) {
        val usesResponses get() = apiProtocol != ApiProtocol.CHAT
        val streamsResponses get() = apiProtocol == ApiProtocol.RESPONSES_SSE
        fun requestUrl(): String = if (usesResponses) {
            require(id == GPT || id.startsWith("custom-")) { "일반 API 프로필에서만 Responses를 선택하세요." }
            MobileModelEndpoint.resolveResponses(url, key)
        } else MobileModelEndpoint.resolve(url, key)
        val configured get() = if (id == CHATGPT_PLAN) !usesResponses && url == GPT_URL && key.isEmpty() &&
                reasoningEffort == ReasoningEffort.DEFAULT && ChatGptSubscription.hasModel(model)
            else runCatching { model.isNotBlank() && requestUrl().isNotBlank() && reasoningValid(this) }.getOrDefault(false)
        override fun toString() = "Profile($id, $label, $model)"
        fun json() = JSONObject().put("id", id).put("label", label).put("url", url).put("model", model).put("key", key)
            .put("apiProtocol", apiProtocol.wire)
            .apply { if (reasoningEffort != ReasoningEffort.DEFAULT) put("reasoningEffort", reasoningEffort.wire) }
    }
    /** Resolve only a verified exact endpoint and canonical model; never infer from model-name text. */
    fun reasoningOptions(profile: Profile): List<ReasoningEffort> {
        if (profile.apiProtocol != ApiProtocol.CHAT || !profile.id.startsWith("custom-")) return emptyList()
        val endpoint = runCatching { MobileModelEndpoint.resolve(profile.url, "validation-only") }.getOrNull()
            ?: return emptyList()
        val host = java.net.URI(endpoint).host ?: return emptyList()
        val provider = CapabilityRegistry.bundled.provider(host)?.takeIf { it.routable } ?: return emptyList()
        val model = provider.models.singleOrNull { it.id == profile.model && it.routable } ?: return emptyList()
        val contract = model.reasoning?.takeIf { it.endpoint == endpoint } ?: return emptyList()
        if (provider.outputCap?.param != "max_completion_tokens") return emptyList()
        return listOf(ReasoningEffort.DEFAULT) + contract.efforts.map { ReasoningEffort.parse(it) }
    }
    fun reasoningValid(profile: Profile): Boolean = profile.reasoningEffort == ReasoningEffort.DEFAULT ||
        profile.reasoningEffort in reasoningOptions(profile)
    fun selected(config: JSONObject): String = config.optString(KEY).ifBlank { LEGACY }
    fun legacy(config: JSONObject) = selected(config) == LEGACY
    fun validModelId(id: String): Boolean = id.length in 1..256 && id == id.trim() &&
        id.none { it.isWhitespace() || it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() } &&
        id == id.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8)

    const val LOVELY_IMPORT_MAX_CHARS = 65_536
    class LovelyConnectionDraft(val address: String, val model: String, val key: String,
                                val protocol: ApiProtocol, val ignoredCount: Int) {
        override fun toString() = "Imported API connection draft"
    }

    /** Explicit source format, not a general EDITH settings restore. No storage,
     * network, default recipient, model selection or copied execution authority. */
    fun importLovelyConnection(raw: String): LovelyConnectionDraft {
        try {
            val row = StrictCommandJson.objectValue(raw, LOVELY_IMPORT_MAX_CHARS)
            fun requiredString(name: String): String =
                (row.opt(name) as? String ?: error("missing field")).trim()
            val protocol = when (requiredString("apiProtocol").lowercase(java.util.Locale.ROOT)) {
                "chat_completions" -> ApiProtocol.CHAT
                "responses" -> ApiProtocol.RESPONSES
                else -> error("unsupported protocol")
            }
            val source = requiredString("baseUrl").trimEnd('/')
            val model = requiredString("model")
            val key = requiredString("apiKey")
            require(source.length in 1..2048 && validModelId(model))
            require(key.length <= 4096 && key.all { it.code in 33..126 })
            require(!key.contains("$"+"{") && !key.contains("{{"))
            // Validate the raw address before translating the source URL rule.
            MobileModelEndpoint.resolve(source, key)
            // Lovely resolves a host/base path without a version to /v1.
            // Convert its full endpoints back to the common base so EDITH
            // sends to the same recipient and path under either protocol.
            val address = when {
                source.endsWith("/chat/completions") -> source.removeSuffix("/chat/completions")
                source.endsWith("/responses") -> source.removeSuffix("/responses")
                source.matches(Regex(".*/v[0-9]+$")) || source.endsWith("/v1beta/openai") -> source
                else -> "$source/v1"
            }
            require(address.length in 1..2048)
            if (protocol == ApiProtocol.RESPONSES) MobileModelEndpoint.resolveResponses(address, key)
            else MobileModelEndpoint.resolve(address, key)
            // Refuse a configuration that requires additional authentication
            // headers instead of silently sending a materially different request.
            if (row.has("customHeadersJson")) {
                val headers = row.opt("customHeadersJson") as? String ?: error("header type")
                require(StrictCommandJson.objectValue(headers, 8192).length() == 0)
            }
            val used = setOf("apiProtocol", "baseUrl", "model", "apiKey")
            val ignored = row.keys().asSequence().count { it !in used }
            return LovelyConnectionDraft(address, model, key, protocol, ignored)
        } catch (_: Exception) {
            // Never echo the source JSON, credentials, URL or parser exception.
            throw IllegalArgumentException("Lovely 연결 설정 오류 · API 형식, 주소, 모델, 키 및 추가 헤더를 확인하세요. 추가 인증 헤더는 지원하지 않습니다.")
        }
    }

    fun profiles(config: JSONObject): List<Profile> {
        val a = runCatching { JSONArray(config.optString(PROFILES, "[]")) }.getOrElse { JSONArray() }
        return (0 until minOf(a.length(), 32)).mapNotNull { i ->
            runCatching {
                val row = a.getJSONObject(i)
                val id = row.getString("id")
                require(id == GPT || id == CHATGPT_PLAN || id.matches(Regex("custom-[a-f0-9-]{36}")))
                val label = when (id) { GPT -> "GPT"; CHATGPT_PLAN -> "ChatGPT 구독"; else -> row.getString("label").trim().take(60) }
                val url = if (id == GPT || id == CHATGPT_PLAN) GPT_URL else row.getString("url").trim()
                val model = row.getString("model").trim().take(256)
                require(label.isNotBlank() && url.length <= 2048)
                val protocol = if (row.has("apiProtocol")) ApiProtocol.parse(row.opt("apiProtocol")) else ApiProtocol.CHAT
                require(id != CHATGPT_PLAN || protocol == ApiProtocol.CHAT)
                val effort = if (row.has("reasoningEffort")) ReasoningEffort.parse(row.opt("reasoningEffort"))
                    else ReasoningEffort.DEFAULT
                Profile(id, label, url, model, if (id == CHATGPT_PLAN) "" else row.optString("key"), protocol, effort)
            }.getOrNull()
        }.distinctBy { it.id }
    }
    fun direct(config: JSONObject): Profile? = profiles(config).firstOrNull { it.id == selected(config) && it.configured }
    fun label(config: JSONObject): String = when (val id = selected(config)) {
        LEGACY -> "기존 연결 방식"
        GPT -> "GPT API"
        CHATGPT_PLAN -> "ChatGPT 구독"
        RAYNEO -> "RayNeo AI"
        else -> profiles(config).firstOrNull { it.id == id }?.label ?: "모델 연결 필요"
    }
    /** Resolve only at the inference boundary; never mutate stored legacy settings. */
    fun endpoint(config: JSONObject): Profile? = if (legacy(config))
        Profile(LEGACY, "기존 요약 모델", config.optString("modelUrl"), config.optString("modelName"), config.optString("modelKey")).takeIf { it.configured }
        else direct(config)
    fun withProfile(config: JSONObject, profile: Profile): String {
        require(profile.configured && ((profile.id == GPT || profile.id == CHATGPT_PLAN) && profile.url == GPT_URL ||
            profile.id.matches(Regex("custom-[a-f0-9-]{36}"))))
        val all = profiles(config).filterNot { it.id == profile.id } + profile
        require(all.size <= 32)
        return JSONArray(all.map { it.json() }).toString()
    }
}
