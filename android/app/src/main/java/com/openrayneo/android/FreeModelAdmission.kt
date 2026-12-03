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
 * Only three cases change today's behaviour:
 *  - a provider on the free allowlist gets its published free request/token budget reserved
 *    before the request leaves the phone and settled from the reported `usage`;
 *  - a model whose known vendor or base model is blocked is refused regardless of profile
 *    or endpoint, including a previously saved legacy profile and phone loopback;
 *  - a known blocked host is refused before any legacy or custom profile exception.
 * Known free providers use the same budget and model rules for legacy and custom profiles.
 * The separate ChatGPT subscription route and remaining unknown endpoints are unmanaged:
 * that is not proof of a free or verified supply chain (GT-02/05).
 *
 * Reservation is deliberate, not exact: a provider can still answer 429 for shared or
 * account-specific limits, and a request may be refused that would in fact have fitted.
 * Refusing is the safe direction because no free bucket may be spent on a paid fallback.
 */
internal class FreeModelAdmission(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val providers: Map<String, Provider> = DEFAULT_PROVIDERS,
    private val store: DurableTextStore = DurableTextStore.None
) {
    enum class Kind { FREE, BLOCKED, UNMANAGED }

    /** Published free budget. A zero field means the provider does not publish that limit here. */
    data class Limit(
        val requestsPerMinute: Int = 0,
        val tokensPerMinute: Int = 0,
        val requestsPerDay: Int = 0,
        val tokensPerDay: Int = 0
    )

    /**
     * [answerCeiling] is the largest answer this provider's request format lets the app ask for
     * and enforce ([outputCapParam], from [CapabilityRegistry]). Zero means the provider declares
     * no output parameter: the caller's estimate is reserved and nothing is enforced remotely.
     */
    data class Provider(
        val id: String,
        val limit: Limit,
        val note: String,
        val accepts: (String) -> Boolean = { true },
        val answerCeiling: Int = 0,
        val outputCapParam: String? = null
    )

    data class Route(
        val provider: String,
        val kind: Kind,
        val limit: Limit?,
        val note: String,
        val answerCeiling: Int = 0,
        val outputCapParam: String? = null,
        /** True when the refusal is the non-Chinese rule, not the free-model rule. */
        val supplyChainBlocked: Boolean = false
    ) {
        /**
         * The answer size this route reserves and, when it names an output parameter, enforces.
         * Never more than the ceiling, never a negative reservation.
         */
        fun answerBudget(requested: Int): Int =
            if (answerCeiling > 0) requested.coerceIn(1, answerCeiling) else requested.coerceAtLeast(0)
    }

    data class Usage(val promptTokens: Int?, val completionTokens: Int?) {
        val total: Int? get() = if (promptTokens == null && completionTokens == null) null
            else (promptTokens ?: 0) + (completionTokens ?: 0)
    }

    /**
     * Marks one admitted request so its reservation can be settled from the response.
     * [at] is the instant the spend is charged to: a correction belongs to that window, not to
     * the window the answer happens to arrive in. [generation] ties it to the ledger that admitted
     * it, so a settle after an explicit user reset cannot bring back forgotten spend.
     */
    data class Reservation(
        val provider: String,
        val tokens: Int,
        val at: Long,
        val id: Long = 0L,
        val generation: Long = 0L,
        val answerTokens: Int = 0
    )

    data class Snapshot(val provider: String, val minuteTokens: Int, val minuteRequests: Int,
                        val dayTokens: Int, val dayRequests: Int, val unknownUsage: Int, val note: String,
                        val ledgerBroken: Boolean = false)

    /**
     * What the router needs to judge one provider before a call: its published limit, the spend
     * in both windows, and how much of a learned cooldown is left. Read-only; the ledger is
     * pruned exactly as an admission would prune it.
     */
    data class Quota(
        val provider: String,
        val limit: Limit,
        val minuteTokens: Int,
        val minuteRequests: Int,
        val dayTokens: Int,
        val dayRequests: Int,
        val coolingRemainingMillis: Long,
        val ineligible: String? = null
    )

    sealed class Outcome {
        data class Managed(val reservation: Reservation) : Outcome()
        object Unmanaged : Outcome()
        data class Refused(val code: String, val message: String) : Outcome()
    }

    /** One charge, tagged with the reservation that produced it so a settle can correct it. */
    private data class Charge(val at: Long, val tokens: Int, val requests: Int, val reservation: Long = 0L)
    private val lock = Any()
    private val ledgers = mutableMapOf<String, ArrayDeque<Charge>>()
    private val coolingUntil = mutableMapOf<String, Long>()
    private val inputCeiling = mutableMapOf<String, Int>()
    private val ineligible = mutableMapOf<String, String>()
    private val usageUnknown = mutableMapOf<String, Int>()
    private val settled = LinkedHashSet<Long>()
    private var nextReservationId = 1L

    /** Bumped by [resetAfterUserAction]; a reservation from an older ledger is not re-applied. */
    private var generation = 0L

    /**
     * True when the durable ledger can no longer be trusted or written. Free calls then fail
     * closed: a fresh in-memory bucket would spend a new day's quota on every restart, and the
     * provider's own 429 is the only other guard. An explicit [resetAfterUserAction] recovers.
     */
    private var ledgerBroken = false

    init {
        restore()
    }

    /** True when a durable store is behind this policy and its state has been read successfully. */
    val durable: Boolean get() = store !== DurableTextStore.None

    /** Resolves the provider a selected profile would talk to. Never mutates the profile. */
    /** Resolves the provider a selected profile would talk to. Never mutates the profile. */
    fun routeOf(profile: AiModelSelection.Profile): Route = route(profile.id, profile.url, profile.model)

    fun route(profileId: String, url: String, model: String): Route {
        // The subscription transport validates its own official endpoint and model separately.
        if (profileId == AiModelSelection.CHATGPT_PLAN) return unmanaged(profileId)
        val host = hostOf(url)
        val name = model.trim()
        // Check provenance before profile-specific or unknown-host exceptions. A legacy
        // summary connection and a localhost proxy must not exempt a known blocked model.
        if (modelSupplyChainBlocked(name)) return Route(host?.let { providers[it]?.id } ?: "blocked",
            Kind.BLOCKED, null,
            "비중국계 AI 공급망 원칙에 따라 이 모델은 실행하지 않습니다 · 비중국계 모델을 선택하세요",
            supplyChainBlocked = true)
        if (host == null) return unmanaged(profileId)
        if (supplyChainBlocked(host)) return Route("blocked", Kind.BLOCKED, null,
            "비중국계 AI 공급망 원칙에 따라 이 주소는 실행하지 않습니다", supplyChainBlocked = true)
        providers[host]?.let { provider ->
            // The same known-provider free rule and budget apply to every saved profile.
            return if (provider.accepts(name))
                Route(provider.id, Kind.FREE, provider.limit, provider.note,
                    provider.answerCeiling, provider.outputCapParam)
            else Route(provider.id, Kind.BLOCKED, null,
                "이 무료 공급자에서는 무료 모델만 실행합니다. 유료 모델은 0원 원칙상 호출하지 않습니다")
        }
        return unmanaged(if (profileId == AiModelSelection.LEGACY) profileId else host)
    }

    /** The hosted provider behind a response URL, for failure accounting. */
    fun routeForHost(host: String?): Route? {
        val provider = providers[host?.lowercase()?.trim()?.trimEnd('.')] ?: return null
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
        // What the ledger reserves is exactly what the request may produce: the route's output
        // cap and the reservation are the same number, so an answer can never come back larger
        // than the window it was admitted against.
        val answer = route.answerBudget(expectedAnswerTokens)
        val reserved = input + answer
        val now = clock()
        synchronized(lock) {
            if (ledgerBroken) return Outcome.Refused("ledger", LEDGER_MESSAGE)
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
            val id = nextReservationId++
            ledger.addLast(Charge(now, reserved, 1, id))
            // The reservation is only allowed out after it is durable: a request that is not
            // written down would spend a free bucket invisibly once the process restarts.
            if (!persist(now)) {
                ledger.removeLast()
                return Outcome.Refused("ledger-write", LEDGER_WRITE_MESSAGE)
            }
            return Outcome.Managed(Reservation(route.provider, reserved, now, id, generation, answer))
        }
    }

    /**
     * Replaces the reservation with the provider's reported usage, in the window the request was
     * charged to. Missing usage keeps the reservation, which errs towards a smaller remaining
     * budget rather than a larger one.
     *
     * The correction is made on the original charge instead of being added at settle time. A
     * separate `actual - reserved` charge looks small in today's window but is wrong as soon as
     * the request crosses a minute or day boundary: the reservation ages out of the window while
     * a negative correction stays in it, which hands the new window capacity that was never
     * there. A reservation whose charge is gone (a full ledger, or a request that ran longer
     * than the day window) is recorded once at its own instant, and only while that instant is
     * still inside the day.
     */
    fun settle(reservation: Reservation?, usage: Usage?) {
        if (reservation == null) return
        val actual = usage?.total
        val now = clock()
        synchronized(lock) {
            // One reservation is settled once. A repeated settle would count the same usage twice
            // and make the next request look more expensive than it is.
            if (reservation.id != 0L && !settled.add(reservation.id)) return
            if (settled.size > MAX_SETTLED) settled.remove(settled.first())
            val ledger = ledgers.getOrPut(reservation.provider) { ArrayDeque() }
            prune(ledger, now)
            if (actual == null || actual <= 0) {
                usageUnknown[reservation.provider] = (usageUnknown[reservation.provider] ?: 0) + 1
                persist(now)
                return
            }
            if (reservation.generation == generation) {
                val index = if (reservation.id == 0L) -1 else ledger.indexOfFirst { it.reservation == reservation.id }
                when {
                    index >= 0 -> ledger[index] = ledger[index].copy(tokens = actual)
                    reservation.at > now - DAY -> insert(ledger, Charge(reservation.at, actual, 0, reservation.id))
                }
            }
            // A successful answer proves the provider is answering, not that a limit it reported
            // after this request was reserved has lifted. A cooldown learned later stays: two
            // requests in flight at once must not erase a 429 that the newer one earned.
            val cooldown = coolingUntil[reservation.provider]
            if (cooldown != null && cooldown <= reservation.at) coolingUntil.remove(reservation.provider)
            if (ineligible[reservation.provider] == "auth") ineligible.remove(reservation.provider)
            persist(now)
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
            // The cooldown and the learned failure state survive a restart: a new process must
            // not send a request that the provider just refused with 429.
            persist(now)
        }
        return code
    }

    /** Clears learned failure state after the user edits the profile or reconnects the provider.
     * Spend is deliberately kept: a key change does not restore an already used free bucket. */
    fun clearFailures(provider: String? = null) = synchronized(lock) {
        val targets = if (provider == null) providers.values.map { it.id } else listOf(provider)
        targets.forEach { coolingUntil.remove(it); inputCeiling.remove(it); ineligible.remove(it) }
        persist(clock())
    }

    /**
     * Forgets every recorded charge and every learned failure. Only an explicit user action may
     * call this: the ledger itself never resets on corruption, on a clock change or on restart.
     */
    fun resetAfterUserAction() = synchronized(lock) {
        ledgers.clear(); coolingUntil.clear(); inputCeiling.clear(); ineligible.clear();
        usageUnknown.clear(); settled.clear()
        generation++
        ledgerBroken = false
        persist(clock())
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
            usageUnknown[provider] ?: 0, providers.values.firstOrNull { it.id == provider }?.note.orEmpty(),
            ledgerBroken)
    }

    /**
     * The free-budget state of [provider] before a call, or null when this policy does not manage
     * it. A provider the ledger has failed closed on reports that state rather than an empty one.
     */
    fun quota(provider: String): Quota? = synchronized(lock) {
        val row = providers.values.firstOrNull { it.id == provider } ?: return null
        val now = clock()
        val ledger = ledgers.getOrPut(provider) { ArrayDeque() }
        prune(ledger, now)
        var minuteTokens = 0
        var minuteRequests = 0
        var dayTokens = 0
        var dayRequests = 0
        for (charge in ledger) {
            if (charge.at > now - MINUTE) { minuteTokens += charge.tokens; minuteRequests += charge.requests }
            if (charge.at > now - DAY) { dayTokens += charge.tokens; dayRequests += charge.requests }
        }
        val cooling = (coolingUntil[provider] ?: 0L).let { if (it > now) it - now else 0L }
        Quota(provider, row.limit, minuteTokens, minuteRequests, dayTokens, dayRequests, cooling,
            if (ledgerBroken) "ledger" else ineligible[provider])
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

    private fun hostOf(url: String): String? = runCatching { URI(url.trim()).host?.lowercase()?.trimEnd('.') }
        .getOrNull()?.takeIf { it.isNotBlank() }

    /** Drops charges that no window can still see, then the oldest beyond the ledger size cap. */
    private fun prune(ledger: ArrayDeque<Charge>, now: Long) {
        while (ledger.isNotEmpty() && ledger.first().at <= now - DAY) ledger.removeFirst()
        while (ledger.size > MAX_CHARGES) ledger.removeFirst()
    }

    /** Keeps the (rare) correction of a charge the size cap dropped in time order. */
    private fun insert(ledger: ArrayDeque<Charge>, charge: Charge) {
        val position = ledger.indexOfFirst { it.at > charge.at }
        if (position < 0) ledger.addLast(charge) else ledger.add(position, charge)
    }

    /**
     * Reads the durable ledger once, at construction. A store that cannot be read, or a payload
     * that is not exactly what this app wrote, marks the ledger broken instead of falling back to
     * an empty one. Records stamped in the future mean the phone's clock moved backwards: they are
     * charged to the current minute rather than dropped, so a clock change cannot erase spend.
     */
    private fun restore() {
        val payload = try { store.read() } catch (failure: Exception) { null.also { ledgerBroken = true } }
        if (payload == null) return
        val state = try { FreeBudgetLedgerCodec.decode(payload) } catch (failure: Exception) { null }
        if (state == null) {
            // Deliberately not reset: an unreadable ledger must stop free calls, not restart quota.
            ledgerBroken = true
            return
        }
        synchronized(lock) {
            val now = clock()
            var futureDated = false
            for ((provider, rows) in state.records) {
                val ledger = ledgers.getOrPut(provider) { ArrayDeque() }
                rows.forEach { row ->
                    if (row.at > now) futureDated = true
                    // A restored charge has no live reservation: nothing can settle it, because a
                    // request does not survive the process that sent it.
                    ledger.addLast(Charge(minOf(row.at, now), row.tokens, row.requests))
                }
                prune(ledger, now)
            }
            for ((provider, until) in state.coolingUntil) {
                if (until > now) coolingUntil[provider] = minOf(until, now + MAX_COOLDOWN)
            }
            inputCeiling.putAll(state.inputCeiling)
            ineligible.putAll(state.ineligible)
            usageUnknown.putAll(state.usageUnknown)
            // Rewrite the clamped ledger so a second restart does not clamp the same records
            // again and extend the wait for as long as the clock stays behind.
            if (futureDated) persist(now)
        }
    }

    /** Writes the whole ledger; called with [lock] held. False means the payload did not land. */
    private fun persist(now: Long): Boolean {
        if (store === DurableTextStore.None) return true
        if (ledgerBroken) return false
        val state = FreeBudgetLedgerCodec.State(
            now,
            ledgers.mapValues { (_, rows) -> rows.map { FreeBudgetLedgerCodec.Record(it.at, it.tokens, it.requests) } },
            coolingUntil.toMap(), inputCeiling.toMap(), ineligible.toMap(), usageUnknown.toMap())
        return try {
            store.write(FreeBudgetLedgerCodec.encode(state))
            true
        } catch (failure: Exception) {
            // The previous payload is still on disk and still governs the next admission, so a
            // failed write refuses this one request instead of opening an unrecorded bucket.
            false
        }
    }

    private fun supplyChainBlocked(host: String): Boolean =
        host.contains("deepseek") || BLOCKED_DOMAINS.any { host == it || host.endsWith(".$it") }

    /**
     * A model whose vendor or base model belongs to the Chinese AI supply chain.
     *
     * This is the user's fixed constraint, applied before the known-provider free policy:
     * a free catalog or a locally configured proxy is not a stable provenance list. The id's vendor segment is what OpenRouter publishes ("vendor/model[:variant]",
     * `https://openrouter.ai/api/v1/models`), and OpenRouter prefixes a version alias with `~`
     * (`~deepseek/deepseek-v4-flash-latest`), so that prefix is dropped first.
     *
     * A non-Chinese vendor can still serve a Chinese base model (`tngtech/deepseek-r1t2-chimera`),
     * so whole dash/dot/colon-separated tokens of the model part are checked too. Whole tokens,
     * not substrings: `thinkingmachines/inkling-small` contains "ling" and stays allowed.
     */
    private fun modelSupplyChainBlocked(model: String): Boolean {
        val id = model.lowercase().removePrefix("~").trim()
        if (id.isEmpty()) return false
        if (id.substringBefore('/').trim() in CHINESE_MODEL_VENDORS) return true
        val family = id.substringAfter('/', id)
            .split('/', '-', '.', ':', '_')
            .filter { it.isNotEmpty() }
        return family.any { token ->
            token in CHINESE_MODEL_FAMILIES || CHINESE_MODEL_FAMILIES.any { prefix ->
                // Common compact version spellings: qwen3, glm4, ernie5. Avoid substring
                // matches in unrelated model names such as inkling or yield.
                token.startsWith(prefix) && token.getOrNull(prefix.length)?.isDigit() == true
            }
        }
    }

    companion object {
        private const val MINUTE = 60_000L
        private const val DAY = 86_400_000L
        private const val MESSAGE_ENVELOPE_TOKENS = 16
        private const val MIN_TOKENS_PER_MINUTE = 8_000
        private const val MIN_INPUT_CEILING = 2_000
        private const val MAX_CHARGES = 4_096
        private const val MAX_SETTLED = 4_096
        private const val MAX_COOLDOWN = 3_600_000L
        private const val LEDGER_MESSAGE =
            "무료 예산 장부를 읽을 수 없어 요청을 보내지 않습니다 · 자동으로 초기화하지 않음"
        private const val LEDGER_WRITE_MESSAGE =
            "무료 예산 장부를 저장할 수 없어 요청을 보내지 않습니다 · 휴대폰 저장 공간을 확인하세요"

        /**
         * Published free budgets recorded in [CapabilityRegistry] — the one place a limit is written.
         * They are client-side guards, not an entitlement: the account's own dashboard and the
         * provider's response headers stay authoritative.
         */
        val DEFAULT_PROVIDERS: Map<String, Provider> = CapabilityRegistry.bundled.admissionProviders()

        /**
         * Chinese model vendors, as published on OpenRouter's model list (2026-12-02: baidu,
         * bytedance, bytedance-seed, deepseek, inclusionai, minimax, moonshotai, qwen, stepfun,
         * tencent, xiaomi, z-ai, particle-ai) plus the vendor names other catalogs and older ids
         * use for the same companies.
         */
        private val CHINESE_MODEL_VENDORS = setOf(
            "baidu", "bytedance", "bytedance-seed", "deepseek", "inclusionai", "minimax",
            "moonshotai", "qwen", "stepfun", "tencent", "xiaomi", "z-ai", "particle-ai",
            "01-ai", "01ai", "alibaba", "alibabacloud", "antgroup", "baichuan", "damo",
            "doubao", "ernie", "glm", "hunyuan", "iflytek", "internlm", "kimi",
            "lingyiwanwu", "meituan", "moonshot", "sensetime", "sensenova", "thudm",
            "yi", "zhipu", "zhipuai"
        )

        /** Chinese model families, for a non-Chinese vendor that serves a Chinese base model. */
        private val CHINESE_MODEL_FAMILIES = setOf(
            "qwen", "deepseek", "glm", "kimi", "ernie", "doubao", "hunyuan", "minimax",
            "baichuan", "moonshot", "internlm", "thudm", "zhipu", "zhipuai", "sensechat",
            "sensenova", "stepfun", "mimo", "particle", "ling", "lingyiwanwu", "yi"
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
