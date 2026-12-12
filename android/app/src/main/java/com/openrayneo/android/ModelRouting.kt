// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * EDITH L1 — task class, provider plan and one recorded route decision per remote call
 * (blueprint §5.1, §9, §10 row 6).
 *
 * The layer answers three questions before a request leaves the phone, and nothing else:
 *  - which kind of work this is ([TaskClass], decided locally from the request's own shape),
 *  - which free provider/model that kind prefers, in what order ([ProviderPlan], read from
 *    [CapabilityRegistry] — data, never a model name in the core),
 *  - why the call is going where it goes ([RouteDecision], one per attempt, recorded).
 *
 * Fixed constraints it may not break:
 *  - the selected profile is always the first candidate; the user's choice is never overridden,
 *  - only a free, non-Chinese, verified model already configured by the user can be a failover
 *    target — no paid path exists here, and no credential is invented,
 *  - `cascade` (re-asking a dearer model after a weak answer) ships off and this class never
 *    performs it: a move happens only when the provider itself refused on quota or said the
 *    selected model no longer exists, and neither case can cost money or repeat an effect,
 *  - one turn keeps one provider apart from that move.
 *
 * What a decision deliberately records is failure: a cooled provider, an exhausted minute or day
 * budget, a bucket the app has already closed on a payment/auth/retired answer, a retired or
 * unverified entry, a blocked supply chain, another provider the user has not configured. The
 * reason is kept next to the choice so a later "why did it say that" has an answer that is not a
 * guess ([ModelRouter.recentDecisions]).
 *
 * Patterns taken from a proven multi-provider router (LiteLLM "Retries, fallbacks and cooldowns";
 * OpenRouter "Limits" and "Model fallbacks" — both read 2026-12-02):
 *  - one retry loop owned by the app, with client retries off, so each attempt can land on a
 *    different provider (LiteLLM sets `max_retries=0` on the provider call for the same reason),
 *  - a refusal cools the provider instead of hammering it, and the cooldown outlives a restart,
 *  - the fallback walk is bounded, here by the plan's own length,
 *  - with every candidate cooled or exhausted the original refusal stands (LiteLLM raises the
 *    rate-limit error rather than picking a cooled one).
 * OpenRouter also shows why a paid model may never sit in this list: it charges the model that
 * finally answered, so a free-then-paid order silently spends money. Here a non-free candidate
 * cannot be built at all.
 */
internal enum class TaskClass {
    /** Short-lived hint for the glasses: must answer inside the display's own lifetime. */
    REALTIME_HINT,
    /** Ordinary explicit conversation with the user. */
    CONVERSATION,
    /** A turn that may propose and run local tools. */
    TOOL_TASK,
    /** Session summary and attributed memory extraction: one long JSON answer. */
    SUMMARY_MEMORY,
    /** Long input or long answer: needs the widest context window available. */
    LONG_TEXT;

    companion object {
        fun of(value: String): TaskClass? =
            values().firstOrNull { it.name == value.trim().uppercase(java.util.Locale.ROOT) }
    }
}

/** Deterministic classification from the request's shape. Never a model call, never a guess. */
internal object TaskClassifier {
    /** Below these a hint still fits one glasses page and the real-time lane's latency. */
    const val SHORT_PROMPT_CHARS = 1_500
    const val SHORT_ANSWER_TOKENS = 512
    /** Above these a small model's answer would be cut or the minute window blown. */
    const val LONG_PROMPT_CHARS = 4_000
    const val LONG_ANSWER_TOKENS = 1_024

    data class DirectRoute(val taskClass: TaskClass, val lane: TurnLane, val allowQuotaFailover: Boolean)

    /** The relay's transient "hint" envelope is not an inference intent. Explicit questions,
     * actual tool capability and structured record extraction use their own plans. A probe
     * must test the selected endpoint, not a fallback that happens to return the code. */
    fun direct(purpose: String, source: String, probeRoute: String, tools: Boolean,
               promptChars: Int, answerTokens: Int): DirectRoute {
        val probe = purpose == "agent_probe"
        val passive = purpose.isEmpty() && source in setOf("REALTIME", "ALWAYS_ON")
        val lane = if (!tools && (passive || (probe && probeRoute == "ambient"))) TurnLane.REALTIME else TurnLane.TASK
        val klass = classify(lane, tools, memoryWrite = purpose == "record_followup",
            promptChars = promptChars, answerTokens = answerTokens)
        return DirectRoute(klass, lane, allowQuotaFailover = !probe)
    }

    fun classify(lane: TurnLane, tools: Boolean, memoryWrite: Boolean, promptChars: Int, answerTokens: Int): TaskClass {
        require(promptChars >= 0 && answerTokens >= 0) { "라우팅 분류 입력 오류" }
        if (tools) return TaskClass.TOOL_TASK
        if (memoryWrite) return TaskClass.SUMMARY_MEMORY
        if (lane == TurnLane.REALTIME && promptChars <= SHORT_PROMPT_CHARS && answerTokens <= SHORT_ANSWER_TOKENS)
            return TaskClass.REALTIME_HINT
        if (promptChars >= LONG_PROMPT_CHARS || answerTokens >= LONG_ANSWER_TOKENS) return TaskClass.LONG_TEXT
        return TaskClass.CONVERSATION
    }
}

/**
 * One planned model, resolved from the registry when the plan is parsed so the router works
 * from plain values. [routable] carries the registry's own verdict, which already requires a
 * free tier and `sourceUrl` + `verifiedAt`; nothing here re-decides that optimistically.
 */
internal data class PlannedCandidate(
    val providerId: String,
    val modelId: String,
    val aliases: List<String>,
    val routable: Boolean,
    val supplyChainBlocked: Boolean,
    val status: CapabilityRegistry.Status,
    val tools: Boolean,
    val json: Boolean
)

/** The versioned fixed order per task class (§5.1). [EMPTY] is the fail-closed default. */
internal data class ProviderPlan(
    val version: Int,
    val cascade: Boolean,
    val quotaFailover: Boolean,
    val plans: Map<TaskClass, List<PlannedCandidate>>
) {
    fun candidates(taskClass: TaskClass): List<PlannedCandidate> = plans[taskClass].orEmpty()

    companion object {
        val EMPTY = ProviderPlan(0, cascade = false, quotaFailover = false, plans = emptyMap())
    }
}

/** What the router needs to know about the device's free-budget state and the registry. */
internal interface RouterPort {
    fun plan(): ProviderPlan
    fun route(profile: AiModelSelection.Profile): FreeModelAdmission.Route
    /** The bucket one model spends; a provider's models do not share a budget by default. */
    fun quota(providerId: String, modelId: String): FreeModelAdmission.Quota?
}

internal object ModelRouter {
    /** [Candidate] is a profile the app may actually send to, with the provider it resolves to. */
    data class Candidate(
        val profile: AiModelSelection.Profile,
        val providerId: String,
        val modelId: String,
        val free: Boolean
    ) {
        val label: String get() = "$providerId:$modelId"
    }

    /** Why a candidate was left out. A closed set: nothing else may be written. */
    enum class Exclusion {
        OUTSIDE_FREE_LANE, CHINESE_BLOCKED, RETIRED, UNVERIFIED, NOT_FREE,
        LACKS_TOOLS, LACKS_JSON, NOT_CONFIGURED, COOLDOWN, REQUESTS_MINUTE, REQUESTS_DAY,
        TOKENS_MINUTE, TOKENS_DAY,
        /**
         * The app already closed this bucket on an answer of its own: payment, auth, a retired
         * model, an unreadable ledger. Offering it as the next attempt would spend the turn's one
         * move on a refusal the app can predict before sending.
         */
        INELIGIBLE
    }

    data class Excluded(val label: String, val providerId: String?, val modelId: String?,
                        val reason: Exclusion, val detail: String = "")

    /** PRIMARY is the user's own selection; the other two keep the turn inside the free lane. */
    enum class Reason {
        PRIMARY,
        /** The provider refused on quota, so the turn moved to stay free. */
        QUOTA_FAILOVER,
        /** The provider said this model is gone (404/410), so the next free model answered. */
        MODEL_GONE
    }

    data class Decision(
        val taskClass: TaskClass,
        val lane: TurnLane,
        val planVersion: Int,
        val cascade: Boolean,
        val quotaFailover: Boolean,
        val ordinal: Int,
        val reason: Reason,
        val chosen: Candidate,
        val candidates: List<Candidate>,
        val excluded: List<Excluded>,
        val estimateTokens: Int,
        val at: Long
    ) {
        val canFailOver: Boolean get() = quotaFailover && ordinal + 1 < candidates.size

        /** A one-line record with fixed vocabulary only: no text, URL, key or body. */
        val summary: String
            get() = buildString {
                append(taskClass.name).append(' ')
                append(chosen.providerId).append(':').append(chosen.modelId)
                append(' ').append(reason.name)
                append(" ordinal=").append(ordinal).append('/').append(candidates.size - 1)
                if (excluded.isNotEmpty())
                    append(" excluded=").append(excluded.joinToString(",") { it.label + ':' + it.reason.name })
            }.take(480)
    }

    private const val MAX_RECENT = 32
    private val lock = Any()
    private val recent = ArrayDeque<Decision>()

    /** Test seam: lets a test swap the registry/budget view without touching the transport. */
    @Volatile private var testPort: RouterPort? = null
    fun usePortForTest(port: RouterPort?) { testPort = port }
    private fun active(): RouterPort = testPort ?: Live

    /** Production wiring: the bundled sheet and the transport's own free-budget ledger. */
    object Live : RouterPort {
        override fun plan(): ProviderPlan = CapabilityRegistry.bundled.routing
        override fun route(profile: AiModelSelection.Profile): FreeModelAdmission.Route =
            SelectedModelTransport.routeOf(profile)
        override fun quota(providerId: String, modelId: String): FreeModelAdmission.Quota? =
            SelectedModelTransport.quota(providerId, modelId)
    }

    /**
     * The decision for the first attempt of one remote call. [profiles] is every connection the
     * user has saved; only the ones that are configured and resolve to a free routable model can
     * become failover targets, and the selected [profile] is always ordinal 0.
     */
    fun decide(
        profile: AiModelSelection.Profile,
        taskClass: TaskClass,
        lane: TurnLane,
        profiles: List<AiModelSelection.Profile> = emptyList(),
        estimateTokens: Int = 0,
        now: Long = System.currentTimeMillis(),
        port: RouterPort = active()
    ): Decision {
        val plan = port.plan()
        val primary = candidateOf(profile, port)
        val excluded = mutableListOf<Excluded>()
        val candidates = mutableListOf(primary)
        val planned = plan.candidates(taskClass)
        if (primary.free) {
            for (entry in planned) addPlanned(entry, taskClass, profiles, primary, candidates, excluded, estimateTokens, port)
        } else {
            // The user picked a connection outside the 0-won lane (legacy, GPT API, subscription).
            // A free model never replaces it, but the decision still says what was not used.
            for (entry in planned) excluded += Excluded(
                "${entry.providerId}:${entry.modelId}", entry.providerId, entry.modelId,
                Exclusion.OUTSIDE_FREE_LANE, "선택한 연결이 0원 관리 대상이 아니어서 대체하지 않음")
        }
        val decision = Decision(taskClass, lane, plan.version, plan.cascade, plan.quotaFailover, 0,
            Reason.PRIMARY, primary, candidates, excluded, estimateTokens, now)
        record(decision)
        return decision
    }

    /**
     * The next attempt after the selected model can no longer take this turn — the provider
     * refused on quota (429, or this app's own free-budget guard), or said the model is gone
     * (404/410). Returns null when there is nothing free left to try — the original refusal then
     * stands, and it is never replaced by a paid path. A candidate whose bucket is already cooling
     * or already closed (the same 429 that just arrived, a retired model) is skipped and recorded.
     *
     * A gone model is safe to replace: the provider answered that it does not serve it, so no
     * answer, no charge and no effect happened on the attempt, and the next candidate is another
     * free model the user already configured. Anything else — a refused payment or a rejected
     * payload — still ends the turn with its own message instead of being masked by a move.
     */
    fun next(
        decision: Decision,
        refusal: ModelCallRefusal,
        now: Long = System.currentTimeMillis(),
        port: RouterPort = active()
    ): Decision? {
        if (!decision.quotaFailover || !(refusal.quotaExhausted || refusal.modelGone)) return null
        val reason = if (refusal.quotaExhausted) Reason.QUOTA_FAILOVER else Reason.MODEL_GONE
        var index = decision.ordinal + 1
        val skipped = mutableListOf<Excluded>()
        while (index < decision.candidates.size) {
            val candidate = decision.candidates[index]
            val exclusion = budgetExclusion(port.quota(candidate.providerId, candidate.modelId),
                decision.estimateTokens)
            if (exclusion == null) {
                val moved = decision.copy(ordinal = index, reason = reason,
                    chosen = candidate, excluded = decision.excluded + skipped, at = now)
                record(moved)
                return moved
            }
            skipped += Excluded(candidate.label, candidate.providerId, candidate.modelId, exclusion,
                "이번 요청에서 건너뜀")
            index++
        }
        return null
    }

    /** The last decisions, newest first — diagnostics only, never a model call. */
    fun recentDecisions(): List<Decision> = synchronized(lock) { recent.toList().asReversed() }

    /** Test seam: the ring must not leak one test's decisions into the next. */
    fun clearRecent() = synchronized(lock) { recent.clear() }

    private fun record(decision: Decision) = synchronized(lock) {
        recent.addLast(decision)
        while (recent.size > MAX_RECENT) recent.removeFirst()
    }

    private fun candidateOf(profile: AiModelSelection.Profile, port: RouterPort): Candidate {
        val route = runCatching { port.route(profile) }.getOrNull()
        val free = route?.kind == FreeModelAdmission.Kind.FREE
        return Candidate(profile, if (free) route!!.provider else profile.id, profile.model, free)
    }

    private fun addPlanned(
        entry: PlannedCandidate,
        taskClass: TaskClass,
        profiles: List<AiModelSelection.Profile>,
        primary: Candidate,
        candidates: MutableList<Candidate>,
        excluded: MutableList<Excluded>,
        estimateTokens: Int,
        port: RouterPort
    ) {
        val label = "${entry.providerId}:${entry.modelId}"
        fun skip(reason: Exclusion, detail: String = "") {
            excluded += Excluded(label, entry.providerId, entry.modelId, reason, detail)
        }
        when {
            entry.supplyChainBlocked -> return skip(Exclusion.CHINESE_BLOCKED, "중국계 공급망")
            entry.status == CapabilityRegistry.Status.RETIRED ||
                entry.status == CapabilityRegistry.Status.DEPRECATED ->
                return skip(Exclusion.RETIRED)
            entry.status == CapabilityRegistry.Status.UNVERIFIED ->
                return skip(Exclusion.UNVERIFIED, "검증 근거 없음")
            // ACTIVE but not routable means the sheet does not call it free: no paid candidate.
            !entry.routable -> return skip(Exclusion.NOT_FREE)
            taskClass == TaskClass.TOOL_TASK && !entry.tools -> return skip(Exclusion.LACKS_TOOLS)
            taskClass in setOf(TaskClass.TOOL_TASK, TaskClass.SUMMARY_MEMORY) && !entry.json -> return skip(Exclusion.LACKS_JSON)
        }
        val matching = profiles.filter { profile ->
            profile.configured && profile.id != primary.profile.id &&
                profile.model.trim().lowercase(java.util.Locale.ROOT).removePrefix("~") in entry.names()
        }
        if (matching.isEmpty()) return skip(Exclusion.NOT_CONFIGURED, "저장된 연결 없음")
        // The same model slug can exist on different hosts. A wrong-host or blocked
        // profile must not hide a later configured connection for the planned provider.
        val resolved = matching.map { it to runCatching { port.route(it) }.getOrNull() }
        val match = resolved.firstOrNull { (_, route) ->
            route?.kind == FreeModelAdmission.Kind.FREE && route.provider == entry.providerId
        }?.first ?: return skip(
            if (resolved.any { (_, route) -> route?.kind == FreeModelAdmission.Kind.BLOCKED && route.supplyChainBlocked })
                Exclusion.CHINESE_BLOCKED else Exclusion.NOT_FREE,
            "계획의 공급자와 일치하는 무료 연결 없음")
        budgetExclusion(port.quota(entry.providerId, entry.modelId), estimateTokens)?.let { reason ->
            return skip(reason)
        }
        if (candidates.none { it.profile.id == match.id }) {
            candidates += Candidate(match, entry.providerId, entry.modelId, true)
        }
    }

    private fun PlannedCandidate.names(): Set<String> =
        (listOf(modelId) + aliases).map { it.trim().lowercase(java.util.Locale.ROOT).removePrefix("~") }.toSet()

    /** Null means the free budget currently has room for a request of [estimateTokens]. */
    private fun budgetExclusion(quota: FreeModelAdmission.Quota?, estimateTokens: Int): Exclusion? {
        if (quota == null) return null
        if (quota.coolingRemainingMillis > 0) return Exclusion.COOLDOWN
        // A bucket the app has already closed cannot take this attempt at all: a retired model,
        // a payment or auth refusal, or a ledger that failed closed. Sending to it would return
        // the same refusal after the move that a healthy candidate could have used.
        if (quota.ineligible != null) return Exclusion.INELIGIBLE
        val limit = quota.limit
        if (limit.requestsPerMinute > 0 && quota.minuteRequests + 1 > limit.requestsPerMinute)
            return Exclusion.REQUESTS_MINUTE
        if (limit.requestsPerDay > 0 && quota.dayRequests + 1 > limit.requestsPerDay)
            return Exclusion.REQUESTS_DAY
        if (limit.tokensPerMinute > 0 && quota.minuteTokens + estimateTokens > limit.tokensPerMinute)
            return Exclusion.TOKENS_MINUTE
        if (limit.tokensPerDay > 0 && quota.dayTokens + estimateTokens > limit.tokensPerDay)
            return Exclusion.TOKENS_DAY
        return null
    }
}
