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
    data class Profile(val id: String, val label: String, val url: String, val model: String, val key: String) {
        val configured get() = if (id == CHATGPT_PLAN) url == GPT_URL && key.isEmpty() && ChatGptSubscription.hasModel(model)
            else runCatching { model.isNotBlank() && MobileModelEndpoint.resolve(url, key).isNotBlank() }.getOrDefault(false)
        override fun toString() = "Profile($id, $label, $model)"
        fun json() = JSONObject().put("id", id).put("label", label).put("url", url).put("model", model).put("key", key)
    }
    fun selected(config: JSONObject): String = config.optString(KEY).ifBlank { LEGACY }
    fun legacy(config: JSONObject) = selected(config) == LEGACY
    fun disabled(config: JSONObject) = selected(config) == DISABLED
    fun settingsSnapshot(config: JSONObject): Pair<String, String> = selected(config) to config.optString(PROFILES)
    const val MAX_SAVED_MODELS = 32
    fun validModelId(id: String): Boolean = id.length in 1..256 && id == id.trim() &&
        id.none { it.isWhitespace() || it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() } &&
        id == id.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8)

    private data class SavedProfile(val profile: Profile, val models: List<String>)
    private fun entries(config: JSONObject): List<SavedProfile> {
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
                val profile = Profile(id, label, url, model, if (id == CHATGPT_PLAN) "" else row.optString("key"))
                val alternatives = row.optJSONArray("models")
                val models = if (id == CHATGPT_PLAN) listOf(model) else (listOf(model) +
                    (0 until minOf(alternatives?.length() ?: 0, MAX_SAVED_MODELS))
                        .mapNotNull { alternatives?.opt(it) as? String }.filter(::validModelId))
                    .distinct().take(MAX_SAVED_MODELS)
                SavedProfile(profile, models)
            }.getOrNull()
        }.distinctBy { it.profile.id }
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
        require(profile.configured && ((profile.id == GPT || profile.id == CHATGPT_PLAN) && profile.url == GPT_URL ||
            profile.id.matches(Regex("custom-[a-f0-9-]{36}"))))
        val existing = entries(config)
        val previous = existing.firstOrNull { it.profile.id == profile.id }
        val sameConnection = previous?.profile?.let { it.url == profile.url && it.key == profile.key } == true
        val candidates = if (profile.id == CHATGPT_PLAN) listOf(profile.model) else {
            val supplied = modelIds ?: if (sameConnection) previous!!.models.filter(::validModelId) else emptyList()
            require(supplied.size <= MAX_SAVED_MODELS && supplied.all(::validModelId)) { "저장할 모델 ID를 확인하세요." }
            (listOf(profile.model) + supplied).distinct().also {
                require(it.size <= MAX_SAVED_MODELS) { "공급자당 모델은 최대 ${MAX_SAVED_MODELS}개입니다." }
            }
        }
        val all = existing.filterNot { it.profile.id == profile.id } + SavedProfile(profile, candidates)
        require(all.size <= 32)
        return JSONArray(all.map { entry -> entry.profile.json().apply {
            if (entry.profile.id != CHATGPT_PLAN) put("models", JSONArray(entry.models))
        } }).toString()
    }
}
