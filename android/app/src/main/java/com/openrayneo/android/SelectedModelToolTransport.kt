// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/** Reuses PR82's schema and allowlist. Selected text endpoints receive a bounded
 * proposal protocol, not unverified provider-native function-call parameters.
 * A proposal is not authority: the local review/owner gate owns execution.
 *
 * The allowlist is unchanged; only the definitions sent to the model are chosen per utterance by
 * [ToolCatalogIndex], and [ToolSchemaScope] fixes their order so the prompt prefix stays cacheable. */
internal object SelectedModelToolTransport {
    const val MAX_ROUNDS = 5
    data class ToolCall(val id: String, val name: String, val arguments: JSONObject)
    data class Turn(val answer: String? = null, val call: ToolCall? = null)

    private fun validType(value: Any?, schema: JSONObject): Boolean = when (schema.optString("type")) {
        "string" -> value is String && value.length <= 16_384
        "integer" -> value is Number && value.toDouble().isFinite() && value.toDouble() % 1.0 == 0.0 &&
            value.toDouble() in -9_007_199_254_740_991.0..9_007_199_254_740_991.0
        "boolean" -> value is Boolean
        "object" -> value is JSONObject && value.toString().length <= 16_384
        "array" -> value is JSONArray && value.length() <= 100 && (0 until value.length()).all {
            validType(value.opt(it), schema.getJSONObject("items"))
        }
        else -> false
    }
    private fun validate(id: String, name: String, raw: String, admitted: Set<String>): ToolCall {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "잘못된 도구 호출 ID" }
        require(name in ToolSchemaScope.ALL) { "지원하지 않는 도구 호출" }
        // Registered but not admitted for this utterance: the caller may widen once and re-ask.
        if (name !in admitted) throw ToolSchemaScope.OutOfScope(name)
        require(raw.length <= 16_384) { "도구 요청 길이 초과" }
        val args = JSONObject(raw)
        require(args.toString().length <= 16_384) { "도구 요청 길이 초과" }
        val schema = checkNotNull(ToolSchemaScope.schema(name)) { "지원하지 않는 도구 호출" }.getJSONObject("parameters")
        val props = schema.getJSONObject("properties")
        val required = schema.getJSONArray("required")
        require((0 until required.length()).all { args.has(required.getString(it)) }) { "필수 도구 인자 누락" }
        require(args.keys().asSequence().all { key -> props.has(key) && validType(args.opt(key), props.getJSONObject(key)) }) {
            "도구 인자 형식 오류"
        }
        return ToolCall(id, name, args)
    }

    /**
     * System prompt tail for one admitted set. The policy text is constant and comes first, the
     * admitted schemas follow in canonical order, and nothing volatile is included, so two requests
     * with the same set share the exact bytes Groq's prompt cache matches on.
     */
    fun instruction(admitted: Collection<String>): String =
        ToolSchemaScope.POLICY + ToolSchemaScope.discovery() + ToolSchemaScope.render(admitted)

    fun decode(raw: String, question: String, admitted: Set<String> = ToolSchemaScope.ALL): Turn {
        val text = raw.trim()
        require(text.isNotBlank() && text != "[PASS]" && text.length <= 32_768) { "AI 응답 형식 오류" }
        val json = if (text.startsWith("```json\n") && text.endsWith("\n```"))
            text.removePrefix("```json\n").removeSuffix("\n```").trim() else text
        if (!json.startsWith("{") && !json.startsWith("[") && !json.startsWith("```")) return Turn(answer = text)
        val tokener = org.json.JSONTokener(json)
        val body = tokener.nextValue() as? JSONObject ?: error("도구 요청 형식 오류")
        require(tokener.nextClean() == '\u0000') { "도구 응답 뒤에 다른 데이터가 있습니다" }
        if (body.keys().asSequence().toSet() == setOf("answer")) {
            val answer = body.opt("answer") as? String
            require(!answer.isNullOrBlank() && answer != "[PASS]") { "빈 AI 답변" }
            return Turn(answer = answer)
        }
        require(body.keys().asSequence().toSet() == setOf("tool", "arguments")) { "도구 요청 형식 오류" }
        val name = body.opt("tool") as? String ?: error("도구 이름 오류")
        val arguments = body.optJSONObject("arguments") ?: error("도구 인자 오류")
        val call = validate(java.util.UUID.randomUUID().toString(), name, arguments.toString(), admitted)
        if (name == "native_navigation_start") {
            val destination = arguments.optString("destination")
            val request = NativeDirectNavigationPolicy.decode(
                JSONObject().put("route", "native_navigation").put("destination", destination).toString(), question)
            require(request != null && !request.naverRequested && !question.filterNot(Char::isWhitespace).contains("카카오")) {
                "현재 발화의 도보 목적지와 선택된 지도 공급자를 명확히 확인해 주세요."
            }
        }
        return Turn(call = call)
    }
    fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }
}
