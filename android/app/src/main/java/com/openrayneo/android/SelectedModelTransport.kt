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
    private enum class Wire { CHAT, SUBSCRIPTION, RESPONSES, RESPONSES_SSE }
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
        }
        val body = JSONObject().put("model", profile.model).put("stream", false).put("messages", messages)
        // OpenRouter's free slug is not an upstream-provider restriction. Ask the router
        // to refuse nonzero text/request/image prices and avoid its hidden provider retries.
        // This does not prove the selected upstream's provenance or the account's billing state.
        if (route.kind == FreeModelAdmission.Kind.FREE && route.provider == "openrouter")
            body.put("provider", JSONObject().put("allow_fallbacks", false)
                .put("max_price", JSONObject().put("prompt", 0).put("completion", 0)
                    .put("request", 0).put("image", 0)))
        val answerBudget = route.answerBudget(answerTokens)
        // Only a parameter the registry has verified for this provider is written, and with the
        // exact amount that is reserved. An unverified provider gets a body identical to before.
        if (route.kind == FreeModelAdmission.Kind.FREE && route.outputCapParam != null && answerBudget > 0)
            body.put(route.outputCapParam, answerBudget)
        if (profile.reasoningEffort != AiModelSelection.ReasoningEffort.DEFAULT) {
            require(AiModelSelection.reasoningValid(profile) && route.kind == FreeModelAdmission.Kind.FREE &&
                route.outputCapParam == "max_completion_tokens" && answerBudget > 0) { "현재 모델의 추론 단계 또는 무료 출력 한도를 확인하세요." }
            body.put("reasoning_effort", profile.reasoningEffort.wire).put("include_reasoning", false)
        }
        return body
    }

    override fun request(profile: AiModelSelection.Profile, messages: JSONArray): Request =
        request(profile, messages, DEFAULT_ANSWER_TOKENS)

    /**
     * [answerTokens] is what this call is allowed to produce. The default fits a spoken hint or a
     * tool proposal; a call that legitimately needs a longer answer (a session summary) asks for
     * it, so the reservation and the provider's own bound stay the same number.
     */
    fun request(profile: AiModelSelection.Profile, messages: JSONArray, answerTokens: Int): Request {
        require(AiModelSelection.reasoningValid(profile)) { "현재 모델에서 지원하지 않는 추론 단계입니다." }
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
        val body = body(profile, messages, answerTokens, route)
        val reservation = when (val outcome = admission.admit(route, body.toString(), answerTokens)) {
            is FreeModelAdmission.Outcome.Refused ->
                throw ModelCallRefusal(ModelCallRefusal.of(outcome.code), outcome.code, outcome.message)
            is FreeModelAdmission.Outcome.Managed -> outcome.reservation
            FreeModelAdmission.Outcome.Unmanaged -> null
        }
        val builder = Request.Builder().url(url)
            .tag(Wire::class.java, when {
                profile.streamsResponses -> Wire.RESPONSES_SSE
                profile.usesResponses -> Wire.RESPONSES
                else -> Wire.CHAT
            })
            .apply {
                if (profile.streamsResponses) header("Accept", "text/event-stream, application/json")
                else if (profile.usesResponses) header("Accept", "application/json")
            }
            .apply { if (profile.key.isNotBlank()) header("Authorization", "Bearer ${profile.key}") }
        if (reservation != null) builder.tag(FreeModelAdmission.Reservation::class.java, reservation)
        // The failure path needs the same bucket the reservation was charged to; a host-only
        // lookup would charge a sibling model's refusal to the whole provider again.
        if (route.kind == FreeModelAdmission.Kind.FREE) builder.tag(FreeModelAdmission.Route::class.java, route)
        return builder.post(body.toString().toRequestBody("application/json".toMediaType())).build()
    }

    override fun read(response: Response): LlmPort.Answer = readObserved(response, null)

    /** Observation only: true means a non-empty text delta was parsed; false means
     * the entire answer was validated. No partial text crosses this callback. */
    fun read(response: Response, onOutput: (Boolean) -> Unit): LlmPort.Answer =
        readObserved(response, onOutput)

    /** A preview listener can only receive output_text deltas from an already-streaming response.
     * The authoritative terminal parser and billing settlement are unchanged. */
    fun readPreview(response: Response, onOutput: (Boolean) -> Unit, onPreview: (String) -> Unit): LlmPort.Answer =
        readObserved(response, onOutput, onPreview)

    private fun readObserved(response: Response, onOutput: ((Boolean) -> Unit)?,
                             onPreview: ((String) -> Unit)? = null): LlmPort.Answer {
        val answer = readWire(response, onOutput, onPreview)
        onOutput?.invoke(false)
        return answer
    }

    private fun readWire(response: Response, onOutput: ((Boolean) -> Unit)?,
                         onPreview: ((String) -> Unit)?): LlmPort.Answer {
        val wire = response.request.tag(Wire::class.java)
        if (wire == Wire.SUBSCRIPTION) {
            check(response.isSuccessful) { "ChatGPT 구독 응답 실패 (HTTP ${response.code})" }
            return readResponseStream(checkNotNull(response.body).source(), subscription = true,
                onDelta = { onOutput?.invoke(true) }, onPreview = onPreview)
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
            val headers = rateLimitHeaders(response, errorBody = detail)
            if (openRouterPriceFiltered(route, response.code, detail))
                throw ModelCallRefusal(TransportFailure.BLOCKED, "route-filtered",
                    "선택 모델 응답 실패 (HTTP 404) · 현재 0원 가격 조건을 충족하는 제공자가 없습니다. 가격 제한을 유지하며 연결을 다시 확인하세요")
            val reason = admission.noteFailure(route, response.code, headers.retryAfterSeconds, detail, headers)
            // Keep the fixed prefix DshRelay maps to a diagnostic category, and add only the
            // operational next step - never a provider body, URL, key or conversation text.
            throw ModelCallRefusal(TransportFailure.ofHttp(response.code) ?: TransportFailure.SERVER,
                reason ?: "http-${response.code}", failureMessage(response.code, reason))
        }
        val source = checkNotNull(response.body).source()
        val responses = wire == Wire.RESPONSES || wire == Wire.RESPONSES_SSE
        val eventStream = response.header("Content-Type")?.substringBefore(';')?.trim()
            ?.equals("text/event-stream", ignoreCase = true) == true
        if (responses && eventStream) {
            check(wire == Wire.RESPONSES_SSE) { "선택한 JSON API 형식과 응답 형식이 다릅니다" }
            val answer = readResponseStream(source, subscription = false, onDelta = { onOutput?.invoke(true) }, onPreview = onPreview)
            admission.settle(response.request.tag(FreeModelAdmission.Reservation::class.java), answer.usage)
            admission.noteRateLimitHeaders(route, rateLimitHeaders(response))
            return answer
        }
        // A streaming request may receive a complete JSON result from a compatible
        // provider. Accept the one response; never issue another request to change format.
        check(!source.request(MAX_RESPONSE_BYTES + 1)) { "AI 응답 길이 초과" }
        val raw = if (responses) StrictCommandJson.decodeUtf8(source.readByteArray()) else source.readUtf8()
        val body = StrictCommandJson.objectValue(raw, MAX_RESPONSE_BYTES.toInt())
        val usage = usageOf(body, responses)
        admission.settle(response.request.tag(FreeModelAdmission.Reservation::class.java), usage)
        // A successful reply is where a provider says its bucket is spent before refusing: the
        // remaining counters and the reset it names are learned here, not only at the 429.
        admission.noteRateLimitHeaders(route, rateLimitHeaders(response))
        if (responses) return ordinaryCompleted(body, usage)
        val choice = body.getJSONArray("choices").getJSONObject(0)
        val finish = choice.optString("finish_reason")
        check(finish == "stop") {
            // A cut answer is reported as itself: it must never be shown as a finished one, and
            // the reservation it was charged against stayed honest either way.
            if (finish == "length") "답변이 상한에서 잘렸습니다 · 문맥을 줄여 다시 시도하세요" else "AI 답변 미완료"
        }
        val message = choice.getJSONObject("message")
        check(!message.has("tool_calls") || message.isNull("tool_calls") ||
            message.optJSONArray("tool_calls")?.length() == 0) { "지원되지 않는 모델 도구 응답" }
        val answer = (message.opt("content") as? String)?.trim()?.takeIf { it.isNotBlank() }
            ?: error("빈 AI 답변 또는 응답 형식 오류")
        return LlmPort.Answer(answer, reportedModel(body), usage)
    }

    private fun usageOf(body: JSONObject, responses: Boolean): FreeModelAdmission.Usage? =
        body.optJSONObject("usage")?.let { row ->
            FreeModelAdmission.Usage(tokenCount(row.opt(if (responses) "input_tokens" else "prompt_tokens")),
                tokenCount(row.opt(if (responses) "output_tokens" else "completion_tokens")))
        }

    private fun ordinaryCompleted(body: JSONObject, usage: FreeModelAdmission.Usage? = usageOf(body, true)): LlmPort.Answer {
        check(!body.has("error") || body.isNull("error")) { "AI 응답에서 오류가 보고되었습니다" }
        check(body.opt("status") == "completed") { "Responses API 답변 미완료 · 선택 모델과 출력 한도를 확인하세요" }
        return LlmPort.Answer(completedOutput(body, null, subscription = false), reportedModel(body), usage)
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
     * seconds, a decimal number of seconds, or an HTTP date. Relative request/token resets
     * are distinct from OpenRouter's absolute Unix-millisecond reset on its platform 429.
     * OpenRouter also documents the platform reset inside error.metadata.headers.
     * A generic reset does not establish a daily request limit or a token balance;
     * use it as a wait hint, not as a learned budget. Never retain the error body.
     */
    internal fun rateLimitHeaders(response: Response, nowMs: Long = System.currentTimeMillis(),
                                  errorBody: String? = null): ProviderFailureSignals.RateLimitHeaders {
        val retry = ProviderFailureSignals.parseRetryAfterSeconds(response.header("Retry-After"), nowMs)
        val platform429 = response.code == 429 && response.request.url.host == "openrouter.ai"
        val reset = if (platform429) openRouterResetSeconds(response.header("X-RateLimit-Reset"), nowMs) else null
        val metadataReset = if (platform429) openRouterMetadataResetSeconds(errorBody, nowMs) else null
        return ProviderFailureSignals.RateLimitHeaders(
            retryAfterSeconds = listOfNotNull(retry, reset, metadataReset).maxOrNull(),
            remainingRequests = response.header("x-ratelimit-remaining-requests")?.trim()?.toIntOrNull(),
            remainingTokens = response.header("x-ratelimit-remaining-tokens")?.trim()?.toIntOrNull(),
            limitRequests = response.header("x-ratelimit-limit-requests")?.trim()?.toIntOrNull(),
            resetRequestsSeconds = ProviderFailureSignals.parseDurationSeconds(
                response.header("x-ratelimit-reset-requests")),
            resetTokensSeconds = ProviderFailureSignals.parseDurationSeconds(
                response.header("x-ratelimit-reset-tokens")),
            limitTokens = response.header("x-ratelimit-limit-tokens")?.trim()?.toIntOrNull())
    }

    private fun openRouterResetSeconds(raw: String?, nowMs: Long): Long? {
        val at = raw?.trim()?.toLongOrNull() ?: return null
        if (nowMs < 0 || at <= nowMs) return null
        val delta = at - nowMs
        val seconds = delta / 1_000L + if (delta % 1_000L == 0L) 0L else 1L
        return seconds.takeIf { it <= 604_800L }
    }

    // Only the documented platform limiter's structured metadata is evidence about
    // this shared free bucket. An upstream provider's raw headers may use other units.
    private fun openRouterMetadataResetSeconds(detail: String?, nowMs: Long): Long? {
        if (detail == null) return null
        val error = runCatching {
            StrictCommandJson.objectValue(detail, ProviderFailureSignals.MAX_BODY_SCAN).optJSONObject("error")
        }.getOrNull() ?: return null
        if ((error.opt("code") as? Number)?.toDouble() != 429.0) return null
        val metadata = error.optJSONObject("metadata") ?: return null
        if (metadata.opt("limit_source") != "openrouter_free_tier_per_minute") return null
        val raw = metadata.optJSONObject("headers")?.opt("X-RateLimit-Reset") as? String
        return openRouterResetSeconds(raw, nowMs)
    }

    // A documented OpenRouter price-filter refusal is not a retired model.
    // Keep the reservation, never widen the price cap, and do not auto-failover.
    private fun openRouterPriceFiltered(route: FreeModelAdmission.Route?, status: Int, detail: String?): Boolean {
        if (status != 404 || route?.kind != FreeModelAdmission.Kind.FREE ||
            route.provider != "openrouter" || detail == null) return false
        val error = runCatching {
            StrictCommandJson.objectValue(detail, ProviderFailureSignals.MAX_BODY_SCAN).optJSONObject("error")
        }.getOrNull() ?: return false
        return (error.opt("code") as? Number)?.toDouble() == 404.0 &&
            error.opt("message") == "No endpoints found that satisfy the max price for this request"
    }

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

    /** Keep the existing subscription entry point and failure categories. */
    fun readSubscription(source: okio.BufferedSource): LlmPort.Answer =
        readResponseStream(source, subscription = true)

    /** Both Responses wire formats deliver only an authoritative terminal answer.
     * Ordinary SSE never promotes a partial delta to a tool proposal or saved answer.
     * Subscription retains its existing terminal-without-output compatibility. */
    private fun readResponseStream(source: okio.BufferedSource, subscription: Boolean,
                                   onDelta: (() -> Unit)? = null,
                                   onPreview: ((String) -> Unit)? = null): LlmPort.Answer {
        val prefix = onPreview?.let { HintStreamPolicy.Prefix() }
        var remaining = MAX_RESPONSE_BYTES
        val data = StringBuilder()
        val delta = StringBuilder()
        var eventName: String? = null
        fun fail(type: String, event: JSONObject): Nothing {
            if (subscription) subscriptionFailure(type, event).abort()
            error(when (type) {
                "response.incomplete" -> "Responses API 답변 미완료 · 선택 모델과 출력 한도를 확인하세요"
                "response.cancelled" -> "Responses API 응답이 취소되었습니다"
                else -> "Responses API 응답 생성 실패"
            })
        }
        fun finishEvent(): LlmPort.Answer? {
            val name = eventName
            eventName = null
            if (data.isEmpty()) return null
            val event = StrictCommandJson.objectValue(data.toString(), MAX_RESPONSE_BYTES.toInt())
            data.setLength(0)
            val type = event.opt("type") as? String ?: error("AI 응답 이벤트 형식 오류")
            if (!subscription) check(name == null || name == "message" || name == type) { "AI 응답 이벤트 종류 불일치" }
            return when (type) {
                "response.output_text.delta" -> {
                    val text = event.opt("delta") as? String ?: error("AI 응답 형식 오류")
                    if (subscription) { delta.append(text); check(delta.length <= MAX_RESPONSE_BYTES) }
                    if (text.isNotEmpty()) {
                        onDelta?.invoke()
                        if (name == null || name == "message" || name == type) {
                            prefix?.append(text, event.opt("item_id") as? String,
                                tokenCount(event.opt("output_index")), tokenCount(event.opt("content_index")),
                                tokenCount(event.opt("sequence_number")))?.let { onPreview?.invoke(it) }
                        } else prefix?.stop()
                    }
                    null
                }
                "response.failed", "response.incomplete", "response.cancelled", "error" -> fail(type, event)
                "response.output_item.added", "response.output_item.done" -> {
                    if (event.optJSONObject("item")?.opt("type") !in setOf("message", "reasoning"))
                        prefix?.stop()
                    if (!subscription) {
                        val item = event.optJSONObject("item") ?: error("AI 출력 항목 형식 오류")
                        check(item.opt("type") in setOf("message", "reasoning")) { "지원되지 않는 AI 출력" }
                    }
                    null
                }
                "response.function_call_arguments.delta", "response.function_call_arguments.done",
                "response.refusal.delta", "response.refusal.done" -> {
                    prefix?.stop()
                    check(subscription) { "지원되지 않는 AI 출력 또는 요청 거부" }
                    null
                }
                "response.completed" -> {
                    val response = event.getJSONObject("response")
                    if (!subscription) ordinaryCompleted(response)
                    else {
                        if (response.optString("status") != "completed") {
                            val status = response.optString("status")
                            when (status) {
                                "failed", "incomplete", "cancelled" -> fail("response.$status", event)
                                else -> SubscriptionResponseFailure.INVALID_TERMINAL.abort()
                            }
                        }
                        LlmPort.Answer(completedOutput(response, delta.toString(), subscription = true), reportedModel(response))
                    }
                }
                else -> null
            }
        }
        while (!source.exhausted()) {
            val line = StrictCommandJson.readWireLine(source, remaining)
            remaining -= line.bytes
            val text = line.text
            if (text.isEmpty()) finishEvent()?.let { return it }
            else if (text.startsWith("data:")) {
                if (data.isNotEmpty()) data.append('\n')
                data.append(text.substring(5).removePrefix(" "))
            } else if (text.startsWith("event:")) {
                eventName = text.substring(6).removePrefix(" ")
            }
        }
        if (subscription) SubscriptionResponseFailure.STREAM_ENDED.abort()
        error("Responses API 스트림이 완료되기 전에 종료되었습니다 · 연결을 확인하세요")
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
