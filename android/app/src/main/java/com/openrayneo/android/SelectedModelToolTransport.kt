// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/** A decoded tool proposal the app refuses to run as written, carrying the code and the guidance
 * the model can act on in the next round.
 *
 * Why this type exists (2026-12-06): [decode] refused a proposal with a bare message, and
 * [DirectModelInference] could only pass that string to the user as an error. A user who said
 * "어거킹총아점으로 길 안내해줘" then heard "현재 발화의 도보 목적지와 선택된 지도 공급자를 명확히 확인해
 * 주세요." with no question asked and no way forward. The refusal itself is correct - a proposed
 * destination the utterance never stated must never start navigation - but the model, not the user,
 * is the one that can fix it: ask the user, or propose again correctly. [code] is a fixed app
 * vocabulary for diagnostics; [guidance] is written for the model, never shown as the user's answer.
 *
 * Kept apart from an empty or syntactically unusable answer (plain [IllegalArgumentException]),
 * which says nothing about a proposal and gets no recovery round. */
internal class ProposalRejected(val code: String, val guidance: String) : IllegalArgumentException(guidance)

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

    /** What the model may do about the refusal. Each line asks for a correction or one question to
     * the user and never for a guess, so a recovery round cannot turn into a second attempt with
     * invented values. */
    private const val NAVIGATION_GUIDANCE =
        "현재 발화에 직접 명시되지 않은 목적지이거나 지도 공급자 조건이 맞지 않아 자동 시작할 수 없습니다. " +
            "추측으로 도구를 다시 호출하지 말고 사용자에게 정확한 목적지나 이동 방식을 한 번 확인하는 답변을 반환하세요."
    private const val ENVELOPE_GUIDANCE =
        "도구 제안 형식이 올바르지 않습니다. 도구는 {\"tool\":\"이름\",\"arguments\":{...}}, 일반 답변은 {\"answer\":\"답변\"} " +
            "중 하나만 반환하세요. 값을 추측해서 채우지 마세요."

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
        if (!id.matches(Regex("[A-Za-z0-9_-]{1,128}"))) throw ProposalRejected("call_id", ENVELOPE_GUIDANCE)
        if (name !in ToolSchemaScope.ALL) throw ProposalRejected("unknown_tool",
            "이번 요청에 제공되지 않은 도구입니다. 실제로 주어진 도구 목록에 있는 이름만 제안하거나, 도구 없이 사용자에게 답하세요.")
        // Registered but not admitted for this utterance: the caller may widen once and re-ask.
        if (name !in admitted) throw ToolSchemaScope.OutOfScope(name)
        if (raw.length > 16_384) throw ProposalRejected("arguments_too_large",
            "도구 인자가 허용 길이를 넘었습니다. 사용자가 말한 값만 담아 다시 제안하세요.")
        val args = runCatching { JSONObject(raw) }.getOrElse { throw ProposalRejected("arguments_json",
            "도구 인자가 JSON 객체로 해석되지 않았습니다. {\"tool\":\"이름\",\"arguments\":{...}} 형식으로 다시 제안하세요.") }
        if (args.toString().length > 16_384) throw ProposalRejected("arguments_too_large",
            "도구 인자가 허용 길이를 넘었습니다. 사용자가 말한 값만 담아 다시 제안하세요.")
        val schema = ToolSchemaScope.schema(name)?.getJSONObject("parameters")
            ?: throw ProposalRejected("unknown_tool", "이번 요청에 제공되지 않은 도구입니다. 제공된 도구만 제안하세요.")
        val props = schema.getJSONObject("properties")
        val required = schema.getJSONArray("required")
        if (!(0 until required.length()).all { args.has(required.getString(it)) }) throw ProposalRejected("missing_argument",
            "필수 도구 인자가 빠졌습니다. 사용자가 이 발화에서 실제로 말한 값만 채워 같은 도구를 다시 제안하고, " +
                "값이 불명확하면 추측하지 말고 사용자에게 한 번 확인하세요.")
        if (!args.keys().asSequence().all { key -> props.has(key) && validType(args.opt(key), props.getJSONObject(key)) })
            throw ProposalRejected("argument_type",
                "도구 인자 형식이 제공된 스키마와 맞지 않습니다. 각 인자를 스키마의 형식(문자열·정수·참/거짓·객체·배열)으로 " +
                    "다시 제안하고, 확실하지 않은 값은 사용자에게 되물으세요.")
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
        val body = runCatching { tokener.nextValue() }.getOrNull() as? JSONObject
            ?: throw ProposalRejected("envelope", ENVELOPE_GUIDANCE)
        if (runCatching { tokener.nextClean() }.getOrNull() != '\u0000') throw ProposalRejected("envelope", ENVELOPE_GUIDANCE)
        if (body.keys().asSequence().toSet() == setOf("answer")) {
            val answer = body.opt("answer") as? String
            require(!answer.isNullOrBlank() && answer != "[PASS]") { "빈 AI 답변" }
            return Turn(answer = answer)
        }
        if (body.keys().asSequence().toSet() != setOf("tool", "arguments")) throw ProposalRejected("envelope", ENVELOPE_GUIDANCE)
        val name = body.opt("tool") as? String ?: throw ProposalRejected("envelope", ENVELOPE_GUIDANCE)
        val arguments = body.optJSONObject("arguments") ?: throw ProposalRejected("arguments_json",
            "도구 인자가 JSON 객체가 아닙니다. {\"tool\":\"이름\",\"arguments\":{...}} 형식으로 다시 제안하세요.")
        val call = validate(java.util.UUID.randomUUID().toString(), name, arguments.toString(), admitted)
        if (name == "native_navigation_start") {
            val destination = arguments.optString("destination")
            val request = NativeDirectNavigationPolicy.decode(
                JSONObject().put("route", "native_navigation").put("destination", destination).toString(), question)
            if (request == null || request.naverRequested || question.filterNot(Char::isWhitespace).contains("카카오"))
                throw ProposalRejected("navigation_destination", NAVIGATION_GUIDANCE)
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
