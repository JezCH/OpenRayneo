// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/** One selected provider for app-owned text inference. No implicit cross-provider fallback. */
internal object AiModelSelection {
    const val KEY = "aiModelSelection"
    const val PROFILES = "aiModelProfiles"
    const val LEGACY = "legacy"
    const val DISABLED = "disabled"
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
                       val reasoningEffort: ReasoningEffort = ReasoningEffort.DEFAULT,
                       val replyCoachModel: String = "") {
        val supportsCoachModel get() = id == GPT || id.startsWith("custom-")
        val validCoachModel get() = replyCoachModel.isEmpty() ||
            (supportsCoachModel && validModelId(replyCoachModel) && replyCoachModel != model)
        val usesResponses get() = apiProtocol != ApiProtocol.CHAT
        val streamsResponses get() = apiProtocol == ApiProtocol.RESPONSES_SSE
        fun requestUrl(): String = if (usesResponses) {
            require(id == GPT || id.startsWith("custom-")) { "일반 API 프로필에서만 Responses를 선택하세요." }
            MobileModelEndpoint.resolveResponses(url, key)
        } else MobileModelEndpoint.resolve(url, key)
        val configured get() = validCoachModel && (if (id == CHATGPT_PLAN) !usesResponses && url == GPT_URL && key.isEmpty() &&
                reasoningEffort == ReasoningEffort.DEFAULT && ChatGptSubscription.hasModel(model)
            else runCatching { model.isNotBlank() && requestUrl().isNotBlank() && reasoningValid(this) }.getOrDefault(false))
        override fun toString() = "Profile($id, $label, $model)"
        fun json() = JSONObject().put("id", id).put("label", label).put("url", url).put("model", model).put("key", key)
            .put("apiProtocol", apiProtocol.wire)
            .apply {
                if (reasoningEffort != ReasoningEffort.DEFAULT) put("reasoningEffort", reasoningEffort.wire)
                if (replyCoachModel.isNotEmpty()) put("replyCoachModel", replyCoachModel)
            }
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
    /** Only the explicit live-coach lane may use the sibling model. Same endpoint,
     * credential and protocol; never an automatic extra call or a tool route. */
    fun coachRecipient(primary: Profile): Profile {
        require(primary.validCoachModel) { "응답 제안 모델 설정을 확인하세요." }
        return if (primary.replyCoachModel.isEmpty()) primary else
            primary.copy(model = primary.replyCoachModel, reasoningEffort = ReasoningEffort.DEFAULT, replyCoachModel = "")
    }
    fun coachRouteCompatible(primary: Profile): Boolean {
        if (!primary.validCoachModel) return false
        if (primary.replyCoachModel.isEmpty()) return true
        val recipient = coachRecipient(primary)
        if (!primary.configured || !recipient.configured) return false
        val a = SelectedModelTransport.routeOf(primary)
        val b = SelectedModelTransport.routeOf(recipient)
        return a.kind != FreeModelAdmission.Kind.BLOCKED && a.kind == b.kind &&
            a.provider == b.provider && (!recipient.usesResponses || b.kind == FreeModelAdmission.Kind.UNMANAGED)
    }
    fun forReplyCoach(primary: Profile, input: JSONObject?, transientHint: Boolean,
                      tools: Boolean, memory: Boolean): Profile {
        if (primary.replyCoachModel.isEmpty() || !transientHint || tools || memory ||
            input == null || input.optString("purpose").isNotEmpty() ||
            input.optString("source") != "REALTIME" || !input.optBoolean("realtimeHint") ||
            !input.optBoolean("replyCoach") || input.optBoolean("streamHint") || input.optBoolean("backfill") ||
            listOf("references", "history", "previousExplicitTurns", "automaticContext").any(input::has))
            return primary
        return coachRecipient(primary)
    }
    fun selected(config: JSONObject): String = config.optString(KEY).ifBlank { LEGACY }
    fun legacy(config: JSONObject) = selected(config) == LEGACY
    fun disabled(config: JSONObject) = selected(config) == DISABLED
    fun settingsSnapshot(config: JSONObject): Pair<String, String> = selected(config) to config.optString(PROFILES)
    const val MAX_SAVED_MODELS = 32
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

    private data class SavedProfile(val profile: Profile, val models: List<String>)
    private fun entries(config: JSONObject): List<SavedProfile> {
        val a = runCatching { JSONArray(config.optString(PROFILES, "[]")) }.getOrElse { JSONArray() }
        if (a.length() > 32) return emptyList()
        // Ambiguous identities are not valid recipients, even when only one
        // of the duplicate rows can otherwise be parsed.
        val counts = (0 until a.length()).mapNotNull { (a.opt(it) as? JSONObject)?.opt("id") as? String }
            .groupingBy { it }.eachCount()
        return (0 until a.length()).mapNotNull { i ->
            runCatching {
                val row = a.getJSONObject(i)
                val id = row.getString("id")
                require(counts[id] == 1)
                require(id == GPT || id == CHATGPT_PLAN || id.matches(Regex("custom-[a-f0-9-]{36}")))
                val label = when (id) { GPT -> "GPT"; CHATGPT_PLAN -> "ChatGPT 구독"; else -> row.getString("label").trim().take(60) }
                val url = if (id == GPT || id == CHATGPT_PLAN) GPT_URL else row.getString("url").trim()
                val model = row.opt("model") as? String ?: error("Invalid model ID")
                require(label.isNotBlank() && url.length <= 2048 && validModelId(model))
                val protocol = if (row.has("apiProtocol")) ApiProtocol.parse(row.opt("apiProtocol")) else ApiProtocol.CHAT
                require(id != CHATGPT_PLAN || protocol == ApiProtocol.CHAT)
                val effort = if (row.has("reasoningEffort")) ReasoningEffort.parse(row.opt("reasoningEffort")) else ReasoningEffort.DEFAULT
                val coach = if (row.has("replyCoachModel")) row.opt("replyCoachModel") as? String
                    ?: error("응답 제안 모델 형식 오류") else ""
                val profile = Profile(id, label, url, model, if (id == CHATGPT_PLAN) "" else row.optString("key"), protocol, effort, coach)
                require(profile.validCoachModel)
                val alternatives = row.optJSONArray("models")
                val models = if (id == CHATGPT_PLAN) listOf(model) else (listOf(model) +
                    (0 until minOf(alternatives?.length() ?: 0, MAX_SAVED_MODELS))
                        .mapNotNull { alternatives?.opt(it) as? String }.filter(::validModelId))
                    .distinct().take(MAX_SAVED_MODELS)
                require(coach.isEmpty() || coach in models)
                SavedProfile(profile, models)
            }.getOrNull()
        }
    }
    fun profiles(config: JSONObject): List<Profile> = entries(config).map { it.profile }
    /** Saved candidates are metadata, not extra inference profiles or authority to fail over. */
    fun savedModels(config: JSONObject, id: String): List<String> =
        entries(config).firstOrNull { it.profile.id == id }?.models.orEmpty()
    fun direct(config: JSONObject): Profile? = profiles(config).firstOrNull { it.id == selected(config) && it.configured }
    fun label(config: JSONObject): String = when (val id = selected(config)) {
        LEGACY -> "기존 연결 방식"
        DISABLED -> "선택 AI 중지"
        GPT -> "GPT API"
        CHATGPT_PLAN -> "ChatGPT 구독"
        RAYNEO -> "RayNeo AI"
        else -> profiles(config).firstOrNull { it.id == id }?.label ?: "모델 연결 필요"
    }
    /** Resolve only at the inference boundary; never mutate stored legacy settings. */
    fun endpoint(config: JSONObject): Profile? = if (legacy(config))
        Profile(LEGACY, "기존 요약 모델", config.optString("modelUrl"), config.optString("modelName"), config.optString("modelKey")).takeIf { it.configured }
        else direct(config)
    /** Removing an API profile never selects a different recipient, even if it was active.
     * Preserve the exact unrelated stored rows; ChatGPT subscription uses its own revocation path. */
    fun removal(config: JSONObject, id: String): Map<String, String> {
        require(id == GPT || id.matches(Regex("custom-[a-f0-9-]{36}"))) { "삭제할 API 공급자를 확인하세요." }
        val rows = JSONArray(config.optString(PROFILES, "[]"))
        val kept = JSONArray()
        var matches = 0
        for (i in 0 until rows.length()) {
            val row = rows.get(i)
            if ((row as? JSONObject)?.opt("id") == id) matches++ else kept.put(row)
        }
        require(matches == 1 && profiles(config).any { it.id == id }) { "공급자 목록이 변경되었습니다. 다시 확인하세요." }
        return mutableMapOf(PROFILES to kept.toString()).apply {
            if (selected(config) == id) put(KEY, DISABLED)
        }
    }

    fun withProfile(config: JSONObject, profile: Profile, modelIds: List<String>? = null): String {
        require(profile.configured && validModelId(profile.model) && ((profile.id == GPT || profile.id == CHATGPT_PLAN) && profile.url == GPT_URL ||
            profile.id.matches(Regex("custom-[a-f0-9-]{36}"))))
        // Update only the explicitly selected row. Rebuilding from parsed
        // profiles would drop unrecognized rows and their future schema fields.
        val rows = JSONArray(config.optString(PROFILES, "[]"))
        require(rows.length() <= 32) { "공급자 목록을 확인하세요." }
        val matches = (0 until rows.length()).filter { (rows.opt(it) as? JSONObject)?.opt("id") == profile.id }
        require(matches.size <= 1) { "중복 공급자 ID를 확인하세요." }
        val previous = entries(config).firstOrNull { it.profile.id == profile.id }
        val sameConnection = previous?.profile?.let { it.url == profile.url && it.key == profile.key && it.apiProtocol == profile.apiProtocol } == true
        val candidates = if (profile.id == CHATGPT_PLAN) listOf(profile.model) else {
            val supplied = modelIds ?: if (sameConnection) previous!!.models.filter(::validModelId) else emptyList()
            require(supplied.size <= MAX_SAVED_MODELS && supplied.all(::validModelId)) { "저장할 모델 ID를 확인하세요." }
            (listOf(profile.model) + supplied).distinct().also {
                require(it.size <= MAX_SAVED_MODELS) { "공급자당 모델은 최대 ${MAX_SAVED_MODELS}개입니다." }
            }
        }
        require(profile.replyCoachModel.isEmpty() || profile.replyCoachModel in candidates) {
            "응답 제안 모델은 같은 연결의 저장 목록에서 선택하세요."
        }
        require(coachRouteCompatible(profile)) { "응답 제안 모델의 이용 조건을 확인하세요." }
        val replacement = profile.json().apply {
            if (profile.id != CHATGPT_PLAN) put("models", JSONArray(candidates))
        }
        val index = matches.singleOrNull()
        require(index != null || rows.length() < 32) { "공급자는 최대 32개입니다." }
        if (index == null) rows.put(replacement) else rows.put(index, replacement)
        return rows.toString()
    }
}
