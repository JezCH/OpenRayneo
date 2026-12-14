// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Reads what a provider's refusal actually means (EDITH ledger §12-A and §12-D, 2026-12-04).
 *
 * The same HTTP status can mean opposite things. A 429 from a per-minute bucket clears in seconds;
 * a 429 from a daily bucket does not clear until the provider's own reset, and retrying inside that
 * window spends calls the account cannot pay for. A 413 is one request that was too large — it says
 * nothing about the next, smaller request, and nothing at all about another model. Treating all of
 * them the same is what made one model's refusal stop every model of the same provider.
 *
 * Sources of evidence, strongest first:
 *  1. the provider's structured error body (`quotaId`, `reason`, `message`) when it names the
 *     metric — Google publishes `GenerateRequestsPerDay…` / `…PerMinute…`, Groq writes
 *     "requests per day (RPD)", OpenRouter says "free-models-per-day";
 *  2. the provider's own numbers in the response headers — `Retry-After` (seconds, a decimal, or
 *     an HTTP date) and the `x-ratelimit-reset-*` window it publishes beside its counters;
 *  3. nothing at all — then a 429 is treated as a daily bucket, because waiting too long costs one
 *     model's remaining calls while waiting too little spends them.
 *
 * Only fixed tokens are read from [errorBody]. The body is never stored, logged or shown: it can
 * carry a request id or part of a prompt. Anything longer than [MAX_BODY_SCAN] characters is
 * ignored beyond that point. The header numbers below are counts and durations, never text, and
 * they are the only header values this app keeps.
 */
internal object ProviderFailureSignals {
    enum class Kind {
        /** 413: this one request was above the account's per-request budget. */
        REQUEST_TOO_LARGE,
        /** 429 naming a per-minute metric: RPM/TPM, seconds to a minute. */
        RATE_MINUTE,
        /** 429 naming a per-day metric (or saying nothing): RPD/TPD, until the provider resets. */
        RATE_DAY,
        /** 5xx/408: the provider is momentarily unavailable; a short, bounded cooldown. */
        UNAVAILABLE,
        /** 402: the free route now wants payment. Fail closed. */
        PAYMENT,
        /** 401/403: the stored credential was refused. Fail closed until the user acts. */
        AUTH,
        /** 404/410: the model is gone or retired. Fail closed. */
        RETIRED,
        /** A status this policy does not learn from. */
        UNKNOWN
    }

    data class Signal(val kind: Kind, val retryAfterSeconds: Long? = null)

    /**
     * What one reply says about the bucket it just spent, in numbers only.
     *
     * [retryAfterSeconds] is `Retry-After` resolved to a wait; the `x-ratelimit-*` fields are the
     * counters Groq, OpenRouter and Cloudflare publish beside every answer. [remainingRequests] and
     * [remainingTokens] are 0 exactly when the provider has told the account that this bucket is
     * spent, and [resetRequestsSeconds] / [resetTokensSeconds] are the wait it names for each of
     * the two windows — the only way an unpublished shrink of a free limit reaches the app before
     * it is refused. [limitRequests] / [limitTokens] are the bucket's own size, so a limit the
     * sheet does not know about is learned from the reply instead of from the next refusal. A
     * reply that carries none of them reports nulls here, never zeros.
     */
    data class RateLimitHeaders(
        val retryAfterSeconds: Long? = null,
        val remainingRequests: Int? = null,
        val remainingTokens: Int? = null,
        val limitRequests: Int? = null,
        val resetRequestsSeconds: Long? = null,
        val resetTokensSeconds: Long? = null,
        val limitTokens: Int? = null
    ) {
        val isEmpty: Boolean
            get() = retryAfterSeconds == null && remainingRequests == null && remainingTokens == null &&
                limitRequests == null && resetRequestsSeconds == null && resetTokensSeconds == null &&
                limitTokens == null
    }

    /** Enough to hold a structured error document; the app never keeps this text. */
    const val MAX_BODY_SCAN = 2_048

    /** Above this a named window is a day; at or below it, a minute. */
    private const val MINUTE_SECONDS = 60L

    /** No provider names a reset further out than this; a longer number is a unit mistake. */
    private const val MAX_DURATION_SECONDS = 604_800L

    private val DAY_WORDS = Regex(
        "per[ _-]?day|\\b(rpd|tpd)\\b|daily|requests? per day|tokens? per day|free[ -]models?[ -]per[ -]day")
    private val MINUTE_WORDS = Regex(
        "per[ _-]?minute|\\b(rpm|tpm)\\b|requests? per minute|tokens? per minute")

    /** One `1.5s` / `450ms` / `2m` piece of a Go duration. */
    private val DURATION_PART = Regex("^(\\d+(?:\\.\\d+)?)(ns|us|µs|μs|ms|s|m|h)")

    /**
     * Every HTTP date form a provider may put in `Retry-After`: RFC 1123 / IMF-fixdate is the one
     * the standard requires, the other two are the older forms still seen in the wild.
     */
    private val HTTP_DATES = listOf(
        DateTimeFormatter.RFC_1123_DATE_TIME,
        DateTimeFormatter.ofPattern("EEEE, dd-MMM-yy HH:mm:ss zzz", Locale.US),
        DateTimeFormatter.ofPattern("EEE MMM ppd HH:mm:ss yyyy", Locale.US)
    )

    /**
     * A provider window length in whole seconds, rounded **up** so a wait never ends before the
     * provider said it would: `"12.5"` → 13, `"2.1"` → 3, `"1m30.5s"` → 91, `"450ms"` → 1.
     *
     * Accepts a plain number of seconds and the Go duration form (`1h2m3.5s`, `450ms`) that Groq
     * and OpenRouter publish in `x-ratelimit-reset-*`. An empty value, a negative one or anything
     * this cannot read is null: the caller must then fall back to its conservative default instead
     * of treating a garbled header as "no wait".
     */
    fun parseDurationSeconds(raw: String?): Long? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        seconds(text)?.let { return it }
        var total = 0.0
        var index = 0
        var parts = 0
        while (index < text.length) {
            val match = DURATION_PART.find(text.substring(index)) ?: return null
            if (match.range.first != 0) return null
            val unit = when (match.groupValues[2]) {
                "ns" -> 1e-9
                "us", "µs", "μs" -> 1e-6
                "ms" -> 1e-3
                "s" -> 1.0
                "m" -> 60.0
                else -> 3_600.0
            }
            total += match.groupValues[1].toDouble() * unit
            index += match.range.last + 1
            // A malformed duration must not be read as a very long one by looping on one piece.
            if (++parts > 8) return null
        }
        if (parts == 0) return null
        return ceilSeconds(total)
    }

    /**
     * `Retry-After` as a wait in whole seconds, from the instant [nowMs]: a number of seconds
     * (including a decimal, which some providers send), an HTTP date, or — tolerantly — a Go
     * duration. Rounding is up for the same reason as [parseDurationSeconds]; a date already in
     * the past is 0, and an unreadable value is null.
     */
    fun parseRetryAfterSeconds(raw: String?, nowMs: Long): Long? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        seconds(text)?.let { return it }
        HTTP_DATES.firstNotNullOfOrNull { format ->
            runCatching { ZonedDateTime.parse(text, format).toInstant().toEpochMilli() }.getOrNull()
        }?.let { at -> return ceilSeconds(maxOf(0L, at - nowMs) / 1_000.0) }
        return parseDurationSeconds(text)
    }

    /**
     * Classifies one reply. The three-argument form keeps its meaning exactly; [headers] adds the
     * provider's own window numbers, which is where a 429 that names nothing in its body gets its
     * minute-versus-day answer from.
     *
     * For a 429 the body still speaks first (a named metric beats a number). Without a named
     * metric, use the declared retry delay and exhausted or unknown bucket resets. A positive
     * request balance does not show exhaustion; a positive token balance is not sufficient
     * evidence either, but its reset is a fallback when no stronger timing is available.
     * The longest relevant wait determines the unnamed window and never cuts Retry-After short.
     */
    fun classify(
        status: Int,
        retryAfterSeconds: Long? = null,
        errorBody: String? = null,
        headers: RateLimitHeaders? = null
    ): Signal {
        val declared = listOfNotNull(
            retryAfterSeconds?.takeIf { it > 0 },
            headers?.retryAfterSeconds?.takeIf { it > 0 })
        return when (status) {
            413 -> Signal(Kind.REQUEST_TOO_LARGE)
            429 -> {
                val resets = listOfNotNull(
                    headers?.resetRequestsSeconds?.takeIf { it > 0 && (headers.remainingRequests ?: 0) <= 0 },
                    headers?.resetTokensSeconds?.takeIf { it > 0 && (headers.remainingTokens ?: 0) <= 0 })
                // Groq, for example, reports a daily request reset alongside a minute token reset.
                // A nonempty daily bucket must not turn a short token refusal into a day cooldown.
                val evidence = (declared + resets).ifEmpty {
                    // A positive token balance may still be too small for this request.
                    listOfNotNull(headers?.resetTokensSeconds?.takeIf { it > 0 })
                }
                val kind = bodyWindow(errorBody) ?: windowOf(evidence)
                // All relevant limits must allow the request. Retry-After is a lower bound.
                val wait = evidence.maxOrNull()
                Signal(kind, wait ?: declared.firstOrNull())
            }
            402 -> Signal(Kind.PAYMENT)
            401, 403 -> Signal(Kind.AUTH)
            404, 410 -> Signal(Kind.RETIRED)
            408, in 500..599 -> Signal(Kind.UNAVAILABLE, declared.firstOrNull())
            else -> Signal(Kind.UNKNOWN)
        }
    }

    /**
     * A daily bucket wins over a minute one when the body names both: the body of a day error often
     * carries the retry delay too, and waiting a minute there only produces another 429.
     */
    private fun bodyWindow(errorBody: String?): Kind? {
        val text = errorBody?.take(MAX_BODY_SCAN)?.lowercase() ?: return null
        if (DAY_WORDS.containsMatchIn(text)) return Kind.RATE_DAY
        if (MINUTE_WORDS.containsMatchIn(text)) return Kind.RATE_MINUTE
        return null
    }

    /**
     * The window the reply's numbers describe. Nothing at all stays the conservative daily case
     * rather than hammering the provider.
     */
    private fun windowOf(evidence: List<Long>): Kind =
        if (evidence.isNotEmpty() && evidence.max() <= MINUTE_SECONDS) Kind.RATE_MINUTE else Kind.RATE_DAY

    /** A plain number of seconds, or null when [text] is anything else. Never negative. */
    private fun seconds(text: String): Long? {
        if (text.isEmpty() || text.any { !it.isDigit() && it != '.' }) return null
        if (text.count { it == '.' } > 1 || text == ".") return null
        val value = text.toDoubleOrNull() ?: return null
        return ceilSeconds(value)
    }

    private fun ceilSeconds(value: Double): Long? {
        if (!value.isFinite() || value < 0) return null
        if (value > MAX_DURATION_SECONDS) return MAX_DURATION_SECONDS
        return Math.ceil(value).toLong()
    }
}
