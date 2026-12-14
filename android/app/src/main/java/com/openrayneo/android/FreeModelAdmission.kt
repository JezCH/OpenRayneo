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
 *
 * Every budget, cooldown and learned limit is keyed by [QuotaScope], never by the provider alone:
 * the free bucket a provider hands out is per model (or per shared pool) and resets on the
 * provider's own clock, so one model running out must not stop its sibling and one model's one
 * oversized request must not narrow another's.
 *
 * A fail-closed state is keyed by what actually stopped answering. An account-level refusal
 * (payment, auth, an unreadable ledger) belongs to the bucket, because every model of that
 * account is refused with it. A model-level refusal — the provider says *this model* is gone
 * (404/410) or rejected *this model's* payload (413) — belongs to the model, even when the
 * bucket is shared: one retired id in a shared pool must not close the models that still answer.
 * Those model keys are capped ([MAX_MODEL_STATES]) because the durable ledger refuses to be read
 * past its own key limit, and an unreadable ledger fails every free call closed; past the cap a
 * model-level refusal is learned against the bucket again, which is the older, conservative
 * behaviour.
 *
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
     * One listed free model and the budget it really spends (EDITH ledger §12-A).
     *
     * [limit] already carries the provider's values for anything the model row does not publish,
     * so a model that is only known to have a 20-request day still inherits the provider's
     * conservative per-minute numbers instead of becoming unbounded. [quotaGroup] names a pool the
     * provider shares between several models; without it the model gets a bucket of its own.
     */
    data class ModelQuota(
        val model: String,
        val aliases: List<String> = emptyList(),
        val limit: Limit,
        val dayWindow: DayWindow = DayWindow.Rolling24h,
        val quotaGroup: String? = null
    ) {
        private val names: Set<String> =
            (listOf(model) + aliases).map { it.trim().lowercase().removePrefix("~") }.toSet()

        fun matches(idOrAlias: String): Boolean =
            idOrAlias.trim().lowercase().removePrefix("~") in names
    }

    /**
     * [answerCeiling] is the largest answer this provider's request format lets the app ask for
     * and enforce ([outputCapParam], from [CapabilityRegistry]). Zero means the provider declares
     * no output parameter: the caller's estimate is reserved and nothing is enforced remotely.
     *
     * [sharedScope] is the sheet's claim that every model of this provider spends one bucket
     * (OpenRouter's `:free` pool). [models] are the models whose own free limits the sheet states;
     * a model that is not listed falls back to [limit] in a provider-wide scope, which is the
     * conservative direction: it never borrows a listed model's larger day.
     */
    data class Provider(
        val id: String,
        val limit: Limit,
        val note: String,
        val accepts: (String) -> Boolean = { true },
        val answerCeiling: Int = 0,
        val outputCapParam: String? = null,
        val sharedScope: Boolean = false,
        val dayWindow: DayWindow = DayWindow.Rolling24h,
        val models: List<ModelQuota> = emptyList()
    ) {
        fun modelEntry(idOrAlias: String): ModelQuota? =
            models.firstOrNull { it.matches(idOrAlias) }
    }

    data class Route(
        val provider: String,
        val kind: Kind,
        val limit: Limit?,
        val note: String,
        val answerCeiling: Int = 0,
        val outputCapParam: String? = null,
        /** True when the refusal is the non-Chinese rule, not the free-model rule. */
        val supplyChainBlocked: Boolean = false,
        /**
         * The model this route asks for, in the sheet's own spelling when it lists one. Null for a
         * route built without a model (a host-only lookup), which then has no model-level state.
         */
        val model: String? = null,
        /**
         * The bucket this request is charged to. Null only for a route built by hand (tests, or a
         * model-less host lookup); [admit] then uses a provider-wide scope with [limit].
         */
        val scope: QuotaScope? = null
    ) {
        /**
         * The answer size this route reserves and, when it names an output parameter, enforces.
         * Never more than the ceiling, never a negative reservation.
         */
        fun answerBudget(requested: Int): Int =
            if (answerCeiling > 0) requested.coerceIn(1, answerCeiling) else requested.coerceAtLeast(0)
    }

    data class Usage(val promptTokens: Int?, val completionTokens: Int?) {
        val total: Int? get() {
            val prompt = promptTokens ?: return null
            val completion = completionTokens ?: return null
            if (prompt < 0 || completion < 0) return null
            return (prompt.toLong() + completion.toLong()).takeIf { it <= Int.MAX_VALUE }?.toInt()
        }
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
        val answerTokens: Int = 0,
        /** The quota scope the spend belongs to; empty only for a legacy hand-built reservation. */
        val scope: String = ""
    )

    data class Snapshot(val provider: String, val minuteTokens: Int, val minuteRequests: Int,
                        val dayTokens: Int, val dayRequests: Int, val unknownUsage: Int, val note: String,
                        val ledgerBroken: Boolean = false,
                        /** Scope ids the numbers above were summed over, for diagnostics. */
                        val scopes: List<String> = emptyList())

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
        val ineligible: String? = null,
        /** The scope these numbers belong to: `provider`, `provider/model` or `provider#group`. */
        val scope: String = "",
        val model: String? = null,
        /** `rolling-24h` or `calendar-day:<zone>` — where this bucket's day begins. */
        val dayWindow: String = DayWindow.ROLLING,
        /** The provider's next daily reset in epoch millis, or 0 when the window rolls. */
        val dayResetAtMillis: Long = 0L
    )

    sealed class Outcome {
        data class Managed(val reservation: Reservation) : Outcome()
        object Unmanaged : Outcome()
        data class Refused(val code: String, val message: String) : Outcome()
    }

    /** One charge, tagged with the reservation that produced it so a settle can correct it. */
    private data class Charge(val at: Long, val tokens: Int, val requests: Int, val reservation: Long = 0L)

    /** What one scope has spent inside the two windows that matter before a call. */
    private data class Spend(val minuteTokens: Int, val minuteRequests: Int,
                             val dayTokens: Int, val dayRequests: Int)
    private val lock = Any()
    /** Every map below is keyed by [QuotaScope.id], never by a provider alone. */
    private val ledgers = mutableMapOf<String, ArrayDeque<Charge>>()
    private val coolingUntil = mutableMapOf<String, Long>()
    private val inputCeiling = mutableMapOf<String, Int>()
    /**
     * Requests per day a provider's own header named below the sheet's number, per scope.
     *
     * A free limit can shrink without the sheet changing (Groq announced a 12–14 RPD cut), and the
     * only place that is said is the `x-ratelimit-limit-requests` of a reply. Keeping the lower
     * number here makes the next admission of that scope respect it, including the first one after
     * a restart: it is part of the stored ledger, as a `daily=` line. It is never raised above the
     * sheet; a reply that publishes the sheet's number again drops it back to the sheet, and
     * [clearFailures] and [resetAfterUserAction] drop it too.
     */
    private val learnedDailyRequests = mutableMapOf<String, Int>()
    /**
     * Requests/tokens per minute a provider's own header named below the sheet's number, per
     * scope. A minute window is 60 seconds wide, so this is deliberately memory-only: a restart
     * happens after that window has already ended, and the first reply teaches it again. Keeping
     * it out of the ledger also keeps `free_budget_ledger.txt` byte-compatible with older builds.
     * Like the daily number it never raises the sheet, it belongs to one scope, and a reply that
     * publishes the sheet's number again drops it.
     */
    private val learnedMinuteRequests = mutableMapOf<String, Int>()
    private val learnedMinuteTokens = mutableMapOf<String, Int>()
    private val ineligible = mutableMapOf<String, String>()
    private val usageUnknown = mutableMapOf<String, Int>()
    /**
     * Charges an earlier build wrote under the provider id alone. They are also in [ledgers] under
     * that same key (the provider's fallback scope), and every other scope of the provider counts
     * them too until they age out: an upgrade must not hand back a day that was already spent.
     */
    private val providerWide = mutableMapOf<String, ArrayDeque<Charge>>()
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
    fun routeOf(profile: AiModelSelection.Profile): Route {
        val selected = route(profile.id, profile.url, profile.model)
        if (profile.usesResponses && selected.kind == Kind.FREE)
            return selected.copy(kind = Kind.BLOCKED, limit = null,
                note = "이 무료 공급자의 Responses API 한도가 확인되지 않았습니다. 기존 Chat Completions를 선택하세요.",
                scope = null)
        return selected
    }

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
            // The same known-provider free rule and budget apply to every saved profile. Which
            // bucket the model spends is the sheet's business: a listed model gets its own scope,
            // a provider that shares one pool keeps all its models in that pool.
            return if (provider.accepts(name))
                Route(provider.id, Kind.FREE, scopeOf(provider, name).limit, provider.note,
                    provider.answerCeiling, provider.outputCapParam, scope = scopeOf(provider, name),
                    model = canonicalModel(provider, name))
            else Route(provider.id, Kind.BLOCKED, null,
                "이 무료 공급자에서는 무료 모델만 실행합니다. 유료 모델은 0원 원칙상 호출하지 않습니다")
        }
        return unmanaged(if (profileId == AiModelSelection.LEGACY) profileId else host)
    }

    /**
     * The bucket [model] spends at [provider]. A model the sheet does not list falls back to the
     * provider's declared limits in a provider-wide scope, never to another model's larger day.
     */
    fun scopeOf(provider: Provider, model: String): QuotaScope {
        val fallback = QuotaScope(provider.id, provider.id, null, provider.limit, provider.dayWindow)
        if (provider.sharedScope) return fallback.copy(shared = true)
        val entry = provider.modelEntry(model) ?: return fallback
        val group = entry.quotaGroup
        return if (group != null)
            QuotaScope("${provider.id}#$group", provider.id, null, entry.limit, entry.dayWindow, shared = true)
        else QuotaScope("${provider.id}/${entry.model}", provider.id, entry.model,
            entry.limit, entry.dayWindow)
    }

    /**
     * The sheet's spelling of [model] when this provider lists it, else the request's own name.
     * One model must answer to one key however the app spells it (an alias, a `~` version prefix).
     */
    private fun canonicalModel(provider: Provider, model: String): String =
        provider.modelEntry(model)?.model ?: model.trim().lowercase().removePrefix("~")

    /**
     * The bucket a *model-specific* fact belongs to: `provider/model`, whoever shares the budget.
     *
     * The key is written into the durable ledger, which accepts no comma, `=` or line break and
     * caps a key's length, while a custom profile's model field is arbitrary text. Those four
     * characters are replaced and the model part is capped, so an odd name records a slightly
     * different key instead of making `persist` throw and every later admission fail closed.
     */
    private fun modelKey(provider: String, model: String?): String? {
        val name = model?.trim()?.lowercase()?.removePrefix("~")?.takeIf { it.isNotEmpty() } ?: return null
        val safe = name.map { if (it == ',' || it == '=' || it == '\n' || it == '\r') '_' else it }
            .joinToString("").take(MAX_MODEL_KEY_CHARS)
        return "$provider/$safe"
    }

    /** A route's own model key; null for a route built without a model. */
    private fun modelKeyOf(route: Route): String? = modelKey(route.provider, route.model)

    /**
     * The fail-closed code that governs this request: the bucket's own (account-level) state
     * first, then the model's. For a per-model scope both keys are the same string.
     */
    private fun failClosed(key: String, route: Route?): String? {
        ineligible[key]?.let { return it }
        val model = route?.let { modelKeyOf(it) } ?: return null
        return if (model == key) null else ineligible[model]
    }

    /** The learned input ceiling for this request: the model's own, else its bucket's. */
    private fun ceilingFor(key: String, route: Route): Int? {
        val model = modelKeyOf(route)
        val own = if (model == null || model == key) null else inputCeiling[model]
        return own ?: inputCeiling[key]
    }

    /**
     * The key a model-level fact goes to, or the bucket key when it cannot have its own.
     *
     * A per-model scope is already its own bucket, so it always qualifies. A shared pool's model
     * gets a key of its own until [MAX_MODEL_STATES] such keys exist: the durable ledger refuses
     * to be read past its key limit, and an unreadable ledger closes every free call.
     */
    private fun modelStateKey(route: Route, key: String): String {
        val model = modelKeyOf(route) ?: return key
        if (model == key || model in ineligible || model in inputCeiling) return model
        val used = ineligible.keys.count { '/' in it } + inputCeiling.keys.count { '/' in it }
        return if (used < MAX_MODEL_STATES) model else key
    }

    /** The hosted provider behind a response URL, for failure accounting. */
    fun routeForHost(host: String?): Route? {
        val provider = providers[host?.lowercase()?.trim()?.trimEnd('.')] ?: return null
        return Route(provider.id, Kind.FREE, provider.limit, provider.note,
            scope = QuotaScope(provider.id, provider.id, null, provider.limit, provider.dayWindow))
    }

    /**
     * Reserves [body] plus an expected answer against the free budget. [Outcome.Unmanaged]
     * means the selected endpoint is outside this policy and must behave exactly as before.
     */
    fun admit(route: Route, body: String, expectedAnswerTokens: Int = 0): Outcome {
        if (route.kind == Kind.BLOCKED) return Outcome.Refused("blocked", route.note)
        if (route.kind == Kind.UNMANAGED) return Outcome.Unmanaged
        val limit = route.limit ?: return Outcome.Unmanaged
        val scope = route.scope ?: QuotaScope(route.provider, route.provider, null, limit, DayWindow.Rolling24h)
        val key = scope.id
        val input = estimateTokens(body)
        // What the ledger reserves is exactly what the request may produce: the route's output
        // cap and the reservation are the same number, so an answer can never come back larger
        // than the window it was admitted against.
        val answer = route.answerBudget(expectedAnswerTokens)
        val reserved = input + answer
        val now = clock()
        synchronized(lock) {
            if (ledgerBroken) return Outcome.Refused("ledger", LEDGER_MESSAGE)
            failClosed(key, route)?.let { code -> return Outcome.Refused(code, ineligibleMessage(code)) }
            coolingUntil[key]?.let { until ->
                if (until > now) return Outcome.Refused("cooling-down", coolingMessage(until - now))
            }
            ceilingFor(key, route)?.let { ceiling ->
                if (input > ceiling) return Outcome.Refused("too-large",
                    "무료 모델이 이전에 거절한 요청 크기입니다(예상 $input 토큰 / 상한 $ceiling). 문맥을 줄여 다시 시도하세요")
            }
            val ledger = ledgers.getOrPut(key) { ArrayDeque() }
            prune(ledger, now)
            val spend = spendOf(key, scope, now)
            // A limit the provider published below the sheet is what this admission must honour.
            val requestsPerMinute = minuteRequests(key, limit)
            val tokensPerMinute = minuteTokens(key, limit)
            if (requestsPerMinute > 0 && spend.minuteRequests + 1 > requestsPerMinute)
                return Outcome.Refused("requests-minute",
                    "무료 요청 한도(분당 ${requestsPerMinute}회)에 도달했습니다. 잠시 후 다시 시도합니다 · 유료 대체 호출 없음")
            val requestsPerDay = dailyRequests(key, limit)
            if (requestsPerDay > 0 && spend.dayRequests + 1 > requestsPerDay)
                return Outcome.Refused("requests-day",
                    "무료 일일 요청 한도(${requestsPerDay}회)에 도달했습니다${recoveryNote(scope, now)} · 유료 대체 호출 없음")
            if (tokensPerMinute > 0 && spend.minuteTokens + reserved > tokensPerMinute)
                return Outcome.Refused("tokens-minute",
                    "이번 요청이 무료 분당 토큰 한도를 넘습니다(예상 ${spend.minuteTokens + reserved} / 한도 ${tokensPerMinute}). 문맥을 줄이거나 잠시 후 다시 시도하세요")
            if (limit.tokensPerDay > 0 && spend.dayTokens + reserved > limit.tokensPerDay)
                return Outcome.Refused("tokens-day",
                    "무료 일일 토큰 한도(${limit.tokensPerDay})에 도달했습니다${recoveryNote(scope, now)} · 유료 대체 호출 없음")
            val id = nextReservationId++
            ledger.addLast(Charge(now, reserved, 1, id))
            // The reservation is only allowed out after it is durable: a request that is not
            // written down would spend a free bucket invisibly once the process restarts.
            if (!persist(now)) {
                ledger.removeLast()
                return Outcome.Refused("ledger-write", LEDGER_WRITE_MESSAGE)
            }
            return Outcome.Managed(Reservation(route.provider, reserved, now, id, generation, answer, key))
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
        // The correction belongs to the bucket that admitted the request, not to the provider:
        // settling one model must not reset another model's spend or cooldown.
        val key = reservation.scope.ifEmpty { reservation.provider }
        val now = clock()
        synchronized(lock) {
            // One reservation is settled once. A repeated settle would count the same usage twice
            // and make the next request look more expensive than it is.
            if (reservation.id != 0L && !settled.add(reservation.id)) return
            if (settled.size > MAX_SETTLED) settled.remove(settled.first())
            val ledger = ledgers.getOrPut(key) { ArrayDeque() }
            prune(ledger, now)
            if (actual == null || actual <= 0) {
                usageUnknown[key] = (usageUnknown[key] ?: 0) + 1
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
            val cooldown = coolingUntil[key]
            if (cooldown != null && cooldown <= reservation.at) coolingUntil.remove(key)
            if (ineligible[key] == "auth") ineligible.remove(key)
            persist(now)
        }
    }

    /**
     * Records a provider reply that must change the next admission of *the bucket that was
     * refused*. Returns a fixed code, or null when the reply says nothing this policy can learn.
     *
     * 413 narrows the learned input ceiling of that one model and consumes no day request, so a
     * request that was too large for the 8K-TPM model neither blocks nor charges the model that
     * could have taken it. A 429 is split by [ProviderFailureSignals]: a minute window cools for
     * seconds, a daily window waits for the provider's own reset — never a flat 60 seconds, which
     * is what used to turn a spent day into a loop of 429s. 5xx is a short bounded cooldown, and
     * 402/401/403/404/410 fail closed for that model until the user acts.
     */
    fun noteFailure(route: Route?, status: Int, retryAfterSeconds: Long? = null,
                    errorBody: String? = null,
                    headers: ProviderFailureSignals.RateLimitHeaders? = null): String? {
        if (route == null || route.limit == null || route.kind != Kind.FREE) return null
        val limit = route.limit
        val scope = route.scope ?: QuotaScope(route.provider, route.provider, null, limit, DayWindow.Rolling24h)
        val key = scope.id
        val signal = ProviderFailureSignals.classify(status, retryAfterSeconds, errorBody, headers)
        val now = clock()
        val code = when (signal.kind) {
            ProviderFailureSignals.Kind.REQUEST_TOO_LARGE -> "too-large"
            ProviderFailureSignals.Kind.RATE_MINUTE,
            ProviderFailureSignals.Kind.RATE_DAY -> "cooling-down"
            ProviderFailureSignals.Kind.UNAVAILABLE -> "unavailable"
            ProviderFailureSignals.Kind.PAYMENT -> "payment"
            ProviderFailureSignals.Kind.AUTH -> "auth"
            ProviderFailureSignals.Kind.RETIRED -> "retired"
            ProviderFailureSignals.Kind.UNKNOWN -> return null
        }
        synchronized(lock) {
            when (signal.kind) {
                // A rejected payload is above this account's real per-request budget; halve the
                // learned ceiling instead of repeating the identical oversized request. The
                // ceiling belongs to one model: another model's request is a different size.
                ProviderFailureSignals.Kind.REQUEST_TOO_LARGE -> {
                    val budget = limit.tokensPerMinute.takeIf { it > 0 } ?: MIN_TOKENS_PER_MINUTE
                    // A payload this provider refused is a fact about the model that sent it. In a
                    // shared pool the pool key would narrow every sibling's request too.
                    val ceiling = modelStateKey(route, key)
                    val known = inputCeiling[ceiling] ?: inputCeiling[key] ?: budget
                    inputCeiling[ceiling] = maxOf(MIN_INPUT_CEILING, minOf(known, budget) / 2)
                }
                ProviderFailureSignals.Kind.RATE_MINUTE -> cool(key,
                    now + (signal.retryAfterSeconds ?: 60L).coerceIn(1L, MAX_COOLDOWN / 1_000L) * 1_000L)
                ProviderFailureSignals.Kind.RATE_DAY -> cool(key, dayWaitUntil(scope, now, signal.retryAfterSeconds))
                ProviderFailureSignals.Kind.UNAVAILABLE -> cool(key,
                    now + (signal.retryAfterSeconds ?: 30L).coerceIn(1L, MAX_UNAVAILABLE_COOLDOWN / 1_000L) * 1_000L)
                ProviderFailureSignals.Kind.PAYMENT -> ineligible[key] = "payment"
                ProviderFailureSignals.Kind.AUTH -> ineligible[key] = "auth"
                // "This model is gone" is about the model, not the bucket: closing a shared pool
                // here would refuse models that still answer. Account-level codes stay on the key.
                ProviderFailureSignals.Kind.RETIRED -> ineligible[modelStateKey(route, key)] = "retired"
                ProviderFailureSignals.Kind.UNKNOWN -> Unit
            }
            // The cooldown and the learned failure state survive a restart: a new process must
            // not send a request that the provider just refused.
            persist(now)
        }
        return code
    }

    /**
     * Records what a reply — usually a successful one — says about the bucket it just spent.
     *
     * Four facts are worth keeping, and only these four:
     *  - `remainingRequests == 0` with a reset: the provider says this scope has nothing left, so
     *    the next admission of *this* scope waits until the reset it named. Without this the app
     *    only learns at the 429, which is one refused request later.
     *  - `remainingTokens == 0` with a reset: the same for the token bucket, which can be spent
     *    while requests remain. A successful reply that reports it is the last one this minute
     *    window can pay for, so the next admission waits out the token reset instead of spending
     *    a request that would only be refused.
     *  - a `limitRequests` **below** the sheet's `requestsPerDay`, learned only when the reset is a
     *    daily window (`> 120s`): a per-minute bucket publishes a small limit too (30 requests a
     *    minute), and reading that as a day would starve a model that has a full day left. The
     *    learned number never raises the sheet's limit and never touches another scope.
     *  - a `limitRequests` / `limitTokens` **below** the sheet's own per-minute number, learned
     *    only when the reset names a minute window (`1..60s`). A free tier that shrinks its RPM or
     *    TPM without the sheet changing is only visible in these two headers; learning it lets
     *    the next admission refuse-or-wait locally instead of earning a 429.
     *
     * A reply that names a `limitRequests` at or **above** the sheet is the provider saying the
     * lower number it published earlier no longer holds (a raised free tier, a new plan, a rolled
     * back cut): the learned number is dropped so the sheet governs again, and that recovery is
     * stored like the learning was. Without it a scope that once learned 14 RPD would stay at 14
     * for the life of the ledger, however many replies said 1,000.
     *
     * A header that says nothing, an endpoint outside the free policy and a null route are no-ops.
     */
    fun noteRateLimitHeaders(route: Route?, headers: ProviderFailureSignals.RateLimitHeaders?) {
        if (route == null || route.limit == null || route.kind != Kind.FREE || headers == null) return
        val limit = route.limit
        val scope = route.scope ?: QuotaScope(route.provider, route.provider, null, limit, DayWindow.Rolling24h)
        val key = scope.id
        val resetRequests = headers.resetRequestsSeconds?.takeIf { it > 0 }
        val resetTokens = headers.resetTokensSeconds?.takeIf { it > 0 }
        val now = clock()
        synchronized(lock) {
            if (ledgerBroken) return
            var cooled = false
            if (headers.remainingRequests == 0 && resetRequests != null) {
                // The provider's own reset, clamped like every other wait so a garbled header
                // cannot close a bucket for longer than a day.
                cool(key, now + minOf(resetRequests, MAX_DAY_WAIT / 1_000L) * 1_000L)
                cooled = true
            }
            if (headers.remainingTokens == 0 && resetTokens != null) {
                // The last affordable request of the token window already went out; waiting for
                // its reset is cheaper than spending a request the bucket cannot pay for.
                cool(key, now + minOf(resetTokens, MAX_DAY_WAIT / 1_000L) * 1_000L)
                cooled = true
            }
            val learnedRequests = headers.limitRequests?.takeIf { it > 0 }
            val learnedTokens = headers.limitTokens?.takeIf { it > 0 }
            var changed = false
            if (learnedRequests != null && resetRequests != null && resetRequests > DAILY_WINDOW_MIN_RESET_SECONDS) {
                if (limit.requestsPerDay <= 0 || learnedRequests < limit.requestsPerDay) {
                    if (learnedDailyRequests[key] != learnedRequests) {
                        learnedDailyRequests[key] = learnedRequests
                        changed = true
                    }
                } else if (learnedDailyRequests.remove(key) != null) {
                    // The provider publishes at least the sheet's number again: a lower number it
                    // stated earlier is stale, so the sheet governs and the stored line goes.
                    changed = true
                }
            }
            if (learnedRequests != null && resetRequests != null && resetRequests <= MINUTE_WINDOW_MAX_RESET_SECONDS) {
                if (limit.requestsPerMinute <= 0 || learnedRequests < limit.requestsPerMinute) {
                    if (learnedMinuteRequests[key] != learnedRequests) {
                        learnedMinuteRequests[key] = learnedRequests
                        changed = true
                    }
                } else if (learnedMinuteRequests.remove(key) != null) changed = true
            }
            if (learnedTokens != null && resetTokens != null && resetTokens <= MINUTE_WINDOW_MAX_RESET_SECONDS) {
                if (limit.tokensPerMinute <= 0 || learnedTokens < limit.tokensPerMinute) {
                    if (learnedMinuteTokens[key] != learnedTokens) {
                        learnedMinuteTokens[key] = learnedTokens
                        changed = true
                    }
                } else if (learnedMinuteTokens.remove(key) != null) changed = true
            }
            // A cooldown and a learned (or recovered) daily number belong to the payload; the
            // minute numbers are memory-only, so a change in them is not written.
            if (cooled || changed) persist(now)
        }
    }

    /**
     * The day requests this scope may spend: the sheet's number, narrowed by a limit the provider
     * itself published. Never larger than the sheet when the sheet names one.
     */
    private fun dailyRequests(key: String, limit: Limit): Int {
        val learned = learnedDailyRequests[key] ?: return limit.requestsPerDay
        return if (limit.requestsPerDay <= 0) learned else minOf(limit.requestsPerDay, learned)
    }

    /**
     * The per-minute requests/tokens this scope may spend: the sheet's number, narrowed by a
     * limit the provider itself published in a reply. Never larger than the sheet when the sheet
     * names one, and [Limit] zero keeps its meaning of "this provider publishes no such limit"
     * unless a reply has published one for this scope.
     */
    private fun minuteRequests(key: String, limit: Limit): Int {
        val learned = learnedMinuteRequests[key] ?: return limit.requestsPerMinute
        return if (limit.requestsPerMinute <= 0) learned else minOf(limit.requestsPerMinute, learned)
    }

    private fun minuteTokens(key: String, limit: Limit): Int {
        val learned = learnedMinuteTokens[key] ?: return limit.tokensPerMinute
        return if (limit.tokensPerMinute <= 0) learned else minOf(limit.tokensPerMinute, learned)
    }

    /**
     * Extends a cooldown but never shortens one. A minute 429 that arrives after a day wait was
     * learned must not open the bucket before the provider's reset.
     */
    private fun cool(key: String, until: Long) {
        val existing = coolingUntil[key] ?: 0L
        if (until > existing) coolingUntil[key] = until
    }

    /**
     * The instant a daily refusal may be retried: a calendar bucket must pass both its reset
     * and any explicit server wait (within the existing safety cap). Rolling buckets keep the
     * bounded re-probe policy rather than assuming a full day.
     */
    private fun dayWaitUntil(scope: QuotaScope, now: Long, retryAfterSeconds: Long?): Long {
        val reset = scope.nextReset(now)
        val target = if (reset > now) {
            val declared = retryAfterSeconds?.coerceIn(0L, MAX_DAY_WAIT / 1_000L)?.let { now + it * 1_000L } ?: now
            maxOf(reset, declared)
        } else now + (retryAfterSeconds ?: DAY_PROBE_SECONDS).coerceIn(60L, DAY / 1_000L) * 1_000L
        return minOf(target, now + MAX_DAY_WAIT)
    }

    /** Clears learned failure state after the user edits the profile or reconnects the provider.
     * Spend is deliberately kept: a key change does not restore an already used free bucket. */
    fun clearFailures(provider: String? = null) = synchronized(lock) {
        val targets = if (provider == null) providers.values.map { it.id }.toSet() else setOf(provider)
        fun belongs(key: String) = targets.any { key == it || key.startsWith("$it/") || key.startsWith("$it#") }
        coolingUntil.keys.filter(::belongs).forEach { coolingUntil.remove(it) }
        inputCeiling.keys.filter(::belongs).forEach { inputCeiling.remove(it) }
        learnedDailyRequests.keys.filter(::belongs).forEach { learnedDailyRequests.remove(it) }
        learnedMinuteRequests.keys.filter(::belongs).forEach { learnedMinuteRequests.remove(it) }
        learnedMinuteTokens.keys.filter(::belongs).forEach { learnedMinuteTokens.remove(it) }
        ineligible.keys.filter(::belongs).forEach { ineligible.remove(it) }
        persist(clock())
    }

    /**
     * Forgets every recorded charge and every learned failure. Only an explicit user action may
     * call this: the ledger itself never resets on corruption, on a clock change or on restart.
     */
    fun resetAfterUserAction() = synchronized(lock) {
        ledgers.clear(); coolingUntil.clear(); inputCeiling.clear(); ineligible.clear();
        learnedDailyRequests.clear(); learnedMinuteRequests.clear(); learnedMinuteTokens.clear()
        usageUnknown.clear(); settled.clear(); providerWide.clear()
        generation++
        ledgerBroken = false
        persist(clock())
    }

    /**
     * Free-of-charge view for diagnostics: model calls are never needed to show this.
     *
     * The numbers are one provider's total, summed over every quota scope it has spent from. The
     * day part uses the provider's declared window; [quota] reports one model exactly, with that
     * model's own reset policy.
     */
    fun snapshot(provider: String): Snapshot = synchronized(lock) {
        val now = clock()
        val row = providers.values.firstOrNull { it.id == provider }
        val window = row?.dayWindow ?: DayWindow.Rolling24h
        var minuteTokens = 0
        var minuteRequests = 0
        var dayTokens = 0
        var dayRequests = 0
        val used = mutableListOf<String>()
        for (key in keysOf(provider)) {
            val ledger = ledgers[key] ?: continue
            prune(ledger, now)
            used += key
            for (charge in ledger) {
                if (charge.at > now - MINUTE) { minuteTokens += charge.tokens; minuteRequests += charge.requests }
                if (window.counts(charge.at, now)) { dayTokens += charge.tokens; dayRequests += charge.requests }
            }
        }
        val unknown = keysOf(provider).sumOf { usageUnknown[it] ?: 0 }
        Snapshot(provider, minuteTokens, minuteRequests, dayTokens, dayRequests, unknown,
            row?.note.orEmpty(), ledgerBroken, used)
    }

    /**
     * How long this bucket needs before it could admit a request of [inputTokens] plus its answer:
     * 0 when it could be admitted now, a positive number of milliseconds when only the minute
     * window is in the way, and [Long.MAX_VALUE] when waiting cannot help (a spent day, a
     * fail-closed state, a size this model already refused).
     *
     * A long summary is written as several requests over the same bucket, and each one reserves
     * most of a minute's tokens, so the caller has to know whether the next part can go now or has
     * to wait for the charges in front of it to age out of the window. This is read-only: it
     * reserves and spends nothing, and a caller that waits still sends through [admit].
     */
    fun waitFor(route: Route, inputTokens: Int, answerTokens: Int): Long {
        if (route.kind != Kind.FREE) return 0
        val limit = route.limit ?: return 0
        val scope = route.scope ?: QuotaScope(route.provider, route.provider, null, limit, DayWindow.Rolling24h)
        val key = scope.id
        val reserved = inputTokens.coerceAtLeast(0) + route.answerBudget(answerTokens)
        val now = clock()
        synchronized(lock) {
            if (ledgerBroken) return Long.MAX_VALUE
            if (failClosed(key, route) != null) return Long.MAX_VALUE
            ceilingFor(key, route)?.let { ceiling -> if (inputTokens > ceiling) return Long.MAX_VALUE }
            coolingUntil[key]?.let { until -> if (until > now) return until - now }
            val tokensPerMinute = minuteTokens(key, limit)
            val requestsPerMinute = minuteRequests(key, limit)
            // A request larger than the whole minute window can never be admitted, however long
            // the caller waits; this is the fail-closed direction the caller must report.
            if (tokensPerMinute > 0 && reserved > tokensPerMinute) return Long.MAX_VALUE
            val spend = spendOf(key, scope, now)
            if (limit.tokensPerDay > 0 && spend.dayTokens + reserved > limit.tokensPerDay) return Long.MAX_VALUE
            val requestsPerDay = dailyRequests(key, limit)
            if (requestsPerDay > 0 && spend.dayRequests + 1 > requestsPerDay) return Long.MAX_VALUE
            val minuteBlocked = (tokensPerMinute > 0 && spend.minuteTokens + reserved > tokensPerMinute) ||
                (requestsPerMinute > 0 && spend.minuteRequests + 1 > requestsPerMinute)
            if (!minuteBlocked) return 0
            return minuteWait(key, scope.provider, now, limit, reserved)
        }
    }

    /**
     * The earliest instant at which the charges already in the minute window, plus [reserved],
     * fit the limit again: the time the oldest charges age out of the 60-second window.
     */
    private fun minuteWait(key: String, provider: String, now: Long, limit: Limit, reserved: Int): Long {
        val tokensPerMinute = minuteTokens(key, limit)
        val requestsPerMinute = minuteRequests(key, limit)
        val rows = ArrayList<Charge>()
        ledgers[key]?.let { rows += it }
        if (key != provider) providerWide[provider]?.let { rows += it }
        val live = rows.filter { it.at > now - MINUTE }
        fun fits(at: Long): Boolean {
            var tokens = 0
            var requests = 0
            for (charge in live) if (charge.at > at - MINUTE) { tokens += charge.tokens; requests += charge.requests }
            return (tokensPerMinute <= 0 || tokens + reserved <= tokensPerMinute) &&
                (requestsPerMinute <= 0 || requests + 1 <= requestsPerMinute)
        }
        val candidates = live.map { it.at + MINUTE }.filter { it > now }.distinct().sorted()
        for (at in candidates) if (fits(at)) return at - now
        return candidates.lastOrNull()?.minus(now) ?: 0L
    }

    /**
     * The largest input one admitted request may carry: the published per-minute tokens minus the
     * answer this request may produce, narrowed further by a size the provider itself refused (413).
     * Null when this endpoint is outside the free policy, so an unmanaged endpoint keeps whatever
     * body it produced before. Both numbers are call-side facts: nothing is charged or reserved by
     * asking, and a request trimmed to this ceiling is still admitted under the same rules.
     */
    fun inputBudget(route: Route, answerTokens: Int): Int? {
        if (route.kind != Kind.FREE) return null
        val limit = route.limit ?: return null
        val key = (route.scope
            ?: QuotaScope(route.provider, route.provider, null, limit, DayWindow.Rolling24h)).id
        // A per-minute limit the provider published below the sheet narrows what one request
        // may carry, exactly like the sheet's own number does.
        val tokensPerMinute = synchronized(lock) { minuteTokens(key, limit) }
        if (tokensPerMinute <= 0) return null
        val published = (tokensPerMinute - route.answerBudget(answerTokens)).coerceAtLeast(0)
        val learned = synchronized(lock) { ceilingFor(key, route) }
        return if (learned == null) published else minOf(published, learned)
    }

    /**
     * The free-budget state of one model before a call, or null when this policy does not manage
     * it. A scope the ledger has failed closed on reports that state rather than an empty one.
     */
    fun quota(providerId: String, model: String): Quota? = synchronized(lock) {
        val row = providers.values.firstOrNull { it.id == providerId } ?: return null
        val scope = scopeOf(row, model)
        val now = clock()
        val spend = spendOf(scope.id, scope, now)
        val cooling = (coolingUntil[scope.id] ?: 0L).let { if (it > now) it - now else 0L }
        // A limit the provider published below the sheet is what the router must see, or it picks
        // a model whose day or minute the app already knows is smaller.
        val limit = scope.limit.let {
            it.copy(
                requestsPerMinute = minuteRequests(scope.id, it),
                tokensPerMinute = minuteTokens(scope.id, it),
                requestsPerDay = dailyRequests(scope.id, it))
        }
        val modelState = modelKey(row.id, canonicalModel(row, model))?.let { ineligible[it] }
        Quota(row.id, limit, spend.minuteTokens, spend.minuteRequests, spend.dayTokens,
            spend.dayRequests, cooling,
            if (ledgerBroken) "ledger" else ineligible[scope.id] ?: modelState,
            scope.id, scope.model, scope.dayWindowLabel, scope.nextReset(now))
    }

    /**
     * The ledger keys that belong to [provider]: its fallback bucket and every model/group scope
     * it has spent from. Matching is by the scope-id shape, so a scope that exists only in a
     * restored payload is still found.
     */
    private fun keysOf(provider: String): List<String> =
        listOf(provider) + ledgers.keys.filter { it.startsWith("$provider/") || it.startsWith("$provider#") }
            .sorted()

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
        "retired" -> "무료 제공자가 이 모델을 더 이상 제공하지 않습니다 · 다른 모델을 선택하거나 연결을 갱신하세요"
        else -> "무료 제공자 상태 때문에 호출하지 않습니다"
    }

    /** A calendar-day bucket says when it comes back; a rolling one cannot. */
    private fun recoveryNote(scope: QuotaScope, now: Long): String =
        if (scope.nextReset(now) > now) " · 공급자 일일 리셋 시각에 회복됩니다" else ""

    private fun coolingMessage(remainingMillis: Long): String =
        if (remainingMillis > MAX_COOLDOWN)
            "무료 일일 한도에 도달해 한도가 회복될 때까지 요청을 보내지 않습니다 · 유료 경로로 전환하지 않음"
        else "무료 한도에 도달해 ${((remainingMillis + 999) / 1000)}초 동안 요청을 보내지 않습니다 · 유료 경로로 전환하지 않음"

    /**
     * Every charge that counts for one bucket: its own ledger, plus the provider-wide rows an
     * earlier build wrote when the provider had a single bucket. Those count for this bucket too
     * (never for the fallback one a second time), so an upgrade cannot hand back a spent day.
     */
    private fun spendOf(key: String, scope: QuotaScope, now: Long): Spend {
        var minuteTokens = 0
        var minuteRequests = 0
        var dayTokens = 0
        var dayRequests = 0
        fun add(rows: ArrayDeque<Charge>?) {
            if (rows == null) return
            prune(rows, now)
            for (charge in rows) {
                if (charge.at > now - MINUTE) { minuteTokens += charge.tokens; minuteRequests += charge.requests }
                if (scope.dayWindow.counts(charge.at, now)) {
                    dayTokens += charge.tokens; dayRequests += charge.requests
                }
            }
        }
        add(ledgers[key])
        if (key != scope.provider) add(providerWide[scope.provider])
        return Spend(minuteTokens, minuteRequests, dayTokens, dayRequests)
    }

    private fun unmanaged(source: String) = Route(source, Kind.UNMANAGED, null, "기존 설정 그대로 · 0원 예산 관리 대상 아님")

    private fun hostOf(url: String): String? = runCatching { URI(url.trim()).host?.lowercase()?.trimEnd('.') }
        .getOrNull()?.takeIf { it.isNotBlank() }

    /** Drops charges no window can still see, then the oldest beyond the ledger size cap. */
    private fun prune(ledger: ArrayDeque<Charge>, now: Long) {
        // A calendar day can be 25 hours long where daylight saving ends, so the storage window
        // is wider than one day; which charges *count* is decided by the scope's own day window.
        while (ledger.isNotEmpty() && ledger.first().at <= now - KEEP) ledger.removeFirst()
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
            val providerIds = providers.values.map { it.id }.toSet()
            for ((key, rows) in state.records) {
                val ledger = ledgers.getOrPut(key) { ArrayDeque() }
                val legacy = key in providerIds
                val wide = if (legacy) providerWide.getOrPut(key) { ArrayDeque() } else null
                rows.forEach { row ->
                    if (row.at > now) futureDated = true
                    // A restored charge has no live reservation: nothing can settle it, because a
                    // request does not survive the process that sent it.
                    val charge = Charge(minOf(row.at, now), row.tokens, row.requests)
                    ledger.addLast(charge)
                    wide?.addLast(charge)
                }
                prune(ledger, now)
                wide?.let { prune(it, now) }
            }
            for ((key, until) in state.coolingUntil) {
                if (until <= now) continue
                // A day wait is stored like any other cooldown; its length says which it was.
                val limit = if (until - state.writtenAt > MAX_COOLDOWN) MAX_DAY_WAIT else MAX_COOLDOWN
                coolingUntil[key] = minOf(until, now + limit)
            }
            inputCeiling.putAll(state.inputCeiling)
            // A daily number learned before the restart governs the first request after it, which
            // is exactly the one the sheet's larger number used to let through to a 429. An entry
            // that is not below the current sheet is harmless: [dailyRequests] takes the smaller.
            learnedDailyRequests.putAll(state.dailyLimit)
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
            coolingUntil.toMap(), inputCeiling.toMap(), ineligible.toMap(), usageUnknown.toMap(),
            learnedDailyRequests.toMap())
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
        /** Charges older than this cannot count in any window, including a 25-hour local day. */
        private const val KEEP = DAY + 7_200_000L
        private const val MESSAGE_ENVELOPE_TOKENS = 16
        private const val MIN_TOKENS_PER_MINUTE = 8_000
        private const val MIN_INPUT_CEILING = 2_000
        private const val MAX_CHARGES = 4_096
        private const val MAX_SETTLED = 4_096
        /** A model part of a stored key; the ledger itself caps a whole key at 196 characters. */
        private const val MAX_MODEL_KEY_CHARS = 128
        /**
         * Model keys a shared pool may learn for itself. The durable ledger refuses to be read
         * past its own key limit (an unreadable ledger closes every free call), so model-level
         * state is bounded; past this the bucket key takes the fact again.
         */
        private const val MAX_MODEL_STATES = 64
        private const val MAX_COOLDOWN = 3_600_000L
        private const val MAX_UNAVAILABLE_COOLDOWN = 300_000L
        /** Re-probe interval for a rolling day bucket, which publishes no reset instant. */
        private const val DAY_PROBE_SECONDS = 3_600L
        /** A reset longer than this is a day window, not the per-minute bucket some providers publish. */
        private const val DAILY_WINDOW_MIN_RESET_SECONDS = 120L
        /** At or below this a named reset is the per-minute bucket, so its limit is a minute limit. */
        private const val MINUTE_WINDOW_MAX_RESET_SECONDS = 60L
        /** A calendar day plus the longest daylight-saving hour. */
        private const val MAX_DAY_WAIT = 93_600_000L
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
