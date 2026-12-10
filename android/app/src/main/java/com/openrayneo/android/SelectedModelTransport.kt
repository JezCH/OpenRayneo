// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import java.io.File
import okhttp3.Request
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** Closed failure categories; provider messages and arbitrary codes never enter diagnostics. */
internal enum class SubscriptionResponseFailure(val category: String, val userMessage: String) {
    LIMIT("subscription-limit", "ChatGPT 구독 사용량 한도 도달 · 추가 결제하지 않습니다"),
    UNAVAILABLE("subscription-unavailable", "현재 계정의 구독 추론을 사용할 수 없습니다"),
    OUTPUT_LIMIT("subscription-output-limit", "ChatGPT 답변이 출력 한도에서 종료되었습니다 · 질문을 나누거나 참고 자료를 줄여 다시 요청하세요"),
    MESSAGE_LIMIT("subscription-message-limit", "ChatGPT 메시지 한도에 도달했습니다 · 새 대화에서 다시 요청하세요"),
    FILTER("subscription-content-filter", "ChatGPT 응답이 콘텐츠 정책에 따라 종료되었습니다"),
    STEERED("subscription-steered", "ChatGPT 응답이 다른 요청으로 전환되어 종료되었습니다"),
    SERVER("subscription-server-error", "ChatGPT 서버에서 응답 생성에 실패했습니다 · 잠시 후 다시 요청하세요"),
    UNSUPPORTED("subscription-unsupported", "선택한 ChatGPT 구독 연결에서 이 요청 기능을 지원하지 않습니다"),
    CANCELLED("subscription-cancelled", "ChatGPT 응답이 취소되었습니다"),
    INCOMPLETE("subscription-incomplete", "ChatGPT 응답이 완료되지 않았습니다 · 구체적인 이유 미확인"),
    FAILED("subscription-failed", "ChatGPT 서버에서 요청에 실패했습니다 · 선택한 모델과 연결을 확인하세요"),
    EVENT_ERROR("subscription-event-error", "ChatGPT 응답 스트림에서 오류가 보고되었습니다"),
    INVALID_TERMINAL("subscription-invalid-terminal", "ChatGPT 최종 응답의 완료 상태가 올바르지 않습니다"),
    MESSAGE_INCOMPLETE("subscription-message-incomplete", "ChatGPT 최종 메시지가 완료되지 않았습니다"),
    EMPTY("subscription-empty", "ChatGPT가 완료 응답을 반환했지만 답변 내용이 없습니다"),
    STREAM_ENDED("subscription-stream-ended", "ChatGPT 구독 스트림이 완료되기 전에 종료되었습니다 · 연결을 확인하세요");

    fun abort(): Nothing = throw SubscriptionResponseException(this)
}

internal class SubscriptionResponseException(val reason: SubscriptionResponseFailure) :
    IllegalStateException(reason.userMessage)

/** Single transport contract for all app-owned remote text inference.
 * The immutable profile belongs to the caller's selected model. No fallback. */
internal object SelectedModelTransport : LlmPort {
    private enum class Wire { CHAT, CHAT_STREAM, SUBSCRIPTION, RESPONSES, RESPONSES_SSE, RESPONSES_STREAM }
    private const val MAX_RESPONSE_BYTES = 2L * 1024 * 1024
    // Default answer size on an endpoint that declares no output parameter. It is reserved and,
    // where the provider publishes one (CapabilityRegistry.outputCap), sent as that parameter, so
    // the answer can never come back larger than the free bucket it was checked against.
    const val DEFAULT_ANSWER_TOKENS = 512
    private const val BUDGET_LEDGER_FILE = "free_budget_ledger.txt"

    /** Bound to the app's private storage once, before the first request. */
    @Volatile private var admission = FreeModelAdmission()
    @Volatile private var durable = false

    /**
     * Gives the free budget a durable home so today's spend and a 429 cooldown survive a restart.
     * Only the ledger is stored: provider ids, timestamps and token counts, never a key or text.
     */
    @Synchronized
    fun initialize(context: Context) {
        if (durable) return
        admission = FreeModelAdmission(store = FileDurableTextStore(File(context.filesDir, BUDGET_LEDGER_FILE)))
        durable = true
    }

    /** Diagnostics only: what the free budget remembers, including a ledger that failed closed. */
    fun budget(provider: String): FreeModelAdmission.Snapshot? =
        runCatching { admission.snapshot(provider) }.getOrNull()

    /** The provider a profile resolves to, under the same rule the request path uses. */
    fun routeOf(profile: AiModelSelection.Profile): FreeModelAdmission.Route = admission.routeOf(profile)

    /** Free-budget state before a call ([ModelRouter] judges candidates with it), null if unmanaged. */
    fun quota(provider: String, model: String): FreeModelAdmission.Quota? =
        runCatching { admission.quota(provider, model) }.getOrNull()

    /**
     * What the router measures a request against before choosing a provider: the same conservative
     * estimate the admission will reserve, computed from the messages the call will send.
     */
    fun estimate(messages: JSONArray): Int = admission.estimateTokens(messages.toString())

    /** The same conservative estimate for any text the request path measures before sending it. */
    fun estimateText(text: String): Int = admission.estimateTokens(text)

    /**
     * The largest input the selected model accepts in one request, or null when the endpoint is
     * outside the free policy. The caller fits the turn to it before the request is built.
     */
    fun inputBudget(profile: AiModelSelection.Profile, answerTokens: Int): Int? =
        runCatching { admission.inputBudget(admission.routeOf(profile), answerTokens) }.getOrNull()

    /**
     * How long this model's free bucket needs before it can admit one more request of
     * [inputTokens] plus [answerTokens]: 0 for now, a wait in milliseconds, or [Long.MAX_VALUE].
     * Only a call that is already going to be sent asks this; nothing is charged by asking.
     */
    fun bucketWait(profile: AiModelSelection.Profile, inputTokens: Int, answerTokens: Int): Long {
        if (profile.id == AiModelSelection.CHATGPT_PLAN) return 0
        return runCatching {
            admission.waitFor(admission.routeOf(profile), inputTokens, answerTokens)
        }.getOrDefault(0L)
    }

    /**
     * What the admission charges for this exact turn, or null when this endpoint is outside the
     * free policy. The body is built by the same code the send uses, so a turn fitted to this
     * number cannot still be refused on size by a few wrapper tokens the fit did not see.
     */
    fun payloadTokens(profile: AiModelSelection.Profile, messages: JSONArray, answerTokens: Int): Int? {
        if (profile.id == AiModelSelection.CHATGPT_PLAN) return null
        val route = admission.routeOf(profile)
        if (route.kind != FreeModelAdmission.Kind.FREE) return null
        return admission.estimateTokens(body(profile, messages, answerTokens, route).toString())
    }

    /** The JSON body one call sends, before admission charges it. */
    private fun body(profile: AiModelSelection.Profile, messages: JSONArray, answerTokens: Int,
                     route: FreeModelAdmission.Route): JSONObject {
        if (profile.usesResponses) {
            require(route.kind == FreeModelAdmission.Kind.UNMANAGED) { "현재 공급자의 Responses API 사용 조건을 확인하세요." }
            require(answerTokens >= 16) { "Responses 출력 한도를 확인하세요." }
            return subscriptionBody(profile.model, messages).put("stream", profile.streamsResponses)
                .put("max_output_tokens", answerTokens)
                .apply {
                    if (profile.reasoningEffort != AiModelSelection.ReasoningEffort.DEFAULT)
                        put("reasoning", JSONObject().put("effort", profile.reasoningEffort.wire))
                }
        }
        val body = JSONObject().put("model", profile.model).put("stream", false).put("messages", messages)
        val answerBudget = route.answerBudget(answerTokens)
        // Only a parameter the registry has verified for this provider is written, and with the
        // exact amount that is reserved. An unverified provider gets a body identical to before.
        if (route.kind == FreeModelAdmission.Kind.FREE && route.outputCapParam != null && answerBudget > 0)
            body.put(route.outputCapParam, answerBudget)
        return body
    }

    override fun request(profile: AiModelSelection.Profile, messages: JSONArray): Request =
        request(profile, messages, DEFAULT_ANSWER_TOKENS)

    /**
     * [answerTokens] is what this call is allowed to produce. The default fits a spoken hint or a
     * tool proposal; a call that legitimately needs a longer answer (a session summary) asks for
     * it, so the reservation and the provider's own bound stay the same number.
     */
    fun request(profile: AiModelSelection.Profile, messages: JSONArray, answerTokens: Int,
                streamHint: Boolean = false): Request {
        require(profile.validReasoningSetting) { "일반 Responses API에서만 추론 강도를 설정할 수 있습니다." }
        if (profile.id == AiModelSelection.CHATGPT_PLAN) {
            require(!profile.usesResponses && profile.url == AiModelSelection.GPT_URL && profile.key.isEmpty())
            val body = subscriptionBody(profile.model, messages)
            return Request.Builder().url(AiModelSelection.GPT_URL + "/responses")
                .tag(Wire::class.java, Wire.SUBSCRIPTION)
                .header("Authorization", "Bearer " + ChatGptSubscription.accessFor(profile.model))
                .header("Accept", "text/event-stream")
                .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        }
        val route = admission.routeOf(profile)
        val url = profile.requestUrl()
        if (route.kind == FreeModelAdmission.Kind.BLOCKED)
            throw ModelCallRefusal(ModelCallRefusal.of("blocked"), "blocked", route.note)
        val streaming = streamHint && route.kind == FreeModelAdmission.Kind.UNMANAGED
        val body = body(profile, messages, answerTokens, route)
        if (streaming) body.put("stream", true)
        val reservation = when (val outcome = admission.admit(route, body.toString(), answerTokens)) {
            is FreeModelAdmission.Outcome.Refused ->
                throw ModelCallRefusal(ModelCallRefusal.of(outcome.code), outcome.code, outcome.message)
            is FreeModelAdmission.Outcome.Managed -> outcome.reservation
            FreeModelAdmission.Outcome.Unmanaged -> null
        }
        val builder = Request.Builder().url(url)
            .tag(Wire::class.java, when {
                streaming && profile.usesResponses -> Wire.RESPONSES_STREAM
                streaming -> Wire.CHAT_STREAM
                profile.streamsResponses -> Wire.RESPONSES_SSE
                profile.usesResponses -> Wire.RESPONSES
                else -> Wire.CHAT
            })
            .apply {
                if (streaming) header("Accept", "text/event-stream")
                else if (profile.streamsResponses) header("Accept", "text/event-stream, application/json")
                else if (profile.usesResponses) header("Accept", "application/json")
            }
            .apply { if (profile.key.isNotBlank()) header("Authorization", "Bearer ${profile.key}") }
        if (reservation != null) builder.tag(FreeModelAdmission.Reservation::class.java, reservation)
        // The failure path needs the same bucket the reservation was charged to; a host-only
        // lookup would charge a sibling model's refusal to the whole provider again.
        if (route.kind == FreeModelAdmission.Kind.FREE) builder.tag(FreeModelAdmission.Route::class.java, route)
        return builder.post(body.toString().toRequestBody("application/json".toMediaType())).build()
    }

    override fun read(response: Response): LlmPort.Answer = readWithPreview(response, null)

    /** Observation only: true is a nonempty parsed text delta; false is a
     * validated terminal answer. No provider text crosses this callback. */
    fun read(response: Response, onOutput: (Boolean) -> Unit): LlmPort.Answer =
        readWithPreview(response, null, onOutput)

    // The preview is transient, not a terminal answer or permission to use tools.
    fun readWithPreview(response: Response, preview: ((String) -> Unit)?): LlmPort.Answer =
        readWithPreview(response, preview, null)

    fun readWithPreview(response: Response, preview: ((String) -> Unit)?,
                        onOutput: ((Boolean) -> Unit)?): LlmPort.Answer {
        val answer = readWire(response, preview, onOutput)
        onOutput?.invoke(false)
        return answer
    }

    private fun readWire(response: Response, preview: ((String) -> Unit)?,
                         onOutput: ((Boolean) -> Unit)?): LlmPort.Answer {
        if (response.request.tag(Wire::class.java) == Wire.SUBSCRIPTION) {
            check(response.isSuccessful) { "ChatGPT 구독 응답 실패 (HTTP ${response.code})" }
            return readResponsesStream(checkNotNull(response.body).source(), true, preview, onOutput)
        }
        val route = response.request.tag(FreeModelAdmission.Route::class.java)
            ?: admission.routeForHost(response.request.url.host)
        if (!response.isSuccessful) {
            // The error body is read only for the metric it names (per-minute vs per-day). It is
            // never stored, logged or shown, and only its first few kilobytes are looked at.
            val detail = runCatching {
                response.peekBody(ProviderFailureSignals.MAX_BODY_SCAN.toLong()).string()
            }.getOrNull()
            // The provider's own Retry-After (seconds, a decimal or an HTTP date) and its
            // x-ratelimit-reset-* window decide whether this was a minute or a day. Reading only
            // an integer Retry-After is what used to turn a 2.5-second minute bucket into a day.
            val headers = rateLimitHeaders(response)
            val reason = admission.noteFailure(route, response.code, headers.retryAfterSeconds, detail, headers)
            // Keep the fixed prefix DshRelay maps to a diagnostic category, and add only the
            // operational next step - never a provider body, URL, key or conversation text.
            throw ModelCallRefusal(TransportFailure.ofHttp(response.code) ?: TransportFailure.SERVER,
                reason ?: "http-${response.code}", failureMessage(response.code, reason))
        }
        val source = checkNotNull(response.body).source()
        val wire = response.request.tag(Wire::class.java)
        val eventStream = response.header("Content-Type")?.substringBefore(';')?.trim()
            ?.equals("text/event-stream", ignoreCase = true) == true
        val hintStream = wire == Wire.RESPONSES_STREAM || wire == Wire.CHAT_STREAM
        if (hintStream) check(eventStream) { "AI 스트림 형식 오류" }
        if (eventStream) {
            check(hintStream || wire == Wire.RESPONSES_SSE) { "선택한 JSON API 형식과 응답 형식이 다릅니다" }
            // Ordinary SSE uses the same parser but never publishes previews.
            // Only the explicit ordinary mode accepts a complete JSON reply
            // to the same request; no retry or format negotiation call.
            val visible = preview.takeIf { hintStream }
            val answer = if (wire == Wire.CHAT_STREAM) readChatStream(source, visible, onOutput)
                else readResponsesStream(source, false, visible, onOutput)
            admission.settle(response.request.tag(FreeModelAdmission.Reservation::class.java), answer.usage)
            admission.noteRateLimitHeaders(route, rateLimitHeaders(response))
            return answer
        }
        check(!source.request(MAX_RESPONSE_BYTES + 1)) { "AI 응답 길이 초과" }
        val body = StrictCommandJson.objectValue(StrictCommandJson.decodeUtf8(source.readByteArray()), MAX_RESPONSE_BYTES.toInt())
        val responses = wire == Wire.RESPONSES || wire == Wire.RESPONSES_SSE
        val usage = body.optJSONObject("usage")?.let { row ->
            FreeModelAdmission.Usage(tokenCount(row.opt(if (responses) "input_tokens" else "prompt_tokens")),
                tokenCount(row.opt(if (responses) "output_tokens" else "completion_tokens")))
        }
        admission.settle(response.request.tag(FreeModelAdmission.Reservation::class.java), usage)
        // A successful reply is where a provider says its bucket is spent before refusing: the
        // remaining counters and the reset it names are learned here, not only at the 429.
        admission.noteRateLimitHeaders(route, rateLimitHeaders(response))
        check(!body.has("error") || body.isNull("error")) { "AI 응답에서 오류가 보고되었습니다" }
        if (responses) {
            check(body.opt("status") == "completed") { "Responses API 답변 미완료 · 선택 모델과 출력 한도를 확인하세요" }
            return LlmPort.Answer(completedOutput(body, null, subscription = false), reportedModel(body), usage)
        }
        val choice = body.getJSONArray("choices").getJSONObject(0)
        val finish = choice.optString("finish_reason")
        check(finish == "stop") {
            // A cut answer is reported as itself: it must never be shown as a finished one, and
            // the reservation it was charged against stayed honest either way.
            if (finish == "length") "답변이 상한에서 잘렸습니다 · 문맥을 줄여 다시 시도하세요" else "AI 답변 미완료"
        }
        val message = choice.getJSONObject("message")
        check(!message.has("role") || message.opt("role") == "assistant") { "AI 응답 역할 오류" }
        check((!message.has("tool_calls") || message.isNull("tool_calls") ||
            message.optJSONArray("tool_calls")?.length() == 0) &&
            (!message.has("function_call") || message.isNull("function_call"))) { "지원되지 않는 모델 도구 응답" }
        check(!message.has("refusal") || message.isNull("refusal") || message.opt("refusal") == "") {
            "AI 요청 거부 · 최종 답변 없음"
        }
        val answer = (message.opt("content") as? String)?.trim()?.takeIf { it.isNotBlank() }
            ?: error("빈 AI 답변 또는 응답 형식 오류")
        return LlmPort.Answer(answer, reportedModel(body), usage)
    }

    // Android JSONObject.optInt/getString coerce values differently from the
    // JVM decoder. Neither an invalid counter nor a partial counter is proof
    // that the provider spent less than the reserved budget.
    private fun tokenCount(value: Any?): Int? {
        val n = (value as? Number)?.toDouble() ?: return null
        return n.takeIf { it.isFinite() && it >= 0 && it <= Int.MAX_VALUE && it % 1.0 == 0.0 }?.toInt()
    }
    private fun reportedModel(body: JSONObject): String? =
        (body.opt("model") as? String)?.trim()?.takeIf { it.isNotBlank() }


    /**
     * Reads the numbers a provider publishes beside its answer, or nulls when it publishes none.
     *
     * `Retry-After` is resolved to a wait here, because its units are the provider's choice:
     * seconds, a decimal number of seconds, or an HTTP date. The `x-ratelimit-*` fields are the
     * counters Groq, OpenRouter and Cloudflare send on every reply; only these seven are read, in
     * fixed spellings, so no other header ever reaches the free-budget policy. Counters are read
     * as integers and a value that does not parse is treated as absent rather than as zero.
     */
    internal fun rateLimitHeaders(response: Response): ProviderFailureSignals.RateLimitHeaders =
        ProviderFailureSignals.RateLimitHeaders(
            retryAfterSeconds = ProviderFailureSignals.parseRetryAfterSeconds(
                response.header("Retry-After"), System.currentTimeMillis()),
            remainingRequests = response.header("x-ratelimit-remaining-requests")?.trim()?.toIntOrNull(),
            remainingTokens = response.header("x-ratelimit-remaining-tokens")?.trim()?.toIntOrNull(),
            limitRequests = response.header("x-ratelimit-limit-requests")?.trim()?.toIntOrNull(),
            resetRequestsSeconds = ProviderFailureSignals.parseDurationSeconds(
                response.header("x-ratelimit-reset-requests")),
            resetTokensSeconds = ProviderFailureSignals.parseDurationSeconds(
                response.header("x-ratelimit-reset-tokens")),
            limitTokens = response.header("x-ratelimit-limit-tokens")?.trim()?.toIntOrNull())

    private fun failureMessage(status: Int, reason: String?): String =
        "선택 모델 응답 실패 (HTTP $status)" + when (reason) {
            "too-large" -> " · 무료 모델이 요청 크기를 거절했습니다. 문맥을 줄여 다시 시도하세요"
            "cooling-down" -> " · 무료 요청 한도에 도달했습니다. 잠시 후 다시 시도하세요"
            "unavailable" -> " · 무료 제공자가 일시적으로 응답하지 않습니다. 잠시 후 다시 시도하세요"
            "payment" -> " · 무료 제공자가 결제를 요구합니다. 호출하지 않습니다"
            "auth" -> " · 무료 모델 인증을 확인하세요"
            "retired" -> " · 무료 제공자가 이 모델을 더 이상 제공하지 않습니다"
            else -> ""
        }

    /** The subscription route is deliberately isolated from paid Chat Completions.
     * No paid service tier, unsupported parameters, tools, or stored response IDs. */
    fun subscriptionBody(model: String, messages: JSONArray): JSONObject {
        val input = JSONArray()
        for (i in 0 until messages.length()) {
            val item = messages.getJSONObject(i)
            val role = item.getString("role").let { if (it == "system") "developer" else it }
            require(role in setOf("developer", "user", "assistant"))
            input.put(JSONObject().put("role", role).put("content", item.getString("content")))
        }
        return JSONObject().put("model", model).put("input", input).put("store", false).put("stream", true)
    }

    /** Accept only a terminal completed event. A partial response must not be
     * displayed as a finished answer or committed to attributed memory. */
    fun readSubscription(source: okio.BufferedSource): LlmPort.Answer =
        readResponsesStream(source, true, null)

    private fun readResponsesStream(source: okio.BufferedSource, subscription: Boolean,
                                    preview: ((String) -> Unit)?,
                                    onOutput: ((Boolean) -> Unit)? = null): LlmPort.Answer {
        fun abort(reason: SubscriptionResponseFailure): Nothing {
            if (subscription) reason.abort()
            // Do not apply subscription billing/limit labels to an ordinary API.
            error("Responses API 스트림 미완료 · " + when (reason) {
                SubscriptionResponseFailure.OUTPUT_LIMIT -> "출력 한도"
                SubscriptionResponseFailure.FILTER -> "콘텐츠 정책"
                SubscriptionResponseFailure.UNSUPPORTED -> "지원하지 않는 출력"
                SubscriptionResponseFailure.CANCELLED -> "취소"
                SubscriptionResponseFailure.STREAM_ENDED -> "완료 이벤트 없음"
                else -> "응답 상태 또는 형식 오류"
            })
        }
        var remaining = MAX_RESPONSE_BYTES
        val data = StringBuilder()
        val delta = StringBuilder()
        var eventName: String? = null
        var responseId: String? = null
        // Do not let a text delta become a completed answer if another output
        // type or a different response was observed in this same stream.
        fun bindResponseId(value: Any?) {
            val id = value as? String ?: abort(SubscriptionResponseFailure.INVALID_TERMINAL)
            if (id.isBlank() || (responseId != null && responseId != id))
                abort(SubscriptionResponseFailure.INVALID_TERMINAL)
            responseId = id
        }
        fun finishEvent(): LlmPort.Answer? {
            val name = eventName
            eventName = null
            if (data.isEmpty()) return null
            val event = StrictCommandJson.objectValue(data.toString(), MAX_RESPONSE_BYTES.toInt())
            data.setLength(0)
            val type = event.opt("type") as? String ?: abort(SubscriptionResponseFailure.INVALID_TERMINAL)
            if (name != null && name != "message" && name != type)
                abort(SubscriptionResponseFailure.INVALID_TERMINAL)
            if (event.has("response_id")) bindResponseId(event.opt("response_id"))
            event.optJSONObject("response")?.let { response ->
                if (response.has("id")) bindResponseId(response.opt("id"))
            }
            return when (type) {
                "response.output_item.added", "response.output_item.done" -> {
                    val item = event.optJSONObject("item") ?: abort(SubscriptionResponseFailure.INVALID_TERMINAL)
                    if (item.opt("type") !in setOf("message", "reasoning"))
                        abort(SubscriptionResponseFailure.UNSUPPORTED)
                    if (item.opt("type") == "message" && item.has("role") && item.opt("role") != "assistant")
                        abort(SubscriptionResponseFailure.INVALID_TERMINAL)
                    if (type == "response.output_item.done" && item.opt("type") == "message" &&
                        item.has("status") && item.opt("status") != "completed")
                        abort(SubscriptionResponseFailure.MESSAGE_INCOMPLETE)
                    null
                }
                "response.content_part.added", "response.content_part.done" -> {
                    val part = event.optJSONObject("part") ?: abort(SubscriptionResponseFailure.INVALID_TERMINAL)
                    if (part.opt("type") != "output_text") abort(SubscriptionResponseFailure.UNSUPPORTED)
                    null
                }
                "response.refusal.delta", "response.refusal.done",
                "response.function_call_arguments.delta", "response.function_call_arguments.done" ->
                    abort(SubscriptionResponseFailure.UNSUPPORTED)
                "response.output_text.delta" -> {
                    val text = event.opt("delta") as? String ?: abort(SubscriptionResponseFailure.INVALID_TERMINAL)
                    delta.append(text); check(delta.length <= MAX_RESPONSE_BYTES)
                    if (text.isNotEmpty()) onOutput?.invoke(true)
                    // Publish cumulative, bounded visible text only. Never reasoning or tool deltas.
                    // Once past the cap, avoid repeated copies/notifications.
                    if (preview != null && delta.length <= HintStreamPolicy.MAX_CHARS)
                        HintStreamPolicy.preview(delta.toString())?.let(preview)
                    null
                }
                "response.failed", "response.incomplete", "response.cancelled", "error" ->
                    abort(subscriptionFailure(type, event))
                "response.completed" -> {
                    val response = event.getJSONObject("response")
                    if (!subscription && response.has("error") && !response.isNull("error"))
                        abort(SubscriptionResponseFailure.INVALID_TERMINAL)
                    if (response.optString("status") != "completed") {
                        val status = response.optString("status")
                        when (status) {
                            "failed", "incomplete", "cancelled" -> abort(subscriptionFailure("response.$status", event))
                            else -> abort(SubscriptionResponseFailure.INVALID_TERMINAL)
                        }
                    }
                    val usage = if (subscription) null else response.optJSONObject("usage")?.let {
                        FreeModelAdmission.Usage(tokenCount(it.opt("input_tokens")), tokenCount(it.opt("output_tokens")))
                    }
                    LlmPort.Answer(completedOutput(response, if (subscription) delta.toString() else null, subscription),
                        reportedModel(response), usage)
                }
                else -> null
            }
        }
        while (!source.exhausted()) {
            check(remaining > 0) { "AI 스트림 응답 길이 초과" }
            val wire = StrictCommandJson.readWireLine(source, remaining)
            remaining -= wire.bytes
            val line = wire.text
            if (line.isEmpty()) finishEvent()?.let { return it }
            else if (line.startsWith("event:")) {
                eventName = line.substring(6).removePrefix(" ").ifEmpty { null }
            } else if (line.startsWith("data:")) {
                if (data.isNotEmpty()) data.append('\n')
                data.append(line.substring(5).removePrefix(" "))
            }
        }
        abort(SubscriptionResponseFailure.STREAM_ENDED)
    }

    /** Chat SSE is admitted only for opted-in, unmanaged realtime hints.
     * A stop choice and a complete [DONE] event are both required; partials
     * never acquire execution authority or become the saved final answer. */
    private fun readChatStream(source: okio.BufferedSource, preview: ((String) -> Unit)?,
                               onOutput: ((Boolean) -> Unit)?): LlmPort.Answer {
        var remaining = MAX_RESPONSE_BYTES
        val data = StringBuilder()
        val visible = StringBuilder()
        var eventName: String? = null
        var responseId: String? = null
        var model: String? = null
        var stopped = false
        var usage: FreeModelAdmission.Usage? = null
        var usageSeen = false
        fun incomplete(): Nothing = error("Chat Completions 스트림 미완료 · 응답 상태 또는 형식 오류")
        fun bind(value: Any?, previous: String?): String {
            val id = value as? String ?: incomplete()
            if (id.isBlank() || (previous != null && previous != id)) incomplete()
            return id
        }
        fun finishEvent(): LlmPort.Answer? {
            val name = eventName
            eventName = null
            if (data.isEmpty()) return null
            val payload = data.toString()
            data.setLength(0)
            if (name != null && name != "message") incomplete()
            if (payload == "[DONE]") {
                if (!stopped) incomplete()
                val text = visible.toString().trim()
                check(text.isNotBlank()) { "빈 AI 답변 또는 응답 형식 오류" }
                return LlmPort.Answer(text, model, usage)
            }
            val chunk = StrictCommandJson.objectValue(payload, MAX_RESPONSE_BYTES.toInt())
            if (chunk.has("error") && !chunk.isNull("error")) incomplete()
            if (chunk.has("id")) responseId = bind(chunk.opt("id"), responseId)
            if (chunk.has("model")) model = bind(chunk.opt("model"), model)
            if (chunk.has("object") && chunk.opt("object") != "chat.completion.chunk") incomplete()
            val choices = chunk.optJSONArray("choices") ?: incomplete()
            if (chunk.has("usage") && !chunk.isNull("usage")) {
                // Usage is optional for compatible endpoints. Do not request
                // extra parameters or invent counts when it is absent.
                if (usageSeen) incomplete()
                val row = chunk.optJSONObject("usage") ?: incomplete()
                usage = FreeModelAdmission.Usage(tokenCount(row.opt("prompt_tokens")),
                    tokenCount(row.opt("completion_tokens")))
                usageSeen = true
            }
            if (choices.length() == 0) {
                if (!stopped || !usageSeen || chunk.optJSONObject("usage") == null) incomplete()
                return null
            }
            if (stopped || choices.length() != 1) incomplete()
            val choice = choices.optJSONObject(0) ?: incomplete()
            if (choice.has("index") && tokenCount(choice.opt("index")) != 0) incomplete()
            val delta = choice.optJSONObject("delta") ?: incomplete()
            if (delta.has("role") && delta.opt("role") != "assistant") incomplete()
            if ((delta.has("tool_calls") && !delta.isNull("tool_calls") &&
                    delta.optJSONArray("tool_calls")?.length() != 0) ||
                (delta.has("function_call") && !delta.isNull("function_call")))
                error("지원되지 않는 모델 도구 응답")
            if (delta.has("refusal") && !delta.isNull("refusal") && delta.opt("refusal") != "")
                error("AI 요청 거부 · 최종 답변 없음")
            // reasoning_content/reasoning are deliberately ignored.
            if (delta.has("content") && !delta.isNull("content")) {
                val content = delta.opt("content") as? String ?: incomplete()
                visible.append(content)
                check(visible.length <= MAX_RESPONSE_BYTES) { "AI 스트림 응답 길이 초과" }
                if (content.isNotEmpty()) onOutput?.invoke(true)
                if (content.isNotEmpty() && preview != null && visible.length <= HintStreamPolicy.MAX_CHARS)
                    HintStreamPolicy.preview(visible.toString())?.let(preview)
            }
            if (choice.has("finish_reason") && !choice.isNull("finish_reason")) {
                when (choice.opt("finish_reason")) {
                    "stop" -> stopped = true
                    "length" -> error("답변이 상한에서 잘렸습니다 · 문맥을 줄여 다시 시도하세요")
                    else -> incomplete()
                }
            }
            return null
        }
        while (!source.exhausted()) {
            val wire = StrictCommandJson.readWireLine(source, remaining)
            remaining -= wire.bytes
            val line = wire.text
            if (line.isEmpty()) finishEvent()?.let { return it }
            else if (line.startsWith("event:")) eventName = line.substring(6).removePrefix(" ").ifEmpty { null }
            else if (line.startsWith("data:")) {
                if (data.isNotEmpty()) data.append('\n')
                data.append(line.substring(5).removePrefix(" "))
            }
        }
        incomplete()
    }

    /** One terminal output contract, with the existing subscription-only delta fallback. */
    private fun completedOutput(response: JSONObject, fallback: String?, subscription: Boolean): String {
        val texts = mutableListOf<String>()
        val answer = if (response.has("output")) {
            val output = response.optJSONArray("output") ?: error("AI 최종 응답 형식 오류")
            for (i in 0 until output.length()) {
                val item = output.optJSONObject(i) ?: error("AI 최종 응답 형식 오류")
                val itemType = item.opt("type") as? String ?: error("AI 최종 응답 형식 오류")
                check(itemType in setOf("message", "reasoning")) { "지원되지 않는 AI 출력" }
                if (itemType != "message") continue
                if ((!subscription || item.has("status")) && item.opt("status") != "completed") {
                    if (subscription) SubscriptionResponseFailure.MESSAGE_INCOMPLETE.abort()
                    error("AI 최종 메시지가 완료되지 않았습니다")
                }
                check((subscription && !item.has("role")) || item.opt("role") == "assistant") { "AI 응답 역할 오류" }
                val parts = item.optJSONArray("content") ?: error("AI 최종 응답 형식 오류")
                for (j in 0 until parts.length()) {
                    val part = parts.optJSONObject(j) ?: error("AI 최종 응답 형식 오류")
                    when (part.opt("type")) {
                        "output_text" -> texts.add(part.opt("text") as? String ?: error("AI 최종 응답 형식 오류"))
                        "refusal" -> error("AI 요청 거부 · 최종 답변 없음")
                        else -> error("지원되지 않는 AI 응답 형식")
                    }
                }
            }
            texts.joinToString("\n")
        } else checkNotNull(fallback) { "Responses API 최종 출력 없음" }
        val clean = answer.trim()
        if (clean.isBlank()) {
            if (subscription) SubscriptionResponseFailure.EMPTY.abort()
            error("빈 AI 답변 또는 응답 형식 오류")
        }
        return clean
    }

    /** Retain only documented codes, not the provider's free-text error or response payload. */
    private fun subscriptionFailure(type: String, event: JSONObject): SubscriptionResponseFailure {
        val response = event.optJSONObject("response")
        val code = sequenceOf(response?.optJSONObject("error")?.opt("code"),
            event.optJSONObject("error")?.opt("code"), event.opt("code"))
            .filterIsInstance<String>().firstOrNull { it.isNotBlank() }
        when (code) {
            "subscription_sharing_usage_limit_exceeded", "rate_limit_exceeded" -> return SubscriptionResponseFailure.LIMIT
            "subscription_sharing_usage_unavailable" -> return SubscriptionResponseFailure.UNAVAILABLE
            "subscription_sharing_unsupported_capability" -> return SubscriptionResponseFailure.UNSUPPORTED
            "server_error" -> return SubscriptionResponseFailure.SERVER
            "content_filter" -> return SubscriptionResponseFailure.FILTER
        }
        return when (type) {
            "response.incomplete" -> when (response?.optJSONObject("incomplete_details")?.opt("reason")) {
                "max_output_tokens" -> SubscriptionResponseFailure.OUTPUT_LIMIT
                "max_messages" -> SubscriptionResponseFailure.MESSAGE_LIMIT
                "content_filter" -> SubscriptionResponseFailure.FILTER
                "steered" -> SubscriptionResponseFailure.STEERED
                else -> SubscriptionResponseFailure.INCOMPLETE
            }
            "response.cancelled" -> SubscriptionResponseFailure.CANCELLED
            "response.failed" -> SubscriptionResponseFailure.FAILED
            else -> SubscriptionResponseFailure.EVENT_ERROR
        }
    }
}
