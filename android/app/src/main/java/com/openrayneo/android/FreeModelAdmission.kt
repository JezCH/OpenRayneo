// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.net.URI

/**
 * Client-side 0-won admission for app-owned remote text inference (roadmap B0, ledger §19.7 G1).
 *
 * Every remote text request of this app passes [SelectedModelTransport], so that is the one
 * place where a free provider can be recognised, a request can be refused before it is sent,
 * and provider-reported usage can be settled afterwards. This class is only policy: no
 * network, no credentials, no Android types and no storage. The caller keeps doing the I/O.
 *
 * Only two cases change today's behaviour:
 *  - a provider on the free allowlist gets its published free request/token budget reserved
 *    before the request leaves the phone and settled from the reported `usage`;
 *  - a newly selected custom endpoint on a blocked supply chain is refused.
 * Legacy connections, the ChatGPT subscription route, phone loopback servers and any other
 * paid or unknown endpoint are [Kind.UNMANAGED] and keep the existing behaviour (GT-02/05).
 *
 * Reservation is deliberate, not exact: a provider can still answer 429 for shared or
 * account-specific limits, and a request may be refused that would in fact have fitted.
 * Refusing is the safe direction because no free bucket may be spent on a paid fallback.
 */
internal class FreeModelAdmission(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val providers: Map<String, Provider> = DEFAULT_PROVIDERS
) {
    enum class Kind { FREE, BLOCKED, UNMANAGED }

    /** Published free budget. A zero field means the provider does not publish that limit here. */
    data class Limit(
        val requestsPerMinute: Int = 0,
        val tokensPerMinute: Int = 0,
        val requestsPerDay: Int = 0,
        val tokensPerDay: Int = 0
    )

    data class Provider(val id: String, val limit: Limit, val note: String, val accepts: (String) -> Boolean = { true })

    data class Route(val provider: String, val kind: Kind, val limit: Limit?, val note: String)

    data class Usage(val promptTokens: Int?, val completionTokens: Int?) {
        val total: Int? get() = if (promptTokens == null && completionTokens == null) null
            else (promptTokens ?: 0) + (completionTokens ?: 0)
    }

    /** Marks one admitted request so its reservation can be settled from the response. */
    data class Reservation(val provider: String, val tokens: Int, val at: Long)

    data class Snapshot(val provider: String, val minuteTokens: Int, val minuteRequests: Int,
                        val dayTokens: Int, val dayRequests: Int, val unknownUsage: Int, val note: String)

    sealed class Outcome {
        data class Managed(val reservation: Reservation) : Outcome()
        object Unmanaged : Outcome()
        data class Refused(val code: String, val message: String) : Outcome()
    }

    private data class Charge(val at: Long, val tokens: Int, val requests: Int)
    private val lock = Any()
    private val ledgers = mutableMapOf<String, ArrayDeque<Charge>>()
    private val coolingUntil = mutableMapOf<String, Long>()
    private val inputCeiling = mutableMapOf<String, Int>()
    private val ineligible = mutableMapOf<String, String>()
    private val usageUnknown = mutableMapOf<String, Int>()

    /** Resolves the provider a selected profile would talk to. Never mutates the profile. */
    fun route(profileId: String, url: String, model: String): Route {
        if (profileId == AiModelSelection.LEGACY || profileId == AiModelSelection.CHATGPT_PLAN)
            return unmanaged(profileId)
        val host = hostOf(url) ?: return unmanaged(url)
        providers[host]?.let { provider ->
            return if (provider.accepts(model.trim()))
                Route(provider.id, Kind.FREE, provider.limit, provider.note)
            else Route(provider.id, Kind.BLOCKED, null,
                "이 무료 공급자에서는 무료 모델만 실행합니다. 유료 모델은 0원 원칙상 호출하지 않습니다")
        }
        if (supplyChainBlocked(host)) return Route("blocked", Kind.BLOCKED, null,
            "비중국계 AI 공급망 원칙에 따라 $host 주소는 실행하지 않습니다")
        return unmanaged(host)
    }

    /** The hosted provider behind a response URL, for failure accounting. */
    fun routeForHost(host: String?): Route? {
        val provider = providers[host?.lowercase()?.trim()] ?: return null
        return Route(provider.id, Kind.FREE, provider.limit, provider.note)
    }

    /**
     * Reserves [body] plus an expected answer against the free budget. [Outcome.Unmanaged]
     * means the selected endpoint is outside this policy and must behave exactly as before.
     */
    fun admit(route: Route, body: String, expectedAnswerTokens: Int = 0): Outcome {
        if (route.kind == Kind.BLOCKED) return Outcome.Refused("blocked", route.note)
        if (route.kind == Kind.UNMANAGED) return Outcome.Unmanaged
        val limit = route.limit ?: return Outcome.Unmanaged
        val input = estimateTokens(body)
        val reserved = input + expectedAnswerTokens.coerceAtLeast(0)
        val now = clock()
        synchronized(lock) {
            ineligible[route.provider]?.let { code -> return Outcome.Refused(code, ineligibleMessage(code)) }
            coolingUntil[route.provider]?.let { until ->
                if (until > now) return Outcome.Refused("cooling-down",
                    "무료 한도에 도달해 ${((until - now + 999) / 1000)}초 동안 요청을 보내지 않습니다 · 유료 경로로 전환하지 않음")
            }
            inputCeiling[route.provider]?.let { ceiling ->
                if (input > ceiling) return Outcome.Refused("too-large",
                    "무료 모델이 이전에 거절한 요청 크기입니다(예상 $input 토큰 / 상한 $ceiling). 문맥을 줄여 다시 시도하세요")
            }
            val ledger = ledgers.getOrPut(route.provider) { ArrayDeque() }
            prune(ledger, now)
            var minuteTokens = 0
            var minuteRequests = 0
            var dayTokens = 0
            var dayRequests = 0
            for (charge in ledger) {
                if (charge.at > now - MINUTE) { minuteTokens += charge.tokens; minuteRequests += charge.requests }
                if (charge.at > now - DAY) { dayTokens += charge.tokens; dayRequests += charge.requests }
            }
            if (limit.requestsPerMinute > 0 && minuteRequests + 1 > limit.requestsPerMinute)
                return Outcome.Refused("requests-minute",
                    "무료 요청 한도(분당 ${limit.requestsPerMinute}회)에 도달했습니다. 잠시 후 다시 시도합니다 · 유료 대체 호출 없음")
            if (limit.requestsPerDay > 0 && dayRequests + 1 > limit.requestsPerDay)
                return Outcome.Refused("requests-day",
                    "무료 일일 요청 한도(${limit.requestsPerDay}회)에 도달했습니다. 한도가 회복될 때까지 기다립니다 · 유료 대체 호출 없음")
            if (limit.tokensPerMinute > 0 && minuteTokens + reserved > limit.tokensPerMinute)
                return Outcome.Refused("tokens-minute",
                    "이번 요청이 무료 분당 토큰 한도를 넘습니다(예상 ${minuteTokens + reserved} / 한도 ${limit.tokensPerMinute}). 문맥을 줄이거나 잠시 후 다시 시도하세요")
            if (limit.tokensPerDay > 0 && dayTokens + reserved > limit.tokensPerDay)
                return Outcome.Refused("tokens-day",
                    "무료 일일 토큰 한도(${limit.tokensPerDay})에 도달했습니다. 한도가 회복될 때까지 기다립니다 · 유료 대체 호출 없음")
            ledger.addLast(Charge(now, reserved, 1))
            return Outcome.Managed(Reservation(route.provider, reserved, now))
        }
    }

    /** Replaces the reservation with the provider's reported usage. Missing usage keeps the
     * reservation, which errs towards a smaller remaining budget rather than a larger one. */
    fun settle(reservation: Reservation?, usage: Usage?) {
        if (reservation == null) return
        val actual = usage?.total
        val now = clock()
        synchronized(lock) {
            val ledger = ledgers.getOrPut(reservation.provider) { ArrayDeque() }
            prune(ledger, now)
            if (actual == null || actual <= 0) {
                usageUnknown[reservation.provider] = (usageUnknown[reservation.provider] ?: 0) + 1
                return
            }
            val delta = actual - reservation.tokens
            if (delta != 0) ledger.addLast(Charge(now, delta, 0))
            coolingUntil.remove(reservation.provider)
            if (ineligible[reservation.provider] == "auth") ineligible.remove(reservation.provider)
        }
    }

    /** Records a provider reply that must change the next admission. Returns a fixed code. */
    fun noteFailure(route: Route?, status: Int, retryAfterSeconds: Long? = null): String? {
        if (route == null || route.limit == null || route.kind != Kind.FREE) return null
        val now = clock()
        val code = when (status) {
            413 -> "too-large"
            429 -> "cooling-down"
            402 -> "payment"
            401, 403 -> "auth"
            else -> return null
        }
        synchronized(lock) {
            when (code) {
                // A rejected payload is above this account's real per-request budget; halve the
                // learned ceiling instead of repeating the identical oversized request.
                "too-large" -> {
                    val budget = route.limit.tokensPerMinute.takeIf { it > 0 } ?: MIN_TOKENS_PER_MINUTE
                    val known = inputCeiling[route.provider] ?: budget
                    inputCeiling[route.provider] = maxOf(MIN_INPUT_CEILING, minOf(known, budget) / 2)
                }
                "cooling-down" -> coolingUntil[route.provider] =
                    now + (retryAfterSeconds ?: 60L).coerceIn(1L, 3_600L) * 1_000L
                "payment" -> ineligible[route.provider] = "payment"
                "auth" -> ineligible[route.provider] = "auth"
            }
        }
        return code
    }

    /** Clears learned failure state after the user edits the profile or reconnects the provider.
     * Spend is deliberately kept: a key change does not restore an already used free bucket. */
    fun clearFailures(provider: String? = null) = synchronized(lock) {
        val targets = if (provider == null) providers.values.map { it.id } else listOf(provider)
        targets.forEach { coolingUntil.remove(it); inputCeiling.remove(it); ineligible.remove(it) }
    }

    /** Free-of-charge view for diagnostics: model calls are never needed to show this. */
    fun snapshot(provider: String): Snapshot = synchronized(lock) {
        val now = clock()
        val ledger = ledgers[provider] ?: ArrayDeque()
        prune(ledger, now)
        var minuteTokens = 0
        var minuteRequests = 0
        var dayTokens = 0
        var dayRequests = 0
        for (charge in ledger) {
            if (charge.at > now - MINUTE) { minuteTokens += charge.tokens; minuteRequests += charge.requests }
            if (charge.at > now - DAY) { dayTokens += charge.tokens; dayRequests += charge.requests }
        }
        Snapshot(provider, minuteTokens, minuteRequests, dayTokens, dayRequests,
            usageUnknown[provider] ?: 0, providers.values.firstOrNull { it.id == provider }?.note.orEmpty())
    }

    /**
     * Conservative token estimate: Hangul and CJK count as one token per character and ASCII
     * as one per 2.5 characters, then a message envelope and 14% headroom. Korean, JSON and
     * code therefore land above their real tokenizer count, so a reservation errs towards
     * refusing a request instead of overshooting a free bucket.
     */
    fun estimateTokens(text: String): Int {
        var ascii = 0
        var wide = 0
        for (character in text) if (character.code < 0x80) ascii++ else wide++
        val raw = wide + (ascii * 2 + 4) / 5
        val withEnvelope = raw + MESSAGE_ENVELOPE_TOKENS
        return withEnvelope + (withEnvelope + 6) / 7
    }

    private fun ineligibleMessage(code: String) = when (code) {
        "payment" -> "무료 제공자가 결제를 요구했습니다. 0원 원칙에 따라 호출하지 않습니다 · 다른 무료 경로를 선택하세요"
        "auth" -> "무료 제공자 인증이 거부되었습니다. 모델 선택에서 연결을 다시 확인하세요"
        else -> "무료 제공자 상태 때문에 호출하지 않습니다"
    }

    private fun unmanaged(source: String) = Route(source, Kind.UNMANAGED, null, "기존 설정 그대로 · 0원 예산 관리 대상 아님")

    private fun hostOf(url: String): String? = runCatching { URI(url.trim()).host?.lowercase() }
        .getOrNull()?.takeIf { it.isNotBlank() }

    private fun prune(ledger: ArrayDeque<Charge>, now: Long) {
        while (ledger.isNotEmpty() && ledger.first().at <= now - DAY) ledger.removeFirst()
        while (ledger.size > MAX_CHARGES) ledger.removeFirst()
    }

    private fun supplyChainBlocked(host: String): Boolean =
        host.contains("deepseek") || BLOCKED_DOMAINS.any { host == it || host.endsWith(".$it") }

    companion object {
        private const val MINUTE = 60_000L
        private const val DAY = 86_400_000L
        private const val MESSAGE_ENVELOPE_TOKENS = 16
        private const val MIN_TOKENS_PER_MINUTE = 8_000
        private const val MIN_INPUT_CEILING = 2_000
        private const val MAX_CHARGES = 4_096

        /** Budgets below are published free tiers recorded in the EDITH ledger (§19.3).
         * They are client-side guards, not an entitlement: the account's own dashboard and
         * the provider's response headers stay authoritative. */
        val DEFAULT_PROVIDERS: Map<String, Provider> = mapOf(
            "api.groq.com" to Provider("groq", Limit(30, 8_000, 1_000, 200_000),
                "Groq 공개 한도 기준 30 RPM·8,000 TPM·1,000 RPD·200,000 TPD · 계정별 실제 한도 우선"),
            "generativelanguage.googleapis.com" to Provider("gemini", Limit(5, 60_000, 100, 250_000),
                "Gemini 무료 API 보수 예산 · 모델별 실제 RPM/RPD는 계정에서 확인 필요"),
            "openrouter.ai" to Provider("openrouter", Limit(20, 0, 50, 0),
                "OpenRouter 무료 모델 20 RPM·50 RPD(무충전) · :free 모델만 허용", { it.endsWith(":free") })
        )

        /** Non-Chinese supply chain rule from the user's fixed constraints. */
        private val BLOCKED_DOMAINS = listOf(
            "deepseek.com", "aliyuncs.com", "dashscope.aliyuncs.com", "alibabacloud.com",
            "moonshot.cn", "zhipuai.cn", "bigmodel.cn", "baichuan-ai.com", "lingyiwanwu.com",
            "minimaxi.com", "minimax.io", "siliconflow.cn", "siliconflow.com", "volces.com",
            "volcengine.com", "baidubce.com", "tencentcloudapi.com", "sensetime.com",
            "iflytek.com", "xf-yun.com", "stepfun.com", "qwen.ai"
        )
    }
}
